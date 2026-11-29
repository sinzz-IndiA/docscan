package com.docscan.offline.cv

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class ScanFilter(val displayName: String) {
    ORIGINAL("Original"),
    MAGIC_COLOR("Magic Color"),
    SHADOW_FREE("Shadow Free"),
    BW_DOCUMENT("B&W Crisp"),
    GRAYSCALE("Grayscale")
}

data class NormPoint(val x: Float, val y: Float)

data class NormalizedQuad(
    val topLeft: NormPoint,
    val topRight: NormPoint,
    val bottomRight: NormPoint,
    val bottomLeft: NormPoint
) {
    fun asList(): List<NormPoint> = listOf(topLeft, topRight, bottomRight, bottomLeft)

    companion object {
        fun defaultInset(margin: Float = 0.1f): NormalizedQuad = NormalizedQuad(
            topLeft = NormPoint(margin, margin),
            topRight = NormPoint(1f - margin, margin),
            bottomRight = NormPoint(1f - margin, 1f - margin),
            bottomLeft = NormPoint(margin, 1f - margin)
        )
    }
}

/**
 * Pure OpenCV document scanning engine optimized for mid-range Android devices:
 * - Downscales preview frames to 480px for <25ms edge detection
 * - Multi-pass edge detection (Otsu-guided Canny, Lab luminance, adaptive threshold)
 * - Contour mapping via multi-epsilon approxPolyDP + convex hull extreme-corner fallback
 * - Releases all native Mat allocations deterministically in finally blocks
 */
object DocumentScannerEngine {

    private const val ANALYSIS_MAX_DIM = 480
    private const val MAX_OUTPUT_DIM = 2600

    /**
     * Detects the best document quadrilateral in [bitmap] using multi-pass segmentation & edge detection:
     * 1) Otsu binary paper-blob segmentation (strongest for normal documents on desks)
     * 2) Median-blurred sensitive Canny + dilation (catches light-on-light edges)
     * 3) Lab chroma Canny (catches colored paper on white/gray desks)
     * 4) Adaptive threshold fallback
     */
    fun detectDocumentQuad(bitmap: Bitmap): NormalizedQuad? {
        val src = Mat()
        val resized = Mat()
        val gray = Mat()
        val blurred = Mat()
        val work = Mat()
        val openKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(9.0, 9.0))
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        val hierarchy = Mat()
        val contours = ArrayList<MatOfPoint>()

        try {
            Utils.bitmapToMat(bitmap, src)
            val scale = ANALYSIS_MAX_DIM.toDouble() / max(src.width(), src.height()).coerceAtLeast(1)
            val targetW = (src.width() * scale).roundToInt().coerceAtLeast(32)
            val targetH = (src.height() * scale).roundToInt().coerceAtLeast(32)
            Imgproc.resize(src, resized, Size(targetW.toDouble(), targetH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            Imgproc.cvtColor(resized, gray, Imgproc.COLOR_RGBA2GRAY)
            // Median blur erases inner text/grain while keeping sharp page-border step edges intact
            Imgproc.medianBlur(gray, blurred, 7)

            val frameArea = (targetW * targetH).toDouble()

            // Pass 1: Otsu bright-paper segmentation (very reliable for normal documents on tables/desks)
            Imgproc.threshold(blurred, work, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            Imgproc.morphologyEx(work, work, Imgproc.MORPH_OPEN, openKernel)
            Imgproc.morphologyEx(work, work, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.findContours(work, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            mapBestContourToQuad(contours, frameArea, targetW, targetH)?.let { return it }

            // Pass 2: Sensitive Canny on median-blurred grayscale + dilation to bridge edge gaps
            contours.forEach { it.release() }
            contours.clear()
            Imgproc.medianBlur(gray, blurred, 5)
            Imgproc.Canny(blurred, work, 25.0, 85.0)
            Imgproc.dilate(work, work, dilateKernel)
            Imgproc.morphologyEx(work, work, Imgproc.MORPH_CLOSE, openKernel)
            Imgproc.findContours(work, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            mapBestContourToQuad(contours, frameArea, targetW, targetH)?.let { return it }

            // Pass 3: Lab chroma channels (a/b) Canny for colored/cream paper on light desk
            contours.forEach { it.release() }
            contours.clear()
            val rgb = Mat()
            val lab = Mat()
            val labChannels = ArrayList<Mat>(3)
            try {
                Imgproc.cvtColor(resized, rgb, Imgproc.COLOR_RGBA2RGB)
                Imgproc.cvtColor(rgb, lab, Imgproc.COLOR_RGB2Lab)
                Core.split(lab, labChannels)
                Imgproc.medianBlur(labChannels[1], blurred, 5)
                Imgproc.Canny(blurred, work, 20.0, 70.0)
                Imgproc.dilate(work, work, dilateKernel)
                Imgproc.findContours(work, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
                mapBestContourToQuad(contours, frameArea, targetW, targetH)?.let { return it }
            } finally {
                labChannels.forEach { it.release() }
                lab.release()
                rgb.release()
            }

            // Pass 4: Adaptive threshold fallback
            contours.forEach { it.release() }
            contours.clear()
            Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
            Imgproc.adaptiveThreshold(
                blurred,
                work,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV,
                15,
                4.0
            )
            Imgproc.morphologyEx(work, work, Imgproc.MORPH_CLOSE, openKernel)
            Imgproc.findContours(work, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

            return mapBestContourToQuad(contours, frameArea, targetW, targetH)
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            dilateKernel.release()
            closeKernel.release()
            openKernel.release()
            work.release()
            blurred.release()
            gray.release()
            resized.release()
            src.release()
        }
    }

    /**
     * Generates a visual Edge Detection + Contour Mapping overlay bitmap for inspection.
     */
    fun generateEdgeContourPreview(bitmap: Bitmap): Bitmap {
        val src = Mat()
        val resized = Mat()
        val gray = Mat()
        val edges = Mat()
        val overlay = Mat()
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()

        try {
            Utils.bitmapToMat(bitmap, src)
            val scale = 720.0 / max(src.width(), src.height()).coerceAtLeast(1)
            val w = (src.width() * scale).roundToInt().coerceAtLeast(64)
            val h = (src.height() * scale).roundToInt().coerceAtLeast(64)
            Imgproc.resize(src, resized, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            Imgproc.cvtColor(resized, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(gray, edges, 45.0, 135.0)
            Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)

            // Darken original slightly and paint Canny edges in cyan + top contour in bright teal
            resized.convertTo(overlay, -1, 0.45, 0.0)
            val edgeColor = Scalar(56.0, 189.0, 248.0, 255.0)
            overlay.setTo(edgeColor, edges)

            val topContours = contours.sortedByDescending { Imgproc.contourArea(it) }.take(3)
            for (i in topContours.indices) {
                Imgproc.drawContours(
                    overlay,
                    topContours,
                    i,
                    if (i == 0) Scalar(20.0, 184.0, 166.0, 255.0) else Scalar(250.0, 204.0, 21.0, 255.0),
                    3
                )
            }

            return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                Utils.matToBitmap(overlay, it)
            }
        } finally {
            hierarchy.release()
            contours.forEach { it.release() }
            closeKernel.release()
            overlay.release()
            edges.release()
            gray.release()
            resized.release()
            src.release()
        }
    }

    /**
     * Maps candidate contours to normalized 4-corner quads and picks the highest-scoring document quad.
     */
    private fun mapBestContourToQuad(
        contours: List<MatOfPoint>,
        frameArea: Double,
        width: Int,
        height: Int
    ): NormalizedQuad? {
        val candidates = contours.sortedByDescending { Imgproc.contourArea(it) }.take(8)
        var bestScore = -1.0
        var bestQuad: NormalizedQuad? = null

        val epsilons = doubleArrayOf(0.015, 0.025, 0.04, 0.06)

        for (contour in candidates) {
            val area = Imgproc.contourArea(contour)
            val areaRatio = area / frameArea
            if (areaRatio < 0.10 || areaRatio > 0.98) continue

            val contour2f = MatOfPoint2f(*contour.toArray())
            try {
                val peri = Imgproc.arcLength(contour2f, true)
                var mappedPts: Array<Point>? = null

                // Try multi-epsilon polygon approximation first
                for (eps in epsilons) {
                    val approx = MatOfPoint2f()
                    try {
                        Imgproc.approxPolyDP(contour2f, approx, eps * peri, true)
                        val pts = approx.toArray()
                        if (pts.size == 4) {
                            val approxInt = MatOfPoint(*pts)
                            val convex = Imgproc.isContourConvex(approxInt)
                            approxInt.release()
                            if (convex) {
                                mappedPts = pts
                                break
                            }
                        }
                    } finally {
                        approx.release()
                    }
                }

                // Fallback contour mapping: convex hull extreme corners (handles curled/thumb-occluded edges)
                if (mappedPts == null) {
                    mappedPts = mapConvexHullTo4Corners(contour)
                }

                if (mappedPts != null && mappedPts.size == 4) {
                    val normalized = mappedPts.map {
                        NormPoint(
                            (it.x / width).toFloat().coerceIn(0f, 1f),
                            (it.y / height).toFloat().coerceIn(0f, 1f)
                        )
                    }
                    val quad = orderPoints(normalized)
                    val score = scoreQuadCandidate(quad, areaRatio)
                    if (score > bestScore) {
                        bestScore = score
                        bestQuad = quad
                    }
                }
            } finally {
                contour2f.release()
            }
        }
        return bestQuad
    }

    private fun mapConvexHullTo4Corners(contour: MatOfPoint): Array<Point>? {
        val hullIdx = MatOfInt()
        try {
            Imgproc.convexHull(contour, hullIdx)
            val indices = hullIdx.toArray()
            val pts = contour.toArray()
            if (indices.size < 4) return null

            val hullPts = indices.map { pts[it] }
            val tl = hullPts.minByOrNull { it.x + it.y } ?: return null
            val br = hullPts.maxByOrNull { it.x + it.y } ?: return null
            val tr = hullPts.minByOrNull { it.y - it.x } ?: return null
            val bl = hullPts.maxByOrNull { it.y - it.x } ?: return null

            val distinct = listOf(tl, tr, br, bl).distinctBy { "${it.x.roundToInt()}_${it.y.roundToInt()}" }
            return if (distinct.size == 4) arrayOf(tl, tr, br, bl) else null
        } finally {
            hullIdx.release()
        }
    }

    /**
     * Scores a candidate quad by area ratio, aspect sanity, and edge symmetry.
     * Returns -1.0 if the quad is degenerate (e.g. ultra-thin sliver).
     */
    fun scoreQuadCandidate(quad: NormalizedQuad, areaRatio: Double): Double {
        val topW = hypot((quad.topRight.x - quad.topLeft.x).toDouble(), (quad.topRight.y - quad.topLeft.y).toDouble())
        val botW = hypot((quad.bottomRight.x - quad.bottomLeft.x).toDouble(), (quad.bottomRight.y - quad.bottomLeft.y).toDouble())
        val leftH = hypot((quad.bottomLeft.x - quad.topLeft.x).toDouble(), (quad.bottomLeft.y - quad.topLeft.y).toDouble())
        val rightH = hypot((quad.bottomRight.x - quad.topRight.x).toDouble(), (quad.bottomRight.y - quad.topRight.y).toDouble())

        val avgW = (topW + botW) * 0.5
        val avgH = (leftH + rightH) * 0.5
        if (avgW < 0.12 || avgH < 0.12) return -1.0

        val aspect = max(avgW, avgH) / min(avgW, avgH)
        if (aspect > 4.5) return -1.0

        val widthSymmetry = min(topW, botW) / max(topW, botW).coerceAtLeast(1e-4)
        val heightSymmetry = min(leftH, rightH) / max(leftH, rightH).coerceAtLeast(1e-4)
        return areaRatio * 2.0 + widthSymmetry * 0.5 + heightSymmetry * 0.5
    }

    /**
     * Orders 4 arbitrary 2D points into [topLeft, topRight, bottomRight, bottomLeft].
     */
    fun orderPoints(points: List<NormPoint>): NormalizedQuad {
        require(points.size == 4) { "Expected 4 points, got ${points.size}" }
        val sortedBySum = points.sortedBy { it.x + it.y }
        val tl = sortedBySum.first()
        val br = sortedBySum.last()
        val remaining = points.filter { it !== tl && it !== br }
        val tr = if (remaining[0].y - remaining[0].x < remaining[1].y - remaining[1].x) {
            remaining[0]
        } else {
            remaining[1]
        }
        val bl = if (tr === remaining[0]) remaining[1] else remaining[0]
        return NormalizedQuad(tl, tr, br, bl)
    }

    /**
     * Exponential moving average smoothing for live camera overlay stability.
     */
    fun smoothQuad(previous: NormalizedQuad?, current: NormalizedQuad, alpha: Float = 0.35f): NormalizedQuad {
        if (previous == null) return current
        fun lerp(a: NormPoint, b: NormPoint): NormPoint {
            val dx = b.x - a.x
            val dy = b.y - a.y
            if (abs(dx) < 0.005f && abs(dy) < 0.005f) return a
            return NormPoint(a.x + dx * alpha, a.y + dy * alpha)
        }
        return NormalizedQuad(
            topLeft = lerp(previous.topLeft, current.topLeft),
            topRight = lerp(previous.topRight, current.topRight),
            bottomRight = lerp(previous.bottomRight, current.bottomRight),
            bottomLeft = lerp(previous.bottomLeft, current.bottomLeft)
        )
    }

    /**
     * Returns true if two quads are within [tolerance] normalized distance on all 4 corners.
     */
    fun isQuadStable(a: NormalizedQuad, b: NormalizedQuad, tolerance: Float = 0.022f): Boolean {
        val pa = a.asList()
        val pb = b.asList()
        return pa.indices.all { i ->
            hypot((pa[i].x - pb[i].x).toDouble(), (pa[i].y - pb[i].y).toDouble()) <= tolerance
        }
    }

    /**
     * Perspective-warps [source] using [quad] into a flat rectangular document bitmap.
     */
    fun warpDocument(source: Bitmap, quad: NormalizedQuad, maxDim: Int = MAX_OUTPUT_DIM): Bitmap {
        val w = source.width.toDouble()
        val h = source.height.toDouble()

        val tl = Point(quad.topLeft.x * w, quad.topLeft.y * h)
        val tr = Point(quad.topRight.x * w, quad.topRight.y * h)
        val br = Point(quad.bottomRight.x * w, quad.bottomRight.y * h)
        val bl = Point(quad.bottomLeft.x * w, quad.bottomLeft.y * h)

        val widthTop = hypot(tr.x - tl.x, tr.y - tl.y)
        val widthBottom = hypot(br.x - bl.x, br.y - bl.y)
        var outW = max(widthTop, widthBottom).roundToInt().coerceAtLeast(64)

        val heightLeft = hypot(bl.x - tl.x, bl.y - tl.y)
        val heightRight = hypot(br.x - tr.x, br.y - tr.y)
        var outH = max(heightLeft, heightRight).roundToInt().coerceAtLeast(64)

        val longest = max(outW, outH)
        if (longest > maxDim) {
            val ratio = maxDim.toDouble() / longest
            outW = (outW * ratio).roundToInt().coerceAtLeast(64)
            outH = (outH * ratio).roundToInt().coerceAtLeast(64)
        }

        val srcMat = Mat()
        val dstMat = Mat()
        val srcPts = MatOfPoint2f(tl, tr, br, bl)
        val dstPts = MatOfPoint2f(
            Point(0.0, 0.0),
            Point((outW - 1).toDouble(), 0.0),
            Point((outW - 1).toDouble(), (outH - 1).toDouble()),
            Point(0.0, (outH - 1).toDouble())
        )
        val transform = Imgproc.getPerspectiveTransform(srcPts, dstPts)

        try {
            Utils.bitmapToMat(source, srcMat)
            Imgproc.warpPerspective(
                srcMat,
                dstMat,
                transform,
                Size(outW.toDouble(), outH.toDouble()),
                Imgproc.INTER_CUBIC,
                Core.BORDER_REPLICATE,
                Scalar(255.0, 255.0, 255.0, 255.0)
            )
            return Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888).also {
                Utils.matToBitmap(dstMat, it)
            }
        } finally {
            transform.release()
            dstPts.release()
            srcPts.release()
            dstMat.release()
            srcMat.release()
        }
    }

    /**
     * Applies an offline OpenCV document enhancement filter with optional brightness/contrast.
     */
    fun applyFilter(
        source: Bitmap,
        filter: ScanFilter,
        contrast: Float = 1.0f,
        brightness: Float = 0f
    ): Bitmap {
        val src = Mat()
        val working = Mat()
        val out = Mat()
        try {
            Utils.bitmapToMat(source, src)
            when (filter) {
                ScanFilter.ORIGINAL -> src.copyTo(working)

                ScanFilter.GRAYSCALE -> {
                    val gray = Mat()
                    val claheOut = Mat()
                    try {
                        Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
                        val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
                        clahe.apply(gray, claheOut)
                        Imgproc.cvtColor(claheOut, working, Imgproc.COLOR_GRAY2RGBA)
                    } finally {
                        claheOut.release()
                        gray.release()
                    }
                }

                ScanFilter.BW_DOCUMENT -> {
                    val gray = Mat()
                    val denoised = Mat()
                    val thresh = Mat()
                    try {
                        Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
                        Imgproc.medianBlur(gray, denoised, 3)
                        Imgproc.adaptiveThreshold(
                            denoised,
                            thresh,
                            255.0,
                            Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                            Imgproc.THRESH_BINARY,
                            25,
                            11.0
                        )
                        Imgproc.cvtColor(thresh, working, Imgproc.COLOR_GRAY2RGBA)
                    } finally {
                        thresh.release()
                        denoised.release()
                        gray.release()
                    }
                }

                ScanFilter.MAGIC_COLOR -> {
                    val rgb = Mat()
                    val denoised = Mat()
                    val lab = Mat()
                    val channels = ArrayList<Mat>(3)
                    val lEnhanced = Mat()
                    try {
                        Imgproc.cvtColor(src, rgb, Imgproc.COLOR_RGBA2RGB)
                        // Edge-preserving bilateral denoise eliminates camera sensor grain while keeping text crisp
                        Imgproc.bilateralFilter(rgb, denoised, 5, 28.0, 28.0)
                        Imgproc.cvtColor(denoised, lab, Imgproc.COLOR_RGB2Lab)
                        Core.split(lab, channels)
                        val clahe = Imgproc.createCLAHE(1.4, Size(8.0, 8.0))
                        clahe.apply(channels[0], lEnhanced)
                        lEnhanced.copyTo(channels[0])
                        Core.merge(channels, lab)
                        Imgproc.cvtColor(lab, rgb, Imgproc.COLOR_Lab2RGB)
                        rgb.convertTo(rgb, -1, 1.08, -4.0)
                        Imgproc.cvtColor(rgb, working, Imgproc.COLOR_RGB2RGBA)
                    } finally {
                        channels.forEach { it.release() }
                        lEnhanced.release()
                        lab.release()
                        denoised.release()
                        rgb.release()
                    }
                }

                ScanFilter.SHADOW_FREE -> {
                    val rgb = Mat()
                    val channels = ArrayList<Mat>(3)
                    val normChannels = ArrayList<Mat>(3)
                    val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0))
                    try {
                        Imgproc.cvtColor(src, rgb, Imgproc.COLOR_RGBA2RGB)
                        Core.split(rgb, channels)
                        for (ch in channels) {
                            val dilated = Mat()
                            val bg = Mat()
                            val diff = Mat()
                            val norm = Mat()
                            try {
                                Imgproc.dilate(ch, dilated, kernel)
                                Imgproc.medianBlur(dilated, bg, 21)
                                Core.absdiff(ch, bg, diff)
                                Core.bitwise_not(diff, diff)
                                Core.normalize(diff, norm, 0.0, 255.0, Core.NORM_MINMAX, CvType.CV_8UC1)
                                normChannels.add(norm.clone())
                            } finally {
                                norm.release()
                                diff.release()
                                bg.release()
                                dilated.release()
                            }
                        }
                        Core.merge(normChannels, rgb)
                        Imgproc.cvtColor(rgb, working, Imgproc.COLOR_RGB2RGBA)
                    } finally {
                        normChannels.forEach { it.release() }
                        channels.forEach { it.release() }
                        kernel.release()
                        rgb.release()
                    }
                }
            }

            if (abs(contrast - 1.0f) > 0.02f || abs(brightness) > 1f) {
                working.convertTo(out, -1, contrast.toDouble(), brightness.toDouble())
            } else {
                working.copyTo(out)
            }

            return Bitmap.createBitmap(out.cols(), out.rows(), Bitmap.Config.ARGB_8888).also {
                Utils.matToBitmap(out, it)
            }
        } finally {
            out.release()
            working.release()
            src.release()
        }
    }
}
