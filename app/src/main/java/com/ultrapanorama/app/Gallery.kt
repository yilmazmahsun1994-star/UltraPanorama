package com.ultrapanorama.app

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.ultrapanorama.app.stitch.FrameSource
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Reads captured frames back from the gallery. */
class GalleryFrames(private val resolver: ContentResolver, private val uris: List<Uri>) : FrameSource {
    override val count get() = uris.size

    override fun orientationDegrees(index: Int): Int? {
        if (resolver.getType(uris[index]) != "image/jpeg") return null
        return when (orientation(index)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }

    override fun longSide(index: Int): Int {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open(index).use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0) throw IOException("${index + 1}. kare okunamadı")
        return maxOf(options.outWidth, options.outHeight)
    }

    override fun load(index: Int, minLongSide: Int): Mat {
        val full = longSide(index)
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (full / (inSampleSize * 2) >= minLongSide) inSampleSize *= 2
        }
        val bitmap = open(index).use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("${index + 1}. kare okunamadı")
        val image = Mat()
        Utils.bitmapToMat(bitmap, image)
        bitmap.recycle()
        Imgproc.cvtColor(image, image, Imgproc.COLOR_RGBA2BGR)
        when (orientation(index)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> Core.rotate(image, image, Core.ROTATE_90_CLOCKWISE)
            ExifInterface.ORIENTATION_ROTATE_180 -> Core.rotate(image, image, Core.ROTATE_180)
            ExifInterface.ORIENTATION_ROTATE_270 -> Core.rotate(image, image, Core.ROTATE_90_COUNTERCLOCKWISE)
        }
        return image
    }

    /** BitmapFactory turns HEIC photos upright by itself, but leaves JPEG photos as they were stored. */
    private fun orientation(index: Int): Int {
        if (resolver.getType(uris[index]) != "image/jpeg") return ExifInterface.ORIENTATION_NORMAL
        return open(index).use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    }

    private fun open(index: Int) = resolver.openInputStream(uris[index]) ?: throw IOException("${index + 1}. kare bulunamadı")
}

/** Decodes a small upright copy of a photo, about [size] pixels wide, or null if that fails. */
fun thumbnail(photo: ByteArray, isJpeg: Boolean, size: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(photo, 0, photo.size, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (options.outWidth / (options.inSampleSize * 2) >= size) options.inSampleSize *= 2
    val bitmap = BitmapFactory.decodeByteArray(photo, 0, photo.size, options) ?: return null
    val degrees = if (!isJpeg) 0f else {
        when (ExifInterface(photo.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
    }
    if (degrees == 0f) return bitmap
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { setRotate(degrees) }, true)
}

/** Saves a finished panorama as a JPEG in Pictures/UltraPanorama. */
fun savePanorama(context: Context, image: Mat): Uri {
    // OpenCV writes the file row by row, so the compressed image never has to fit in the Java heap.
    val file = File(context.cacheDir, "panorama.jpg")
    val resolver = context.contentResolver
    try {
        if (!Imgcodecs.imwrite(file.path, image, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 95))) throw IOException("JPEG yazılamadı")
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "PANO_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/UltraPanorama")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Galeriye kayıt yapılamadı")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Galeriye kayıt yapılamadı")).use { out -> file.inputStream().use { it.copyTo(out) } }
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return uri
    } finally {
        file.delete()
    }
}
