package com.docscan.offline.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.docscan.offline.backup.BackupManager
import com.docscan.offline.cv.ScanFilter
import com.docscan.offline.data.AppSettings
import com.docscan.offline.data.DocumentRepository
import com.docscan.offline.databinding.ActivityBackupSettingsBinding
import com.docscan.offline.update.AppUpdateManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BackupSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBackupSettingsBinding
    private lateinit var repository: DocumentRepository

    private val pickSafTree = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            val cfg = BackupManager.loadConfig(this)
            BackupManager.saveConfig(this, cfg.copy(safTreeUri = uri.toString()))
            runSafBackup(uri)
        }
    }

    private val createZipBackup = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        if (uri != null) {
            setBusy(true)
            lifecycleScope.launch {
                try {
                    BackupManager.exportBackupZipToUri(this@BackupSettingsActivity, repository, uri)
                    Toast.makeText(this@BackupSettingsActivity, "Backup ZIP exported", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@BackupSettingsActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    setBusy(false)
                }
            }
        }
    }

    private val openZipRestore = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            setBusy(true)
            lifecycleScope.launch {
                try {
                    val count = BackupManager.restoreBackupZipFromUri(this@BackupSettingsActivity, repository, uri)
                    Toast.makeText(this@BackupSettingsActivity, "Restored $count file(s)", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@BackupSettingsActivity, "Restore failed: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    setBusy(false)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBackupSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DocumentRepository(this)
        binding.toolbar.setNavigationOnClickListener { finish() }

        setupScannerSettings()

        val cfg = BackupManager.loadConfig(this)
        binding.etWebDavUrl.setText(cfg.webDavUrl)
        binding.etWebDavUser.setText(cfg.webDavUser)
        binding.etWebDavPass.setText(cfg.webDavPass)
        binding.switchWifiOnly.isChecked = cfg.wifiOnly
        refreshLastBackupText(cfg.lastBackupAt)

        binding.btnBackupSaf.setOnClickListener {
            val savedTree = BackupManager.loadConfig(this).safTreeUri?.let(Uri::parse)
            if (savedTree != null) {
                runSafBackup(savedTree)
            } else {
                pickSafTree.launch(null)
            }
        }

        binding.btnExportZip.setOnClickListener {
            createZipBackup.launch("DocScanOffline_Backup.zip")
        }

        binding.btnRestoreZip.setOnClickListener {
            openZipRestore.launch(arrayOf("application/zip"))
        }

        binding.btnBackupWebDav.setOnClickListener {
            val current = BackupManager.loadConfig(this)
            BackupManager.saveConfig(
                this,
                current.copy(
                    webDavUrl = binding.etWebDavUrl.text?.toString().orEmpty(),
                    webDavUser = binding.etWebDavUser.text?.toString().orEmpty(),
                    webDavPass = binding.etWebDavPass.text?.toString().orEmpty(),
                    wifiOnly = binding.switchWifiOnly.isChecked
                )
            )
            setBusy(true)
            lifecycleScope.launch {
                try {
                    val res = BackupManager.backupToWebDav(this@BackupSettingsActivity, repository)
                    refreshLastBackupText(BackupManager.loadConfig(this@BackupSettingsActivity).lastBackupAt)
                    Toast.makeText(this@BackupSettingsActivity, res.message, Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    Toast.makeText(this@BackupSettingsActivity, "WebDAV error: ${e.message}", Toast.LENGTH_LONG).show()
                } finally {
                    setBusy(false)
                }
            }
        }

        binding.tvAppVersion.text = "Current version: ${AppUpdateManager.getCurrentVersionName(this)}"
        binding.btnCheckUpdate.setOnClickListener {
            checkForGitHubUpdate()
        }
    }

    private fun checkForGitHubUpdate() {
        setBusy(true)
        lifecycleScope.launch {
            try {
                val info = AppUpdateManager.checkForUpdate(this@BackupSettingsActivity)
                setBusy(false)
                if (info.isUpdateAvailable) {
                    MaterialAlertDialogBuilder(this@BackupSettingsActivity)
                        .setTitle("Update Available (v${info.latestVersion})")
                        .setMessage(info.releaseNotes.ifBlank { "A new version is available on GitHub." })
                        .setPositiveButton("Download & Install") { _, _ ->
                            downloadAndInstall(info.apkUrl)
                        }
                        .setNegativeButton("Later", null)
                        .show()
                } else {
                    Toast.makeText(
                        this@BackupSettingsActivity,
                        "You are on the latest version (${info.latestVersion})",
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                setBusy(false)
                Toast.makeText(
                    this@BackupSettingsActivity,
                    "Update check failed: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun downloadAndInstall(apkUrl: String) {
        setBusy(true)
        Toast.makeText(this, "Downloading update from GitHub…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val apkFile = AppUpdateManager.downloadAndInstallApk(this@BackupSettingsActivity, apkUrl)
                setBusy(false)
                AppUpdateManager.launchApkInstaller(this@BackupSettingsActivity, apkFile)
            } catch (e: Exception) {
                setBusy(false)
                Toast.makeText(
                    this@BackupSettingsActivity,
                    "Download failed: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupScannerSettings() {
        binding.switchAutoCropDefault.isChecked = AppSettings.isAutoCropEnabled(this)
        binding.switchAutoCropDefault.setOnCheckedChangeListener { _, checked ->
            AppSettings.setAutoCropEnabled(this, checked)
        }

        binding.switchAutoCaptureDefault.isChecked = AppSettings.isAutoCaptureEnabled(this)
        binding.switchAutoCaptureDefault.setOnCheckedChangeListener { _, checked ->
            AppSettings.setAutoCaptureEnabled(this, checked)
        }

        binding.switchStabilizationDefault.isChecked = AppSettings.isStabilizationEnabled(this)
        binding.switchStabilizationDefault.setOnCheckedChangeListener { _, checked ->
            AppSettings.setStabilizationEnabled(this, checked)
        }

        binding.switchGridView.isChecked = AppSettings.isGridViewEnabled(this)
        binding.switchGridView.setOnCheckedChangeListener { _, checked ->
            AppSettings.setGridViewEnabled(this, checked)
        }

        val filters = ScanFilter.entries
        val filterLabels = filters.map { it.displayName }
        binding.spinnerDefaultFilter.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            filterLabels
        )
        binding.spinnerDefaultFilter.setSelection(filters.indexOf(AppSettings.getDefaultFilter(this)).coerceAtLeast(0))
        binding.spinnerDefaultFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                AppSettings.setDefaultFilter(this@BackupSettingsActivity, filters[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val qualityValues = listOf(94, 88, 75)
        val qualityLabels = listOf("High (94%)", "Balanced (88%)", "Compact (75%)")
        binding.spinnerJpegQuality.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            qualityLabels
        )
        val currentQ = AppSettings.getJpegQuality(this)
        val qIdx = qualityValues.indexOfFirst { it <= currentQ }.coerceAtLeast(0)
        binding.spinnerJpegQuality.setSelection(qIdx)
        binding.spinnerJpegQuality.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                AppSettings.setJpegQuality(this@BackupSettingsActivity, qualityValues[pos])
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
    }

    private fun runSafBackup(uri: Uri) {
        setBusy(true)
        lifecycleScope.launch {
            try {
                val res = BackupManager.backupToSafFolder(this@BackupSettingsActivity, uri, repository)
                refreshLastBackupText(BackupManager.loadConfig(this@BackupSettingsActivity).lastBackupAt)
                Toast.makeText(this@BackupSettingsActivity, res.message, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this@BackupSettingsActivity, "Backup failed: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                setBusy(false)
            }
        }
    }

    private fun refreshLastBackupText(ts: Long) {
        binding.tvLastBackup.text = if (ts <= 0L) {
            "Last backup: Never"
        } else {
            val fmt = SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.getDefault())
            "Last backup: ${fmt.format(Date(ts))}"
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
    }
}
