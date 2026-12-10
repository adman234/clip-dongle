package com.adman234.clipdongle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.zip.CRC32

class ProtocolTest {
    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), (v shr 8).toByte())
    private fun le32(v: Long) = le16((v and 0xFFFF).toInt()) + le16((v shr 16).toInt())

    @Test
    fun assemblesAFileFromFrames() {
        val data = ByteArray(1000) { (it * 7).toByte() }
        val name = "notes – é.md".toByteArray()
        val crc = CRC32().apply { update(data) }.value
        val a = InboxAssembler()
        a.feed(byteArrayOf(0x10) + le16(5) + le32(data.size.toLong()) + byteArrayOf(name.size.toByte()) + name)
        var i = 0
        while (i < data.size) {
            val n = minOf(241, data.size - i)
            a.feed(byteArrayOf(0x11) + le16(5) + data.copyOfRange(i, i + n))
            i += n
        }
        val r = a.feed(byteArrayOf(0x12) + le16(5) + le32(crc)) as InboxAssembler.Result.File
        assertEquals(5, r.file.id)
        assertEquals("notes – é.md", r.file.name)
        assertArrayEquals(data, r.file.bytes)
        assertTrue(r.file.crcOk)
    }

    @Test
    fun badCrcIsFlagged() {
        val a = InboxAssembler()
        a.feed(byteArrayOf(0x10) + le16(1) + le32(3) + byteArrayOf(1, 'x'.code.toByte()))
        a.feed(byteArrayOf(0x11) + le16(1) + byteArrayOf(1, 2, 3))
        val r = a.feed(byteArrayOf(0x12) + le16(1) + le32(1234)) as InboxAssembler.Result.File
        assertEquals(false, r.file.crcOk)
    }

    @Test
    fun events() {
        val r = InboxAssembler().feed(byteArrayOf(0x20, 1)) as InboxAssembler.Result.Event
        assertEquals(Protocol.EV_GRAB_NO_FILE, r.code)
    }

    @Test
    fun statusParsing() {
        val s = TyperStatus.parse(byteArrayOf(3, 0, 0x2C, 1, 2, 0, 5, 0))!!
        assertEquals(TyperStatus.DONE, s.state)
        assertEquals(300, s.typed)
        assertEquals(2, s.skipped)
        assertEquals(5, s.firstSkipped)
    }

    @Test
    fun controlOps() {
        assertArrayEquals(byteArrayOf(1, 0x00, 0x10), Protocol.begin(4096))
        assertArrayEquals(byteArrayOf(6, 0x34, 0x12), Protocol.ack(0x1234))
        assertArrayEquals(byteArrayOf(5, 50), Protocol.delay(99))
    }
}
