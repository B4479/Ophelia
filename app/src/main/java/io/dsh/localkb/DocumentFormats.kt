package io.dsh.localkb

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.net.URLDecoder
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/** OOXML/EPUB 的结构化读取；保留表格坐标和书脊顺序。 */
object DocumentFormats {
    private const val XML_LIMIT = 16 * 1024 * 1024

    private fun xml(zip: ZipFile, path: String): Element {
        val entry = requireNotNull(zip.getEntry(path)) { "文档缺少文件：$path" }
        require(entry.size in 0..XML_LIMIT.toLong()) { "XML 过大：$path" }
        val bytes = BoundedZip.read(zip, entry)
        require(bytes.size <= XML_LIMIT)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
        }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        return builder.parse(bytes.inputStream()).documentElement
    }

    private fun Element.nodes(name: String): List<Element> {
        val list = getElementsByTagNameNS("*", name)
        return (0 until list.length).map { list.item(it) as Element }
    }

    fun resolve(baseFile: String, href: String): String {
        val decoded = URLDecoder.decode(href.substringBefore('#').substringBefore('?').replace("+", "%2B"), "UTF-8")
            .replace('\\', '/')
        require(!decoded.contains(':')) { "不支持外部文档引用" }
        val parts = ArrayDeque<String>()
        val combined = if (decoded.startsWith('/')) decoded else baseFile.substringBeforeLast('/', "").let {
            if (it.isEmpty()) decoded else "$it/$decoded"
        }
        for (part in combined.split('/')) when (part) {
            "", "." -> Unit
            ".." -> { require(parts.isNotEmpty()) { "文档路径超出根目录" }; parts.removeLast() }
            else -> parts.addLast(part)
        }
        return parts.joinToString("/")
    }

    fun slides(zip: ZipFile): List<java.util.zip.ZipEntry> {
        val root = "ppt/presentation.xml"
        val rels = xml(zip,"ppt/_rels/presentation.xml.rels").nodes("Relationship")
            .filter { it.getAttribute("TargetMode")!="External" }
            .associate { it.getAttribute("Id") to it.getAttribute("Target") }
        return xml(zip,root).nodes("sldId").map {
            val id=it.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships","id")
                .ifBlank { it.getAttribute("r:id") }
            requireNotNull(zip.getEntry(resolve(root,requireNotNull(rels[id])))) { "幻灯片关系缺失" }
        }
    }

    fun xlsx(file: File): List<Pair<Int, String>> = ZipFile(file).use { zip ->
        val shared = if (zip.getEntry("xl/sharedStrings.xml") != null)
            xml(zip, "xl/sharedStrings.xml").nodes("si").map { si -> si.nodes("t").joinToString("") { it.textContent } }
            else emptyList()
        val workbook = xml(zip, "xl/workbook.xml")
        val styles = if(zip.getEntry("xl/styles.xml")==null) emptyList() else
            xml(zip,"xl/styles.xml").nodes("cellXfs").firstOrNull()?.nodes("xf").orEmpty().map {
                it.getAttribute("numFmtId").toIntOrNull()
            }
        val epoch = if(workbook.nodes("workbookPr").firstOrNull()?.getAttribute("date1904") in listOf("1","true"))
            java.time.LocalDate.of(1904,1,1) else java.time.LocalDate.of(1899,12,30)
        val relations = xml(zip, "xl/_rels/workbook.xml.rels").nodes("Relationship")
            .filter { it.getAttribute("TargetMode") != "External" }
            .associate { it.getAttribute("Id") to resolve("xl/workbook.xml", it.getAttribute("Target")) }
        val out = ArrayList<Pair<Int, String>>()
        for (sheet in workbook.nodes("sheet")) {
            val id = sheet.getAttributeNS("http://schemas.openxmlformats.org/officeDocument/2006/relationships", "id")
                .ifBlank { sheet.getAttribute("r:id") }
            val path = requireNotNull(relations[id]) { "找不到工作表：" + sheet.getAttribute("name") }
            val name = sheet.getAttribute("name")
            val rows = xml(zip, path).nodes("row").map { row ->
                row.nodes("c").mapNotNull { cell ->
                    val raw = cell.nodes("v").firstOrNull()?.textContent.orEmpty()
                    val value = when (cell.getAttribute("t")) {
                        "s" -> shared.getOrNull(raw.toIntOrNull() ?: -1) ?: error("共享字符串索引无效：$raw")
                        "inlineStr" -> cell.nodes("t").joinToString("") { it.textContent }
                        "b" -> if (raw == "1") "TRUE" else "FALSE"
                        else -> when(styles.getOrNull(cell.getAttribute("s").toIntOrNull() ?: -1)) {
                            9,10 -> raw.toBigDecimalOrNull()?.movePointRight(2)?.stripTrailingZeros()?.toPlainString()?.plus("%") ?: raw
                            14,15,16,17,22 -> raw.toDoubleOrNull()?.let { "${epoch.plusDays(it.toLong())}（日期值 $raw）" } ?: raw
                            else -> raw
                        }
                    }
                    val formula = cell.nodes("f").firstOrNull()?.textContent
                    val shown = if (formula != null) "$value（公式缓存；=$formula）" else value
                    if (shown.isBlank()) null else cell.getAttribute("r") + "=" + shown
                }.joinToString("\t")
            }.filter { it.isNotBlank() }
            val heading = "【工作表：$name】\n列名候选 "+rows.firstOrNull().orEmpty()+"\n"
            var chunk = StringBuilder(heading)
            for (row in rows) {
                if (chunk.length + row.length > 440 && chunk.length > heading.length) {
                    out.add((out.size + 1) to chunk.toString())
                    chunk = StringBuilder(heading)
                }
                chunk.append(row).append('\n')
            }
            if (chunk.length > heading.length) out.add((out.size + 1) to chunk.toString())
        }
        out
    }

    fun epub(file: File): List<Pair<Int, String>> = ZipFile(file).use { zip ->
        val container = xml(zip, "META-INF/container.xml")
        val opfPath = container.nodes("rootfile").firstOrNull()?.getAttribute("full-path")
            ?.takeIf { it.isNotBlank() } ?: error("EPUB 缺少 OPF")
        val opf = xml(zip, opfPath)
        val manifest = opf.nodes("item").associateBy { it.getAttribute("id") }
        val order = opf.nodes("itemref").map { it.getAttribute("idref") }
        require(order.isNotEmpty()) { "EPUB 缺少章节顺序" }
        order.mapIndexed { index, id ->
            val item = requireNotNull(manifest[id]) { "EPUB 缺少章节定义：$id" }
            val path = resolve(opfPath, item.getAttribute("href"))
            val chapter = xml(zip, path)
            fun text(node: Node): String {
                if (node.nodeType == Node.TEXT_NODE || node.nodeType == Node.CDATA_SECTION_NODE) return node.nodeValue.orEmpty()
                val tag = node.localName?.lowercase()
                if (tag in setOf("script", "style", "head")) return ""
                val children = node.childNodes
                val body = (0 until children.length).joinToString("") { text(children.item(it)) }
                return if (tag in setOf("p", "div", "br", "li", "h1", "h2", "h3", "section")) "\n$body\n" else body
            }
            (index + 1) to text(chapter).replace(Regex("[ \\t]+"), " ").replace(Regex("\\n{3,}"), "\n\n").trim()
        }
    }
}
