package com.hiep.docscan

import android.Manifest
import android.app.Dialog
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.opencv.android.OpenCVLoader
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var pages = ArrayList<Page>()
    private var shot: String? = null
    private var busy = false
    private var editing = false
    private var cam: CameraScreen? = null
    private var level = 1
    private val thumbs = Executors.newSingleThreadExecutor() // lần lượt từng trang, tránh hết RAM

    private class Level(val label: String, val max: Int, val jpeg: Int)
    private val levels = listOf(
        Level("Tối đa (file lớn)", 3200, 95), Level("Cao (khuyên dùng)", 2200, 85),
        Level("Vừa", 1600, 70), Level("Nhỏ (dễ gửi)", 1200, 55))

    private val camera = registerForActivityResult(TakePicture()) { ok -> if (ok) shot?.let { add(it) } }
    private val camPerm = registerForActivityResult(RequestPermission()) { ok ->
        if (ok) openCamera() else toast("Cần cấp quyền camera để chụp")
    }
    private val gallery = registerForActivityResult(PickVisualMedia()) { uri: Uri? ->
        if (uri != null) work({
            val f = newFile()
            contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } }
            f.path
        }) { add(it) }
    }
    private val savePdf = registerForActivityResult(CreateDocument("application/pdf")) { uri ->
        if (uri != null) work({ writePdf(uri) }) { toast("Đã lưu PDF") }
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        check(OpenCVLoader.initLocal())
        Ai.init(applicationContext)
        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        (s?.getSerializable("pages") as? ArrayList<Page>)?.let { pages = it }
        shot = s?.getString("shot")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (editing || cam != null) home() else finish() }
        })
        home()
    }

    override fun onSaveInstanceState(o: Bundle) {
        super.onSaveInstanceState(o); o.putSerializable("pages", pages); o.putString("shot", shot)
    }

    private fun newFile() = File(filesDir, "scan_${System.nanoTime()}.jpg")
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun <T> work(job: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        thread {
            val res = runCatching(job)
            runOnUiThread {
                busy = false
                res.onSuccess(done).onFailure { toast("Lỗi: ${it.message}") }
            }
        }
    }

    private fun button(t: String, f: () -> Unit) = MaterialButton(this).apply {
        text = t; setOnClickListener { if (!busy) f() }
    }

    private fun screen(body: View, vararg buttons: View) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        buttons.toList().chunked(2).forEach { row ->
            val l = LinearLayout(this)
            row.forEach { l.addView(it, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(6), 0, dp(6), 0) }) }
            root.addView(l)
        }
        statusIcons(dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES)
        insets(root)
        setContentView(root)
    }

    private fun insets(root: View) = ViewCompat.setOnApplyWindowInsetsListener(root) { v, i ->
        val b = i.getInsets(WindowInsetsCompat.Type.systemBars())
        v.setPadding(b.left, b.top, b.right, b.bottom); i
    }

    /** dark = biểu tượng thanh trạng thái màu tối (nền sáng) */
    private fun statusIcons(dark: Boolean) = WindowCompat.getInsetsController(window, window.decorView).run {
        isAppearanceLightStatusBars = dark; isAppearanceLightNavigationBars = dark
    }

    private fun capture() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openCamera()
        else camPerm.launch(Manifest.permission.CAMERA)
    }

    /** Camera riêng, tự hiện khung + flash. Nếu CameraX lỗi thì dùng camera hệ thống như cũ */
    private fun openCamera() {
        editing = false
        val v = CameraScreen(this, ::newFile, onShot = { cam = null; add(it) }, onClose = { home() },
            onFail = { home(); toast("Camera lỗi, dùng camera mặc định"); systemShot() })
        cam = v
        statusIcons(dark = false)
        insets(v)
        setContentView(v)
        v.start()
    }

    private fun systemShot() {
        val f = newFile(); shot = f.path
        camera.launch(FileProvider.getUriForFile(this, "$packageName.files", f))
    }

    private fun home() {
        cam?.stop(); cam = null
        editing = false
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (pages.isEmpty()) list.addView(TextView(this).apply {
            text = "Chưa có trang nào.\nChụp hoặc chọn ảnh để bắt đầu."; textSize = 18f; setPadding(dp(24), dp(48), dp(24), 0)
        })
        pages.forEachIndexed { i, p ->
            val img = ImageView(this).apply { adjustViewBounds = true; setPadding(dp(16), dp(8), dp(16), dp(8)); setOnClickListener { if (!busy) edit(p) } }
            list.addView(img, -1, dp(240))
            list.addView(button("Xoá trang ${i + 1}") { pages.remove(p); File(p.path).delete(); home() })
            thumbs.execute {
                runCatching { Scan.thumb(p, resources.displayMetrics.widthPixels - dp(32), dp(224)) }
                    .onSuccess { runOnUiThread { img.setImageBitmap(it) } }
            }
        }
        screen(ScrollView(this).apply { addView(list) },
            button("Chụp") { capture() },
            button("Thư viện") { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
            button("Xuất PDF") { if (pages.isEmpty()) toast("Chưa có trang") else askName() })
    }

    private fun add(path: String) = work({ Page(path, Scan.detect(Scan.load(path, 1600))) }) { pages.add(it); edit(it) }

    private fun edit(p: Page) = work({ Scan.load(p.path, 1600) }) { original ->
        editing = true
        val crop = CropView(this).apply { image = original; quad = p.quad.clone() }
        fun preview() {
            p.quad = crop.quad.clone()
            work({ Scan.render(p, 2200) }) { b: Bitmap ->
                Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
                    setContentView(ZoomView(context, b)); show()
                }
            }
        }
        lateinit var magic: MaterialButton
        fun label() = if (p.magic) "Magic Pro: BẬT" else "Magic Pro: TẮT"
        magic = button(label()) { p.magic = !p.magic; magic.text = label(); preview() }
        lateinit var fill: MaterialButton
        fun fillLabel() = if (p.fill) "Lấp nền trắng: BẬT" else "Lấp nền trắng: TẮT"
        fill = button(fillLabel()) { p.fill = !p.fill; fill.text = fillLabel(); preview() }
        screen(crop, magic, fill,
            button("Xoay 90°") { p.rot = (p.rot + 90) % 360; preview() },
            button("Tự nhận khung") { work({ Scan.detect(original) }) { crop.quad = it } },
            button("Toàn ảnh") { crop.quad = Scan.FULL },
            button("Xem trước") { preview() },
            button("Xong") { p.quad = crop.quad.clone(); home() })
    }

    private fun askName() {
        val input = EditText(this).apply { setText("TaiLieu_${System.currentTimeMillis() / 1000}"); setSingleLine() }
        val group = RadioGroup(this)
        levels.forEachIndexed { i, l -> group.addView(RadioButton(this).apply { text = l.label; id = i + 1 }) }
        group.check(level + 1)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(24), 0, dp(24), 0)
            addView(input); addView(group)
        }
        MaterialAlertDialogBuilder(this).setTitle("Lưu PDF").setView(box)
            .setPositiveButton("Lưu") { _, _ ->
                val n = input.text.toString().trim().removeSuffix(".pdf").replace(Regex("[\\\\/:*?\"<>|]"), "_")
                level = group.checkedRadioButtonId - 1
                savePdf.launch("${n.ifEmpty { "TaiLieu" }}.pdf")
            }
            .setNegativeButton("Huỷ", null).show()
    }

    /** Tự ghi PDF, nhúng thẳng JPEG để mức nén có tác dụng thật */
    private fun writePdf(uri: Uri) {
        val q = levels[level]
        contentResolver.openOutputStream(uri, "wt")!!.buffered().use { out ->
            var pos = 0
            val offsets = sortedMapOf<Int, Int>()
            fun raw(b: ByteArray) { out.write(b); pos += b.size }
            fun text(t: String) = raw(t.toByteArray(Charsets.US_ASCII))
            fun obj(n: Int, body: String, stream: ByteArray? = null) {
                offsets[n] = pos
                text("$n 0 obj\n<< $body >>\n")
                if (stream != null) { text("stream\n"); raw(stream); text("\nendstream\n") }
                text("endobj\n")
            }
            text("%PDF-1.4\n")
            obj(1, "/Type /Catalog /Pages 2 0 R")
            val kids = pages.indices.joinToString(" ") { "${3 + it * 3} 0 R" }
            obj(2, "/Type /Pages /Kids [$kids] /Count ${pages.size}")
            pages.forEachIndexed { i, p ->
                val n = 3 + i * 3
                val b = Scan.render(p, q.max)
                val jpg = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, q.jpeg, it) }.toByteArray()
                val h = 595 * b.height / b.width
                val draw = "q 595 0 0 $h 0 0 cm /I Do Q".toByteArray()
                obj(n, "/Type /Page /Parent 2 0 R /MediaBox [0 0 595 $h] /Resources << /XObject << /I ${n + 2} 0 R >> >> /Contents ${n + 1} 0 R")
                obj(n + 1, "/Length ${draw.size}", draw)
                obj(n + 2, "/Type /XObject /Subtype /Image /Width ${b.width} /Height ${b.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpg.size}", jpg)
                b.recycle()
            }
            val xref = pos
            text("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
            offsets.values.forEach { text("%010d 00000 n \n".format(Locale.US, it)) }
            text("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        }
    }
}
