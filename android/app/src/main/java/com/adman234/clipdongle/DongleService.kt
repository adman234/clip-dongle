package com.adman234.clipdongle

import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.lifecycle.LifecycleService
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
 * Keeps the Bluetooth link to the dongle while it's around (started by
 * [PresenceService] when the dongle appears, or by the app).
 */
class DongleService : LifecycleService(), DongleClient.Listener {
    data class State(val link: Link = Link.OFF, val detail: String = "Not connected")

    sealed interface TypeResult {
        data class Ok(val typed: Int, val skipped: Int) : TypeResult
        data class Failed(val message: String) : TypeResult
    }

    companion object {
        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        /** Events from the dongle, e.g. a "Get PC clipboard" that found nothing. */
        val events = MutableStateFlow<Pair<Int, Long>?>(null)

        private const val SLOW_AFTER_MS = 3000L

        @Volatile var instance: DongleService? = null
            private set

        fun start(ctx: Context) {
            val p = Prefs(ctx)
            if (p.address != null && !p.bluetoothOff) {
                ctx.startForegroundService(Intent(ctx, DongleService::class.java))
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
        startForeground(
            Notify.ID_CONNECTION,
            Notify.connection(this, "Looking for your dongle"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val address = Prefs(this).address
        if (address == null) {
            stopSelf()
        } else if (client == null) {
            client = DongleClient(this, address, lifecycleScope, this).also { it.connect(auto = false) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        client?.close()
        client = null
        instance = null
        _state.value = State()
        super.onDestroy()
    }

    override fun onLink(link: Link, detail: String) {
        _state.value = State(link, detail)
        Notify.updateConnection(this, detail)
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
