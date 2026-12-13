package com.adman234.clipdongle

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Sends text to the PC: from the "Type clipboard" tile, the share sheet, the
 * "Type on PC" entry in the text selection menu, or the app. Also runs
 * "Get PC clipboard" for its tile. Bluetooth first; NFC tap if not connected.
 */
class SendActivity : ComponentActivity() {
    companion object {
        const val ACTION_TYPE_CLIPBOARD = "com.adman234.clipdongle.TYPE_CLIPBOARD"
        const val ACTION_GRAB = "com.adman234.clipdongle.GRAB"
        const val EXTRA_SENSITIVE = "sensitive"

        fun typeText(ctx: Context, text: String, sensitive: Boolean) = ctx.startActivity(
            Intent(ctx, SendActivity::class.java)
                .putExtra(Intent.EXTRA_TEXT, text)
                .putExtra(EXTRA_SENSITIVE, sensitive)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private var title by mutableStateOf("Clip Dongle")
    private var detail by mutableStateOf("")
    private var offerNfc by mutableStateOf<String?>(null)
    private var waitingForClipboard = false
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                BottomCard(title, detail, onClose = { finish() }) {
                    offerNfc?.let { text ->
                        TextButton(onClick = { openTag(text) }) { Text("Tap instead (NFC)") }
                    }
                }
            }
        }
        if (savedInstanceState != null) return
        when (intent.action) {
            ACTION_TYPE_CLIPBOARD -> {
                // Android only lets the app with focus read the clipboard.
                title = "Reading clipboard…"
                waitingForClipboard = true
            }
            ACTION_GRAB -> grab()
            Intent.ACTION_PROCESS_TEXT ->
                send(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(), false)
            Intent.ACTION_SEND -> {
                val stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                if (stream != null) sendFile(stream) else send(intent.getStringExtra(Intent.EXTRA_TEXT), false)
            }
            else -> send(intent.getStringExtra(Intent.EXTRA_TEXT), intent.getBooleanExtra(EXTRA_SENSITIVE, false))
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && waitingForClipboard) {
            waitingForClipboard = false
            val clip = Clip.read(this)
            if (clip == null || clip.first.isEmpty()) {
                title = "The clipboard is empty"
            } else {
                send(clip.first, clip.second, fromClipboard = true)
            }
        }
    }

    private fun sendFile(uri: Uri) {
        title = "Reading file…"
        lifecycleScope.launch {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "file"
            val bytes = runCatching { contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            val text = bytes?.let { Converter.toText(this@SendActivity, name, it) }
            if (text == null) title = "Couldn't read that file as text" else send(text, false)
        }
    }

    private fun send(text: String?, sensitive: Boolean, fromClipboard: Boolean = false) {
        if (started) return
        started = true
        if (text.isNullOrEmpty()) {
            title = "Nothing to type"
            return
        }
        val prefs = Prefs(this)
        if (prefs.address == null) {
            title = "No dongle paired"
            detail = "Open Clip Dongle and pair it first."
            return
        }
        if (prefs.bluetoothOff) {
            tapOnly(text)
            return
        }
        title = "Connecting…"
        detail = if (sensitive) "" else text.take(80)
        lifecycleScope.launch {
            val svc = DongleService.ready(this@SendActivity, 6000)
            if (svc == null) {
                notConnected(text)
                return@launch
            }
            title = "Typing on the PC…"
            val result = svc.typeText(text) { st ->
                if (st.state == TyperStatus.TYPING) detail = "${st.typed} characters"
            }
            when (result) {
                is DongleService.TypeResult.Ok -> {
                    title = "Typed ${result.typed} characters"
                    detail = if (result.skipped > 0) {
                        "${result.skipped} couldn't be typed on a US keyboard and were skipped."
                    } else ""
                    if (sensitive && fromClipboard && prefs.clearAfterTyping) {
                        Clip.clear(this@SendActivity)
                        detail = (detail + " Cleared the clipboard.").trim()
                    }
                    delay(if (result.skipped > 0) 4000 else 1200)
                    finish()
                }
                is DongleService.TypeResult.Failed -> {
                    title = "Couldn't type it"
                    detail = result.message
                }
            }
        }
    }

    private fun notConnected(text: String) {
        val nfc = NfcAdapter.getDefaultAdapter(this)
        title = "The dongle isn't connected"
        if (nfc != null && nfc.isEnabled && text.toByteArray().size <= NfcCodec.MAX_WRITE_TEXT) {
            detail = "Is it plugged in and nearby? You can also tap the phone on it."
            offerNfc = text
        } else {
            detail = "Is it plugged in and nearby, with Bluetooth on?"
        }
    }

    /** NFC only is on: go straight to the tap. */
    private fun tapOnly(text: String) {
        val nfc = NfcAdapter.getDefaultAdapter(this)
        when {
            nfc == null || !nfc.isEnabled -> {
                title = "Turn NFC on"
                detail = "Clip Dongle is set to NFC only, so it sends by tapping the phone on the dongle."
            }
            text.toByteArray().size > NfcCodec.MAX_WRITE_TEXT -> {
                title = "Too long to send by tap"
                detail = "A tap carries up to about ${NfcCodec.MAX_WRITE_TEXT} characters. " +
                    "To send this, turn off NFC only in Clip Dongle's settings."
            }
            else -> openTag(text)
        }
    }

    private fun openTag(text: String) {
        startActivity(Intent(this, TagActivity::class.java).putExtra(TagActivity.EXTRA_WRITE_TEXT, text))
        finish()
    }

    private fun grab() {
        if (Prefs(this).bluetoothOff) {
            title = "This needs Bluetooth"
            detail = "Clip Dongle is set to NFC only. Instead, save the text onto the CLIPDONGLE drive " +
                "and tap the phone on the dongle. Or turn off NFC only in the settings."
            return
        }
        title = "Getting the PC clipboard…"
        detail = "The dongle opens Run on the PC and saves the clipboard to its drive."
        lifecycleScope.launch {
            val svc = DongleService.ready(this@SendActivity, 6000)
            if (svc == null) {
                title = "The dongle isn't connected"
                detail = "Is it plugged in and nearby?"
                return@launch
            }
            val before = Deliver.last.value?.at ?: 0L
            svc.grab()?.let {
                title = "Couldn't start"
                detail = it
                return@launch
            }
            val outcome = withTimeoutOrNull(20_000) {
                merge(
                    Deliver.last.filterNotNull().map { if (it.at > before) it else null },
                    DongleService.events.drop(1).filterNotNull().map { if (it.first == Protocol.EV_GRAB_NO_FILE) "fail" else null },
                ).first { it != null }
            }
            when (outcome) {
                is Deliver.Received -> {
                    title = if (outcome.text != null) "Copied to your clipboard" else "Got ${outcome.name}"
                    detail = if (outcome.sensitive || outcome.text == null) outcome.name else outcome.text.take(120)
                    delay(1500)
                    finish()
                }
                else -> {
                    title = "Nothing came back"
                    detail = "The PC may block Run or PowerShell, or the clipboard was empty. " +
                        "Save the text onto the CLIPDONGLE drive instead."
                }
            }
        }
    }
}
