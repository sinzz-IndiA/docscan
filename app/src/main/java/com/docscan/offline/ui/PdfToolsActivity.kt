package com.docscan.offline.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.docscan.offline.cv.BitmapUtils
import com.docscan.offline.data.DocumentRepository
import com.docscan.offline.databinding.ActivityPdfToolsBinding
import com.docscan.offline.ocr.PdfProcessor
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PdfToolsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPdfToolsBinding
    private lateinit var repository: DocumentRepository

    private var pendingCompressionQuality = 60
    private var pendingCompressionDim = 1400
    private var pendingExtractUri: Uri? = null

    private val pickPdfForOcr = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) runPdfToOcr(uri)
    }

    private val pickPdfForCompress = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) runCompressPdf(uri)
    }

    private val pickMultiplePdfsForMerge = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.size >= 2) {
            runMergePdfs(uris)
        } else if (uris.isNotEmpty()) {
            Toast.makeText(this, "Pick at least 2 PDFs to merge", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickPdfForExtract = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingExtractUri = uri
            promptPageRangeAndExtract(uri)
        }
    }

    private val pickIdCardImages = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.size >= 2) {
            runIdCardPdf(uris[0], uris[1])
        } else if (uris.isNotEmpty()) {
            Toast.makeText(this, "Select 2 images (front and back)", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPdfToolsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DocumentRepository(this)
        binding.toolbar.setNavigationOnClickListener { finish() }

        binding.btnPdfToOcr.setOnClickListener {
            pickPdfForOcr.launch(arrayOf("application/pdf"))
        }

        binding.btnCompressPdf.setOnClickListener {
            val labels = arrayOf("High Compression (Smallest)", "Balanced (Recommended)", "Light Compression (Sharpest)")
            MaterialAlertDialogBuilder(this)
                .setTitle("Compression Level")
                .setItems(labels) { _, which ->
                    when (which) {
                        0 -> { pendingCompressionDim = 1100; pendingCompressionQuality = 45 }
                        1 -> { pendingCompressionDim = 1400; pendingCompressionQuality = 65 }
                        else -> { pendingCompressionDim = 1800; pendingCompressionQuality = 80 }
                    }
                    pickPdfForCompress.launch(arrayOf("application/pdf"))
                }
                .show()
        }

        binding.btnMergePdfs.setOnClickListener {
            pickMultiplePdfsForMerge.launch(arrayOf("application/pdf"))
        }

        binding.btnExtractPages.setOnClickListener {
            pickPdfForExtract.launch(arrayOf("application/pdf"))
        }

        binding.btnIdCardPdf.setOnClickListener {
            pickIdCardImages.launch("image/*")
        }
    }

    private fun setBusy(busy: Boolean, status: String) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.progressBar.isIndeterminate = true
        binding.tvStatus.text = status
        binding.btnPdfToOcr.isEnabled = !busy
        binding.btnCompressPdf.isEnabled = !busy
        binding.btnMergePdfs.isEnabled = !busy
        binding.btnExtractPages.isEnabled = !busy
        binding.btnIdCardPdf.isEnabled = !busy
    }

    private fun runPdfToOcr(uri: Uri) {
        setBusy(true, "Preparing offline OCR conversion…")
        lifecycleScope.launch {
            try {
                val outPdf = File(repository.exportsRoot, "OCR_${System.currentTimeMillis()}.pdf")
                val (pages, text) = PdfProcessor.convertPdfToOcrPdf(
                    context = this@PdfToolsActivity,
                    inputPdfUri = uri,
                    outputPdf = outPdf
                ) { progress ->
                    runOnUiThread {
                        binding.progressBar.isIndeterminate = false
                        binding.progressBar.max = progress.totalPages
                        binding.progressBar.progress = progress.currentPage
                        binding.tvStatus.text = "Running offline OCR: page ${progress.currentPage} / ${progress.totalPages}"
                    }
                }
                repository.importGeneratedPdf(
                    title = "OCR_PDF_${System.currentTimeMillis() / 1000}",
                    pdfFile = outPdf,
                    pageCount = pages,
                    ocrText = text,
                    folderTag = "PDFs"
                )
                setBusy(false, "Converted $pages page(s) to searchable OCR PDF!")
                offerShare(outPdf, "Searchable OCR PDF Ready")
            } catch (e: Exception) {
                setBusy(false, "Conversion failed: ${e.message}")
            }
        }
    }

    private fun runCompressPdf(uri: Uri) {
        setBusy(true, "Compressing PDF locally…")
        lifecycleScope.launch {
            try {
                val outPdf = File(repository.exportsRoot, "Compressed_${System.currentTimeMillis()}.pdf")
                val pages = PdfProcessor.compressPdf(
                    context = this@PdfToolsActivity,
                    inputPdfUri = uri,
                    outputPdf = outPdf,
                    maxDim = pendingCompressionDim,
                    jpegQuality = pendingCompressionQuality
                ) { p ->
                    runOnUiThread {
                        binding.progressBar.isIndeterminate = false
                        binding.progressBar.max = p.totalPages
                        binding.progressBar.progress = p.currentPage
                        binding.tvStatus.text = "Compressing page ${p.currentPage} / ${p.totalPages}"
                    }
                }
                repository.importGeneratedPdf(
                    title = "Compressed_${System.currentTimeMillis() / 1000}",
                    pdfFile = outPdf,
                    pageCount = pages,
                    ocrText = "",
                    folderTag = "PDFs"
                )
                val sizeKb = outPdf.length() / 1024
                setBusy(false, "Compressed $pages page(s) (${sizeKb} KB)")
                offerShare(outPdf, "Compressed PDF Ready ($sizeKb KB)")
            } catch (e: Exception) {
                setBusy(false, "Compression failed: ${e.message}")
            }
        }
    }

    private fun runMergePdfs(uris: List<Uri>) {
        setBusy(true, "Merging ${uris.size} PDFs…")
        lifecycleScope.launch {
            try {
                val outPdf = File(repository.exportsRoot, "Merged_${System.currentTimeMillis()}.pdf")
                val pages = PdfProcessor.mergePdfs(this@PdfToolsActivity, uris, outPdf)
                repository.importGeneratedPdf(
                    title = "Merged_${System.currentTimeMillis() / 1000}",
                    pdfFile = outPdf,
                    pageCount = pages,
                    ocrText = "",
                    folderTag = "PDFs"
                )
                setBusy(false, "Merged ${uris.size} PDFs ($pages total pages)")
                offerShare(outPdf, "Merged PDF Ready")
            } catch (e: Exception) {
                setBusy(false, "Merge failed: ${e.message}")
            }
        }
    }

    private fun promptPageRangeAndExtract(uri: Uri) {
        val et = EditText(this).apply {
            hint = "e.g. 1-3, 5"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Extract Pages")
            .setMessage("Enter 1-based page numbers or ranges:")
            .setView(et)
            .setPositiveButton("Extract") { _, _ ->
                val expr = et.text.toString().trim()
                if (expr.isEmpty()) return@setPositiveButton
                setBusy(true, "Extracting pages…")
                lifecycleScope.launch {
                    try {
                        val outPdf = File(repository.exportsRoot, "Extracted_${System.currentTimeMillis()}.pdf")
                        val count = PdfProcessor.extractPages(this@PdfToolsActivity, uri, expr, outPdf)
                        repository.importGeneratedPdf(
                            title = "Extract_${System.currentTimeMillis() / 1000}",
                            pdfFile = outPdf,
                            pageCount = count,
                            ocrText = "",
                            folderTag = "PDFs"
                        )
                        setBusy(false, "Extracted $count page(s)")
                        offerShare(outPdf, "Extracted PDF Ready")
                    } catch (e: Exception) {
                        setBusy(false, "Extract failed: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runIdCardPdf(frontUri: Uri, backUri: Uri) {
        setBusy(true, "Creating 2-in-1 ID Card PDF…")
        lifecycleScope.launch {
            try {
                val outPdf = File(repository.exportsRoot, "IDCard_${System.currentTimeMillis()}.pdf")
                withContext(Dispatchers.IO) {
                    val frontFile = File(cacheDir, "id_front_${System.currentTimeMillis()}.jpg")
                    val backFile = File(cacheDir, "id_back_${System.currentTimeMillis()}.jpg")
                    try {
                        BitmapUtils.decodeSampledBitmap(this@PdfToolsActivity, frontUri, 1600)?.let {
                            BitmapUtils.saveJpeg(it, frontFile, 90)
                            it.recycle()
                        }
                        BitmapUtils.decodeSampledBitmap(this@PdfToolsActivity, backUri, 1600)?.let {
                            BitmapUtils.saveJpeg(it, backFile, 90)
                            it.recycle()
                        }
                        PdfProcessor.createIdCardPdf(frontFile, backFile, outPdf)
                    } finally {
                        frontFile.delete()
                        backFile.delete()
                    }
                }
                repository.importGeneratedPdf(
                    title = "ID_Card_${System.currentTimeMillis() / 1000}",
                    pdfFile = outPdf,
                    pageCount = 1,
                    ocrText = "",
                    folderTag = "IDs"
                )
                setBusy(false, "Created 2-in-1 ID Card PDF")
                offerShare(outPdf, "ID Card PDF Ready")
            } catch (e: Exception) {
                setBusy(false, "Failed: ${e.message}")
            }
        }
    }

    private fun offerShare(file: File, title: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage("Saved to library (${file.name}).")
            .setPositiveButton("Share / Open") { _, _ ->
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/pdf"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share PDF"))
            }
            .setNegativeButton("Done", null)
            .show()
    }
}
