package com.hiep.docscan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.security.MessageDigest

/** Model ONNX cải thiện tài liệu tải từ Hugging Face, chạy theo ô (tile). */
object Enhance {
    class Model(val label: String, val url: String, val sha: String?)
    private const val BASE = "https://huggingface.co/EasyImageSharp/EasyImageSharp-models/resolve/main/"
    val presets = listOf(
        Model("Đen trắng AI · 0,3 MB", BASE + "sauvolanet.onnx",
            "948AAEA4882D4D6734C0FEC4739381857BE97F62526AD8BA8CA067A353106160"),
        Model("Khử nhiễu · 2,7 MB", BASE + "dncnn_gray_blind.onnx",
            "A0A21D0677EA5FB83A66D922EBFB22BC81926C79044B08778F4A6D740FA7864F"),
        Model("Làm nét chữ (chậm) · 4,9 MB", BASE + "realesrgan_general_x4v3.onnx",
            "AAA2B465D2258BDCC30D51076BC358DA00D1595D2FA05697979E782F97DE325A"))

    private lateinit var app: Context
    fun init(c: Context) { app = c.applicationContext }
    private val dir get() = File(app.filesDir, "models").apply { mkdirs() }
    private val prefs get() = app.getSharedPreferences("enhance", Context.MODE_PRIVATE)
    private val env by lazy { OrtEnvironment.getEnvironment() }
    private var cached: Pair<String, OrtSession>? = null

    fun installed(): List<String> = dir.list()?.filter { it.endsWith(".onnx") }?.sorted() ?: emptyList()
    var selected: String?
        get() = prefs.getString("model", null)?.takeIf { File(dir, it).exists() }
        set(v) { prefs.edit().putString("model", v).apply() }
    val binary get() = selected?.contains("sauvola") == true

    /** Tải (nếu chưa có), kiểm tra rồi chọn. Gọi ở luồng nền. */
    fun install(url: String, sha: String?, progress: (Int) -> Unit): String {
        val u = url.trim().replace("/blob/", "/resolve/")
        require(u.startsWith("https://huggingface.co/")) { "Chỉ nhận link https://huggingface.co/…" }
        val name = u.substringBefore('?').substringAfterLast('/')
        require(name.endsWith(".onnx")) { "Link phải trỏ tới file .onnx" }
        val file = File(dir, name)
        if (!file.exists()) {
            val part = File(dir, "$name.part")
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000
            try {
                check(c.responseCode == 200) { "HTTP ${c.responseCode}" }
                val total = c.contentLengthLong
                val md = MessageDigest.getInstance("SHA-256")
                var done = 0L
                c.inputStream.use { i -> part.outputStream().use { o ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = i.read(buf); if (n < 0) break
                        o.write(buf, 0, n); md.update(buf, 0, n); done += n
                        if (total > 0) progress((done * 100 / total).toInt())
                    }
                } }
                val got = md.digest().joinToString("") { "%02X".format(it) }
                check(sha == null || got == sha) { "File tải về không đúng mã kiểm tra" }
                env.createSession(part.path).use { s ->
                    val shape = (s.inputInfo.values.first().info as TensorInfo).shape
                    check(shape.size == 4 && (shape[2] <= 0 || shape[2] == shape[3])) { "Model không đúng dạng ảnh → ảnh" }
                }
                check(part.renameTo(file)) { "Không lưu được file" }
            } finally { part.delete(); c.disconnect() }
        }
        selected = name
        return name
    }

    private fun session(name: String): OrtSession {
        cached?.let { if (it.first == name) return it.second else it.second.close() }
        return env.createSession(File(dir, name).path).also { cached = name to it }
    }

    /** Sửa trực tiếp ảnh RGBA. false nếu chưa chọn model. */
    @Synchronized
    fun apply(rgba: Mat): Boolean {
        val name = selected ?: return false
        val s = session(name)
        val shape = (s.inputInfo.values.first().info as TensorInfo).shape
        val ch = if (shape[1] == 1L) 1 else 3
        val tile = if (shape[2] > 0) shape[2].toInt() else if (name.contains("esrgan")) 128 else 256
        val pad = tile / 16
        val step = tile - 2 * pad

        val rgb = Mat(); Imgproc.cvtColor(rgba, rgb, Imgproc.COLOR_RGBA2RGB)
        val big = Mat(); Core.copyMakeBorder(rgb, big, pad, pad + step, pad, pad + step, Core.BORDER_REFLECT)
        val out = rgb.clone()
        for (y in 0 until rgb.rows() step step) for (x in 0 until rgb.cols() step step) {
            val src = big.submat(y, y + tile, x, x + tile).clone()
            val inp = Mat()
            if (ch == 1) Imgproc.cvtColor(src, inp, Imgproc.COLOR_RGB2GRAY) else src.copyTo(inp)
            inp.convertTo(inp, CvType.CV_32F, 1.0 / 255)
            val planes = ArrayList<Mat>(); Core.split(inp, planes)
            val data = FloatArray(ch * tile * tile)
            val tmp = FloatArray(tile * tile)
            planes.forEachIndexed { i, p -> p.get(0, 0, tmp); tmp.copyInto(data, i * tile * tile) }

            val res = Mat()
            OnnxTensor.createTensor(env, FloatBuffer.wrap(data),
                longArrayOf(1, ch.toLong(), tile.toLong(), tile.toLong())).use { t ->
                s.run(mapOf(s.inputNames.first() to t)).use { r ->
                    val o = r[0] as OnnxTensor
                    val os = o.info.shape
                    val oc = os[1].toInt(); val oh = os[2].toInt(); val ow = os[3].toInt()
                    val buf = o.floatBuffer
                    val outs = List(oc) { i ->
                        val a = FloatArray(oh * ow); buf.position(i * oh * ow); buf.get(a)
                        Mat(oh, ow, CvType.CV_32F).apply { put(0, 0, a) }
                    }
                    Core.merge(outs, res)
                    outs.forEach { it.release() }
                }
            }
            if (res.rows() != tile) Imgproc.resize(res, res, Size(tile.toDouble(), tile.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)

            val result = Mat()
            if (name.contains("sauvola")) {          // bản đồ ngưỡng: sáng hơn ngưỡng -> trắng
                val bin = Mat(); Core.compare(inp, res, bin, Core.CMP_GE)
                Imgproc.cvtColor(bin, result, Imgproc.COLOR_GRAY2RGB); bin.release()
            } else if (name.contains("dncnn")) {     // đầu ra là nhiễu: trừ khỏi cả 3 kênh, giữ màu
                val n3 = Mat(); Core.merge(listOf(res, res, res), n3)
                src.convertTo(result, CvType.CV_32F, 1.0 / 255)
                Core.subtract(result, n3, result)
                result.convertTo(result, CvType.CV_8U, 255.0); n3.release()
            } else {
                res.convertTo(result, CvType.CV_8U, 255.0)
                if (result.channels() == 1) Imgproc.cvtColor(result, result, Imgproc.COLOR_GRAY2RGB)
            }
            val w = minOf(step, rgb.cols() - x); val h = minOf(step, rgb.rows() - y)
            result.submat(pad, pad + h, pad, pad + w).copyTo(out.submat(y, y + h, x, x + w))
            src.release(); inp.release(); res.release(); result.release(); planes.forEach { it.release() }
        }
        Imgproc.cvtColor(out, rgba, Imgproc.COLOR_RGB2RGBA)
        rgb.release(); big.release(); out.release()
        return true
    }
}
