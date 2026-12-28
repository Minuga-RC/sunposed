package tools.sunbird.xposed

import android.util.Log
import dalvik.system.BaseDexClassLoader
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads Sunbird's native loader (`libplm.so`) right after Discord maps its Phoenix host library
 * (`libapp.so` on builds >= 358207, or `liblibdiscord_wasm_host.so` on older builds) and before
 * Phoenix starts running.
 *
 * Prefers a verified self-updated loader downloaded by [LoaderUpdater] into Discord's app data
 * directory (`System.load(path)` from this module's ClassLoader so ShadowHook still resolves
 * `libshadowhook_nothing.so` from the module's linker namespace), and automatically falls back to
 * the APK-bundled `System.loadLibrary("plm")` if none is staged or if loading fails.
 */
object LoaderInjector {

    private const val TAG = "Sunposed"
    private const val APP_LIBRARY_CLASS = "com.discord.nativeapp.leyline.bridge.AppLibrary"
    private const val HOST_APP_SO = "libapp.so"
    private const val LEGACY_HOST_LIB = "libdiscord_wasm_host"
    private const val LOADER_LIB = "plm"

    private val injected = AtomicBoolean(false)

    fun install(lpparam: LoadPackageParam, dataDir: String?, isMainProcess: Boolean) {
        val hasAppLibrary = (lpparam.classLoader as? BaseDexClassLoader)?.findLibrary("app") != null
        Log.i(TAG, "loader injector: hasAppLibrary=$hasAppLibrary process=${lpparam.processName}")

        // Primary hook for builds >= 358207: AppLibrary.b(path) calls System.load(path) and then
        // immediately calls AppLibrary.nativeLoaded(path). Injecting right before nativeLoaded runs
        // guarantees libapp.so is mapped and no Phoenix guest code has evaluated the access gate.
        val appLibraryClass = XposedHelpers.findClassIfExists(APP_LIBRARY_CLASS, lpparam.classLoader)
        if (appLibraryClass != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    appLibraryClass,
                    "nativeLoaded",
                    String::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val loadedPath = param.args[0] as? String
                            if (loadedPath != null && isHostAppPath(loadedPath)) {
                                injectOnce("AppLibrary.nativeLoaded($loadedPath)", dataDir, isMainProcess)
                            }
                        }
                    },
                )
                Log.i(TAG, "loader injector: hooked $APP_LIBRARY_CLASS.nativeLoaded")
            }.onFailure {
                Log.w(TAG, "loader injector: failed to hook $APP_LIBRARY_CLASS.nativeLoaded", it)
            }
        }

        // Fallback for builds >= 358207 if AppLibrary is renamed or bypassed: Runtime.load0 takes
        // the caller Class explicitly (not @CallerSensitive).
        runCatching {
            XposedBridge.hookAllMethods(
                Runtime::class.java,
                "load0",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val path = param.args.lastOrNull() as? String ?: return
                        if (isHostAppPath(path)) {
                            injectOnce("Runtime.load0($path)", dataDir, isMainProcess)
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "loader injector: failed to hook Runtime.load0", it)
        }

        // Fallback for older builds (< 358207) where liblibdiscord_wasm_host.so itself carries the
        // Phoenix guest and libapp.so is absent.
        if (!hasAppLibrary) {
            runCatching {
                XposedBridge.hookAllMethods(
                    Runtime::class.java,
                    "loadLibrary0",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            val libName = param.args.lastOrNull() as? String ?: return
                            if (libName == LEGACY_HOST_LIB) {
                                injectOnce("Runtime.loadLibrary0($libName)", dataDir, isMainProcess)
                            }
                        }
                    },
                )
                Log.i(TAG, "loader injector: hooked Runtime.loadLibrary0 for legacy host")
            }.onFailure {
                Log.w(TAG, "loader injector: failed to hook Runtime.loadLibrary0", it)
            }
        }
    }

    private fun isHostAppPath(path: String): Boolean =
        path == HOST_APP_SO || path.endsWith("/$HOST_APP_SO")

    private fun injectOnce(trigger: String, dataDir: String?, isMainProcess: Boolean) {
        if (!injected.compareAndSet(false, true)) return

        val staged = LoaderUpdater.resolveDownloadedLoader(dataDir)
        var loadedChannel = LoaderUpdater.Channel.STABLE
        var loadedVersion = BuildConfig.LOADER_VERSION
        var loaded = false

        if (staged != null) {
            Log.i(
                TAG,
                "loader injector: loading downloaded ${staged.channel.id}/${staged.version} " +
                    "from ${staged.file.absolutePath} (trigger=$trigger)",
            )
            SafeMode.beginLoaderBoot(dataDir)
            try {
                System.load(staged.file.absolutePath)
                SafeMode.finishLoaderBoot(dataDir)
                loadedChannel = staged.channel
                loadedVersion = staged.version
                loaded = true
                Log.i(TAG, "loader injector: downloaded lib$LOADER_LIB.so loaded successfully")
            } catch (t: Throwable) {
                SafeMode.finishLoaderBoot(dataDir)
                Log.e(TAG, "loader injector: downloaded loader failed, rolling back to bundled", t)
                LoaderUpdater.rollbackDownloadedLoader(dataDir, staged)
            }
        }

        if (!loaded) {
            Log.i(
                TAG,
                "loader injector: loading bundled lib$LOADER_LIB.so " +
                    "(trigger=$trigger, loader=${BuildConfig.LOADER_VERSION})",
            )
            SafeMode.beginLoaderBoot(dataDir)
            try {
                System.loadLibrary(LOADER_LIB)
                SafeMode.finishLoaderBoot(dataDir)
                loaded = true
                Log.i(TAG, "loader injector: bundled lib$LOADER_LIB.so loaded successfully")
            } catch (t: Throwable) {
                injected.set(false)
                Log.e(
                    TAG,
                    "loader injector: failed to load bundled lib$LOADER_LIB.so " +
                        "(cl=${LoaderInjector::class.java.classLoader})",
                    t,
                )
            }
        }

        if (loaded && isMainProcess) {
            LoaderUpdater.scheduleBackgroundCheck(dataDir, loadedChannel, loadedVersion)
        }
    }
}
