package com.jev.probe.capture

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import com.jev.probe.core.Prefs
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import com.jev.probe.core.ConversationCollection
import com.jev.probe.capture.ocr.ScreenCapture
import com.jev.probe.MainActivity
import com.jev.probe.overlay.OverlayController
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
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi", shadows = [TileServicePlatform::class])
class OverlayRecoveryTest {
    class TestService : ChatCaptureService() {
        var currentRoot: AccessibilityNodeInfo? = null
        var screenshotRequests = 0
        var rejectRootAccess = false
        override fun getRootInActiveWindow(): AccessibilityNodeInfo? {
            if (rejectRootAccess) throw SecurityException("Accessibility access revoked")
            return currentRoot
        }
        override fun takeScreenshotOfWindow(windowId: Int, executor: Executor, callback: TakeScreenshotCallback) {
            screenshotRequests++
            executor.execute { callback.onFailure(ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) }
        }
        override fun takeScreenshot(displayId: Int, executor: Executor, callback: TakeScreenshotCallback) {
            screenshotRequests++
            executor.execute { callback.onFailure(ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) }
        }
        fun connect() = onServiceConnected()
    }

    private lateinit var controller: ServiceController<TestService>
    private lateinit var service: TestService
    private lateinit var windows: ShadowWindowManagerImpl

    @Before fun setup() {
        AssistantSession.resume()
        ServiceOwnership.reset()
        ReflectionHelpers.setStaticField(ScreenCapture::class.java, "lastAttemptAt", -1000L)
        ReflectionHelpers.setStaticField(ScreenCapture::class.java, "failStreak", 0)
        ShadowSettings.setCanDrawOverlays(true)
        controller = Robolectric.buildService(TestService::class.java).create()
        service = controller.get()
        Prefs(service).autoAnalyze = false
        windows = Shadow.extract(service.getSystemService(Context.WINDOW_SERVICE))
    }

    @After fun cleanup() {
        controller.destroy()
        ServiceOwnership.reset()
        AssistantSession.resume()
    }

    @Test fun homeScreenShowsWhetherTheAccessibilityServiceIsOn() {
        setEnabledA11y(null)
        var activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            assertTrue(mainTexts(activity.get()).any { it == "当前：无障碍服务未开启" })
            assertNotNull("the self-check copy entry must always be reachable",
                mainTexts(activity.get()).firstOrNull { it == "复制自查信息" })
        } finally { activity.pause().stop().destroy() }

        setEnabledA11y(A11yServices.component(service.packageName))
        activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            assertTrue(mainTexts(activity.get()).any { it == "当前：无障碍服务已开启" })
        } finally {
            activity.pause().stop().destroy()
            setEnabledA11y(null)
        }
    }

    @Test fun reconnectWhileTheOldInstanceIsAliveStandsItDown() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertEquals(1, windows.views.size)

        val secondController = Robolectric.buildService(TestService::class.java).create()
        val second = secondController.get()
        try {
            second.connect()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("the previous instance must give up its window", windows.views.isEmpty())
            assertNull(ReflectionHelpers.getField<Any?>(service, "overlay"))
            assertSame(second, ServiceOwnership.activeToken())

            // A passivated instance must ignore further events.
            event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            assertTrue(windows.views.isEmpty())

            // The new instance owns the overlay.
            second.currentRoot = service.currentRoot
            second.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, windows.views.size)
        } finally {
            secondController.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun passivatedInstanceReclaimsTheOverlayAfterItsOwnerIsDestroyed() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertEquals(1, windows.views.size)

        // The system reconnects: the newer instance takes over, the older goes quiet.
        val secondController = Robolectric.buildService(TestService::class.java).create()
        val second = secondController.get()
        second.connect()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(windows.views.isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "active"))

        // The system then turns the owner off: the survivor must not stay dark.
        secondController.destroy()
        assertNull(ServiceOwnership.activeToken())
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertSame(service, ServiceOwnership.activeToken())
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "active"))
        assertEquals(1, windows.views.size)
    }

    @Test fun destroyingTheActiveInstanceLetsTheNextOneTakeOver() {
        service.connect()
        val token = ServiceOwnership.activeToken()
        assertNotNull(token)
        controller.destroy()
        assertNull(ServiceOwnership.activeToken())
        controller = Robolectric.buildService(TestService::class.java).create()
        service = controller.get()
        service.connect()
        assertSame(service, ServiceOwnership.activeToken())
    }

    private fun setEnabledA11y(value: String?) {
        Settings.Secure.putString(service.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value ?: "")
    }

    private fun mainTexts(activity: MainActivity): List<String> =
        descendants(activity.window.decorView).filterIsInstance<TextView>()
            .map { it.text.toString() }.toList()

    @Test fun reconnectWhileWhatsAppIsAlreadyOpenShowsManualEntryWithoutWindowChange() {
        foreground("com.whatsapp")
        service.connect()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, windows.views.size)
    }

    @Test fun telegramContentEventRestoresBubbleWhenInitialRootWasUnavailable() {
        service.connect()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(windows.views.isEmpty())
        foreground("org.telegram.messenger")
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, windows.views.size)
    }

    @Test fun repeatedContentChangesDoNotAddDuplicateWindows() {
        foreground("com.whatsapp"); service.connect()
        repeat(4) { event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) }
        assertEquals(1, windows.views.size)
    }

    @Test fun adaptedAppsWithUnreadableNodesStillExposeManualTools() {
        service.connect()
        listOf("com.tencent.mm", "com.tencent.mobileqq", "com.ss.android.lark", "com.twitter.android").forEach { pkg ->
            foreground("com.miui.home"); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            foreground(pkg); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            assertEquals("Manual entry missing for $pkg", 1, windows.views.size)
            assertNotNull(text("翻译工具"))
            assertNotNull(text("分析当前对话"))
        }
    }

    @Test fun reconnectInWeChatWithHiddenNodesShowsTheBubble() {
        foreground("com.tencent.mm"); service.connect()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertEquals(1, windows.views.size)
    }

    @Test fun emptyChatStillShowsManualToolsWhenOcrFallbackIsOff() {
        Prefs(service).ocrFallback = false
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.viewIdResourceName = "com.tencent.mobileqq:id/input"
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, windows.views.size)
        assertNotNull(text("翻译工具"))
    }

    @Test fun unreadableWeChatNeverScreenshotsInBackgroundEvenWithLegacyOcrEnabled() {
        Prefs(service).apply { ocrFallback = true; ocrAutoAnalyze = true; autoAnalyze = false }
        foreground("com.tencent.mm")
        service.currentRoot!!.viewIdResourceName = "com.tencent.mm:id/bkl"
        service.connect()
        repeat(12) {
            event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        }
        assertEquals("Background events must never request screenshots", 0, service.screenshotRequests)
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
        assertNotNull(text("翻译工具"))
    }

    @Test fun otherTextlessAppsAlsoWaitForAnExplicitCaptureInsteadOfRetryingFailures() {
        Prefs(service).apply { ocrFallback = true; ocrAutoAnalyze = true; autoAnalyze = true }
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.viewIdResourceName = "com.tencent.mobileqq:id/input"
        service.connect()
        repeat(12) {
            event(AccessibilityEvent.TYPE_VIEW_SCROLLED)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        }
        assertEquals("Neither automatic analysis nor OCR settings authorize background screenshots", 0, service.screenshotRequests)
        assertNotNull(text("分析当前对话"))
    }

    @Test fun manualWeChatScreenshotIsBlockedBeforeCallingThePlatform() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onOcrCapture!!.invoke()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
        assertEquals(0, service.screenshotRequests)
        assertNotNull(text("粘贴原文翻译"))
        assertNotNull(text("原因：${ScreenCapture.TEXT_ONLY_MESSAGE}"))
        assertFalse(descendants(windows.views.single()).filterIsInstance<TextView>()
            .any { it.text.toString() == "截屏识别一次" })
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
    }

    @Test fun analyzingUnreadableWeChatOffersCopyToolsWithoutScreenshotRetry() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        text("分析当前对话").performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertEquals(0, service.screenshotRequests)
        assertNotNull(text("原因：${ScreenCapture.TEXT_ONLY_MESSAGE}"))
        assertNotNull(text("粘贴原文翻译"))
        assertFalse(descendants(windows.views.single()).filterIsInstance<TextView>()
            .any { it.text.toString() == "截屏识别一次" })
    }

    @Test fun hidingAfterTextOnlyCaptureHintKeepsTheAssistantHidden() {
        foreground("org.telegram.messenger"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onOcrCapture!!.invoke()
        AssistantSession.hide()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertEquals(0, service.screenshotRequests)
        assertTrue(windows.views.isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
    }

    @Test fun disablingAfterTextOnlyCaptureHintClosesTheAssistantWithoutTakingAScreenshot() {
        foreground("org.telegram.messenger"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onOcrCapture!!.invoke()
        Prefs(service).enabled = false
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertEquals(0, service.screenshotRequests)
        assertTrue(windows.views.isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
    }

    @Test fun textOnlyModeRejectsManualCaptureAndLaterEventsDoNotRestartIt() {
        foreground("org.telegram.messenger"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onOcrCapture!!.invoke()
        repeat(12) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }
        assertEquals(0, service.screenshotRequests)
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
    }

    @Test fun textOnlyCaptureDoesNotScheduleWindowReadsAfterAccessibilityIsRevoked() {
        foreground("org.telegram.messenger"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onOcrCapture!!.invoke()
        service.rejectRootAccess = true
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
        assertEquals(0, service.screenshotRequests)
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
        assertTrue(overlay.isShowing())
    }

    @Test fun returningToAnUnreadableAppAfterOutlookAndHomeRestoresTheEntry() {
        foreground("com.microsoft.office.outlook"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertEquals(1, windows.views.size)
        foreground("com.miui.home"); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertTrue(windows.views.isEmpty())
        foreground("com.tencent.mm"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, windows.views.size)
    }

    @Test fun leavingAReadableChatForAnUnreadablePageCancelsItsPendingAnalysis() {
        Prefs(service).autoAnalyze = true
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.apply {
            viewIdResourceName = "com.tencent.mobileqq:id/mjn"
            text = "Can you call me tomorrow?"
        }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertNotNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        foreground("com.tencent.mobileqq"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "currentSnapshot"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertNotNull(text("分析当前对话"))
    }

    @Test fun inputMethodWindowCannotBecomeAManualConversation() {
        foreground("com.tencent.wetype")
        val ime = AccessibilityWindowInfo.obtain().apply {
            ReflectionHelpers.setField(this, "mId", 7)
            ReflectionHelpers.setField(this, "mType", AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        }
        shadowOf(service).setWindows(listOf(ime))
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertTrue(windows.views.isEmpty())
    }

    @Test fun analyzeFromAssistantWindowReadsFreshWeChatTextFromTheFocusedWindow() {
        foreground("com.tencent.mm")
        service.currentRoot!!.apply {
            viewIdResourceName = "com.tencent.mm:id/bkl"
            text = "上一条消息"
        }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val chat = service.currentRoot!!
        chat.text = "明天再打给你 · ą ć č ř ő ű ł"
        assistantWindowOver(chat)

        text("分析当前对话").performClick()

        val analyzed = ReflectionHelpers.getField<ChatSnapshot?>(service, "lastAnalyzedSnapshot")
        assertNotNull("The assistant window must not block reading the live chat", analyzed)
        assertEquals(chat.text.toString(), analyzed!!.messages.single().text)
        assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
    }

    @Test fun textOnlyReaderCanStillFillUnicodeIntoWeChatWithoutPressingSend() {
        foreground("com.tencent.mm")
        val root = service.currentRoot!!
        val bubble = AccessibilityNodeInfo.obtain().apply {
            viewIdResourceName = "com.tencent.mm:id/bkl"
            text = "Can you call me tomorrow?"
        }
        val edit = AccessibilityNodeInfo.obtain().apply { isEditable = true; text = "" }
        val send = AccessibilityNodeInfo.obtain().apply { text = "发送" }
        shadowOf(root).addChild(bubble)
        shadowOf(root).addChild(edit)
        shadowOf(root).addChild(send)
        shadowOf(edit).setOnPerformActionListener { action, args ->
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                edit.text = args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                true
            } else false
        }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertFalse(ScreenCapture.isEnabled(service))
        val original = "Jutro zadzwonię · ą ć č ř ő ű ł"
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        overlay.onTranslatedFill!!.invoke(original)
        val worker = ReflectionHelpers.getField<ExecutorService>(service, "worker")
        worker.shutdown()
        assertTrue("Fill must complete", worker.awaitTermination(3, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(original, edit.text.toString())
        assertEquals(listOf(AccessibilityNodeInfo.ACTION_SET_TEXT), shadowOf(edit).performedActions)
        assertTrue("The user still sends manually", shadowOf(send).performedActions.isEmpty())
        assertTrue(Prefs(service).enabled)
        assertEquals(0, service.screenshotRequests)
    }

    @Test fun ownSettingsWindowCannotAuthorizeReadingAWindowBehindIt() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assistantWindowOver(service.currentRoot!!)
        foreground(service.packageName)

        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
    }

    @Test fun assistantWindowCannotUseAnUnfocusedOrMissingChatWindow() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val chat = assistantWindowOver(service.currentRoot!!)
        shadowOf(chat).setFocused(false)
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
        shadowOf(service).setWindows(emptyList())
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
    }

    @Test fun assistantWindowDoesNotReadThroughHomeSystemUiOrKeyboard() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val candidate = service.currentRoot!!
        val window = assistantWindowOver(candidate)
        listOf("com.miui.home", "com.android.launcher3", "com.android.systemui", service.packageName).forEach { pkg ->
            candidate.packageName = pkg
            assertNull(pkg, ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
        }
        candidate.packageName = "com.tencent.wetype"
        shadowOf(window).setType(AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
    }

    @Test fun assistantWindowStillHonorsWhitelistForManualAnalysis() {
        foreground("com.tencent.mm")
        service.currentRoot!!.apply { viewIdResourceName = "com.tencent.mm:id/bkl"; text = "Can you call tomorrow?" }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assistantWindowOver(service.currentRoot!!)
        Prefs(service).whitelist = setOf("指定客户")

        text("分析当前对话").performClick()

        assertNotNull(text("原因：当前会话不在允许分析的名单中，请检查设置。"))
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "lastAnalyzedSnapshot"))
    }

    @Test fun assistantWindowRejectsAmbiguousFocusAndMismatchedWindowIdentity() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val chat = service.currentRoot!!
        val window = assistantWindowOver(chat)
        val other = AccessibilityWindowInfo.obtain().also {
            shadowOf(it).apply { setId(8); setType(AccessibilityWindowInfo.TYPE_APPLICATION); setFocused(true) }
        }
        shadowOf(service).setWindows(listOf(window, other))
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
        shadowOf(service).setWindows(listOf(window))
        ReflectionHelpers.setField(chat, "mWindowId", 8)
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
    }

    @Test fun assistantWindowNeverReadsCachedChatIfTheLiveWindowDisappears() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assistantWindowOver(service.currentRoot!!)
        service.currentRoot = null
        assertNull(ReflectionHelpers.callInstanceMethod<AccessibilityNodeInfo?>(service, "captureRoot"))
    }

    @Test fun unreadableChatOffersWorkingCopyToolsWithoutAScreenshotAction() {
        foreground("com.tencent.mobileqq"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        var screenshots = 0
        overlay.onOcrCapture = { screenshots++ }

        text("分析当前对话").performClick()

        assertNotNull(text("原因：${ScreenCapture.TEXT_ONLY_MESSAGE}"))
        assertFalse(descendants(windows.views.single()).filterIsInstance<TextView>()
            .any { it.text.toString() == "截屏识别一次" })
        assertEquals(0, screenshots)
        text("粘贴原文翻译").performClick()
        assertNotNull(text("翻译成中文"))
        assertEquals(0, screenshots)
    }

    @Test fun bubbleMenuKeepsTranslationAndCollectionWithoutAnUnavailableScreenshotAction() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        ReflectionHelpers.callInstanceMethod<Unit>(overlay, "showBubbleMenu")
        val labels = descendants(windows.views.single()).filterIsInstance<TextView>()
            .map { it.text.toString() }.toList()
        assertTrue("翻译" in labels)
        assertTrue("收集会话" in labels)
        assertFalse("截屏识别一次" in labels)
        assertEquals(0, service.screenshotRequests)
    }

    @Test fun conversationWhitelistStillBlocksAutomaticCapture() {
        Prefs(service).whitelist = setOf("指定客户")
        Prefs(service).autoAnalyze = true
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.apply {
            viewIdResourceName = "com.tencent.mobileqq:id/mjn"
            text = "Can you call me tomorrow?"
        }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, windows.views.size)
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        text("分析当前对话").performClick()
        assertNotNull(text("原因：当前会话不在允许分析的名单中，请检查设置。"))
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
    }

    @Test fun unreadableWeChatStillAllowsStartingExplicitClipboardCollection() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        text("收集会话").performClick(); text("开启收集会话").performClick()
        assertTrue(text("收集这条 · 0").isShown)
    }

    @Test fun unreadablePageDoesNotEraseAManualPastedAnalysisOnEveryContentEvent() {
        foreground("com.tencent.mm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val overlay = ReflectionHelpers.getField<com.jev.probe.overlay.OverlayController>(service, "overlay")
        overlay.onAnalyzePasted?.invoke("Can you call me tomorrow?")
        shadowOf(Looper.getMainLooper()).idle()
        val pasted = ReflectionHelpers.getField<ChatSnapshot>(service, "lastAnalyzedSnapshot")
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(pasted, ReflectionHelpers.getField<ChatSnapshot>(service, "lastAnalyzedSnapshot"))
    }

    @Test fun repeatedEmptyNodeEventsPreserveTheAnalysisFromTheSameOcrScreen() {
        Prefs(service).ocrFallback = false
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.viewIdResourceName = "com.tencent.mobileqq:id/input"
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val recognized = ChatSnapshot(null, listOf(Msg("other", "Can you call me tomorrow?")))
        ReflectionHelpers.setField(service, "currentSnapshot", recognized)
        ReflectionHelpers.setField(service, "lastAnalyzedSnapshot", recognized)
        ReflectionHelpers.setField(service, "lastOcrSignature", "com.tencent.mobileqq|")
        val version = ReflectionHelpers.getField<Long>(service, "analysisVersion")
        Prefs(service).ocrFallback = true
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(recognized, ReflectionHelpers.getField<ChatSnapshot>(service, "currentSnapshot"))
        assertEquals(version, ReflectionHelpers.getField<Long>(service, "analysisVersion"))
    }

    @Test fun completedManualOcrRemainsVisibleWithoutAnyAutomaticRetake() {
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.viewIdResourceName = "com.tencent.mobileqq:id/input"
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        val recognized = ChatSnapshot(null, listOf(Msg("other", "Can you call tomorrow?")), speakersKnown = false)
        ReflectionHelpers.callInstanceMethod<Unit>(service, "finishOcrSnapshot",
            ReflectionHelpers.ClassParameter.from(ChatSnapshot::class.java, recognized),
            ReflectionHelpers.ClassParameter.from(String::class.java, "com.tencent.mobileqq"),
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true))
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(recognized, ReflectionHelpers.getField<ChatSnapshot>(service, "lastAnalyzedSnapshot"))
        assertEquals(0, service.screenshotRequests)
    }

    @Test fun homeAndOwnSettingsHideTheBubbleAndReturningToMailRestoresIt() {
        foreground("com.google.android.gm"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertEquals(1, windows.views.size)
        foreground("com.miui.home"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(windows.views.isEmpty())
        foreground(service.packageName); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(windows.views.isEmpty())
        foreground("com.microsoft.office.outlook"); event(AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        assertEquals(1, windows.views.size)
    }

    @Test fun masterSwitchStillPreventsShowingTheBubble() {
        Prefs(service).enabled = false
        foreground("com.whatsapp"); service.connect()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(windows.views.isEmpty())
    }

    @Test fun returningDuringCollectionRestoresItsControlsWithoutLosingTheSession() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        text("收集会话").performClick(); text("开启收集会话").performClick()
        assertTrue(text("收集这条 · 0").isShown)
        foreground("com.miui.home"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(windows.views.isEmpty())
        foreground("com.whatsapp"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertEquals(1, windows.views.size)
        assertTrue(text("收集这条 · 0").isShown)
    }

    @Test fun manualHideSurvivesContentEventsAndAppSwitches() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        hideFromBubbleMenu()
        listOf("com.whatsapp", "org.telegram.messenger", "com.tencent.mm", "com.microsoft.office.outlook").forEach { pkg ->
            foreground(pkg)
            listOf(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED).forEach { type ->
                event(type)
                assertTrue("Hidden assistant reopened for $pkg / $type", windows.views.isEmpty())
            }
        }
        assertTrue(Prefs(service).enabled)
    }

    @Test fun manualHideSurvivesTheDelayedServiceStartupAndReconnect() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        hideFromBubbleMenu()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(windows.views.isEmpty())
        service.connect()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(windows.views.isEmpty())
    }

    @Test fun manualHideCancelsPendingAnalysisAndInvalidatesScreenshotResults() {
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.apply {
            viewIdResourceName = "com.tencent.mobileqq:id/mjn"
            text = "First message"
        }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        Prefs(service).autoAnalyze = true
        service.currentRoot!!.text = "Another message"
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertNotNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        val analysisVersion = ReflectionHelpers.getField<Long>(service, "analysisVersion")
        val ocrVersion = ReflectionHelpers.getField<Long>(service, "ocrVersion")
        hideFromBubbleMenu()
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        assertTrue(ReflectionHelpers.getField<Long>(service, "analysisVersion") > analysisVersion)
        assertTrue(ReflectionHelpers.getField<Long>(service, "ocrVersion") > ocrVersion)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(windows.views.isEmpty())
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "lastAnalyzedSnapshot"))
    }

    @Test fun lateUiCallbacksCannotRecreateAManuallyHiddenWindow() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        hideFromBubbleMenu()
        overlay.showIdle(null)
        overlay.showError("迟到的分析结果")
        overlay.showCaptureError("迟到的截屏结果")
        overlay.restoreCollection()
        assertTrue(windows.views.isEmpty())
    }

    @Test fun manuallyHiddenCollectionKeepsItsItemsWithoutRestoringItsBar() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        text("收集会话").performClick(); text("开启收集会话").performClick()
        val collection = ReflectionHelpers.getField<ConversationCollection>(service, "collection")
        collection.add("Jutro dzwonię, ok?", collection.origin!!, collection.revision)
        hideFromBubbleMenu()
        foreground("com.miui.home"); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        foreground("com.whatsapp"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(windows.views.isEmpty())
        assertTrue(collection.active)
        assertEquals("Jutro dzwonię, ok?", collection.items.single().text)
        AssistantSession.resume()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(text("收集这条 · 1").isShown)
        assertEquals("Jutro dzwonię, ok?", collection.items.single().text)
    }

    @Test fun mainScreenRestoresHiddenAssistantWithoutChangingTheMasterSwitch() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        hideFromBubbleMenu()
        overlay.showCaptureError("迟到的截屏结果")
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            assertFalse(overlay.isShowing())
            val restore = descendants(activity.get().window.decorView).filterIsInstance<TextView>()
                .firstOrNull { it.text.toString() == "助手本次已隐藏 · 点击恢复" }
            assertNotNull("Main screen must offer an explicit way to resume", restore)
            restore!!.performClick()
            assertTrue(Prefs(service).enabled)
        } finally { activity.pause().stop().destroy() }
        foreground("com.whatsapp"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertTrue(overlay.isShowing())
        assertFalse(text("会话助手").isShown)
        val bubble = text("Jev").parent as View
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val touch = MotionEvent.obtain(now, now + 20, action, 12f, 12f, 0)
            bubble.dispatchTouchEvent(touch); touch.recycle()
        }
        assertTrue(text("会话助手").isShown)
    }

    @Test fun grantedAccessibilityPermissionStillOpensSystemSettings() {
        Settings.Secure.putString(service.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            A11yServices.component(service.packageName))
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val label = descendants(activity.get().window.decorView).filterIsInstance<TextView>()
                .first { it.text.toString() == "无障碍权限" }
            val row = label.parent.parent as View
            val manage = descendants(row).filterIsInstance<TextView>()
                .firstOrNull { it.text.toString() == "管理" }
            assertNotNull("An enabled permission must retain a way to turn it off", manage)
            assertTrue(manage!!.performClick())
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, shadowOf(activity.get()).nextStartedActivity.action)
        } finally {
            activity.pause().stop().destroy()
            Settings.Secure.putString(service.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
        }
    }

    @Test fun oldScreenshotFailureAfterResumeDoesNotCancelANewerCapture() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        val oldVersion = ReflectionHelpers.getField<Long>(service, "ocrVersion")
        hideFromBubbleMenu()
        AssistantSession.resume()
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        ReflectionHelpers.setField(service, "ocrBusy", true)
        ReflectionHelpers.setField(service, "ocrVersion", oldVersion + 2)
        ReflectionHelpers.callInstanceMethod<Unit>(service, "rejectChangedCapture",
            ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType!!, true),
            ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType!!, oldVersion))
        assertTrue(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
        assertFalse(descendants(windows.views.single()).filterIsInstance<TextView>()
            .any { it.text.toString() == "暂时无法读取消息" })
    }

    @Test fun notificationTapRestoresOnAnUnchangedScreenWithoutStartingAnalysis() {
        withNotificationService { notificationService ->
            foreground("com.whatsapp"); service.connect()
            event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            hideFromBubbleMenu()
            tapRestoreNotification(notificationService)
            assertFalse(AssistantSession.hidden)
            assertEquals(1, windows.views.size)
            assertNotNull(text("Jev"))
            assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        }
    }

    @Test fun notificationRestoreWaitsForTheShadeToCloseAndPreservesCollection() {
        withNotificationService { notificationService ->
            foreground("com.whatsapp"); service.connect()
            event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            text("收集会话").performClick(); text("开启收集会话").performClick()
            val collection = ReflectionHelpers.getField<ConversationCollection>(service, "collection")
            collection.add("Holnap hívlak, oké?", collection.origin!!, collection.revision)
            hideFromBubbleMenu()
            foreground("com.android.systemui")
            tapRestoreNotification(notificationService)
            assertTrue(windows.views.isEmpty())
            foreground("com.whatsapp"); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            assertTrue(text("收集这条 · 1").isShown)
            assertEquals("Holnap hívlak, oké?", collection.items.single().text)
        }
    }

    @Test fun quickSettingsHidesAndRestoresTheRealOverlayWithoutNotifications() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        withTile { tile ->
            tile.onClick()
            assertTrue(AssistantSession.hidden)
            assertTrue(windows.views.isEmpty())
            foreground("org.telegram.messenger"); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            assertTrue(windows.views.isEmpty())
            tile.onClick(); shadowOf(Looper.getMainLooper()).idle()
            assertFalse(AssistantSession.hidden)
            assertEquals(1, windows.views.size)
            assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
            assertFalse(ReflectionHelpers.getField<Boolean>(service, "ocrBusy"))
        }
    }

    @Test fun quickSettingsHideCancelsPendingAnalysisAndInvalidatesOldScreenshots() {
        foreground("com.tencent.mobileqq")
        service.currentRoot!!.apply { viewIdResourceName = "com.tencent.mobileqq:id/mjn"; text = "First message" }
        service.connect(); event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        Prefs(service).autoAnalyze = true
        service.currentRoot!!.text = "Another message"
        event(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        assertNotNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        val analysisVersion = ReflectionHelpers.getField<Long>(service, "analysisVersion")
        val ocrVersion = ReflectionHelpers.getField<Long>(service, "ocrVersion")
        withTile { it.onClick() }
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "pendingSnapshot"))
        assertTrue(ReflectionHelpers.getField<Long>(service, "analysisVersion") > analysisVersion)
        assertTrue(ReflectionHelpers.getField<Long>(service, "ocrVersion") > ocrVersion)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertTrue(windows.views.isEmpty())
        assertNull(ReflectionHelpers.getField<ChatSnapshot?>(service, "lastAnalyzedSnapshot"))
    }

    @Test fun quickSettingsRestoresCollectionOnlyAfterLeavingTheSystemPanel() {
        foreground("com.whatsapp"); service.connect()
        event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        text("收集会话").performClick(); text("开启收集会话").performClick()
        val collection = ReflectionHelpers.getField<ConversationCollection>(service, "collection")
        collection.add("Zavolám zítra, jo?", collection.origin!!, collection.revision)
        withTile { tile ->
            foreground("com.android.systemui")
            tile.onClick(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windows.views.isEmpty())
            tile.onClick(); shadowOf(Looper.getMainLooper()).idle()
            assertTrue(windows.views.isEmpty())
            foreground("com.whatsapp"); event(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            assertTrue(text("收集这条 · 1").isShown)
            assertEquals("Zavolám zítra, jo?", collection.items.single().text)
        }
    }

    private fun withTile(block: (AssistantTileService) -> Unit) {
        val tile = Robolectric.buildService(AssistantTileService::class.java).create()
        tile.get().onStartListening()
        try { block(tile.get()) } finally { tile.destroy() }
    }

    private fun withNotificationService(block: (KeepAliveService) -> Unit) {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationController = Robolectric.buildService(KeepAliveService::class.java).create()
        try { block(notificationController.get()) } finally { notificationController.destroy() }
    }

    private fun tapRestoreNotification(notificationService: KeepAliveService) {
        shadowOf(Looper.getMainLooper()).idle()
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val intent = shadowOf(manager).getNotification(1).contentIntent
        val application = shadowOf(RuntimeEnvironment.getApplication())
        while (application.nextStartedService != null) { /* Drain the initial keep-alive start. */ }
        intent.send()
        val delivered = application.nextStartedService
        assertEquals(KeepAliveService::class.java.name, delivered.component!!.className)
        notificationService.onStartCommand(delivered, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun hideFromBubbleMenu() {
        val bubble = text("Jev").parent as View
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 12f, 12f, 0)
        bubble.dispatchTouchEvent(down); down.recycle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(550))
        val up = MotionEvent.obtain(now, now + 550, MotionEvent.ACTION_UP, 12f, 12f, 0)
        bubble.dispatchTouchEvent(up); up.recycle()
        val hide = text("隐藏助手（本次）")
        assertTrue(hide.isShown)
        hide.performClick()
        assertTrue(windows.views.isEmpty())
    }

    private fun foreground(pkg: String) {
        service.currentRoot = AccessibilityNodeInfo.obtain().apply {
            packageName = pkg
            ReflectionHelpers.setField(this, "mWindowId", 7)
        }
    }

    /** Android may report the touched overlay as active while the chat keeps input focus. */
    private fun assistantWindowOver(chat: AccessibilityNodeInfo): AccessibilityWindowInfo {
        val view = windows.views.single()
        val attachInfo = ReflectionHelpers.getField<Any>(view, "mAttachInfo")
        ReflectionHelpers.setField(attachInfo, "mAccessibilityWindowId", 42)
        service.currentRoot = view.createAccessibilityNodeInfo().apply { packageName = service.packageName }
        val overlay = ReflectionHelpers.getField<OverlayController>(service, "overlay")
        assertTrue("Fixture must identify the real overlay window", overlay.ownsAccessibilityWindow(42))
        val window = AccessibilityWindowInfo.obtain().also {
            shadowOf(it).apply {
                setId(chat.windowId); setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setFocused(true); setRoot(chat)
            }
        }
        shadowOf(service).setWindows(listOf(window))
        return window
    }

    private fun text(value: String): TextView = descendants(windows.views.single())
        .filterIsInstance<TextView>().first { it.text.toString() == value }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun event(type: Int) {
        val event = AccessibilityEvent.obtain(type)
        service.onAccessibilityEvent(event); event.recycle()
        shadowOf(Looper.getMainLooper()).idle()
    }
}
