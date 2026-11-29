package com.docscan.offline.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.docscan.offline.cv.BitmapUtils
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Offline PDF generator and converter optimized for mid-range Android phones:
 * - Processes one page at a time and immediately recycles Bitmaps
 * - Embeds invisible selectable OCR text layer (RenderingMode.NEITHER) aligned to image coordinates
 */
object PdfProcessor {

    private const val A4_WIDTH = 595f
    private const val OCR_RENDER_MAX_DIM = 1800

    data class PdfOcrProgress(
        val currentPage: Int,
        val totalPages: Int
    )

    /**
     * Builds a multi-page PDF from local image files, optionally embedding an invisible OCR text layer.
     */
    suspend fun createSearchablePdfFromImages(
        imageFiles: List<File>,
        outputPdf: File,
        embedOcr: Boolean = true,
        jpegQuality: Int = 85,
        onProgress: ((PdfOcrProgress) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        val combinedText = StringBuilder()

        PDDocument().use { doc ->
            imageFiles.forEachIndexed { index, file ->
                onProgress?.invoke(PdfOcrProgress(index + 1, imageFiles.size))
                val bitmap = BitmapUtils.decodeSampledFile(file, maxDim = 2000) ?: return@forEachIndexed
                try {
                    val ocr = if (embedOcr) OfflineOcrEngine.recognize(bitmap) else null
                    if (ocr != null && ocr.fullText.isNotEmpty()) {
                        if (combinedText.isNotEmpty()) combinedText.append("\n\n")
                        combinedText.append(ocr.fullText)
                    }
                    appendBitmapPage(doc, bitmap, ocr, jpegQuality)
                } finally {
                    bitmap.recycle()
                }
            }
            doc.save(outputPdf)
        }
        combinedText.toString()
    }

    /**
     * Converts any existing PDF (e.g. scanned/image-only PDF) into a searchable OCR PDF.
     * Returns extracted text summary and page count.
     */
    suspend fun convertPdfToOcrPdf(
        context: Context,
        inputPdfUri: Uri,
        outputPdf: File,
        jpegQuality: Int = 82,
        onProgress: ((PdfOcrProgress) -> Unit)? = null
    ): Pair<Int, String> = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        val tempInput = File(context.cacheDir, "ocr_src_${System.currentTimeMillis()}.pdf")
        context.contentResolver.openInputStream(inputPdfUri)?.use { input ->
            FileOutputStream(tempInput).use { out -> input.copyTo(out) }
        } ?: error("Cannot read selected PDF")

        val extracted = StringBuilder()
        var totalPages = 0

        try {
            ParcelFileDescriptor.open(tempInput, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    totalPages = renderer.pageCount
                    PDDocument().use { outDoc ->
                        for (i in 0 until totalPages) {
                            onProgress?.invoke(PdfOcrProgress(i + 1, totalPages))
                            val bitmap = renderer.openPage(i).use { page ->
                                val scale = OCR_RENDER_MAX_DIM.toFloat() / max(page.width, page.height).coerceAtLeast(1)
                                val bmpW = (page.width * scale).roundToInt().coerceAtLeast(64)
                                val bmpH = (page.height * scale).roundToInt().coerceAtLeast(64)
                                Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888).also { bmp ->
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                            try {
                                val ocr = OfflineOcrEngine.recognize(bitmap)
                                if (ocr.fullText.isNotEmpty()) {
                                    if (extracted.isNotEmpty()) extracted.append("\n\n")
                                    extracted.append("--- Page ${i + 1} ---\n").append(ocr.fullText)
                                }
                                appendBitmapPage(outDoc, bitmap, ocr, jpegQuality)
                            } finally {
                                bitmap.recycle()
                            }
                        }
                        outDoc.save(outputPdf)
                    }
                }
            }
        } finally {
            tempInput.delete()
        }

        totalPages to extracted.toString()
    }

    /**
     * Compresses an existing PDF by re-rendering pages at [maxDim] and [jpegQuality].
     */
    suspend fun compressPdf(
        context: Context,
        inputPdfUri: Uri,
        outputPdf: File,
        maxDim: Int = 1400,
        jpegQuality: Int = 60,
        onProgress: ((PdfOcrProgress) -> Unit)? = null
    ): Int = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        val tempInput = File(context.cacheDir, "compress_src_${System.currentTimeMillis()}.pdf")
        context.contentResolver.openInputStream(inputPdfUri)?.use { input ->
            FileOutputStream(tempInput).use { out -> input.copyTo(out) }
        } ?: error("Cannot read selected PDF")

        var totalPages = 0
        try {
            ParcelFileDescriptor.open(tempInput, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    totalPages = renderer.pageCount
                    PDDocument().use { outDoc ->
                        for (i in 0 until totalPages) {
                            onProgress?.invoke(PdfOcrProgress(i + 1, totalPages))
                            val bitmap = renderer.openPage(i).use { page ->
                                val scale = maxDim.toFloat() / max(page.width, page.height).coerceAtLeast(1)
                                val bmpW = (page.width * scale).roundToInt().coerceAtLeast(64)
                                val bmpH = (page.height * scale).roundToInt().coerceAtLeast(64)
                                Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888).also { bmp ->
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                            try {
                                appendBitmapPage(outDoc, bitmap, ocr = null, jpegQuality = jpegQuality)
                            } finally {
                                bitmap.recycle()
                            }
                        }
                        outDoc.save(outputPdf)
                    }
                }
            }
        } finally {
            tempInput.delete()
        }
        totalPages
    }

    /**
     * Merges multiple PDFs into [outputPdf].
     */
    suspend fun mergePdfs(
        context: Context,
        inputUris: List<Uri>,
        outputPdf: File
    ): Int = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        val tempFiles = mutableListOf<File>()
        try {
            val merger = PDFMergerUtility()
            merger.destinationFileName = outputPdf.absolutePath
            inputUris.forEachIndexed { idx, uri ->
                val tmp = File(context.cacheDir, "merge_${idx}_${System.currentTimeMillis()}.pdf")
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out) }
                }
                tempFiles.add(tmp)
                merger.addSource(tmp)
            }
            merger.mergeDocuments(null)
            PDDocument.load(outputPdf).use { it.numberOfPages }
        } finally {
            tempFiles.forEach { it.delete() }
        }
    }

    /**
     * Extracts 1-based page numbers (e.g. "1-3, 5") from a PDF into [outputPdf].
     */
    suspend fun extractPages(
        context: Context,
        inputPdfUri: Uri,
        pageRangeExpr: String,
        outputPdf: File
    ): Int = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        val tempInput = File(context.cacheDir, "split_src_${System.currentTimeMillis()}.pdf")
        context.contentResolver.openInputStream(inputPdfUri)?.use { input ->
            FileOutputStream(tempInput).use { out -> input.copyTo(out) }
        } ?: error("Cannot read selected PDF")

        try {
            PDDocument.load(tempInput).use { srcDoc ->
                val indices = parsePageRanges(pageRangeExpr, srcDoc.numberOfPages)
                require(indices.isNotEmpty()) { "No valid pages in range '$pageRangeExpr'" }
                PDDocument().use { outDoc ->
                    for (pageNum in indices) {
                        outDoc.importPage(srcDoc.getPage(pageNum - 1))
                    }
                    outDoc.save(outputPdf)
                    indices.size
                }
            }
        } finally {
            tempInput.delete()
        }
    }

    /**
     * Places front and back ID card scans onto a single A4 PDF page.
     */
    suspend fun createIdCardPdf(
        frontImage: File,
        backImage: File,
        outputPdf: File
    ) = withContext(Dispatchers.IO) {
        outputPdf.parentFile?.mkdirs()
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val pageW = page.mediaBox.width
            val pageH = page.mediaBox.height

            val frontBmp = BitmapUtils.decodeSampledFile(frontImage, 1600)
            val backBmp = BitmapUtils.decodeSampledFile(backImage, 1600)
            try {
                PDPageContentStream(doc, page).use { cs ->
                    val cardW = pageW * 0.72f
                    val x = (pageW - cardW) / 2f
                    if (frontBmp != null) {
                        val frontH = cardW * (frontBmp.height.toFloat() / frontBmp.width.coerceAtLeast(1))
                        val pdFront = JPEGFactory.createFromImage(doc, frontBmp, 0.88f)
                        cs.drawImage(pdFront, x, pageH * 0.56f, cardW, frontH.coerceAtMost(pageH * 0.36f))
                    }
                    if (backBmp != null) {
                        val backH = cardW * (backBmp.height.toFloat() / backBmp.width.coerceAtLeast(1))
                        val pdBack = JPEGFactory.createFromImage(doc, backBmp, 0.88f)
                        cs.drawImage(pdBack, x, pageH * 0.14f, cardW, backH.coerceAtMost(pageH * 0.36f))
                    }
                }
            } finally {
                frontBmp?.recycle()
                backBmp?.recycle()
            }
            doc.save(outputPdf)
        }
    }

    fun parsePageRanges(expr: String, maxPages: Int): List<Int> {
        val result = linkedSetOf<Int>()
        for (part in expr.split(",")) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.contains("-")) {
                val bounds = trimmed.split("-", limit = 2)
                val start = bounds[0].trim().toIntOrNull() ?: continue
                val end = bounds[1].trim().toIntOrNull() ?: continue
                val lo = start.coerceIn(1, maxPages)
                val hi = end.coerceIn(1, maxPages)
                if (lo <= hi) {
                    for (p in lo..hi) result.add(p)
                }
            } else {
                val p = trimmed.toIntOrNull() ?: continue
                if (p in 1..maxPages) result.add(p)
            }
        }
        return result.toList()
    }

    private fun appendBitmapPage(
        doc: PDDocument,
        bitmap: Bitmap,
        ocr: OcrResult?,
        jpegQuality: Int
    ) {
        val pageWidth = A4_WIDTH
        val pageHeight = A4_WIDTH * (bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1))
        val page = PDPage(PDRectangle(pageWidth, pageHeight))
        doc.addPage(page)

        val qualityFloat = (jpegQuality.coerceIn(30, 100)) / 100f
        val pdImage = JPEGFactory.createFromImage(doc, bitmap, qualityFloat)

        PDPageContentStream(doc, page).use { cs ->
            cs.drawImage(pdImage, 0f, 0f, pageWidth, pageHeight)

            if (ocr != null && ocr.lines.isNotEmpty() && ocr.imageWidth > 0 && ocr.imageHeight > 0) {
                val scaleX = pageWidth / ocr.imageWidth.toFloat()
                val scaleY = pageHeight / ocr.imageHeight.toFloat()
                val font = PDType1Font.HELVETICA

                cs.setRenderingMode(RenderingMode.NEITHER)
                for (line in ocr.lines) {
                    val safeText = OfflineOcrEngine.sanitizeForPdfWinAnsi(line.text)
                    if (safeText.isEmpty()) continue

                    val box = line.boundingBox
                    val pdfX = (box.left * scaleX).coerceIn(0f, pageWidth)
                    // PDF Y-axis starts at bottom-left
                    val pdfY = (pageHeight - box.bottom * scaleY).coerceIn(0f, pageHeight)
                    val boxHeightPt = (box.height() * scaleY).coerceIn(6f, 48f)
                    val boxWidthPt = (box.width() * scaleX).coerceAtLeast(4f)

                    val rawTextWidth = try {
                        font.getStringWidth(safeText) / 1000f * boxHeightPt
                    } catch (_: Exception) {
                        boxWidthPt
                    }
                    val horizScale = if (rawTextWidth > 0f) {
                        ((boxWidthPt / rawTextWidth) * 100f).coerceIn(40f, 220f)
                    } else {
                        100f
                    }

                    try {
                        cs.beginText()
                        cs.setFont(font, boxHeightPt)
                        cs.setHorizontalScaling(horizScale)
                        cs.newLineAtOffset(pdfX, pdfY)
                        cs.showText(safeText)
                        cs.endText()
                    } catch (_: Exception) {
                        // Ignore unrenderable glyph sequence without aborting page
                    }
                }
            }
        }
    }
}
