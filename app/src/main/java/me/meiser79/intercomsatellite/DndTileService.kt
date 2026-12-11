package me.meiser79.intercomsatellite

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** A Quick Settings tile that turns the intercom's Do not disturb on and off. */
class DndTileService : TileService() {
    override fun onStartListening() {
        show()
    }

    override fun onClick() {
        val config = Config(this)
        config.setDnd(!config.dnd())
        IntercomService.instance?.engine?.changed()
        show()
    }

    private fun show() {
        val tile = qsTile ?: return
        tile.state = if (Config(this).dnd()) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(R.string.app_name)
        tile.updateTile()
    }

    companion object {
        /** Lets an open Quick Settings panel show a change made in the app. */
        fun refresh(context: Context) {
            requestListeningState(context, ComponentName(context, DndTileService::class.java))
        }
    }
}
