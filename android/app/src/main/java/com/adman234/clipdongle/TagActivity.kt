package com.adman234.clipdongle

import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * NFC: opened by Android when the phone touches the dongle (the tag has an
 * Android Application Record), to receive what the PC saved on the drive. With
 * [EXTRA_WRITE_TEXT] it waits for a tap and sends that text to be typed.
 */
class TagActivity : ComponentActivity(), NfcAdapter.ReaderCallback {
    companion object {
        const val EXTRA_WRITE_TEXT = "write_text"
    }

    private var title by mutableStateOf("Clip Dongle")
    private var detail by mutableStateOf("")
    private var toWrite: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppTheme { BottomCard(title, detail, onClose = { finish() }) } }
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent) {
        toWrite = intent.getStringExtra(EXTRA_WRITE_TEXT)
        if (toWrite != null) {
            title = "Hold the phone against the dongle"
            detail = "Keep it there until this says it's done."
            return
        }
        if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
            val messages = intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            val payload = messages?.firstOrNull()?.let { ourPayload(it) }
            if (payload == null) {
                title = "Not a Clip Dongle tag"
            } else {
                read(payload, closeAfter = true)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (toWrite != null) {
            NfcAdapter.getDefaultAdapter(this)?.enableReaderMode(
                this, this, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B, null,
            )
        }
    }

    override fun onPause() {
        NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
        super.onPause()
    }

    private fun ourPayload(msg: NdefMessage): ByteArray? = msg.records.firstOrNull {
        it.tnf == NdefRecord.TNF_MIME_MEDIA && String(it.type, Charsets.US_ASCII) == NfcCodec.MIME_TYPE
    }?.payload

    /** Show (and deliver) what the dongle's tag holds. Returns its challenge. */
    private fun read(payload: ByteArray, closeAfter: Boolean): ByteArray? {
        val prefs = Prefs(this)
        val key = if (prefs.hasNfcKey) prefs.nfcKey else null
        return when (val st = NfcCodec.parseTag(payload, key)) {
            NfcCodec.TagState.NotSetUp -> {
                title = "This dongle isn't set up for NFC yet"
                detail = "Connect it over Bluetooth once: the app gives it its key."
                null
            }
            is NfcCodec.TagState.Bad -> {
                title = "Couldn't read the dongle"
                detail = st.why
                null
            }
            is NfcCodec.TagState.Ready -> {
                val file = st.file
                if (file != null) {
                    lifecycleScope.launch {
                        val r = Deliver.handle(this@TagActivity, file.first, file.second, "NFC")
                        if (toWrite == null) {
                            title = if (r.text != null) "Copied to your clipboard" else "Got ${r.name}"
                            detail = if (r.sensitive || r.text == null) r.name else r.text.take(120)
                            if (closeAfter) {
                                delay(1500)
                                finish()
                            }
                        }
                    }
                } else if (toWrite == null) {
                    title = "Nothing waiting on the dongle"
                    detail = "Save a file onto the CLIPDONGLE drive on the PC first."
                }
                st.challenge
            }
        }
    }

    override fun onTagDiscovered(tag: Tag) {
        val text = toWrite ?: return
        val ndef = Ndef.get(tag)
        if (ndef == null) {
            runOnUiThread { title = "That isn't the dongle" }
            return
        }
        val error = try {
            ndef.connect()
            val current = ndef.cachedNdefMessage ?: ndef.ndefMessage
            val payload = current?.let { ourPayload(it) }
            if (payload == null) {
                "That isn't a Clip Dongle"
            } else {
                var challenge: ByteArray? = null
                runOnUiThreadBlocking { challenge = read(payload, closeAfter = false) }
                val c = challenge
                // read() has already said what's wrong.
                if (c == null) return
                val out = NfcCodec.textToType(text, Prefs(this).nfcKey, c)
                ndef.writeNdefMessage(NdefMessage(NdefRecord.createMime(NfcCodec.MIME_TYPE, out)))
                null
            }
        } catch (e: Exception) {
            "Lost the tag: hold it still and try again"
        } finally {
            runCatching { ndef.close() }
        }
        lifecycleScope.launch {
            if (error != null) {
                title = error
                detail = ""
            } else {
                toWrite = null
                title = "Sent: the dongle is typing it"
                detail = ""
                withContext(Dispatchers.Main) { delay(1500) }
                finish()
            }
        }
    }

    private fun runOnUiThreadBlocking(block: () -> Unit) {
        val lock = Object()
        var done = false
        runOnUiThread {
            block()
            synchronized(lock) {
                done = true
                lock.notifyAll()
            }
        }
        synchronized(lock) { while (!done) lock.wait(2000) }
    }
}
