package com.adman234.clipdongle

import java.security.SecureRandom
import kotlin.math.abs

/** How a number is stored on a T5577 card. */
enum class CardType {
    /** Up to [Keycard.MAX_TEXT] characters, in this app's own format. Ordinary door readers can't read it. */
    LONG,

    /** EM4100: 10 hex digits (40 bits), what ordinary 125 kHz door readers read. */
    EM4100,
}

data class Keycard(val type: CardType, val value: String) {
    /** What's wrong with [value], or null if it can be written. */
    fun problem(): String? = when (type) {
        CardType.LONG -> when (val n = value.toByteArray().size) {
            0 -> "Empty"
            in 1..MAX_TEXT -> null
            else -> "Too long for a card: $n characters, at most $MAX_TEXT"
        }
        CardType.EM4100 ->
            if (EM_VALUE.matches(value)) null else "A standard card holds exactly 10 digits, 0-9 and A-F"
    }

    /** The T5577's blocks, the configuration (block 0) first. */
    fun blocks(): IntArray {
        require(problem() == null)
        val bits = when (type) {
            CardType.LONG -> longBits(value.toByteArray())
            CardType.EM4100 -> emBits(value.toLong(16))
        }
        val words = bits.toList().chunked(32) { w -> w.fold(0) { acc, b -> (acc shl 1) or (if (b) 1 else 0) } }
        // Bit rate carrier/64, Manchester, and how many blocks the card repeats.
        return intArrayOf(0x00148000 or (words.size shl 5)) + words
    }

    /**
     * Payload of the dongle's LFSEND (see firmware/src/lf_card.h): write every block.
     * The configuration goes last, so the card switches over once its data is there.
     */
    fun writeCommand(timing: Timing): ByteArray {
        val blocks = blocks()
        var out = byteArrayOf(timing.start, timing.gap, timing.zero, timing.one)
        for (n in (1 until blocks.size) + 0) {
            // Page 0 write: "10", lock bit 0, 32 data bits, 3 address bits.
            val cmd = (0b10L shl 36) or ((blocks[n].toLong() and 0xFFFFFFFFL) shl 3) or n.toLong()
            out += 38.toByte()
            val aligned = cmd shl 2 // 38 bits, to the left of 5 bytes
            for (shift in 32 downTo 0 step 8) out += (aligned shr shift).toByte()
        }
        return out
    }

    /** Write timing in carrier cycles (8 us). Cards and antennas differ, so there are a few to try. */
    class Timing(start: Int, gap: Int, zero: Int, one: Int) {
        val start = start.toByte()
        val gap = gap.toByte()
        val zero = zero.toByte()
        val one = one.toByte()
    }

    companion object {
        /** 7 blocks of 4 bytes, minus 2 sync, 1 length and 2 checksum bytes. */
        const val MAX_TEXT = 23
        private val EM_VALUE = Regex("[0-9A-Fa-f]{10}")

        val TIMINGS = listOf(Timing(30, 11, 24, 54), Timing(31, 20, 18, 50), Timing(30, 15, 22, 52))

        private val random = SecureRandom()

        fun generate(type: CardType): Keycard {
            val digits = if (type == CardType.LONG) "0123456789" else "0123456789ABCDEF"
            val length = if (type == CardType.LONG) 20 else 10
            return Keycard(type, String(CharArray(length) { digits[random.nextInt(digits.length)] }))
        }

        // ---- This app's format: sync, length, text, zeros, CRC-16 = 224 bits ----

        private const val SYNC = 0x9AC7
        private const val LONG_BYTES = 28

        private fun crc16(b: ByteArray, from: Int, to: Int): Int {
            var crc = 0xFFFF
            for (i in from until to) {
                crc = crc xor ((b[i].toInt() and 0xFF) shl 8)
                repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
                crc = crc and 0xFFFF
            }
            return crc
        }

        private fun longBits(text: ByteArray): BooleanArray {
            val b = ByteArray(LONG_BYTES)
            b[0] = (SYNC shr 8).toByte()
            b[1] = SYNC.toByte()
            b[2] = text.size.toByte()
            text.copyInto(b, 3)
            val crc = crc16(b, 2, LONG_BYTES - 2)
            b[LONG_BYTES - 2] = (crc shr 8).toByte()
            b[LONG_BYTES - 1] = crc.toByte()
            return BooleanArray(LONG_BYTES * 8) { (b[it / 8].toInt() shr (7 - it % 8)) and 1 == 1 }
        }

        private fun parseLong(bits: BooleanArray): String? {
            val b = ByteArray(LONG_BYTES) { i ->
                (0 until 8).fold(0) { acc, k -> (acc shl 1) or (if (bits[i * 8 + k]) 1 else 0) }.toByte()
            }
            fun u16(i: Int) = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            val n = b[2].toInt()
            if (u16(0) != SYNC || n !in 1..MAX_TEXT || crc16(b, 2, LONG_BYTES - 2) != u16(LONG_BYTES - 2)) return null
            return String(b, 3, n, Charsets.UTF_8)
        }

        // ---- EM4100: nine 1s, 10 digits with a parity bit each, column parity, 0 = 64 bits ----

        private fun emBits(id: Long): BooleanArray {
            val bits = BooleanArray(64)
            for (i in 0 until 9) bits[i] = true
            for (row in 0 until 10) {
                for (col in 0 until 4) {
                    val bit = (id shr (39 - row * 4 - col)) and 1L == 1L
                    bits[9 + row * 5 + col] = bit
                    bits[9 + row * 5 + 4] = bits[9 + row * 5 + 4] xor bit
                    bits[59 + col] = bits[59 + col] xor bit
                }
            }
            return bits
        }

        private fun parseEm(bits: BooleanArray): String? {
            var id = 0L
            for (row in 0 until 10) {
                for (col in 0 until 4) id = (id shl 1) or (if (bits[9 + row * 5 + col]) 1L else 0L)
            }
            // Header, parities and the stop bit are right if encoding it again gives the same bits.
            return if (emBits(id).contentEquals(bits)) "%010X".format(id) else null
        }

        // ---- Reading ----

        /**
         * Find a card in the dongle's recording: unsigned 8-bit samples, 16 per bit at carrier/64.
         *
         * The card takes its clock from the dongle's carrier, which also clocks the samples, so
         * a bit is always a whole number of samples and only where it starts is unknown. Each bit
         * is Manchester coded: its first half minus its second half gives the bit and how sure it
         * is. Adding up the repeats of the code averages noise out.
         */
        fun decode(samples: ByteArray): Keycard? {
            for (perBit in intArrayOf(16, 8)) {
                for ((length, type) in listOf(64 to CardType.EM4100, 224 to CardType.LONG)) {
                    decode(samples, perBit, length, type)?.let { return it }
                }
            }
            return null
        }

        private fun decode(samples: ByteArray, perBit: Int, length: Int, type: CardType): Keycard? {
            val half = perBit / 2
            for (phase in 0 until perBit) {
                val count = (samples.size - phase) / perBit
                if (count < length * 2) return null // need at least two repeats
                val soft = IntArray(count) { k ->
                    val at = phase + k * perBit
                    var d = 0
                    for (i in 0 until half) {
                        d += (samples[at + i].toInt() and 0xFF) - (samples[at + half + i].toInt() and 0xFF)
                    }
                    d
                }
                val repeats = count / length
                val sum = LongArray(length)
                for (k in 0 until repeats * length) sum[k % length] += soft[k].toLong()
                // Noise doesn't repeat itself: the bits that do must dominate.
                var agree = 0L
                var total = 0L
                for (k in 0 until repeats * length) {
                    val same = (soft[k] > 0) == (sum[k % length] > 0)
                    total += abs(soft[k])
                    if (same) agree += abs(soft[k])
                }
                if (total == 0L || agree < total * 9 / 10) continue
                for (inverted in booleanArrayOf(false, true)) {
                    for (start in 0 until length) {
                        val bits = BooleanArray(length) { (sum[(start + it) % length] > 0) != inverted }
                        val value = if (type == CardType.EM4100) parseEm(bits) else parseLong(bits)
                        if (value != null) return Keycard(type, value)
                    }
                }
            }
            return null
        }
    }
}
