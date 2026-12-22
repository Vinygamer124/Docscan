package com.hiep.docscan

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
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
    private var replacing: Page? = null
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
        Enhance.init(applicationContext)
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

    private fun button(t: String, main: Boolean = false, f: () -> Unit) = MaterialButton(
        this, null,
        if (main) com.google.android.material.R.attr.materialButtonStyle
        else com.google.android.material.R.attr.materialButtonOutlinedStyle
    ).apply {
        text = t; isAllCaps = false; maxLines = 1
        setPadding(dp(8), 0, dp(8), 0); setOnClickListener { if (!busy) f() }
    }

    private fun row(vararg v: View) = LinearLayout(this).apply {
        setPadding(dp(8), 0, dp(8), 0)
        v.forEach { addView(it, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(dp(3), 0, dp(3), 0) }) }
    }

    private fun screen(title: String, body: View, vararg bars: View) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(TextView(this).apply {
            text = title; textSize = 22f; setPadding(dp(20), dp(14), dp(20), dp(10))
        })
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        bars.forEach { root.addView(it) }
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

    private fun capture() { replacing = null; openCameraChecked() }

    private fun openCameraChecked() {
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
        val grid = GridLayout(this).apply { columnCount = 2; setPadding(dp(8), 0, dp(8), 0) }
        val cell = (resources.displayMetrics.widthPixels - dp(16)) / 2
        pages.forEachIndexed { i, p ->
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(img, -1, dp(210))
                addView(TextView(context).apply { text = "Trang ${i + 1}"; gravity = android.view.Gravity.CENTER })
                setOnClickListener { if (!busy) review(p) }
                setOnLongClickListener { if (!busy) pageMenu(p); true }
            }
            grid.addView(item, ViewGroup.LayoutParams(cell, -2))
            thumbs.execute {
                runCatching { Scan.thumb(p, cell, dp(210)) }.onSuccess { runOnUiThread { img.setImageBitmap(it) } }
            }
        }
        val body: View = if (pages.isEmpty()) TextView(this).apply {
            text = "Chưa có trang nào\nBấm “Chụp” để quét trang đầu tiên"
            textSize = 17f; gravity = android.view.Gravity.CENTER
        } else ScrollView(this).apply { addView(grid) }
        screen(if (pages.isEmpty()) "DocScan" else "DocScan · ${pages.size} trang", body,
            row(button("Nhập ảnh") { replacing = null; gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
                button("Chụp", true) { capture() },
                button("Xuất PDF") { if (pages.isEmpty()) toast("Chưa có trang") else askName() }))
    }

    /** Giữ lâu một trang: đổi thứ tự hoặc xoá */
    private fun pageMenu(p: Page) {
        val i = pages.indexOf(p)
        MaterialAlertDialogBuilder(this).setTitle("Trang ${i + 1}")
            .setItems(arrayOf("Chuyển lên trước", "Chuyển ra sau", "Xoá trang")) { _, w ->
                if (w == 2) { pages.remove(p); File(p.path).delete() }
                else {
                    val j = if (w == 0) i - 1 else i + 1
                    if (j in pages.indices) java.util.Collections.swap(pages, i, j)
                }
                home()
            }.show()
    }

    private fun add(path: String) = work({ Page(path, Scan.detect(Scan.load(path, 1600))) }) {
        val i = replacing?.let { old -> pages.indexOf(old) } ?: -1
        if (i >= 0) { File(pages[i].path).delete(); pages[i] = it } else pages.add(it)
        replacing = null
        crop(it)
    }

    private fun discard(p: Page) {
        MaterialAlertDialogBuilder(this).setTitle("Bỏ trang này?")
            .setPositiveButton("Bỏ") { _, _ -> pages.remove(p); File(p.path).delete(); home() }
            .setNegativeButton("Giữ lại", null).show()
    }

    private fun chooseModel(p: Page) {
        val have = Enhance.installed()
        val get = Enhance.presets.filter { it.url.substringAfterLast('/') !in have }
        val items = have.map { (if (it == Enhance.selected) "✓ " else "") + it } +
            get.map { "Tải: ${it.label}" } + "Tải từ link Hugging Face…"
        MaterialAlertDialogBuilder(this).setTitle("Model cải thiện")
            .setItems(items.toTypedArray()) { _, i ->
                when {
                    i < have.size -> { Enhance.selected = have[i]; p.filter = AI; review(p) }
                    i < have.size + get.size -> get[i - have.size].let { download(p, it.url, it.sha) }
                    else -> {
                        val input = EditText(this).apply { hint = "https://huggingface.co/…/model.onnx"; setSingleLine() }
                        MaterialAlertDialogBuilder(this).setTitle("Link model (ảnh → ảnh)").setView(input)
                            .setPositiveButton("Tải") { _, _ -> download(p, input.text.toString(), null) }
                            .setNegativeButton("Huỷ", null).show()
                    }
                }
            }.show()
    }

    private fun download(p: Page, url: String, sha: String?) {
        if (busy) return
        val text = TextView(this).apply { text = "Đang tải…"; setPadding(dp(24), dp(24), dp(24), dp(24)) }
        val box = MaterialAlertDialogBuilder(this).setView(text).setCancelable(false).show()
        busy = true
        thread {
            var last = -1
            val res = runCatching { Enhance.install(url, sha) { pc ->
                if (pc != last) { last = pc; runOnUiThread { text.text = "Đang tải… $pc%" } }
            } }
            runOnUiThread {
                busy = false; box.dismiss()
                res.onSuccess { p.filter = AI; review(p) }.onFailure { toast("Lỗi: ${it.message}") }
            }
        }
    }

    /** Bước 1: chỉnh khung */
    private fun crop(p: Page): Unit = work({ Scan.load(p.path, 1600) }) { original ->
        editing = true
        val view = CropView(this).apply { image = original; quad = p.quad.clone() }
        screen("Chỉnh khung", view,
            row(button("Tự nhận") { work({ Scan.detect(original) }) { view.quad = it } },
                button("Toàn ảnh") { view.quad = Scan.FULL },
                button("Tiếp tục", true) { p.quad = view.quad.clone(); review(p) }),
            row(button("Bỏ") { discard(p) },
                button("Chụp lại") { replacing = p; openCameraChecked() }))
    }

    /** Bước 2: xem kết quả ngay, chọn bộ lọc */
    private fun review(p: Page): Unit = work({ Scan.render(p, 1800) }) { b: Bitmap ->
        editing = true
        val names = listOf("Gốc", "Magic Pro", "Xám", "Đen trắng")
        val filters = names.mapIndexed { i, n -> button(n, p.filter == i) { p.filter = i; review(p) } }
        screen("Trang ${pages.indexOf(p) + 1}", ZoomView(this, b),
            row(*filters.toTypedArray()),
            row(button("Khung") { crop(p) },
                button("Xoay") { p.rot = (p.rot + 90) % 360; review(p) },
                button(if (p.fill) "Nền trắng ✓" else "Nền trắng") { p.fill = !p.fill; review(p) },
                button("Xong", true) { home() }),
            row(button("Tỉ lệ: " + listOf("Tự", "1:√2", "√2:1")[p.ratio]) { p.ratio = (p.ratio + 1) % 3; review(p) },
                button("AI", p.filter == AI) {
                    if (p.filter == AI || Enhance.selected == null) chooseModel(p) else { p.filter = AI; review(p) }
                }))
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
