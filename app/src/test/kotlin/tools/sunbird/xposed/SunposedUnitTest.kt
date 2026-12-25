package tools.sunbird.xposed

import org.junit.Assert.assertEquals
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
