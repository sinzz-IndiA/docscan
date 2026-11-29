package com.docscan.offline

import com.docscan.offline.cv.DocumentScannerEngine
import com.docscan.offline.cv.NormPoint
import com.docscan.offline.cv.NormalizedQuad
import com.docscan.offline.ocr.OfflineOcrEngine
import com.docscan.offline.ocr.PdfProcessor
import com.docscan.offline.update.AppUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannerAndPdfUnitTest {

    @Test
    fun orderPoints_sortsClockwiseFromTopLeft() {
        val shuffled = listOf(
            NormPoint(0.9f, 0.85f), // BR
            NormPoint(0.1f, 0.15f), // TL
            NormPoint(0.12f, 0.88f), // BL
            NormPoint(0.88f, 0.12f)  // TR
        )
        val quad = DocumentScannerEngine.orderPoints(shuffled)
        assertEquals(0.1f, quad.topLeft.x, 0.001f)
        assertEquals(0.88f, quad.topRight.x, 0.001f)
        assertEquals(0.9f, quad.bottomRight.x, 0.001f)
        assertEquals(0.12f, quad.bottomLeft.x, 0.001f)
    }

    @Test
    fun isQuadStable_detectsSmallVsLargeMovement() {
        val a = NormalizedQuad.defaultInset(0.1f)
        val b = NormalizedQuad(
            NormPoint(0.105f, 0.105f),
            NormPoint(0.895f, 0.105f),
            NormPoint(0.895f, 0.895f),
            NormPoint(0.105f, 0.895f)
        )
        val c = NormalizedQuad.defaultInset(0.25f)

        assertTrue(DocumentScannerEngine.isQuadStable(a, b))
        assertFalse(DocumentScannerEngine.isQuadStable(a, c))
    }

    @Test
    fun sanitizeForPdfWinAnsi_normalizesSmartPunctuationAndDropsUnsupportedGlyphs() {
        val raw = "“Hello — World”… \u2603"
        val clean = OfflineOcrEngine.sanitizeForPdfWinAnsi(raw)
        assertEquals("\"Hello - World\"...", clean)
    }

    @Test
    fun parsePageRanges_parsesClampsAndDeduplicates() {
        val pages = PdfProcessor.parsePageRanges("1-3, 2, 5, 10-12", maxPages = 6)
        assertEquals(listOf(1, 2, 3, 5, 6), pages)
    }

    @Test
    fun scoreQuadCandidate_prefersSymmetricDocumentAndRejectsSliver() {
        val good = NormalizedQuad.defaultInset(0.1f)
        val sliver = NormalizedQuad(
            NormPoint(0.1f, 0.1f),
            NormPoint(0.12f, 0.1f),
            NormPoint(0.12f, 0.9f),
            NormPoint(0.1f, 0.9f)
        )
        assertTrue(DocumentScannerEngine.scoreQuadCandidate(good, 0.64) > 2.0)
        assertEquals(-1.0, DocumentScannerEngine.scoreQuadCandidate(sliver, 0.02), 0.001)
    }

    @Test
    fun isNewerVersion_comparesSemanticVersionsAccurately() {
        assertTrue(AppUpdateManager.isNewerVersion("v1.0.1", "1.0.0"))
        assertTrue(AppUpdateManager.isNewerVersion("1.2.0", "1.1.9"))
        assertFalse(AppUpdateManager.isNewerVersion("1.0.0", "1.0.0"))
        assertFalse(AppUpdateManager.isNewerVersion("0.9.9", "1.0.0"))
    }
}
