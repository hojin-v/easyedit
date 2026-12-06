package com.collector.videoeditor.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import com.collector.videoeditor.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class AppReleaseInfo(
    val versionName: String,
    val versionCode: Int,
    val updatedDateKo: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long
)

/**
 * Checks GitHub Releases (`hojin-v/easyedit`) for newer signed APKs, downloads with live progress,
 * and launches Android's native package installer via FileProvider.
 */
object AppUpdater {
    private const val TAG = "AppUpdater"
    private const val LATEST_API = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases/latest"

    suspend fun checkForUpdate(): AppReleaseInfo? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "EasyEdit/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode != 200) {
                Log.w(TAG, "GitHub release check HTTP ${conn.responseCode}")
                return@withContext null
            }
            val bodyStr = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(bodyStr)
            val tag = json.optString("tag_name", "").removePrefix("v").trim()
            if (tag.isEmpty()) return@withContext null

            val body = json.optString("body", "")
            val parsedCode = Regex("versionCode\\D+(\\d+)", RegexOption.IGNORE_CASE)
                .find(body)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0

            val publishedRaw = json.optString("published_at", "")
            val updatedDateKo = Regex("갱신일\\**:?\\s*([^\\n\\r]+)")
                .find(body)?.groupValues?.getOrNull(1)?.trim()
                ?: formatIsoToKst(publishedRaw)

            val assets = json.optJSONArray("assets") ?: return@withContext null
            var apkUrl: String? = null
            var apkSize = 0L
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                val name = a.optString("name", "")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url", "")
                    apkSize = a.optLong("size", 0L)
                    break
                }
            }
            if (apkUrl.isNullOrBlank()) return@withContext null

            val isNewer = when {
                parsedCode > 0 && parsedCode != BuildConfig.VERSION_CODE -> parsedCode > BuildConfig.VERSION_CODE
                else -> compareVersionNames(tag, BuildConfig.VERSION_NAME) > 0
            }
            Log.i(
                TAG,
                "Release check: current=v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE}), " +
                    "latest=v$tag($parsedCode), isNewer=$isNewer"
            )
            if (!isNewer) return@withContext null

            AppReleaseInfo(
                versionName = tag,
                versionCode = parsedCode,
                updatedDateKo = updatedDateKo,
                releaseNotes = body.trim().ifEmpty { "최신 버전 업데이트가 준비되었습니다." },
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize
            )
        } catch (e: Exception) {
            Log.w(TAG, "Update check failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun downloadApk(
        context: Context,
        release: AppReleaseInfo,
        onProgress: (Float) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val outFile = File(dir, "EasyEdit-v${release.versionName}.apk")
        if (outFile.exists()) outFile.delete()

        var url = URL(release.apkDownloadUrl)
        var conn: HttpURLConnection? = null
        try {
            // Follow GitHub asset redirects cleanly
            var redirects = 0
            while (redirects < 5) {
                conn = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    setRequestProperty("User-Agent", "EasyEdit/${BuildConfig.VERSION_NAME}")
                }
                val code = conn.responseCode
                if (code in 301..308) {
                    val loc = conn.getHeaderField("Location") ?: break
                    conn.disconnect()
                    url = URL(loc)
                    redirects++
                } else {
                    break
                }
            }
            val activeConn = conn ?: error("다운로드 연결 실패")
            if (activeConn.responseCode != 200) {
                error("다운로드 HTTP 오류 (${activeConn.responseCode})")
            }
            val total = activeConn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
            activeConn.inputStream.use { inp ->
                FileOutputStream(outFile).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0 && (done - lastReport >= 128 * 1024 || done >= total)) {
                            lastReport = done
                            onProgress((done.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            onProgress(1f)
            outFile
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Returns true if install intent launched immediately, false if redirected to system unknown-sources settings.
     */
    fun launchApkInstall(context: Context, apkFile: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val settingsIntent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(settingsIntent)
            return false
        }

        val apkUri = FileProvider.getUriForFile(
            context,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(installIntent)
        return true
    }

    private fun compareVersionNames(a: String, b: String): Int {
        val pa = a.split('.', '-').mapNotNull { it.toIntOrNull() }
        val pb = b.split('.', '-').mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(pa.size, pb.size)
        for (i in 0 until maxLen) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun formatIsoToKst(iso: String): String {
        return try {
            val inFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val date = inFmt.parse(iso) ?: return iso
            val outFmt = SimpleDateFormat("yyyy-MM-dd HH:mm 'KST'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("Asia/Seoul")
            }
            outFmt.format(date)
        } catch (_: Exception) {
            iso.ifBlank { BuildConfig.BUILD_DATE }
        }
    }
}
