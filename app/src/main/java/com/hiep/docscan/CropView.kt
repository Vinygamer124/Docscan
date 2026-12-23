package com.hiep.docscan

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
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

    private var start = FloatArray(8)
    private var downX = 0f
    private var downY = 0f
    private val white = Paint(1).apply { color = Color.WHITE }

    /** Tay nắm 0..3 là góc, 4..7 là giữa cạnh (cạnh k nối góc k và k+1) */
    private fun hx(h: Int) = if (h < 4) x(h) else (x(h - 4) + x((h - 3) % 4)) / 2
    private fun hy(h: Int) = if (h < 4) y(h) else (y(h - 4) + y((h - 3) % 4)) / 2

    /** Đẩy cạnh theo phương vuông góc, hai góc trượt dọc theo hai cạnh bên như CamScanner */
    private fun moveEdge(k: Int, dx: Float, dy: Float) {
        fun px(i: Int) = r.left + start[i * 2] * r.width()
        fun py(i: Int) = r.top + start[i * 2 + 1] * r.height()
        val a = k; val b = (k + 1) % 4
        val len = hypot(px(b) - px(a), py(b) - py(a))
        if (len < 1f) return
        val nx = -(py(b) - py(a)) / len; val ny = (px(b) - px(a)) / len
        val dist = dx * nx + dy * ny
        val q = start.clone()
        for ((c, side) in listOf(a to (a + 3) % 4, b to (b + 1) % 4)) {
            var ux = px(c) - px(side); var uy = py(c) - py(side)
            var dot = ux * nx + uy * ny
            if (abs(dot) < 0.2f * hypot(ux, uy) || dot == 0f) { ux = nx; uy = ny; dot = 1f }
            q[c * 2] = ((px(c) + ux * dist / dot - r.left) / r.width()).coerceIn(0f, 1f)
            q[c * 2 + 1] = ((py(c) + uy * dist / dot - r.top) / r.height()).coerceIn(0f, 1f)
        }
        if (convex(q)) q.copyInto(quad)
    }

    /** Chặn kéo làm khung bị xoắn hoặc lõm */
    private fun convex(q: FloatArray) = (0..3).all { i ->
        val a = i * 2; val b = (i + 1) % 4 * 2; val c = (i + 2) % 4 * 2
        (q[b] - q[a]) * (q[c + 1] - q[b + 1]) - (q[b + 1] - q[a + 1]) * (q[c] - q[b]) > 0.0001f
    }

    override fun onDraw(cv: Canvas) {
        val b = image ?: return
        val pad = 16 * d
        val s = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        r.set((width - b.width * s) / 2, (height - b.height * s) / 2, (width + b.width * s) / 2, (height + b.height * s) / 2)
        cv.drawBitmap(b, null, r, Paint(Paint.FILTER_BITMAP_FLAG))
        val path = Path().apply { moveTo(x(0), y(0)); for (i in 1..3) lineTo(x(i), y(i)); close() }
        cv.drawPath(path, line)
        for (k in 0..3) {   // thanh nắm xoay theo hướng cạnh
            val j = (k + 1) % 4
            cv.save()
            cv.translate(hx(k + 4), hy(k + 4))
            cv.rotate(Math.toDegrees(atan2(y(j) - y(k), x(j) - x(k)).toDouble()).toFloat())
            cv.drawRoundRect(-18 * d, -7 * d, 18 * d, 7 * d, 7 * d, 7 * d, dot)
            cv.drawRoundRect(-15 * d, -4 * d, 15 * d, 4 * d, 4 * d, 4 * d, white)
            cv.restore()
        }
        for (i in 0..3) {
            cv.drawCircle(x(i), y(i), 11 * d, dot)
            cv.drawCircle(x(i), y(i), 8 * d, white)
        }
        if (active >= 0) {   // kính lúp: thấy rõ góc đang bị ngón tay che
            val rad = 60 * d
            val cx = if (hx(active) < width / 2) width - rad - 12 * d else rad + 12 * d
            val cy = rad + 12 * d
            cv.save()
            cv.clipPath(Path().apply { addCircle(cx, cy, rad, Path.Direction.CW) })
            cv.drawColor(Color.BLACK)
            cv.translate(cx, cy); cv.scale(2.5f, 2.5f); cv.translate(-hx(active), -hy(active))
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
                // góc được ưu tiên khi cạnh quá ngắn (min lấy phần tử đầu nếu bằng nhau)
                active = (0..7).minBy { hypot(e.x - hx(it), e.y - hy(it)) + if (it < 4) 0f else 8 * d }
                if (hypot(e.x - hx(active), e.y - hy(active)) > 40 * d) active = -1
                start = quad.clone(); downX = e.x; downY = e.y
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (active >= 0) {
                val dx = e.x - downX; val dy = e.y - downY
                if (active < 4) {
                    quad[active * 2] = (start[active * 2] + dx / r.width()).coerceIn(0f, 1f)
                    quad[active * 2 + 1] = (start[active * 2 + 1] + dy / r.height()).coerceIn(0f, 1f)
                } else moveEdge(active - 4, dx, dy)
                invalidate()
            }
            else -> { active = -1; invalidate() }
        }
        return true
    }
}
