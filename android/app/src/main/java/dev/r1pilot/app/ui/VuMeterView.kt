package dev.r1pilot.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Vivid, zero-idle-draw live audio waveform view.
 * Only redraws while pushLevel() is called during active PTT dictation (0 GPU wakeups while idle).
 */
class VuMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val barCount = 18
    private val history = FloatArray(barCount) { 0.14f }
    private var cursor = 0

    private val brightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF4D00.toInt()
        style = Paint.Style.FILL
    }
    private val warmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF8A4C.toInt()
        style = Paint.Style.FILL
    }
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF6E280A.toInt()
        style = Paint.Style.FILL
    }

    fun pushLevel(level: Float) {
        history[cursor] = level.coerceIn(0.14f, 1f)
        cursor = (cursor + 1) % barCount
        postInvalidate()
    }

    fun reset() {
        history.fill(0.16f)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val gap = 5f
        val barW = (w - gap * (barCount - 1)) / barCount
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val idx = (cursor + i) % barCount
            val amp = history[idx].coerceIn(0.14f, 1f)
            val barH = (h * 0.92f * amp).coerceAtLeast(12f)
            val left = i * (barW + gap)
            val top = centerY - barH / 2f
            val paint = when {
                amp > 0.55f -> warmPaint
                amp > 0.22f -> brightPaint
                else -> basePaint
            }
            canvas.drawRoundRect(left, top, left + barW, top + barH, 6f, 6f, paint)
        }
    }
}
