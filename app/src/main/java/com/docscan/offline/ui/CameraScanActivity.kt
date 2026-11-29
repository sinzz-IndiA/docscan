package com.docscan.offline.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.docscan.offline.R
import com.docscan.offline.cv.BitmapUtils
import com.docscan.offline.cv.DocumentScannerEngine
import com.docscan.offline.cv.NormalizedQuad
import com.docscan.offline.data.AppSettings
import com.docscan.offline.databinding.ActivityCameraScanBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.sqrt

class CameraScanActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityCameraScanBinding
    private lateinit var analysisExecutor: ExecutorService
    private var sensorManager: SensorManager? = null
    private var motionSensor: Sensor? = null

    enum class FlashModeOption { OFF, ON, AUTO, TORCH }

    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var flashMode = FlashModeOption.OFF
    private var autoCaptureEnabled = false
    private var autoCropEnabled = true
    private var stabilizationEnabled = true
    private var existingDocId: Long = -1L

    @Volatile
    private var latestQuad: NormalizedQuad? = null

    @Volatile
    private var handMotionLevel: Float = 0f

    private val gravity = FloatArray(3)
    private var usingRawAccel = false

    private var stableAnchorQuad: NormalizedQuad? = null
    private var stableSinceMs: Long = 0L
    private var lastAnalyzedMs: Long = 0L
    private var isCapturing = false

    private val pickGallery = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            lifecycleScope.launch {
                val tempFile = withContext(Dispatchers.IO) {
                    val bmp = BitmapUtils.decodeSampledBitmap(this@CameraScanActivity, uri, 2200)
                        ?: return@withContext null
                    try {
                        File(cacheDir, "gallery_${System.currentTimeMillis()}.jpg").also {
                            BitmapUtils.saveJpeg(bmp, it, AppSettings.getJpegQuality(this@CameraScanActivity))
                        }
                    } finally {
                        bmp.recycle()
                    }
                }
                if (tempFile != null) {
                    openCropEnhance(tempFile, null)
                } else {
                    Toast.makeText(this@CameraScanActivity, "Could not load image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        existingDocId = intent.getLongExtra("doc_id", -1L)
        if (existingDocId > 0) {
            binding.btnDoneBatch.visibility = View.VISIBLE
        }

        autoCropEnabled = AppSettings.isAutoCropEnabled(this)
        autoCaptureEnabled = AppSettings.isAutoCaptureEnabled(this)
        stabilizationEnabled = AppSettings.isStabilizationEnabled(this)
        updateToggleUi()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        motionSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (motionSensor == null) {
            motionSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            usingRawAccel = motionSensor != null
        }

        analysisExecutor = Executors.newSingleThreadExecutor()

        binding.btnClose.setOnClickListener { finish() }
        binding.btnDoneBatch.setOnClickListener { finish() }

        binding.btnFlash.setOnClickListener {
            flashMode = when (flashMode) {
                FlashModeOption.OFF -> FlashModeOption.ON
                FlashModeOption.ON -> FlashModeOption.AUTO
                FlashModeOption.AUTO -> FlashModeOption.TORCH
                FlashModeOption.TORCH -> FlashModeOption.OFF
            }
            applyFlashMode()
            updateToggleUi()
        }

        binding.btnAutoCrop.setOnClickListener {
            autoCropEnabled = !autoCropEnabled
            updateToggleUi()
        }

        binding.btnStab.setOnClickListener {
            stabilizationEnabled = !stabilizationEnabled
            updateToggleUi()
            startCamera()
        }

        binding.btnAutoCapture.setOnClickListener {
            autoCaptureEnabled = !autoCaptureEnabled
            stableAnchorQuad = null
            stableSinceMs = 0L
            updateToggleUi()
        }

        binding.btnGallery.setOnClickListener {
            pickGallery.launch("image/*")
        }

        binding.btnCapture.setOnClickListener {
            triggerStabilizedCapture()
        }

        startCamera()
    }

    private fun applyFlashMode() {
        val capture = imageCapture
        val cam = camera
        when (flashMode) {
            FlashModeOption.OFF -> {
                capture?.flashMode = ImageCapture.FLASH_MODE_OFF
                cam?.cameraControl?.enableTorch(false)
            }
            FlashModeOption.ON -> {
                capture?.flashMode = ImageCapture.FLASH_MODE_ON
                cam?.cameraControl?.enableTorch(false)
            }
            FlashModeOption.AUTO -> {
                capture?.flashMode = ImageCapture.FLASH_MODE_AUTO
                cam?.cameraControl?.enableTorch(false)
            }
            FlashModeOption.TORCH -> {
                capture?.flashMode = ImageCapture.FLASH_MODE_OFF
                cam?.cameraControl?.enableTorch(true)
            }
        }
    }

    private fun updateToggleUi() {
        val cropColor = if (autoCropEnabled) 0xFF14B8A6.toInt() else 0xFFFFFFFF.toInt()
        binding.ivAutoCrop.setColorFilter(cropColor)
        binding.tvAutoCrop.setTextColor(cropColor)
        binding.tvAutoCrop.text = if (autoCropEnabled) "Auto" else "Manual"

        binding.btnStab.text = if (stabilizationEnabled) "Stab: ON" else "Stab: OFF"
        binding.btnStab.setTextColor(if (stabilizationEnabled) 0xFF14B8A6.toInt() else 0xFFFFFFFF.toInt())

        binding.btnAutoCapture.text = if (autoCaptureEnabled) "Auto: ON" else "Auto: OFF"
        binding.btnAutoCapture.setTextColor(if (autoCaptureEnabled) 0xFF14B8A6.toInt() else 0xFFFFFFFF.toInt())

        when (flashMode) {
            FlashModeOption.OFF -> {
                binding.ivFlashMode.setImageResource(R.drawable.ic_flash_off)
                binding.ivFlashMode.setColorFilter(0xFFFFFFFF.toInt())
                binding.tvFlashMode.text = "Off"
                binding.tvFlashMode.setTextColor(0xFFFFFFFF.toInt())
            }
            FlashModeOption.ON -> {
                binding.ivFlashMode.setImageResource(R.drawable.ic_flash_on)
                binding.ivFlashMode.setColorFilter(0xFFFACC15.toInt())
                binding.tvFlashMode.text = "On"
                binding.tvFlashMode.setTextColor(0xFFFACC15.toInt())
            }
            FlashModeOption.AUTO -> {
                binding.ivFlashMode.setImageResource(R.drawable.ic_flash_auto)
                binding.ivFlashMode.setColorFilter(0xFF38BDF8.toInt())
                binding.tvFlashMode.text = "Auto"
                binding.tvFlashMode.setTextColor(0xFF38BDF8.toInt())
            }
            FlashModeOption.TORCH -> {
                binding.ivFlashMode.setImageResource(R.drawable.ic_flash_torch)
                binding.ivFlashMode.setColorFilter(0xFF14B8A6.toInt())
                binding.tvFlashMode.text = "Torch"
                binding.tvFlashMode.setTextColor(0xFF14B8A6.toInt())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        motionSensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    override fun onPause() {
        super.onPause()
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val x: Float
        val y: Float
        val z: Float
        if (usingRawAccel) {
            val alpha = 0.8f
            gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0]
            gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1]
            gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2]
            x = event.values[0] - gravity[0]
            y = event.values[1] - gravity[1]
            z = event.values[2] - gravity[2]
        } else {
            x = event.values[0]
            y = event.values[1]
            z = event.values[2]
        }
        val mag = sqrt(x * x + y * y + z * z)
        handMotionLevel = handMotionLevel * 0.6f + mag * 0.4f
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    @OptIn(ExperimentalCamera2Interop::class)
    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val cameraProvider = providerFuture.get()

            val previewBuilder = Preview.Builder()
            val captureBuilder = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)

            if (stabilizationEnabled) {
                Camera2Interop.Extender(previewBuilder).apply {
                    setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                }
                Camera2Interop.Extender(captureBuilder).apply {
                    setCaptureRequestOption(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                    setCaptureRequestOption(
                        CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    )
                }
            }

            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(binding.previewView.surfaceProvider)
            }
            imageCapture = captureBuilder.build()

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { analyzer ->
                    analyzer.setAnalyzer(analysisExecutor) { proxy ->
                        analyzeFrame(proxy)
                    }
                }

            try {
                cameraProvider.unbindAll()
                camera = cameraProvider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture,
                    analysis
                )
                applyFlashMode()
            } catch (e: Exception) {
                Toast.makeText(this, "Camera init failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        // Throttle to ~7.5 FPS so mid-range CPUs stay cool and UI remains 60fps
        if (now - lastAnalyzedMs < 130L || isCapturing) {
            proxy.close()
            return
        }
        lastAnalyzedMs = now

        var bmp: Bitmap? = null
        try {
            bmp = proxy.toBitmap()
            val rotated = if (proxy.imageInfo.rotationDegrees != 0) {
                BitmapUtils.rotateBitmap(bmp, proxy.imageInfo.rotationDegrees.toFloat()).also {
                    bmp?.recycle()
                    bmp = it
                }
            } else {
                bmp
            }

            val detected = rotated?.let { DocumentScannerEngine.detectDocumentQuad(it) }
            val isSteady = handMotionLevel < 0.75f
            if (detected != null) {
                val smoothed = DocumentScannerEngine.smoothQuad(latestQuad, detected)
                latestQuad = smoothed
                binding.quadOverlay.setQuad(smoothed)

                runOnUiThread {
                    binding.tvScanStatus.text = when {
                        stabilizationEnabled && !isSteady -> "Hold steady… stabilizing"
                        autoCaptureEnabled -> "Steady — auto-capturing"
                        else -> "Document detected — tap shutter"
                    }
                }

                if (autoCaptureEnabled && (!stabilizationEnabled || isSteady)) {
                    val anchor = stableAnchorQuad
                    if (anchor != null && DocumentScannerEngine.isQuadStable(anchor, smoothed)) {
                        if (now - stableSinceMs >= 1100L && !isCapturing) {
                            runOnUiThread { triggerStabilizedCapture() }
                        }
                    } else {
                        stableAnchorQuad = smoothed
                        stableSinceMs = now
                    }
                }
            } else {
                latestQuad = null
                stableAnchorQuad = null
                binding.quadOverlay.setQuad(null)
                runOnUiThread {
                    binding.tvScanStatus.text = if (stabilizationEnabled && !isSteady) {
                        "Hold steady… align document"
                    } else {
                        "Align document inside frame"
                    }
                }
            }
        } catch (_: Exception) {
            // Keep camera stream resilient
        } finally {
            bmp?.recycle()
            proxy.close()
        }
    }

    /**
     * Waits briefly (up to 650ms) for hand tremor to settle before firing the shutter,
     * eliminating motion blur on mid-range phones without hardware OIS.
     */
    private fun triggerStabilizedCapture() {
        if (isCapturing) return
        if (!stabilizationEnabled || handMotionLevel < 0.65f) {
            capturePhotoNow()
            return
        }

        isCapturing = true
        binding.btnCapture.isEnabled = false
        binding.tvScanStatus.text = "Stabilizing…"
        lifecycleScope.launch {
            val deadline = System.currentTimeMillis() + 650L
            while (System.currentTimeMillis() < deadline && handMotionLevel >= 0.65f) {
                delay(45L)
            }
            capturePhotoNow(alreadyLocked = true)
        }
    }

    private fun capturePhotoNow(alreadyLocked: Boolean = false) {
        val capture = imageCapture ?: run {
            isCapturing = false
            binding.btnCapture.isEnabled = true
            return
        }
        if (!alreadyLocked) {
            if (isCapturing) return
            isCapturing = true
            binding.btnCapture.isEnabled = false
        }

        val outFile = File(cacheDir, "raw_scan_${System.currentTimeMillis()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(outFile).build()
        val capturedQuad = latestQuad

        capture.takePicture(
            opts,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    isCapturing = false
                    binding.btnCapture.isEnabled = true
                    openCropEnhance(outFile, capturedQuad)
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturing = false
                    binding.btnCapture.isEnabled = true
                    Toast.makeText(
                        this@CameraScanActivity,
                        "Capture failed: ${exception.message}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    private fun openCropEnhance(imageFile: File, quad: NormalizedQuad?) {
        val intent = Intent(this, CropEnhanceActivity::class.java).apply {
            putExtra("image_path", imageFile.absolutePath)
            putExtra("doc_id", existingDocId)
            putExtra("auto_crop", autoCropEnabled)
            if (quad != null) {
                putExtra(
                    "quad_points",
                    floatArrayOf(
                        quad.topLeft.x, quad.topLeft.y,
                        quad.topRight.x, quad.topRight.y,
                        quad.bottomRight.x, quad.bottomRight.y,
                        quad.bottomLeft.x, quad.bottomLeft.y
                    )
                )
            }
        }
        startActivity(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        analysisExecutor.shutdown()
    }
}
