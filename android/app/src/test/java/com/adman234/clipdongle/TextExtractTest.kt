package com.adman234.clipdongle

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TextExtractTest {
    private fun zip(name: String, content: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use {
            it.putNextEntry(ZipEntry("[Content_Types].xml"))
            it.write("<x/>".toByteArray())
            it.putNextEntry(ZipEntry(name))
            it.write(content.toByteArray())
        }
        return out.toByteArray()
    }

    @Test
    fun plainTextAndBom() {
        assertEquals("héllo", TextExtract.extract("a.txt", byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "héllo".toByteArray()))
        assertEquals("é", TextExtract.extract("a.csv", byteArrayOf(0xE9.toByte())))
    }

    @Test
    fun docx() {
        val xml = """<w:document><w:body><w:p><w:r><w:t>Hello</w:t></w:r><w:r><w:tab/><w:t xml:space="preserve">world &amp; co</w:t></w:r></w:p><w:p><w:r><w:t>Line 2</w:t><w:br/><w:t>after break</w:t></w:r></w:p></w:body></w:document>"""
        assertEquals("Hello\tworld & co\nLine 2\nafter break\n", TextExtract.extract("a.docx", zip("word/document.xml", xml)))
    }

    @Test
    fun odt() {
        val xml = """<office:document-content><office:body><office:text><text:h>Title</text:h><text:p>One<text:tab/>two<text:s/>three</text:p></office:text></office:body></office:document-content>"""
        assertEquals("Title\nOne\ttwo three\n", TextExtract.extract("a.odt", zip("content.xml", xml)))
    }

    @Test
    fun rtf() {
        val rtf = """{\rtf1\ansi{\fonttbl{\f0 Arial;}}{\colortbl;\red0\green0\blue0;}\f0 Hello \b bold\b0\par Caf\'e9 """ +
            "\\" + "u8364?" + """\par}"""
        assertEquals("Hello bold\nCafé €\n", TextExtract.extract("a.rtf", rtf.toByteArray()))
    }

    @Test
    fun binaryIsNotText() {
        assertNull(TextExtract.extract("a.bin", byteArrayOf(0, 1, 2, 3)))
        assertEquals("plain", TextExtract.extract("README", "plain".toByteArray()))
    }
}
