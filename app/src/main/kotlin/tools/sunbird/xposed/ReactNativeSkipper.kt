package tools.sunbird.xposed

import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Skips idle React Native background pre-initialization (`PreInitReactHost` thread and Hermes /
 * codegen native libraries) when Discord launches Phoenix, reducing startup work and RAM usage.
 *
 * Inspired by astral's `react_native_libraries.rs`.
 */
object ReactNativeSkipper {

    private const val TAG = "Sunposed"
    private const val HOST_THREAD = "PreInitReactHost"
    private const val MERGED_SO_MAPPING = "com.facebook.react.soloader.OpenSourceMergedSoMapping"
    private const val CODEGEN_PREFIX = "libreact_codegen_"

    private val IDLE_LIBRARIES = setOf(
        "libappmodules.so",
        "libhermesvm.so",
        "libhermestooling.so",
    )

    private val MERGED_ENTRY_POINTS = listOf(
        "libhermes_executor_so",
        "libhermesinstancejni_so",
        "libhermestooling_so",
        "libjsijniprofiler_so",
    )

    private val loggedThreadSkip = AtomicBoolean(false)

    fun install(lpparam: LoadPackageParam) {
        stubMergedSoMapping(lpparam.classLoader)
        skipIdleLibraries()
        skipPreInitThread()
    }

    internal fun isIdleReactNativeLibrary(path: String): Boolean {
        val fileName = path.substringAfterLast('/')
        return fileName in IDLE_LIBRARIES || fileName.startsWith(CODEGEN_PREFIX)
    }

    private fun stubMergedSoMapping(classLoader: ClassLoader) {
        val mappingClass = XposedHelpers.findClassIfExists(MERGED_SO_MAPPING, classLoader) ?: return
        var stubbed = 0
        for (methodName in MERGED_ENTRY_POINTS) {
            val method = runCatching { mappingClass.getDeclaredMethod(methodName) }.getOrNull() ?: continue
            if (method.returnType == Int::class.javaPrimitiveType) {
                runCatching {
                    XposedBridge.hookMethod(method, XC_MethodReplacement.returnConstant(0))
                    stubbed++
                }
            }
        }
        if (stubbed > 0) {
            Log.i(TAG, "rn skipper: stubbed $stubbed OpenSourceMergedSoMapping entries")
        }
    }

    private fun skipIdleLibraries() {
        runCatching {
            XposedBridge.hookAllMethods(
                Runtime::class.java,
                "load0",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val path = param.args.lastOrNull() as? String ?: return
                        if (isIdleReactNativeLibrary(path)) {
                            Log.i(TAG, "rn skipper: skipped idle library ${path.substringAfterLast('/')}")
                            param.result = null
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "rn skipper: failed to hook Runtime.load0", it)
        }
    }

    private fun skipPreInitThread() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Thread::class.java,
                "start",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val thread = param.thisObject as? Thread ?: return
                        if (thread.name == HOST_THREAD) {
                            if (loggedThreadSkip.compareAndSet(false, true)) {
                                Log.i(TAG, "rn skipper: skipped $HOST_THREAD thread")
                            }
                            param.result = null
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "rn skipper: failed to hook Thread.start", it)
        }
    }
}
