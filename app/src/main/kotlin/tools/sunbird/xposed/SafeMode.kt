package tools.sunbird.xposed

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Safe mode and native crash-loop guard for Sunposed:
 *
 * 1. Pressing **Volume Down** within the first 10 seconds of launching Discord arms a one-shot safe
 *    mode flag so the next launch skips loading Sunbird's native loader.
 * 2. If loading `libplm.so` crashes natively twice in a row within 60 seconds, the next launch
 *    automatically enters safe mode so Discord never gets stuck in a crash loop after an update.
 */
object SafeMode {

    private const val TAG = "Sunposed"
    private const val SAFE_MODE_FLAG = "sunposed_safe_mode.flag"
    private const val BOOT_GUARD_FILE = "sunposed_boot_guard.txt"
    private const val SAFE_START_WINDOW_MS = 10_000L
    private const val CRASH_WINDOW_MS = 60_000L
    private const val CRASH_THRESHOLD = 2

    private val processStartMs = SystemClock.elapsedRealtime()
    private val volumeArmed = AtomicBoolean(false)
    private val toastShown = AtomicBoolean(false)

    enum class Reason(val toastMessage: String) {
        VOLUME_DOWN("Sunposed: Safe mode active — Sunbird paused for this launch"),
        CRASH_LOOP("Sunposed: Crash loop detected — Sunbird paused for this launch"),
    }

    /**
     * Checks whether this launch should run in safe mode (consuming any one-shot flag or tripped
     * crash-loop counter).
     */
    fun checkAndConsume(dataDir: String?): Reason? {
        if (dataDir.isNullOrEmpty()) return null
        val cacheDir = File(dataDir, "code_cache")

        val flag = File(cacheDir, SAFE_MODE_FLAG)
        if (flag.isFile) {
            flag.delete()
            Log.w(TAG, "safe mode: active (Volume Down flag)")
            return Reason.VOLUME_DOWN
        }

        val guard = File(cacheDir, BOOT_GUARD_FILE)
        val now = System.currentTimeMillis()
        if (guard.isFile) {
            val state = readBootGuard(guard)
            if (state != null && (now - state.second) in 0..CRASH_WINDOW_MS && state.first >= CRASH_THRESHOLD) {
                guard.delete()
                // If a self-updated loader caused the crash loop, roll it back so the next launch
                // returns to the APK-bundled loader cleanly.
                LoaderUpdater.rollbackDownloadedLoader(dataDir, LoaderUpdater.resolveDownloadedLoader(dataDir))
                Log.w(TAG, "safe mode: active (crash loop: ${state.first} failed loader boots)")
                return Reason.CRASH_LOOP
            }
        }
        return null
    }

    /** Records that `libplm.so` is about to load (cleared immediately on success). */
    fun beginLoaderBoot(dataDir: String?) {
        if (dataDir.isNullOrEmpty()) return
        runCatching {
            val cacheDir = File(dataDir, "code_cache").apply { mkdirs() }
            val guard = File(cacheDir, BOOT_GUARD_FILE)
            val now = System.currentTimeMillis()
            val prev = if (guard.isFile) readBootGuard(guard) else null
            val nextCount = if (prev != null && (now - prev.second) in 0..CRASH_WINDOW_MS) {
                prev.first + 1
            } else {
                1
            }
            guard.writeText("$nextCount\n$now\n", Charsets.UTF_8)
        }
    }

    /** Clears the crash-loop guard once `libplm.so` finishes loading cleanly. */
    fun finishLoaderBoot(dataDir: String?) {
        if (dataDir.isNullOrEmpty()) return
        runCatching {
            File(File(dataDir, "code_cache"), BOOT_GUARD_FILE).delete()
        }
    }

    /** Hooks `Activity.dispatchKeyEvent` so Volume Down during launch arms safe mode. */
    fun watchVolumeDown(dataDir: String?) {
        if (dataDir.isNullOrEmpty()) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "dispatchKeyEvent",
                KeyEvent::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (volumeArmed.get()) return
                        if (SystemClock.elapsedRealtime() - processStartMs > SAFE_START_WINDOW_MS) return
                        val event = param.args[0] as? KeyEvent ?: return
                        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN) {
                            if (volumeArmed.compareAndSet(false, true)) {
                                armSafeMode(dataDir)
                                val activity = param.thisObject as? Activity
                                activity?.runOnUiThread {
                                    Toast.makeText(
                                        activity,
                                        "Sunposed: Safe mode armed for next launch",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                                param.result = true
                            }
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "safe mode: failed to hook Activity.dispatchKeyEvent", it)
        }
    }

    /** Shows a one-time Toast on first Activity resume when safe mode is active. */
    fun notifyActive(reason: Reason) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (!toastShown.compareAndSet(false, true)) return
                        val activity = param.thisObject as? Activity ?: return
                        activity.runOnUiThread {
                            Toast.makeText(activity, reason.toastMessage, Toast.LENGTH_LONG).show()
                        }
                    }
                },
            )
        }
    }

    private fun armSafeMode(dataDir: String) {
        runCatching {
            val cacheDir = File(dataDir, "code_cache").apply { mkdirs() }
            File(cacheDir, SAFE_MODE_FLAG).writeText("${System.currentTimeMillis()}\n", Charsets.UTF_8)
            Log.w(TAG, "safe mode: Volume Down pressed during launch; armed for next launch")
        }.onFailure {
            Log.e(TAG, "safe mode: failed to write safe mode flag", it)
        }
    }

    private fun readBootGuard(file: File): Pair<Int, Long>? = runCatching {
        val lines = file.readLines(Charsets.UTF_8)
        if (lines.size < 2) return null
        lines[0].trim().toInt() to lines[1].trim().toLong()
    }.getOrNull()
}
