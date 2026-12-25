package dev.agentdroid

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

data class AvailableUpdate(
    val tagName: String,
    val versionName: String,
    val apkUrl: String,
    val apkName: String,
    val apkSizeBytes: Long,
    val sha256SumsUrl: String?,
    val releasePageUrl: String,
)

sealed class UpdateInstallState {
    data class Downloading(val percent: Int) : UpdateInstallState()
    object Verifying : UpdateInstallState()
    object Installing : UpdateInstallState()
    object NeedsUnknownSourcesPermission : UpdateInstallState()
    data class Failed(val message: String, val releasePageUrl: String) : UpdateInstallState()
}

/**
 * Pure-platform GitHub Releases updater modeled after Kymo's update banner, upgraded with
 * in-app HTTPS download, ZIP/SHA-256 verification, and native `PackageInstaller` in-place
 * updates so API keys, encrypted memories, and Accessibility permissions remain intact.
 */
object AppUpdater {
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/SiddiqUnknown/AgentDroid/releases/latest"
    const val DEFAULT_RELEASE_PAGE_URL = "https://github.com/SiddiqUnknown/AgentDroid/releases/latest"
    const val ACTION_INSTALL_UPDATE_RESULT = "dev.agentdroid.action.INSTALL_UPDATE_RESULT"

    private const val REQ_INSTALL_RESULT = 2042
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_JSON_BYTES = 256 * 1024
    private const val MAX_SUMS_BYTES = 16 * 1024
    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5

    private val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    private val SHA256_LINE_REGEX = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")
    private val BUILD_TAG_REGEX = Regex("""^build-(\d+)$""", RegexOption.IGNORE_CASE)
    private val VERSION_TAG_REGEX = Regex("""^v?(\d+(?:\.\d+)*)(?:[-_]?r(\d+(?:\.\d+)*))?$""", RegexOption.IGNORE_CASE)

    fun isAllowedUpdateUrl(rawUrl: String): Boolean {
        val uri = try {
            URI(rawUrl.trim())
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return scheme == "https" && host in ALLOWED_HOSTS
    }

    fun parseVersionTuple(raw: String): List<Int>? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        BUILD_TAG_REGEX.matchEntire(clean)?.let { m ->
            return m.groupValues[1].toIntOrNull()?.let { listOf(it) }
        }
        val match = VERSION_TAG_REGEX.matchEntire(clean) ?: return null
        val mainParts = match.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
        if (mainParts.isEmpty()) return null
        val revGroup = match.groupValues[2]
        return if (revGroup.isNotEmpty()) {
            val revParts = revGroup.split('.').mapNotNull { it.toIntOrNull() }
            if (revParts.isEmpty()) mainParts else mainParts + revParts
        } else {
            mainParts
        }
    }

    fun compareVersions(remoteTag: String, currentVersionName: String): Int {
        val remote = parseVersionTuple(remoteTag) ?: return 0
        val current = parseVersionTuple(currentVersionName) ?: return 0
        val maxLen = maxOf(remote.size, current.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (r != c) return r.compareTo(c)
        }
        return 0
    }

    fun parseReleaseJson(rawJson: String, currentVersionName: String): AvailableUpdate? {
        val root = try {
            JSONObject(rawJson)
        } catch (_: Exception) {
            return null
        }
        if (root.optBoolean("draft", false) || root.optBoolean("prerelease", false)) {
            return null
        }
        val tagName = root.optString("tag_name", "").trim()
        if (tagName.isEmpty() || compareVersions(tagName, currentVersionName) <= 0) {
            return null
        }

        val assets = root.optJSONArray("assets") ?: return null
        var fallbackApk: AvailableUpdate? = null
        var preferredApkName = ""
        var preferredApkUrl = ""
        var preferredApkSize = 0L
        var sha256SumsUrl: String? = null

        val rawHtmlUrl = root.optString("html_url", "").trim()
        val releasePageUrl = if (isAllowedUpdateUrl(rawHtmlUrl)) rawHtmlUrl else DEFAULT_RELEASE_PAGE_URL

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").trim()
            val url = asset.optString("browser_download_url", "").trim()
            val size = asset.optLong("size", 0L).coerceAtLeast(0L)
            if (name.isEmpty() || !isAllowedUpdateUrl(url)) continue

            val low = name.lowercase(Locale.ROOT)
            if (low == "sha256sums.txt" || low.endsWith("sha256sums.txt")) {
                sha256SumsUrl = url
            } else if (low.endsWith(".apk")) {
                val isOfflineOrFixture = low.contains("offline") || low.contains("fixture")
                if (!isOfflineOrFixture && preferredApkUrl.isEmpty()) {
                    preferredApkName = name
                    preferredApkUrl = url
                    preferredApkSize = size
                } else if (!isOfflineOrFixture && fallbackApk == null) {
                    fallbackApk = AvailableUpdate(
                        tagName = tagName,
                        versionName = tagName.removePrefix("v").removePrefix("V"),
                        apkUrl = url,
                        apkName = name,
                        apkSizeBytes = size,
                        sha256SumsUrl = null,
                        releasePageUrl = releasePageUrl,
                    )
                }
            }
        }

        if (preferredApkUrl.isNotEmpty()) {
            return AvailableUpdate(
                tagName = tagName,
                versionName = tagName.removePrefix("v").removePrefix("V"),
                apkUrl = preferredApkUrl,
                apkName = preferredApkName,
                apkSizeBytes = preferredApkSize,
                sha256SumsUrl = sha256SumsUrl,
                releasePageUrl = releasePageUrl,
            )
        }
        return fallbackApk?.copy(sha256SumsUrl = sha256SumsUrl)
    }

    fun parseExpectedSha256(sumsText: String, targetFileName: String): String? {
        val targetBase = targetFileName.substringAfterLast('/').lowercase(Locale.ROOT)
        if (targetBase.isEmpty()) return null
        for (rawLine in sumsText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val m = SHA256_LINE_REGEX.matchEntire(line) ?: continue
            val digest = m.groupValues[1].lowercase(Locale.ROOT)
            val filePart = m.groupValues[2].trim().substringAfterLast('/').lowercase(Locale.ROOT)
            if (filePart == targetBase) {
                return digest
            }
        }
        return null
    }

    fun isZipMagic(header: ByteArray): Boolean =
        header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() &&
            header[3] == 0x04.toByte()

    fun readInstalledVersionName(context: Context): String = try {
        @Suppress("DEPRECATION")
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        info.versionName?.trim().orEmpty().ifEmpty { "0.0.0" }
    } catch (_: Exception) {
        "0.0.0"
    }

    fun checkLatestReleaseSync(currentVersionName: String): AvailableUpdate? {
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) return null
        var conn: HttpsURLConnection? = null
        return try {
            conn = openValidatedHttpsConnection(
                initialUrl = LATEST_RELEASE_API_URL,
                accept = "application/vnd.github+json",
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = CONNECT_TIMEOUT_MS,
            )
            if (conn.responseCode != 200) return null
            val body = readBoundedText(conn, MAX_JSON_BYTES) ?: return null
            parseReleaseJson(body, currentVersionName)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    fun downloadAndCommitInstall(
        context: Context,
        update: AvailableUpdate,
        onProgress: (UpdateInstallState) -> Unit,
    ) {
        if (SessionFactory.IS_OFFLINE_TEST_VARIANT) {
            onProgress(UpdateInstallState.Failed("Pembaruan nonaktif pada varian offline.", update.releasePageUrl))
            return
        }
        if (!isAllowedUpdateUrl(update.apkUrl)) {
            onProgress(UpdateInstallState.Failed("URL pembaruan tidak dipercaya.", update.releasePageUrl))
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            onProgress(UpdateInstallState.NeedsUnknownSourcesPermission)
            return
        }

        val updatesDir = File(context.cacheDir, "updates").apply {
            if (exists()) listFiles()?.forEach { it.delete() } else mkdirs()
        }
        val apkFile = File(updatesDir, "pending_update.apk")
        var sessionId = -1
        var installerConn: HttpsURLConnection? = null

        try {
            val expectedSha256 = fetchExpectedSha256IfAvailable(update)

            installerConn = openValidatedHttpsConnection(
                initialUrl = update.apkUrl,
                accept = "application/octet-stream",
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            )
            if (installerConn.responseCode != 200) {
                onProgress(
                    UpdateInstallState.Failed(
                        "Server mengembalikan HTTP ${installerConn.responseCode}.",
                        update.releasePageUrl,
                    ),
                )
                return
            }

            val totalBytes = if (installerConn.contentLengthLong > 0L) {
                installerConn.contentLengthLong
            } else {
                update.apkSizeBytes
            }
            if (totalBytes > MAX_APK_BYTES) {
                onProgress(UpdateInstallState.Failed("Ukuran APK melebihi batas aman.", update.releasePageUrl))
                return
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReportedPercent = -1
            val magic = ByteArray(4)
            var magicRead = 0
            val buf = ByteArray(16 * 1024)

            installerConn.inputStream.use { input ->
                FileOutputStream(apkFile).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (magicRead < 4) {
                            val take = minOf(4 - magicRead, n)
                            System.arraycopy(buf, 0, magic, magicRead, take)
                            magicRead += take
                            if (magicRead == 4 && !isZipMagic(magic)) {
                                onProgress(
                                    UpdateInstallState.Failed(
                                        "File unduhan bukan APK valid.",
                                        update.releasePageUrl,
                                    ),
                                )
                                return
                            }
                        }
                        downloaded += n
                        if (downloaded > MAX_APK_BYTES) {
                            onProgress(UpdateInstallState.Failed("Ukuran APK melebihi batas aman.", update.releasePageUrl))
                            return
                        }
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPercent && (pct - lastReportedPercent >= 2 || pct == 100)) {
                                lastReportedPercent = pct
                                onProgress(UpdateInstallState.Downloading(pct))
                            }
                        }
                    }
                }
            }

            if (magicRead < 4 || !isZipMagic(magic) || downloaded == 0L) {
                onProgress(UpdateInstallState.Failed("Unduhan tidak lengkap atau rusak.", update.releasePageUrl))
                return
            }

            onProgress(UpdateInstallState.Verifying)
            val actualSha256 = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            if (expectedSha256 != null && actualSha256 != expectedSha256) {
                onProgress(
                    UpdateInstallState.Failed(
                        "Verifikasi SHA-256 gagal. Coba unduh ulang.",
                        update.releasePageUrl,
                    ),
                )
                return
            }

            onProgress(UpdateInstallState.Installing)
            val pkgInstaller = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(downloaded)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                }
            }
            sessionId = pkgInstaller.createSession(params)
            pkgInstaller.openSession(sessionId).use { session ->
                FileInputStream(apkFile).use { input ->
                    session.openWrite("agentdroid_update.apk", 0, downloaded).use { out ->
                        val copyBuf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(copyBuf)
                            if (n <= 0) break
                            out.write(copyBuf, 0, n)
                        }
                        session.fsync(out)
                    }
                }
                val callbackIntent = Intent(context, MainActivity::class.java).apply {
                    action = ACTION_INSTALL_UPDATE_RESULT
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getActivity(context, REQ_INSTALL_RESULT, callbackIntent, flags)
                session.commit(pendingIntent.intentSender)
                sessionId = -1
            }
        } catch (e: Exception) {
            if (sessionId >= 0) {
                try {
                    context.packageManager.packageInstaller.abandonSession(sessionId)
                } catch (_: Exception) {
                }
            }
            onProgress(
                UpdateInstallState.Failed(
                    e.message?.take(120)?.ifBlank { null } ?: "Gagal memasang pembaruan.",
                    update.releasePageUrl,
                ),
            )
        } finally {
            installerConn?.disconnect()
            try {
                apkFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun fetchExpectedSha256IfAvailable(update: AvailableUpdate): String? {
        val sumsUrl = update.sha256SumsUrl ?: return null
        if (!isAllowedUpdateUrl(sumsUrl)) return null
        var conn: HttpsURLConnection? = null
        return try {
            conn = openValidatedHttpsConnection(
                initialUrl = sumsUrl,
                accept = "text/plain",
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = CONNECT_TIMEOUT_MS,
            )
            if (conn.responseCode != 200) return null
            val body = readBoundedText(conn, MAX_SUMS_BYTES) ?: return null
            parseExpectedSha256(body, update.apkName)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun openValidatedHttpsConnection(
        initialUrl: String,
        accept: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpsURLConnection {
        var currentUrl = initialUrl.trim()
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedUpdateUrl(currentUrl)) {
                throw SecurityException("Untrusted update URL host")
            }
            val conn = (URL(currentUrl).openConnection() as? HttpsURLConnection)
                ?: throw SecurityException("Update connection must use HTTPS")
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", accept)
            conn.setRequestProperty("User-Agent", "AgentDroid-Updater")

            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = conn.getHeaderField("Location")?.trim().orEmpty()
                conn.disconnect()
                if (location.isEmpty()) {
                    throw IllegalStateException("Redirect without Location header")
                }
                val resolved = URI(currentUrl).resolve(location).toString()
                if (!isAllowedUpdateUrl(resolved)) {
                    throw SecurityException("Redirected to untrusted update host")
                }
                currentUrl = resolved
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects while fetching update")
    }

    private fun readBoundedText(conn: HttpsURLConnection, maxBytes: Int): String? {
        conn.inputStream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                if (out.size() + n > maxBytes) return null
                out.write(buf, 0, n)
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }
}
