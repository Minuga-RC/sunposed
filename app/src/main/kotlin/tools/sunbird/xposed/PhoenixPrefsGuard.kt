package tools.sunbird.xposed

import android.util.Log
import java.io.File

/**
 * Keeps Discord's own `discord_fat_client.xml` pinned to Phoenix and prunes cached React Native
 * OTA bundles (`files/otas`), mirroring astral's Android startup hygiene.
 */
object PhoenixPrefsGuard {

    private const val TAG = "Sunposed"
    private const val PREFS_REL_PATH = "shared_prefs/discord_fat_client.xml"
    private const val RN_OTAS_REL_PATH = "files/otas"

    private const val LAUNCH_CLIENT = "launch_client"
    private val STRIPPED_KEYS = setOf(
        LAUNCH_CLIENT,
        "unhealthy_phoenix_launches",
        "phoenix_crash_loop_count",
    )
    private val ENTRY_TAGS = listOf("string", "int", "boolean", "long", "float")

    fun apply(dataDir: String?) {
        if (dataDir.isNullOrEmpty()) return
        keepPhoenix(File(dataDir))
        dropReactNativeUpdates(File(dataDir))
    }

    private fun keepPhoenix(dataDir: File) {
        val prefsFile = File(dataDir, PREFS_REL_PATH)
        runCatching {
            val existing = if (prefsFile.isFile) prefsFile.readText(Charsets.UTF_8) else ""
            val updated = ensurePhoenixPreferences(existing)
            if (updated == existing) return

            val parent = prefsFile.parentFile ?: return
            parent.mkdirs()
            val staging = File(parent, "discord_fat_client.xml.sunposed")
            staging.writeText(updated, Charsets.UTF_8)
            if (!staging.renameTo(prefsFile)) {
                staging.copyTo(prefsFile, overwrite = true)
                staging.delete()
            }
            Log.i(TAG, "prefs guard: pinned discord_fat_client.xml to phoenix")
        }.onFailure {
            Log.w(TAG, "prefs guard: failed to update $PREFS_REL_PATH", it)
        }
    }

    private fun dropReactNativeUpdates(dataDir: File) {
        val otas = File(dataDir, RN_OTAS_REL_PATH)
        if (!otas.exists()) return
        Thread(
            {
                runCatching {
                    val bytes = directorySize(otas)
                    if (otas.deleteRecursively()) {
                        val mb = bytes / (1024 * 1024)
                        Log.i(TAG, "prefs guard: removed cached React Native OTAs (${mb}MB)")
                    }
                }.onFailure {
                    Log.w(TAG, "prefs guard: failed to remove cached React Native OTAs", it)
                }
            },
            "sunposed-ota-cleanup",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun directorySize(file: File): Long {
        if (file.isFile) return file.length()
        return file.listFiles()?.sumOf(::directorySize) ?: 0L
    }

    internal fun ensurePhoenixPreferences(existing: String): String {
        val kept = extractPreferenceEntries(existing)
            .filter { (name, _) -> name !in STRIPPED_KEYS }
            .joinToString("") { (_, entry) -> "\n    ${entry.trim()}" }
        return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n" +
            "<map>\n" +
            "    <string name=\"$LAUNCH_CLIENT\">phoenix</string>$kept\n" +
            "</map>\n"
    }

    private fun extractPreferenceEntries(document: String): List<Pair<String, String>> {
        val entries = mutableListOf<Pair<String, String>>()
        var offset = 0
        while (offset < document.length) {
            val start = document.indexOf('<', offset)
            if (start < 0) break
            val tag = document.substring(start + 1)
            val kind = ENTRY_TAGS.firstOrNull { tag.startsWith("$it name=\"") }
            if (kind == null) {
                offset = start + 1
                continue
            }
            val nameStart = kind.length + " name=\"".length
            val nameEnd = tag.indexOf('"', nameStart)
            if (nameEnd < 0) break
            val name = tag.substring(nameStart, nameEnd)
            val openEnd = tag.indexOf('>', nameEnd)
            if (openEnd < 0) break

            val fullLength = if (openEnd > 0 && tag[openEnd - 1] == '/') {
                openEnd + 1
            } else {
                val closing = "</$kind>"
                val closeIdx = tag.indexOf(closing, openEnd)
                if (closeIdx < 0) break
                closeIdx + closing.length
            }

            entries.add(name to "<${tag.substring(0, fullLength)}")
            offset = start + 1 + fullLength
        }
        return entries
    }
}
