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
import android.content.Context
import android.content.IntentSender
import android.os.ParcelUuid
import java.util.Locale

/**
 * Pairing through Android's companion device manager: the system shows the
 * device picker, and later tells [PresenceService] when the dongle is nearby.
 */
object Pairing {
    /** What to tell the user after the last pairing attempt. */
    var lastNote = ""

    private fun cdm(ctx: Context) = ctx.getSystemService(CompanionDeviceManager::class.java)

    fun start(ctx: Context, launch: (IntentSender) -> Unit, done: (String?) -> Unit) {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setServiceUuid(ParcelUuid(Protocol.SERVICE)).build())
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        cdm(ctx).associate(request, ctx.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)

            override fun onAssociationCreated(info: AssociationInfo) {
                val address = info.deviceMacAddress?.toString()?.uppercase(Locale.ROOT)
                if (address == null) {
                    done("The picker returned no device")
                    return
                }
                adopt(ctx, address)
                done(null)
            }

            override fun onFailure(error: CharSequence?) = done(error?.toString() ?: "Pairing cancelled")
        })
    }

    @SuppressLint("MissingPermission")
    private fun adopt(ctx: Context, address: String) {
        val prefs = Prefs(ctx)
        DongleService.stop(ctx)
        prefs.address = address
        val device = ctx.getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(address)
        // The dongle accepts pairing while it has no phone, or for 2 minutes after
        // Caps Lock x5 / holding button A. Apps can't remove an old Android pairing,
        // and createBond() does nothing while one exists, so say so.
        lastNote = if (device.bondState == BluetoothDevice.BOND_BONDED) {
            "Android already had a pairing with this dongle and kept it. If it doesn't connect, " +
                "forget ClipDongle in Bluetooth settings and tap Pair again."
        } else {
            device.createBond()
            "Paired. Accept the Bluetooth pairing request if one appears."
        }
        @Suppress("DEPRECATION")
        runCatching { cdm(ctx).startObservingDevicePresence(address) }
        DongleService.start(ctx)
    }

    fun forget(ctx: Context) {
        DongleService.stop(ctx)
        val m = cdm(ctx)
        m.myAssociations.forEach { runCatching { m.disassociate(it.id) } }
        Prefs(ctx).address = null
    }
}

/** Starts and stops [DongleService] as the dongle comes and goes. */
class PresenceService : CompanionDeviceService() {
    @Deprecated("Android 15 and older")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) = DongleService.start(this)

    @Deprecated("Android 15 and older")
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) = DongleService.stop(this)

    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED, DevicePresenceEvent.EVENT_BT_CONNECTED ->
                DongleService.start(this)
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> DongleService.stop(this)
        }
    }
}
