package com.docscan.offline.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Checks for app updates via GitHub Releases (or raw version.json fallback)
 * and downloads + triggers APK installation.
 * Runs ONLY when explicitly triggered by the user in Settings.
 */
object AppUpdateManager {

    const val DEFAULT_GITHUB_REPO = "sinzz-IndiA/docscan"

    data class UpdateInfo(
        val latestVersion: String,
        val apkUrl: String,
        val releaseNotes: String,
        val isUpdateAvailable: Boolean
    )

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun getCurrentVersionName(context: Context): String {
        return try {
            val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            pInfo.versionName ?: "1.0.0"
        } catch (_: Exception) {
            "1.0.0"
        }
    }

    suspend fun checkForUpdate(
        context: Context,
        repo: String = DEFAULT_GITHUB_REPO
    ): UpdateInfo = withContext(Dispatchers.IO) {
        val currentVersion = getCurrentVersionName(context)

        // 1. Try GitHub Releases API first
        val releaseReq = Request.Builder()
            .url("https://api.github.com/repos/$repo/releases/latest")
            .header("Accept", "application/vnd.github+json")
            .build()

        client.newCall(releaseReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val bodyStr = resp.body?.string().orEmpty()
                val json = JSONObject(bodyStr)
                val tag = json.optString("tag_name", "").removePrefix("v").trim()
                val notes = json.optString("body", "New version available on GitHub.")
                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val asset = assets.getJSONObject(i)
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkUrl = asset.optString("browser_download_url", "")
                            break
                        }
                    }
                }
                if (tag.isNotEmpty() && apkUrl.isNotEmpty()) {
                    return@withContext UpdateInfo(
                        latestVersion = tag,
                        apkUrl = apkUrl,
                        releaseNotes = notes,
                        isUpdateAvailable = isNewerVersion(tag, currentVersion)
                    )
                }
            }
        }

        // 2. Fallback to raw GitHub version.json in the repository
        val rawReq = Request.Builder()
            .url("https://raw.githubusercontent.com/$repo/main/version.json")
            .build()

        client.newCall(rawReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("GitHub check failed (HTTP ${resp.code})")
            }
            val json = JSONObject(resp.body?.string().orEmpty())
            val remoteVer = json.optString("versionName", currentVersion).removePrefix("v").trim()
            val apkUrl = json.optString("apkUrl", "")
            val notes = json.optString("notes", "Update available from GitHub.")
            UpdateInfo(
                latestVersion = remoteVer,
                apkUrl = apkUrl,
                releaseNotes = notes,
                isUpdateAvailable = apkUrl.isNotEmpty() && isNewerVersion(remoteVer, currentVersion)
            )
        }
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onProgress: ((Int) -> Unit)? = null
    ): File = withContext(Dispatchers.IO) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val targetApk = File(updatesDir, "docscan-update.apk")

        val req = Request.Builder().url(apkUrl).build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Download failed (HTTP ${resp.code})")
            val body = resp.body ?: error("Empty response body")
            val total = body.contentLength()
            var downloaded = 0L

            body.byteStream().use { input ->
                FileOutputStream(targetApk).use { out ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            onProgress?.invoke(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
        }
        targetApk
    }

    fun launchApkInstaller(context: Context, apkFile: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun isNewerVersion(remote: String, current: String): Boolean {
        val rParts = remote.removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val cParts = current.removePrefix("v").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, cParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (r > c) return true
            if (r < c) return false
        }
        return false
    }
}
