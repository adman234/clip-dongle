package com.adman234.clipdongle

import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.zip.CRC32

/** The dongle's Bluetooth service. Mirrors firmware/src/ble_clip.h and outbox.h. */
object Protocol {
    private fun uuid(n: Int) = UUID.fromString("6c1d000$n-8f3e-4b8a-9b2e-5c4a7d3e1f00")

    val SERVICE: UUID = uuid(1)
    val CONTROL: UUID = uuid(2)
    val STATUS: UUID = uuid(3)
    val INBOX: UUID = uuid(4)
    val CCC: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val OP_BEGIN = 0x01
    const val OP_DATA = 0x02
    const val OP_COMMIT = 0x03
    const val OP_ABORT = 0x04
    const val OP_DELAY = 0x05
    const val OP_ACK = 0x06
    const val OP_GRAB = 0x07
    const val OP_NFCKEY = 0x08
    const val OP_LFREAD = 0x0A
    const val OP_LFSEND = 0x0B

    /** Inbox frames about 125 kHz cards (firmware/src/lf_card.h); the rest are files and events. */
    const val FRAME_LF_DATA = 0x30
    const val FRAME_LF_DONE = 0x31

    const val GRAB_COPY_FIRST = 0x01
    const val GRAB_CLEAR_AFTER = 0x02

    const val MAX_TEXT = 4096

    const val EV_GRAB_NO_FILE = 1
    const val EV_DRIVE_WIPED = 2
    const val EV_GRAB_BUSY = 3

    /** ATT errors on Control. */
    fun errorText(status: Int): String = when (status) {
        0x80 -> "The dongle is busy typing"
        0x81 -> "Too long for the dongle"
        0x82 -> "The dongle isn't plugged into a PC"
        0x83 -> "Transfer got out of step, try again"
        else -> "Bluetooth error $status"
    }

    fun begin(len: Int) = byteArrayOf(OP_BEGIN.toByte(), (len and 0xFF).toByte(), (len shr 8).toByte())
    fun data(chunk: ByteArray) = byteArrayOf(OP_DATA.toByte()) + chunk
    fun commit() = byteArrayOf(OP_COMMIT.toByte())
    fun abort() = byteArrayOf(OP_ABORT.toByte())
    fun delay(ms: Int) = byteArrayOf(OP_DELAY.toByte(), ms.coerceIn(1, 50).toByte())
    fun ack(id: Int) = byteArrayOf(OP_ACK.toByte(), (id and 0xFF).toByte(), (id shr 8).toByte())
    fun grab(flags: Int) = byteArrayOf(OP_GRAB.toByte(), flags.toByte())
    fun nfcKey(key: ByteArray): ByteArray {
        require(key.size == 32)
        return byteArrayOf(OP_NFCKEY.toByte()) + key
    }
    fun lfRead() = byteArrayOf(OP_LFREAD.toByte())
    fun lfSend(command: ByteArray) = byteArrayOf(OP_LFSEND.toByte()) + command
}

/** Typing progress from the Status characteristic. */
data class TyperStatus(
    val state: Int,
    val error: Int,
    val typed: Int,
    val skipped: Int,
    val firstSkipped: Int,
) {
    val finished get() = state == DONE || state == ERROR

    fun errorText(): String = when (error) {
        1 -> "The dongle isn't plugged into a PC"
        2 -> "The dongle is busy"
        3 -> "Too long"
        4 -> "Stopped"
        5 -> "The PC stopped reading keys"
        6 -> "The text isn't valid UTF-8"
        else -> "Error $error"
    }

    companion object {
        const val IDLE = 0
        const val RECEIVING = 1
        const val TYPING = 2
        const val DONE = 3
        const val ERROR = 4

        fun parse(b: ByteArray): TyperStatus? {
            if (b.size < 8) return null
            fun u16(i: Int) = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
            return TyperStatus(b[0].toInt() and 0xFF, b[1].toInt() and 0xFF, u16(2), u16(4), u16(6))
        }
    }
}

/** Puts the frames of one 125 kHz card operation back together. */
class LfAssembler {
    /** [samples] is empty after sending. */
    class Done(val op: Int, val error: Int, val samples: ByteArray)

    private val buf = ByteArrayOutputStream()

    fun feed(frame: ByteArray): Done? {
        fun u16(i: Int) = (frame[i].toInt() and 0xFF) or ((frame[i + 1].toInt() and 0xFF) shl 8)
        when (frame[0].toInt() and 0xFF) {
            Protocol.FRAME_LF_DATA -> if (frame.size > 3) {
                if (u16(1) == 0) buf.reset()
                if (u16(1) == buf.size()) buf.write(frame, 3, frame.size - 3) // else a gap: too short at the end
            }
            Protocol.FRAME_LF_DONE -> if (frame.size >= 3) {
                val op = frame[1].toInt() and 0xFF
                var error = frame[2].toInt() and 0xFF
                val samples = buf.toByteArray()
                if (op == Protocol.OP_LFREAD && error == 0 && (frame.size < 5 || u16(3) != samples.size)) {
                    error = INCOMPLETE
                }
                return Done(op, error, samples)
            }
        }
        return null
    }

    companion object {
        const val INCOMPLETE = 0xFF
    }
}

/** A file that arrived over Bluetooth from the dongle's drive. */
class ReceivedFile(val id: Int, val name: String, val bytes: ByteArray, val crcOk: Boolean)

/** Puts Inbox notifications back together into files. */
class InboxAssembler {
    private var id = -1
    private var name = ""
    private var size = 0
    private var buf = ByteArrayOutputStream()

    sealed interface Result {
        data class File(val file: ReceivedFile) : Result
        data class Event(val code: Int) : Result
        data class Progress(val name: String, val received: Int, val size: Int) : Result
    }

    fun feed(frame: ByteArray): Result? {
        if (frame.isEmpty()) return null
        fun u16(i: Int) = (frame[i].toInt() and 0xFF) or ((frame[i + 1].toInt() and 0xFF) shl 8)
        fun u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
        return when (frame[0].toInt() and 0xFF) {
            0x10 -> {
                if (frame.size < 8) return null
                id = u16(1)
                size = u32(3).toInt()
                val nameLen = frame[7].toInt() and 0xFF
                name = String(frame, 8, minOf(nameLen, frame.size - 8), Charsets.UTF_8)
                buf = ByteArrayOutputStream(size.coerceIn(0, 1 shl 20))
                Result.Progress(name, 0, size)
            }
            0x11 -> {
                if (frame.size < 3 || u16(1) != id) return null
                buf.write(frame, 3, frame.size - 3)
                Result.Progress(name, buf.size(), size)
            }
            0x12 -> {
                if (frame.size < 7 || u16(1) != id) return null
                val bytes = buf.toByteArray()
                val crc = CRC32().apply { update(bytes) }.value
                val file = ReceivedFile(id, name, bytes, crc == u32(3) && bytes.size == size)
                id = -1
                buf = ByteArrayOutputStream()
                Result.File(file)
            }
            0x20 -> if (frame.size >= 2) Result.Event(frame[1].toInt() and 0xFF) else null
            else -> null
        }
    }
}
