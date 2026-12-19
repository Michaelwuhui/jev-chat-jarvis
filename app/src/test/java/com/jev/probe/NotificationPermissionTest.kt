package com.jev.probe

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.jev.probe.capture.KeepAliveService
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
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NotificationPermissionTest {
    private lateinit var controller: ActivityController<MainActivity>

    @Before fun setup() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
    }

    @After fun cleanup() { controller.pause().stop().destroy() }

    @Test fun asksForNotificationPermissionOnlyAfterTappingEnable() {
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        text("开启通知").performClick()
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            shadowOf(controller.get()).lastRequestedPermission.requestedPermissions)
    }

    @Test fun settingsButtonRemainsAvailableAfterPermissionDenial() {
        text("通知设置").performClick()
        val intent = shadowOf(controller.get()).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(controller.get().packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
    }

    @Test fun mutedChannelIsNotReportedAsAnEnabledShortcut() {
        val ctx = controller.get()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(KeepAliveService.CHANNEL_ID, "Jev 助手", NotificationManager.IMPORTANCE_NONE))
        controller.pause().resume()
        assertFalse(KeepAliveService.notificationsEnabled(ctx))
        assertNotNull(text("开启通知"))
        text("开启通知").performClick()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(ctx).nextStartedActivity.action)
    }

    private fun text(value: String): TextView = descendants(controller.get().window.decorView)
        .filterIsInstance<TextView>().first { it.text.toString() == value }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
