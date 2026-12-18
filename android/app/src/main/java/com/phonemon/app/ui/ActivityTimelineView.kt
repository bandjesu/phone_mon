package com.phonemon.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.phonemon.app.core.LocalActivityAggregator

/**
 * Renders a simple 24-hour usage bar chart using hardcoded 15-minute intervals.
 */
class ActivityTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var buckets: List<LocalActivityAggregator.QuarterHourBucket> = emptyList()

    private val screenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3B82F6")
        style = Paint.Style.FILL
    }
    private val pipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.FILL
    }
    private val lockedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A855F7")
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        strokeWidth = dp(1f)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = dp(11f)
    }

    fun setBuckets(items: List<LocalActivityAggregator.QuarterHourBucket>) {
        buckets = items
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val labelAreaH = dp(20f)
        val topPad = dp(6f)
        val chartBottom = (h - labelAreaH).coerceAtLeast(topPad + 1f)
        val chartH = chartBottom - topPad

        // Draw baseline and 6-hour vertical guide ticks.
        canvas.drawLine(0f, chartBottom, w, chartBottom, gridPaint)
        val ticks = listOf(0f to "00:00", 0.25f to "06:00", 0.5f to "12:00", 0.75f to "18:00", 1f to "24:00")
        for ((frac, text) in ticks) {
            val x = w * frac
            canvas.drawLine(x, topPad, x, chartBottom, gridPaint)
            val textW = labelPaint.measureText(text)
            val tx = when (frac) {
                0f -> 0f
                1f -> (w - textW).coerceAtLeast(0f)
                else -> (x - textW / 2f).coerceIn(0f, (w - textW).coerceAtLeast(0f))
            }
            canvas.drawText(text, tx, h - dp(4f), labelPaint)
        }

        if (buckets.isEmpty()) return
        val count = buckets.size
        val colW = w / count.toFloat()
        val gap = (colW * 0.18f).coerceAtMost(dp(1.5f))
        val barW = (colW - gap).coerceAtLeast(1f)

        for (i in 0 until count) {
            val b = buckets[i]
            val bucketSpan = (b.endMs - b.startMs).coerceAtLeast(1L).toFloat()
            val screenFrac = (b.screenMs / bucketSpan).coerceIn(0f, 1f)
            val pipFrac = (b.pipMs / bucketSpan).coerceIn(0f, 1f)
            val lockedFrac = (b.lockedMediaMs / bucketSpan).coerceIn(0f, 1f)
            val total = screenFrac + pipFrac + lockedFrac
            if (total <= 0f) continue

            val scale = if (total > 1f) 1f / total else 1f
            val left = i * colW + gap / 2f
            val right = left + barW
            var y = chartBottom

            if (screenFrac > 0f) {
                val segH = (screenFrac * scale * chartH).coerceAtLeast(dp(2f))
                val top = (y - segH).coerceAtLeast(topPad)
                canvas.drawRect(left, top, right, y, screenPaint)
                y = top
            }
            if (pipFrac > 0f) {
                val segH = (pipFrac * scale * chartH).coerceAtLeast(dp(2f))
                val top = (y - segH).coerceAtLeast(topPad)
                canvas.drawRect(left, top, right, y, pipPaint)
                y = top
            }
            if (lockedFrac > 0f) {
                val segH = (lockedFrac * scale * chartH).coerceAtLeast(dp(2f))
                val top = (y - segH).coerceAtLeast(topPad)
                canvas.drawRect(left, top, right, y, lockedPaint)
            }
        }
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
