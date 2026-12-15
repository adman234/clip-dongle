package com.adman234.clipdongle

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.Locale

/**
 * Pairing through Android's companion device manager: the system shows the
 * device picker, and later tells [PresenceService] when the dongle is nearby.
 */
object Pairing {
    /** How to open the dongle's pairing window; shown wherever pairing comes up. */
    const val HOLD_A = "Hold button A on the dongle for 2 seconds until its light blinks purple, " +
        "then tap Pair within 2 minutes."

    private const val BOND_TIMEOUT_MS = 45_000L

    private fun cdm(ctx: Context) = ctx.getSystemService(CompanionDeviceManager::class.java)

    /**
     * Pick the dongle, then pair with it. [note] gets each step's message for
     * the user; the last one says whether the dongle accepted.
     */
    fun start(ctx: Context, launch: (IntentSender) -> Unit, note: (String) -> Unit) {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        cdm(ctx).associate(request, ctx.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)

            override fun onAssociationCreated(info: AssociationInfo) {
                val address = info.deviceMacAddress?.toString()?.uppercase(Locale.ROOT)
                if (address == null) {
                    note("The picker returned no device.")
                    return
                }
                adopt(ctx, address, note)
            }

            override fun onFailure(error: CharSequence?) = note(error?.toString() ?: "Pairing cancelled.")
        })
    }

    @SuppressLint("MissingPermission")
    private fun adopt(ctx: Context, address: String, note: (String) -> Unit) {
        DongleService.stop(ctx)
        val device = ctx.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        // The dongle accepts pairing while it has no phone, or for 2 minutes after
        // Caps Lock x5 / holding button A. Apps can't remove an old Android pairing,
        // and createBond() does nothing while one exists, so say so.
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            keep(ctx, address)
            note(
                "Android already had a pairing with this dongle and kept it. If it doesn't connect, " +
                    "forget ClipDongle in Bluetooth settings, then: $HOLD_A",
            )
            return
        }
        val main = Handler(Looper.getMainLooper())
        var finished = false
        lateinit var receiver: BroadcastReceiver
        fun finish(ok: Boolean, msg: String) {
            if (finished) return
            finished = true
            main.removeCallbacksAndMessages(null)
            runCatching { ctx.unregisterReceiver(receiver) }
            if (ok) {
                keep(ctx, address)
            } else {
                forget(ctx)
            }
            note(msg)
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (d?.address?.uppercase(Locale.ROOT) != address) return
                when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                    BluetoothDevice.BOND_BONDED -> finish(true, "Paired.")
                    BluetoothDevice.BOND_NONE -> finish(false, "The dongle refused to pair. $HOLD_A")
                }
            }
        }
        ctx.registerReceiver(
            receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_EXPORTED,
        )
        main.postDelayed({ finish(false, "The dongle didn't answer. $HOLD_A") }, BOND_TIMEOUT_MS)
        if (device.createBond()) {
            note("Pairing… Accept the Bluetooth pairing request if one appears.")
        } else {
            finish(false, "Android couldn't start pairing. Turn Bluetooth off and on, then tap Pair again.")
        }
    }

    /** Have Android start [PresenceService] when the dongle comes and goes: background mode only. */
    @Suppress("DEPRECATION")
    fun observe(ctx: Context, on: Boolean) {
        val address = Prefs(ctx).address ?: return
        runCatching {
            if (on) cdm(ctx).startObservingDevicePresence(address) else cdm(ctx).stopObservingDevicePresence(address)
        }
    }

    /** Remember the dongle and start talking to it. */
    private fun keep(ctx: Context, address: String) {
        val prefs = Prefs(ctx)
        prefs.address = address
        // A new pairing: hand the NFC key over again (also lets NFC only connect once).
        prefs.keySentTo = null
        observe(ctx, prefs.background)
        DongleService.start(ctx)
    }

    fun forget(ctx: Context) {
        DongleService.stop(ctx)
        val m = cdm(ctx)
        m.myAssociations.forEach { runCatching { m.disassociate(it.id) } }
        Prefs(ctx).address = null
    }
}

/** Starts and stops [DongleService] as the dongle comes and goes (background mode only). */
class PresenceService : CompanionDeviceService() {
    private val background get() = Prefs(this).background

    @Deprecated("Android 15 and older")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        if (background) DongleService.start(this)
    }

    @Deprecated("Android 15 and older")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) {
        if (background) DongleService.stop(this)
    }

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        if (!background) return
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED ->
                DongleService.start(this)
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> DongleService.stop(this)
        }
    }
}
