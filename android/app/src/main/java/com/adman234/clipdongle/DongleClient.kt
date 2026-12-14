package com.adman234.clipdongle

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** UNPAIRED: the link keeps failing before it is encrypted; the user has to pair again. */
enum class Link { OFF, CONNECTING, CONNECTED, READY, UNPAIRED }

/**
 * GATT client for the dongle: one operation at a time, reconnects by itself.
 * READY means encrypted (bonded) and subscribed to Status and Inbox.
 */
@SuppressLint("MissingPermission")
class DongleClient(
    private val ctx: Context,
    private val address: String,
    private val scope: CoroutineScope,
    private val listener: Listener,
) {
    interface Listener {
        fun onLink(link: Link, detail: String)
        fun onStatus(status: TyperStatus)
        fun onInbox(frame: ByteArray)
    }

    private val adapter = ctx.getSystemService(BluetoothManager::class.java).adapter
    private val mutex = Mutex()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var pending: CompletableDeferred<Int>? = null
    @Volatile private var closed = false
    @Volatile var mtu = 23
        private set

    // Connections that dropped before setup finished, in a row. The dongle drops a
    // link that isn't encrypted within 10 s, so this means the pairing is broken.
    @Volatile private var readyThisLink = false
    @Volatile private var failedSetups = 0
    @Volatile private var gaveUp = false

    private fun unpairedText(): String =
        if (adapter.getRemoteDevice(address).bondState == BluetoothDevice.BOND_BONDED) {
            "The dongle has forgotten this phone. In Bluetooth settings, forget ClipDongle. Then: ${Pairing.HOLD_A}"
        } else {
            "Not paired with the dongle. ${Pairing.HOLD_A}"
        }

    fun connect(auto: Boolean) {
        if (closed || gaveUp) return
        readyThisLink = false
        val device = adapter.getRemoteDevice(address)
        listener.onLink(Link.CONNECTING, if (auto) "Waiting for the dongle" else "Connecting")
        gatt = device.connectGatt(ctx, auto, callback, BluetoothDevice.TRANSPORT_LE)
    }

    fun close() {
        closed = true
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        pending?.complete(-1)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onLink(Link.CONNECTED, "Setting up")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                pending?.complete(-1)
                g.close()
                if (gatt === g) gatt = null
                if (gaveUp) return // keep showing UNPAIRED
                if (!readyThisLink && !closed) failedSetups++
                if (failedSetups >= 3) {
                    gaveUp = true
                    listener.onLink(Link.UNPAIRED, unpairedText())
                    return
                }
                listener.onLink(Link.OFF, "Not connected")
                if (!closed) {
                    scope.launch {
                        delay(1000)
                        // autoConnect: the phone's Bluetooth chip watches for the dongle.
                        if (!closed && gatt == null) connect(auto = true)
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            scope.launch { setup(g) }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            this@DongleClient.mtu = mtu
            pending?.complete(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pending?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pending?.complete(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            when (c.uuid) {
                Protocol.STATUS -> TyperStatus.parse(value)?.let(listener::onStatus)
                Protocol.INBOX -> listener.onInbox(value)
            }
        }
    }

    /** Run one GATT operation and wait for its callback. Returns the GATT status, or negative. */
    private suspend fun op(timeoutMs: Long = 15_000, start: (BluetoothGatt) -> Boolean): Int = mutex.withLock {
        val g = gatt ?: return -1
        val done = CompletableDeferred<Int>()
        pending = done
        if (!start(g)) {
            pending = null
            return -2
        }
        withTimeoutOrNull(timeoutMs) { done.await() } ?: -3
    }

    private suspend fun setup(g: BluetoothGatt) {
        val svc = g.getService(Protocol.SERVICE)
        if (svc == null) {
            listener.onLink(Link.CONNECTED, "This isn't a Clip Dongle")
            return
        }
        op { it.requestMtu(247) }
        for (uuid in listOf(Protocol.STATUS, Protocol.INBOX)) {
            val ch = svc.getCharacteristic(uuid) ?: run {
                listener.onLink(Link.CONNECTED, "Dongle firmware is too old")
                return
            }
            g.setCharacteristicNotification(ch, true)
            val ccc = ch.getDescriptor(Protocol.CCC)
            // These writes need an encrypted link: Android encrypts, or pairs the first time.
            var st = -1
            for (attempt in 0 until 3) {
                st = op(timeoutMs = 40_000) {
                    it.writeDescriptor(ccc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                        BluetoothStatusCodes.SUCCESS
                }
                if (st == 0) break
                delay(1500)
            }
            if (st != 0) {
                gaveUp = true
                listener.onLink(Link.UNPAIRED, unpairedText())
                g.disconnect()
                return
            }
        }
        readyThisLink = true
        failedSetups = 0
        listener.onLink(Link.READY, "Connected")
    }

    /**
     * Connection interval: fast (about 15 ms) while data moves, slow (about 100 ms) when
     * idle, so the radio sleeps between events. Queued after any running operation.
     */
    suspend fun fast(on: Boolean) {
        mutex.withLock {
            gatt?.requestConnectionPriority(
                if (on) BluetoothGatt.CONNECTION_PRIORITY_HIGH else BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER,
            )
        }
    }

    /** Write to Control. Returns 0 or the dongle's error (see [Protocol.errorText]). */
    suspend fun write(bytes: ByteArray): Int {
        val ch = gatt?.getService(Protocol.SERVICE)?.getCharacteristic(Protocol.CONTROL) ?: return -1
        return op {
            it.writeCharacteristic(ch, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                BluetoothStatusCodes.SUCCESS
        }
    }
}
