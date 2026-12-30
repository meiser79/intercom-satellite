package me.meiser79.intercomsatellite

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.sin

/**
 * Voice level bars drawn with theme colors (primary = active, surface variant = idle). With a
 * threshold, as for the baby monitor, it is one bar filling from the left with the threshold
 * marked across it, and dragging sets the threshold.
 */
class LevelMeter(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var level: () -> Double = { 0.0 }
    private var threshold: (() -> Double)? = null
    private var onThreshold: ((Double) -> Unit)? = null
    private val activeColor = Ui.primary(context)
    private val markColor = Ui.color(context, com.google.android.material.R.attr.colorOnSurface)
    private var idleColor =
        Ui.color(context, com.google.android.material.R.attr.colorSurfaceVariant)

    init {
        // Sibling cards use the same container color; keep idle bars visible on it.
        val container = Ui.color(context, com.google.android.material.R.attr.colorOutlineVariant)
        if (container != 0) idleColor = container
    }

    fun setLevelSource(source: () -> Double) {
        level = source
    }

    /** Shows a threshold on the scale of the level, which dragging changes; null for the bars. */
    fun setThreshold(source: (() -> Double)?, change: ((Double) -> Unit)?) {
        threshold = source
        onThreshold = change
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val value = level().coerceIn(0.0, 1.0).toFloat()
        val mark = threshold
        if (mark != null) {
            drawThreshold(canvas, value, mark().coerceIn(0.0, 1.0).toFloat())
            return
        }
        val unit = 12 * density
        val space = 7 * density
        val total = BARS * unit + (BARS - 1) * space
        val left = (width - total) / 2f
        paint.color = if (value > 0.02f) activeColor else idleColor
        for (i in 0 until BARS) {
            val wave = (0.4 + 0.6 * sin((i + 1) * 1.9)).toFloat()
            val height = 12 * density + value * 70 * density * wave
            val x = left + i * (unit + space)
            canvas.drawRoundRect(
                x,
                (getHeight() - height) / 2f,
                x + unit,
                (getHeight() + height) / 2f,
                6 * density,
                6 * density,
                paint,
            )
        }
    }

    private fun drawThreshold(canvas: Canvas, value: Float, mark: Float) {
        val inset = MARK_HALF * density
        val track = width - 2 * inset
        val thick = 16 * density
        val top = (height - thick) / 2f
        paint.color = idleColor
        canvas.drawRoundRect(inset, top, inset + track, top + thick, thick / 2, thick / 2, paint)
        paint.color = activeColor
        paint.alpha = if (value >= mark) 255 else 110
        canvas.drawRoundRect(inset, top, inset + track * value, top + thick, thick / 2, thick / 2, paint)
        paint.alpha = 255
        paint.color = markColor
        val x = inset + track * mark
        canvas.drawRoundRect(
            x - 2 * density,
            4 * density,
            x + 2 * density,
            height - 4 * density,
            2 * density,
            2 * density,
            paint,
        )
    }

    @SuppressLint("ClickableViewAccessibility") // a tap still clicks it
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val change = onThreshold ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val inset = MARK_HALF * density
                change(((event.x - inset) / (width - 2 * inset)).toDouble().coerceIn(0.0, 1.0))
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private companion object {
        const val BARS = 12

        /** Room at either end for the threshold's mark, in dp. */
        const val MARK_HALF = 8
    }
}
