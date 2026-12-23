package com.hiep.docscan

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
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

    private val cache = LruCache<String, Bitmap>(40)
    private var homeScroll: ScrollView? = null
    private var scrollY = 0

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
        restore()
        level = getPreferences(MODE_PRIVATE).getInt("level", 1)
        shot = s?.getString("shot")
        if (s == null) cleanStorage()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (editing || cam != null) home() else finish() }
        })
        home()
    }

    override fun onSaveInstanceState(o: Bundle) {
        super.onSaveInstanceState(o); o.putString("shot", shot)
    }

    private val session get() = File(filesDir, "session.json")

    /** Ghi ra file tạm rồi đổi tên để không hỏng dữ liệu khi app bị tắt giữa chừng */
    private fun save() {
        val a = JSONArray()
        pages.forEach { p ->
            a.put(JSONObject().put("path", p.path).put("quad", JSONArray(p.quad.map { it.toDouble() }))
                .put("rot", p.rot).put("filter", p.filter).put("fill", p.fill).put("ratio", p.ratio))
        }
        val tmp = File(filesDir, "session.tmp")
        tmp.writeText(a.toString()); tmp.renameTo(session)
    }

    private fun restore() {
        runCatching {
            val a = JSONArray(session.readText())
            pages = ArrayList((0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                val q = o.getJSONArray("quad")
                Page(o.getString("path"), FloatArray(8) { q.getDouble(it).toFloat() }, o.getInt("rot"),
                    o.getInt("filter"), o.getBoolean("fill"), o.getInt("ratio"))
            }.filter { File(it.path).exists() })
        }
    }

    /** Xoá ảnh mồ côi và model AI của bản cũ. Bỏ qua ảnh nếu file phiên bị hỏng để không xoá nhầm */
    private fun cleanStorage() {
        File(filesDir, "models").deleteRecursively()
        if (session.exists() && runCatching { JSONArray(session.readText()) }.isFailure) return
        val keep = pages.map { it.path }.toSet() + listOfNotNull(shot)
        filesDir.listFiles()?.filter { it.name.startsWith("scan_") && it.path !in keep }?.forEach { it.delete() }
    }

    /** Ảnh gốc từ camera/thư viện rất nặng: thu về cạnh dài 3200 px (đủ cho PDF mức Tối đa) */
    private fun shrink(path: String) {
        val b = Scan.load(path, 3200)
        val tmp = File("$path.tmp")
        tmp.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        b.recycle()
        if (tmp.length() < File(path).length()) tmp.renameTo(File(path)) else tmp.delete()
    }

    override fun onStop() { super.onStop(); save() }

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
        text = t; isAllCaps = false; maxLines = 1; textSize = 13f; letterSpacing = 0f
        cornerRadius = dp(12); insetTop = 0; insetBottom = 0; minWidth = 0; minimumWidth = 0
        setPadding(dp(4), 0, dp(4), 0); setOnClickListener { if (!busy) f() }
    }

    /** Nút phụ không viền */
    private fun tool(t: String, f: () -> Unit) = button(t, false, f).apply { strokeWidth = 0 }

    private fun row(vararg v: View) = LinearLayout(this).apply {
        isBaselineAligned = false   // chữ có dấu làm lệch baseline, khiến nút cao thấp
        setPadding(dp(12), dp(4), dp(12), dp(4))
        v.forEach { addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(4), 0, dp(4), 0) }) }
    }

    private fun screen(title: String, body: View, vararg bars: View, action: View? = null) {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val head = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(8), dp(12), dp(8))
        }
        head.addView(TextView(this).apply { text = title; textSize = 22f }, LinearLayout.LayoutParams(0, -2, 1f))
        action?.let { head.addView(it, -2, dp(40)) }
        root.addView(head, -1, dp(60))
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        bars.forEach { root.addView(it) }
        statusIcons(dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES)
        insets(root)
        setContentView(root)
        save()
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

    /** Chỉ dựng lại ảnh của trang đã thay đổi: tra RAM, rồi đĩa, cuối cùng mới xử lý ảnh gốc */
    private fun showThumb(p: Page, img: ImageView, width: Int) {
        val snap = p.copy(quad = p.quad.clone())
        val key = UUID.nameUUIDFromBytes(
            "${snap.path}|${snap.quad.joinToString()}|${snap.rot}|${snap.filter}|${snap.fill}|${snap.ratio}|$width".toByteArray()
        ).toString()
        cache.get(key)?.let { img.setImageBitmap(it); return }
        val height = dp(210)
        thumbs.execute {
            runCatching {
                val f = File(cacheDir, "thumb_$key.jpg")
                BitmapFactory.decodeFile(f.path) ?: Scan.thumb(snap, width, height).also { b ->
                    f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                }
            }.onSuccess { runOnUiThread { cache.put(key, it); img.setImageBitmap(it) } }
        }
    }

    private fun home() {
        homeScroll?.let { if (it.isAttachedToWindow) scrollY = it.scrollY }
        cam?.stop(); cam = null
        editing = false
        val grid = GridLayout(this).apply { columnCount = 2; setPadding(dp(8), 0, dp(8), 0) }
        val cell = (resources.displayMetrics.widthPixels - dp(16)) / 2
        pages.forEachIndexed { i, p ->
            val img = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8))
                addView(img, -1, dp(210))
                addView(TextView(context).apply { text = "Trang ${i + 1}"; gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
                setOnClickListener { if (!busy) review(p) }
                setOnLongClickListener { if (!busy) pageMenu(p); true }
            }
            grid.addView(item, ViewGroup.LayoutParams(cell, -2))
            showThumb(p, img, cell)
        }
        val body: View = if (pages.isEmpty()) TextView(this).apply {
            text = "Chưa có trang nào\nBấm “Chụp” để quét trang đầu tiên"
            textSize = 17f; gravity = android.view.Gravity.CENTER
        } else ScrollView(this).apply {
            addView(grid); homeScroll = this
            post { scrollTo(0, this@MainActivity.scrollY) }
        }
        val import = button("Nhập ảnh") { replacing = null; gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
        val pdf = button("Xuất PDF") { askName() }.apply { isEnabled = pages.isNotEmpty() }
        screen(if (pages.isEmpty()) "DocScan" else "DocScan (${pages.size} trang)", body,
            row(import, pdf), row(button("Chụp trang mới", true) { capture() }),
            action = if (pages.isEmpty()) null else tool("Xoá tất cả") { clearAll() })
    }

    private fun clearAll() {
        MaterialAlertDialogBuilder(this).setTitle("Xoá tất cả trang?")
            .setMessage("Hãy xuất PDF trước nếu bạn còn cần tài liệu này.")
            .setPositiveButton("Xoá") { _, _ -> pages.forEach { File(it.path).delete() }; pages.clear(); home() }
            .setNegativeButton("Huỷ", null).show()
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

    private fun add(path: String) = work({ shrink(path); Page(path, Scan.detect(Scan.load(path, 1600))) }) {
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

    /** Bước 1: chỉnh khung */
    private fun crop(p: Page): Unit = work({ Scan.load(p.path, 1600) }) { original ->
        editing = true
        val view = CropView(this).apply { image = original; quad = p.quad.clone() }
        screen("Chỉnh khung", view,
            row(tool("Tự nhận") { work({ Scan.detect(original) }) { view.quad = it } },
                tool("Toàn ảnh") { view.quad = Scan.FULL },
                tool("Chụp lại") { replacing = p; openCameraChecked() }),
            row(button("Áp dụng", true) { p.quad = view.quad.clone(); review(p) }),
            action = tool("Bỏ trang") { discard(p) })
    }

    /** Bước 2: xem kết quả ngay, chọn bộ lọc */
    private fun review(p: Page): Unit = work({ Scan.render(p, 1800) }) { b: Bitmap ->
        editing = true
        val names = listOf("Gốc", "Rõ nét", "Xám", "Đen trắng")
        val filters = names.mapIndexed { i, n -> button(n, p.filter == i) { p.filter = i; review(p) } }
        screen("Trang ${pages.indexOf(p) + 1}", ZoomView(this, b),
            row(*filters.toTypedArray()),
            row(tool("Cắt khung") { crop(p) },
                tool("Xoay") { p.rot = (p.rot + 90) % 360; review(p) },
                tool(if (p.fill) "✓ Tẩy nền" else "Tẩy nền") { p.fill = !p.fill; review(p) },
                tool(listOf("Khổ tự do", "A4 dọc", "A4 ngang")[p.ratio]) { p.ratio = (p.ratio + 1) % 3; review(p) }),
            action = button("Xong", true) { home() })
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
                getPreferences(MODE_PRIVATE).edit().putInt("level", level).apply()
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
