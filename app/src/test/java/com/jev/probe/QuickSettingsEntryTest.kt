package com.jev.probe

import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.jev.probe.capture.AssistantTileService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowStatusBarManager
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.Executor
import java.util.function.Consumer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [QuickSettingsEntryTest.AddTilePlatform::class])
class QuickSettingsEntryTest {
    // Only the system prompt/result boundary is simulated; the activity's click handlers run normally.
    @Implements(StatusBarManager::class)
    class AddTilePlatform : ShadowStatusBarManager() {
        var requests = 0
        var component: ComponentName? = null
        var label: CharSequence? = null
        var reply: ((Int) -> Unit)? = null
        @Implementation(minSdk = 33)
        fun requestAddTileService(component: ComponentName, label: CharSequence, icon: Icon,
                                  executor: Executor, callback: Consumer<Int>) {
            requests++
            this.component = component
            this.label = label
            reply = { result -> executor.execute { callback.accept(result) } }
        }
    }

    private lateinit var controller: ActivityController<MainActivity>
    private lateinit var platform: AddTilePlatform

    @Before fun setup() {
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        platform = Shadow.extract(controller.get().getSystemService(StatusBarManager::class.java))
    }

    @After fun cleanup() { controller.pause().stop().destroy() }

    @Test fun additionIsExplicitAndDoesNotAskForNotificationPermission() {
        assertEquals(0, platform.requests)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        text("添加到控制中心").performClick()
        assertEquals(1, platform.requests)
        assertEquals(ComponentName(controller.get(), AssistantTileService::class.java), platform.component)
        assertEquals("Jev 助手", platform.label)
        assertNull(shadowOf(controller.get()).lastRequestedPermission)
        text("添加到控制中心").performClick()
        assertEquals("A pending request must not be duplicated", 1, platform.requests)
    }

    @Test fun reportsAddedAndAlreadyAddedUsingTheSystemResult() {
        text("添加到控制中心").performClick()
        result(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
        assertTrue(ShadowToast.getTextOfLatestToast().contains("已添加"))
        text("添加到控制中心").performClick()
        result(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED)
        assertTrue(ShadowToast.getTextOfLatestToast().contains("按钮已存在"))
        assertEquals(2, platform.requests)
    }

    @Test fun denialIsNotReportedAsSuccessOrRetriedAutomatically() {
        text("添加到控制中心").performClick()
        result(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED)
        assertEquals("本次未添加，也可查看手动添加方法", ShadowToast.getTextOfLatestToast())
        assertEquals(1, platform.requests)
    }

    @Test fun platformFailureAndManualButtonBothProvideTheEditInstructions() {
        text("添加到控制中心").performClick()
        result(StatusBarManager.TILE_ADD_REQUEST_ERROR_NO_STATUS_BAR_SERVICE)
        assertGuide()
        ShadowDialog.getLatestDialog().dismiss()
        text("手动添加方法").performClick()
        assertGuide()
        assertEquals(1, platform.requests)
    }

    private fun assertGuide() {
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue(dialog.isShowing)
        assertTrue(descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
            .any { it.text.contains("拖到常用位置并保存") })
    }

    private fun result(result: Int) {
        platform.reply!!.invoke(result)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun text(value: String) = descendants(controller.get().window.decorView)
        .filterIsInstance<TextView>().first { it.text.toString() == value }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
