package com.jev.probe.capture

import android.Manifest
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.jev.probe.MainActivity
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.Prefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TileServicePlatform::class])
class AssistantTileServiceTest {
    class Reader : ChatCaptureService() { fun connect() = onServiceConnected() }
    private lateinit var reader: ServiceController<Reader>
    private lateinit var controller: ServiceController<AssistantTileService>
    private lateinit var service: AssistantTileService

    @Before fun setup() {
        AssistantSession.resume()
        ShadowSettings.setCanDrawOverlays(true)
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        reader = Robolectric.buildService(Reader::class.java).create()
        Prefs(reader.get()).autoAnalyze = false
        reader.get().connect()
        controller = Robolectric.buildService(AssistantTileService::class.java).create()
        service = controller.get()
        service.onStartListening()
    }

    @After fun cleanup() {
        controller.destroy()
        reader.destroy()
        AssistantSession.resume()
    }

    @Test fun togglesVisibilityWithoutNotificationsOrChangingMasterSwitch() {
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
        service.onClick(); idle()
        assertTrue(AssistantSession.hidden)
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        assertTrue(Prefs(service).enabled)
        assertNull(platform().launched)
        service.onClick(); idle()
        assertFalse(AssistantSession.hidden)
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
        assertTrue(Prefs(service).enabled)
        assertNull(platform().launched)
    }

    @Test fun followsOtherHideAndRestoreEntriesWhileListening() {
        AssistantSession.hide(); idle()
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        assertTrue(service.qsTile.subtitle.toString().contains("已隐藏"))
        AssistantSession.resume(); idle()
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
    }

    @Test fun disabledMasterSwitchOpensSetupInsteadOfTurningItOn() {
        Prefs(service).enabled = false; idle()
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        assertEquals("助手已关闭", service.qsTile.subtitle)
        service.onClick()
        assertFalse(Prefs(service).enabled)
        assertSetupPendingIntent()
    }

    @Test fun tileDoesNotRequireAnyOverlayPermission() {
        // 1.7.0 draws the panel as an accessibility overlay: no SYSTEM_ALERT_WINDOW.
        AssistantSession.hide()
        ShadowSettings.setCanDrawOverlays(false)
        service.onStartListening(); idle()
        assertEquals("已隐藏 · 点击恢复", service.qsTile.subtitle)
        service.onClick(); idle()
        assertFalse(AssistantSession.hidden)
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
        assertNull("no setup detour without the overlay permission", platform().launched)
    }

    @Test fun disconnectedReaderRoutesToSetupWithoutStartingAnotherReader() {
        reader.destroy()
        service.onStartListening()
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
        assertEquals("无障碍未连接", service.qsTile.subtitle)
        service.onClick()
        assertSetupPendingIntent()
        assertFalse(ChatCaptureService.isConnected)
    }

    @Test fun lockedTileGoesThroughThePlatformUnlockFlow() {
        platform().locked = true
        service.onClick()
        assertFalse(AssistantSession.hidden)
        assertNotNull(platform().unlockAction)
        platform().completeUnlock()
        assertFalse(service.isLocked)
        assertTrue(AssistantSession.hidden)
    }

    @Test fun stoppedTileUnsubscribesAndRefreshesWhenPanelReopens() {
        service.onStopListening()
        AssistantSession.hide(); idle()
        assertEquals(Tile.STATE_ACTIVE, service.qsTile.state)
        service.onStartListening()
        assertEquals(Tile.STATE_INACTIVE, service.qsTile.state)
    }

    @Test fun manifestExposesOnlyASystemProtectedToggleAndLongPressHome() {
        val component = ComponentName(service, AssistantTileService::class.java)
        val info = service.packageManager.getServiceInfo(component, PackageManager.GET_META_DATA)
        assertTrue(info.exported)
        assertEquals(Manifest.permission.BIND_QUICK_SETTINGS_TILE, info.permission)
        assertTrue(info.metaData.getBoolean(TileService.META_DATA_TOGGLEABLE_TILE))
        assertFalse(info.metaData.getBoolean(TileService.META_DATA_ACTIVE_TILE))
        val tiles = service.packageManager.queryIntentServices(Intent(TileService.ACTION_QS_TILE)
            .setPackage(service.packageName), 0)
        assertTrue(tiles.any { it.serviceInfo.name == AssistantTileService::class.java.name })
        val home = service.packageManager.resolveActivity(Intent(TileService.ACTION_QS_TILE_PREFERENCES)
            .setPackage(service.packageName), PackageManager.MATCH_DEFAULT_ONLY)
        assertEquals(MainActivity::class.java.name, home!!.activityInfo.name)
    }

    private fun assertSetupPendingIntent() {
        val pending = platform().launched
        assertNotNull(pending)
        val action = shadowOf(pending!!)
        assertTrue(action.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertEquals(MainActivity::class.java.name, action.savedIntent.component!!.className)
        assertTrue(action.savedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    private fun platform(): TileServicePlatform = Shadow.extract(service)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
