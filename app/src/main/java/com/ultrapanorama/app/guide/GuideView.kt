package com.ultrapanorama.app.guide

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import com.ultrapanorama.app.guide.CaptureGuide.Status
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Draws the [guide] over the camera [preview], which must be a sibling in the same parent:
 * - a hint at the top,
 * - a level and a plumb line fixed to the scene, which cross at the next frame's centre, and a ring to bring there,
 * - a strip with the frames taken so far and an arrow that shows where the camera points.
 */
@SuppressLint("ViewConstructor") // Only created from code.
class GuideView(context: Context, private val guide: CaptureGuide, private val preview: View) : View(context) {
    private class Thumbnail(val yaw: Double, val image: Bitmap?)

    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        setShadowLayer(2 * density, 0f, 0f, Color.BLACK)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val photo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val path = Path()
    private val area = RectF()
    private val strip = RectF()
    private val box = RectF()
    private val crop = Rect()
    private val thumbnails = mutableListOf<Thumbnail>()
    private var wasAligned = false

    /** While a photo is being exposed, the user is asked to keep still. */
    var exposing = false
        set(value) {
            if (field && !value) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            field = value
            invalidate()
        }

    fun addFrame(yaw: Double, image: Bitmap?) {
        thumbnails += Thumbnail(yaw, image)
        refresh()
    }

    fun clearFrames() {
        thumbnails.clear()
        refresh()
    }

    /** Call after the guide has changed. */
    fun refresh() {
        val aligned = guide.status == Status.ALIGNED
        if (aligned && !wasAligned) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        wasAligned = aligned
        if (contentDescription != guide.hint) contentDescription = guide.hint
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pose = guide.pose ?: return
        area.set(preview.left.toFloat(), preview.top.toFloat(), preview.right.toFloat(), preview.bottom.toFloat())
        val margin = 8 * density
        strip.set(area.left, area.bottom - margin - 0.2f * minOf(area.width(), area.height()), area.right, area.bottom - margin)
        canvas.save()
        canvas.clipRect(area)
        canvas.save()
        canvas.clipRect(area.left, area.top, area.right, strip.top)
        drawAlignment(canvas, pose)
        canvas.restore()
        drawStrip(canvas, pose)
        drawHint(canvas)
        canvas.restore()
    }

    private fun drawAlignment(canvas: Canvas, pose: Pose) {
        val radius = 20 * density
        val x = area.centerX()
        val y = area.centerY()
        val spot = guide.targetSpots().firstOrNull()
        val target = spot?.let { floatArrayOf(x + (it.x * area.width()).toFloat(), y + (it.y * area.width()).toFloat()) }
            ?.takeIf { it[0] in area.left..area.right }
        val height = guide.heightSpot()

        // Fixed marks at the picture's edges, for the lines to meet.
        line.strokeWidth = 2 * density
        line.color = Color.WHITE
        val tick = 14 * density
        canvas.drawLine(area.left, y, area.left + tick, y, line)
        canvas.drawLine(area.right - tick, y, area.right, y, line)

        // Level line at the height to keep, and a plumb line through the next frame's centre. Both belong to the scene.
        val level = abs(pose.roll) <= CaptureGuide.MAX_ROLL
        val lineX = target?.get(0) ?: (x + (height.x * area.width()).toFloat())
        val lineY = target?.get(1) ?: (y + (height.y * area.width()).toFloat())
        val long = hypot(area.width(), area.height())
        val atHeight = abs(guide.pitchError) <= 3
        canvas.save()
        canvas.rotate(-pose.roll.toFloat(), lineX, lineY)
        line.strokeWidth = 1.5f * density
        line.color = if (level && atHeight) GREEN else AMBER
        canvas.drawLine(lineX - long, lineY, lineX + long, lineY, line)
        if (target != null || !guide.hasFrames) {
            line.color = if (level && (guide.status == Status.ALIGNED || !guide.hasFrames)) GREEN else AMBER
            canvas.drawLine(lineX, lineY - long, lineX, lineY + long, line)
        }
        canvas.restore()

        if (target != null) {
            fill.color = if (guide.status == Status.ALIGNED) GREEN else AMBER
            canvas.drawCircle(target[0], target[1], 0.5f * radius, fill)
        } else {
            // The next frame is outside the picture; point the way.
            if (guide.targetYaw != null) {
                val direction = if (guide.turnRight) 1 else -1
                fill.color = if (guide.status == Status.TOO_FAR) RED else AMBER
                drawArrow(canvas, (if (direction > 0) area.right else area.left) - direction * 26 * density, y, 1.6f * radius, direction)
            }
        }
        line.strokeWidth = 3 * density
        line.color = when (guide.status) {
            Status.ALIGNED, Status.COMPLETE -> GREEN
            Status.TOO_FAR, Status.TILTED -> RED
            else -> Color.WHITE
        }
        canvas.drawCircle(x, y, radius, line)
        if (guide.autoCapture && guide.holdProgress > 0) {
            // Fills up while the phone is held still.
            line.color = Color.WHITE
            line.strokeWidth = 5 * density
            box.set(x - 1.4f * radius, y - 1.4f * radius, x + 1.4f * radius, y + 1.4f * radius)
            canvas.drawArc(box, -90f, (360 * guide.holdProgress).toFloat(), false, line)
        }
    }

    private fun drawStrip(canvas: Canvas, pose: Pose) {
        val range = guide.stripRange()
        val scale = strip.width() / (range.endInclusive - range.start)
        fun at(yaw: Double) = strip.left + ((yaw - range.start) * scale).toFloat()

        fill.color = Color.argb(120, 40, 40, 40)
        canvas.drawRect(strip, fill)
        val half = (guide.fieldOfView / 2 * scale).toFloat()
        for (frame in thumbnails) {
            box.set(at(frame.yaw) - half, strip.top, at(frame.yaw) + half, strip.bottom)
            val image = frame.image
            if (image == null) {
                fill.color = Color.argb(150, 120, 150, 160)
                canvas.drawRect(box, fill)
            } else {
                // Fill the box without distortion, cutting off what does not fit.
                val shape = box.width() / box.height()
                val w = minOf(image.width.toFloat(), image.height * shape)
                val h = w / shape
                crop.set(
                    ((image.width - w) / 2).roundToInt(), ((image.height - h) / 2).roundToInt(),
                    ((image.width + w) / 2).roundToInt(), ((image.height + h) / 2).roundToInt()
                )
                canvas.drawBitmap(image, crop, box, photo)
            }
        }

        // The line to follow, and a frame around the place of the next photo.
        val middle = strip.centerY()
        line.color = Color.WHITE
        line.strokeWidth = 1.5f * density
        canvas.drawLine(strip.left, middle, strip.right, middle, line)
        guide.targetYaw?.let { yaw ->
            line.color = if (guide.status == Status.ALIGNED) GREEN else AMBER
            line.strokeWidth = 2 * density
            canvas.drawLine(at(yaw), strip.top + 3 * density, at(yaw), strip.bottom - 3 * density, line)
        }

        // The arrow leaves the line when the camera points too high or too low.
        val offset = (guide.pitchError / 12).coerceIn(-1.0, 1.0).toFloat() * (strip.height() / 2 - 10 * density)
        val direction = if (guide.turnRight) 1 else -1
        fill.color = when (guide.status) {
            Status.ALIGNED -> GREEN
            Status.TOO_FAR -> RED
            else -> Color.WHITE
        }
        drawArrow(canvas, at(pose.yaw), middle - offset, 26 * density, direction)

        if (guide.hasFrames) {
            label.textAlign = Paint.Align.RIGHT
            label.textSize = sp(12f)
            label.setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
            canvas.drawText("${guide.sweep.roundToInt()}° / 360°", strip.right - 8 * density, strip.top - 6 * density, label)
        }
    }

    /** A thick arrow centred on (x, y). [direction] is 1 for right and -1 for left. */
    private fun drawArrow(canvas: Canvas, x: Float, y: Float, length: Float, direction: Int) {
        val d = direction * length
        path.rewind()
        path.moveTo(x + d / 2, y)
        path.lineTo(x - 0.1f * d, y - 0.42f * length)
        path.lineTo(x - 0.1f * d, y - 0.2f * length)
        path.lineTo(x - d / 2, y - 0.2f * length)
        path.lineTo(x - d / 2, y + 0.2f * length)
        path.lineTo(x - 0.1f * d, y + 0.2f * length)
        path.lineTo(x - 0.1f * d, y + 0.42f * length)
        path.close()
        fill.setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
        canvas.drawPath(path, fill)
        fill.clearShadowLayer()
    }

    private fun drawHint(canvas: Canvas) {
        val text = if (exposing) "Kıpırdatmayın, çekiliyor" else guide.hint
        if (text.isEmpty()) return
        label.textAlign = Paint.Align.CENTER
        label.textSize = sp(15f)
        label.clearShadowLayer()
        val half = label.measureText(text) / 2 + 12 * density
        val top = area.top + 10 * density
        box.set(area.centerX() - half, top, area.centerX() + half, top + label.textSize + 14 * density)
        fill.color = Color.argb(150, 60, 60, 60)
        canvas.drawRoundRect(box, 6 * density, 6 * density, fill)
        canvas.drawText(text, box.centerX(), box.centerY() - (label.ascent() + label.descent()) / 2, label)
    }

    private fun sp(size: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)

    private companion object {
        val GREEN = Color.rgb(102, 230, 140)
        val AMBER = Color.rgb(255, 193, 60)
        val RED = Color.rgb(255, 100, 90)
    }
}
