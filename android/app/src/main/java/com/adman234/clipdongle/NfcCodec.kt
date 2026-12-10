package com.adman234.clipdongle

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Payload of the dongle's NFC record (MIME [MIME_TYPE]). Mirrors firmware/src/nfc_tap.h.
 *
 * Dongle -> phone: 0x01 challenge[16] flags [nonce[12] ciphertext+tag]
 *   plaintext: u8 name length, name, file bytes
 * Phone -> dongle: 0x02 nonce[12] ciphertext+tag, plaintext: UTF-8 text
 * AES-256-GCM, associated data "CD1" + direction byte + challenge.
 */
object NfcCodec {
    const val MIME_TYPE = "application/vnd.clipdongle"
    private const val DIR_TO_PHONE: Byte = 0x01
    private const val DIR_TO_DONGLE: Byte = 0x02
    private const val CHALLENGE_LEN = 16
    private const val NONCE_LEN = 12
    private const val TAG_BITS = 128

    /** Largest text the phone can write (tag is 4 KB). */
    const val MAX_WRITE_TEXT = 3900

    sealed interface TagState {
        /** The dongle has no key yet: pair over Bluetooth first. */
        data object NotSetUp : TagState
        data class Ready(val challenge: ByteArray, val file: Pair<String, ByteArray>?) : TagState
        data class Bad(val why: String) : TagState
    }

    private fun aad(dir: Byte, challenge: ByteArray) =
        "CD1".toByteArray(Charsets.US_ASCII) + byteArrayOf(dir) + challenge

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(aad)
        }

    /** Read what the dongle's tag says. [key] may be null if the app has none. */
    fun parseTag(payload: ByteArray, key: ByteArray?): TagState {
        if (payload.isEmpty()) return TagState.Bad("empty record")
        if (payload[0].toInt() == 0x00) return TagState.NotSetUp
        if (payload[0] != DIR_TO_PHONE || payload.size < 2 + CHALLENGE_LEN) {
            return TagState.Bad("not a Clip Dongle tag")
        }
        val challenge = payload.copyOfRange(1, 1 + CHALLENGE_LEN)
        val hasFile = (payload[1 + CHALLENGE_LEN].toInt() and 1) != 0
        if (!hasFile) return TagState.Ready(challenge, null)
        if (key == null) return TagState.Bad("this phone has no key for the dongle")
        val at = 2 + CHALLENGE_LEN
        if (payload.size < at + NONCE_LEN + 16) return TagState.Bad("record too short")
        val nonce = payload.copyOfRange(at, at + NONCE_LEN)
        val plain = try {
            cipher(Cipher.DECRYPT_MODE, key, nonce, aad(DIR_TO_PHONE, challenge))
                .doFinal(payload, at + NONCE_LEN, payload.size - at - NONCE_LEN)
        } catch (e: Exception) {
            return TagState.Bad("can't decrypt: paired with another phone?")
        }
        val nameLen = plain[0].toInt() and 0xFF
        if (plain.size < 1 + nameLen) return TagState.Bad("bad file record")
        val name = String(plain, 1, nameLen, Charsets.UTF_8)
        return TagState.Ready(challenge, name to plain.copyOfRange(1 + nameLen, plain.size))
    }

    /** Payload to write so the dongle types [text]. */
    fun textToType(text: String, key: ByteArray, challenge: ByteArray, random: SecureRandom = SecureRandom()): ByteArray {
        val nonce = ByteArray(NONCE_LEN).also { random.nextBytes(it) }
        val ct = cipher(Cipher.ENCRYPT_MODE, key, nonce, aad(DIR_TO_DONGLE, challenge))
            .doFinal(text.toByteArray(Charsets.UTF_8))
        return byteArrayOf(DIR_TO_DONGLE) + nonce + ct
    }

    /** Test helper: what the dongle would put on its tag. */
    fun dongleTag(key: ByteArray, challenge: ByteArray, name: String?, data: ByteArray?): ByteArray {
        val head = byteArrayOf(DIR_TO_PHONE) + challenge
        if (name == null || data == null) return head + byteArrayOf(0)
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val plain = byteArrayOf(nameBytes.size.toByte()) + nameBytes + data
        val ct = cipher(Cipher.ENCRYPT_MODE, key, nonce, aad(DIR_TO_PHONE, challenge)).doFinal(plain)
        return head + byteArrayOf(1) + nonce + ct
    }

    /** Opens the dongle's typing payload (test helper mirroring the firmware). */
    fun openTextToType(payload: ByteArray, key: ByteArray, challenge: ByteArray): String {
        require(payload[0] == DIR_TO_DONGLE)
        val nonce = payload.copyOfRange(1, 1 + NONCE_LEN)
        val plain = cipher(Cipher.DECRYPT_MODE, key, nonce, aad(DIR_TO_DONGLE, challenge))
            .doFinal(payload, 1 + NONCE_LEN, payload.size - 1 - NONCE_LEN)
        return String(plain, Charsets.UTF_8)
    }
}
