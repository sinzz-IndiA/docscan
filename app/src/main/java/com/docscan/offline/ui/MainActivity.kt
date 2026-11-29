package com.docscan.offline.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.docscan.offline.R
import com.docscan.offline.cv.BitmapUtils
import com.docscan.offline.data.AppSettings
import com.docscan.offline.data.DocumentEntity
import com.docscan.offline.data.DocumentRepository
import com.docscan.offline.databinding.ActivityMainBinding
import com.docscan.offline.databinding.ItemDocumentBinding
import com.docscan.offline.ocr.PdfProcessor
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: DocumentRepository
    private val adapter = DocumentAdapter { doc ->
        startActivity(Intent(this, DocumentDetailActivity::class.java).putExtra("doc_id", doc.id))
    }

    private val searchQuery = MutableStateFlow("")
    private val selectedFolder = MutableStateFlow("All")

    private val pickPdfFromFiles = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            Toast.makeText(this, "Converting PDF with offline OCR…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch {
                try {
                    val outPdf = File(repository.exportsRoot, "OCR_${System.currentTimeMillis()}.pdf")
                    val (pages, text) = PdfProcessor.convertPdfToOcrPdf(
                        context = this@MainActivity,
                        inputPdfUri = uri,
                        outputPdf = outPdf
                    )
                    val docId = repository.importGeneratedPdf(
                        title = "Imported_OCR_${System.currentTimeMillis() / 1000}",
                        pdfFile = outPdf,
                        pageCount = pages,
                        ocrText = text,
                        folderTag = "PDFs"
                    )
                    startActivity(Intent(this@MainActivity, DocumentDetailActivity::class.java).putExtra("doc_id", docId))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "PDF import failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val pickGalleryDirect = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            lifecycleScope.launch {
                val tempFile = withContext(Dispatchers.IO) {
                    val bmp = BitmapUtils.decodeSampledBitmap(this@MainActivity, uri, 2200)
                        ?: return@withContext null
                    try {
                        File(cacheDir, "gallery_home_${System.currentTimeMillis()}.jpg").also {
                            BitmapUtils.saveJpeg(bmp, it, AppSettings.getJpegQuality(this@MainActivity))
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
                if (tempFile != null) {
                    startActivity(
                        Intent(this@MainActivity, CropEnhanceActivity::class.java)
                            .putExtra("image_path", tempFile.absolutePath)
                            .putExtra("auto_crop", AppSettings.isAutoCropEnabled(this@MainActivity))
                    )
                } else {
                    Toast.makeText(this@MainActivity, "Could not load image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startActivity(Intent(this, CameraScanActivity::class.java))
        } else {
            Toast.makeText(this, R.string.camera_permission_required, Toast.LENGTH_LONG).show()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DocumentRepository(this)

        binding.recyclerDocs.layoutManager = LinearLayoutManager(this)
        binding.recyclerDocs.adapter = adapter

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery.value = s?.toString().orEmpty()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        binding.chipGroupFolders.setOnCheckedStateChangeListener { _, checkedIds ->
            val folder = when (checkedIds.firstOrNull()) {
                R.id.chipGeneral -> "General"
                R.id.chipReceipts -> "Receipts"
                R.id.chipIds -> "IDs"
                R.id.chipNotes -> "Notes"
                R.id.chipPdfs -> "PDFs"
                else -> "All"
            }
            selectedFolder.value = folder
        }

        binding.btnStartScan.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startActivity(Intent(this, CameraScanActivity::class.java))
            } else {
                requestCameraPermission.launch(Manifest.permission.CAMERA)
            }
        }

        binding.btnPdfTools.setOnClickListener {
            startActivity(Intent(this, PdfToolsActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, BackupSettingsActivity::class.java))
        }

        binding.btnImportGallery.setOnClickListener {
            pickGalleryDirect.launch("image/*")
        }

        binding.btnFiles.setOnClickListener {
            val options = arrayOf(
                "Import PDF (with Offline OCR)",
                "Import Image from Files",
                "Show All App Files"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Files")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> pickPdfFromFiles.launch(arrayOf("application/pdf"))
                        1 -> pickGalleryDirect.launch("image/*")
                        else -> {
                            binding.etSearch.setText("")
                            binding.chipAll.isChecked = true
                            selectedFolder.value = "All"
                        }
                    }
                }
                .show()
        }

        lifecycleScope.launch {
            combine(searchQuery, selectedFolder) { q, f -> q to f }
                .flatMapLatest { (q, f) -> repository.observeDocuments(q, f) }
                .collect { docs ->
                    adapter.submitList(docs)
                    binding.tvEmpty.visibility = if (docs.isEmpty()) View.VISIBLE else View.GONE
                }
        }
    }

    override fun onResume() {
        super.onResume()
        val useGrid = AppSettings.isGridViewEnabled(this)
        val isCurrentlyGrid = binding.recyclerDocs.layoutManager is GridLayoutManager
        if (useGrid != isCurrentlyGrid) {
            binding.recyclerDocs.layoutManager = if (useGrid) {
                GridLayoutManager(this, 2)
            } else {
                LinearLayoutManager(this)
            }
        }
    }

    private class DocumentAdapter(
        private val onClick: (DocumentEntity) -> Unit
    ) : ListAdapter<DocumentEntity, DocumentAdapter.VH>(DIFF) {

        private val dateFormat = SimpleDateFormat("MMM d, yyyy • HH:mm", Locale.getDefault())

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemDocumentBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            holder.binding.tvTitle.text = item.title
            val ocrTag = if (item.ocrText.isNotBlank()) " • OCR" else ""
            holder.binding.tvMeta.text =
                "${item.pageCount} page(s) • ${item.folderTag}$ocrTag • ${dateFormat.format(Date(item.updatedAt))}"

            val snippet = item.ocrText.lineSequence().firstOrNull { it.isNotBlank() }?.trim()
            if (!snippet.isNullOrEmpty()) {
                holder.binding.tvOcrSnippet.text = snippet
                holder.binding.tvOcrSnippet.visibility = View.VISIBLE
            } else {
                holder.binding.tvOcrSnippet.visibility = View.GONE
            }

            val thumbFile = item.coverImagePath?.let(::File)
            if (thumbFile != null && thumbFile.exists()) {
                holder.binding.ivThumb.load(thumbFile) {
                    crossfade(true)
                    size(160, 220)
                }
            } else {
                holder.binding.ivThumb.setImageResource(android.R.drawable.ic_menu_agenda)
            }

            holder.binding.root.setOnClickListener { onClick(item) }
        }

        class VH(val binding: ItemDocumentBinding) : RecyclerView.ViewHolder(binding.root)

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<DocumentEntity>() {
                override fun areItemsTheSame(a: DocumentEntity, b: DocumentEntity) = a.id == b.id
                override fun areContentsTheSame(a: DocumentEntity, b: DocumentEntity) = a == b
            }
        }
    }
}
