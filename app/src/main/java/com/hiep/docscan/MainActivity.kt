package com.hiep.docscan

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.opencv.android.OpenCVLoader
import java.io.File
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
    private var pages = ArrayList<Page>()
    private var shot: String? = null
    private var busy = false
    private var editing = false

    private val camera = registerForActivityResult(TakePicture()) { ok -> if (ok) shot?.let { add(it) } }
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
            override fun handleOnBackPressed() { if (editing) home() else finish() }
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
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, i ->
            val b = i.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(b.left, b.top, b.right, b.bottom); i
        }
        setContentView(root)
    }

    private fun home() {
        editing = false
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        if (pages.isEmpty()) list.addView(TextView(this).apply {
            text = "Chưa có trang nào.\nChụp hoặc chọn ảnh để bắt đầu."; textSize = 18f; setPadding(dp(24), dp(48), dp(24), 0)
        })
        pages.forEachIndexed { i, p ->
            val img = ImageView(this).apply { adjustViewBounds = true; setPadding(dp(16), dp(8), dp(16), dp(8)); setOnClickListener { if (!busy) edit(p) } }
            list.addView(img, -1, dp(240))
            list.addView(button("Xoá trang ${i + 1}") { pages.remove(p); File(p.path).delete(); home() })
            thread { val b = Scan.render(p, 700); runOnUiThread { img.setImageBitmap(b) } }
        }
        screen(ScrollView(this).apply { addView(list) },
            button("Chụp") {
                val f = newFile(); shot = f.path
                camera.launch(FileProvider.getUriForFile(this, "$packageName.files", f))
            },
            button("Thư viện") { gallery.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
            button("Xuất PDF") { if (pages.isEmpty()) toast("Chưa có trang") else askName() })
    }

    private fun add(path: String) = work({ Page(path, Scan.detect(Scan.load(path, 1600))) }) { pages.add(it); edit(it) }

    private fun edit(p: Page) = work({ Scan.load(p.path, 1600) }) { original ->
        editing = true
        val crop = CropView(this).apply { image = original; quad = p.quad.clone() }
        fun preview() {
            p.quad = crop.quad.clone()
            work({ Scan.render(p, 1600) }) { b: Bitmap ->
                val v = ImageView(this).apply { setImageBitmap(b) }
                MaterialAlertDialogBuilder(this).setView(v).setPositiveButton("Đóng", null).show()
            }
        }
        lateinit var magic: MaterialButton
        fun label() = if (p.magic) "Magic Pro: BẬT" else "Magic Pro: TẮT"
        magic = button(label()) { p.magic = !p.magic; magic.text = label(); preview() }
        screen(crop, magic,
            button("Xoay 90°") { p.rot = (p.rot + 90) % 360; preview() },
            button("Tự nhận khung") { work({ Scan.detect(original) }) { crop.quad = it } },
            button("Toàn ảnh") { crop.quad = Scan.FULL },
            button("Xem trước") { preview() },
            button("Xong") { p.quad = crop.quad.clone(); home() })
    }

    private fun askName() {
        val input = EditText(this).apply { setText("TaiLieu_${System.currentTimeMillis() / 1000}"); setSingleLine() }
        MaterialAlertDialogBuilder(this).setTitle("Tên file PDF").setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                val n = input.text.toString().trim().removeSuffix(".pdf").replace(Regex("[\\\\/:*?\"<>|]"), "_")
                savePdf.launch("${n.ifEmpty { "TaiLieu" }}.pdf")
            }
            .setNegativeButton("Huỷ", null).show()
    }

    private fun writePdf(uri: Uri) {
        val pdf = PdfDocument()
        try {
            pages.forEachIndexed { i, p ->
                val b = Scan.render(p, 2200)
                val h = 595 * b.height / b.width
                val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, h, i + 1).create())
                page.canvas.drawBitmap(b, null, Rect(0, 0, 595, h), null)
                pdf.finishPage(page)
            }
            contentResolver.openOutputStream(uri, "wt")!!.use { pdf.writeTo(it) }
        } finally { pdf.close() }
    }
}
