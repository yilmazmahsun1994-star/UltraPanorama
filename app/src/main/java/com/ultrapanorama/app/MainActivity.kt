package com.ultrapanorama.app

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.camera2.*
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ultrapanorama.app.guide.CaptureGuide
import com.ultrapanorama.app.guide.GuideView
import com.ultrapanorama.app.guide.OrientationSensor
import com.ultrapanorama.app.guide.Pose
import com.ultrapanorama.app.stitch.LensCalibration
import com.ultrapanorama.app.stitch.StitchException
import com.ultrapanorama.app.stitch.Stitcher
import org.opencv.android.OpenCVLoader
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private lateinit var preview: AspectRatioSurfaceView
    private lateinit var status: TextView
    private lateinit var captureButton: Button
    private lateinit var stitchButton: Button
    private lateinit var resetButton: Button
    private lateinit var autoSwitch: Switch
    private lateinit var cameraManager: CameraManager
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var chosenSize: Size? = null
    private var previewSize: Size? = null
    private var chosenFormat = android.graphics.ImageFormat.JPEG
    private var cameraId: String? = null
    private val saveThread = HandlerThread("FrameSaver").apply { start() }
    private val saveHandler = Handler(saveThread.looper)
    private var opening = false

    // The panorama being taken. Used on the main thread only.
    private val frames = mutableListOf<Uri>()
    private var capturing = false
    private var stitching = false
    private var previewRequest: CaptureRequest.Builder? = null
    private var exposureLocked = false

    private val guide = CaptureGuide()
    private lateinit var guideView: GuideView
    private lateinit var orientationSensor: OrientationSensor

    /** Set after a failure, so that automatic capture does not try over and over; cleared by moving off the target. */
    private var autoPaused = false

    /** Where the camera pointed when the photo being saved was taken; null without a motion sensor. */
    private var capturePose: Pose? = null

    /** Focal length divided by the photo's longer side, or null if the camera does not tell. */
    private var focalRatio: Double? = null

    /** Available only when Camera2 provides a calibration and supports uncorrected image output. */
    private var lensCalibration: LensCalibration? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(16, 24, 32)
        window.navigationBarColor = Color.rgb(16, 24, 32)
        buildUi()
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        orientationSensor = OrientationSensor(this) { rotation, time ->
            guide.update(rotation, displayRotation(), time)
            if (guide.status != CaptureGuide.Status.ALIGNED) autoPaused = false
            // Without the window focus a dialog is in front, such as the one for a finished panorama.
            if (guide.autoCapture && guide.readyToShoot && !autoPaused && captureButton.isEnabled && hasWindowFocus()) captureFrame()
            guideView.refresh()
        }
        val settings = getPreferences(MODE_PRIVATE)
        guide.autoCapture = settings.getBoolean(SETTING_AUTO, true)
        autoSwitch.isChecked = guide.autoCapture
        autoSwitch.setOnCheckedChangeListener { _, checked ->
            guide.autoCapture = checked
            settings.edit().putBoolean(SETTING_AUTO, checked).apply()
        }
        captureButton.setOnClickListener { captureFrame() }
        stitchButton.setOnClickListener { stitchFrames() }
        resetButton.setOnClickListener { startNewPanorama() }
        savedInstanceState?.getStringArrayList(STATE_FRAMES)?.mapTo(frames) { Uri.parse(it) }
        updateButtons()
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { ensurePermissionAndOpen() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                // openCamera() waits here until the surface buffer has the requested preview size.
                if (previewSize == Size(width, height)) openCamera()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) { closeCamera() }
        })
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyOrientation()
    }

    private fun displayRotation() = preview.display?.rotation ?: Surface.ROTATION_0

    /** Fits the preview and the guide to the way the phone is held. The camera itself always delivers the same image. */
    private fun applyOrientation() {
        val photo = chosenSize ?: return
        val stream = previewSize ?: return
        val sensor = cameraManager.getCameraCharacteristics(cameraId ?: return).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val orientation = jpegOrientation(sensor, displayRotation())
        val turned = orientation % 180 != 0
        preview.setAspectRatio(if (turned) Size(stream.height, stream.width) else stream)
        val width = if (turned) photo.height else photo.width
        guide.focalRatio = (focalRatio ?: CaptureGuide.DEFAULT_FOCAL_RATIO) * maxOf(photo.width, photo.height) / width
        if (frames.isEmpty()) {
            lensCalibration = cameraCalibration(
                cameraManager.getCameraCharacteristics(cameraId ?: return), photo, orientation
            )
        }
        guideView.refresh()
    }

    override fun onResume() {
        super.onResume()
        orientationSensor.start()
    }

    override fun onPause() {
        orientationSensor.stop()
        // The sensor may count from another direction next time, so guidance starts over from the next frame.
        guide.reset()
        capturePose = null
        guideView.exposing = false
        guideView.clearFrames()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_FRAMES, ArrayList(frames.map { it.toString() }))
    }

    private fun updateButtons() {
        val idle = !capturing && !stitching
        guide.hasEarlierFrames = frames.isNotEmpty()
        // All frames of a panorama should be taken the same way up.
        requestedOrientation = if (idle && frames.isEmpty()) ActivityInfo.SCREEN_ORIENTATION_SENSOR else ActivityInfo.SCREEN_ORIENTATION_LOCKED
        guideView.visibility = if (stitching) View.INVISIBLE else View.VISIBLE
        captureButton.isEnabled = idle && captureSession != null
        stitchButton.isEnabled = idle && frames.size >= 2
        resetButton.isEnabled = idle && frames.isNotEmpty()
        stitchButton.text = if (frames.isEmpty()) "BİRLEŞTİR" else "BİRLEŞTİR (${frames.size})"
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 24, 32))
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        // Android 15+ draws apps edge to edge, so keep the controls clear of the system bars and cutout.
        if (Build.VERSION.SDK_INT >= 30) root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            view.setPadding(dp(16) + bars.left, dp(8) + bars.top, dp(16) + bars.right, dp(8) + bars.bottom)
            insets
        }
        val title = TextView(this).apply {
            text = "ULTRA PANORAMA"
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
        }
        status = TextView(this).apply {
            text = "Kamera hazırlanıyor…"
            textSize = 13f
            setTextColor(Color.rgb(190, 210, 215))
            setPadding(0, dp(4), 0, dp(4))
            minLines = 2
        }
        preview = AspectRatioSurfaceView(this)
        guideView = GuideView(this, guide, preview)
        val previewFrame = FrameLayout(this).apply {
            addView(preview, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            addView(guideView, FrameLayout.LayoutParams(-1, -1))
        }
        captureButton = Button(this).apply {
            text = "KARE ÇEK"
        }
        stitchButton = Button(this)
        resetButton = Button(this).apply { text = "YENİ" }
        val buttons = LinearLayout(this).apply {
            addView(resetButton, LinearLayout.LayoutParams(0, -1, 1f))
            addView(captureButton, LinearLayout.LayoutParams(0, -1, 2f))
            addView(stitchButton, LinearLayout.LayoutParams(0, -1, 2f))
        }
        autoSwitch = Switch(this).apply {
            text = "Otomatik çekim"
            textSize = 13f
            setTextColor(Color.WHITE)
            switchPadding = dp(8)
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f))
            addView(autoSwitch, LinearLayout.LayoutParams(-2, -2))
        }
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        root.addView(previewFrame, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(buttons, LinearLayout.LayoutParams(-1, dp(56)))
        setContentView(root)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun ensurePermissionAndOpen() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            // Up to Android 9 the gallery also needs the storage permission.
            val storage = if (Build.VERSION.SDK_INT <= 28) arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE) else emptyArray()
            requestPermissions(arrayOf(Manifest.permission.CAMERA) + storage, 10)
        } else openCamera()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) openCamera()
        else status.text = "Kamera izni verilmedi."
    }

    private fun openCamera() {
        if (opening || cameraDevice != null || !preview.holder.surface.isValid) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        opening = true
        try {
            val backId = cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: throw IllegalStateException("Arka kamera bulunamadı")
            cameraId = backId
            val chars = cameraManager.getCameraCharacteristics(backId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw IllegalStateException("Kamera çözünürlük bilgisi alınamadı")

            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            focalRatio = if (focal == null || sensor == null) null
                else (focal.toDouble() / maxOf(sensor.width, sensor.height)).takeIf { it in 0.3..5.0 }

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
            val sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
            val photoOrientation = jpegOrientation(sensorOrientation, displayRotation())
            lensCalibration = cameraCalibration(chars, size, photoOrientation)
            val streamSize = choosePreviewSize(map.getOutputSizes(SurfaceHolder::class.java), size)
            previewSize = streamSize
            applyOrientation()
            val frame = preview.holder.surfaceFrame
            if (frame.width() != streamSize.width || frame.height() != streamSize.height) {
                // Resizing is asynchronous; surfaceChanged() calls openCamera() again once it is done.
                opening = false
                preview.holder.setFixedSize(streamSize.width, streamSize.height)
                return
            }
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
                        onFrameFailed("Kare kaydedilemedi: ${e.message}")
                    } finally { image.close() }
                }, saveHandler)
            }
            status.text = "En yüksek desteklenen: ${size.width} × ${size.height} • ${if (chosenFormat == android.graphics.ImageFormat.HEIC) "HEIC" else "JPEG"}\nÖnizleme: ${streamSize.width} × ${streamSize.height}"
            if (frames.isNotEmpty()) showFrameCount()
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

    /** Largest size up to 1080p (the limit Camera2 guarantees for previews) that best matches the photo's shape. */
    private fun choosePreviewSize(sizes: Array<Size>?, photo: Size): Size {
        val photoRatio = photo.width.toDouble() / photo.height
        return sizes.orEmpty()
            .filter { it.width <= 1920 && it.height <= 1080 }
            .minWithOrNull(
                // Rounded so that near-identical ratios (e.g. 1.333 and 1.335) compete on size instead.
                compareBy<Size> { (abs(it.width.toDouble() / it.height - photoRatio) * 20).roundToInt() }
                    .thenByDescending { it.width.toLong() * it.height }
            ) ?: Size(1280, 720)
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
                if (Build.VERSION.SDK_INT >= 28 && lensCalibration != null) {
                    set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF)
                }
            }
            previewRequest = request
            exposureLocked = false
            device.createCaptureSession(listOf(previewSurface, readerSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(request.build(), null, null)
                        runOnUiThread { updateButtons() }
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
        capturing = true
        capturePose = guide.pose
        guideView.exposing = true
        updateButtons()
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AE_LOCK, exposureLocked)
                set(CaptureRequest.CONTROL_AWB_LOCK, exposureLocked)
                if (Build.VERSION.SDK_INT >= 28 && lensCalibration != null) {
                    set(CaptureRequest.DISTORTION_CORRECTION_MODE, CaptureRequest.DISTORTION_CORRECTION_MODE_OFF)
                }
                val sensor = cameraManager.getCameraCharacteristics(cameraId!!).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(sensor, displayRotation()))
            }
            session.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    // The phone may have moved between the tap and the exposure.
                    if (capturing) capturePose = guide.pose
                }
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    // The photo is taken; saving it goes on while the user turns.
                    guideView.exposing = false
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    onFrameFailed("Çekim başarısız: ${failure.reason}")
                }
            }, null)
        } catch (e: Exception) {
            onFrameFailed("Çekim başlatılamadı: ${e.message}")
        }
    }

    private fun onFrameFailed(message: String) = runOnUiThread {
        capturing = false
        autoPaused = true
        guideView.exposing = false
        status.text = message
        updateButtons()
    }

    private fun onFrameSaved(uri: Uri, thumbnail: Bitmap?) = runOnUiThread {
        capturing = false
        guideView.exposing = false
        frames += uri
        capturePose?.let {
            guide.addFrame(it)
            guideView.addFrame(it.yaw, thumbnail)
        }
        // Keep the brightness and colours of the first frame, so that the seams do not show.
        lockExposure(true)
        showFrameCount()
        updateButtons()
    }

    private fun showFrameCount() {
        status.text = if (guide.hasFrames) {
            "${frames.size} kare hazır • yaklaşık ${guide.sweep.roundToInt()}° tarandı\nSarı noktayı halkaya getirin."
        } else {
            "${frames.size} kare hazır\nOlduğunuz yerde yana dönün; her karede öncekinin en az üçte biri görünsün."
        }
    }

    private fun lockExposure(lock: Boolean) {
        val session = captureSession ?: return
        val request = previewRequest ?: return
        request.set(CaptureRequest.CONTROL_AE_LOCK, lock)
        request.set(CaptureRequest.CONTROL_AWB_LOCK, lock)
        try {
            session.setRepeatingRequest(request.build(), null, null)
            exposureLocked = lock
        } catch (e: Exception) { status.text = "Önizleme hatası: ${e.message}" }
    }

    /** Forgets the current frames; the photos themselves stay in the gallery. */
    private fun startNewPanorama() {
        frames.clear()
        guide.clearFrames()
        guideView.clearFrames()
        lockExposure(false)
        status.text = "Yeni panorama: ilk kareyi çekin.\nÖnceki kareler galeride duruyor."
        updateButtons()
    }

    private fun stitchFrames() {
        val source = GalleryFrames(contentResolver, frames.toList())
        val memory = ActivityManager.MemoryInfo().also { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(it) }
        // The panorama takes 3 bytes per pixel. Leave room for the frames in use and half of the rest for the system.
        val maxPixels = ((memory.availMem - 600_000_000) / 2 / 3).coerceIn(12_000_000, 150_000_000)
        val hint = focalRatio
        stitching = true
        updateButtons()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread(name = "Stitcher") {
            val started = System.nanoTime()
            var uri: Uri? = null
            val message = try {
                if (!OpenCVLoader.initLocal()) throw StitchException("Görüntü işleme kütüphanesi bu telefonda çalışmıyor.")
                val result = Stitcher(source, hint, maxPixels, { percent, stage ->
                    runOnUiThread { status.text = "%$percent • $stage" }
                }, lensCalibration).stitch()
                try {
                    runOnUiThread { status.text = "%95 • Kaydediliyor" }
                    uri = savePanorama(this, result.image)
                    val skipped = if (result.skipped.isEmpty()) "" else
                        "\nYerleştirilemeyen kareler: ${result.skipped.joinToString { "${it + 1}" }} (ortak alan yetersiz)"
                    "${result.image.cols()} × ${result.image.rows()} (%.1f MP) • %.0f° • %.0f sn".format(
                        result.image.total() / 1e6, result.fieldOfViewDegrees, (System.nanoTime() - started) / 1e9
                    ) + "\nPictures/UltraPanorama" + skipped
                } finally {
                    result.image.release()
                }
            } catch (e: StitchException) {
                e.message!!
            } catch (e: OutOfMemoryError) {
                "Bellek yetmedi. Diğer uygulamaları kapatıp yeniden deneyin."
            } catch (e: Exception) {
                "Birleştirilemedi: ${e.message}"
            }
            runOnUiThread { onStitched(uri, message) }
        }
    }

    private fun onStitched(uri: Uri?, message: String) {
        stitching = false
        autoPaused = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = message
        updateButtons()
        if (uri == null || isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Panorama hazır")
            .setMessage(message)
            .setNegativeButton("Kapat", null)
            .setPositiveButton("Aç") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "Görüntüleyecek uygulama bulunamadı.", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    /** Clockwise rotation that makes a rear-camera photo upright in the same orientation as the preview. */
    private fun jpegOrientation(sensorOrientation: Int, displayRotation: Int): Int {
        val displayDegrees = when (displayRotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - displayDegrees + 360) % 360
    }

    private fun cameraCalibration(chars: CameraCharacteristics, photo: Size, orientation: Int): LensCalibration? {
        if (Build.VERSION.SDK_INT < 28) return null
        val modes = chars.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: return null
        if (CaptureRequest.DISTORTION_CORRECTION_MODE_OFF !in modes) return null
        val intrinsics = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION) ?: return null
        val distortion = chars.get(CameraCharacteristics.LENS_DISTORTION) ?: return null
        val pixels = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE) ?: return null
        if (intrinsics.size < 5 || distortion.size !in setOf(4, 5, 8, 12, 14)) return null
        if (intrinsics.take(5).any { !it.isFinite() } || intrinsics[0] <= 0f || intrinsics[1] <= 0f ||
            distortion.any { !it.isFinite() } || pixels.width <= 0 || pixels.height <= 0
        ) return null
        if (distortion.all { it == 0f }) return null

        // The camera crops the sensor to the output aspect ratio before scaling the photo.
        val scale = maxOf(photo.width.toDouble() / pixels.width, photo.height.toDouble() / pixels.height)
        val cropX = (pixels.width - photo.width / scale) / 2.0
        val cropY = (pixels.height - photo.height / scale) / 2.0
        return LensCalibration(
            photo.width, photo.height, orientation,
            intrinsics[0] * scale, intrinsics[1] * scale,
            (intrinsics[2] - cropX) * scale, (intrinsics[3] - cropY) * scale,
            intrinsics[4] * scale, distortion.map { it.toDouble() }.toDoubleArray()
        )
    }

    private fun saveFrame(bytes: ByteArray) {
        val now = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val ext = if (chosenFormat == android.graphics.ImageFormat.HEIC) "heic" else "jpg"
        val mime = if (ext == "heic") "image/heic" else "image/jpeg"
        val name = "UP_$now.$ext"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/UltraPanorama/Frames")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) return onFrameFailed("Galeriye kayıt yapılamadı.")
        val stream = contentResolver.openOutputStream(uri) ?: return onFrameFailed("Galeriye kayıt yapılamadı.")
        stream.use { out: OutputStream -> out.write(bytes) }
        // The strip can do without a thumbnail; the photo itself is safe by now.
        val small = try { thumbnail(bytes, ext == "jpg", 400) } catch (_: Exception) { null }
        onFrameSaved(uri, small)
    }

    private fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) { }
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) { }
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) { }
        imageReader = null
        previewRequest = null
        capturing = false
        guideView.exposing = false
        updateButtons()
    }

    override fun onDestroy() {
        closeCamera()
        saveThread.quitSafely()
        super.onDestroy()
    }

    private companion object {
        const val STATE_FRAMES = "frames"
        const val SETTING_AUTO = "autoCapture"
    }
}

/** SurfaceView that fills as much of its parent as it can without distorting the camera image. */
private class AspectRatioSurfaceView(context: Context) : SurfaceView(context) {
    private var ratio = 0f

    fun setAspectRatio(size: Size) {
        ratio = size.width.toFloat() / size.height
        requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        when {
            ratio == 0f -> setMeasuredDimension(width, height)
            width > height * ratio -> setMeasuredDimension((height * ratio).roundToInt(), height)
            else -> setMeasuredDimension(width, (width / ratio).roundToInt())
        }
    }
}
