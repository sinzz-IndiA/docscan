package com.docscan.offline.ocr

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

data class OcrLine(
    val text: String,
    val boundingBox: Rect
)

data class OcrResult(
    val fullText: String,
    val lines: List<OcrLine>,
    val imageWidth: Int,
    val imageHeight: Int
)

/**
 * 100% offline on-device OCR using bundled ML Kit Text Recognition.
 * Zero network calls, zero online scanning.
 */
object OfflineOcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognize(bitmap: Bitmap): OcrResult = withContext(Dispatchers.Default) {
        val image = InputImage.fromBitmap(bitmap, 0)
        val visionText = recognizer.process(image).await()

        val lines = mutableListOf<OcrLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val clean = line.text.trim()
                if (clean.isNotEmpty()) {
                    lines.add(OcrLine(clean, box))
                }
            }
        }

        OcrResult(
            fullText = visionText.text.trim(),
            lines = lines,
            imageWidth = bitmap.width,
            imageHeight = bitmap.height
        )
    }

    /**
     * Normalizes OCR text to printable WinAnsi characters so PDFBox Helvetica
     * never throws on unsupported Unicode glyphs.
     */
    fun sanitizeForPdfWinAnsi(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                '\u2018', '\u2019' -> sb.append('\'')
                '\u201C', '\u201D' -> sb.append('"')
                '\u2013', '\u2014' -> sb.append('-')
                '\u2026' -> sb.append("...")
                '\u00A0' -> sb.append(' ')
                else -> {
                    val code = ch.code
                    if (code in 32..126 || code in 160..255) {
                        sb.append(ch)
                    } else if (ch == '\n' || ch == '\r' || ch == '\t') {
                        sb.append(' ')
                    }
                }
            }
        }
        return sb.toString().trim()
    }
}
