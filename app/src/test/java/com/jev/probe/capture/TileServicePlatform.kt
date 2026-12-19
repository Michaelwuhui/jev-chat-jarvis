package com.jev.probe.capture

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowService

/**
 * OS boundary only. Robolectric 4.14's ShadowTileService does not extend ShadowService,
 * so its inherited Service.onDestroy crashes; it also lacks the API 34 overload.
 */
@Implements(TileService::class)
class TileServicePlatform : ShadowService() {
    private val tile: Tile = Shadow.newInstanceOf(Tile::class.java)
    var locked = false
    var unlockAction: Runnable? = null
    var launched: PendingIntent? = null
    var legacyLaunched: Intent? = null

    @Implementation fun getQsTile(): Tile = tile
    @Implementation fun isLocked(): Boolean = locked
    @Implementation fun unlockAndRun(action: Runnable) { unlockAction = action }
    @Implementation(minSdk = 34)
    fun startActivityAndCollapse(intent: PendingIntent) { launched = intent }
    @Implementation(maxSdk = 33)
    fun startActivityAndCollapse(intent: Intent) { legacyLaunched = intent }

    fun completeUnlock() {
        locked = false
        val action = unlockAction
        unlockAction = null
        action?.run()
    }
}
