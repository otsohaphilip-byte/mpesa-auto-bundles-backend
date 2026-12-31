package com.scanfordzion.bingwa

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import kotlin.math.max

/**
 * Smooth dark-mode Canvas area/line chart (Bingwa Auto style) with emerald (#10B981) stroke
 * and vertical gradient fill. Zero external chart dependencies so GitHub Actions builds cleanly.
 */
class SalesChartView(context: Context) : View(context) {

    private var buckets: List<ChartBucket> = emptyList()

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#24344D")
        strokeWidth = dpF(1f)
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(dpF(4f), dpF(4f)), 0f)
    }

    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = spF(10f)
        typeface = Typeface.MONOSPACE
    }

    private val emptyTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        textSize = spF(12f)
        textAlign = Paint.Align.CENTER
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        strokeWidth = dpF(2.5f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val totalLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6694A3B8")
        strokeWidth = dpF(1.3f)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1320")
        style = Paint.Style.FILL
    }

    private val dotInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34D399")
        style = Paint.Style.FILL
    }

    fun setData(data: List<ChartBucket>) {
        buckets = data
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = dpF(32f)
        val padR = dpF(12f)
        val padT = dpF(14f)
        val padB = dpF(26f)
        val plotW = (w - padL - padR).coerceAtLeast(1f)
        val plotH = (h - padT - padB).coerceAtLeast(1f)
        val baselineY = padT + plotH

        val maxVal = max(1, buckets.maxOfOrNull { max(it.total, it.fulfilled) } ?: 1)

        // Horizontal dashed grid lines + Y-axis labels
        axisTextPaint.textAlign = Paint.Align.RIGHT
        val steps = 3
        for (i in 0..steps) {
            val t = i.toFloat() / steps.toFloat()
            val y = baselineY - t * plotH
            canvas.drawLine(padL, y, w - padR, y, gridPaint)
            val labelVal = (maxVal * t).toInt()
            canvas.drawText(labelVal.toString(), padL - dpF(6f), y + dpF(3.5f), axisTextPaint)
        }

        if (buckets.isEmpty() || buckets.all { it.total == 0 && it.fulfilled == 0 }) {
            // Subtle baseline emerald indicator + empty message
            val flatLine = Path().apply {
                moveTo(padL, baselineY - dpF(1.5f))
                lineTo(w - padR, baselineY - dpF(1.5f))
            }
            canvas.drawPath(flatLine, linePaint)
            canvas.drawText(
                "Orders & SMS sync activity will plot here",
                padL + plotW / 2f,
                padT + plotH / 2f,
                emptyTextPaint
            )
            drawXLabels(canvas, padL, plotW, h)
            return
        }

        val count = buckets.size
        val stepX = if (count > 1) plotW / (count - 1).toFloat() else plotW

        val fulfilledPts = buckets.mapIndexed { idx, b ->
            val x = if (count > 1) padL + idx * stepX else padL + plotW / 2f
            val y = baselineY - (b.fulfilled.toFloat() / maxVal.toFloat()) * plotH
            x to y
        }
        val totalPts = buckets.mapIndexed { idx, b ->
            val x = if (count > 1) padL + idx * stepX else padL + plotW / 2f
            val y = baselineY - (b.total.toFloat() / maxVal.toFloat()) * plotH
            x to y
        }

        // Subtle total-orders reference curve
        val totalPath = buildSmoothPath(totalPts)
        canvas.drawPath(totalPath, totalLinePaint)

        // Smooth emerald area fill
        val linePath = buildSmoothPath(fulfilledPts)
        val areaPath = Path(linePath).apply {
            lineTo(fulfilledPts.last().first, baselineY)
            lineTo(fulfilledPts.first().first, baselineY)
            close()
        }
        fillPaint.shader = LinearGradient(
            0f, padT, 0f, baselineY,
            Color.parseColor("#6610B981"),
            Color.parseColor("#0510B981"),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(areaPath, fillPaint)
        canvas.drawPath(linePath, linePaint)

        // Data point markers (skip crowding when > 14 points unless non-zero)
        fulfilledPts.forEachIndexed { idx, (x, y) ->
            if (count <= 14 || buckets[idx].fulfilled > 0 || idx == count - 1) {
                canvas.drawCircle(x, y, dpF(4.2f), dotOuterPaint)
                canvas.drawCircle(x, y, dpF(2.7f), dotInnerPaint)
            }
        }

        drawXLabels(canvas, padL, plotW, h)
    }

    private fun drawXLabels(canvas: Canvas, padL: Float, plotW: Float, totalH: Float) {
        if (buckets.isEmpty()) return
        val count = buckets.size
        val stepX = if (count > 1) plotW / (count - 1).toFloat() else plotW
        val stride = when {
            count <= 7 -> 1
            count <= 14 -> 2
            else -> 5
        }
        axisTextPaint.textAlign = Paint.Align.CENTER
        buckets.forEachIndexed { idx, b ->
            if (idx % stride == 0 || idx == count - 1) {
                val x = if (count > 1) padL + idx * stepX else padL + plotW / 2f
                canvas.drawText(b.label, x, totalH - dpF(6f), axisTextPaint)
            }
        }
    }

    private fun buildSmoothPath(pts: List<Pair<Float, Float>>): Path {
        val path = Path()
        if (pts.isEmpty()) return path
        path.moveTo(pts[0].first, pts[0].second)
        if (pts.size == 1) return path
        for (i in 0 until pts.size - 1) {
            val (x0, y0) = pts[i]
            val (x1, y1) = pts[i + 1]
            val cx = (x0 + x1) / 2f
            path.cubicTo(cx, y0, cx, y1, x1, y1)
        }
        return path
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun spF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
