package com.adman234.clipdongle

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class NfcCodecTest {
    private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
    private val challenge = ByteArray(16) { it.toByte() }

    @Test
    fun readsAFileFromTheTag() {
        val data = "hunter2\n".toByteArray()
        val tag = NfcCodec.dongleTag(key, challenge, "pw.txt", data)
        val st = NfcCodec.parseTag(tag, key) as NfcCodec.TagState.Ready
        assertArrayEquals(challenge, st.challenge)
        assertEquals("pw.txt", st.file!!.first)
        assertArrayEquals(data, st.file!!.second)
    }

    @Test
    fun emptyTagGivesTheChallenge() {
        val st = NfcCodec.parseTag(NfcCodec.dongleTag(key, challenge, null, null), key) as NfcCodec.TagState.Ready
        assertEquals(null, st.file)
        assertArrayEquals(challenge, st.challenge)
    }

    @Test
    fun wrongKeyIsRejected() {
        val tag = NfcCodec.dongleTag(key, challenge, "a", byteArrayOf(1))
        assertTrue(NfcCodec.parseTag(tag, ByteArray(32)) is NfcCodec.TagState.Bad)
    }

    @Test
    fun notSetUp() {
        assertEquals(NfcCodec.TagState.NotSetUp, NfcCodec.parseTag(byteArrayOf(0), key))
    }

    @Test
    fun writeRoundTripAndOldChallengeFails() {
        val payload = NfcCodec.textToType("Pässword!", key, challenge)
        assertEquals("Pässword!", NfcCodec.openTextToType(payload, key, challenge))
        val other = ByteArray(16) { 9 }
        assertTrue(runCatching { NfcCodec.openTextToType(payload, key, other) }.isFailure)
    }
}
