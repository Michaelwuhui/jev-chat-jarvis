package com.jev.probe.overlay

import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import com.jev.probe.core.CollectionOrigin
import com.jev.probe.core.ConversationCollection
import com.jev.probe.core.Prefs
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

/** Exercise actual Android View construction and the bubble's touch listener without model calls. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
class OverlayControllerTest {
    private lateinit var overlay: OverlayController
    private lateinit var windows: ShadowWindowManagerImpl
    private val collection = ConversationCollection()

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        ShadowSettings.setCanDrawOverlays(true)
        windows = Shadow.extract(context.getSystemService(Context.WINDOW_SERVICE))
        overlay = OverlayController(context, collection)
        overlay.onCollectionOrigin = { CollectionOrigin("com.whatsapp", 7, "客户") }
    }

    @After fun cleanup() { overlay.destroy() }

    @Test fun createsBubbleAndOpensAllThreeTabsWithoutReadingClipboard() {
        overlay.showIdle("客户")
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(overlay.isShowing())
        assertTrue(text("Jev").isShown)
        assertFalse(text("会话助手").isShown)
        tapBubble()
        listOf("会话助手", "翻译工具", "收集会话", "分析当前对话").forEach { assertTrue(it, text(it).isShown) }
        text("收集会话").performClick()
        assertTrue(text("开启收集会话").isShown)
        assertFalse(collection.inUse)
    }

    @Test fun startingCollectionKeepsTheBubbleAndShowsTheCollectionBar() {
        overlay.showIdle("客户"); tapBubble()
        text("收集会话").performClick(); text("开启收集会话").performClick()
        assertTrue(collection.active)
        assertTrue(text("Jev").isShown)
        assertTrue(text("收集这条 · 0").isShown)
        assertFalse(text("会话助手").isShown)
        text("查看").performClick()
        assertTrue(text("收集中 · 已收集 0 条").isShown)
    }

    @Test fun recreatingTheWindowAfterHideStillAllowsOpeningThePanel() {
        overlay.showIdle("客户"); tapBubble(); overlay.hide()
        assertFalse(overlay.isShowing())
        overlay.showIdle("客户"); tapBubble()
        assertTrue(text("收集会话").isShown)
        assertTrue(text("分析当前对话").isShown)
    }

    @Test fun savedPositionFromALargerScreenCannotLeaveTheBubbleOffscreen() {
        val context = RuntimeEnvironment.getApplication()
        Prefs(context).bubbleX = 50_000; Prefs(context).bubbleY = 50_000
        overlay.showIdle("客户")
        val root = windows.views.single()
        val params = root.layoutParams as WindowManager.LayoutParams
        val bubbleSize = (52 * context.resources.displayMetrics.density).toInt()
        assertTrue(params.x >= 0 && params.x + bubbleSize <= context.resources.displayMetrics.widthPixels)
        assertTrue(params.y >= 0 && params.y + bubbleSize <= context.resources.displayMetrics.heightPixels)
    }

    private fun text(value: String): TextView = descendants(windows.views.single())
        .filterIsInstance<TextView>().first { it.text.toString() == value }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun tapBubble() {
        val bubble = text("Jev").parent as View
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, now + action * 20L, action, 12f, 12f, 0)
            bubble.dispatchTouchEvent(event); event.recycle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
