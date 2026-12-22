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
data class Page(val path: String, var quad: FloatArray, var rot: Int = 0, var filter: Int = MAGIC,
                var fill: Boolean = true, var ratio: Int = 0) : Serializable

const val ORIGINAL = 0
const val MAGIC = 1
const val GRAY = 2
const val BW = 3
const val AI = 4

object Scan {
    val FULL get() = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

    fun load(path: String, max: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { d, info, _ ->
            val s = min(1f, max.toFloat() / maxOf(info.size.width, info.size.height))
            d.setTargetSize((info.size.width * s).toInt(), (info.size.height * s).toInt())
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }.copy(Bitmap.Config.ARGB_8888, false)

    /** AI -> AI trên ảnh thêm viền (giấy chạm mép) -> OpenCV */
    fun detect(b: Bitmap): FloatArray =
        Ai.detect(b)?.takeIf(::plausible) ?: detectPadded(b) ?: detectEdges(b)

    /** Tứ giác lồi và đủ lớn */
    private fun plausible(q: FloatArray): Boolean {
        var area = 0f; var pos = 0
        for (i in 0..3) {
            val a = i * 2; val c = (i + 1) % 4 * 2; val d = (i + 2) % 4 * 2
            area += q[a] * q[c + 1] - q[c] * q[a + 1]
            if ((q[c] - q[a]) * (q[d + 1] - q[c + 1]) - (q[c + 1] - q[a + 1]) * (q[d] - q[c]) > 0) pos++
        }
        return abs(area) / 2 > 0.15f && (pos == 0 || pos == 4)
    }

    private fun detectPadded(b: Bitmap): FloatArray? {
        val px = b.width * 15 / 100; val py = b.height * 15 / 100
        val big = Bitmap.createBitmap(b.width + 2 * px, b.height + 2 * py, Bitmap.Config.ARGB_8888)
        Canvas(big).apply { drawColor(Color.DKGRAY); drawBitmap(b, px.toFloat(), py.toFloat(), null) }
        val q = Ai.detect(big) ?: return null
        val r = FloatArray(8) { i ->
            val full = if (i % 2 == 0) big.width else big.height
            val pad = if (i % 2 == 0) px else py
            val size = if (i % 2 == 0) b.width else b.height
            ((q[i] * full - pad) / size).coerceIn(0f, 1f)
        }
        return r.takeIf(::plausible)
    }

    /** Sắp 4 điểm thành TL,TR,BR,BL, trả về toạ độ chuẩn hoá */
    fun order(pts: List<Point>, w: Float, h: Float): FloatArray {
        val cx = pts.sumOf { it.x } / 4; val cy = pts.sumOf { it.y } / 4
        val o = pts.sortedBy { atan2(it.y - cy, it.x - cx) }
        val k = o.indices.minBy { o[it].x + o[it].y }
        return FloatArray(8) { i -> val q = o[(k + i / 2) % 4]; if (i % 2 == 0) q.x.toFloat() / w else q.y.toFloat() / h }
    }

    private fun detectEdges(b: Bitmap): FloatArray {
        val src = Mat(); Utils.bitmapToMat(b, src)
        val gray = Mat(); Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
        return findQuad(gray, 600.0, 0.15) ?: FULL
    }

    /** Tìm khung 4 góc lớn nhất (≥ minArea diện tích ảnh) từ ảnh xám; dùng cho cả camera trực tiếp. null nếu không thấy. */
    fun findQuad(gray: Mat, size: Double, minArea: Double): FloatArray? {
        val s = size / maxOf(gray.cols(), gray.rows())
        val g = Mat()
        Imgproc.resize(gray, g, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.GaussianBlur(g, g, Size(5.0, 5.0), 0.0)
        Imgproc.Canny(g, g, 40.0, 120.0)
        Imgproc.dilate(g, g, Mat.ones(3, 3, CvType.CV_8U))
        val contours = ArrayList<MatOfPoint>()
        Imgproc.findContours(g, contours, Mat(), Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
        var best: Array<Point>? = null
        var area = g.total() * minArea
        for (c in contours) {
            val c2 = MatOfPoint2f(*c.toArray())
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(c2, ap, 0.02 * Imgproc.arcLength(c2, true), true)
            val pts = ap.toArray()
            if (pts.size == 4 && Imgproc.isContourConvex(MatOfPoint(*pts))) {
                val a = abs(Imgproc.contourArea(ap))
                if (a > area) { area = a; best = pts }
            }
            c.release(); c2.release(); ap.release()
        }
        val w = g.cols().toFloat(); val h = g.rows().toFloat()
        if (best == null) best = paperBlob(gray, s, g.total() * minArea, g.total() * 0.97)
        g.release()
        return best?.let { order(it.toList(), w, h) }
    }

    /** Dự phòng khi viền đứt: tìm mảng sáng lớn nhất (tờ giấy) rồi rút bao lồi về 4 góc */
    private fun paperBlob(gray: Mat, s: Double, minA: Double, maxA: Double): Array<Point>? {
        val g = Mat()
        Imgproc.resize(gray, g, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.GaussianBlur(g, g, Size(5.0, 5.0), 0.0)
        Imgproc.threshold(g, g, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
        val k = Mat.ones(7, 7, CvType.CV_8U)
        Imgproc.morphologyEx(g, g, Imgproc.MORPH_CLOSE, k)
        Imgproc.morphologyEx(g, g, Imgproc.MORPH_OPEN, k)
        val cs = ArrayList<MatOfPoint>()
        Imgproc.findContours(g, cs, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
        g.release()
        val c = cs.maxByOrNull { Imgproc.contourArea(it) } ?: return null
        val area = Imgproc.contourArea(c)
        if (area < minA || area > maxA) return null
        val idx = MatOfInt(); Imgproc.convexHull(c, idx)
        val all = c.toArray()
        val hull = MatOfPoint2f(*idx.toArray().map { all[it] }.toTypedArray())
        val len = Imgproc.arcLength(hull, true)
        for (e in 1..8) {
            val ap = MatOfPoint2f()
            Imgproc.approxPolyDP(hull, ap, e * 0.01 * len, true)
            val pts = ap.toArray()
            if (pts.size == 4) return pts.takeIf { abs(Imgproc.contourArea(ap)) < area * 1.25 }
        }
        return null
    }

    /**
     * Lấp nền: chỉ tô trắng vật KHÁC MÀU GIẤY (bàn, tay) nằm trong viền 8% và nối với mép.
     * So màu a,b của Lab, bỏ qua độ sáng, nên bóng đổ trên giấy không bị coi là nền.
     */
    private fun outsideMask(rgba: Mat): Mat? {
        val s = min(1.0, 400.0 / maxOf(rgba.cols(), rgba.rows()))
        val lab = Mat(); Imgproc.resize(rgba, lab, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.cvtColor(lab, lab, Imgproc.COLOR_RGBA2RGB)
        Imgproc.cvtColor(lab, lab, Imgproc.COLOR_RGB2Lab)
        val w = lab.cols(); val h = lab.rows()
        val px = ByteArray(w * h * 3); lab.get(0, 0, px)
        lab.release()
        fun v(i: Int) = px[i].toInt() and 255

        // màu giấy: trung vị a,b của nửa sáng hơn ở giữa trang
        val center = ArrayList<Int>()
        for (y in h / 4 until h * 3 / 4) for (x in w / 4 until w * 3 / 4) center.add((y * w + x) * 3)
        if (center.isEmpty()) return null
        val mid = center.map { v(it) }.sorted()[center.size / 2]
        val paper = center.filter { v(it) >= mid }
        val pa = paper.map { v(it + 1) }.sorted()[paper.size / 2]
        val pb = paper.map { v(it + 2) }.sorted()[paper.size / 2]

        val diff = ByteArray(w * h) { i ->
            if (abs(v(i * 3 + 1) - pa) + abs(v(i * 3 + 2) - pb) > 14) -1 else 0
        }
        val d = Mat(h, w, CvType.CV_8U); d.put(0, 0, diff)
        Imgproc.morphologyEx(d, d, Imgproc.MORPH_OPEN, Mat.ones(5, 5, CvType.CV_8U))   // bỏ nét bút màu
        val bx = (maxOf(w, h) * 0.08).toInt()
        if (w <= 2 * bx || h <= 2 * bx) return null
        d.submat(bx, h - bx, bx, w - bx).setTo(Scalar(0.0))
        val pad = Mat(); Core.copyMakeBorder(d, pad, 1, 1, 1, 1, Core.BORDER_CONSTANT, Scalar(255.0))
        Imgproc.floodFill(pad, Mat.zeros(pad.rows() + 2, pad.cols() + 2, CvType.CV_8U), Point(0.0, 0.0), Scalar(128.0))
        val reg = Mat()
        Core.inRange(pad.submat(1, pad.rows() - 1, 1, pad.cols() - 1), Scalar(128.0), Scalar(128.0), reg)
        d.release(); pad.release()
        if (Core.countNonZero(reg) == 0) return null
        Imgproc.dilate(reg, reg, Mat.ones(3, 3, CvType.CV_8U))
        Imgproc.resize(reg, reg, rgba.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        Imgproc.threshold(reg, reg, 127.0, 255.0, Imgproc.THRESH_BINARY)
        return reg
    }

    /**
     * Tỉ lệ rộng/cao THẬT của tờ giấy (Zhang & He): cạnh trong ảnh bị phối cảnh co ngắn nên không dùng trực tiếp được.
     * p: TL,TR,BR,BL theo pixel.
     */
    private fun aspect(p: List<Point>, w: Double, h: Double): Double {
        fun v(i: Int) = doubleArrayOf(p[i].x - w / 2, p[i].y - h / 2, 1.0)
        fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
            a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
        fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        val m1 = v(0); val m2 = v(1); val m3 = v(3); val m4 = v(2)
        val k2 = dot(cross(m1, m4), m3) / dot(cross(m2, m4), m3)
        val k3 = dot(cross(m1, m4), m2) / dot(cross(m3, m4), m2)
        val n2 = DoubleArray(3) { k2 * m2[it] - m1[it] }
        val n3 = DoubleArray(3) { k3 * m3[it] - m1[it] }
        val long = maxOf(w, h)
        var f = sqrt(-(n2[0] * n3[0] + n2[1] * n3[1]) / (n2[2] * n3[2]))
        if (!(f > 0.6 * long && f < 1.3 * long)) f = 0.8 * long   // không suy được (NaN): tiêu cự điện thoại điển hình
        fun len(n: DoubleArray) = sqrt((n[0] * n[0] + n[1] * n[1]) / (f * f) + n[2] * n[2])
        return len(n2) / len(n3)
    }

    private fun warp(b: Bitmap, q: FloatArray, max: Int, fixed: Double?): Mat {
        val p = List(4) { Point(q[it * 2] * b.width.toDouble(), q[it * 2 + 1] * b.height.toDouble()) }
        fun d(a: Int, c: Int) = hypot(p[a].x - p[c].x, p[a].y - p[c].y)
        val ew = maxOf(d(0, 1), d(3, 2), 16.0); val eh = maxOf(d(0, 3), d(1, 2), 16.0)
        var r = ew / eh
        if (!q.contentEquals(FULL)) {
            aspect(p, b.width.toDouble(), b.height.toDouble()).let { if (it.isFinite() && it > 0.2 && it < 5) r = it }
            // gần khổ A4 thì ép đúng A4
            for (a4 in doubleArrayOf(0.7071, 1.4142)) if (abs(r / a4 - 1) < 0.04) r = a4
        }
        fixed?.let { r = it }
        val long = minOf(max.toDouble(), maxOf(ew, eh) * 1.3)
        val w = if (r < 1) long * r else long
        val h = if (r < 1) long else long / r
        val src = Mat(); Utils.bitmapToMat(b, src)
        val m = Imgproc.getPerspectiveTransform(MatOfPoint2f(*p.toTypedArray()),
            MatOfPoint2f(Point(0.0, 0.0), Point(w, 0.0), Point(w, h), Point(0.0, h)))
        val out = Mat()
        Imgproc.warpPerspective(src, out, m, Size(w, h), Imgproc.INTER_CUBIC)
        src.release()
        return out
    }

    /** Chia cho nền ước lượng: giấy thành trắng đều, mất bóng đổ và ám màu */
    private fun flatten(c: Mat) {
        val s = min(1.0, 600.0 / maxOf(c.cols(), c.rows()))
        val bg = Mat()
        Imgproc.resize(c, bg, Size(), s, s, Imgproc.INTER_AREA)
        Imgproc.morphologyEx(bg, bg, Imgproc.MORPH_CLOSE,
            Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0)))
        Imgproc.medianBlur(bg, bg, 21)
        Imgproc.GaussianBlur(bg, bg, Size(0.0, 0.0), 5.0)
        // sàn nền: mảng tối lớn (ảnh, ô đậm) không bị tẩy trắng
        Core.max(bg, Scalar(Core.mean(bg).`val`[0] * 0.55), bg)
        Imgproc.resize(bg, bg, c.size())
        Core.divide(c, bg, c, 255.0)
        bg.release()
    }

    /** Đường cong chữ S: dưới lo thành đen, trên hi thành trắng, ở giữa chuyển mượt */
    private fun curve(m: Mat, lo: Double, hi: Double) {
        val lut = Mat(1, 256, CvType.CV_8U)
        for (i in 0..255) {
            val t = ((i - lo) / (hi - lo)).coerceIn(0.0, 1.0)
            lut.put(0, i, byteArrayOf((255 * (0.5 * t + 0.5 * t * t * (3 - 2 * t))).toInt().toByte()))
        }
        Core.LUT(m, lut, m)
        lut.release()
    }

    /** Phân vị của ảnh CV_32F một kênh, chỉ tính các giá trị trong (from, to) */
    private fun percentile(m: Mat, from: Float, to: Float, q: Double, def: Double): Double {
        val a = FloatArray(m.total().toInt()); m.get(0, 0, a)
        val v = a.filter { it > from && it < to }.toFloatArray()
        if (v.isEmpty()) return def
        v.sort()
        return v[(q * (v.size - 1)).toInt()].toDouble()
    }

    /**
     * Magic Pro: ước lượng nền CHỈ từ điểm giấy (normalized convolution), chia nền,
     * kéo mức theo từng ảnh, bỏ vết mờ không có lõi đậm, chỉ giữ màu ở nơi thật sự có màu.
     */
    private fun magic(rgba: Mat) {
        val rgb = Mat(); Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        val s = min(1.0, 800.0 / maxOf(rgb.cols(), rgb.rows()))
        val sm = Mat(); Imgproc.resize(rgb, sm, Size(), s, s, Imgproc.INTER_AREA)
        sm.convertTo(sm, CvType.CV_32F)

        val g = Mat(); Imgproc.cvtColor(sm, g, Imgproc.COLOR_RGB2GRAY)
        val rough = Mat()
        Imgproc.morphologyEx(g, rough, Imgproc.MORPH_CLOSE,
            Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE, Size(15.0, 15.0)))
        Core.max(rough, Scalar(Core.mean(rough).`val`[0] * 0.55), rough)

        val lim = Mat(); Core.multiply(rough, Scalar(0.88), lim)
        val paper = Mat(); Core.compare(g, lim, paper, Core.CMP_GT)
        Imgproc.erode(paper, paper, Mat.ones(3, 3, CvType.CV_8U))
        val w = Mat(); paper.convertTo(w, CvType.CV_32F, 1.0 / 255)
        val w3 = Mat(); Core.merge(listOf(w, w, w), w3)
        val num = Mat(); Core.multiply(sm, w3, num)
        Imgproc.GaussianBlur(num, num, Size(0.0, 0.0), 10.0)
        val den = Mat(); Imgproc.GaussianBlur(w, den, Size(0.0, 0.0), 10.0)
        val weak = Mat(); Core.compare(den, Scalar(0.05), weak, Core.CMP_LE)
        Core.max(den, Scalar(0.001), den)
        val den3 = Mat(); Core.merge(listOf(den, den, den), den3)
        val bg = Mat(); Core.divide(num, den3, bg)
        val rough3 = Mat(); Core.merge(listOf(rough, rough, rough), rough3)
        rough3.copyTo(bg, weak)   // chỗ không có giấy xung quanh: dùng nền thô
        Imgproc.resize(bg, bg, rgb.size())
        Core.max(bg, Scalar(1.0, 1.0, 1.0), bg)

        val n = Mat(); rgb.convertTo(n, CvType.CV_32F)
        Core.divide(n, bg, n)
        val l = Mat(); Imgproc.cvtColor(n, l, Imgproc.COLOR_RGB2GRAY)

        val ls = Mat(); Imgproc.resize(l, ls, Size(), s, s, Imgproc.INTER_NEAREST)
        val white = percentile(ls, 0.85f, 9f, 0.04, 0.93).coerceIn(0.84, 0.93)
        val black = percentile(ls, -1f, 0.75f, 0.20, 0.33).coerceIn(0.2, 0.55)

        // đường cong chữ S + gamma 1.15
        val o = Mat(); l.convertTo(o, CvType.CV_32F, 1.0 / (white - black), -black / (white - black))
        Core.min(o, Scalar(1.0), o); Core.max(o, Scalar(0.0), o)
        val t2 = Mat(); Core.multiply(o, o, t2)
        val t3 = Mat(); Core.multiply(t2, o, t3)
        Core.addWeighted(o, 0.5, t2, 1.5, 0.0, o)
        Core.addWeighted(o, 1.0, t3, -1.0, 0.0, o)
        Core.pow(o, 1.15, o)
        o.convertTo(o, CvType.CV_32F, 255.0)

        val blur = Mat(); Imgproc.GaussianBlur(o, blur, Size(0.0, 0.0), maxOf(1.0, maxOf(o.cols(), o.rows()) / 1800.0))
        Core.addWeighted(o, 1.6, blur, -0.6, 0.0, o)
        Core.min(o, Scalar(255.0), o); Core.max(o, Scalar(0.0), o)

        val ch = ArrayList<Mat>(); Core.split(n, ch)
        val hi = Mat(); Core.max(ch[0], ch[1], hi); Core.max(hi, ch[2], hi)
        val low = Mat(); Core.min(ch[0], ch[1], low); Core.min(low, ch[2], low)
        val sat = Mat(); Core.subtract(hi, low, sat)
        Imgproc.GaussianBlur(sat, sat, Size(0.0, 0.0), 1.0)

        // chỉ giữ nét quanh lõi đậm hoặc có màu (bút xanh, dấu đỏ); vệt gấp, chữ hằn mặt sau -> trắng
        val dark = Mat(); Core.compare(l, Scalar(0.84), dark, Core.CMP_LT)
        val color = Mat(); Core.compare(sat, Scalar(0.08), color, Core.CMP_GT)
        val faint = Mat(); Core.compare(l, Scalar(0.93), faint, Core.CMP_LT)
        Core.bitwise_and(color, faint, color)
        Core.bitwise_or(dark, color, dark)
        Imgproc.dilate(dark, dark, Mat.ones(5, 5, CvType.CV_8U))
        Core.bitwise_not(dark, dark)
        o.setTo(Scalar(255.0), dark)

        // trọng số màu 0..1: chữ đen không bị viền xanh/đỏ
        val k = Mat(); sat.convertTo(k, CvType.CV_32F, 1.0 / 0.12, -0.09 / 0.12)
        Core.min(k, Scalar(1.0), k); Core.max(k, Scalar(0.0), k)
        for (i in 0..2) {
            Core.subtract(ch[i], l, ch[i])
            Core.multiply(ch[i], k, ch[i], 255.0 * 1.3)
            Core.add(ch[i], o, ch[i])
        }
        val out = Mat(); Core.merge(ch, out)
        out.convertTo(out, CvType.CV_8U)
        Imgproc.cvtColor(out, rgba, Imgproc.COLOR_RGB2RGBA)
        (ch + listOf(rgb, sm, g, rough, lim, paper, w, w3, num, den, weak, den3, bg, rough3,
            n, l, ls, o, t2, t3, blur, hi, low, sat, dark, color, faint, k, out)).forEach { it.release() }
    }

    /** Xoá dải bàn/bóng còn sót sát mép: chỉ phần tối NỐI với mép trong khung 2,5% */
    private fun cleanEdges(m: Mat) {
        val dark = Mat(); Imgproc.cvtColor(m, dark, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.threshold(dark, dark, 235.0, 255.0, Imgproc.THRESH_BINARY_INV)
        val b = (maxOf(m.cols(), m.rows()) * 0.025).toInt()
        if (m.cols() <= 2 * b || m.rows() <= 2 * b) return
        dark.submat(b, m.rows() - b, b, m.cols() - b).setTo(Scalar(0.0))
        val pad = Mat(); Core.copyMakeBorder(dark, pad, 1, 1, 1, 1, Core.BORDER_CONSTANT, Scalar(255.0))
        Imgproc.floodFill(pad, Mat.zeros(pad.rows() + 2, pad.cols() + 2, CvType.CV_8U), Point(0.0, 0.0), Scalar(128.0))
        val reg = Mat()
        Core.inRange(pad.submat(1, pad.rows() - 1, 1, pad.cols() - 1), Scalar(128.0), Scalar(128.0), reg)
        Imgproc.dilate(reg, reg, Mat.ones(5, 5, CvType.CV_8U))
        m.setTo(Scalar(255.0, 255.0, 255.0, 255.0), reg)
        dark.release(); pad.release(); reg.release()
    }

    private fun filter(rgba: Mat, mode: Int) {
        if (mode == ORIGINAL) return
        if (mode == MAGIC) { magic(rgba); return }
        val out = Mat()
        Imgproc.cvtColor(rgba, out, Imgproc.COLOR_RGBA2GRAY)
        flatten(out)
        if (mode == GRAY) curve(out, 50.0, 235.0)
        else {
            val k = (maxOf(out.cols(), out.rows()) / 60) or 1
            Imgproc.adaptiveThreshold(out, out, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY, k.coerceAtLeast(15), 14.0)
        }
        if (mode == GRAY) {   // làm nét nhẹ
            val blur = Mat()
            Imgproc.GaussianBlur(out, blur, Size(0.0, 0.0), maxOf(out.cols(), out.rows()) / 1600.0)
            Core.addWeighted(out, 1.6, blur, -0.6, 0.0, out)
            blur.release()
        }
        Imgproc.cvtColor(out, rgba, Imgproc.COLOR_GRAY2RGBA)
        out.release()
    }

    /** Xử lý ở độ phân giải cao rồi mới thu nhỏ (INTER_AREA) cho vừa khung, nét chữ không bị vỡ */
    fun thumb(p: Page, maxW: Int, maxH: Int): Bitmap {
        val b = render(p, 1400, ai = false)
        val s = minOf(1f, maxW.toFloat() / b.width, maxH.toFloat() / b.height)
        if (s >= 1f) return b
        val src = Mat(); Utils.bitmapToMat(b, src)
        val out = Mat()
        Imgproc.resize(src, out, Size(), s.toDouble(), s.toDouble(), Imgproc.INTER_AREA)
        return Bitmap.createBitmap(out.cols(), out.rows(), Bitmap.Config.ARGB_8888).also { Utils.matToBitmap(out, it) }
    }

    fun render(p: Page, max: Int, ai: Boolean = true): Bitmap {
        // tỉ lệ cố định tính theo trang SAU khi xoay
        val fixed = if (p.ratio == 0) null else if ((p.ratio == 1) == (p.rot % 180 == 0)) 0.7071 else 1.4142
        val m = warp(load(p.path, minOf(max * 2, 4096)), p.quad, max, fixed)   // nạp ảnh lớn để giấy sau cắt vẫn nét
        if (p.filter != ORIGINAL) Dewarp.apply(m)
        val outside = if (p.fill) outsideMask(m) else null  // tính trước Magic, tô trắng sau cùng
        if (p.filter == AI) {
            // thumbnail hoặc chưa cài model: dùng Magic cho nhanh
            val used = ai && Enhance.apply(m)
            if (!used || !Enhance.binary) filter(m, MAGIC)
        } else filter(m, p.filter)
        outside?.let { m.setTo(Scalar(255.0, 255.0, 255.0, 255.0), it) }
        if (p.fill && p.filter != ORIGINAL) cleanEdges(m)
        if (p.rot != 0) Core.rotate(m, m, p.rot / 90 - 1)
        return Bitmap.createBitmap(m.cols(), m.rows(), Bitmap.Config.ARGB_8888).also { Utils.matToBitmap(m, it) }
    }
}
