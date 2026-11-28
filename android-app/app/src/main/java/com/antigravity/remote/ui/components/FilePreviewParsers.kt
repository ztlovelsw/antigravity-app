package com.antigravity.remote.ui.components

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Xml
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.antigravity.remote.data.FileEntry
import kotlinx.serialization.json.Json
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipFile

data class FileVisualMeta(
    val icon: ImageVector,
    val accentColor: Color,
    val label: String,
    val resolvedCategory: String,
    val extension: String,
)

fun inferFileCategory(name: String, serverCategory: String = "", mimeType: String = ""): String {
    if (serverCategory.isNotBlank()) return serverCategory.lowercase()
    val lower = name.lowercase()
    val ext = lower.substringAfterLast('.', "")
    if (lower.endsWith(".tar.gz") || lower.endsWith(".tar.bz2") || lower.endsWith(".tar.xz")) return "archive"
    return when (ext) {
        "png", "jpg", "jpeg", "jpe", "webp", "gif", "bmp", "ico", "heic", "heif", "avif", "tif", "tiff" -> "image"
        "svg" -> "svg"
        "html", "htm", "xhtml" -> "html"
        "pdf" -> "pdf"
        "md", "markdown", "mdx", "mkd" -> "markdown"
        "json", "jsonl", "ndjson", "jsonc", "json5", "geojson", "har", "ipynb" -> "json"
        "csv", "tsv" -> "csv"
        "mp3", "wav", "ogg", "oga", "opus", "m4a", "aac", "flac", "amr", "wma", "mid", "midi", "weba" -> "audio"
        "mp4", "m4v", "webm", "mkv", "mov", "avi", "3gp", "3g2", "wmv", "flv" -> "video"
        "docx", "xlsx", "pptx", "doc", "xls", "ppt", "odt", "ods", "odp", "epub", "rtf" -> "office"
        "zip", "jar", "apk", "aab", "aar", "war", "ear", "whl", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "zst" -> "archive"
        "db", "sqlite", "sqlite3", "db3" -> "database"
        "kt", "kts", "java", "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "c", "h", "cpp", "hpp",
        "cs", "go", "rs", "swift", "dart", "rb", "php", "scala", "groovy", "gradle", "lua", "sh",
        "bash", "zsh", "ps1", "bat", "cmd", "sql", "graphql", "proto", "css", "scss", "less",
        "xml", "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env", "vue", "svelte",
        "diff", "patch", "cmake", "dockerfile", "tf", "hcl", "sol", "zig" -> "code"
        "txt", "log", "out", "err", "srt", "vtt", "lrc", "pem", "crt", "pub", "ics", "vcf" -> "text"
        else -> {
            val baseMime = mimeType.substringBefore(';').trim().lowercase()
            when {
                baseMime.startsWith("image/svg") -> "svg"
                baseMime.startsWith("image/") -> "image"
                baseMime == "application/pdf" -> "pdf"
                baseMime.startsWith("audio/") -> "audio"
                baseMime.startsWith("video/") -> "video"
                baseMime.startsWith("text/html") -> "html"
                baseMime.startsWith("text/markdown") -> "markdown"
                baseMime.startsWith("text/csv") -> "csv"
                baseMime.contains("json") -> "json"
                baseMime.startsWith("text/") -> "text"
                lower in setOf("makefile", "dockerfile", "gradlew", "license", "readme", ".gitignore", ".env") -> "code"
                else -> "binary"
            }
        }
    }
}

fun resolveFileVisualMeta(entry: FileEntry): FileVisualMeta {
    val ext = entry.extension.removePrefix(".").ifBlank {
        entry.name.substringAfterLast('.', "").takeIf { entry.name.contains('.') }.orEmpty()
    }.lowercase()
    val category = inferFileCategory(entry.name, entry.category, entry.mimeType)
    return when (category) {
        "image" -> FileVisualMeta(Icons.Rounded.Image, Color(0xFF0F9D58), ext.uppercase().ifBlank { "图片" }, category, ext)
        "svg" -> FileVisualMeta(Icons.Rounded.Draw, Color(0xFF00897B), "SVG 矢量", category, ext)
        "pdf" -> FileVisualMeta(Icons.Rounded.PictureAsPdf, Color(0xFFD93025), "PDF 文档", category, ext)
        "audio" -> FileVisualMeta(Icons.Rounded.AudioFile, Color(0xFF8E24AA), ext.uppercase().ifBlank { "音频" }, category, ext)
        "video" -> FileVisualMeta(Icons.Rounded.VideoFile, Color(0xFFE65100), ext.uppercase().ifBlank { "视频" }, category, ext)
        "markdown" -> FileVisualMeta(Icons.Rounded.Article, Color(0xFF1A73E8), "Markdown", category, ext)
        "html" -> FileVisualMeta(Icons.Rounded.Language, Color(0xFFE37400), "HTML 网页", category, ext)
        "json" -> FileVisualMeta(Icons.Rounded.DataObject, Color(0xFFF9AB00), ext.uppercase().ifBlank { "JSON" }, category, ext)
        "csv" -> FileVisualMeta(Icons.Rounded.TableChart, Color(0xFF1E8E3E), ext.uppercase().ifBlank { "表格" }, category, ext)
        "office" -> {
            val (icon, color, label) = when (ext) {
                "xlsx", "xls", "ods" -> Triple(Icons.Rounded.GridOn, Color(0xFF188038), "电子表格")
                "pptx", "ppt", "odp" -> Triple(Icons.Rounded.Slideshow, Color(0xFFD93025), "演示文稿")
                "epub" -> Triple(Icons.Rounded.MenuBook, Color(0xFF5E35B1), "电子书")
                else -> Triple(Icons.Rounded.Description, Color(0xFF1A73E8), "办公文档")
            }
            FileVisualMeta(icon, color, label, category, ext)
        }
        "archive" -> FileVisualMeta(
            icon = if (ext == "apk" || ext == "aab") Icons.Rounded.Android else Icons.Rounded.FolderZip,
            accentColor = if (ext == "apk" || ext == "aab") Color(0xFF34A853) else Color(0xFF8D6E63),
            label = if (ext == "apk") "APK 安装包" else ext.uppercase().ifBlank { "压缩包" },
            resolvedCategory = category,
            extension = ext,
        )
        "database" -> FileVisualMeta(Icons.Rounded.Storage, Color(0xFF00838F), "SQLite 数据库", category, ext)
        "code" -> FileVisualMeta(Icons.Rounded.Code, Color(0xFF4285F4), ext.uppercase().ifBlank { "源码" }, category, ext)
        "text" -> FileVisualMeta(Icons.Rounded.TextSnippet, Color(0xFF5F6368), ext.uppercase().ifBlank { "文本" }, category, ext)
        else -> FileVisualMeta(Icons.Rounded.InsertDriveFile, Color(0xFF757575), ext.uppercase().ifBlank { "文件" }, category, ext)
    }
}

fun formatReadableFileSize(bytes: Long): String = when {
    bytes < 0L -> "未知大小"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format("%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
    else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}

// ---------- JSON Pretty Printer ----------

private val prettyJsonEngine = Json {
    prettyPrint = true
    isLenient = true
    ignoreUnknownKeys = true
}

fun formatJsonForPreview(raw: String, ext: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return raw
    if (ext == "jsonl" || ext == "ndjson") {
        return trimmed.lineSequence()
            .take(200)
            .mapIndexed { idx, line ->
                val clean = line.trim()
                if (clean.isEmpty()) ""
                else runCatching {
                    val elem = prettyJsonEngine.parseToJsonElement(clean)
                    "// #${idx + 1}\n${prettyJsonEngine.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), elem)}"
                }.getOrDefault(clean)
            }
            .joinToString("\n\n")
    }
    return runCatching {
        val elem = prettyJsonEngine.parseToJsonElement(trimmed)
        prettyJsonEngine.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), elem)
    }.getOrDefault(raw)
}

// ---------- CSV / TSV Table Parser ----------

data class ParsedTableData(
    val headers: List<String>,
    val rows: List<List<String>>,
    val totalRowCount: Int,
    val truncatedRows: Boolean,
)

fun parseDelimitedTable(text: String, delimiter: Char = ',', maxRows: Int = 400): ParsedTableData {
    val allRows = mutableListOf<List<String>>()
    val currentRow = mutableListOf<String>()
    val cell = StringBuilder()
    var inQuotes = false
    var i = 0
    val len = text.length

    while (i < len) {
        val ch = text[i]
        if (inQuotes) {
            if (ch == '"') {
                if (i + 1 < len && text[i + 1] == '"') {
                    cell.append('"')
                    i += 2
                    continue
                } else {
                    inQuotes = false
                }
            } else {
                cell.append(ch)
            }
        } else {
            when (ch) {
                '"' -> inQuotes = true
                delimiter -> {
                    currentRow.add(cell.toString())
                    cell.clear()
                }
                '\r' -> {
                    if (i + 1 < len && text[i + 1] == '\n') i++
                    currentRow.add(cell.toString())
                    cell.clear()
                    if (currentRow.any { it.isNotEmpty() }) {
                        allRows.add(currentRow.toList())
                    }
                    currentRow.clear()
                }
                '\n' -> {
                    currentRow.add(cell.toString())
                    cell.clear()
                    if (currentRow.any { it.isNotEmpty() }) {
                        allRows.add(currentRow.toList())
                    }
                    currentRow.clear()
                }
                else -> cell.append(ch)
            }
        }
        i++
    }
    if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
        currentRow.add(cell.toString())
        if (currentRow.any { it.isNotEmpty() }) {
            allRows.add(currentRow.toList())
        }
    }

    if (allRows.isEmpty()) {
        return ParsedTableData(emptyList(), emptyList(), 0, false)
    }
    val headers = allRows.first()
    val dataRows = allRows.drop(1)
    val colCount = maxOf(headers.size, dataRows.take(maxRows).maxOfOrNull { it.size } ?: 0)
    val normalizedHeaders = (0 until colCount).map { idx -> headers.getOrNull(idx)?.ifBlank { "列 ${idx + 1}" } ?: "列 ${idx + 1}" }
    val normalizedRows = dataRows.take(maxRows).map { row ->
        (0 until colCount).map { idx -> row.getOrNull(idx).orEmpty() }
    }
    return ParsedTableData(
        headers = normalizedHeaders,
        rows = normalizedRows,
        totalRowCount = dataRows.size,
        truncatedRows = dataRows.size > maxRows,
    )
}

// ---------- Fast Line-by-Line Syntax Highlighter ----------

private val CODE_KEYWORDS = setOf(
    "fun", "val", "var", "class", "object", "interface", "data", "sealed", "enum", "override",
    "private", "public", "protected", "internal", "suspend", "inline", "companion", "init",
    "return", "if", "else", "when", "for", "while", "do", "try", "catch", "finally", "throw",
    "import", "package", "from", "as", "export", "default", "const", "let", "function", "async",
    "await", "type", "extends", "implements", "new", "this", "super", "true", "false", "null",
    "undefined", "void", "static", "final", "abstract", "def", "lambda", "with", "yield", "pass",
    "break", "continue", "elif", "None", "True", "False", "struct", "fn", "pub", "mut", "impl",
    "trait", "match", "use", "mod", "select", "where", "insert", "update", "delete", "create",
    "table", "join", "group", "order", "by", "limit", "and", "or", "not", "in", "is",
)

fun highlightCodeLine(
    line: String,
    extension: String,
    darkTheme: Boolean,
    searchQuery: String = "",
    baseColor: Color,
): AnnotatedString {
    val kwColor = if (darkTheme) Color(0xFFC586C0) else Color(0xFF7B1FA2)
    val strColor = if (darkTheme) Color(0xFFCE9178) else Color(0xFF0D8043)
    val commentColor = if (darkTheme) Color(0xFF6A9955) else Color(0xFF6A737D)
    val numColor = if (darkTheme) Color(0xFFB5CEA8) else Color(0xFF005CC5)
    val tagColor = if (darkTheme) Color(0xFF569CD6) else Color(0xFF1A73E8)
    val keyColor = if (darkTheme) Color(0xFF9CDCFE) else Color(0xFF0B57D0)
    val highlightBg = if (darkTheme) Color(0xFF614A19) else Color(0xFFFFE082)

    val trimmed = line.trimStart()
    val isHashCommentLang = extension in setOf("py", "sh", "bash", "zsh", "yaml", "yml", "toml", "rb", "r", "pl", "conf", "ini", "properties", "env", "dockerfile")

    // Guard against O(N^2) allocations / UI thread stalls on huge minified single-line files
    if (line.length > 4_000) {
        if (searchQuery.isBlank()) return AnnotatedString(line)
        val lowerLine = line.lowercase()
        val lowerQuery = searchQuery.lowercase()
        if (!lowerLine.contains(lowerQuery)) return AnnotatedString(line)
        return buildAnnotatedString {
            withStyle(SpanStyle(color = baseColor)) { append(line) }
            var startIdx = 0
            while (true) {
                val found = lowerLine.indexOf(lowerQuery, startIdx)
                if (found < 0) break
                addStyle(SpanStyle(background = highlightBg, fontWeight = FontWeight.Bold), found, found + lowerQuery.length)
                startIdx = found + lowerQuery.length
            }
        }
    }

    val base = buildAnnotatedString {
        if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*") ||
            (isHashCommentLang && trimmed.startsWith("#")) ||
            (extension == "sql" && trimmed.startsWith("--"))
        ) {
            withStyle(SpanStyle(color = commentColor)) { append(line) }
            return@buildAnnotatedString
        }

        var i = 0
        val n = line.length
        while (i < n) {
            val c = line[i]
            when {
                // Inline // comment
                c == '/' && i + 1 < n && line[i + 1] == '/' -> {
                    withStyle(SpanStyle(color = commentColor)) { append(line.substring(i)) }
                    break
                }
                // Strings
                c == '"' || c == '\'' || c == '`' -> {
                    val quote = c
                    var j = i + 1
                    while (j < n) {
                        if (line[j] == '\\' && j + 1 < n) {
                            j += 2
                            continue
                        }
                        if (line[j] == quote) {
                            j++
                            break
                        }
                        j++
                    }
                    val token = line.substring(i, j)
                    var lookahead = j
                    while (lookahead < n && (line[lookahead] == ' ' || line[lookahead] == '\t')) {
                        lookahead++
                    }
                    val isJsonKey = quote == '"' && lookahead < n && line[lookahead] == ':'
                    withStyle(SpanStyle(color = if (isJsonKey) keyColor else strColor)) {
                        append(token)
                    }
                    i = j
                }
                // Annotations / decorators
                c == '@' && i + 1 < n && line[i + 1].isLetter() -> {
                    var j = i + 1
                    while (j < n && (line[j].isLetterOrDigit() || line[j] == '_')) j++
                    withStyle(SpanStyle(color = tagColor)) { append(line.substring(i, j)) }
                    i = j
                }
                // Numbers
                c.isDigit() && (i == 0 || !line[i - 1].isLetterOrDigit()) -> {
                    var j = i + 1
                    while (j < n && (line[j].isLetterOrDigit() || line[j] == '.' || line[j] == '_')) j++
                    withStyle(SpanStyle(color = numColor)) { append(line.substring(i, j)) }
                    i = j
                }
                // Identifiers / keywords
                c.isLetter() || c == '_' -> {
                    var j = i + 1
                    while (j < n && (line[j].isLetterOrDigit() || line[j] == '_')) j++
                    val word = line.substring(i, j)
                    if (word in CODE_KEYWORDS) {
                        withStyle(SpanStyle(color = kwColor, fontWeight = FontWeight.Medium)) { append(word) }
                    } else if (word.first().isUpperCase() && word.any { it.isLowerCase() }) {
                        withStyle(SpanStyle(color = tagColor)) { append(word) }
                    } else {
                        withStyle(SpanStyle(color = baseColor)) { append(word) }
                    }
                    i = j
                }
                else -> {
                    withStyle(SpanStyle(color = baseColor)) { append(c) }
                    i++
                }
            }
        }
    }

    if (searchQuery.isBlank()) return base
    val lowerLine = line.lowercase()
    val lowerQuery = searchQuery.lowercase()
    if (!lowerLine.contains(lowerQuery)) return base

    return buildAnnotatedString {
        append(base)
        var startIdx = 0
        while (true) {
            val found = lowerLine.indexOf(lowerQuery, startIdx)
            if (found < 0) break
            addStyle(SpanStyle(background = highlightBg, fontWeight = FontWeight.Bold), found, found + lowerQuery.length)
            startIdx = found + lowerQuery.length
        }
    }
}

// ---------- Office Document Parsers (DOCX, XLSX, PPTX, ODT, ODS, ODP, EPUB, RTF) ----------

sealed class OfficeDocBlock {
    data class Heading(val text: String) : OfficeDocBlock()
    data class Paragraph(val text: String) : OfficeDocBlock()
    data class Table(val rows: List<List<String>>) : OfficeDocBlock()
}

data class OfficeSheet(
    val name: String,
    val rows: List<List<String>>,
)

data class OfficeSlide(
    val index: Int,
    val title: String,
    val bodyLines: List<String>,
)

sealed class OfficePreviewData {
    data class Document(val blocks: List<OfficeDocBlock>) : OfficePreviewData()
    data class Spreadsheet(val sheets: List<OfficeSheet>) : OfficePreviewData()
    data class Presentation(val slides: List<OfficeSlide>) : OfficePreviewData()
    data class Unsupported(val reason: String) : OfficePreviewData()
}

fun parseOfficeDocument(file: File, extension: String): OfficePreviewData {
    return runCatching {
        when (extension.lowercase()) {
            "docx" -> parseDocx(file)
            "xlsx" -> parseXlsx(file)
            "pptx" -> parsePptx(file)
            "odt" -> parseOdt(file)
            "ods" -> parseOds(file)
            "odp" -> parseOdp(file)
            "epub" -> parseEpub(file)
            "rtf" -> parseRtf(file)
            "doc", "xls", "ppt" -> OfficePreviewData.Unsupported(
                "旧版二进制 Office 格式 (.${extension.lowercase()}) 需使用本机办公应用查看，点击下方按钮即可直接打开或下载。",
            )
            else -> OfficePreviewData.Unsupported("暂不支持内置解析 .${extension.lowercase()}，可使用本机应用打开。")
        }
    }.getOrElse { err ->
        OfficePreviewData.Unsupported("文档解析失败：${err.message ?: "文件可能已加密或损坏"}")
    }
}

private const val MAX_OFFICE_XML_BYTES = 8L * 1024L * 1024L
private const val MAX_EPUB_CHAPTER_BYTES = 512 * 1024
private const val MAX_EPUB_TOTAL_BYTES = 4 * 1024 * 1024
private const val MAX_RTF_BYTES = 1024 * 1024

private class BoundedInputStream(
    delegate: InputStream,
    private val maxBytes: Long,
) : FilterInputStream(delegate) {
    private var bytesRead = 0L

    override fun read(): Int {
        if (bytesRead >= maxBytes) {
            throw IOException("文档内容超出安全解析大小上限")
        }
        val b = super.read()
        if (b != -1) bytesRead++
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len <= 0) return 0
        val remaining = maxBytes - bytesRead
        if (remaining <= 0L) {
            throw IOException("文档内容超出安全解析大小上限")
        }
        val toRead = minOf(len.toLong(), remaining).toInt()
        val count = super.read(b, off, toRead)
        if (count > 0) bytesRead += count
        return count
    }
}

private fun readStreamLimitedBytes(input: InputStream, maxBytes: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    while (total < maxBytes) {
        val toRead = minOf(buf.size, maxBytes - total)
        val r = input.read(buf, 0, toRead)
        if (r <= 0) break
        out.write(buf, 0, r)
        total += r
    }
    return out.toByteArray()
}

private fun parseDocx(file: File): OfficePreviewData {
    val blocks = mutableListOf<OfficeDocBlock>()
    ZipFile(file).use { zip ->
        val entry = zip.getEntry("word/document.xml")
            ?: return OfficePreviewData.Unsupported("未找到 Word 正文内容 (word/document.xml)")
        BoundedInputStream(zip.getInputStream(entry), MAX_OFFICE_XML_BYTES).use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, "UTF-8")

            var inTable = false
            val currentTable = mutableListOf<List<String>>()
            val currentRow = mutableListOf<String>()
            val cellBuf = StringBuilder()
            val paraBuf = StringBuilder()
            var isHeading = false

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name?.substringAfter(':')
                when (event) {
                    XmlPullParser.START_TAG -> when (tag) {
                        "tbl" -> {
                            inTable = true
                            currentTable.clear()
                        }
                        "tr" -> if (inTable) currentRow.clear()
                        "tc" -> if (inTable) cellBuf.clear()
                        "p" -> {
                            if (!inTable) {
                                paraBuf.clear()
                                isHeading = false
                            }
                        }
                        "pStyle" -> {
                            val styleVal = (0 until parser.attributeCount)
                                .firstOrNull { parser.getAttributeName(it).endsWith("val") }
                                ?.let { parser.getAttributeValue(it) }
                                .orEmpty()
                            if (styleVal.contains("Heading", ignoreCase = true) ||
                                styleVal.contains("Title", ignoreCase = true) ||
                                styleVal.startsWith("1") || styleVal.startsWith("2")
                            ) {
                                isHeading = true
                            }
                        }
                        "t" -> {
                            val txt = parser.nextText()
                            if (inTable) cellBuf.append(txt) else paraBuf.append(txt)
                        }
                        "tab" -> if (inTable) cellBuf.append('\t') else paraBuf.append("    ")
                        "br" -> if (inTable) cellBuf.append('\n') else paraBuf.append('\n')
                    }
                    XmlPullParser.END_TAG -> when (tag) {
                        "p" -> {
                            if (inTable) {
                                if (cellBuf.isNotEmpty() && !cellBuf.endsWith("\n")) cellBuf.append('\n')
                            } else {
                                val text = paraBuf.toString().trim()
                                if (text.isNotEmpty()) {
                                    blocks.add(if (isHeading) OfficeDocBlock.Heading(text) else OfficeDocBlock.Paragraph(text))
                                }
                            }
                        }
                        "tc" -> if (inTable) {
                            currentRow.add(cellBuf.toString().trim())
                        }
                        "tr" -> if (inTable && currentRow.isNotEmpty()) {
                            currentTable.add(currentRow.toList())
                        }
                        "tbl" -> {
                            if (currentTable.isNotEmpty()) {
                                blocks.add(OfficeDocBlock.Table(currentTable.toList()))
                            }
                            inTable = false
                        }
                    }
                }
                event = parser.next()
            }
        }
    }
    if (blocks.isEmpty()) {
        return OfficePreviewData.Unsupported("该 Word 文档中没有可提取的文本内容（可能全为图片或批注）。")
    }
    return OfficePreviewData.Document(blocks)
}

private fun parseXlsx(file: File): OfficePreviewData {
    val sheets = mutableListOf<OfficeSheet>()
    ZipFile(file).use { zip ->
        // 1. Read shared strings
        val sharedStrings = mutableListOf<String>()
        zip.getEntry("xl/sharedStrings.xml")?.let { ssEntry ->
            BoundedInputStream(zip.getInputStream(ssEntry), MAX_OFFICE_XML_BYTES).use { input ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, "UTF-8")
                var inSi = false
                val buf = StringBuilder()
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    val tag = parser.name?.substringAfter(':')
                    when (ev) {
                        XmlPullParser.START_TAG -> when (tag) {
                            "si" -> {
                                inSi = true
                                buf.clear()
                            }
                            "t" -> if (inSi) buf.append(parser.nextText())
                        }
                        XmlPullParser.END_TAG -> if (tag == "si" && inSi) {
                            sharedStrings.add(buf.toString())
                            inSi = false
                        }
                    }
                    ev = parser.next()
                }
            }
        }

        // 2. Map sheet names via workbook.xml + workbook.xml.rels
        val relIdToTarget = mutableMapOf<String, String>()
        zip.getEntry("xl/_rels/workbook.xml.rels")?.let { relEntry ->
            BoundedInputStream(zip.getInputStream(relEntry), MAX_OFFICE_XML_BYTES).use { input ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, "UTF-8")
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && parser.name?.substringAfter(':') == "Relationship") {
                        val id = parser.getAttributeValue(null, "Id").orEmpty()
                        val target = parser.getAttributeValue(null, "Target").orEmpty()
                        if (id.isNotBlank() && target.isNotBlank()) {
                            val normalized = if (target.startsWith("/")) target.removePrefix("/") else "xl/${target.removePrefix("./")}"
                            relIdToTarget[id] = normalized
                        }
                    }
                    ev = parser.next()
                }
            }
        }

        val sheetTargets = mutableListOf<Pair<String, String>>()
        zip.getEntry("xl/workbook.xml")?.let { wbEntry ->
            BoundedInputStream(zip.getInputStream(wbEntry), MAX_OFFICE_XML_BYTES).use { input ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, "UTF-8")
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG && parser.name?.substringAfter(':') == "sheet") {
                        val name = parser.getAttributeValue(null, "name").orEmpty().ifBlank { "Sheet ${sheetTargets.size + 1}" }
                        val relId = (0 until parser.attributeCount)
                            .firstOrNull { parser.getAttributeName(it).endsWith(":id") || parser.getAttributeName(it) == "r:id" }
                            ?.let { parser.getAttributeValue(it) }
                        val target = relId?.let { relIdToTarget[it] } ?: "xl/worksheets/sheet${sheetTargets.size + 1}.xml"
                        sheetTargets.add(name to target)
                    }
                    ev = parser.next()
                }
            }
        }

        if (sheetTargets.isEmpty()) {
            val fallbackEntries = zip.entries().asSequence()
                .filter { it.name.startsWith("xl/worksheets/sheet") && it.name.endsWith(".xml") }
                .sortedBy { it.name }
                .toList()
            fallbackEntries.forEachIndexed { idx, e ->
                sheetTargets.add("Sheet ${idx + 1}" to e.name)
            }
        }

        // 3. Parse each sheet (up to 300 rows per sheet for fast mobile preview)
        for ((sheetName, entryName) in sheetTargets.take(12)) {
            val sheetEntry = zip.getEntry(entryName) ?: continue
            val rows = mutableListOf<List<String>>()
            BoundedInputStream(zip.getInputStream(sheetEntry), MAX_OFFICE_XML_BYTES).use { input ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, "UTF-8")

                var currentRow = mutableMapOf<Int, String>()
                var currentColIdx = 0
                var currentCellType = ""
                val cellValBuf = StringBuilder()

                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT && rows.size < 300) {
                    val tag = parser.name?.substringAfter(':')
                    when (ev) {
                        XmlPullParser.START_TAG -> when (tag) {
                            "row" -> {
                                currentRow = mutableMapOf()
                                currentColIdx = 0
                            }
                            "c" -> {
                                val ref = parser.getAttributeValue(null, "r").orEmpty()
                                currentColIdx = parseExcelColumnIndex(ref).takeIf { it >= 0 } ?: currentColIdx
                                currentCellType = parser.getAttributeValue(null, "t").orEmpty()
                                cellValBuf.clear()
                            }
                            "v", "t" -> cellValBuf.append(parser.nextText())
                        }
                        XmlPullParser.END_TAG -> when (tag) {
                            "c" -> {
                                val raw = cellValBuf.toString()
                                val resolved = when (currentCellType) {
                                    "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: raw
                                    "b" -> if (raw == "1") "TRUE" else "FALSE"
                                    else -> raw
                                }
                                if (resolved.isNotEmpty()) {
                                    currentRow[currentColIdx] = resolved
                                }
                                currentColIdx++
                            }
                            "row" -> {
                                if (currentRow.isNotEmpty()) {
                                    val maxCol = (currentRow.keys.maxOrNull() ?: 0).coerceAtMost(40)
                                    val rowList = (0..maxCol).map { currentRow[it].orEmpty() }
                                    rows.add(rowList)
                                }
                            }
                        }
                    }
                    ev = parser.next()
                }
            }
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            val padded = rows.map { row -> (0 until maxCols).map { row.getOrNull(it).orEmpty() } }
            sheets.add(OfficeSheet(sheetName, padded))
        }
    }
    if (sheets.isEmpty()) {
        return OfficePreviewData.Unsupported("未找到可解析的 Excel 工作表。")
    }
    return OfficePreviewData.Spreadsheet(sheets)
}

private fun parseExcelColumnIndex(cellRef: String): Int {
    if (cellRef.isBlank()) return -1
    var col = 0
    var hasLetters = false
    for (ch in cellRef) {
        if (ch in 'A'..'Z') {
            hasLetters = true
            col = col * 26 + (ch - 'A' + 1)
        } else if (ch in 'a'..'z') {
            hasLetters = true
            col = col * 26 + (ch - 'a' + 1)
        } else {
            break
        }
    }
    return if (hasLetters) col - 1 else -1
}

private fun parsePptx(file: File): OfficePreviewData {
    val slides = mutableListOf<OfficeSlide>()
    ZipFile(file).use { zip ->
        val slideRegex = Regex("^ppt/slides/slide(\\d+)\\.xml$")
        val slideEntries = zip.entries().asSequence()
            .mapNotNull { entry ->
                val m = slideRegex.matchEntire(entry.name) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                num to entry
            }
            .sortedBy { it.first }
            .toList()

        for ((num, entry) in slideEntries.take(80)) {
            val lines = mutableListOf<String>()
            BoundedInputStream(zip.getInputStream(entry), MAX_OFFICE_XML_BYTES).use { input ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(input, "UTF-8")
                val paraBuf = StringBuilder()
                var ev = parser.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    val tag = parser.name?.substringAfter(':')
                    when (ev) {
                        XmlPullParser.START_TAG -> when (tag) {
                            "p" -> paraBuf.clear()
                            "t" -> paraBuf.append(parser.nextText())
                            "br" -> paraBuf.append('\n')
                        }
                        XmlPullParser.END_TAG -> if (tag == "p") {
                            val t = paraBuf.toString().trim()
                            if (t.isNotEmpty()) lines.add(t)
                        }
                    }
                    ev = parser.next()
                }
            }
            val title = lines.firstOrNull().orEmpty().ifBlank { "第 $num 页" }
            val body = if (lines.size > 1) lines.drop(1) else emptyList()
            slides.add(OfficeSlide(index = num, title = title, bodyLines = body))
        }
    }
    if (slides.isEmpty()) {
        return OfficePreviewData.Unsupported("未找到可解析的 PPT 幻灯片。")
    }
    return OfficePreviewData.Presentation(slides)
}

private fun parseOdt(file: File): OfficePreviewData {
    val blocks = mutableListOf<OfficeDocBlock>()
    ZipFile(file).use { zip ->
        val entry = zip.getEntry("content.xml")
            ?: return OfficePreviewData.Unsupported("未找到 OpenDocument content.xml")
        BoundedInputStream(zip.getInputStream(entry), MAX_OFFICE_XML_BYTES).use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, "UTF-8")
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    val tag = parser.name?.substringAfter(':')
                    if (tag == "h" || tag == "p") {
                        val txt = collectNestedXmlText(parser, parser.name).trim()
                        if (txt.isNotEmpty()) {
                            blocks.add(if (tag == "h") OfficeDocBlock.Heading(txt) else OfficeDocBlock.Paragraph(txt))
                        }
                    }
                }
                ev = parser.next()
            }
        }
    }
    return if (blocks.isEmpty()) OfficePreviewData.Unsupported("文档中没有可提取的文本内容。")
    else OfficePreviewData.Document(blocks)
}

private fun parseOds(file: File): OfficePreviewData {
    val sheets = mutableListOf<OfficeSheet>()
    ZipFile(file).use { zip ->
        val entry = zip.getEntry("content.xml")
            ?: return OfficePreviewData.Unsupported("未找到 ODS content.xml")
        BoundedInputStream(zip.getInputStream(entry), MAX_OFFICE_XML_BYTES).use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, "UTF-8")
            var sheetName = "Sheet 1"
            val rows = mutableListOf<List<String>>()
            var currentRow = mutableListOf<String>()
            var inCell = false
            val cellBuf = StringBuilder()

            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name?.substringAfter(':')
                when (ev) {
                    XmlPullParser.START_TAG -> when (tag) {
                        "table" -> {
                            sheetName = (0 until parser.attributeCount)
                                .firstOrNull { parser.getAttributeName(it).endsWith("name") }
                                ?.let { parser.getAttributeValue(it) }
                                ?: "Sheet ${sheets.size + 1}"
                            rows.clear()
                        }
                        "table-row" -> currentRow = mutableListOf()
                        "table-cell" -> {
                            inCell = true
                            cellBuf.clear()
                        }
                        "p" -> if (inCell) {
                            val txt = collectNestedXmlText(parser, parser.name).trim()
                            if (txt.isNotEmpty()) {
                                if (cellBuf.isNotEmpty()) cellBuf.append('\n')
                                cellBuf.append(txt)
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> when (tag) {
                        "table-cell" -> {
                            currentRow.add(cellBuf.toString())
                            inCell = false
                        }
                        "table-row" -> if (currentRow.any { it.isNotEmpty() } && rows.size < 300) {
                            rows.add(currentRow.toList())
                        }
                        "table" -> if (rows.isNotEmpty()) {
                            val maxC = rows.maxOf { it.size }.coerceAtMost(40)
                            sheets.add(OfficeSheet(sheetName, rows.map { r -> (0 until maxC).map { r.getOrNull(it).orEmpty() } }))
                        }
                    }
                }
                ev = parser.next()
            }
        }
    }
    return if (sheets.isEmpty()) OfficePreviewData.Unsupported("未找到可解析的工作表。")
    else OfficePreviewData.Spreadsheet(sheets)
}

private fun parseOdp(file: File): OfficePreviewData {
    val slides = mutableListOf<OfficeSlide>()
    ZipFile(file).use { zip ->
        val entry = zip.getEntry("content.xml")
            ?: return OfficePreviewData.Unsupported("未找到 ODP content.xml")
        BoundedInputStream(zip.getInputStream(entry), MAX_OFFICE_XML_BYTES).use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, "UTF-8")
            var lines = mutableListOf<String>()
            var inPage = false
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                val tag = parser.name?.substringAfter(':')
                when (ev) {
                    XmlPullParser.START_TAG -> when (tag) {
                        "page" -> {
                            inPage = true
                            lines = mutableListOf()
                        }
                        "p" -> if (inPage) {
                            val t = collectNestedXmlText(parser, parser.name).trim()
                            if (t.isNotEmpty()) lines.add(t)
                        }
                    }
                    XmlPullParser.END_TAG -> if (tag == "page" && inPage) {
                        val idx = slides.size + 1
                        slides.add(
                            OfficeSlide(
                                index = idx,
                                title = lines.firstOrNull().orEmpty().ifBlank { "第 $idx 页" },
                                bodyLines = if (lines.size > 1) lines.drop(1) else emptyList(),
                            ),
                        )
                        inPage = false
                    }
                }
                ev = parser.next()
            }
        }
    }
    return if (slides.isEmpty()) OfficePreviewData.Unsupported("未找到可解析的幻灯片。")
    else OfficePreviewData.Presentation(slides)
}

private fun parseEpub(file: File): OfficePreviewData {
    val blocks = mutableListOf<OfficeDocBlock>()
    ZipFile(file).use { zip ->
        val htmlEntries = zip.entries().asSequence()
            .filter { !it.isDirectory && (it.name.endsWith(".xhtml", true) || it.name.endsWith(".html", true) || it.name.endsWith(".htm", true)) }
            .sortedBy { it.name }
            .take(30)
            .toList()
        var totalBudget = MAX_EPUB_TOTAL_BYTES
        for (entry in htmlEntries) {
            if (totalBudget <= 0) break
            val chapterLimit = minOf(MAX_EPUB_CHAPTER_BYTES, totalBudget)
            val rawBytes = zip.getInputStream(entry).use { readStreamLimitedBytes(it, chapterLimit) }
            totalBudget -= rawBytes.size
            val raw = rawBytes.toString(Charsets.UTF_8)
            val stripped = raw
                .replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
                .replace(Regex("(?i)<(br|/p|/div|/h[1-6]|/li)[^>]*>"), "\n")
                .replace(Regex("<[^>]+>"), "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
            val paras = stripped.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            if (paras.isNotEmpty()) {
                blocks.add(OfficeDocBlock.Heading(entry.name.substringAfterLast('/')))
                paras.take(60).forEach { blocks.add(OfficeDocBlock.Paragraph(it)) }
            }
        }
    }
    return if (blocks.isEmpty()) OfficePreviewData.Unsupported("未能从 EPUB 中提取章节文本。")
    else OfficePreviewData.Document(blocks)
}

private fun parseRtf(file: File): OfficePreviewData {
    val raw = FileInputStream(file).use { readStreamLimitedBytes(it, MAX_RTF_BYTES) }.toString(Charsets.UTF_8)
    val cleaned = raw
        .replace(Regex("\\\\par\\b"), "\n")
        .replace(Regex("\\\\line\\b"), "\n")
        .replace(Regex("\\\\tab\\b"), "    ")
        .replace(Regex("\\\\'[0-9a-fA-F]{2}"), "")
        .replace(Regex("\\\\[a-zA-Z]+-?\\d*\\s?"), "")
        .replace("{", "")
        .replace("}", "")
    val blocks = cleaned.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .take(500)
        .map { OfficeDocBlock.Paragraph(it) }
        .toList()
    return if (blocks.isEmpty()) OfficePreviewData.Unsupported("RTF 文档内容为空。")
    else OfficePreviewData.Document(blocks)
}

private fun collectNestedXmlText(parser: XmlPullParser, endTagName: String): String {
    val sb = StringBuilder()
    var depth = 1
    while (depth > 0) {
        when (parser.next()) {
            XmlPullParser.TEXT -> sb.append(parser.text.orEmpty())
            XmlPullParser.START_TAG -> depth++
            XmlPullParser.END_TAG -> {
                depth--
                if (depth == 0 && parser.name == endTagName) break
            }
            XmlPullParser.END_DOCUMENT -> break
        }
    }
    return sb.toString()
}

// ---------- Archive Inspector (ZIP, JAR, APK, AAR, TAR, TAR.GZ, GZ) ----------

data class ArchiveEntryInfo(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val compressedSize: Long,
)

data class ArchivePreviewData(
    val entries: List<ArchiveEntryInfo>,
    val totalEntries: Int,
    val totalSize: Long,
    val totalCompressedSize: Long,
    val supportsInnerPreview: Boolean,
    val note: String? = null,
)

fun inspectArchiveFile(file: File, fileName: String): ArchivePreviewData {
    val lower = fileName.lowercase()
    return runCatching {
        when {
            lower.endsWith(".zip") || lower.endsWith(".jar") || lower.endsWith(".apk") ||
                lower.endsWith(".aab") || lower.endsWith(".aar") || lower.endsWith(".war") ||
                lower.endsWith(".ear") || lower.endsWith(".whl") -> {
                val list = mutableListOf<ArchiveEntryInfo>()
                var totalSize = 0L
                var totalComp = 0L
                var count = 0
                ZipFile(file).use { zip ->
                    val en = zip.entries()
                    while (en.hasMoreElements()) {
                        val item = en.nextElement()
                        count++
                        val sz = item.size.coerceAtLeast(0L)
                        val comp = item.compressedSize.coerceAtLeast(0L)
                        totalSize += sz
                        totalComp += comp
                        if (list.size < 800) {
                            list.add(ArchiveEntryInfo(item.name, item.isDirectory, sz, comp))
                        }
                    }
                }
                ArchivePreviewData(
                    entries = list.sortedWith(compareByDescending<ArchiveEntryInfo> { it.isDirectory }.thenBy { it.name }),
                    totalEntries = count,
                    totalSize = totalSize,
                    totalCompressedSize = totalComp,
                    supportsInnerPreview = true,
                    note = if (count > 800) "共 $count 项，仅显示前 800 项" else null,
                )
            }
            lower.endsWith(".tar.gz") || lower.endsWith(".tgz") -> {
                GZIPInputStream(BufferedInputStream(FileInputStream(file))).use { gz ->
                    readTarEntries(gz)
                }
            }
            lower.endsWith(".tar") -> {
                BufferedInputStream(FileInputStream(file)).use { raw ->
                    readTarEntries(raw)
                }
            }
            lower.endsWith(".gz") -> {
                // Single gzipped file preview
                val innerName = fileName.removeSuffix(".gz").removeSuffix(".GZ").ifBlank { "data" }
                ArchivePreviewData(
                    entries = listOf(ArchiveEntryInfo(innerName, false, file.length(), file.length())),
                    totalEntries = 1,
                    totalSize = file.length(),
                    totalCompressedSize = file.length(),
                    supportsInnerPreview = false,
                    note = "单文件 GZIP 归档，可下载到本地解压查看。",
                )
            }
            else -> {
                ArchivePreviewData(
                    entries = emptyList(),
                    totalEntries = 0,
                    totalSize = file.length(),
                    totalCompressedSize = file.length(),
                    supportsInnerPreview = false,
                    note = "该压缩格式 (.${lower.substringAfterLast('.')}) 暂不支持内置列出内容，可直接下载到手机本地使用解压应用打开。",
                )
            }
        }
    }.getOrElse { err ->
        ArchivePreviewData(
            entries = emptyList(),
            totalEntries = 0,
            totalSize = file.length(),
            totalCompressedSize = file.length(),
            supportsInnerPreview = false,
            note = "无法读取压缩包内容：${err.message ?: "可能已加密或格式不兼容"}",
        )
    }
}

private fun readTarEntries(input: InputStream): ArchivePreviewData {
    val entries = mutableListOf<ArchiveEntryInfo>()
    val header = ByteArray(512)
    var totalSize = 0L
    var count = 0
    while (true) {
        val read = readFullyOrEof(input, header)
        if (read < 512 || header.all { it == 0.toByte() }) break
        val name = header.copyOfRange(0, 100).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.UTF_8).trim()
        if (name.isEmpty()) break
        val sizeOctal = header.copyOfRange(124, 136).takeWhile { it != 0.toByte() }.toByteArray().toString(Charsets.US_ASCII).trim()
        val size = sizeOctal.toLongOrNull(8)?.coerceAtLeast(0L) ?: 0L
        val typeFlag = header[156].toInt().toChar()
        val isDir = typeFlag == '5' || name.endsWith("/")
        count++
        totalSize += size
        if (entries.size < 800) {
            entries.add(ArchiveEntryInfo(name, isDir, size, size))
        }
        val padded = ((size + 511L) / 512L) * 512L
        skipExact(input, padded)
    }
    return ArchivePreviewData(
        entries = entries.sortedWith(compareByDescending<ArchiveEntryInfo> { it.isDirectory }.thenBy { it.name }),
        totalEntries = count,
        totalSize = totalSize,
        totalCompressedSize = totalSize,
        supportsInnerPreview = false,
        note = if (count > 800) "共 $count 项，仅显示前 800 项" else null,
    )
}

private fun readFullyOrEof(input: InputStream, buf: ByteArray): Int {
    var total = 0
    while (total < buf.size) {
        val r = input.read(buf, total, buf.size - total)
        if (r <= 0) break
        total += r
    }
    return total
}

private fun skipExact(input: InputStream, bytes: Long) {
    var remaining = bytes
    val scratch = ByteArray(4096)
    while (remaining > 0L) {
        val skipped = input.skip(remaining)
        if (skipped > 0L) {
            remaining -= skipped
        } else {
            val r = input.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
            if (r <= 0) break
            remaining -= r
        }
    }
}

fun readZipInnerEntryBytes(zipFile: File, entryName: String, maxBytes: Int = 256 * 1024): Result<ByteArray> = runCatching {
    ZipFile(zipFile).use { zip ->
        val entry = zip.getEntry(entryName) ?: error("压缩包内未找到该文件")
        if (entry.isDirectory) error("不能预览目录")
        zip.getInputStream(entry).use { input -> readStreamLimitedBytes(input, maxBytes) }
    }
}

// ---------- SQLite Database Inspector ----------

data class SqliteTableInfo(
    val name: String,
    val rowCount: Long,
)

data class SqliteTableRows(
    val tableName: String,
    val columns: List<String>,
    val rows: List<List<String>>,
)

fun inspectSqliteTables(file: File): Result<List<SqliteTableInfo>> = runCatching {
    val tables = mutableListOf<SqliteTableInfo>()
    SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery(
            "SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY name",
            null,
        ).use { cursor ->
            val names = mutableListOf<String>()
            while (cursor.moveToNext()) {
                names.add(cursor.getString(0))
            }
            for (name in names) {
                val escaped = name.replace("\"", "\"\"")
                val count = runCatching {
                    db.rawQuery("SELECT COUNT(*) FROM \"$escaped\"", null).use { c ->
                        if (c.moveToFirst()) c.getLong(0) else 0L
                    }
                }.getOrDefault(-1L)
                tables.add(SqliteTableInfo(name = name, rowCount = count))
            }
        }
    }
    tables
}

fun querySqliteTablePreview(file: File, tableName: String, limit: Int = 150): Result<SqliteTableRows> = runCatching {
    val escaped = tableName.replace("\"", "\"\"")
    SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
        db.rawQuery("SELECT * FROM \"$escaped\" LIMIT $limit", null).use { cursor ->
            val columns = cursor.columnNames.toList()
            val rows = mutableListOf<List<String>>()
            while (cursor.moveToNext()) {
                val row = List(columns.size) { colIdx ->
                    when (cursor.getType(colIdx)) {
                        Cursor.FIELD_TYPE_NULL -> "NULL"
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(colIdx).toString()
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(colIdx).toString()
                        Cursor.FIELD_TYPE_STRING -> cursor.getString(colIdx).orEmpty()
                        Cursor.FIELD_TYPE_BLOB -> "<BLOB ${cursor.getBlob(colIdx)?.size ?: 0} B>"
                        else -> ""
                    }
                }
                rows.add(row)
            }
            SqliteTableRows(tableName = tableName, columns = columns, rows = rows)
        }
    }
}

// ---------- Binary Hex Dump & Magic Header ----------

fun detectMagicHeaderHint(bytes: ByteArray): String? {
    if (bytes.size < 4) return null
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    val b2 = bytes[2].toInt() and 0xFF
    val b3 = bytes[3].toInt() and 0xFF
    return when {
        b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47 -> "PNG 图像文件"
        b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF -> "JPEG 图像文件"
        b0 == 0x25 && b1 == 0x50 && b2 == 0x44 && b3 == 0x46 -> "PDF 文档"
        b0 == 0x50 && b1 == 0x4B && (b2 == 0x03 || b2 == 0x05) -> "ZIP / Office / APK 容器"
        b0 == 0x7F && b1 == 0x45 && b2 == 0x4C && b3 == 0x46 -> "ELF 可执行文件 / 动态库"
        b0 == 0x4D && b1 == 0x5A -> "Windows PE 可执行文件 / DLL"
        b0 == 0xCA && b1 == 0xFE && b2 == 0xBA && b3 == 0xBE -> "Java Class / Mach-O 字节码"
        b0 == 0x00 && b1 == 0x61 && b2 == 0x73 && b3 == 0x6D -> "WebAssembly (WASM) 模块"
        b0 == 0x64 && b1 == 0x65 && b2 == 0x78 && b3 == 0x0A -> "Android DEX 字节码"
        b0 == 0x1F && b1 == 0x8B -> "GZIP 压缩流"
        bytes.size >= 16 && String(bytes, 0, 15, Charsets.US_ASCII) == "SQLite format 3" -> "SQLite 3 数据库"
        else -> null
    }
}

fun formatHexDumpLines(bytes: ByteArray, bytesPerRow: Int = 16): List<String> {
    if (bytes.isEmpty()) return emptyList()
    val lines = ArrayList<String>((bytes.size + bytesPerRow - 1) / bytesPerRow)
    var offset = 0
    while (offset < bytes.size) {
        val sb = StringBuilder(78)
        sb.append(String.format("%08X  ", offset))
        val ascii = StringBuilder(bytesPerRow)
        for (i in 0 until bytesPerRow) {
            if (i == 8) sb.append(' ')
            if (offset + i < bytes.size) {
                val v = bytes[offset + i].toInt() and 0xFF
                sb.append(String.format("%02X ", v))
                ascii.append(if (v in 32..126) v.toChar() else '.')
            } else {
                sb.append("   ")
                ascii.append(' ')
            }
        }
        sb.append(" |").append(ascii).append('|')
        lines.add(sb.toString())
        offset += bytesPerRow
    }
    return lines
}
