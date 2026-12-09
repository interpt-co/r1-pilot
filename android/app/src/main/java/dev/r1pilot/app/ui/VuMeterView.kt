package dev.r1pilot.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Dual-mode, zero-idle-draw audio waveform + transcribing loading spinner.
 *
 * - Recording mode: vivid 18-bar luminous-orange live waveform (redraws only on pushLevel()).
 * - Loading mode: smooth 30fps custom Canvas orbital spinner (works even when Android
 *   animator_duration_scale=0 for ultra-low battery, and stops all draw ticks when idle).
 */
class VuMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val barCount = 18
    private val history = FloatArray(barCount) { 0.14f }
    private var cursor = 0

    private var isLoading = false
    private var spinAngle = 0f
    private val arcBounds = RectF()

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
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF252A36.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 8f
    }
    private val spinnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF5000.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }
    private val highlightArcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFA876.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }

    private val spinTicker = object : Runnable {
        override fun run() {
            if (!isLoading) return
            spinAngle = (spinAngle + 12f) % 360f
            invalidate()
            postDelayed(this, 33L) // ~30 fps only while transcribing/sending
        }
    }

    fun pushLevel(level: Float) {
        if (isLoading) return
        history[cursor] = level.coerceIn(0.14f, 1f)
        cursor = (cursor + 1) % barCount
        postInvalidate()
    }

    fun reset() {
        setLoading(false)
        history.fill(0.16f)
        postInvalidate()
    }

    fun setLoading(loading: Boolean) {
        if (isLoading == loading) return
        isLoading = loading
        removeCallbacks(spinTicker)
        if (loading) {
            spinAngle = 0f
            post(spinTicker)
        } else {
            postInvalidate()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(spinTicker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (isLoading) {
            val radius = (minOf(w, h) * 0.38f).coerceAtLeast(18f)
            val cx = w / 2f
            val cy = h / 2f
            arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawCircle(cx, cy, radius, trackPaint)
            canvas.drawArc(arcBounds, spinAngle, 110f, false, spinnerPaint)
            canvas.drawArc(arcBounds, (spinAngle + 82f) % 360f, 28f, false, highlightArcPaint)
            // Subtle breathing core dot
            val pulse = 5f + 2.5f * kotlin.math.sin(Math.toRadians(spinAngle * 2.0)).toFloat()
            canvas.drawCircle(cx, cy, pulse, warmPaint)
            return
        }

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
