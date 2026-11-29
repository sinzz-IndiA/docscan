package com.docscan.offline.ui

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.docscan.offline.R
import com.docscan.offline.cv.BitmapUtils
import com.docscan.offline.cv.DocumentScannerEngine
import com.docscan.offline.cv.NormPoint
import com.docscan.offline.cv.NormalizedQuad
import com.docscan.offline.cv.ScanFilter
import com.docscan.offline.data.AppSettings
import com.docscan.offline.data.DocumentRepository
import com.docscan.offline.databinding.ActivityCropEnhanceBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class CropEnhanceActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCropEnhanceBinding
    private lateinit var repository: DocumentRepository

    private var rawFile: File? = null
    private var rawBitmap: Bitmap? = null
    private var edgePreviewBitmap: Bitmap? = null
    private var warpedBitmap: Bitmap? = null
    private var filteredBitmap: Bitmap? = null

    private var isFilterStage = false
    private var showingEdgeMap = false
    private var currentFilter = ScanFilter.MAGIC_COLOR
    private var existingDocId: Long = -1L
    private var autoCropRequested = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCropEnhanceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DocumentRepository(this)
        existingDocId = intent.getLongExtra("doc_id", -1L)
        autoCropRequested = intent.getBooleanExtra("auto_crop", AppSettings.isAutoCropEnabled(this))
        currentFilter = AppSettings.getDefaultFilter(this)
        val defaultChipId = when (currentFilter) {
            ScanFilter.BW_DOCUMENT -> R.id.chipBwCrisp
            ScanFilter.SHADOW_FREE -> R.id.chipShadowFree
            ScanFilter.GRAYSCALE -> R.id.chipGrayscale
            ScanFilter.ORIGINAL -> R.id.chipOriginal
            ScanFilter.MAGIC_COLOR -> R.id.chipMagicColor
        }
        binding.chipGroupFilters.check(defaultChipId)

        val path = intent.getStringExtra("image_path")
        if (path.isNullOrEmpty()) {
            finish()
            return
        }
        rawFile = File(path)

        val passedQuad = intent.getFloatArrayExtra("quad_points")?.takeIf { it.size == 8 }?.let {
            NormalizedQuad(
                NormPoint(it[0], it[1]),
                NormPoint(it[2], it[3]),
                NormPoint(it[4], it[5]),
                NormPoint(it[6], it[7])
            )
        }

        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                BitmapUtils.decodeSampledFile(rawFile!!, maxDim = 2200)
            }
            if (loaded == null) {
                Toast.makeText(this@CropEnhanceActivity, "Failed to load scan", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            rawBitmap = loaded
            binding.ivPreview.setImageBitmap(loaded)
            binding.cropQuadView.setImageDimensions(loaded.width, loaded.height)

            val detectedQuad = passedQuad ?: withContext(Dispatchers.Default) {
                DocumentScannerEngine.detectDocumentQuad(loaded)
            }
            binding.cropQuadView.setQuad(detectedQuad ?: NormalizedQuad.defaultInset())
            binding.progressBar.visibility = View.GONE

            if (autoCropRequested && detectedQuad != null) {
                performWarpAndFilter()
            }
        }

        binding.btnRotate.setOnClickListener {
            rotateCurrent()
        }

        binding.btnEdgeMap.setOnClickListener {
            toggleEdgeMapPreview()
        }

        binding.btnAutoOrRecrop.setOnClickListener {
            if (isFilterStage) {
                returnToManualCrop()
            } else {
                runAutoCropSnap()
            }
        }

        binding.btnNextOrSave.setOnClickListener {
            if (!isFilterStage) {
                performWarpAndFilter()
            } else {
                saveEnhancedPage()
            }
        }

        binding.chipGroupFilters.setOnCheckedStateChangeListener { _, checkedIds ->
            if (!isFilterStage) return@setOnCheckedStateChangeListener
            currentFilter = when (checkedIds.firstOrNull()) {
                R.id.chipBwCrisp -> ScanFilter.BW_DOCUMENT
                R.id.chipShadowFree -> ScanFilter.SHADOW_FREE
                R.id.chipGrayscale -> ScanFilter.GRAYSCALE
                R.id.chipOriginal -> ScanFilter.ORIGINAL
                else -> ScanFilter.MAGIC_COLOR
            }
            applyCurrentFilter()
        }
    }

    private fun rotateCurrent() {
        if (!isFilterStage) {
            val bmp = rawBitmap ?: return
            val rotated = BitmapUtils.rotateBitmap(bmp, 90f)
            if (rotated !== bmp) bmp.recycle()
            rawBitmap = rotated
            binding.ivPreview.setImageBitmap(rotated)
            binding.cropQuadView.setImageDimensions(rotated.width, rotated.height)
            binding.cropQuadView.setQuad(NormalizedQuad.defaultInset())
        } else {
            val warped = warpedBitmap ?: return
            val rotated = BitmapUtils.rotateBitmap(warped, 90f)
            if (rotated !== warped) warped.recycle()
            warpedBitmap = rotated
            applyCurrentFilter()
        }
    }

    private fun performWarpAndFilter() {
        val src = rawBitmap ?: return
        val quad = binding.cropQuadView.getQuad()
        binding.progressBar.visibility = View.VISIBLE
        binding.btnNextOrSave.isEnabled = false

        lifecycleScope.launch {
            val warped = withContext(Dispatchers.Default) {
                DocumentScannerEngine.warpDocument(src, quad)
            }
            warpedBitmap?.recycle()
            warpedBitmap = warped

            isFilterStage = true
            showingEdgeMap = false
            binding.cropQuadView.visibility = View.GONE
            binding.btnEdgeMap.visibility = View.GONE
            binding.filterScroll.visibility = View.VISIBLE
            binding.btnAutoOrRecrop.text = "Re-crop"
            binding.btnNextOrSave.text = "Save Page"
            binding.btnNextOrSave.isEnabled = true

            applyCurrentFilter()
        }
    }

    private fun toggleEdgeMapPreview() {
        val raw = rawBitmap ?: return
        if (showingEdgeMap) {
            showingEdgeMap = false
            binding.ivPreview.setImageBitmap(raw)
            binding.btnEdgeMap.text = "Edges"
            return
        }
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val preview = withContext(Dispatchers.Default) {
                DocumentScannerEngine.generateEdgeContourPreview(raw)
            }
            edgePreviewBitmap?.recycle()
            edgePreviewBitmap = preview
            showingEdgeMap = true
            binding.ivPreview.setImageBitmap(preview)
            binding.btnEdgeMap.text = "Photo"
            binding.progressBar.visibility = View.GONE
        }
    }

    private fun returnToManualCrop() {
        val raw = rawBitmap ?: return
        isFilterStage = false
        showingEdgeMap = false
        binding.filterScroll.visibility = View.GONE
        binding.cropQuadView.visibility = View.VISIBLE
        binding.btnEdgeMap.visibility = View.VISIBLE
        binding.btnEdgeMap.text = "Edges"
        binding.ivPreview.setImageBitmap(raw)
        binding.cropQuadView.setImageDimensions(raw.width, raw.height)
        binding.btnAutoOrRecrop.text = "Auto Crop"
        binding.btnNextOrSave.text = "Warp & Filter"
    }

    private fun runAutoCropSnap() {
        val raw = rawBitmap ?: return
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val detected = withContext(Dispatchers.Default) {
                DocumentScannerEngine.detectDocumentQuad(raw)
            }
            binding.progressBar.visibility = View.GONE
            if (detected != null) {
                binding.cropQuadView.setQuad(detected)
                Toast.makeText(this@CropEnhanceActivity, "Document edges detected", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@CropEnhanceActivity, "No clear edges found — adjust manually", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun applyCurrentFilter() {
        val warped = warpedBitmap ?: return
        binding.progressBar.visibility = View.VISIBLE
        lifecycleScope.launch {
            val enhanced = withContext(Dispatchers.Default) {
                DocumentScannerEngine.applyFilter(warped, currentFilter)
            }
            filteredBitmap?.let { if (it !== warped) it.recycle() }
            filteredBitmap = enhanced
            binding.ivPreview.setImageBitmap(enhanced)
            binding.progressBar.visibility = View.GONE
        }
    }

    private fun saveEnhancedPage() {
        val finalBmp = filteredBitmap ?: warpedBitmap ?: return
        binding.progressBar.visibility = View.VISIBLE
        binding.btnNextOrSave.isEnabled = false

        lifecycleScope.launch {
            val savedDocId = withContext(Dispatchers.IO) {
                val tmp = File(cacheDir, "enhanced_${System.currentTimeMillis()}.jpg")
                try {
                    BitmapUtils.saveJpeg(finalBmp, tmp, AppSettings.getJpegQuality(this@CropEnhanceActivity))
                    repository.addPageToDocument(
                        documentId = existingDocId.takeIf { it > 0 },
                        tempImageFile = tmp,
                        filterName = currentFilter.name
                    )
                } finally {
                    tmp.delete()
                    rawFile?.delete()
                }
            }

            Toast.makeText(this@CropEnhanceActivity, "Page saved with offline OCR", Toast.LENGTH_SHORT).show()
            if (existingDocId <= 0) {
                startActivity(
                    Intent(this@CropEnhanceActivity, DocumentDetailActivity::class.java)
                        .putExtra("doc_id", savedDocId)
                )
            }
            finish()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        filteredBitmap?.recycle()
        warpedBitmap?.recycle()
        edgePreviewBitmap?.recycle()
        rawBitmap?.recycle()
    }
}
