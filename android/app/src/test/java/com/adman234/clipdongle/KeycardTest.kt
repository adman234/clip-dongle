package com.adman234.clipdongle

import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeycardTest {
    /** What a T5577 with these blocks sends, as the dongle records it. */
    private fun record(
        blocks: IntArray, offset: Int, noise: Double = 0.0, swing: Double = 60.0,
        inverted: Boolean = false, droop: Double = 0.0, seed: Long = 1,
    ): ByteArray {
        val rnd = Random(seed)
        assertEquals(0x00148000, blocks[0] and 0x001FF000) // carrier/64, Manchester
        val repeat = (blocks[0] shr 5) and 7
        val bits = (1..repeat).flatMap { b -> (31 downTo 0).map { (blocks[b] shr it) and 1 == 1 } }
        var level = 0.0
        return ByteArray(8192) { i ->
            val t = i + offset
            val high = (bits[(t / 16) % bits.size] == (t % 16 < 8)) != inverted
            val target = if (high) swing else -swing
            level += (target - level) * 0.6 // the antenna rings
            val dc = droop * ((t % 4096) / 4096.0 - 0.5)
            (128 + level + dc + rnd.nextGaussian() * noise).toInt().coerceIn(0, 255).toByte()
        }
    }

    /** Play the dongle's LFSEND into a T5577 and return its blocks. */
    private fun write(cmd: ByteArray): IntArray {
        val blocks = IntArray(8)
        var i = 4
        while (i < cmd.size) {
            assertEquals(38, cmd[i].toInt())
            val bits = (0 until 38).map { (cmd[i + 1 + it / 8].toInt() shr (7 - it % 8)) and 1 }
            i += 6
            assertEquals(listOf(1, 0, 0), bits.take(3)) // page 0, not locked
            val address = bits.takeLast(3).fold(0) { a, b -> a * 2 + b }
            blocks[address] = bits.subList(3, 35).fold(0) { a, b -> (a shl 1) or b }
        }
        assertEquals(cmd.size, i)
        return blocks
    }

    @Test fun em4100Blocks() {
        // Data blocks worked out separately from the EM4100 layout; 0x00148040 is the
        // usual T5577 setting for EM4100 cards.
        assertArrayEquals(
            intArrayOf(0x00148040, 0xFF83C033.toInt(), 0x22A646E4),
            Keycard(CardType.EM4100, "0F0368568B").blocks(),
        )
    }

    @Test fun writeThenRead() {
        val rnd = Random(7)
        val cards = listOf(
            Keycard(CardType.LONG, "00000000000000000000"),
            Keycard(CardType.LONG, "98765432109876543210"),
            Keycard(CardType.LONG, "x"),
            Keycard(CardType.LONG, "CGW member 12 é"),
            Keycard(CardType.LONG, "12345678901234567890123"),
            Keycard(CardType.EM4100, "0000000000"),
            Keycard(CardType.EM4100, "FFFFFFFFFF"),
            Keycard(CardType.EM4100, "0F0368568B"),
        ) + List(20) { Keycard.generate(CardType.LONG) } + List(20) { Keycard.generate(CardType.EM4100) }
        for (card in cards) {
            assertNull(card.problem())
            val blocks = write(card.writeCommand(Keycard.TIMINGS[0]))
            val got = Keycard.decode(
                record(blocks, offset = rnd.nextInt(4000), noise = 15.0, inverted = rnd.nextBoolean(), droop = 60.0, seed = rnd.nextLong()),
            )
            assertEquals(card, got)
        }
    }

    @Test fun weakNoisySignal() {
        val card = Keycard(CardType.LONG, "31415926535897932384")
        var ok = 0
        repeat(20) { s ->
            val got = Keycard.decode(record(card.blocks(), offset = s * 37, noise = 25.0, swing = 30.0, seed = s.toLong()))
            // Never a wrong number, whatever the noise.
            if (got != null) { assertEquals(card, got); ok++ }
        }
        assertTrue("read $ok of 20", ok >= 18)
    }

    @Test fun noCardNoNumber() {
        val rnd = Random(3)
        repeat(100) {
            assertNull(Keycard.decode(ByteArray(8192) { rnd.nextInt(256).toByte() }))
        }
        assertNull(Keycard.decode(ByteArray(8192)))
        // A blank T5577: the same bit over and over.
        assertNull(Keycard.decode(record(intArrayOf(0x00148040, 0, 0), 5)))
        assertNull(Keycard.decode(ByteArray(10)))
    }

    @Test fun rejectsWhatDoesNotFit() {
        assertNotNull(Keycard(CardType.LONG, "").problem())
        assertNotNull(Keycard(CardType.LONG, "123456789012345678901234").problem())
        assertNotNull(Keycard(CardType.EM4100, "12345678901234567890").problem())
        assertNotNull(Keycard(CardType.EM4100, "12345G7890").problem())
    }

    @Test fun generated() {
        assertTrue(Keycard.generate(CardType.LONG).value.matches(Regex("\\d{20}")))
        assertTrue(Keycard.generate(CardType.EM4100).value.matches(Regex("[0-9A-F]{10}")))
    }

    @Test fun commandFitsOneBluetoothWrite() {
        // LFSEND op byte + payload within MTU 247 - 3.
        assertTrue(1 + Keycard.generate(CardType.LONG).writeCommand(Keycard.TIMINGS[0]).size <= 244)
    }
}
