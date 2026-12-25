package tools.sunbird.xposed

import android.content.res.AssetManager
import android.util.Log
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Intercepts Discord's read of `assets/phoenix_fat_client_aliases.txt` and appends fallback aliases
 * for older Sunbird icon names that Discord's redesigned drawable set dropped.
 */
object IconAliasesHook {

    private const val TAG = "Sunposed"

    fun install() {
        runCatching {
            // AssetManager.open(String) delegates to AssetManager.open(String, int), so hooking the
            // two-arg overload covers both entry points without double-processing.
            XposedHelpers.findAndHookMethod(
                AssetManager::class.java,
                "open",
                String::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val fileName = param.args[0] as? String ?: return
                        if (fileName != ICON_ALIASES_ASSET) return
                        val stream = param.result as? InputStream ?: return

                        val original = stream.use { it.bufferedReader(Charsets.UTF_8).readText() }
                        val patched = restoreIconAliases(original)
                        if (patched != null) {
                            Log.i(TAG, "icon aliases: restored dropped aliases in $ICON_ALIASES_ASSET")
                            param.result = ByteArrayInputStream(patched.toByteArray(Charsets.UTF_8))
                        } else {
                            param.result = ByteArrayInputStream(original.toByteArray(Charsets.UTF_8))
                        }
                    }
                },
            )
        }.onFailure {
            Log.e(TAG, "icon aliases: failed to hook AssetManager.open", it)
        }
    }
}
