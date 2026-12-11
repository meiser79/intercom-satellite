package me.meiser79.intercomsatellite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

/** Voice level bars drawn with theme colors (primary = active, surface variant = idle). */
class LevelMeter(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var level: () -> Double = { 0.0 }
    private val activeColor = Ui.primary(context)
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

    override fun onDraw(canvas: Canvas) {
        val value = level().coerceIn(0.0, 1.0).toFloat()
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

    private companion object {
        const val BARS = 12
    }
}
