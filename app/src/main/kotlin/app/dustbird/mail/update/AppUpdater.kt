package app.dustbird.mail.update

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import app.dustbird.mail.MailApplication
import app.dustbird.mail.data.SettingsRepository
import app.dustbird.mail.sync.MailNotifier
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val size: Long,
    val digest: String?,
)

data class ReleaseInfo(
    val version: String,
    val title: String,
    val notes: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
)

enum class UpdateFailure {
    NETWORK,
    INVALID_RELEASE,
    CHECKSUM_MISMATCH,
    SIGNATURE_MISMATCH,
    DOWNGRADE,
    PERMISSION_REQUIRED,
    INSTALL_FAILED,
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val release: ReleaseInfo) : UpdateState
    data class Downloading(val release: ReleaseInfo, val downloadedBytes: Long, val totalBytes: Long) : UpdateState
    data class Verifying(val release: ReleaseInfo) : UpdateState
    data class Installing(val release: ReleaseInfo) : UpdateState
    data class Installed(val version: String) : UpdateState
    data class Failed(val reason: UpdateFailure, val release: ReleaseInfo? = null) : UpdateState
}

object AppUpdatePolicy {
    const val LATEST_RELEASE_URL = "https://api.github.com/repos/yldst-dev/dustbird-mail/releases/latest"
    const val MAX_APK_BYTES = 200L * 1024 * 1024
    const val MAX_RELEASE_JSON_BYTES = 1024 * 1024
    const val MAX_REDIRECTS = 5
    private val versionRegex = Regex("^v?(\\d{1,4})\\.(\\d{1,5})\\.(\\d{1,6})$")
    private val sha256Regex = Regex("^sha256:([0-9a-fA-F]{64})$")

    fun parseVersion(raw: String): List<Int>? {
        val match = versionRegex.matchEntire(raw.trim()) ?: return null
        return listOf(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
    }

    fun normalizeVersion(raw: String): String? = parseVersion(raw)?.joinToString(".")

    fun isNewer(current: String, candidate: String): Boolean {
        val cur = parseVersion(current) ?: return false
        val next = parseVersion(candidate) ?: return false
        for (index in 0..2) {
            if (next[index] != cur[index]) return next[index] > cur[index]
        }
        return false
    }

    fun isAllowedUrl(url: String): Boolean {
        val uri = try {
            URI(url.trim())
        } catch (_: Exception) {
            return false
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val host = uri.host?.lowercase() ?: return false
        return host == "api.github.com" || host == "github.com" || host.endsWith(".githubusercontent.com")
    }

    fun parseDigest(raw: String?): String? {
        val text = raw?.trim() ?: return null
        return sha256Regex.matchEntire(text)?.groupValues?.get(1)?.lowercase()
    }

    fun selectApkAsset(assets: List<ReleaseAsset>): ReleaseAsset? =
        assets.firstOrNull { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) &&
                asset.size in 1..MAX_APK_BYTES &&
                isAllowedUrl(asset.downloadUrl)
        }

    fun summarizeNotes(body: String): String =
        body.replace("\r\n", "\n")
            .substringBefore("\n---")
            .trim()
            .take(800)

    fun parseRelease(
        tagName: String,
        name: String,
        body: String,
        draft: Boolean,
        prerelease: Boolean,
        assets: List<ReleaseAsset>,
    ): ReleaseInfo? {
        if (draft || prerelease) return null
        val version = normalizeVersion(tagName) ?: return null
        val apk = selectApkAsset(assets) ?: return null
        val sha256 = parseDigest(apk.digest)
        return ReleaseInfo(
            version = version,
            title = name.trim().ifBlank { version }.take(80),
            notes = summarizeNotes(body),
            apkUrl = apk.downloadUrl,
            apkSize = apk.size,
            sha256 = sha256,
        )
    }

    fun parseReleaseJson(json: JSONObject): ReleaseInfo? {
        val rawAssets = json.optJSONArray("assets")
        val assets = if (rawAssets == null) {
            emptyList()
        } else {
            (0 until rawAssets.length()).mapNotNull { index ->
                val item = rawAssets.optJSONObject(index) ?: return@mapNotNull null
                ReleaseAsset(
                    name = item.optString("name"),
                    downloadUrl = item.optString("browser_download_url"),
                    size = item.optLong("size", 0L),
                    digest = if (item.isNull("digest")) null else item.optString("digest"),
                )
            }
        }
        return parseRelease(
            tagName = json.optString("tag_name"),
            name = json.optString("name"),
            body = json.optString("body"),
            draft = json.optBoolean("draft", false),
            prerelease = json.optBoolean("prerelease", false),
            assets = assets,
        )
    }
}

class AppUpdater(
    private val context: Context,
    private val settings: SettingsRepository,
    private val notifier: MailNotifier,
    private val releaseUrl: String = AppUpdatePolicy.LATEST_RELEASE_URL,
) {
    private val mutex = Mutex()
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    @Volatile
    private var activeRelease: ReleaseInfo? = null

    private val updatesDir: File get() = File(context.cacheDir, "updates")

    fun cleanupCachedApks() {
        runCatching {
            updatesDir.listFiles()?.forEach { it.delete() }
        }
    }

    suspend fun check(notifyIfNew: Boolean = false): ReleaseInfo? = mutex.withLock {
        val previous = _state.value
        if (previous is UpdateState.Downloading || previous is UpdateState.Verifying || previous is UpdateState.Installing) {
            return activeRelease
        }
        if (!notifyIfNew) _state.value = UpdateState.Checking
        val currentVersion = installedVersionName()
        val fetched = try {
            withContext(Dispatchers.IO) { fetchLatestRelease(currentVersion) }
        } catch (_: Exception) {
            if (!notifyIfNew) _state.value = UpdateState.Failed(UpdateFailure.NETWORK, activeRelease)
            return null
        }
        if (fetched == null) {
            if (!notifyIfNew) _state.value = UpdateState.Failed(UpdateFailure.INVALID_RELEASE, activeRelease)
            return null
        }
        if (!AppUpdatePolicy.isNewer(currentVersion, fetched.version)) {
            activeRelease = null
            notifier.clearUpdateAvailable()
            if (!notifyIfNew) _state.value = UpdateState.UpToDate
            return null
        }
        activeRelease = fetched
        _state.value = UpdateState.Available(fetched)
        if (notifyIfNew) {
            val lastNotified = settings.lastNotifiedUpdateVersion.first()
            if (lastNotified != fetched.version) {
                settings.setLastNotifiedUpdateVersion(fetched.version)
                notifier.updateAvailable(fetched.version)
            }
        }
        fetched
    }

    suspend fun downloadAndInstall(release: ReleaseInfo) {
        mutex.withLock {
            activeRelease = release
            if (!canInstall(context)) {
                _state.value = UpdateState.Failed(UpdateFailure.PERMISSION_REQUIRED, release)
                return
            }
            if (!AppUpdatePolicy.isAllowedUrl(release.apkUrl)) {
                _state.value = UpdateState.Failed(UpdateFailure.INVALID_RELEASE, release)
                return
            }
            val target = File(updatesDir.apply { mkdirs() }, "dustbird-${release.version}.apk")
            _state.value = UpdateState.Downloading(release, 0L, release.apkSize)
            val actualSha256 = try {
                withContext(Dispatchers.IO) { downloadApk(release, target) }
            } catch (_: Exception) {
                runCatching { target.delete() }
                _state.value = UpdateState.Failed(UpdateFailure.NETWORK, release)
                return
            }
            _state.value = UpdateState.Verifying(release)
            val verification = withContext(Dispatchers.IO) { verifyApk(release, target, actualSha256) }
            if (verification != null) {
                runCatching { target.delete() }
                _state.value = UpdateState.Failed(verification, release)
                return
            }
            _state.value = UpdateState.Installing(release)
            val committed = withContext(Dispatchers.IO) { commitInstallSession(target) }
            if (!committed) {
                runCatching { target.delete() }
                _state.value = UpdateState.Failed(UpdateFailure.INSTALL_FAILED, release)
            }
        }
    }

    fun onInstallResult(status: Int, confirmationIntent: Intent?) {
        val release = activeRelease
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirmationIntent == null) {
                    cleanupCachedApks()
                    _state.value = UpdateState.Failed(UpdateFailure.INSTALL_FAILED, release)
                    return
                }
                val launch = Intent(confirmationIntent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(launch)
                } catch (_: Exception) {
                    cleanupCachedApks()
                    _state.value = UpdateState.Failed(UpdateFailure.INSTALL_FAILED, release)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                cleanupCachedApks()
                notifier.clearUpdateAvailable()
                _state.value = UpdateState.Installed(release?.version.orEmpty())
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                cleanupCachedApks()
                _state.value = if (release != null) UpdateState.Available(release) else UpdateState.Idle
            }
            else -> {
                cleanupCachedApks()
                _state.value = UpdateState.Failed(UpdateFailure.INSTALL_FAILED, release)
            }
        }
    }

    private fun fetchLatestRelease(currentVersion: String): ReleaseInfo? {
        if (!AppUpdatePolicy.isAllowedUrl(releaseUrl)) throw IOException("Blocked update URL")
        val connection = openAllowedConnection(releaseUrl, currentVersion, accept = "application/vnd.github+json")
        return try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Release check failed: HTTP $status")
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(8192)
                val out = StringBuilder()
                while (out.length < AppUpdatePolicy.MAX_RELEASE_JSON_BYTES) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    out.append(buffer, 0, count)
                }
                out.toString()
            }
            try {
                AppUpdatePolicy.parseReleaseJson(JSONObject(text))
            } catch (_: JSONException) {
                null
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadApk(release: ReleaseInfo, target: File): String {
        val temp = File(target.parentFile, "${target.name}.part")
        val connection = openAllowedConnection(release.apkUrl, installedVersionName(), accept = "application/octet-stream")
        try {
            val status = connection.responseCode
            if (status !in 200..299) throw IOException("Download failed: HTTP $status")
            val contentLength = connection.contentLengthLong.takeIf { it > 0L } ?: release.apkSize
            if (contentLength > AppUpdatePolicy.MAX_APK_BYTES) throw IOException("APK exceeds size limit")
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReport = 0L
            connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        downloaded += count
                        if (downloaded > AppUpdatePolicy.MAX_APK_BYTES) throw IOException("APK exceeds size limit")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        if (downloaded - lastReport >= PROGRESS_STEP_BYTES || downloaded == contentLength) {
                            lastReport = downloaded
                            _state.value = UpdateState.Downloading(release, downloaded, contentLength)
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            if (!temp.renameTo(target)) throw IOException("Could not save APK")
            return digest.digest().joinToString("") { "%02x".format(it) }
        } catch (error: Exception) {
            runCatching { temp.delete() }
            throw error
        } finally {
            connection.disconnect()
        }
    }

    private fun openAllowedConnection(initialUrl: String, version: String, accept: String): HttpURLConnection {
        var current = initialUrl
        repeat(AppUpdatePolicy.MAX_REDIRECTS + 1) {
            if (!AppUpdatePolicy.isAllowedUrl(current)) throw IOException("Disallowed redirect host")
            val connection = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", "Dustbird/$version")
            }
            val code = connection.responseCode
            if (code in 300..399) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) throw IOException("Redirect without Location")
                current = URI(current).resolve(location).toString()
            } else {
                return connection
            }
        }
        throw IOException("Too many redirects")
    }

    private fun verifyApk(release: ReleaseInfo, apkFile: File, actualSha256: String): UpdateFailure? {
        val expectedSha256 = release.sha256
        if (expectedSha256 != null && !MessageDigest.isEqual(expectedSha256.toByteArray(), actualSha256.toByteArray())) {
            return UpdateFailure.CHECKSUM_MISMATCH
        }
        val archiveInfo = readArchivePackageInfo(apkFile) ?: return UpdateFailure.SIGNATURE_MISMATCH
        if (archiveInfo.packageName != context.packageName) return UpdateFailure.SIGNATURE_MISMATCH
        val currentInfo = readInstalledPackageInfo() ?: return UpdateFailure.SIGNATURE_MISMATCH
        if (archiveInfo.longVersionCode <= currentInfo.longVersionCode) return UpdateFailure.DOWNGRADE
        val expectedCerts = signingDigests(currentInfo)
        val archiveCerts = signingDigests(archiveInfo)
        if (expectedCerts.isEmpty() || expectedCerts != archiveCerts) return UpdateFailure.SIGNATURE_MISMATCH
        return null
    }

    private fun commitInstallSession(apkFile: File): Boolean {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkFile.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setRequestUpdateOwnership(true)
            }
        }
        var sessionId = -1
        return try {
            sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("dustbird-update", 0, apkFile.length()).use { out ->
                    apkFile.inputStream().use { input ->
                        input.copyTo(out)
                    }
                    session.fsync(out)
                }
                val callback = Intent(context, UpdateInstallReceiver::class.java)
                    .setAction(UpdateInstallReceiver.ACTION_INSTALL_RESULT)
                val pending = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callback,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(pending.intentSender)
            }
            true
        } catch (_: Exception) {
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            false
        }
    }

    private fun installedVersionName(): String =
        readInstalledPackageInfo()?.versionName.orEmpty().ifBlank { "0.0.0" }

    @Suppress("DEPRECATION")
    private fun readInstalledPackageInfo(): PackageInfo? = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull()

    @Suppress("DEPRECATION")
    private fun readArchivePackageInfo(apkFile: File): PackageInfo? = runCatching {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong()))
        } else {
            pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        }
    }.getOrNull()

    private fun signingDigests(info: PackageInfo): Set<String> {
        val signingInfo = info.signingInfo ?: return emptySet()
        val signatures = signingInfo.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: signingInfo.signingCertificateHistory
        if (signatures.isNullOrEmpty()) return emptySet()
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val PROGRESS_STEP_BYTES = 128 * 1024L

        fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

        fun openInstallPermissionSettings(context: Context) {
            try {
                context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri()))
            } catch (_: ActivityNotFoundException) {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()))
            }
        }
    }
}

class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INSTALL_RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val confirm = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
        (context.applicationContext as MailApplication).container.updater.onInstallResult(status, confirm)
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "app.dustbird.mail.action.UPDATE_INSTALL_RESULT"
    }
}
