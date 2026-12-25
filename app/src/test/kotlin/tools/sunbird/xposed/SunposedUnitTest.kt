package tools.sunbird.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SunposedUnitTest {

    @Test
    fun restoreIconAliasesAddsMissingFallbacks() {
        val input = """
            drawable ic_mana_embed design_embed_icon
            drawable ic_mana_window_top design_window_top_icon
            drawable ic_mana_angle_brackets already_present_icon
        """.trimIndent()

        val result = restoreIconAliases(input)
        assertNotNull(result)
        assertTrue(result!!.contains("drawable ic_mana_panel_open design_window_top_icon"))
        // Existing alias must not be duplicated.
        assertEquals(1, result.lines().count { it.startsWith("drawable ic_mana_angle_brackets ") })
    }

    @Test
    fun restoreIconAliasesReturnsNullWhenNothingAdded() {
        val input = "drawable ic_mana_unrelated some_icon\n"
        assertNull(restoreIconAliases(input))
    }

    @Test
    fun ensurePhoenixPreferencesPinsPhoenixAndStripsCrashCounters() {
        val existing = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <boolean name="moved_back_to_phoenix" value="true" />
                <string name="launch_client">legacy</string>
                <int name="unhealthy_phoenix_launches" value="3" />
                <int name="phoenix_crash_loop_count" value="2" />
                <string name="rollout_owner_id">123456</string>
            </map>
        """.trimIndent()

        val updated = PhoenixPrefsGuard.ensurePhoenixPreferences(existing)
        assertTrue(updated.contains("<string name=\"launch_client\">phoenix</string>"))
        assertTrue(updated.contains("<string name=\"rollout_owner_id\">123456</string>"))
        assertTrue(updated.contains("<boolean name=\"moved_back_to_phoenix\" value=\"true\" />"))
        assertFalse(updated.contains("unhealthy_phoenix_launches"))
        assertFalse(updated.contains("phoenix_crash_loop_count"))
        assertFalse(updated.contains(">legacy<"))

        // Idempotent when called again.
        assertEquals(updated, PhoenixPrefsGuard.ensurePhoenixPreferences(updated))
    }

    @Test
    fun reactNativeSkipperMatchesOnlyIdleLibraries() {
        assertTrue(ReactNativeSkipper.isIdleReactNativeLibrary("/data/app/x/split.apk!/lib/arm64-v8a/libhermesvm.so"))
        assertTrue(ReactNativeSkipper.isIdleReactNativeLibrary("/data/app/x/split.apk!/lib/arm64-v8a/libappmodules.so"))
        assertTrue(ReactNativeSkipper.isIdleReactNativeLibrary("libreact_codegen_rnsvg.so"))
        assertFalse(ReactNativeSkipper.isIdleReactNativeLibrary("/data/app/x/split.apk!/lib/arm64-v8a/libapp.so"))
        assertFalse(ReactNativeSkipper.isIdleReactNativeLibrary("/data/app/x/split.apk!/lib/arm64-v8a/liblibdiscord_wasm_host.so"))
        assertFalse(ReactNativeSkipper.isIdleReactNativeLibrary("libplm.so"))
    }

    @Test
    fun dexLauncherFinderMatchesRealDiscordApkIfPresent() {
        val apkPath = System.getProperty("sunposed.test.discordApk") ?: return
        val apk = File(apkPath)
        if (!apk.isFile) return

        val target = DexLauncherFinder.findInApk(apk)
        assertNotNull("Expected to find Phoenix launcher method in $apkPath", target)
        assertEquals("com.discord.phoenix_launch.PhoenixLaunch", target!!.className)
        assertEquals(listOf("android.content.Context"), target.paramTypes)
    }
}
