package com.docscan.offline.data

import android.content.Context
import com.docscan.offline.cv.BitmapUtils
import com.docscan.offline.ocr.OfflineOcrEngine
import com.docscan.offline.ocr.PdfProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class DocumentRepository(private val context: Context) {

    private val dao = AppDatabase.getInstance(context).documentDao()

    val documentsRoot: File
        get() = File(context.filesDir, "documents").apply { mkdirs() }

    val exportsRoot: File
        get() = File(context.filesDir, "exports").apply { mkdirs() }

    fun observeDocuments(query: String, folder: String): Flow<List<DocumentEntity>> =
        dao.observeDocuments(query.trim(), folder)

    fun observeDocumentWithPages(docId: Long): Flow<DocumentWithPages?> =
        dao.observeDocumentWithPages(docId)

    suspend fun getDocumentWithPages(docId: Long): DocumentWithPages? =
        dao.getDocumentWithPages(docId)

    suspend fun getAllDocuments(): List<DocumentEntity> = dao.getAllDocuments()

    fun defaultTitle(): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return "Scan_$stamp"
    }

    /**
     * Adds a scanned page image (copied into app-private storage) to an existing or new document,
     * runs offline OCR on that page, and updates document metadata.
     */
    suspend fun addPageToDocument(
        documentId: Long?,
        tempImageFile: File,
        filterName: String,
        title: String = defaultTitle(),
        folderTag: String = "General"
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val docId = documentId ?: dao.insertDocument(
            DocumentEntity(
                title = title,
                folderTag = folderTag,
                createdAt = now,
                updatedAt = now
            )
        )

        val docDir = File(documentsRoot, docId.toString()).apply { mkdirs() }
        val targetImage = File(docDir, "page_${UUID.randomUUID()}.jpg")
        tempImageFile.copyTo(targetImage, overwrite = true)

        val existingPages = dao.getPagesForDocument(docId)
        val nextIndex = existingPages.size

        // Run offline OCR immediately on the newly added page
        val bmp = BitmapUtils.decodeSampledFile(targetImage, maxDim = 1800)
        val pageOcr = try {
            if (bmp != null) OfflineOcrEngine.recognize(bmp).fullText else ""
        } finally {
            bmp?.recycle()
        }

        dao.insertPage(
            PageEntity(
                documentId = docId,
                pageIndex = nextIndex,
                imagePath = targetImage.absolutePath,
                ocrText = pageOcr,
                filterName = filterName
            )
        )

        refreshDocumentSummary(docId)
        docId
    }

    /**
     * Saves an already-generated PDF (e.g. from PDF-to-OCR-PDF, Merge, or ID Card) into the library.
     */
    suspend fun importGeneratedPdf(
        title: String,
        pdfFile: File,
        pageCount: Int,
        ocrText: String,
        folderTag: String = "PDFs"
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val safeName = title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val destPdf = File(exportsRoot, "${safeName}_${now}.pdf")
        if (pdfFile.absolutePath != destPdf.absolutePath) {
            pdfFile.copyTo(destPdf, overwrite = true)
        }
        dao.insertDocument(
            DocumentEntity(
                title = title,
                folderTag = folderTag,
                createdAt = now,
                updatedAt = now,
                pageCount = pageCount,
                pdfPath = destPdf.absolutePath,
                ocrText = ocrText
            )
        )
    }

    suspend fun renameDocument(docId: Long, newTitle: String, newFolder: String) = withContext(Dispatchers.IO) {
        val existing = dao.getDocumentWithPages(docId)?.document ?: return@withContext
        dao.updateDocument(
            existing.copy(
                title = newTitle.trim().ifEmpty { existing.title },
                folderTag = newFolder,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun deletePage(page: PageEntity) = withContext(Dispatchers.IO) {
        File(page.imagePath).delete()
        dao.deletePage(page)
        val remaining = dao.getPagesForDocument(page.documentId)
        remaining.forEachIndexed { idx, p ->
            if (p.pageIndex != idx) {
                dao.updatePage(p.copy(pageIndex = idx))
            }
        }
        refreshDocumentSummary(page.documentId)
    }

    suspend fun deleteDocument(doc: DocumentEntity) = withContext(Dispatchers.IO) {
        doc.pdfPath?.let { File(it).delete() }
        File(documentsRoot, doc.id.toString()).deleteRecursively()
        dao.deleteDocument(doc)
    }

    /**
     * Exports a document's pages as a searchable OCR PDF and saves its path in the database.
     */
    suspend fun buildOrUpdateSearchablePdf(
        docId: Long,
        embedOcr: Boolean = true,
        jpegQuality: Int = 85,
        onProgress: ((PdfProcessor.PdfOcrProgress) -> Unit)? = null
    ): File = withContext(Dispatchers.IO) {
        val withPages = dao.getDocumentWithPages(docId) ?: error("Document not found")
        val pages = withPages.pages.sortedBy { it.pageIndex }
        require(pages.isNotEmpty()) { "Document has no pages" }

        val safeName = withPages.document.title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val outPdf = File(exportsRoot, "${safeName}_$docId.pdf")
        val files = pages.map { File(it.imagePath) }

        val combinedOcr = PdfProcessor.createSearchablePdfFromImages(
            imageFiles = files,
            outputPdf = outPdf,
            embedOcr = embedOcr,
            jpegQuality = jpegQuality,
            onProgress = onProgress
        )

        dao.updateDocument(
            withPages.document.copy(
                pdfPath = outPdf.absolutePath,
                ocrText = if (combinedOcr.isNotBlank()) combinedOcr else withPages.document.ocrText,
                updatedAt = System.currentTimeMillis()
            )
        )
        outPdf
    }

    private suspend fun refreshDocumentSummary(docId: Long) {
        val withPages = dao.getDocumentWithPages(docId) ?: return
        val pages = withPages.pages.sortedBy { it.pageIndex }
        val combinedOcr = pages.mapNotNull { it.ocrText.takeIf(String::isNotBlank) }.joinToString("\n\n")
        dao.updateDocument(
            withPages.document.copy(
                pageCount = pages.size,
                coverImagePath = pages.firstOrNull()?.imagePath,
                ocrText = combinedOcr,
                updatedAt = System.currentTimeMillis()
            )
        )
    }
}
