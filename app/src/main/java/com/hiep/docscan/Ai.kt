package com.hiep.docscan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.nio.FloatBuffer

/** Dò 4 góc bằng DocAligner LCNet100 (DocsaidLab, Apache-2.0). Trả null để dùng OpenCV dự phòng. */
object Ai {
    private var app: Context? = null
    private val env by lazy { OrtEnvironment.getEnvironment() }
    private val session: OrtSession? by lazy {
        runCatching { env.createSession(app!!.assets.open("docaligner.onnx").use { it.readBytes() }) }
            .onFailure { Log.w("DocScan", "Không nạp được model", it) }.getOrNull()
    }

    fun init(c: Context) { app = c }

    fun detect(b: Bitmap): FloatArray? = runCatching {
        val s = session ?: return null
        val n = 256
        val px = IntArray(n * n)
        Bitmap.createScaledBitmap(b, n, n, true).getPixels(px, 0, n, 0, 0, n, n)
        val data = FloatArray(3 * n * n)
        for (i in px.indices) {   // NCHW, thứ tự BGR, 0..1
            data[i] = (px[i] and 255) / 255f
            data[n * n + i] = (px[i] shr 8 and 255) / 255f
            data[2 * n * n + i] = (px[i] shr 16 and 255) / 255f
        }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, 3, 256, 256)).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { out ->
                val heat = (out[0] as OnnxTensor).floatBuffer
                val m = 128
                val pts = (0 until 4).map { k ->
                    val h = FloatArray(m * m)
                    heat.position(k * m * m); heat.get(h)
                    val mat = Mat(m, m, CvType.CV_32F); mat.put(0, 0, h)
                    Imgproc.threshold(mat, mat, 0.3, 255.0, Imgproc.THRESH_BINARY)
                    mat.convertTo(mat, CvType.CV_8U)
                    val cs = ArrayList<MatOfPoint>()
                    Imgproc.findContours(mat, cs, Mat(), Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_NONE)
                    val c = cs.maxByOrNull { Imgproc.contourArea(it) } ?: return null
                    val r = Imgproc.boundingRect(c)
                    Point(r.x + r.width / 2.0, r.y + r.height / 2.0)
                }
                Scan.order(pts, m.toFloat(), m.toFloat())
            }
        }
    }.onFailure { Log.w("DocScan", "AI lỗi", it) }.getOrNull()
}
