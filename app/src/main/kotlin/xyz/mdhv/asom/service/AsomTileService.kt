package xyz.mdhv.asom.service

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Quick-settings tile (brief P8): start/stop the daemon from the shade. */
class AsomTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        // Follows the daemon for as long as the shade is open, so the tile turns once the start or stop has really happened.
        watch = scope.launch { AsomService.running.collect { updateTile() } }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (AsomService.running.value) {
            AsomService.stop(this)
        } else {
            AsomService.start(this)
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val running = AsomService.running.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "asom"
        tile.subtitle = if (running) "serving" else "stopped"
        tile.updateTile()
    }
}
