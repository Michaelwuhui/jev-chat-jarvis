package com.jev.probe.capture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.os.Looper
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
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepAliveNotificationTest {
    private lateinit var controller: ServiceController<KeepAliveService>
    private lateinit var service: KeepAliveService
    private lateinit var notifications: NotificationManager

    @Before fun setup() {
        AssistantSession.resume()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        controller = Robolectric.buildService(KeepAliveService::class.java).create()
        service = controller.get()
        notifications = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }

    @After fun cleanup() { controller.destroy(); AssistantSession.resume() }

    @Test fun runningNotificationOpensJevAndStaysOngoing() {
        val n = notification()
        assertNotNull(n.contentIntent)
        assertTrue(shadowOf(n.contentIntent).isActivityIntent)
        assertEquals(MainActivity::class.java.name, shadowOf(n.contentIntent).savedIntent.component!!.className)
        assertTrue(n.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }

    @Test fun hidingUpdatesTheExistingNotificationWithRestoreAndOpenActions() {
        AssistantSession.hide(); idle()
        val n = notification()
        assertEquals("Jev 助手已隐藏", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(listOf("恢复助手", "打开 Jev"), n.actions.map { it.title.toString() })
        assertEquals(1, shadowOf(notifications).allNotifications.size)
        assertTrue(n.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test fun tappingHiddenNotificationResumesWithoutLaunchingAnActivity() {
        AssistantSession.hide(); idle()
        val pending = notification().contentIntent
        assertNotNull(pending)
        assertTrue(shadowOf(pending).isForegroundServiceIntent)
        assertTrue(shadowOf(pending).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        pending.send()
        val delivered = shadowOf(RuntimeEnvironment.getApplication()).nextStartedService
        assertEquals(KeepAliveService::class.java.name, delivered.component!!.className)
        service.onStartCommand(delivered, 0, 2)
        idle()
        assertFalse(AssistantSession.hidden)
        assertTrue(Prefs(service).enabled)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        assertEquals("Jev 助手运行中", notification().extras.getString(Notification.EXTRA_TITLE))
    }

    @Test fun restoreActionUsesTheSameIntentAsTappingTheHiddenNotification() {
        AssistantSession.hide(); idle()
        val n = notification()
        assertNotNull(n.actions)
        assertEquals(n.contentIntent, n.actions.first { it.title == "恢复助手" }.actionIntent)
        val open = n.actions.first { it.title == "打开 Jev" }.actionIntent
        assertTrue(shadowOf(open).isActivityIntent)
    }

    @Test fun staleRestoreActionDoesNotTurnOnADisabledMasterSwitch() {
        AssistantSession.hide(); idle()
        val pending = notification().contentIntent
        assertNotNull(pending)
        Prefs(service).enabled = false
        service.onStartCommand(shadowOf(pending).savedIntent, 0, 3)
        idle()
        assertFalse(Prefs(service).enabled)
        assertTrue(AssistantSession.hidden)
        assertEquals("Jev 助手已关闭", notification().extras.getString(Notification.EXTRA_TITLE))
        assertTrue(shadowOf(notification().contentIntent).isActivityIntent)
    }

    @Test fun existingMutedNotificationChannelIsNotReenabled() {
        controller.destroy()
        notifications.createNotificationChannel(NotificationChannel("jev_keepalive", "已关闭", NotificationManager.IMPORTANCE_NONE))
        controller = Robolectric.buildService(KeepAliveService::class.java).create()
        service = controller.get()
        assertEquals(NotificationManager.IMPORTANCE_NONE, notifications.getNotificationChannel("jev_keepalive").importance)
    }

    @Test fun missingNotificationCanBeRepostedOnlyWhileTheForegroundServiceLives() {
        notifications.cancel(1)
        AssistantSession.hide(); idle()
        assertEquals("Jev 助手已隐藏", notification().extras.getString(Notification.EXTRA_TITLE))
        controller.destroy()
        notifications.cancel(1)
        AssistantSession.resume(); idle()
        KeepAliveService.refreshNotification(service)
        assertTrue(shadowOf(notifications).allNotifications.isEmpty())
    }

    private fun notification(): Notification = shadowOf(notifications).getNotification(1)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
}
