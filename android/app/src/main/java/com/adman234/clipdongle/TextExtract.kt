package com.adman234.clipdongle

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** Turns common document formats into plain text. No Android classes, so it's unit-tested. */
object TextExtract {
    private val TEXT_EXT = setOf(
        "txt", "text", "md", "markdown", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml",
        "log", "ini", "conf", "cfg", "config", "env", "properties", "toml", "sql", "sh", "bash",
        "ps1", "bat", "cmd", "py", "js", "mjs", "ts", "tsx", "jsx", "kt", "kts", "java", "c", "h",
        "cpp", "hpp", "cs", "go", "rs", "rb", "php", "swift", "css", "scss", "gradle", "pem",
        "key", "pub", "crt", "cer", "csr", "asc", "gpg", "srt", "vtt", "tex", "rst", "adoc",
        "org", "diff", "patch", "gitignore", "dockerfile", "makefile", "url", "reg", "vcf", "ics",
    )

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun isPlainText(name: String) = extension(name) in TEXT_EXT

    /** Text for formats handled here, or null (HTML, PDF and images need Android). */
    fun extract(name: String, bytes: ByteArray): String? = when (extension(name)) {
        in TEXT_EXT -> decode(bytes)
        "docx", "docm", "dotx" -> docx(bytes)
        "odt", "ott" -> odt(bytes)
        "rtf" -> rtf(decodeLatin(bytes))
        else -> if (looksLikeText(bytes)) decode(bytes) else null
    }

    /** UTF-8 (BOM stripped), UTF-16 with BOM, else Windows-1252. */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return strictUtf8(bytes) ?: decodeLatin(bytes)
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }

    private fun decodeLatin(bytes: ByteArray) = String(bytes, Charset.forName("windows-1252"))

    fun looksLikeText(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return true
        val n = minOf(bytes.size, 4096)
        for (i in 0 until n) if (bytes[i].toInt() == 0) return false
        // The sample may end in the middle of a UTF-8 sequence: allow up to 3 bytes cut off.
        val cuts = if (n == bytes.size) 0..0 else 0..3
        return cuts.any { cut -> n - cut > 0 && strictUtf8(bytes.copyOf(n - cut)) != null }
    }

    private fun zipEntry(bytes: ByteArray, wanted: String): String? {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: return null
                if (e.name == wanted) return String(zip.readBytes(), Charsets.UTF_8)
            }
        }
    }

    /** Word: paragraphs, tabs and line breaks from word/document.xml. */
    fun docx(bytes: ByteArray): String? {
        val xml = zipEntry(bytes, "word/document.xml") ?: return null
        return xmlText(xml) { tag, closing ->
            when {
                tag == "w:p" && closing -> "\n"
                tag == "w:tab" -> "\t"
                tag == "w:br" || tag == "w:cr" -> "\n"
                else -> null
            }
        }.trimEnd() + "\n"
    }

    /** OpenDocument text: content.xml. */
    fun odt(bytes: ByteArray): String? {
        val xml = zipEntry(bytes, "content.xml") ?: return null
        val body = xml.substringAfter("<office:text", xml).substringAfter(">")
        return xmlText(body) { tag, closing ->
            when {
                (tag == "text:p" || tag == "text:h") && closing -> "\n"
                tag == "text:tab" -> "\t"
                tag == "text:line-break" -> "\n"
                tag == "text:s" -> " "
                else -> null
            }
        }.trimEnd() + "\n"
    }

    /**
     * Text content of XML, with [onTag] adding text for tags (closing = end tag or
     * self-closing). Only text inside w:t is kept for Word, all text otherwise.
     */
    private fun xmlText(xml: String, onTag: (String, Boolean) -> String?): String {
        val out = StringBuilder()
        val wordOnlyInT = xml.contains("<w:t")
        var inT = false
        var i = 0
        while (i < xml.length) {
            val lt = xml.indexOf('<', i)
            val textEnd = if (lt < 0) xml.length else lt
            if (textEnd > i && (!wordOnlyInT || inT)) out.append(unescape(xml.substring(i, textEnd)))
            if (lt < 0) break
            val gt = xml.indexOf('>', lt)
            if (gt < 0) break
            var tag = xml.substring(lt + 1, gt)
            val closing = tag.startsWith("/")
            val selfClosing = tag.endsWith("/")
            tag = tag.trimStart('/').trimEnd('/').substringBefore(' ').trim()
            if (tag == "w:t") inT = !closing && !selfClosing
            onTag(tag, closing || selfClosing)?.let { out.append(it) }
            i = gt + 1
        }
        return out.toString()
    }

    fun unescape(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val semi = if (c == '&') s.indexOf(';', i) else -1
            if (semi in (i + 2)..(i + 10)) {
                val ent = s.substring(i + 1, semi)
                val rep = when {
                    ent == "amp" -> "&"
                    ent == "lt" -> "<"
                    ent == "gt" -> ">"
                    ent == "quot" -> "\""
                    ent == "apos" -> "'"
                    ent.startsWith("#x") -> ent.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                    ent.startsWith("#") -> ent.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                    else -> null
                }
                if (rep != null) {
                    out.append(rep)
                    i = semi + 1
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /** Plain text from RTF: drops groups like fonts and pictures, keeps paragraphs. */
    fun rtf(s: String): String {
        val out = StringBuilder()
        val skipStack = ArrayDeque<Boolean>()
        var skip = false
        var ucSkip = 1
        var pendingSkip = 0
        var i = 0
        val skipDest = setOf(
            "fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "headerl",
            "headerr", "footerl", "footerr", "listtable", "listoverridetable", "rsidtbl",
            "generator", "xmlnstbl", "themedata", "colorschememapping", "latentstyles",
            "datastore", "object", "fldinst",
        )
        fun emit(t: String) {
            if (skip) return
            if (pendingSkip > 0) { pendingSkip--; return }
            out.append(t)
        }
        while (i < s.length) {
            when (val c = s[i]) {
                '{' -> { skipStack.addLast(skip); i++ }
                '}' -> { skip = skipStack.removeLastOrNull() ?: false; i++ }
                '\\' -> {
                    i++
                    if (i >= s.length) break
                    val n = s[i]
                    when {
                        n == '\\' || n == '{' || n == '}' -> { emit(n.toString()); i++ }
                        n == '*' -> { skip = true; i++ }
                        n == '\'' -> {
                            val hex = s.substring(i + 1, minOf(i + 3, s.length))
                            hex.toIntOrNull(16)?.let {
                                emit(String(byteArrayOf(it.toByte()), Charset.forName("windows-1252")))
                            }
                            i += 3
                        }
                        n == '~' -> { emit(" "); i++ }
                        n == '\n' || n == '\r' -> { emit("\n"); i++ }
                        n.isLetter() -> {
                            val start = i
                            while (i < s.length && s[i].isLetter()) i++
                            val word = s.substring(start, i)
                            val numStart = i
                            if (i < s.length && (s[i] == '-' || s[i].isDigit())) {
                                i++
                                while (i < s.length && s[i].isDigit()) i++
                            }
                            val num = s.substring(numStart, i).toIntOrNull()
                            if (i < s.length && s[i] == ' ') i++
                            when (word) {
                                in skipDest -> skip = true
                                "par", "line", "row" -> emit("\n")
                                "tab", "cell" -> emit("\t")
                                "uc" -> ucSkip = num ?: 1
                                "u" -> if (num != null) {
                                    val cp = if (num < 0) num + 65536 else num
                                    emit(cp.toChar().toString())
                                    if (!skip) pendingSkip = ucSkip
                                }
                                "emdash" -> emit("\u2014")
                                "endash" -> emit("–")
                                "bullet" -> emit("•")
                                "lquote" -> emit("‘")
                                "rquote" -> emit("’")
                                "ldblquote" -> emit("“")
                                "rdblquote" -> emit("”")
                            }
                        }
                        else -> i++
                    }
                }
                '\r', '\n' -> i++
                else -> { emit(c.toString()); i++ }
            }
        }
        return out.toString().trim() + "\n"
    }
}
