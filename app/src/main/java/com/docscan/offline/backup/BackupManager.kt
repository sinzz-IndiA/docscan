package com.docscan.offline.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.docscan.offline.data.DocumentRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Handles file backup ONLY.
 * All document scanning, edge detection, OCR, and PDF conversion remain 100% offline.
 */
object BackupManager {

    private const val PREFS_NAME = "backup_prefs"
    private const val KEY_SAF_TREE_URI = "saf_tree_uri"
    private const val KEY_WEBDAV_URL = "webdav_url"
    private const val KEY_WEBDAV_USER = "webdav_user"
    private const val KEY_WEBDAV_PASS = "webdav_pass"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_LAST_BACKUP_AT = "last_backup_at"

    data class BackupConfig(
        val safTreeUri: String? = null,
        val webDavUrl: String = "",
        val webDavUser: String = "",
        val webDavPass: String = "",
        val wifiOnly: Boolean = true,
        val lastBackupAt: Long = 0L
    )

    data class BackupResult(
        val uploadedCount: Int,
        val message: String
    )

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    fun loadConfig(context: Context): BackupConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return BackupConfig(
            safTreeUri = prefs.getString(KEY_SAF_TREE_URI, null),
            webDavUrl = prefs.getString(KEY_WEBDAV_URL, "") ?: "",
            webDavUser = prefs.getString(KEY_WEBDAV_USER, "") ?: "",
            webDavPass = prefs.getString(KEY_WEBDAV_PASS, "") ?: "",
            wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true),
            lastBackupAt = prefs.getLong(KEY_LAST_BACKUP_AT, 0L)
        )
    }

    fun saveConfig(context: Context, config: BackupConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SAF_TREE_URI, config.safTreeUri)
            .putString(KEY_WEBDAV_URL, config.webDavUrl.trim())
            .putString(KEY_WEBDAV_USER, config.webDavUser.trim())
            .putString(KEY_WEBDAV_PASS, config.webDavPass)
            .putBoolean(KEY_WIFI_ONLY, config.wifiOnly)
            .putLong(KEY_LAST_BACKUP_AT, config.lastBackupAt)
            .apply()
    }

    fun isOnWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /**
     * Backs up all exported PDFs and a full ZIP snapshot to a user-selected SAF folder
     * (works with Google Drive, OneDrive, Nextcloud, or local/SD folder).
     */
    suspend fun backupToSafFolder(
        context: Context,
        treeUri: Uri,
        repository: DocumentRepository
    ): BackupResult = withContext(Dispatchers.IO) {
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: error("Cannot access selected backup folder")

        val backupSubDir = rootDoc.findFile("DocScanOffline_Backup")
            ?: rootDoc.createDirectory("DocScanOffline_Backup")
            ?: error("Failed to create backup directory")

        var count = 0
        val pdfFiles = repository.exportsRoot.listFiles { f -> f.isFile && f.extension.equals("pdf", true) }
            ?: emptyArray()

        for (pdf in pdfFiles) {
            val existing = backupSubDir.findFile(pdf.name)
            if (existing != null && existing.length() == pdf.length()) continue
            existing?.delete()
            val target = backupSubDir.createFile("application/pdf", pdf.name) ?: continue
            context.contentResolver.openOutputStream(target.uri)?.use { out ->
                FileInputStream(pdf).use { input -> input.copyTo(out) }
            }
            count++
        }

        // Also write a full ZIP archive of documents + exports
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val tempZip = File(context.cacheDir, "DocScan_Backup_$stamp.zip")
        try {
            createBackupZip(repository, tempZip)
            val zipDoc = backupSubDir.createFile("application/zip", tempZip.name)
            if (zipDoc != null) {
                context.contentResolver.openOutputStream(zipDoc.uri)?.use { out ->
                    FileInputStream(tempZip).use { input -> input.copyTo(out) }
                }
                count++
            }
        } finally {
            tempZip.delete()
        }

        val cfg = loadConfig(context)
        saveConfig(context, cfg.copy(lastBackupAt = System.currentTimeMillis()))
        BackupResult(count, "Backed up $count file(s) to selected folder")
    }

    /**
     * Uploads exported PDFs to a user-configured WebDAV server (e.g. Nextcloud, ownCloud, NAS).
     */
    suspend fun backupToWebDav(
        context: Context,
        repository: DocumentRepository
    ): BackupResult = withContext(Dispatchers.IO) {
        val cfg = loadConfig(context)
        require(cfg.webDavUrl.isNotBlank()) { "WebDAV URL is not configured" }
        if (cfg.wifiOnly && !isOnWifi(context)) {
            error("Wi-Fi only backup is enabled. Connect to Wi-Fi or disable the toggle.")
        }

        val baseUrl = cfg.webDavUrl.trimEnd('/')
        val pdfFiles = repository.exportsRoot.listFiles { f -> f.isFile && f.extension.equals("pdf", true) }
            ?: emptyArray()

        var uploaded = 0
        for (pdf in pdfFiles) {
            val reqBuilder = Request.Builder()
                .url("$baseUrl/${pdf.name}")
                .put(pdf.asRequestBody("application/pdf".toMediaType()))
            if (cfg.webDavUser.isNotBlank()) {
                reqBuilder.header("Authorization", Credentials.basic(cfg.webDavUser, cfg.webDavPass))
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("WebDAV upload failed (${resp.code}) for ${pdf.name}")
                }
            }
            uploaded++
        }

        saveConfig(context, cfg.copy(lastBackupAt = System.currentTimeMillis()))
        BackupResult(uploaded, "Uploaded $uploaded PDF(s) to WebDAV")
    }

    fun createBackupZip(repository: DocumentRepository, targetZip: File) {
        targetZip.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(targetZip))).use { zos ->
            zipDirectory(repository.documentsRoot, "documents", zos)
            zipDirectory(repository.exportsRoot, "exports", zos)
        }
    }

    suspend fun exportBackupZipToUri(
        context: Context,
        repository: DocumentRepository,
        destUri: Uri
    ) = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "export_backup_${System.currentTimeMillis()}.zip")
        try {
            createBackupZip(repository, tmp)
            context.contentResolver.openOutputStream(destUri)?.use { out ->
                FileInputStream(tmp).use { input -> input.copyTo(out) }
            } ?: error("Cannot write to destination URI")
        } finally {
            tmp.delete()
        }
    }

    suspend fun restoreBackupZipFromUri(
        context: Context,
        repository: DocumentRepository,
        srcUri: Uri
    ): Int = withContext(Dispatchers.IO) {
        var restored = 0
        context.contentResolver.openInputStream(srcUri)?.use { rawIn ->
            ZipInputStream(BufferedInputStream(rawIn)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val name = entry.name
                    if (!entry.isDirectory && !name.contains("..")) {
                        val destFile = File(context.filesDir, name)
                        destFile.parentFile?.mkdirs()
                        FileOutputStream(destFile).use { out -> zis.copyTo(out) }
                        restored++
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } ?: error("Cannot open backup ZIP")
        restored
    }

    private fun zipDirectory(dir: File, baseName: String, zos: ZipOutputStream) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            val entryName = "$baseName/${child.name}"
            if (child.isDirectory) {
                zipDirectory(child, entryName, zos)
            } else {
                zos.putNextEntry(ZipEntry(entryName))
                BufferedInputStream(FileInputStream(child)).use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
    }
}
