package com.adman234.clipdongle

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The Bluetooth link to the dongle. Normally it runs only while the app (or a
 * tile's card) is on screen, plus [IDLE_STOP_MS], with no notification. With
 * "Stay connected in the background" it's a foreground service that
 * [PresenceService] starts whenever the dongle is nearby.
 */
class DongleService : LifecycleService(), DongleClient.Listener {
    data class State(val link: Link = Link.OFF, val detail: String = "Not connected")

    sealed interface TypeResult {
        data class Ok(val typed: Int, val skipped: Int) : TypeResult
        data class Failed(val message: String) : TypeResult
    }

    sealed interface LfResult {
        class Ok(val samples: ByteArray) : LfResult
        class Failed(val message: String) : LfResult
    }

    companion object {
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        /** Events from the dongle, e.g. a "Get PC clipboard" that found nothing. */
        val events = MutableStateFlow<Pair<Int, Long>?>(null)

        private const val SLOW_AFTER_MS = 3000L
        /** How long the link stays up after the app leaves the screen. */
        private const val IDLE_STOP_MS = 30_000L
        private const val ATT_NOT_SUPPORTED = 0x06
        private const val ATT_BUSY = 0x80

        @Volatile var instance: DongleService? = null
            private set

        fun start(ctx: Context) {
            val p = Prefs(ctx)
            if (p.address == null || p.bluetoothOff) return
            val intent = Intent(ctx, DongleService::class.java)
            if (p.background) {
                ctx.startForegroundService(intent)
            } else {
                // Only works while the app is on screen, which is the point.
                runCatching { ctx.startService(intent) }
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, DongleService::class.java))
        }

        /** Start the service if needed and wait up to [timeoutMs] for a ready link. */
        suspend fun ready(ctx: Context, timeoutMs: Long): DongleService? {
            if (state.value.link != Link.READY) start(ctx)
            withTimeoutOrNull(timeoutMs) { state.first { it.link == Link.READY } }
            return instance?.takeIf { state.value.link == Link.READY }
        }
    }

    private var client: DongleClient? = null
    private val assembler = InboxAssembler()
    private val sendLock = Mutex()
    @Volatile private var statusSink: Channel<TyperStatus>? = null
    private val lfLock = Mutex()
    @Volatile private var lfSink: Channel<ByteArray>? = null

    private var foreground = false
    private var idleStop: Job? = null

    /** Without background mode, disconnect a little after the app leaves the screen. */
    private val appVisibility = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> idleStop?.cancel()
            Lifecycle.Event.ON_STOP -> if (!Prefs(this).background) stopWhenIdle()
            else -> {}
        }
    }

    private fun stopWhenIdle() {
        idleStop?.cancel()
        idleStop = lifecycleScope.launch {
            delay(IDLE_STOP_MS)
            stopSelf()
        }
    }

    // Fast connection interval only while data moves (main thread only).
    private var fastLink = false
    private var slowDown: Job? = null

    /** Speed the link up now; it slows down again [SLOW_AFTER_MS] after the last call. */
    private fun boost() {
        lifecycleScope.launch {
            slowDown?.cancel()
            if (!fastLink) {
                fastLink = true
                client?.fast(true)
            }
            slowDown = lifecycleScope.launch {
                delay(SLOW_AFTER_MS)
                fastLink = false
                client?.fast(false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Notify.createChannels(this)
        instance = this
        ProcessLifecycleOwner.get().lifecycle.addObserver(appVisibility)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val prefs = Prefs(this)
        if (prefs.background) {
            // Also refreshes the notification when it's already showing.
            foreground = runCatching {
                startForeground(
                    Notify.ID_CONNECTION,
                    Notify.connection(this, _state.value.detail),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            }.isSuccess
        } else {
            if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            val onScreen = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            if (!onScreen) stopWhenIdle()
        }
        val address = prefs.address
        if (address == null) {
            stopSelf()
        } else if (client == null) {
            client = DongleClient(this, address, lifecycleScope, this).also { it.connect(auto = false) }
        }
        return if (prefs.background) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(appVisibility)
        client?.close()
        client = null
        instance = null
        _state.value = State()
        super.onDestroy()
    }

    override fun onLink(link: Link, detail: String) {
        _state.value = State(link, detail)
        if (foreground) Notify.updateConnection(this, detail)
        if (link == Link.READY) {
            lifecycleScope.launch { afterReady() }
        } else {
            lifecycleScope.launch {
                slowDown?.cancel()
                fastLink = false
            }
        }
    }

    private suspend fun afterReady() {
        val prefs = Prefs(this)
        val c = client ?: return
        c.write(Protocol.delay(prefs.typingDelay))
        if (prefs.keySentTo != prefs.address) {
            if (c.write(Protocol.nfcKey(prefs.nfcKey)) == 0) prefs.keySentTo = prefs.address
        }
        // Idle link: slow interval, so the radios sleep between connection events.
        if (!fastLink) c.fast(false)
        // NFC only: Bluetooth was just for handing over the key.
        if (prefs.bluetoothOff) stopSelf()
    }

    override fun onStatus(status: TyperStatus) {
        statusSink?.trySend(status)
    }

    override fun onInbox(frame: ByteArray) {
        boost()
        if (frame.isNotEmpty() && (frame[0].toInt() == Protocol.FRAME_LF_DATA || frame[0].toInt() == Protocol.FRAME_LF_DONE)) {
            lfSink?.trySend(frame)
            return
        }
        when (val r = assembler.feed(frame)) {
            is InboxAssembler.Result.File -> lifecycleScope.launch {
                if (r.file.crcOk) {
                    client?.write(Protocol.ack(r.file.id))
                    Deliver.handle(this@DongleService, r.file.name, r.file.bytes, "Bluetooth")
                } else {
                    // No ACK: the dongle keeps the file and sends it again later.
                    Notify.problem(this@DongleService, "Transfer failed", "${r.file.name} arrived damaged. Retrying.")
                }
            }
            is InboxAssembler.Result.Event -> {
                events.value = r.code to System.currentTimeMillis()
                if (r.code == Protocol.EV_GRAB_NO_FILE) {
                    Notify.problem(
                        this, "Couldn't get the PC clipboard",
                        "The PC may block the Run dialog or PowerShell, or the clipboard was empty. " +
                            "Save the text onto the CLIPDONGLE drive instead (Notepad: Ctrl+V, then Save As).",
                    )
                }
            }
            else -> Unit
        }
    }

    suspend fun setTypingDelay(ms: Int) {
        client?.write(Protocol.delay(ms))
    }

    /** Type [text] on the PC. [onStatus] gets progress updates. */
    suspend fun typeText(text: String, onStatus: (TyperStatus) -> Unit = {}): TypeResult = sendLock.withLock {
        val c = client ?: return TypeResult.Failed("Not connected")
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty()) return TypeResult.Failed("Nothing to type")
        if (bytes.size > Protocol.MAX_TEXT) {
            return TypeResult.Failed("Too long: ${bytes.size} bytes, the dongle takes up to ${Protocol.MAX_TEXT}")
        }
        val sink = Channel<TyperStatus>(Channel.UNLIMITED)
        statusSink = sink
        try {
            boost()
            var st = c.write(Protocol.begin(bytes.size))
            if (st != 0) return TypeResult.Failed(Protocol.errorText(st))
            val chunk = c.mtu - 3 - 1
            var i = 0
            while (i < bytes.size) {
                boost()
                st = c.write(Protocol.data(bytes.copyOfRange(i, minOf(i + chunk, bytes.size))))
                if (st != 0) return TypeResult.Failed(Protocol.errorText(st))
                i += chunk
            }
            st = c.write(Protocol.commit())
            if (st != 0) return TypeResult.Failed(Protocol.errorText(st))

            val limit = 30_000L + text.length * 120L
            val last = withTimeoutOrNull(limit) {
                for (s in sink) {
                    onStatus(s)
                    if (s.finished) return@withTimeoutOrNull s
                }
                null
            } ?: return TypeResult.Failed("No answer from the dongle")
            return if (last.state == TyperStatus.DONE) {
                TypeResult.Ok(last.typed, last.skipped)
            } else {
                TypeResult.Failed(last.errorText())
            }
        } finally {
            statusSink = null
            sink.close()
        }
    }

    /** Record the signal of the 125 kHz card on the dongle. */
    suspend fun lfRead(): LfResult = lf(Protocol.OP_LFREAD, Protocol.lfRead())

    /** Send commands to the 125 kHz card on the dongle, see [Keycard.writeCommand]. */
    suspend fun lfSend(command: ByteArray): LfResult = lf(Protocol.OP_LFSEND, Protocol.lfSend(command))

    private suspend fun lf(op: Int, bytes: ByteArray): LfResult = lfLock.withLock {
        val c = client ?: return LfResult.Failed("Not connected")
        val sink = Channel<ByteArray>(Channel.UNLIMITED)
        lfSink = sink
        try {
            boost()
            var st = c.write(bytes)
            var tries = 0
            while (st == ATT_BUSY && tries++ < 10) { // still finishing one that was cancelled
                delay(300)
                st = c.write(bytes)
            }
            when (st) {
                0 -> Unit
                ATT_NOT_SUPPORTED -> return LfResult.Failed(
                    "The dongle's firmware can't use cards yet. Update it. (Only the Chameleon Ultra has a card reader.)",
                )
                ATT_BUSY -> return LfResult.Failed("The dongle is busy with a card")
                else -> return LfResult.Failed(Protocol.errorText(st))
            }
            val assembler = LfAssembler()
            withTimeoutOrNull(8_000) {
                for (frame in sink) {
                    val done = assembler.feed(frame)
                    if (done == null || done.op != op) continue
                    return@withTimeoutOrNull when (done.error) {
                        0 -> LfResult.Ok(done.samples)
                        LfAssembler.INCOMPLETE -> LfResult.Ok(ByteArray(0)) // worth another try
                        else -> LfResult.Failed("The dongle's card reader failed (error ${done.error})")
                    }
                }
                null
            } ?: LfResult.Failed("No answer from the dongle")
        } finally {
            lfSink = null
            sink.close()
        }
    }

    suspend fun abort() {
        client?.write(Protocol.abort())
    }

    /** Ask the dongle to save the PC's clipboard onto its drive. Returns null or an error. */
    suspend fun grab(): String? {
        val prefs = Prefs(this)
        var flags = 0
        if (prefs.grabCopyFirst) flags = flags or Protocol.GRAB_COPY_FIRST
        if (prefs.grabClearPc) flags = flags or Protocol.GRAB_CLEAR_AFTER
        val st = client?.write(Protocol.grab(flags)) ?: return "Not connected"
        return if (st == 0) null else Protocol.errorText(st)
    }
}
