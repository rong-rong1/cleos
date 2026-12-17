package com.cleo.cleos.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipFile

internal class TooBigFile : IllegalArgumentException("这个文件超过 16 MB，发不了")
internal class EmptyFile : IllegalArgumentException("这个文件是空的")

/** The most text one file may add to a message; the rest is cut and marked. */
const val FILE_TEXT_LIMIT = 8_000

/** The biggest file that can be sent, in bytes. */
const val FILE_SIZE_LIMIT = 16L * 1024 * 1024

/**
 * Files the person sends in the chat, copied into the app's own storage.
 *
 * The picker's content:// URI can lapse or point at a deleted file, so the bytes are
 * kept here. Alongside them goes what the TA can read of the words: plain text as it
 * is, PDF/Word/PowerPoint/Excel pulled out locally. Nothing is uploaded anywhere.
 */
class FileStore(context: Context) {
    private val resolver = context.contentResolver
    private val appContext = context.applicationContext
    val dir: File = File(context.filesDir, "files").apply { mkdirs() }

    fun file(name: String): File = File(dir, name)

    /** Copies [uri] in and works out what it says. Throws [TooBigFile] / [EmptyFile]. */
    suspend fun import(uri: Uri): MessageFile = withContext(Dispatchers.IO) {
        var name = "文件"
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        val mime = runCatching { resolver.getType(uri) }.getOrNull()
        val stored = "f-${UUID.randomUUID()}.bin"
        val target = File(dir, stored)
        var size = 0L
        try {
            val input = resolver.openInputStream(uri) ?: throw java.io.FileNotFoundException("打不开这个文件")
            input.use { ins ->
                target.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        size += n
                        if (size > FILE_SIZE_LIMIT) throw TooBigFile()
                        out.write(buf, 0, n)
                    }
                }
            }
        } catch (e: Exception) {
            target.delete()
            throw e
        }
        if (size == 0L) { target.delete(); throw EmptyFile() }
        val text = runCatching { extract(name, mime, target) }.getOrNull()?.takeIf { it.isNotBlank() }
        val cut = text != null && text.length > FILE_TEXT_LIMIT
        MessageFile(stored, name.take(160), size, mime, text?.take(FILE_TEXT_LIMIT), cut)
    }

    fun delete(name: String) {
        runCatching { file(name).delete() }
    }

    private fun extract(name: String, mime: String?, file: File): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            ext in TEXT_TYPES || mime?.startsWith("text/") == true -> plainText(file)
            ext == "pdf" -> pdfText(file)
            ext == "docx" -> zipWords(file, "word/document.xml", "</w:p>")
            ext == "pptx" -> slidesText(file)
            ext == "xlsx" -> sheetsText(file)
            else -> null
        }
    }

    private fun plainText(file: File): String? {
        val bytes = file.inputStream().use { readUpTo(it, 512 * 1024) }
        if (bytes.isEmpty()) return null
        val raw = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        if ('\u0000' in raw) return null
        return tidy(raw)
    }

    private fun pdfText(file: File): String? {
        PDFBoxResourceLoader.init(appContext)
        val memory = MemoryUsageSetting.setupTempFileOnly(64L * 1024 * 1024).setTempDir(appContext.cacheDir)
        return PDDocument.load(file, memory).use { doc ->
            if (!doc.currentAccessPermission.canExtractContent()) return@use null
            val out = PDFTextStripper().apply { sortByPosition = true }
            tidy(out.getText(doc))
        }
    }

    /** Reads one XML part of an OOXML zip and returns its words. */
    private fun zipWords(file: File, entry: String, paragraph: String): String? = ZipFile(file).use { zip ->
        val e = zip.getEntry(entry) ?: return@use null
        val xml = zip.getInputStream(e).use { String(readUpTo(it, 4 * 1024 * 1024), Charsets.UTF_8) }
        tidy(xmlWords(xml, listOf(paragraph)))
    }

    private fun slidesText(file: File): String? = ZipFile(file).use { zip ->
        val slides = zip.entries().toList()
            .filter { it.name.matches(Regex("ppt/slides/slide\\d+\\.xml")) }
            .sortedBy { it.name.removePrefix("ppt/slides/slide").removeSuffix(".xml").toIntOrNull() ?: 0 }
        if (slides.isEmpty()) return@use null
        slides.mapIndexed { i, e ->
            val xml = zip.getInputStream(e).use { String(readUpTo(it, 4 * 1024 * 1024), Charsets.UTF_8) }
            "〔第 ${i + 1} 页〕\n" + xmlWords(xml, listOf("</a:p>"))
        }.joinToString("\n\n").let(::tidy)
    }

    private fun sheetsText(file: File): String? = ZipFile(file).use { zip ->
        val shared = zip.getEntry("xl/sharedStrings.xml")?.let { e ->
            val xml = zip.getInputStream(e).use { String(readUpTo(it, 4 * 1024 * 1024), Charsets.UTF_8) }
            Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { xmlWords(it.groupValues[1], emptyList()) }.toList()
        }.orEmpty()
        val sheets = zip.entries().toList()
            .filter { it.name.matches(Regex("xl/worksheets/sheet\\d+\\.xml")) }
            .sortedBy { it.name.removePrefix("xl/worksheets/sheet").removeSuffix(".xml").toIntOrNull() ?: 0 }
        if (sheets.isEmpty()) return@use null
        sheets.mapIndexed { i, e ->
            val xml = zip.getInputStream(e).use { String(readUpTo(it, 4 * 1024 * 1024), Charsets.UTF_8) }
            val rows = Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { row ->
                Regex("<c([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL).findAll(row.groupValues[1]).map { c ->
                    val attrs = c.groupValues[1]
                    val body = c.groupValues[2]
                    when {
                        attrs.contains("t=\"s\"") -> Regex("<v>(\\d+)</v>").find(body)?.groupValues?.get(1)?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                        attrs.contains("t=\"inlineStr\"") -> xmlWords(body, emptyList())
                        else -> Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1) ?: ""
                    }
                }.filter { it.isNotBlank() }.joinToString(" | ")
            }.filter { it.isNotBlank() }.joinToString("\n")
            if (rows.isBlank()) "" else "〔工作表 ${i + 1}〕\n$rows"
        }.filter { it.isNotBlank() }.joinToString("\n\n").let(::tidy)
    }

    private fun xmlWords(xml: String, paragraphBreaks: List<String>): String {
        var s = xml
        for (b in paragraphBreaks) s = s.replace(b, "\n")
        s = s.replace("</a:p>", "\n").replace("</w:tr>", "\n").replace("</a:tr>", "\n")
        s = s.replace(Regex("<[^>]+>"), "")
        return unescape(s)
    }

    private fun unescape(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        .replace("&amp;", "&")

    /** Trims runs of blank space so a page of gaps does not eat the character budget. */
    private fun tidy(s: String): String = s
        .replace("\r\n", "\n").replace('\r', '\n')
        .replace(Regex("[ \\t\\u00a0]+"), " ")
        .replace(Regex(" *\\n *"), "\n")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun readUpTo(input: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private companion object {
        val TEXT_TYPES = setOf(
            "txt", "md", "markdown", "text", "json", "csv", "tsv", "log", "xml", "html", "htm",
            "yaml", "yml", "ini", "conf", "properties", "srt", "vtt", "kt", "java", "py", "js",
            "ts", "tsx", "jsx", "css", "sql", "sh", "bat", "gradle", "toml",
        )
    }
}
