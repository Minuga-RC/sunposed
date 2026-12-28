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
    fun loaderUpdaterParsesManifestAndVersions() {
        val json = """
            {
              "loader": "2026.12.27.2058-c0b1d4a34",
              "loader_crcs": {
                "libphoenix-android-arm64.so": 414605521,
                "libphoenix-android-armv7.so": 3999999999
              }
            }
        """.trimIndent()

        val arm64 = LoaderUpdater.parseManifest(json, "libphoenix-android-arm64.so")
        assertNotNull(arm64)
        assertEquals("2026.12.27.2058-c0b1d4a34", arm64!!.loaderVersion)
        assertEquals(414605521L, arm64.expectedCrc32)

        val armv7 = LoaderUpdater.parseManifest(json, "libphoenix-android-armv7.so")
        assertNotNull(armv7)
        assertEquals(3999999999L, armv7!!.expectedCrc32)

        assertTrue(LoaderUpdater.compareLoaderVersions("2026.12.27.2058-c0b1d4a34", "2026.12.21.2130-8e0c24c29") > 0)
        assertTrue(LoaderUpdater.compareLoaderVersions("2026.12.21.2130-8e0c24c29", "2026.12.27.2058-c0b1d4a34") < 0)
        assertEquals(0, LoaderUpdater.compareLoaderVersions("2026.12.27.2058-c0b1d4a34", "2026.12.27.2058-c0b1d4a34"))

        val fakeElf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) +
            "padding phoenix-version:2026.12.27.2058-c0b1d4a34;".toByteArray(Charsets.US_ASCII)
        assertTrue(LoaderUpdater.isValidLoaderElf(fakeElf))
        assertFalse(LoaderUpdater.isValidLoaderElf("not an elf".toByteArray()))
    }

    @Test
    fun loaderUpdaterResolvesAndRollsBackStagedLoader() {
        val tempRoot = kotlin.io.path.createTempDirectory("sunposed-test").toFile()
        try {
            val loaderDir = File(tempRoot, "files/sunposed/loaders/stable/2026.12.29.1000-abcdef123")
            loaderDir.mkdirs()
            val so = File(loaderDir, "libplm.so").apply { writeBytes(byteArrayOf(0x7F, 69, 76, 70)) }
            File(tempRoot, "files/sunposed/loaders/active.txt").writeText("stable\n2026.12.29.1000-abcdef123\n")

            val staged = LoaderUpdater.resolveDownloadedLoader(tempRoot.absolutePath, "2026.12.27.2058-c0b1d4a34")
            assertNotNull(staged)
            assertEquals("2026.12.29.1000-abcdef123", staged!!.version)
            assertEquals(so.absolutePath, staged.file.absolutePath)

            // Bundled newer version overrides older staged download on stable channel.
            assertNull(LoaderUpdater.resolveDownloadedLoader(tempRoot.absolutePath, "2027.01.01.0000-fffffffff"))

            // Rollback removes active pointer and directory.
            LoaderUpdater.rollbackDownloadedLoader(tempRoot.absolutePath, staged)
            assertNull(LoaderUpdater.resolveDownloadedLoader(tempRoot.absolutePath, "2026.12.27.2058-c0b1d4a34"))
            assertFalse(so.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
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
