package com.docscan.offline.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.docscan.offline.data.DocumentEntity
import com.docscan.offline.data.DocumentRepository
import com.docscan.offline.data.PageEntity
import com.docscan.offline.databinding.ActivityDocumentDetailBinding
import com.docscan.offline.databinding.ItemPageBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import java.io.File

class DocumentDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDocumentDetailBinding
    private lateinit var repository: DocumentRepository
    private var docId: Long = -1L
    private var currentDoc: DocumentEntity? = null

    private val pageAdapter = PageAdapter { page ->
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Page ${page.pageIndex + 1}?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch { repository.deletePage(page) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDocumentDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DocumentRepository(this)
        docId = intent.getLongExtra("doc_id", -1L)
        if (docId <= 0) {
            finish()
            return
        }

        binding.toolbar.setNavigationOnClickListener { finish() }
        binding.toolbar.menu.add("Rename / Folder").setOnMenuItemClickListener {
            showRenameDialog()
            true
        }
        binding.toolbar.menu.add("Delete Document").setOnMenuItemClickListener {
            confirmDeleteDocument()
            true
        }

        binding.recyclerPages.layoutManager = LinearLayoutManager(this)
        binding.recyclerPages.adapter = pageAdapter

        binding.btnAddPage.setOnClickListener {
            startActivity(Intent(this, CameraScanActivity::class.java).putExtra("doc_id", docId))
        }

        binding.btnViewOcr.setOnClickListener {
            val text = currentDoc?.ocrText.orEmpty()
            if (text.isBlank()) {
                Toast.makeText(this, "No text detected in this document", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Extracted OCR Text")
                .setMessage(text)
                .setPositiveButton("Copy") { _, _ ->
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OCR Text", text))
                    Toast.makeText(this, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Share") { _, _ ->
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    startActivity(Intent.createChooser(share, "Share OCR Text"))
                }
                .setNegativeButton("Close", null)
                .show()
        }

        binding.btnBuildOcrPdf.setOnClickListener {
            buildSearchablePdf()
        }

        binding.btnSharePdf.setOnClickListener {
            val pdfFile = currentDoc?.pdfPath?.let(::File)?.takeIf { it.exists() }
            if (pdfFile == null) {
                Toast.makeText(this, "Tap 'Export OCR PDF' first", Toast.LENGTH_SHORT).show()
            } else {
                sharePdfFile(pdfFile)
            }
        }

        lifecycleScope.launch {
            repository.observeDocumentWithPages(docId).collect { data ->
                if (data == null) return@collect
                currentDoc = data.document
                binding.toolbar.title = data.document.title
                pageAdapter.submitList(data.pages.sortedBy { it.pageIndex })
            }
        }
    }

    private fun buildSearchablePdf() {
        val doc = currentDoc ?: return
        if (doc.pageCount == 0 && doc.pdfPath != null) {
            sharePdfFile(File(doc.pdfPath))
            return
        }
        binding.progressBar.visibility = View.VISIBLE
        binding.btnBuildOcrPdf.isEnabled = false
        lifecycleScope.launch {
            try {
                val outPdf = repository.buildOrUpdateSearchablePdf(docId, embedOcr = true)
                Toast.makeText(
                    this@DocumentDetailActivity,
                    "Searchable OCR PDF saved: ${outPdf.name}",
                    Toast.LENGTH_LONG
                ).show()
                sharePdfFile(outPdf)
            } catch (e: Exception) {
                Toast.makeText(this@DocumentDetailActivity, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
            } finally {
                binding.progressBar.visibility = View.GONE
                binding.btnBuildOcrPdf.isEnabled = true
            }
        }
    }

    private fun sharePdfFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share Searchable PDF"))
    }

    private fun showRenameDialog() {
        val doc = currentDoc ?: return
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val etTitle = EditText(this).apply { setText(doc.title) }
        val folders = listOf("General", "Receipts", "IDs", "Notes", "PDFs")
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@DocumentDetailActivity, android.R.layout.simple_spinner_dropdown_item, folders)
            setSelection(folders.indexOf(doc.folderTag).coerceAtLeast(0))
        }
        container.addView(etTitle)
        container.addView(spinner)

        MaterialAlertDialogBuilder(this)
            .setTitle("Rename & Folder")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                lifecycleScope.launch {
                    repository.renameDocument(
                        doc.id,
                        etTitle.text.toString(),
                        spinner.selectedItem.toString()
                    )
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteDocument() {
        val doc = currentDoc ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete '${doc.title}'?")
            .setMessage("This permanently removes the local document and its pages.")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    repository.deleteDocument(doc)
                    finish()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class PageAdapter(
        private val onDelete: (PageEntity) -> Unit
    ) : ListAdapter<PageEntity, PageAdapter.VH>(DIFF) {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val binding = ItemPageBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(binding)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val page = getItem(position)
            holder.binding.tvPageLabel.text = "Page ${page.pageIndex + 1} • ${page.filterName}"
            holder.binding.ivPage.load(File(page.imagePath)) {
                crossfade(true)
            }
            holder.binding.btnDeletePage.setOnClickListener { onDelete(page) }
        }

        class VH(val binding: ItemPageBinding) : RecyclerView.ViewHolder(binding.root)

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<PageEntity>() {
                override fun areItemsTheSame(a: PageEntity, b: PageEntity) = a.id == b.id
                override fun areContentsTheSame(a: PageEntity, b: PageEntity) = a == b
            }
        }
    }
}
