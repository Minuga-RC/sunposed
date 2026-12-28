package tools.sunbird.xposed

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.widget.Toast
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32

/**
 * Self-updates Sunbird's native loader (`libplm.so`) inside Discord's app data directory without
 * rebuilding or reinstalling the Sunposed APK.
 *
 * - Reads Sunbird's own `files/phoenix/launcher.conf` (`channel=stable|prerelease`) so toggling
 *   "Prerelease builds" in Sunbird's Updater UI works seamlessly.
 * - Fetches `version.json` in the background, verifies `\x7fELF` header + `phoenix-version:`
 *   marker + exact unsigned CRC32 against `loader_crcs`, and atomically stages the new `.so`.
 * - Falls back to the APK-bundled `libplm.so` whenever the APK bundles a newer version or if a
 *   downloaded loader fails to load / triggers the crash-loop guard.
 */
object LoaderUpdater {

    private const val TAG = "Sunposed"
    private const val ASSETS_ROOT = "https://assets.sunbird.tools/"
    private const val LOADER_FILE_NAME = "libplm.so"
    private const val ACTIVE_FILE_NAME = "active.txt"
    private const val LAST_CHECK_FILE_NAME = "last-check.txt"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val STARTUP_DELAY_MS = 3_000L
    private const val CHECK_INTERVAL_MS = 10 * 60 * 1000L

    private val ELF_MAGIC = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
    private val VERSION_MARKER = "phoenix-version:".toByteArray(Charsets.US_ASCII)
    private const val REPATCH_TOAST_MARKER = "repatch Discord in the app that installed it"

    private val updateInFlight = AtomicBoolean(false)
    private val watchersInstalled = AtomicBoolean(false)
    private val restarting = AtomicBoolean(false)

    @Volatile
    private var launcherConfObserver: FileObserver? = null

    @Volatile
    private var activeDataDir: File? = null

    @Volatile
    private var activeRunningChannel: Channel = Channel.STABLE

    @Volatile
    private var activeRunningVersion: String = BuildConfig.LOADER_VERSION

    @Volatile
    private var resumedActivity: WeakReference<Activity>? = null

    enum class Channel(val id: String, val baseUrl: String) {
        STABLE("stable", ASSETS_ROOT),
        PRERELEASE("prerelease", "${ASSETS_ROOT}prerelease/"),
        ;

        companion object {
            fun fromName(name: String?): Channel = when (name?.trim()?.lowercase()) {
                "prerelease" -> PRERELEASE
                else -> STABLE
            }
        }
    }

    data class StagedLoader(
        val channel: Channel,
        val version: String,
        val file: File,
    )

    data class Manifest(
        val loaderVersion: String,
        val expectedCrc32: Long,
    )

    /**
     * Returns the downloaded loader to load for this session, or `null` to use the APK-bundled
     * loader.
     */
    fun resolveDownloadedLoader(dataDir: String?, bundledVersion: String = BuildConfig.LOADER_VERSION): StagedLoader? {
        if (dataDir.isNullOrEmpty()) return null
        val channel = readChannel(File(dataDir))
        val root = loadersRoot(File(dataDir))
        val active = readActive(root) ?: return null
        if (active.channel != channel) return null

        val soFile = loaderFile(root, active.channel, active.version)
        if (!soFile.isFile || soFile.length() <= 0L) return null

        // On stable channel, prefer the APK-bundled loader if the APK itself was updated past the
        // downloaded cache. On prerelease channel, always prefer the prerelease download.
        if (channel == Channel.STABLE && compareLoaderVersions(bundledVersion, active.version) > 0) {
            return null
        }

        return StagedLoader(channel = active.channel, version = active.version, file = soFile)
    }

    /** Clears the active downloaded loader pointer and deletes its directory (rollback on failure). */
    fun rollbackDownloadedLoader(dataDir: String?, failed: StagedLoader?) {
        if (dataDir.isNullOrEmpty()) return
        runCatching {
            val root = loadersRoot(File(dataDir))
            File(root, ACTIVE_FILE_NAME).delete()
            if (failed != null) {
                failed.file.parentFile?.deleteRecursively()
                Log.w(TAG, "loader updater: rolled back ${failed.channel.id}/${failed.version}")
            }
        }
    }

    /** Schedules a background check and watches for live channel switches or Update button taps. */
    fun scheduleBackgroundCheck(
        dataDir: String?,
        runningChannel: Channel,
        runningVersion: String,
    ) {
        if (dataDir.isNullOrEmpty()) return
        val dir = File(dataDir)
        activeDataDir = dir
        activeRunningChannel = runningChannel
        activeRunningVersion = runningVersion

        installLiveTriggers(dir)

        val assetName = resolveAssetName(Build.SUPPORTED_ABIS) ?: run {
            Log.w(TAG, "loader updater: unsupported ABI (${Build.SUPPORTED_ABIS.joinToString()})")
            return
        }

        Thread(
            {
                try {
                    Thread.sleep(STARTUP_DELAY_MS)
                    runUpdateJob(dir, assetName, forceCheck = false, userInitiated = false)
                } catch (t: Throwable) {
                    Log.w(TAG, "loader updater: background check failed: ${t.message}")
                }
            },
            "sunposed-loader-updater",
        ).apply {
            isDaemon = true
            start()
        }
    }

    /** Triggers an immediate background download check (e.g. from Update tap or channel toggle). */
    fun triggerImmediateCheck(userInitiated: Boolean = true) {
        val dir = activeDataDir ?: return
        val assetName = resolveAssetName(Build.SUPPORTED_ABIS) ?: return
        Thread(
            {
                try {
                    runUpdateJob(dir, assetName, forceCheck = true, userInitiated = userInitiated)
                } catch (t: Throwable) {
                    Log.w(TAG, "loader updater: triggered check failed: ${t.message}")
                    if (userInitiated) {
                        showUpdateToast("Sunposed: Loader update check failed (${t.message})")
                    }
                }
            },
            "sunposed-loader-updater-now",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun runUpdateJob(
        dataDir: File,
        assetName: String,
        forceCheck: Boolean,
        userInitiated: Boolean,
    ) {
        if (!updateInFlight.compareAndSet(false, true)) {
            if (userInitiated) {
                showUpdateToast("Sunposed: Loader download already in progress...")
            }
            return
        }
        try {
            val result = checkAndUpdate(
                dataDir = dataDir,
                assetName = assetName,
                runningChannel = activeRunningChannel,
                runningVersion = activeRunningVersion,
                forceCheck = forceCheck,
            )
            if (result == null && userInitiated) {
                val channel = readChannel(dataDir)
                val staged = readActive(loadersRoot(dataDir))?.takeIf { it.channel == channel }
                if (staged != null && (channel != activeRunningChannel || staged.version != activeRunningVersion)) {
                    restartDiscord("Sunposed: Applying Sunbird ${staged.version} — restarting Discord...")
                } else if (channel != activeRunningChannel) {
                    restartDiscord("Sunposed: Switching to ${channel.id} — restarting Discord...")
                } else {
                    showUpdateToast("Sunposed: Sunbird loader is up to date ($activeRunningVersion)")
                }
            }
        } finally {
            updateInFlight.set(false)
        }
    }

    private fun installLiveTriggers(dataDir: File) {
        if (!watchersInstalled.compareAndSet(false, true)) return

        // 1. Watch files/phoenix/launcher.conf so toggling Stable <-> Prerelease in Sunbird's UI
        //    immediately downloads the selected channel's loader.
        runCatching {
            val phoenixDir = File(dataDir, "files/phoenix").apply { mkdirs() }
            val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
            val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                object : FileObserver(phoenixDir, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == "launcher.conf") {
                            Log.i(TAG, "loader updater: launcher.conf changed -> triggering update check")
                            triggerImmediateCheck(userInitiated = true)
                        }
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                object : FileObserver(phoenixDir.absolutePath, mask) {
                    override fun onEvent(event: Int, path: String?) {
                        if (path == "launcher.conf") {
                            Log.i(TAG, "loader updater: launcher.conf changed -> triggering update check")
                            triggerImmediateCheck(userInitiated = true)
                        }
                    }
                }
            }
            observer.startWatching()
            launcherConfObserver = observer
            Log.i(TAG, "loader updater: watching ${phoenixDir.absolutePath}/launcher.conf")
        }.onFailure {
            Log.w(TAG, "loader updater: failed to watch launcher.conf", it)
        }

        // 2. Intercept Sunbird's "Signed with another key, repatch Discord..." toast when the user
        //    taps Update in Sunbird's Updater UI, and kick off Sunposed's own in-app loader update.
        runCatching {
            XposedHelpers.findAndHookMethod(
                Toast::class.java,
                "makeText",
                Context::class.java,
                CharSequence::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val text = param.args[1]?.toString() ?: return
                        if (REPATCH_TOAST_MARKER in text) {
                            Log.i(TAG, "loader updater: intercepted Sunbird Update tap")
                            param.args[1] = "Sunposed: Downloading Sunbird loader update..."
                            triggerImmediateCheck(userInitiated = true)
                        }
                    }
                },
            )
            Log.i(TAG, "loader updater: hooked Toast.makeText for Sunbird Update button")
        }.onFailure {
            Log.w(TAG, "loader updater: failed to hook Toast.makeText", it)
        }

        // 3. Track the current resumed Activity so automatic restart launches from a foreground
        //    Activity (avoiding Android 12+ Background Activity Launch restrictions).
        runCatching {
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "onResume",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        resumedActivity = WeakReference(activity)
                    }
                },
            )
            XposedHelpers.findAndHookMethod(
                Activity::class.java,
                "onPause",
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val activity = param.thisObject as? Activity ?: return
                        if (resumedActivity?.get() === activity) {
                            resumedActivity = null
                        }
                    }
                },
            )
        }.onFailure {
            Log.w(TAG, "loader updater: failed to hook Activity lifecycle", it)
        }
    }

    internal fun checkAndUpdate(
        dataDir: File,
        assetName: String,
        runningChannel: Channel,
        runningVersion: String,
        forceCheck: Boolean = false,
    ): StagedLoader? {
        val channel = readChannel(dataDir)
        val root = loadersRoot(dataDir)
        val staged = readActive(root)?.takeIf { it.channel == channel }

        // Skip rate-limiting if the user just switched channels (e.g. stable <-> prerelease).
        val channelSwitched = channel != runningChannel
        if (!forceCheck && !channelSwitched && !shouldCheckNow(root)) {
            return null
        }
        recordCheckTimestamp(root)

        val manifestUrl = "${channel.baseUrl}version.json"
        val manifestText = httpGetText(manifestUrl)
        val manifest = parseManifest(manifestText, assetName) ?: run {
            Log.w(TAG, "loader updater: missing loader/CRC entry for $assetName in $manifestUrl")
            return null
        }

        // Already running or already staged for this exact channel + version?
        if (channel == runningChannel && manifest.loaderVersion == runningVersion) {
            return null
        }
        if (staged != null && staged.version == manifest.loaderVersion &&
            loaderFile(root, channel, manifest.loaderVersion).isFile
        ) {
            return null
        }
        if (channel == Channel.STABLE &&
            compareLoaderVersions(BuildConfig.LOADER_VERSION, manifest.loaderVersion) >= 0
        ) {
            if (runningChannel != Channel.STABLE) {
                File(root, ACTIVE_FILE_NAME).delete()
                Log.i(TAG, "loader updater: switched back to bundled stable/${BuildConfig.LOADER_VERSION}")
                restartDiscord("Sunposed: Switched to stable ${BuildConfig.LOADER_VERSION} — restarting Discord...")
            }
            return null
        }

        val targetFile = loaderFile(root, channel, manifest.loaderVersion)
        val targetDir = targetFile.parentFile ?: return null
        targetDir.mkdirs()
        val tmpFile = File(targetDir, "$LOADER_FILE_NAME.tmp")

        val downloadUrl = "${channel.baseUrl}plugins/$assetName"
        Log.i(TAG, "loader updater: downloading ${channel.id}/${manifest.loaderVersion} from $downloadUrl")

        val actualCrc = httpDownloadWithCrc32(downloadUrl, tmpFile)
        if (actualCrc != manifest.expectedCrc32) {
            tmpFile.delete()
            Log.e(
                TAG,
                "loader updater: CRC32 mismatch for ${manifest.loaderVersion} " +
                    "(expected=${manifest.expectedCrc32}, actual=$actualCrc)",
            )
            return null
        }

        val bytes = tmpFile.readBytes()
        if (!isValidLoaderElf(bytes)) {
            tmpFile.delete()
            Log.e(TAG, "loader updater: downloaded file failed ELF/marker check")
            return null
        }

        if (targetFile.exists()) targetFile.delete()
        if (!tmpFile.renameTo(targetFile)) {
            tmpFile.copyTo(targetFile, overwrite = true)
            tmpFile.delete()
        }
        targetFile.setReadable(true, true)

        writeActive(root, channel, manifest.loaderVersion)
        pruneOldLoaders(root, channel, manifest.loaderVersion)

        Log.i(TAG, "loader updater: staged ${channel.id}/${manifest.loaderVersion} (${targetFile.length()} bytes)")
        restartDiscord("Sunposed: Sunbird ${manifest.loaderVersion} ready — restarting Discord...")
        return StagedLoader(channel, manifest.loaderVersion, targetFile)
    }

    internal fun readChannel(dataDir: File): Channel {
        val conf = File(dataDir, "files/phoenix/launcher.conf")
        if (!conf.isFile) return Channel.STABLE
        val line = runCatching {
            conf.readLines(Charsets.UTF_8)
                .map(String::trim)
                .firstOrNull { it.startsWith("channel=") }
        }.getOrNull() ?: return Channel.STABLE
        return Channel.fromName(line.substringAfter("channel="))
    }

    internal fun resolveAssetName(supportedAbis: Array<String>): String? {
        for (abi in supportedAbis) {
            when (abi) {
                "arm64-v8a" -> return "libphoenix-android-arm64.so"
                "armeabi-v7a" -> return "libphoenix-android-armv7.so"
            }
        }
        return null
    }

    internal fun parseManifest(jsonText: String, assetName: String): Manifest? {
        return runCatching {
            val root = JSONObject(jsonText)
            val loader = root.optString("loader", "").trim()
            if (loader.isEmpty() || '/' in loader || ".." in loader) return null
            val crcs = root.optJSONObject("loader_crcs") ?: return null
            if (!crcs.has(assetName)) return null
            val crc = crcs.getLong(assetName) and 0xFFFF_FFFFL
            Manifest(loaderVersion = loader, expectedCrc32 = crc)
        }.getOrNull()
    }

    internal fun isValidLoaderElf(bytes: ByteArray): Boolean {
        if (bytes.size < ELF_MAGIC.size + VERSION_MARKER.size) return false
        for (i in ELF_MAGIC.indices) {
            if (bytes[i] != ELF_MAGIC[i]) return false
        }
        return indexOfBytes(bytes, VERSION_MARKER) >= 0
    }

    /**
     * Compares two Sunbird loader version strings (`YYYY.MM.DD.HHMM-<hash>`) chronologically by
     * their timestamp prefix. Returns >0 if `a` is newer than `b`, <0 if older, 0 if same
     * timestamp.
     */
    internal fun compareLoaderVersions(a: String, b: String): Int {
        if (a == b) return 0
        val aParts = a.substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
        val bParts = b.substringBefore('-').split('.').mapNotNull(String::toIntOrNull)
        if (aParts.size == 4 && bParts.size == 4) {
            for (i in 0 until 4) {
                val cmp = aParts[i].compareTo(bParts[i])
                if (cmp != 0) return cmp
            }
            return 0
        }
        return a.compareTo(b)
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun loadersRoot(dataDir: File): File = File(dataDir, "files/sunposed/loaders")

    private fun loaderFile(root: File, channel: Channel, version: String): File =
        File(File(File(root, channel.id), version), LOADER_FILE_NAME)

    private data class ActivePointer(val channel: Channel, val version: String)

    private fun readActive(root: File): ActivePointer? {
        val file = File(root, ACTIVE_FILE_NAME)
        if (!file.isFile) return null
        return runCatching {
            val lines = file.readLines(Charsets.UTF_8).map(String::trim).filter(String::isNotEmpty)
            if (lines.size < 2) return null
            val channel = Channel.fromName(lines[0])
            val version = lines[1]
            if ('/' in version || ".." in version) return null
            ActivePointer(channel, version)
        }.getOrNull()
    }

    private fun writeActive(root: File, channel: Channel, version: String) {
        root.mkdirs()
        val target = File(root, ACTIVE_FILE_NAME)
        val tmp = File(root, "$ACTIVE_FILE_NAME.tmp")
        tmp.writeText("${channel.id}\n$version\n", Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun shouldCheckNow(root: File): Boolean {
        val file = File(root, LAST_CHECK_FILE_NAME)
        if (!file.isFile) return true
        val last = runCatching { file.readText(Charsets.UTF_8).trim().toLong() }.getOrNull() ?: return true
        return (System.currentTimeMillis() - last) >= CHECK_INTERVAL_MS
    }

    private fun recordCheckTimestamp(root: File) {
        runCatching {
            root.mkdirs()
            File(root, LAST_CHECK_FILE_NAME).writeText("${System.currentTimeMillis()}\n", Charsets.UTF_8)
        }
    }

    private fun pruneOldLoaders(root: File, keepChannel: Channel, keepVersion: String) {
        runCatching {
            for (ch in Channel.entries) {
                val channelDir = File(root, ch.id)
                if (!channelDir.isDirectory) continue
                channelDir.listFiles()?.forEach { versionDir ->
                    if (ch != keepChannel || versionDir.name != keepVersion) {
                        versionDir.deleteRecursively()
                    }
                }
            }
        }
    }

    private fun httpGetText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "Sunposed/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code for $url")
            }
            return conn.inputStream.use { it.bufferedReader(Charsets.UTF_8).readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpDownloadWithCrc32(url: String, destination: File): Long {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("Cache-Control", "no-cache")
            setRequestProperty("User-Agent", "Sunposed/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code for $url")
            }
            val crc = CRC32()
            val buffer = ByteArray(32 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        crc.update(buffer, 0, read)
                    }
                }
            }
            return crc.value and 0xFFFF_FFFFL
        } finally {
            conn.disconnect()
        }
    }

    private fun restartDiscord(toastMessage: String) {
        if (!restarting.compareAndSet(false, true)) return
        Log.i(TAG, "loader updater: scheduling automatic Discord restart")
        showUpdateToast(toastMessage)
        Thread(
            {
                try {
                    Thread.sleep(1_000L)
                    Handler(Looper.getMainLooper()).post {
                        val activity = resumedActivity?.get()
                            ?.takeIf { !it.isFinishing && !it.isDestroyed }
                        if (activity == null) {
                            Log.i(TAG, "loader updater: Discord not in foreground; update will apply on next launch")
                            restarting.set(false)
                            return@post
                        }
                        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
                        val restart = launch?.component?.let(Intent::makeRestartActivityTask)
                            ?: launch?.apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            }
                        if (restart == null) {
                            Log.w(TAG, "loader updater: no launch intent found for ${activity.packageName}")
                            restarting.set(false)
                            return@post
                        }
                        try {
                            activity.startActivity(restart)
                        } catch (t: Throwable) {
                            Log.e(TAG, "loader updater: startActivity failed", t)
                            restarting.set(false)
                            return@post
                        }
                        // Exit immediately after the startActivity binder call so ActivityManager
                        // spawns a fresh process for the restarted task (matching Discord's own
                        // ProcessExit restart pattern).
                        Process.killProcess(Process.myPid())
                        Runtime.getRuntime().halt(0)
                    }
                } catch (t: Throwable) {
                    restarting.set(false)
                    Log.e(TAG, "loader updater: restart failed", t)
                }
            },
            "sunposed-restarter",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun currentApplication(): Application? = runCatching {
        val atClass = Class.forName("android.app.ActivityThread")
        atClass.getMethod("currentApplication").invoke(null) as? Application
    }.getOrNull()

    private fun showUpdateToast(message: String) {
        val app = currentApplication() ?: return
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }
}
