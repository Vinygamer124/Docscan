package com.hiep.docscan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/** Lớp phủ trên khung xem trước: vẽ khung tài liệu tự nhận + vòng lấy nét khi chạm */
private class Overlay(c: Context) : View(c) {
    var quad: FloatArray? = null
    var aspect = 3f / 4f              // rộng/cao của khung hình đang hiển thị (đã xoay thẳng)
    var onTap: ((Float, Float) -> Unit)? = null
    private var focus: Pair<Float, Float>? = null
    private val d = resources.displayMetrics.density
    private val green = 0xFF1DE9B6.toInt()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green; style = Paint.Style.STROKE; strokeWidth = 3 * d }
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x331DE9B6 }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = green }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2 * d }

    /** Vùng ảnh thật sự hiển thị: PreviewView dùng FIT_CENTER nên trùng với phép co giãn này */
    private fun shown(): RectF {
        val h = min(height.toFloat(), width / aspect); val w = h * aspect
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    fun showFocus(x: Float, y: Float) {
        focus = x to y; invalidate()
        postDelayed({ focus = null; invalidate() }, 900)
    }

    override fun onDraw(cv: Canvas) {
        val q = quad
        if (q != null) {
            val r = shown()
            fun px(i: Int) = r.left + q[i * 2] * r.width()
            fun py(i: Int) = r.top + q[i * 2 + 1] * r.height()
            val path = Path().apply { moveTo(px(0), py(0)); for (i in 1..3) lineTo(px(i), py(i)); close() }
            cv.drawPath(path, tint); cv.drawPath(path, line)
            for (i in 0..3) cv.drawCircle(px(i), py(i), 8 * d, dot)
        }
        focus?.let { cv.drawCircle(it.first, it.second, 32 * d, ring) }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) { onTap?.invoke(e.x, e.y); performClick() }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}

/**
 * Giao diện camera riêng (CameraX): tự dò và vẽ khung tài liệu theo thời gian thực,
 * hỗ trợ flash (Tắt / Tự động / Bật đèn liên tục) và chạm để lấy nét.
 */
class CameraScreen(
    private val act: ComponentActivity,
    private val newFile: () -> File,
    private val onShot: (String) -> Unit,
    private val onClose: () -> Unit,
    private val onFail: () -> Unit,
) : FrameLayout(act) {

    private val previewView = PreviewView(act).apply {
        scaleType = PreviewView.ScaleType.FIT_CENTER
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    }
    private val overlay = Overlay(act)
    private val hint = TextView(act)
    private val shutter: FrameLayout
    private val flashBtn = TextView(act)

    private var provider: ProcessCameraProvider? = null
    private var cam: Camera? = null
    private var capture: ImageCapture? = null
    private var analysis: ImageAnalysis? = null
    private val exec = Executors.newSingleThreadExecutor()
    private var stopped = false
    private var shooting = false
    private var flash = 0                 // 0 tắt, 1 tự động, 2 bật đèn liên tục
    private var lastRun = 0L
    private var miss = 0
    private var rot = 0

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun oval(color: Int, stroke: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL; setColor(color); if (stroke > 0) setStroke(stroke, Color.WHITE)
    }

    private val orient = object : OrientationEventListener(act) {
        override fun onOrientationChanged(o: Int) {
            // ảnh chụp và ảnh phân tích luôn khớp với chiều đang hiển thị trên màn hình
            val r = this@CameraScreen.display?.rotation ?: return
            if (r != rot) { rot = r; capture?.targetRotation = r; analysis?.targetRotation = r }
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        addView(previewView, LayoutParams(-1, -1))
        addView(overlay, LayoutParams(-1, -1))

        hint.apply {
            text = "Đưa tài liệu vào khung"; setTextColor(Color.WHITE); textSize = 14f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply { setColor(0x99000000.toInt()); cornerRadius = dp(20).toFloat() }
        }
        addView(hint, LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(12) })

        val close = TextView(act).apply {
            text = "Đóng"; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(8), dp(24), dp(8), dp(24)); setOnClickListener { onClose() }
        }
        shutter = FrameLayout(act).apply {
            background = oval(Color.TRANSPARENT, dp(4))
            addView(View(act).apply { background = oval(Color.WHITE) },
                LayoutParams(dp(56), dp(56), Gravity.CENTER))
            setOnClickListener { shoot() }
        }
        flashBtn.apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(8), dp(24), dp(8), dp(24)); visibility = View.INVISIBLE
            setOnClickListener { flash = (flash + 1) % 3; applyFlash() }
        }
        applyFlash()
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt())
            addView(close, LinearLayout.LayoutParams(0, -2, 1f))
            addView(shutter, LinearLayout.LayoutParams(dp(76), dp(76)))
            addView(flashBtn, LinearLayout.LayoutParams(0, -2, 1f))
        }
        addView(bar, LayoutParams(-1, dp(116), Gravity.BOTTOM))

        overlay.onTap = { x, y ->
            cam?.let {
                val pt = previewView.meteringPointFactory.createPoint(x, y)
                it.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
                overlay.showFocus(x, y)
            }
        }
    }

    private fun applyFlash() {
        flashBtn.text = arrayOf("⚡ Tắt", "⚡ Tự động", "⚡ Bật")[flash]
        flashBtn.setTextColor(if (flash == 0) Color.WHITE else 0xFFFFD54F.toInt())
        capture?.flashMode = if (flash == 1) ImageCapture.FLASH_MODE_AUTO else ImageCapture.FLASH_MODE_OFF
        cam?.cameraControl?.enableTorch(flash == 2)   // "Bật" = đèn sáng liên tục, soi rõ cả lúc căn khung
    }

    private fun selector(strategy: ResolutionStrategy? = null) = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
        .apply { strategy?.let { setResolutionStrategy(it) } }.build()

    fun start() {
        val future = ProcessCameraProvider.getInstance(act)
        future.addListener({
            if (stopped) return@addListener
            runCatching {
                val p = future.get(); provider = p
                val preview = Preview.Builder().setResolutionSelector(selector()).build()
                    .also { it.surfaceProvider = previewView.surfaceProvider }
                // ~12MP là đủ nét cho A4, tránh file 100MP quá nặng
                val cap = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setResolutionSelector(selector(ResolutionStrategy(android.util.Size(4032, 3024),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))).build()
                val ana = ImageAnalysis.Builder()
                    .setResolutionSelector(selector(ResolutionStrategy(android.util.Size(640, 480),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)))
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                ana.setAnalyzer(exec) { analyze(it) }
                capture = cap; analysis = ana
                p.unbindAll()
                cam = p.bindToLifecycle(act, CameraSelector.DEFAULT_BACK_CAMERA, preview, cap, ana)
                rot = display?.rotation ?: 0
                if (cam!!.cameraInfo.hasFlashUnit()) flashBtn.visibility = View.VISIBLE else flash = 0
                applyFlash()
                if (orient.canDetectOrientation()) orient.enable()
            }.onFailure { if (!stopped) onFail() }
        }, ContextCompat.getMainExecutor(act))
    }

    fun stop() {
        if (stopped) return
        stopped = true
        orient.disable()
        analysis?.clearAnalyzer()
        runCatching { cam?.cameraControl?.enableTorch(false) }
        provider?.unbindAll()
        exec.shutdown()
    }

    private fun shoot() {
        val c = capture ?: return
        if (shooting) return
        shooting = true; shutter.alpha = 0.5f
        val file = newFile()
        c.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), ContextCompat.getMainExecutor(act),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(r: ImageCapture.OutputFileResults) { stop(); onShot(file.path) }
                override fun onError(e: ImageCaptureException) {
                    shooting = false; shutter.alpha = 1f
                    Toast.makeText(act, "Lỗi chụp: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            })
    }

    /** Chạy trên luồng nền: lấy kênh Y (ảnh xám) của khung hình, xoay thẳng rồi dò khung tài liệu */
    private fun analyze(img: ImageProxy) {
        try {
            val now = SystemClock.uptimeMillis()
            if (now - lastRun < 100) return          // tối đa ~10 lần/giây cho đỡ nóng máy
            lastRun = now
            val plane = img.planes[0]
            val bytes = ByteArray(plane.buffer.remaining()).also { plane.buffer.get(it) }
            val full = Mat(img.height, plane.rowStride, CvType.CV_8UC1).also { it.put(0, 0, bytes) }
            val gray = full.submat(0, img.height, 0, img.width)
            val up = Mat()
            when (img.imageInfo.rotationDegrees) {
                90 -> Core.rotate(gray, up, Core.ROTATE_90_CLOCKWISE)
                180 -> Core.rotate(gray, up, Core.ROTATE_180)
                270 -> Core.rotate(gray, up, Core.ROTATE_90_COUNTERCLOCKWISE)
                else -> gray.copyTo(up)
            }
            val q = Scan.findQuad(up, 320.0, 0.12)
            val aspect = up.cols().toFloat() / up.rows()
            up.release(); gray.release(); full.release()
            post { if (!stopped) update(q, aspect) }
        } finally { img.close() }
    }

    private fun update(q: FloatArray?, aspect: Float) {
        overlay.aspect = aspect
        if (q != null) {
            miss = 0
            val cur = overlay.quad
            // làm mượt để khung không giật; nhảy hẳn khi tài liệu đổi vị trí lớn
            overlay.quad = if (cur == null || (0..7).any { abs(cur[it] - q[it]) > 0.12f }) q
                else FloatArray(8) { cur[it] * 0.5f + q[it] * 0.5f }
        } else if (++miss > 6) overlay.quad = null    // mất khung vài lần liên tiếp mới ẩn
        overlay.invalidate()
        hint.text = if (overlay.quad != null) "Đã nhận khung — bấm chụp" else "Đưa tài liệu vào khung"
    }
}
