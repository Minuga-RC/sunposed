package tools.sunbird.xposed

import android.util.Log
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.io.File

/**
 * Forces Discord to launch Phoenix instead of falling back to React Native on Stable builds or
 * accounts outside the rollout.
 */
object PhoenixLauncherHook {

    private const val TAG = "Sunposed"
    private const val CACHE_FILE_NAME = "sunposed_launcher_v1.cache"

    fun install(lpparam: LoadPackageParam) {
        val apkPath = lpparam.appInfo?.sourceDir
        if (apkPath.isNullOrEmpty()) {
            Log.e(TAG, "launcher hook: missing Discord APK path")
            return
        }
        val apkFile = File(apkPath)
        val stamp = "${apkFile.length()}:${apkFile.lastModified()}"
        val cacheFile = lpparam.appInfo?.dataDir?.let { File(File(it, "code_cache"), CACHE_FILE_NAME) }

        val target = readCache(cacheFile, stamp) ?: run {
            val started = System.nanoTime()
            val found = runCatching { DexLauncherFinder.findInApk(apkFile) }
                .onFailure { Log.e(TAG, "launcher hook: DEX scan failed", it) }
                .getOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            if (found != null) {
                Log.i(TAG, "launcher hook: resolved ${found.className}.${found.methodName}(${found.paramTypes.joinToString()}) in ${elapsedMs}ms")
                writeCache(cacheFile, stamp, found)
            }
            found
        }

        if (target == null) {
            Log.e(TAG, "launcher hook: could not locate Phoenix launcher method in $apkPath")
            return
        }

        val paramClasses = target.paramTypes.map { name ->
            resolveClass(name, lpparam.classLoader)
        }.toTypedArray()

        runCatching {
            val targetClass = XposedHelpers.findClass(target.className, lpparam.classLoader)
            val method = XposedHelpers.findMethodExact(targetClass, target.methodName, *paramClasses)
            XposedBridge.hookMethod(method, XC_MethodReplacement.returnConstant(true))
            Log.i(TAG, "launcher hook: hooked ${target.className}.${target.methodName}")
        }.onFailure {
            Log.e(TAG, "launcher hook: failed to hook ${target.className}.${target.methodName}", it)
        }
    }

    private fun resolveClass(name: String, classLoader: ClassLoader): Class<*> = when (name) {
        "boolean" -> Boolean::class.javaPrimitiveType!!
        "byte" -> Byte::class.javaPrimitiveType!!
        "char" -> Char::class.javaPrimitiveType!!
        "short" -> Short::class.javaPrimitiveType!!
        "int" -> Int::class.javaPrimitiveType!!
        "long" -> Long::class.javaPrimitiveType!!
        "float" -> Float::class.javaPrimitiveType!!
        "double" -> Double::class.javaPrimitiveType!!
        else -> XposedHelpers.findClass(name, classLoader)
    }

    private fun readCache(file: File?, expectedStamp: String): LauncherTarget? {
        if (file == null || !file.isFile) return null
        return runCatching {
            val lines = file.readLines()
            if (lines.size < 3 || lines[0] != expectedStamp) return null
            val params = if (lines.size >= 4 && lines[3].isNotEmpty()) lines[3].split(',') else emptyList()
            LauncherTarget(
                className = lines[1],
                methodName = lines[2],
                paramTypes = params,
            )
        }.getOrNull()
    }

    private fun writeCache(file: File?, stamp: String, target: LauncherTarget) {
        if (file == null) return
        runCatching {
            file.parentFile?.mkdirs()
            val content = buildString {
                appendLine(stamp)
                appendLine(target.className)
                appendLine(target.methodName)
                appendLine(target.paramTypes.joinToString(","))
            }
            file.writeText(content)
        }
    }
}
