package com.hiep.docscan

import android.graphics.*
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.core.Point
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.Serializable
import kotlin.math.*

/** quad: TL,TR,BR,BL theo toạ độ chuẩn hoá 0..1 */
data class Page(val path: String, var quad: FloatArray, var rot: Int = 0, var magic: Boolean = true) : Serializable

object Scan {
    val FULL get() = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

    fun load(path: String, max: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { d, info, _ ->
            val s = min(1f, max.toFloat() / maxOf(info.size.width, info.size.height))
            d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.copy(Bitmap.Config.ARGB_8888, false)

    fun detect(b: Bitmap): FloatArray = Ai.detect(b) ?: detectEdges(b)

    /** Sắp 4 điểm thành TL,TR,BR,BL, trả về toạ độ chuẩn hoá */
    fun order(pts: List<Point>, w: Float, h: Float): FloatArray {
        val cx = pts.sumOf { it.x } / 4; val cy = pts.sumOf { it.y } / 4
        val o = pts.sortedBy { atan2(it.y - cy, it.x - cx) }
        val k = o.indices.minBy { o[it].x + o[it].y }
        return FloatArray(8) { i -> val q = o[(k + i / 2) % 4]; if (i % 2 == 0) q.x.toFloat() / w else q.y.toFloat() / h }
    }

    private fun detectEdges(b: Bitmap): FloatArray {
        val src = Mat(); Utils.bitmapToMat(b, src)
        val s = 600.0 / maxOf(b.width, b.height)
        val g = Mat()
        Imgproc.resize(src, g, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.cvtColor(g, g, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(g, g, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(g, g, 40.0, 120.0)
        Imgproc.dilate(g, g, Mat.ones(3, 3, CvType.CV_8U))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(g, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        var best: Array<Point>? = null
        var area = g.total() * 0.15
        for (c in contours) {
            val c2 = MatOfPoint2f(*c.toArray())
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(c2, ap, 0.02 * Imgproc.arcLength(c2, true), true)
            val pts = ap.toArray()
            if (pts.size != 4 || !Imgproc.isContourConvex(MatOfPoint(*pts))) continue
            val a = abs(Imgproc.contourArea(ap))
            if (a > area) { area = a; best = pts }
        }
        val p = best ?: return FULL
        return order(p.toList(), g.cols().toFloat(), g.rows().toFloat())
    }

    private fun warp(b: Bitmap, q: FloatArray): Mat {
        val p = List(4) { Point(q[it * 2] * b.width.toDouble(), q[it * 2 + 1] * b.height.toDouble()) }
        fun d(a: Int, c: Int) = hypot(p[a].x - p[c].x, p[a].y - p[c].y)
        val w = maxOf(d(0, 1), d(3, 2), 16.0); val h = maxOf(d(0, 3), d(1, 2), 16.0)
        val src = Mat(); Utils.bitmapToMat(b, src)
        val m = Imgproc.getPerspectiveTransform(MatOfPoint2f(*p.toTypedArray()),
            MatOfPoint2f(Point(0.0, 0.0), Point(w, 0.0), Point(w, h), Point(0.0, h)))
        val out = Mat()
        Imgproc.warpPerspective(src, out, m, Size(w, h))
        return out
    }

    /** Magic Pro: khử bóng (chia cho nền), tăng tương phản, làm nét */
    private fun magic(rgba: Mat) {
        val rgb = Mat(); Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        val ch = ArrayList<Mat>(); Core.split(rgb, ch)
        val s = min(1.0, 500.0 / maxOf(rgb.cols(), rgb.rows()))
        for (c in ch) {
            val bg = Mat()
            Imgproc.resize(c, bg, Size(), s, s, Imgproc.INTER_AREA)
            Imgproc.dilate(bg, bg, Mat.ones(7, 7, CvType.CV_8U))
            Imgproc.medianBlur(bg, bg, 21)
            Imgproc.resize(bg, bg, c.size())
            Core.divide(c, bg, c, 255.0)
            c.convertTo(c, -1, 1.35, -77.0) // đen đậm hơn, nền trắng
        }
        Core.merge(ch, rgb)
        val blur = Mat()
        Imgproc.GaussianBlur(rgb, blur, Size(0.0, 0.0), 2.0)
        Core.addWeighted(rgb, 1.5, blur, -0.5, 0.0, rgb)
        Imgproc.cvtColor(rgb, rgba, Imgproc.COLOR_RGB2RGBA)
    }

    /** Xử lý ở độ phân giải cao rồi mới thu nhỏ (INTER_AREA) cho vừa khung, nét chữ không bị vỡ */
    fun thumb(p: Page, maxW: Int, maxH: Int): Bitmap {
        val b = render(p, 2200)
        val s = minOf(1f, maxW.toFloat() / b.width, maxH.toFloat() / b.height)
        if (s >= 1f) return b
        val src = Mat(); Utils.bitmapToMat(b, src)
        val out = Mat()
        Imgproc.resize(src, out, Size(), s.toDouble(), s.toDouble(), Imgproc.INTER_AREA)
        return Bitmap.createBitmap(out.cols(), out.rows(), Bitmap.Config.ARGB_8888).also { Utils.matToBitmap(out, it) }
    }

    fun render(p: Page, max: Int): Bitmap {
        val m = warp(load(p.path, max), p.quad)
        if (p.magic) magic(m)
        if (p.rot != 0) Core.rotate(m, m, p.rot / 90 - 1)
        return Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888).also { Utils.matToBitmap(m, it) }
    }
}
