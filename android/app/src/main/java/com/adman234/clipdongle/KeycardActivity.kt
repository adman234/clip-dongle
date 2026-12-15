package com.adman234.clipdongle

import android.content.Intent
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** "Flash keycards": make, read and write 125 kHz T5577 cards with the Chameleon. */
class KeycardActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { KeycardScreen(onClose = { finish() }) } } }
    }

    override fun onStart() {
        super.onStart()
        DongleService.start(this)
    }
}

/** Dots for all but the last 4 characters. */
private val AllButLast4 = VisualTransformation { text ->
    val hide = (text.length - 4).coerceAtLeast(0)
    TransformedText(AnnotatedString("•".repeat(hide) + text.text.drop(hide)), OffsetMapping.Identity)
}

private class CardOutcome(val message: String, val card: Keycard? = null, val signal: ByteArray? = null)

private const val READ_MS = 20_000L
private const val WRITE_MS = 40_000L

/** Keep recording until a card can be read. */
private suspend fun readCard(svc: DongleService): CardOutcome {
    var signal: ByteArray? = null
    return withTimeoutOrNull(READ_MS) {
        while (true) {
            when (val r = svc.lfRead()) {
                is DongleService.LfResult.Failed -> return@withTimeoutOrNull CardOutcome(r.message)
                is DongleService.LfResult.Ok -> {
                    if (r.samples.isNotEmpty()) signal = r.samples
                    val card = withContext(Dispatchers.Default) { Keycard.decode(r.samples) }
                    if (card != null) return@withTimeoutOrNull CardOutcome("Read the card.", card)
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    } ?: CardOutcome(
        "Couldn't read a card. It may be blank, a kind this app doesn't know, or too far from the Chameleon.",
        signal = signal,
    )
}

/** Keep writing until the card reads back right, trying the write timings in turn. */
private suspend fun writeCard(svc: DongleService, card: Keycard): CardOutcome {
    var signal: ByteArray? = null
    var seen: Keycard? = null
    return withTimeoutOrNull(WRITE_MS) {
        var attempt = 0
        while (true) {
            val send = svc.lfSend(card.writeCommand(Keycard.TIMINGS[attempt++ % Keycard.TIMINGS.size]))
            if (send is DongleService.LfResult.Failed) return@withTimeoutOrNull CardOutcome(send.message)
            when (val r = svc.lfRead()) {
                is DongleService.LfResult.Failed -> return@withTimeoutOrNull CardOutcome(r.message)
                is DongleService.LfResult.Ok -> {
                    if (r.samples.isNotEmpty()) signal = r.samples
                    seen = withContext(Dispatchers.Default) { Keycard.decode(r.samples) }
                    if (seen == card) {
                        return@withTimeoutOrNull CardOutcome("Written, and read back to check. You can take the card away.")
                    }
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    } ?: if (seen != null) {
        CardOutcome("The card still holds another number. It may be locked, or not a writable T5577 card.", signal = signal)
    } else {
        CardOutcome(
            "Couldn't write the card, or couldn't read it back. Check that it's a T5577 card, hold it flat and " +
                "still against the Chameleon, and write again.",
            signal = signal,
        )
    }
}

@Composable
private fun KeycardScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var value by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf(CardType.LONG) }
    var shown by rememberSaveable { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var signal by remember { mutableStateOf<ByteArray?>(null) }
    var prompt by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }

    val card = Keycard(type, if (type == CardType.EM4100) value.uppercase() else value)
    val problem = if (value.isEmpty()) null else card.problem()

    fun run(title: String, block: suspend (DongleService) -> CardOutcome) {
        note = ""
        signal = null
        prompt = title
        job = scope.launch {
            val svc = DongleService.ready(ctx, 6000)
            val out = when {
                svc != null -> block(svc)
                Prefs(ctx).bluetoothOff -> CardOutcome("Keycards need Bluetooth. Turn off NFC only in the settings.")
                else -> CardOutcome("The dongle isn't connected. Is it plugged into a PC and nearby?")
            }
            out.card?.let {
                type = it.type
                value = it.value
            }
            note = out.message
            signal = out.signal
            prompt = null
        }
    }

    prompt?.let { title ->
        AlertDialog(
            onDismissRequest = { },
            title = { Text(title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("Hold the card flat against the Chameleon and keep it still until this closes.")
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    job?.cancel()
                    prompt = null
                    note = "Stopped."
                }) { Text("Cancel") }
            },
        )
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Flash keycards", style = MaterialTheme.typography.headlineMedium)

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = type == CardType.LONG, onClick = { type = CardType.LONG }, label = { Text("20 digits") })
            FilterChip(selected = type == CardType.EM4100, onClick = { type = CardType.EM4100 }, label = { Text("Standard (EM4100)") })
        }
        Text(
            if (type == CardType.LONG) {
                "Holds up to ${Keycard.MAX_TEXT} characters in Clip Dongle's own format. Ordinary door readers can't read it."
            } else {
                "Holds 10 digits, 0-9 and A-F. This is what ordinary 125 kHz door readers read."
            },
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text("Card number") },
            singleLine = true,
            isError = problem != null,
            supportingText = problem?.let { { Text(it) } },
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            visualTransformation = if (shown) VisualTransformation.None else AllButLast4,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
            trailingIcon = {
                IconButton(onClick = { shown = !shown }) {
                    Icon(
                        painterResource(if (shown) R.drawable.ic_eye_off else R.drawable.ic_eye),
                        contentDescription = if (shown) "Hide number" else "Show number",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { value = Keycard.generate(type).value; note = "" }) { Text("Generate") }
            OutlinedButton(enabled = value.isNotEmpty(), onClick = {
                Clip.copy(ctx, "Card number", value, true, Prefs(ctx).clearClipSeconds)
            }) { Text("Copy") }
            OutlinedButton(enabled = value.isNotEmpty(), onClick = { SendActivity.typeText(ctx, value, true) }) { Text("Send") }
        }

        HorizontalDivider()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(modifier = Modifier.weight(1f), onClick = { run("Read a card", ::readCard) }) { Text("Read") }
            Button(
                modifier = Modifier.weight(1f),
                enabled = value.isNotEmpty() && problem == null,
                onClick = { run("Write a card") { writeCard(it, card) } },
            ) { Text("Write") }
        }
        if (note.isNotEmpty()) Text(note)
        signal?.let { s ->
            // What the dongle recorded, to find out why a card doesn't work.
            TextButton(onClick = {
                val text = "Clip Dongle card signal (8-bit samples, 32 us apart, base64):\n" + Base64.encodeToString(s, Base64.NO_WRAP)
                Share.start(ctx, Intent.createChooser(Share.text(text), "Card signal"))
            }) { Text("Share signal for troubleshooting") }
        }
        TextButton(onClick = onClose) { Text("Close") }
    }
}
