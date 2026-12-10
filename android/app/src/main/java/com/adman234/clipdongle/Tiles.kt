package com.adman234.clipdongle

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tiles open [SendActivity], which can read the clipboard (tiles can't). */
abstract class DongleTile(private val action: String) : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.let {
            it.state = when {
                Prefs(this).address == null -> Tile.STATE_UNAVAILABLE
                DongleService.state.value.link == Link.READY -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            it.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, SendActivity::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
    }
}

/** "Type clipboard": types the phone's clipboard on the PC. */
class TypeTile : DongleTile(SendActivity.ACTION_TYPE_CLIPBOARD)

/** "Get PC clipboard": brings the PC's clipboard (or selection) to the phone's clipboard. */
class GrabTile : DongleTile(SendActivity.ACTION_GRAB)
