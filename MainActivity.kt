package com.ultracam50x

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private lateinit var viewFinder: TextureView
    private lateinit var tvZoomLevel: TextView
    private lateinit var tvEngineStatus: TextView
    private lateinit var tvLastSaved: TextView
    private lateinit var btnUltraToggle: TextView
    private lateinit var btnLeicaToggle: TextView
    private lateinit var zoomSeekBar: SeekBar
    private lateinit var zoomReticle: View
    private lateinit var btnCapture: ImageButton
    private lateinit var processingOverlay: View
    private lateinit var tvProcessingText: TextView

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var sensorArraySize: Rect = Rect(0, 0, 4000, 3000)
    private var maxHardwareZoom: Float = 10f
    private var sensorOrientation: Int = 90
    private var currentZoom: Float = 1.0f
    private var ultraAiMode: Boolean = true
    private var leicaEnabled: Boolean = true
    private var isCapturing: Boolean = false

    private val burstCount = 8
    private val burstFrames = mutableListOf<Bitmap>()
    private var burstDeferred: CompletableDeferred<List<Bitmap>>? = null

    private lateinit var superResEngine: OnnxSuperResEngine
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (viewFinder.isAvailable) openCamera()
        } else {
            Toast.makeText(this, getString(R.string.camera_permission_needed), Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        viewFinder = findViewById(R.id.viewFinder)
        tvZoomLevel = findViewById(R.id.tvZoomLevel)
        tvEngineStatus = findViewById(R.id.tvEngineStatus)
        tvLastSaved = findViewById(R.id.tvLastSaved)
        btnUltraToggle = findViewById(R.id.btnUltraToggle)
        btnLeicaToggle = findViewById(R.id.btnLeicaToggle)
        zoomSeekBar = findViewById(R.id.zoomSeekBar)
        zoomReticle = findViewById(R.id.zoomReticle)
        btnCapture = findViewById(R.id.btnCapture)
        processingOverlay = findViewById(R.id.processingOverlay)
        tvProcessingText = findViewById(R.id.tvProcessingText)

        superResEngine = OnnxSuperResEngine(this)
        tvEngineStatus.text = if (superResEngine.isOnnxModelLoaded) {
            "Burst 8x + ${superResEngine.loadedCount} AI-моделей"
        } else {
            "Burst 8x + Lanczos AI"
        }

        setupControls()
    }

    private fun setupControls() {
        btnUltraToggle.setOnClickListener {
            ultraAiMode = !ultraAiMode
            btnUltraToggle.text = if (ultraAiMode) "AI: ULTRA" else "AI: FAST"
            btnUltraToggle.setTextColor(
                ContextCompat.getColor(this, if (ultraAiMode) R.color.accent_gold else R.color.text_secondary)
            )
        }

        btnLeicaToggle.setOnClickListener {
            leicaEnabled = !leicaEnabled
            btnLeicaToggle.text = if (leicaEnabled) "LEICA: ON" else "LEICA: OFF"
            btnLeicaToggle.setTextColor(
                ContextCompat.getColor(this, if (leicaEnabled) R.color.leica_red else R.color.text_secondary)
            )
        }

        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val z = 1.0f + progress / 10.0f // 1.0x to 50.0x
                applyZoom(z)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        findViewById<Button>(R.id.btnZ1).setOnClickListener { setZoomPreset(1.0f) }
        findViewById<Button>(R.id.btnZ5).setOnClickListener { setZoomPreset(5.0f) }
        findViewById<Button>(R.id.btnZ15).setOnClickListener { setZoomPreset(15.0f) }
        findViewById<Button>(R.id.btnZ30).setOnClickListener { setZoomPreset(30.0f) }
        findViewById<Button>(R.id.btnZ50).setOnClickListener { setZoomPreset(50.0f) }

        btnCapture.setOnClickListener {
            if (!isCapturing) triggerMultiFrameCapture()
        }
    }

    private fun setZoomPreset(zoom: Float) {
        zoomSeekBar.progress = ((zoom - 1.0f) * 10f).toInt().coerceIn(0, 490)
        applyZoom(zoom)
    }

    private fun applyZoom(zoom: Float) {
        currentZoom = zoom.coerceIn(1.0f, 50.0f)
        tvZoomLevel.text = String.format(Locale.US, "%.1fx", currentZoom)
        zoomReticle.visibility = if (currentZoom >= 10f) View.VISIBLE else View.GONE

        val hwZoom = min(currentZoom, maxHardwareZoom)
        val extraDigitalZoom = max(1.0f, currentZoom / maxHardwareZoom)

        // Update Camera2 hardware crop region
        val builder = previewRequestBuilder
        val session = captureSession
        if (builder != null && session != null) {
            try {
                builder.set(CaptureRequest.SCALER_CROP_REGION, computeCropRect(hwZoom))
                session.setRepeatingRequest(builder.build(), null, cameraHandler)
            } catch (_: Throwable) {}
        }

        // Smooth live digital zoom beyond hardware limit up to 50x
        val matrix = Matrix()
        val cx = viewFinder.width / 2f
        val cy = viewFinder.height / 2f
        matrix.setScale(extraDigitalZoom, extraDigitalZoom, cx, cy)
        viewFinder.setTransform(matrix)
    }

    private fun computeCropRect(zoom: Float): Rect {
        val z = zoom.coerceIn(1.0f, maxHardwareZoom)
        val centerX = sensorArraySize.width() / 2
        val centerY = sensorArraySize.height() / 2
        val halfW = ((sensorArraySize.width() / 2f) / z).toInt().coerceAtLeast(16)
        val halfH = ((sensorArraySize.height() / 2f) / z).toInt().coerceAtLeast(16)
        return Rect(centerX - halfW, centerY - halfH, centerX + halfW, centerY + halfH)
    }

    override fun onResume() {
        super.onResume()
        startBackgroundThread()
        if (viewFinder.isAvailable) {
            checkPermissionAndOpen()
        } else {
            viewFinder.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    checkPermissionAndOpen()
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
    }

    override fun onPause() {
        closeCamera()
        stopBackgroundThread()
        super.onPause()
    }

    override fun onDestroy() {
        mainScope.cancel()
        superResEngine.close()
        super.onDestroy()
    }

    private fun checkPermissionAndOpen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            openCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startBackgroundThread() {
        cameraThread = HandlerThread("UltraCamThread").also { it.start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopBackgroundThread() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join()
        } catch (_: InterruptedException) {}
        cameraThread = null
        cameraHandler = null
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = manager.cameraIdList.firstOrNull { id ->
            val chars = manager.getCameraCharacteristics(id)
            chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: return

        val chars = manager.getCameraCharacteristics(cameraId)
        sensorArraySize = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
        maxHardwareZoom = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 8f).coerceAtLeast(1f)
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(4000, 3000))
        // Pick high-res 4:3 capture size (up to ~12MP for fast 8-frame burst without OOM)
        val bestCaptureSize = jpegSizes
            .filter { it.width * it.height <= 13_000_000 }
            .maxByOrNull { it.width * it.height }
            ?: jpegSizes.minByOrNull { it.width * it.height }!!

        imageReader = ImageReader.newInstance(bestCaptureSize.width, bestCaptureSize.height, ImageFormat.JPEG, burstCount + 2).apply {
            setOnImageAvailableListener({ reader ->
                val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                try {
                    val buffer = img.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    if (decoded != null) {
                        val rotated = rotateBitmap(decoded, sensorOrientation.toFloat())
                        if (rotated !== decoded) decoded.recycle()
                        val cropped = applyExtraDigitalCrop(rotated)
                        if (cropped !== rotated) rotated.recycle()

                        synchronized(burstFrames) {
                            burstFrames.add(cropped)
                            if (burstFrames.size >= burstCount) {
                                burstDeferred?.complete(burstFrames.toList())
                            }
                        }
                    }
                } finally {
                    img.close()
                }
            }, cameraHandler)
        }

        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                cameraDevice = device
                createCameraPreviewSession()
            }
            override fun onDisconnected(device: CameraDevice) {
                device.close()
                cameraDevice = null
            }
            override fun onError(device: CameraDevice, error: Int) {
                device.close()
                cameraDevice = null
            }
        }, cameraHandler)
    }

    private fun createCameraPreviewSession() {
        val device = cameraDevice ?: return
        val readerSurface = imageReader?.surface ?: return
        val texture = viewFinder.surfaceTexture ?: return
        texture.setDefaultBufferSize(1920, 1440)
        val previewSurface = Surface(texture)

        previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        @Suppress("DEPRECATION")
        device.createCaptureSession(listOf(previewSurface, readerSurface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                captureSession = session
                applyZoom(currentZoom)
            }
            override fun onConfigureFailed(session: CameraCaptureSession) {}
        }, cameraHandler)
    }

    private fun triggerMultiFrameCapture() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val readerSurface = imageReader?.surface ?: return

        isCapturing = true
        processingOverlay.visibility = View.VISIBLE
        tvProcessingText.text = "Захват серии из $burstCount кадров..."

        synchronized(burstFrames) {
            burstFrames.forEach { it.recycle() }
            burstFrames.clear()
        }
        val deferred = CompletableDeferred<List<Bitmap>>()
        burstDeferred = deferred

        val hwZoom = min(currentZoom, maxHardwareZoom)
        val cropRect = computeCropRect(hwZoom)

        val requests = List(burstCount) {
            device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(readerSurface)
                set(CaptureRequest.SCALER_CROP_REGION, cropRect)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                // Disable aggressive stock Tecno denoise & edge-oversharpening to eliminate watercolor artifacts
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                set(CaptureRequest.JPEG_QUALITY, 98.toByte())
            }.build()
        }

        session.captureBurst(requests, null, cameraHandler)

        mainScope.launch {
            try {
                val captured = withTimeout(7000L) { deferred.await() }
                tvProcessingText.text = "Склейка кадров и AI-детализация..."

                val savedName = withContext(Dispatchers.Default) {
                    val merged = MultiFrameAligner.mergeBurst(captured)
                    captured.forEach { it.recycle() }

                    val enhanced = superResEngine.enhance(merged, currentZoom, ultraAiMode) { stage ->
                        runOnUiThread { tvProcessingText.text = stage }
                    }
                    merged.recycle()

                    val finalBmp = if (leicaEnabled) {
                        val graded = LeicaToneEngine.applyLeicaLook(enhanced)
                        enhanced.recycle()
                        graded
                    } else {
                        enhanced
                    }

                    val name = GallerySaver.saveJpeg(this@MainActivity, finalBmp, currentZoom)
                    finalBmp.recycle()
                    name
                }

                tvLastSaved.text = savedName?.let { "Сохранено!" } ?: "Ошибка"
                Toast.makeText(
                    this@MainActivity,
                    savedName?.let { "Готово: Pictures/UltraCam50X/$it" } ?: "Не удалось сохранить",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Throwable) {
                Toast.makeText(this@MainActivity, "Ошибка съёмки: ${e.message}", Toast.LENGTH_SHORT).show()
            } finally {
                processingOverlay.visibility = View.GONE
                isCapturing = false
            }
        }
    }

    private fun applyExtraDigitalCrop(src: Bitmap): Bitmap {
        val extra = max(1.0f, currentZoom / maxHardwareZoom)
        if (extra <= 1.02f) return src
        val cropW = (src.width / extra).toInt().coerceAtLeast(120)
        val cropH = (src.height / extra).toInt().coerceAtLeast(120)
        val x = ((src.width - cropW) / 2).coerceAtLeast(0)
        val y = ((src.height - cropH) / 2).coerceAtLeast(0)
        return Bitmap.createBitmap(src, x, y, cropW, cropH)
    }

    private fun rotateBitmap(src: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return src
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun closeCamera() {
        captureSession?.close()
        captureSession = null
        cameraDevice?.close()
        cameraDevice = null
        imageReader?.close()
        imageReader = null
    }
}
