package io.dsh.localkb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.util.zip.ZipFile

/**
 * 多格式文本抽取。统一返回 (位置序号, 文本)。
 * 位置语义随格式不同：PDF/OCR=页，EPUB=章，DOCX/TXT/MD/HTML=节，CSV=行块，PPTX=页。
 */
object Extract {

    private val TEXT_EXT = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "xml", "yaml", "yml", "log", "srt", "vtt",
        "py", "kt", "java", "js", "ts", "c", "cpp", "h", "cs", "go", "rs", "rb", "php", "sh", "sql", "html", "htm"
    )

    fun kindOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "pdf" -> "pdf"
            "epub" -> "epub"
            "docx" -> "docx"
            "pptx" -> "pptx"
            "xlsx" -> "xlsx"
            "rtf" -> "rtf"
            "png", "jpg", "jpeg", "webp", "bmp" -> "image"
            in TEXT_EXT -> if (ext == "csv" || ext == "tsv") "csv" else "text"
            else -> "unknown"
        }
    }

    fun isSupported(name: String): Boolean {
        val k = kindOf(name)
        return k != "unknown" && k != "pdf" || k == "pdf"
    }

    fun extract(context: Context, file: File, kind: String): List<Pair<Int, String>> {
        require(kind == "pdf" || file.length() <= 64L * 1024 * 1024) { "该格式单文件不能超过 64 MiB" }
        return when (kind) {
            "pdf" -> buildList { forEachPage(context, file, kind) { _, page, text -> add(page to text) } }
            "epub" -> DocumentFormats.epub(file)
            "docx" -> docx(file)
            "pptx" -> pptx(file)
            "xlsx" -> DocumentFormats.xlsx(file)
            "rtf" -> blocks(RtfText.decode(file.readBytes()))
            "image" -> ocrImage(context, file)
            "csv" -> csv(file)
            else -> text(file)
        }
    }

    /** 页级回调：PDF 只处理未提交页，文字层不足的页面单独 OCR。 */
    fun forEachPage(
        context: Context, file: File, kind: String, fromPage: Int = 1,
        cancelled: () -> Boolean = { false }, onPage: (Int, Int, String) -> Unit,
    ) {
        if (kind != "pdf") {
            val pages = extract(context, file, kind)
            val total = pages.maxOfOrNull { it.first } ?: 0
            for ((page, text) in pages) {
                if (cancelled()) throw kotlinx.coroutines.CancellationException()
                if (page >= fromPage) onPage(total, page, text)
            }
            return
        }
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context.applicationContext)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(file,
            com.tom_roush.pdfbox.io.MemoryUsageSetting.setupMixed(32L * 1024 * 1024).setTempDir(context.cacheDir)
        ).use { document ->
            val stripper = com.tom_roush.pdfbox.text.PDFTextStripper()
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    for (pageNo in fromPage.coerceAtLeast(1)..document.numberOfPages) {
                        if (cancelled()) throw kotlinx.coroutines.CancellationException()
                        stripper.startPage = pageNo
                        stripper.endPage = pageNo
                        var text = stripper.getText(document)
                        if (text.count { it.isLetterOrDigit() } < 20) {
                            renderer.openPage(pageNo - 1).use { page ->
                                val width = 1400
                                val height = (width * page.height.toDouble() / page.width).toInt().coerceIn(1, 8000)
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                try {
                                    bitmap.eraseColor(android.graphics.Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val recognized = ocrBitmap(bitmap)
                                    if (recognized.isNotBlank()) text = recognized
                                } finally { bitmap.recycle() }
                            }
                        }
                        if (cancelled()) throw kotlinx.coroutines.CancellationException()
                        onPage(document.numberOfPages, pageNo, text)
                    }
                }
            }
        }
    }

    // ---------------- 纯文本 ----------------

    private fun decode(bytes: ByteArray): String {
        // BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val utf8 = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
        val replacement = utf8?.count { it == '\uFFFD' } ?: Int.MAX_VALUE
        if (utf8 != null && replacement * 100 / maxOf(1, utf8.length) < 1) return utf8
        // 常见中文编码回退
        return runCatching { String(bytes, charset("GBK")) }.getOrElse { utf8 ?: "" }
    }

    private fun blocks(text: String, target: Int = 1800): List<Pair<Int, String>> {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n')
        val paras = clean.split(Regex("\n{1,}")).map { it.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<Pair<Int, String>>()
        val sb = StringBuilder()
        var idx = 1
        for (p in paras) {
            if (sb.length + p.length > target && sb.isNotEmpty()) {
                out.add(idx++ to sb.toString())
                sb.setLength(0)
            }
            sb.append(p).append('\n')
        }
        if (sb.isNotEmpty()) out.add(idx to sb.toString())
        return out
    }

    private fun text(file: File): List<Pair<Int, String>> = blocks(decode(file.readBytes()))

    private fun csv(file: File): List<Pair<Int, String>> {
        val lines = decode(file.readBytes()).split('\n')
        val out = ArrayList<Pair<Int, String>>()
        val header = lines.firstOrNull().orEmpty()
        var idx = 1
        val sb = StringBuilder(header).append('\n')
        for (i in 1 until lines.size) {
            sb.append(lines[i]).append('\n')
            if (sb.length > 1800) {
                out.add(idx++ to sb.toString())
                sb.setLength(0)
            }
        }
        if (sb.isNotBlank()) out.add(idx to sb.toString())
        return out
    }

    // ---------------- 压缩包/办公 ----------------

    private fun stripXml(s: String): String {
        var t = s
            .replace(Regex("(?i)<w:p[ >]"), "\n<w:p ")
            .replace(Regex("(?i)</w:p>"), "\n")
            .replace(Regex("(?i)<a:p>"), "\n")
            .replace(Regex("(?i)</a:p>"), "\n")
            .replace(Regex("(?s)<[^>]+>"), " ")
        t = t.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'").replace("&#160;", " ")
        return t.replace(Regex("[ \t]{2,}"), " ")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun docx(file: File): List<Pair<Int, String>> {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("word/document.xml") ?: return emptyList()
            val xml = BoundedZip.read(zip, entry).toString(Charsets.UTF_8)
            return blocks(stripXml(xml))
        }
    }

    private fun pptx(file: File): List<Pair<Int, String>> {
        ZipFile(file).use { zip ->
            val slides = zip.entries().toList()
                .filter { it.name.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
                .sortedBy { Regex("\\d+").find(it.name)?.value?.toIntOrNull() ?: 0 }
            val out = ArrayList<Pair<Int, String>>()
            slides.forEachIndexed { i, e ->
                val xml = BoundedZip.read(zip, e).toString(Charsets.UTF_8)
                val t = stripXml(xml)
                if (t.isNotBlank()) out.add((i + 1) to t)
            }
            return out
        }
    }

    // ---------------- OCR ----------------

    private val recognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    private fun ocrBitmap(bmp: Bitmap): String {
        val image = InputImage.fromBitmap(bmp, 0)
        return Tasks.await(recognizer.process(image)).text
    }

    private fun ocrImage(context: Context, file: File): List<Pair<Int, String>> {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "图片无法读取" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
        val bitmap = requireNotNull(android.graphics.BitmapFactory.decodeFile(file.absolutePath,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }))
        return try { listOf(1 to ocrBitmap(bitmap)) } finally { bitmap.recycle() }
    }
}
