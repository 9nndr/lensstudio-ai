package com.lensstudio.ai

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * Interactive Before / After comparison slider inspired by https://lensai.pro
 */
class BeforeAfterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var beforeBitmap: Bitmap? = null
        set(value) { field = value; invalidate() }
    var afterBitmap: Bitmap? = null
        set(value) { field = value; invalidate() }

    /** Split ratio 0f (all after) .. 1f (all before). */
    var split: Float = 0.5f
        set(value) { field = value.coerceIn(0.05f, 0.95f); invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6F2F3ED.toInt()
        strokeWidth = 3f
    }
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = StudioTheme.INK }
    private val gripArrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = StudioTheme.LINE
        strokeWidth = 4f
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xC412160D.toInt() }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = StudioTheme.INK
        textSize = 26f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val clipPath = Path()
    private val dstRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = 34f
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w, h, radius, radius, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawColor(StudioTheme.PANEL)

        val after = afterBitmap
        val before = beforeBitmap ?: after
        if (after != null) {
            fitCenter(after, w, h, dstRect)
            canvas.drawBitmap(after, null, dstRect, paint)
        }
        val splitX = w * split
        if (before != null) {
            fitCenter(before, w, h, dstRect)
            canvas.save()
            canvas.clipRect(0f, 0f, splitX, h)
            canvas.drawBitmap(before, null, dstRect, paint)
            canvas.restore()
        }

        // Divider line & draggable grip handle matching lensai.pro
        canvas.drawLine(splitX, 0f, splitX, h, linePaint)
        val cy = h / 2f
        val gripW = 46f; val gripH = 58f
        canvas.drawRoundRect(splitX - gripW / 2f, cy - gripH / 2f, splitX + gripW / 2f, cy + gripH / 2f, 14f, 14f, gripPaint)
        canvas.drawLine(splitX - 9f, cy - 9f, splitX - 15f, cy, gripArrow)
        canvas.drawLine(splitX - 15f, cy, splitX - 9f, cy + 9f, gripArrow)
        canvas.drawLine(splitX + 9f, cy - 9f, splitX + 15f, cy, gripArrow)
        canvas.drawLine(splitX + 15f, cy, splitX + 9f, cy + 9f, gripArrow)

        // Corner labels
        drawBadge(canvas, StudioTheme.t("الأصل", "BEFORE"), 22f, 22f, StudioTheme.INK)
        val aiLbl = StudioTheme.t("محسّن AI", "AI ENHANCED")
        val tw = badgeText.measureText(aiLbl)
        drawBadge(canvas, aiLbl, w - tw - 54f, 22f, StudioTheme.ACCENT)

        canvas.restore()
    }

    private fun drawBadge(canvas: Canvas, text: String, x: Float, y: Float, textColor: Int) {
        val tw = badgeText.measureText(text)
        canvas.drawRoundRect(x, y, x + tw + 32f, y + 44f, 12f, 12f, badgeBg)
        badgeText.color = textColor
        canvas.drawText(text, x + 16f, y + 31f, badgeText)
    }

    private fun fitCenter(bmp: Bitmap, w: Float, h: Float, out: RectF) {
        val scale = maxOf(w / bmp.width, h / bmp.height)
        val dw = bmp.width * scale
        val dh = bmp.height * scale
        val dx = (w - dw) / 2f
        val dy = (h - dh) / 2f
        out.set(dx, dy, dx + dw, dy + dh)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                split = event.x / width.toFloat().coerceAtLeast(1f)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
