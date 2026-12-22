package com.hiep.docscan

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

class CropView(c: Context) : View(c) {
    var image: Bitmap? = null; set(v) { field = v; invalidate() }
    var quad = Scan.FULL; set(v) { field = v; invalidate() }
    private val r = RectF()
    private var active = -1
    private val d = resources.displayMetrics.density
    private val line = Paint(1).apply { color = 0xFF1DE9B6.toInt(); style = Paint.Style.STROKE; strokeWidth = 3 * d }
    private val dot = Paint(1).apply { color = 0xFF1DE9B6.toInt() }

    private fun x(i: Int) = r.left + quad[i * 2] * r.width()
    private fun y(i: Int) = r.top + quad[i * 2 + 1] * r.height()

    override fun onDraw(cv: Canvas) {
        val b = image ?: return
        val pad = 16 * d
        val s = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        r.set((width - b.width * s) / 2, (height - b.height * s) / 2, (width + b.width * s) / 2, (height + b.height * s) / 2)
        cv.drawBitmap(b, null, r, Paint(Paint.FILTER_BITMAP_FLAG))
        val path = Path().apply { moveTo(x(0), y(0)); for (i in 1..3) lineTo(x(i), y(i)); close() }
        cv.drawPath(path, line)
        for (i in 0..3) cv.drawCircle(x(i), y(i), 10 * d, dot)
        if (active >= 0) {   // kính lúp: thấy rõ góc đang bị ngón tay che
            val rad = 60 * d
            val cx = if (x(active) < width / 2) width - rad - 12 * d else rad + 12 * d
            val cy = rad + 12 * d
            cv.save()
            cv.clipPath(Path().apply { addCircle(cx, cy, rad, Path.Direction.CW) })
            cv.drawColor(Color.BLACK)
            cv.translate(cx, cy); cv.scale(2.5f, 2.5f); cv.translate(-x(active), -y(active))
            cv.drawBitmap(b, null, r, Paint(Paint.FILTER_BITMAP_FLAG))
            cv.restore()
            cv.drawLine(cx - 14 * d, cy, cx + 14 * d, cy, line)
            cv.drawLine(cx, cy - 14 * d, cx, cy + 14 * d, line)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (r.isEmpty) return false
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                active = (0..3).minBy { hypot(e.x - x(it), e.y - y(it)) }
                if (hypot(e.x - x(active), e.y - y(active)) > 48 * d) active = -1
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (active >= 0) {
                quad[active * 2] = ((e.x - r.left) / r.width()).coerceIn(0f, 1f)
                quad[active * 2 + 1] = ((e.y - r.top) / r.height()).coerceIn(0f, 1f)
                invalidate()
            }
            else -> { active = -1; invalidate() }
        }
        return true
    }
}
