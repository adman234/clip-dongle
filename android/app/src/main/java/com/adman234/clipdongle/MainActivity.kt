package com.adman234.clipdongle

import android.provider.Settings
import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Notify.createChannels(this)
        // Older versions watched for the dongle always; now only in background mode.
        Pairing.observe(this, Prefs(this).background)
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { MainScreen() } } }
    }

    override fun onStart() {
        super.onStart()
        DongleService.start(this)
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** A card that shows only its title until tapped. */
@Composable
private fun FoldingSection(title: String, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable { open = !open },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Settings, contentDescription = null)
                Text(title, Modifier.padding(start = 8.dp).weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(
                    if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (open) "Hide $title" else "Show $title",
                )
            }
            if (open) content()
        }
    }
}

@Composable
private fun SettingSwitch(
    label: String,
    detail: String,
    value: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = value, onCheckedChange = onChange, enabled = enabled)
    }
}

private fun displayName(ctx: Context, uri: Uri): String =
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment ?: "file"

private fun addTile(ctx: Context, cls: Class<*>, label: String, icon: Int) {
    ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
        ComponentName(ctx, cls), label, Icon.createWithResource(ctx, icon),
        ctx.mainExecutor,
    ) { }
}

@Composable
private fun MainScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { Prefs(ctx) }
    val state by DongleService.state.collectAsStateWithLifecycle()
    val last by Deliver.last.collectAsStateWithLifecycle()
    var address by remember { mutableStateOf(prefs.address) }
    var pairNote by remember { mutableStateOf("") }
    var showClaude by remember { mutableStateOf(prefs.showClaude) }
    var nfcOnly by remember { mutableStateOf(prefs.nfcOnly) }
    // Re-read when the link changes: the key is handed over once it's ready.
    val nfcReady = remember(state.link, address) { prefs.nfcReady }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        DongleService.start(ctx)
    }
    LaunchedEffect(Unit) {
        permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS))
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }

    var typed by remember { mutableStateOf("") }
    var hidden by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf<Pair<String, String?>?>(null) }
    var showLast by remember { mutableStateOf(false) }
    val openFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val name = displayName(ctx, uri)
                val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                imported = name to bytes?.let { Converter.toText(ctx, name, it) }
            }
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Clip Dongle", style = MaterialTheme.typography.headlineMedium)

        Section("Dongle") {
            Text(
                when {
                    address == null -> "Not paired"
                    nfcOnly && nfcReady -> "NFC only: tap the phone on the dongle"
                    else -> state.detail
                },
            )
            if (pairNote.isNotEmpty()) {
                Text(pairNote, style = MaterialTheme.typography.bodySmall)
            } else if (address == null || state.link == Link.UNPAIRED) {
                Text(
                    "To pair: plug the dongle into a PC. ${Pairing.HOLD_A} " +
                        "(Or press Caps Lock 5 times on that PC.)",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    pairNote = "Pick ClipDongle in the list. It only accepts pairing for 2 minutes " +
                        "after you hold its button A for 2 seconds (light blinks purple)."
                    Pairing.start(ctx, { picker.launch(IntentSenderRequest.Builder(it).build()) }) { msg ->
                        address = prefs.address
                        pairNote = msg
                    }
                }) { Text(if (address == null) "Pair" else "Pair again") }
                if (state.link == Link.UNPAIRED) {
                    OutlinedButton(onClick = {
                        ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    }) { Text("Bluetooth settings") }
                }
                if (address != null) {
                    OutlinedButton(onClick = {
                        Pairing.forget(ctx)
                        address = null
                        pairNote = "Forgotten. Now also forget ClipDongle in Android's Bluetooth settings, or pairing again won't work."
                    }) { Text("Forget") }
                }
            }
        }

        Section("Type on the PC") {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                label = { Text(if (hidden) "Password or key" else "Text") },
                visualTransformation = if (hidden) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
                minLines = if (hidden) 1 else 3,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = hidden, onCheckedChange = { hidden = it })
                Text("  Hide (password)", Modifier.weight(1f))
                Button(enabled = typed.isNotEmpty(), onClick = {
                    SendActivity.typeText(ctx, typed, hidden)
                    if (hidden) typed = ""
                }) { Text("Type it") }
            }
            Text(
                "Quickest: copy something (in Claude, Bitwarden, anywhere), then tap the Type clipboard tile. " +
                    "Or select text and pick Type on PC from the menu, or Share to Clip Dongle.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Section("From the PC") {
            FilledTonalButton(onClick = {
                ctx.startActivity(Intent(ctx, SendActivity::class.java).setAction(SendActivity.ACTION_GRAB))
            }, modifier = Modifier.fillMaxWidth()) { Text("Get PC clipboard") }
            Text(
                "Select or copy text on the PC first. Or save/drag any file onto the CLIPDONGLE drive: " +
                    "it lands on your clipboard as text.",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { ctx.startActivity(Intent(ctx, CameraActivity::class.java)) }) {
                    Text("Read screen (camera)")
                }
                OutlinedButton(onClick = { openFile.launch(arrayOf("*/*")) }) { Text("Import file") }
            }
        }

        Section("Keycards") {
            FilledTonalButton(onClick = {
                ctx.startActivity(Intent(ctx, KeycardActivity::class.java))
            }, modifier = Modifier.fillMaxWidth()) { Text("Flash keycards") }
            Text(
                "Read and write 125 kHz T5577 cards held against the Chameleon.",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        imported?.let { (name, text) ->
            Section("Imported: $name") {
                if (text == null) {
                    Text("Couldn't read it as text.")
                } else {
                    Text(text.take(400) + if (text.length > 400) "…" else "", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { Clip.copy(ctx, name, text, false, 0); imported = null }) { Text("Copy") }
                        OutlinedButton(onClick = { SendActivity.typeText(ctx, text, false) }) { Text("Type on PC") }
                        if (showClaude) {
                            OutlinedButton(onClick = { Share.start(ctx, Share.toClaude(ctx, Share.text(text))) }) { Text("Claude") }
                        }
                    }
                }
                TextButton(onClick = { imported = null }) { Text("Dismiss") }
            }
        }

        last?.let { r ->
            Section("Last from the PC") {
                Text("${r.name} via ${r.via}, ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(r.at))}")
                when {
                    r.text == null -> Text("Not text. Share it to open or save it.")
                    r.sensitive && !showLast -> TextButton(onClick = { showLast = true }) { Text("Show text") }
                    else -> Text(r.text.take(600), style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    r.text?.let { t ->
                        Button(onClick = { Clip.copy(ctx, "From PC", t, r.sensitive, prefs.clearClipSeconds) }) { Text("Copy") }
                    }
                    if (showClaude) {
                        OutlinedButton(onClick = { Share.start(ctx, Share.toClaude(ctx, r)) }) { Text("Send to Claude") }
                    }
                    OutlinedButton(onClick = { Share.start(ctx, Share.chooser(ctx, r)) }) { Text("Share") }
                }
            }
        }

        FoldingSection("Settings") {
            var copyFirst by remember { mutableStateOf(prefs.grabCopyFirst) }
            var clearPc by remember { mutableStateOf(prefs.grabClearPc) }
            var sensitive by remember { mutableStateOf(prefs.receivedSensitive) }
            var clearAfter by remember { mutableStateOf(prefs.clearAfterTyping) }
            var autoClear by remember { mutableStateOf(prefs.clearClipSeconds > 0) }
            var delayMs by remember { mutableFloatStateOf(prefs.typingDelay.toFloat()) }
            var notifyCopied by remember { mutableStateOf(prefs.notifyCopied) }

            SettingSwitch(
                "NFC only (no Bluetooth)",
                if (nfcReady || nfcOnly) {
                    "No background connection or notification. Send text by tapping the phone on the dongle " +
                        "(up to about ${NfcCodec.MAX_WRITE_TEXT} characters); small files from the drive come back the same way. " +
                        "Get PC clipboard and bigger files need Bluetooth."
                } else {
                    "Available once the phone has connected to the dongle over Bluetooth (that hands over the NFC key)."
                },
                nfcOnly,
                enabled = nfcReady || nfcOnly,
            ) {
                nfcOnly = it; prefs.nfcOnly = it
                if (prefs.bluetoothOff) DongleService.stop(ctx) else DongleService.start(ctx)
            }
            var background by remember { mutableStateOf(prefs.background) }
            SettingSwitch(
                "Stay connected in the background",
                "Text and files from the PC arrive even while the app is closed, but Android then shows a " +
                    "notification. Off: the phone connects only while the app or a tile is in use, and files " +
                    "saved to the drive wait there until then.",
                background,
                enabled = !nfcOnly,
            ) {
                background = it; prefs.background = it
                Pairing.observe(ctx, it)
                DongleService.start(ctx)
            }
            HorizontalDivider()

            SettingSwitch("Copy the PC selection first", "Get PC clipboard presses Ctrl+C before saving. Avoid in terminals.", copyFirst) {
                copyFirst = it; prefs.grabCopyFirst = it
            }
            SettingSwitch("Clear the PC clipboard after", "So a password doesn't stay on the public PC.", clearPc) {
                clearPc = it; prefs.grabClearPc = it
            }
            HorizontalDivider()
            SettingSwitch("Treat text from the PC as sensitive", "Hidden in clipboard previews and notifications.", sensitive) {
                sensitive = it; prefs.receivedSensitive = it
            }
            SettingSwitch("Clear sensitive clipboard after 60 s", "Applies to text from the PC.", autoClear) {
                autoClear = it; prefs.clearClipSeconds = if (it) 60 else 0
            }
            SettingSwitch("Clear the phone clipboard after typing a password", "When the copied text was marked sensitive (password managers do this).", clearAfter) {
                clearAfter = it; prefs.clearAfterTyping = it
            }
            HorizontalDivider()
            SettingSwitch("Notify when text arrives from the PC", "Files from the PC always show a notification.", notifyCopied) {
                notifyCopied = it; prefs.notifyCopied = it
            }
            SettingSwitch("Show Send to Claude buttons", "In the app, the camera reader and notifications.", showClaude) {
                showClaude = it; prefs.showClaude = it
            }
            HorizontalDivider()
            Text("Typing delay: ${delayMs.toInt()} ms per key (raise it if a PC drops characters)")
            Slider(
                value = delayMs,
                onValueChange = { delayMs = it },
                valueRange = 1f..50f,
                onValueChangeFinished = {
                    prefs.typingDelay = delayMs.toInt()
                    scope.launch { DongleService.instance?.setTypingDelay(delayMs.toInt()) }
                },
            )
            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { addTile(ctx, TypeTile::class.java, "Type clipboard", R.drawable.ic_tile_send) }) { Text("Add Type tile") }
                OutlinedButton(onClick = { addTile(ctx, GrabTile::class.java, "Get PC clipboard", R.drawable.ic_tile_receive) }) { Text("Add Get tile") }
            }
        }
    }
}
