package com.scanfordzion.bingwa

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Strongly typed bucket model for the Mon-Sun (EAT) Sales & Fulfillment chart.
 *
 * @property label Axis label (e.g., "Mon", "Tue", ..., "Sun").
 * @property total Total KSh revenue/sales recorded for this bucket.
 * @property fulfilled Count of fulfilled bundle orders in this bucket.
 * @property airtimeUsed Optional KSh airtime deducted (agent cost) in this bucket.
 */
data class ChartBucket(
    val label: String,
    val total: Double = 0.0,
    val fulfilled: Int = 0,
    val airtimeUsed: Double = 0.0
)

/**
 * Always-visible dark-mode Canvas vertical bar chart (Mon-Sun EAT) with:
 * - Y-axis labeled in KSh and dashed horizontal gridlines.
 * - Zero-height baseline bars when no fulfilled orders exist (never hidden behind an empty card).
 * - Tap-to-inspect tooltip showing KSh total, fulfilled count, and airtime used.
 * - Zero external chart library dependencies.
 */
class SalesChartView(context: Context) : View(context) {

    private class BarHitSlot(
        val left: Float,
        val right: Float,
        val centerX: Float,
        val topY: Float,
        val bucket: ChartBucket
    )

    private var buckets: List<ChartBucket> = DEFAULT_WEEK_BUCKETS
    private var selectedIndex: Int = -1
    private var hitSlots: List<BarHitSlot> = emptyList()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24344D")
        strokeWidth = dpF(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dpF(4f), dpF(4f)), 0f)
    }

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        strokeWidth = dpF(1.2f)
        style = Paint.Style.STROKE
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = spF(10f)
        typeface = Typeface.MONOSPACE
    }

    private val yTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textSize = spF(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val primaryBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val secondaryBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.FILL
    }

    private val emptyBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3394A3B8")
        style = Paint.Style.FILL
    }

    private val highlightColumnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1A22D3EE")
        style = Paint.Style.FILL
    }

    private val tooltipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E60F172A")
        style = Paint.Style.FILL
    }

    private val tooltipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6622D3EE")
        strokeWidth = dpF(1f)
        style = Paint.Style.STROKE
    }

    private val tooltipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F8FAFC")
        textSize = spF(10.5f)
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.LEFT
    }

    private val barRect = RectF()
    private val tooltipRect = RectF()

    init {
        isClickable = true
    }

    /** Updates chart buckets. Falls back to zeroed Mon-Sun (EAT) buckets when empty. */
    fun setData(data: List<ChartBucket>) {
        buckets = if (data.isEmpty()) DEFAULT_WEEK_BUCKETS else data
        if (selectedIndex >= buckets.size) {
            selectedIndex = -1
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val minHeight = dpF(196f).toInt()
        val resolvedW = resolveSize(suggestedMinimumWidth, widthMeasureSpec)
        val resolvedH = resolveSize(max(suggestedMinimumHeight, minHeight), heightMeasureSpec)
        setMeasuredDimension(resolvedW, resolvedH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val displayBuckets: List<ChartBucket> = if (buckets.isEmpty()) DEFAULT_WEEK_BUCKETS else buckets

        val padL = dpF(46f)
        val padR = dpF(12f)
        val padT = dpF(28f)
        val padB = dpF(30f)
        val plotW = (w - padL - padR).coerceAtLeast(1f)
        val plotH = (h - padT - padB).coerceAtLeast(1f)
        val baselineY = padT + plotH

        var rawMaxKes = 0.0
        var hasAnyValues = false
        var hasAirtimeSeries = false
        for (bucket in displayBuckets) {
            val totalVal = bucket.total.coerceAtLeast(0.0)
            val airVal = bucket.airtimeUsed.coerceAtLeast(0.0)
            if (totalVal > rawMaxKes) rawMaxKes = totalVal
            if (airVal > rawMaxKes) rawMaxKes = airVal
            if (totalVal > 0.0 || bucket.fulfilled > 0 || airVal > 0.0) hasAnyValues = true
            if (airVal > 0.0) hasAirtimeSeries = true
        }
        val maxVal: Double = if (rawMaxKes > 0.0) rawMaxKes else 100.0

        // Rotated Y-axis unit label ("KSh")
        canvas.save()
        canvas.rotate(-90f, dpF(11f), padT + plotH / 2f)
        canvas.drawText("KSh", dpF(11f), padT + plotH / 2f + dpF(3f), yTitlePaint)
        canvas.restore()

        // Horizontal dashed grid lines + Y-axis KSh ticks
        axisTextPaint.textAlign = Paint.Align.RIGHT
        val steps = 3
        for (i in 0..steps) {
            val fraction = i.toFloat() / steps.toFloat()
            val y = baselineY - fraction * plotH
            if (i == 0) {
                canvas.drawLine(padL, y, w - padR, y, baselinePaint)
            } else {
                canvas.drawLine(padL, y, w - padR, y, gridPaint)
            }
            val labelVal = (maxVal * fraction).roundToInt()
            canvas.drawText(labelVal.toString(), padL - dpF(6f), y + dpF(3.5f), axisTextPaint)
        }

        // Gradient for active KSh bars
        primaryBarPaint.shader = LinearGradient(
            0f, padT, 0f, baselineY,
            Color.parseColor("#10B981"),
            Color.parseColor("#06B6D4"),
            Shader.TileMode.CLAMP
        )

        val count = displayBuckets.size
        val slotW = plotW / count.toFloat()
        val maxBarW = dpF(18f)
        val minBarW = dpF(6f)
        val singleBarW = (slotW * 0.56f).coerceIn(minBarW, maxBarW)
        val pairedBarW = ((slotW - dpF(8f)) / 2f).coerceIn(minBarW, dpF(13f))
        val cornerRadius = dpF(3f)
        val zeroCapH = dpF(2f)

        val newHitSlots = ArrayList<BarHitSlot>(count)

        for (idx in displayBuckets.indices) {
            val bucket = displayBuckets[idx]
            val slotLeft = padL + idx * slotW
            val slotRight = slotLeft + slotW
            val cx = slotLeft + slotW / 2f

            if (idx == selectedIndex) {
                barRect.set(slotLeft + dpF(1f), padT, slotRight - dpF(1f), baselineY)
                canvas.drawRoundRect(barRect, dpF(4f), dpF(4f), highlightColumnPaint)
            }

            val totalKes = bucket.total.coerceAtLeast(0.0)
            val airtimeKes = bucket.airtimeUsed.coerceAtLeast(0.0)

            val totalBarH: Float = if (hasAnyValues && totalKes > 0.0) {
                ((totalKes / maxVal) * plotH.toDouble()).toFloat().coerceAtLeast(dpF(3f))
            } else {
                zeroCapH
            }

            val primaryTopY = baselineY - totalBarH

            if (hasAirtimeSeries) {
                val gap = dpF(2f)
                // Primary revenue/total bar (left)
                val pLeft = cx - pairedBarW - gap / 2f
                val pRight = cx - gap / 2f
                barRect.set(pLeft, primaryTopY, pRight, baselineY)
                canvas.drawRoundRect(
                    barRect,
                    cornerRadius,
                    cornerRadius,
                    if (totalKes > 0.0) primaryBarPaint else emptyBarPaint
                )

                // Companion airtime-used bar (right)
                val aH: Float = if (hasAnyValues && airtimeKes > 0.0) {
                    ((airtimeKes / maxVal) * plotH.toDouble()).toFloat().coerceAtLeast(dpF(3f))
                } else {
                    zeroCapH
                }
                val aLeft = cx + gap / 2f
                val aRight = cx + pairedBarW + gap / 2f
                barRect.set(aLeft, baselineY - aH, aRight, baselineY)
                canvas.drawRoundRect(
                    barRect,
                    cornerRadius,
                    cornerRadius,
                    if (airtimeKes > 0.0) secondaryBarPaint else emptyBarPaint
                )
            } else {
                val bLeft = cx - singleBarW / 2f
                val bRight = cx + singleBarW / 2f
                barRect.set(bLeft, primaryTopY, bRight, baselineY)
                canvas.drawRoundRect(
                    barRect,
                    cornerRadius,
                    cornerRadius,
                    if (totalKes > 0.0) primaryBarPaint else emptyBarPaint
                )
            }

            newHitSlots.add(
                BarHitSlot(
                    left = slotLeft,
                    right = slotRight,
                    centerX = cx,
                    topY = primaryTopY,
                    bucket = bucket
                )
            )
        }

        hitSlots = newHitSlots

        // X-axis day labels (Mon-Sun EAT)
        drawXLabels(canvas, displayBuckets, padL, plotW, h)

        // Tap tooltip overlay for selected bar
        if (selectedIndex in hitSlots.indices) {
            drawTooltip(canvas, hitSlots[selectedIndex], w, padT)
        }
    }

    private fun drawXLabels(
        canvas: Canvas,
        displayBuckets: List<ChartBucket>,
        padL: Float,
        plotW: Float,
        totalH: Float
    ) {
        if (displayBuckets.isEmpty()) return
        val count = displayBuckets.size
        val slotW = plotW / count.toFloat()
        val stride = when {
            count <= 7 -> 1
            count <= 14 -> 2
            else -> 4
        }
        axisTextPaint.textAlign = Paint.Align.CENTER
        for (idx in displayBuckets.indices) {
            if (idx % stride == 0 || idx == count - 1) {
                val cx = padL + idx * slotW + slotW / 2f
                canvas.drawText(displayBuckets[idx].label, cx, totalH - dpF(7f), axisTextPaint)
            }
        }
    }

    private fun drawTooltip(canvas: Canvas, slot: BarHitSlot, viewW: Float, plotTop: Float) {
        val b = slot.bucket
        val totalText = b.total.roundToInt()
        val text = if (b.airtimeUsed > 0.0) {
            val airText = b.airtimeUsed.roundToInt()
            "${b.label}: KSh $totalText · ${b.fulfilled} ok · Air $airText"
        } else {
            "${b.label}: KSh $totalText · ${b.fulfilled} fulfilled"
        }

        val textW = tooltipTextPaint.measureText(text)
        val padH = dpF(8f)
        val boxW = textW + padH * 2f
        val boxH = dpF(21f)
        val desiredLeft = slot.centerX - boxW / 2f
        val boxLeft = desiredLeft.coerceIn(dpF(4f), (viewW - boxW - dpF(4f)).coerceAtLeast(dpF(4f)))
        val boxTop = (plotTop - boxH - dpF(2f)).coerceAtLeast(dpF(2f))

        tooltipRect.set(boxLeft, boxTop, boxLeft + boxW, boxTop + boxH)
        canvas.drawRoundRect(tooltipRect, dpF(6f), dpF(6f), tooltipBgPaint)
        canvas.drawRoundRect(tooltipRect, dpF(6f), dpF(6f), tooltipBorderPaint)

        val fm = tooltipTextPaint.fontMetrics
        val textY = boxTop + boxH / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(text, boxLeft + padH, textY, tooltipTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val tx = event.x
                var found = -1
                for (i in hitSlots.indices) {
                    val slot = hitSlots[i]
                    if (tx >= slot.left && tx <= slot.right) {
                        found = i
                        break
                    }
                }
                if (found != -1) {
                    selectedIndex = if (selectedIndex == found) -1 else found
                    invalidate()
                }
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun spF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

    companion object {
        val DEFAULT_WEEK_BUCKETS: List<ChartBucket> = listOf(
            ChartBucket(label = "Mon", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Tue", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Wed", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Thu", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Fri", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Sat", total = 0.0, fulfilled = 0, airtimeUsed = 0.0),
            ChartBucket(label = "Sun", total = 0.0, fulfilled = 0, airtimeUsed = 0.0)
        )
    }
}
