package de.alaze.haextendedalarmclock.ota

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import de.alaze.haextendedalarmclock.BuildConfig
import de.alaze.haextendedalarmclock.model.OtaConfig
import de.alaze.haextendedalarmclock.util.AlarmLog
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class OtaReleaseInfo(
    val versionName: String,
    val downloadUrl: String,
    val assetName: String,
    val isNewer: Boolean,
    val isDirectUrl: Boolean,
    val useGithubAssetAccept: Boolean
)

/**
 * Pure Kotlin semantic version comparator for GitHub release tags (e.g. "v1.2.3" vs "1.0.5").
 */
object OtaVersionComparator {

    fun normalize(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')

    fun parseParts(raw: String): List<Int> =
        normalize(raw)
            .split('.')
            .mapNotNull { it.trim().toIntOrNull() }

    /**
     * Returns true if [remoteVersion] is strictly newer than [currentVersion].
     */
    fun isNewer(remoteVersion: String, currentVersion: String): Boolean {
        val remote = parseParts(remoteVersion)
        val current = parseParts(currentVersion)
        if (remote.isEmpty() || current.isEmpty()) return false
        val maxLen = maxOf(remote.size, current.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }
}

/**
 * Handles OTA update checks (GitHub Releases API or direct APK URL) and secure APK download +
 * PackageInstaller launch via FileProvider.
 */
class OtaUpdateManager(context: Context) {

    private val appContext = context.applicationContext

    fun checkForUpdate(
        config: OtaConfig,
        currentVersion: String = BuildConfig.VERSION_NAME
    ): Result<OtaReleaseInfo> = runCatching {
        if (config.directApkUrl.isNotBlank()) {
            val url = config.directApkUrl.trim()
            val name = url.substringAfterLast('/').ifBlank { "update.apk" }
            return@runCatching OtaReleaseInfo(
                versionName = "Direkt-URL",
                downloadUrl = url,
                assetName = name,
                isNewer = true,
                isDirectUrl = true,
                useGithubAssetAccept = false
            )
        }

        val repo = config.githubRepo.trim()
        require(repo.isNotBlank()) { "Kein GitHub-Repository oder Direkt-URL für OTA konfiguriert" }

        val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
        val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "HA-Extended-Alarm-Clock/${BuildConfig.VERSION_NAME}")
            if (config.githubToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${config.githubToken.trim()}")
            }
        }

        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()
            ?.use { it.readText() }
            .orEmpty()
        conn.disconnect()

        if (code == 404) {
            throw IllegalStateException(
                if (config.githubToken.isBlank()) {
                    "Release nicht gefunden (404). Für private Repos bitte GitHub-Token via SET_OTA setzen oder Release-Tag v* erstellen."
                } else {
                    "Noch kein GitHub-Release (Tag v*) in $repo gefunden."
                }
            )
        }
        if (code !in 200..299) {
            throw IllegalStateException("GitHub-API Fehler HTTP $code")
        }

        val json = JSONObject(body)
        val tagName = json.optString("tag_name", "").ifBlank { json.optString("name", "") }
        val assets = json.optJSONArray("assets")
            ?: throw IllegalStateException("Release $tagName enthält keine Dateien")

        var apkDownloadUrl: String? = null
        var apkName = "update.apk"
        var useApiAsset = false

        for (i in 0 until assets.length()) {
            val asset = assets.getJSONObject(i)
            val name = asset.optString("name", "")
            if (name.endsWith(".apk", ignoreCase = true)) {
                apkName = name
                if (config.githubToken.isNotBlank()) {
                    // Private repos require fetching via the API asset URL with octet-stream
                    apkDownloadUrl = asset.optString("url", "").ifBlank {
                        asset.optString("browser_download_url", "")
                    }
                    useApiAsset = apkDownloadUrl.contains("api.github.com")
                } else {
                    apkDownloadUrl = asset.optString("browser_download_url", "")
                    useApiAsset = false
                }
                break
            }
        }

        val finalUrl = apkDownloadUrl?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kein .apk-Anhang im Release $tagName gefunden")

        val newer = OtaVersionComparator.isNewer(tagName, currentVersion)
        AlarmLog.i("OTA-Prüfung: aktuell=$currentVersion, remote=$tagName, newer=$newer, asset=$apkName")

        OtaReleaseInfo(
            versionName = OtaVersionComparator.normalize(tagName),
            downloadUrl = finalUrl,
            assetName = apkName,
            isNewer = newer,
            isDirectUrl = false,
            useGithubAssetAccept = useApiAsset
        )
    }

    fun downloadApk(
        config: OtaConfig,
        release: OtaReleaseInfo,
        onProgress: (Int) -> Unit = {}
    ): Result<File> = runCatching {
        val updateDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
        updateDir.listFiles()?.forEach { it.delete() }
        val outFile = File(updateDir, "ha-alarm-update.apk")

        var currentUrl = release.downloadUrl
        var redirects = 0
        var conn: HttpURLConnection

        while (true) {
            val isGithubApi = currentUrl.startsWith("https://api.github.com/", ignoreCase = true)
            conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "HA-Extended-Alarm-Clock/${BuildConfig.VERSION_NAME}")
                if (isGithubApi && release.useGithubAssetAccept) {
                    setRequestProperty("Accept", "application/octet-stream")
                }
                // SECURITY: Only send GitHub token to api.github.com, never to redirected CDN/S3 hosts
                if (isGithubApi && config.githubToken.isNotBlank()) {
                    setRequestProperty("Authorization", "Bearer ${config.githubToken.trim()}")
                }
            }

            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank() || redirects >= 5) {
                    throw IllegalStateException("Ungültige Weiterleitung beim APK-Download (HTTP $code)")
                }
                currentUrl = loc
                redirects++
                continue
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("APK-Download fehlgeschlagen (HTTP $code)")
            }
            break
        }

        val totalBytes = conn.contentLengthLong
        var downloaded = 0L
        var lastReportedPct = -1

        try {
            conn.inputStream.use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        // Verify valid ZIP/APK magic header (PK\x03\x04)
        require(outFile.exists() && outFile.length() > 10_000L) {
            "Heruntergeladene Datei ist zu klein oder leer"
        }
        val header = ByteArray(4)
        outFile.inputStream().use { it.read(header) }
        require(
            header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        ) {
            outFile.delete()
            "Heruntergeladene Datei ist keine gültige APK-Datei"
        }

        onProgress(100)
        AlarmLog.i("OTA-APK heruntergeladen: ${outFile.absolutePath} (${outFile.length()} Bytes)")
        outFile
    }

    fun launchInstaller(apkFile: File): Result<Unit> = runCatching {
        val contentUri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        appContext.startActivity(installIntent)
        AlarmLog.i("Android-Paketinstaller für OTA-Update gestartet")
    }
}
