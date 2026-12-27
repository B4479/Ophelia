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

    fun isSupported(name: String) = kindOf(name) != "unknown"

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
        cancelled: () -> Boolean = { false }, forceOcr: Int = 0, method: (String)->Unit = {},
        reuse: (Int)->Pair<String,String>? = {null},
        onPage: (Int, Int, String) -> Unit,
    ) {
        if (kind=="text" || kind=="csv") {
            streamText(file,kind,cancelled) { index,body ->
                if (index>=fromPage) onPage(index,index,body)
            }
            return
        }
        if (kind != "pdf") {
            if(kind=="image") method("OCR · 请复核")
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
                        val cached=if(forceOcr>0 && pageNo!=forceOcr) reuse(pageNo) else null
                        if(cached!=null) {
                            method(cached.second)
                            onPage(document.numberOfPages,pageNo,cached.first)
                            continue
                        }
                        stripper.startPage = pageNo
                        stripper.endPage = pageNo
                        var text = stripper.getText(document)
                        val sparse = text.count { it.isLetterOrDigit() } < 90
                        val mixed = !sparse && runCatching {
                            val resources=document.getPage(pageNo-1).resources
                            resources.xObjectNames.any { resources.isImageXObject(it) }
                        }.getOrDefault(false)
                        method("PDF 文字层")
                        if(mixed) method("图文混排 · 请复核")
                        if (sparse || forceOcr==pageNo) {
                            renderer.openPage(pageNo - 1).use { page ->
                                val width = 1400
                                val height = (width * page.height.toDouble() / page.width).toInt().coerceIn(1, 8000)
                                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                try {
                                    bitmap.eraseColor(android.graphics.Color.WHITE)
                                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val recognized = ocrBitmap(bitmap)
                                    val existing = text.lines().map { it.filterNot(Char::isWhitespace) }
                                    val additions = recognized.lines().filter { line ->
                                        val key = line.filterNot(Char::isWhitespace)
                                        key.isNotEmpty() && existing.none { key in it }
                                    }
                                    text = (listOf(text)+additions).joinToString("\n").trim()
                                    method(if(recognized.isBlank()) "文字稀少 · 需复核" else "文字层 + OCR · 请复核")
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

    private fun csv(file: File) = buildList { streamText(file,"csv",{false}) { i,t -> add(i to t) } }

    internal fun streamText(file: File,kind: String,cancelled: ()->Boolean, emit:(Int,String)->Unit) {
        val probe = file.inputStream().use { input -> ByteArray(8192).let { it.copyOf(input.read(it).coerceAtLeast(0)) } }
        val encoding = when {
            probe.take(2)==listOf((-1).toByte(),(-2).toByte()) || probe.take(2)==listOf((-2).toByte(),(-1).toByte()) -> Charsets.UTF_16
            '\uFFFD' in String(probe,Charsets.UTF_8).dropLast(1) -> charset("GB18030")
            else -> Charsets.UTF_8
        }
        val table = kind=="csv"
        val delimiter = if(file.extension.lowercase()=="tsv") '\t' else ','
        file.bufferedReader(encoding).use { reader ->
            var header=""
            var page=0
            var row=0
            var quoted=false
            val line=StringBuilder()
            val body=StringBuilder()
            fun flush() {
                if (body.isNotBlank()) {
                    val prefix = if(table) "【表格】$header\n" else ""
                    emit(++page,prefix+body.toString().trimEnd())
                }
                body.clear()
            }
            fun addRow() {
                val t=line.toString().removePrefix("\uFEFF")
                line.clear()
                if (table) {
                    row++
                    if(row==1) { header=t; return }
                    if(body.length+header.length+t.length>400) flush()
                    body.append("行$row\t").append(t).append('\n')
                } else {
                    // Headings are boundaries, never substitutes for the actual source.
                    if(file.extension.lowercase() in setOf("md","markdown") && t.startsWith("#") &&
                        body.length > 600) flush()
                    if(body.length+t.length>1800) flush()
                    body.append(t).append('\n')
                }
            }
            while (true) {
                if(cancelled()) throw kotlinx.coroutines.CancellationException()
                val ch=reader.read()
                if(ch==-1) break
                val c=ch.toChar()
                if(c=='\r') {
                    reader.mark(1)
                    if(reader.read()!='\n'.code) reader.reset()
                    if(!quoted) addRow() else line.append('\n')
                    continue
                }
                if(table && c=='"') quoted=!quoted
                if(c=='\n' && !quoted) addRow() else {
                    line.append(c)
                    if(!table && line.length>=1800 && !c.isHighSurrogate()) addRow()
                    require(line.length<=120000) { "单行过长，无法可靠处理 $delimiter 分隔的记录" }
                }
            }
            require(!quoted) { "CSV 引号未闭合" }
            if(line.isNotEmpty()) addRow()
            if(table && row==1) emit(1,header)
            else flush()
        }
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
            val slides = DocumentFormats.slides(zip)
            val out = ArrayList<Pair<Int, String>>()
            slides.forEachIndexed { i, e ->
                val xml = BoundedZip.read(zip, e).toString(Charsets.UTF_8)
                val t = stripXml(xml)
                out.add((i + 1) to t)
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
