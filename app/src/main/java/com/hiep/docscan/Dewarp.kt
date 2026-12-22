package com.hiep.docscan

import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.max

/** Nắn trang cong: dùng các dòng chữ làm thước, khớp một trường dịch dọc đa thức rồi remap. */
object Dewarp {
    private class Line(val x: DoubleArray, val y: DoubleArray)

    private fun basis(x: Double, v: Double) = DoubleArray(9) { i ->
        var r = 1.0
        repeat(i / 3 + 1) { r *= x }
        repeat(i % 3) { r *= v }
        r
    }

    fun apply(img: Mat) {
        val s = 1000.0 / img.cols()
        val g = Mat()
        Imgproc.cvtColor(img, g, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.resize(g, g, Size(), s, s, Imgproc.INTER_AREA)
        val w = g.cols(); val h = g.rows()
        Imgproc.adaptiveThreshold(g, g, 255.0, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C, Imgproc.THRESH_BINARY_INV, 31, 15.0)
        Imgproc.dilate(g, g, Mat.ones(1, 17, CvType.CV_8U))
        val lab = Mat(); val st = Mat()
        val n = Imgproc.connectedComponentsWithStats(g, lab, st, Mat())
        val labels = IntArray(w * h); lab.get(0, 0, labels)
        val lines = ArrayList<Line>()
        for (i in 1 until n) {
            val x = st.get(i, 0)[0].toInt(); val y = st.get(i, 1)[0].toInt()
            val cw = st.get(i, 2)[0].toInt(); val ch = st.get(i, 3)[0].toInt()
            if (cw < 0.15 * w || ch > 0.05 * h) continue
            val xs = ArrayList<Double>(); val ys = ArrayList<Double>()
            var a = 8
            while (a < cw - 15) {
                val rows = ArrayList<Int>()
                for (r in y until y + ch) for (c in x + a until x + a + 8) if (labels[r * w + c] == i) rows.add(r)
                if (rows.isNotEmpty()) { xs.add((x + a + 4.0) / w * 2 - 1); ys.add(rows[rows.size / 2].toDouble()) }
                a += 8
            }
            if (xs.size > 5) lines.add(Line(xs.toDoubleArray(), ys.toDoubleArray()))
        }
        g.release(); lab.release(); st.release()
        if (lines.size < 8) return   // ít chữ quá: không đoán

        // trừ trung bình theo từng dòng để khử độ cao riêng của dòng
        val rowsA = ArrayList<DoubleArray>(); val rowsY = ArrayList<Double>()
        for (l in lines) {
            val my = l.y.average()
            val b = l.x.map { basis(it, my / h) }
            val mb = DoubleArray(9) { j -> b.sumOf { it[j] } / b.size }
            b.forEachIndexed { k, r -> rowsA.add(DoubleArray(9) { r[it] - mb[it] }); rowsY.add(l.y[k] - my) }
        }
        val co = DoubleArray(9)
        var keep = BooleanArray(rowsY.size) { true }
        repeat(4) {   // bình phương tối thiểu, loại điểm lệch (dấu, công thức, hình)
            val ata = Array(9) { i -> DoubleArray(9) { j -> if (i == j) 0.01 else 0.0 } }
            val aty = DoubleArray(9)
            for (k in rowsY.indices) if (keep[k]) for (i in 0..8) {
                aty[i] += rowsA[k][i] * rowsY[k]
                for (j in 0..8) ata[i][j] += rowsA[k][i] * rowsA[k][j]
            }
            val m = Mat(9, 9, CvType.CV_64F); val v = Mat(9, 1, CvType.CV_64F); val out = Mat()
            for (i in 0..8) { m.put(i, 0, *ata[i]); v.put(i, 0, aty[i]) }
            Core.solve(m, v, out, Core.DECOMP_SVD)
            for (i in 0..8) co[i] = out.get(i, 0)[0]
            val res = DoubleArray(rowsY.size) { k -> abs((0..8).sumOf { rowsA[k][it] * co[it] } - rowsY[k]) }
            val lim = max(1.5, 2.5 * res.sortedArray()[res.size / 2])
            keep = BooleanArray(res.size) { res[it] < lim }
            m.release(); v.release(); out.release()
        }

        val grid = FloatArray(64 * 64)
        for (j in 0 until 64) for (i in 0 until 64) {
            val b = basis(i / 63.0 * 2 - 1, j / 63.0)
            grid[j * 64 + i] = ((0..8).sumOf { b[it] * co[it] } / s).toFloat()
        }
        if (grid.maxOf { abs(it) } > 0.08f * img.rows()) return   // kết quả vô lý: giữ nguyên

        val small = Mat(64, 64, CvType.CV_32F); small.put(0, 0, grid)
        val mapY = Mat(); Imgproc.resize(small, mapY, img.size())
        val mapX = Mat(img.size(), CvType.CV_32F)
        val rowX = FloatArray(img.cols()) { it.toFloat() }
        val rowY = FloatArray(img.cols())
        for (r in 0 until img.rows()) {
            mapX.put(r, 0, rowX)
            mapY.get(r, 0, rowY)
            for (c in rowY.indices) rowY[c] += r.toFloat()
            mapY.put(r, 0, rowY)
        }
        val out = Mat()
        Imgproc.remap(img, out, mapX, mapY, Imgproc.INTER_CUBIC, Core.BORDER_REPLICATE)
        out.copyTo(img)
        small.release(); mapX.release(); mapY.release(); out.release()
    }
}
