package com.voltpulse.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.text.DateFormat
import java.util.Date

class HistoryChart(context: Context) : View(context) {
    var points: List<HistoryPoint> = emptyList()
        set(v) {
            field = v
            invalidate()
        }

    private val density = context.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF10B981.toInt()
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF34D399.toInt()
        style = Paint.Style.FILL
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF334155.toInt()
        strokeWidth = 1f * density
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF94A3B8.toInt()
        textSize = 10f * density
    }
    private val rightText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF94A3B8.toInt()
        textSize = 10f * density
        textAlign = Paint.Align.RIGHT
    }
    private val path = Path()
    private val timeFormat = DateFormat.getTimeInstance(DateFormat.SHORT)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val l = 38f * density
        val r = width - 10f * density
        val t = 12f * density
        val b = height - 24f * density
        if (r <= l || b <= t) return

        for (i in 0..4) {
            val y = t + (b - t) * i / 4f
            canvas.drawLine(l, y, r, y, grid)
            canvas.drawText("${100 - i * 25}%", 2f * density, y + 3.5f * density, text)
        }
        if (points.isEmpty()) {
            canvas.drawText("Collecting battery history…", l + 8f * density, (t + b) / 2f, text)
            return
        }

        // Subtract in Long before converting to Float to preserve millisecond precision.
        val firstTime = points.first().time
        val lastTime = points.last().time
        val span = (lastTime - firstTime).coerceAtLeast(1L).toFloat()

        if (points.size == 1) {
            val p = points.first()
            val x = (l + r) / 2f
            val y = b - (b - t) * p.level.coerceIn(0, 100) / 100f
            canvas.drawCircle(x, y, 4f * density, dot)
        } else {
            path.reset()
            points.forEachIndexed { i, p ->
                val x = l + (r - l) * ((p.time - firstTime).toFloat() / span)
                val y = b - (b - t) * p.level.coerceIn(0, 100) / 100f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, line)
        }

        val footerY = b + 16f * density
        canvas.drawText(timeFormat.format(Date(firstTime)), l, footerY, text)
        canvas.drawText("${points.size} samples", (l + r) / 2f - 24f * density, footerY, text)
        if (lastTime != firstTime) {
            canvas.drawText(timeFormat.format(Date(lastTime)), r, footerY, rightText)
        }
    }
}
