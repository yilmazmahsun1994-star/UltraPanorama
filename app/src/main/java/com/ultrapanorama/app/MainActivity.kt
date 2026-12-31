package com.ultrapanorama.app

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

class MainActivity : Activity() {
    private lateinit var preview: SurfaceView
    private lateinit var status: TextView
    private lateinit var captureButton: Button
    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var chosenSize: Size? = null
    private var chosenFormat = android.graphics.ImageFormat.JPEG
    private var cameraId: String? = null
    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var frameCount = 0
    private var opening = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(16, 24, 32)
        window.navigationBarColor = Color.rgb(16, 24, 32)
        buildUi()
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        captureButton.setOnClickListener { captureFrame() }
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { ensurePermissionAndOpen() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { }
            override fun surfaceDestroyed(holder: SurfaceHolder) { closeCamera() }
        })
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 24, 32))
            setPadding(18, 12, 18, 12)
        }
        val title = TextView(this).apply {
            text = "ULTRA PANORAMA  •  KAMERA TESTİ"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
        }
        status = TextView(this).apply {
            text = "Kamera hazırlanıyor…"
            textSize = 13f
            setTextColor(Color.rgb(190, 210, 215))
            setPadding(0, 8, 0, 8)
        }
        preview = SurfaceView(this)
        captureButton = Button(this).apply {
            text = "TAM ÇÖZÜNÜRLÜKLÜ KARE ÇEK"
            isEnabled = false
        }
        root.addView(title, LinearLayout.LayoutParams(-1, 42))
        root.addView(status, LinearLayout.LayoutParams(-1, 56))
        root.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(captureButton, LinearLayout.LayoutParams(-1, 58))
        setContentView(root)
    }

    private fun ensurePermissionAndOpen() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 10)
        } else openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) openCamera()
        else status.text = "Kamera izni verilmedi."
    }

    private fun openCamera() {
        if (opening || cameraDevice != null || !preview.holder.surface.isValid) return
        opening = true
        try {
            val backId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: throw IllegalStateException("Arka kamera bulunamadı")
            cameraId = backId
            val chars = cameraManager.getCameraCharacteristics(backId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("Kamera çözünürlük bilgisi alınamadı")

            val formats = map.outputFormats.toSet()
            val candidates = mutableListOf<Pair<Int, Size>>()
            if (Build.VERSION.SDK_INT >= 29 && formats.contains(android.graphics.ImageFormat.HEIC)) {
                map.getOutputSizes(android.graphics.ImageFormat.HEIC)?.forEach { candidates.add(android.graphics.ImageFormat.HEIC to it) }
            }
            if (formats.contains(android.graphics.ImageFormat.JPEG)) {
                map.getOutputSizes(android.graphics.ImageFormat.JPEG)?.forEach { candidates.add(android.graphics.ImageFormat.JPEG to it) }
            }
            if (candidates.isEmpty()) throw IllegalStateException("JPEG/HEIC fotoğraf çıkışı bulunamadı")

            // Choose the largest pixel area across both formats; prefer HEIC only on an equal-area tie.
            val best = candidates.maxWithOrNull(
                compareBy<Pair<Int, Size>> { it.second.width.toLong() * it.second.height.toLong() }
                    .thenBy { if (it.first == android.graphics.ImageFormat.HEIC) 1 else 0 }
            )!!
            chosenFormat = best.first
            chosenSize = best.second
            val size = chosenSize!!
            val previewSize = map.getOutputSizes(SurfaceTexture::class.java)
                ?.minByOrNull { kotlin.math.abs(it.width.toDouble() / it.height - 16.0 / 9.0) }
                ?: Size(1280, 720)
            imageReader?.close()
            imageReader = ImageReader.newInstance(size.width, size.height, chosenFormat, 2).also { reader ->
                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireNextImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        saveFrame(bytes)
                    } catch (e: Exception) {
                        runOnUiThread { status.text = "Kare kaydedilemedi: ${e.message}" }
                    } finally { image.close() }
                }, cameraExecutor)
            }
            status.text = "En yüksek desteklenen: ${size.width} × ${size.height} • ${if (chosenFormat == android.graphics.ImageFormat.HEIC) "HEIC" else "JPEG"}\nÖnizleme: ${previewSize.width} × ${previewSize.height}"
            cameraManager.openCamera(backId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    opening = false
                    cameraDevice = camera
                    createPreviewSession()
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); cameraDevice = null; opening = false }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close(); cameraDevice = null; opening = false
                    runOnUiThread { status.text = "Kamera hatası: $error" }
                }
            }, null)
        } catch (e: Exception) {
            opening = false
            status.text = "Kamera açılamadı: ${e.message}"
        }
    }

    private fun createPreviewSession() {
        val device = cameraDevice ?: return
        val readerSurface = imageReader?.surface ?: return
        val previewSurface = preview.holder.surface
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            device.createCaptureSession(listOf(previewSurface, readerSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(request.build(), null, null)
                        runOnUiThread { captureButton.isEnabled = true }
                    } catch (e: Exception) { runOnUiThread { status.text = "Önizleme hatası: ${e.message}" } }
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    runOnUiThread { status.text = "Kamera oturumu oluşturulamadı." }
                }
            }, null)
        } catch (e: Exception) { status.text = "Oturum hatası: ${e.message}" }
    }

    private fun captureFrame() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = imageReader ?: return
        captureButton.isEnabled = false
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val sensor = cameraManager.getCameraCharacteristics(cameraId!!).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                set(CaptureRequest.JPEG_ORIENTATION, sensor)
            }
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    runOnUiThread { captureButton.isEnabled = true }
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    runOnUiThread { captureButton.isEnabled = true; status.text = "Çekim başarısız: ${failure.reason}" }
                }
            }, null)
        } catch (e: Exception) {
            captureButton.isEnabled = true
            status.text = "Çekim başlatılamadı: ${e.message}"
        }
    }

    private fun saveFrame(bytes: ByteArray) {
        val now = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val ext = if (chosenFormat == android.graphics.ImageFormat.HEIC) "heic" else "jpg"
        val mime = if (ext == "heic") "image/heic" else "image/jpeg"
        val name = "UP_${now}_%02d.%s".format(Locale.US, frameCount + 1, ext)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/UltraPanorama/Frames")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            contentResolver.openOutputStream(uri)?.use { out: OutputStream -> out.write(bytes) }
            frameCount++
            runOnUiThread {
                status.text = "${chosenSize?.width} × ${chosenSize?.height} • $ext\nKaydedilen kare: $frameCount • Pictures/UltraPanorama/Frames"
            }
        } else runOnUiThread { status.text = "Galeriye kayıt yapılamadı." }
    }

    private fun closeCamera() {
        captureButton.isEnabled = false
        try { captureSession?.close() } catch (_: Exception) { }
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) { }
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
    }

    override fun onDestroy() {
        closeCamera()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
