package com.jev.probe.capture.ocr

import android.accessibilityservice.AccessibilityService
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import com.jev.probe.capture.CaptureTarget
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ServiceController
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenCaptureTest {
    class TestService : AccessibilityService() {
        val windowIds = mutableListOf<Int>()
        var displayShots = 0
        var throwOnWindow = false
        val callbacks = mutableListOf<TakeScreenshotCallback>()
        override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
        override fun onInterrupt() {}
        override fun takeScreenshotOfWindow(windowId: Int, executor: Executor, callback: TakeScreenshotCallback) {
            windowIds += windowId
            if (throwOnWindow) throw SecurityException("refused")
            callbacks += callback
        }
        override fun takeScreenshot(displayId: Int, executor: Executor, callback: TakeScreenshotCallback) {
            displayShots++
            callbacks += callback
        }
    }

    private lateinit var controller: ServiceController<TestService>
    private lateinit var service: TestService
    private lateinit var capture: ScreenCapture
    private var hidden = 0
    private var restored = 0
    private val target = CaptureTarget("org.telegram.messenger", 7, "客户")
    private val results = mutableListOf<ScreenCapture.Result>()

    @Before fun setup() {
        ReflectionHelpers.setStaticField(ScreenCapture::class.java, "lastAttemptAt", -1000L)
        ReflectionHelpers.setStaticField(ScreenCapture::class.java, "failStreak", 0)
        controller = Robolectric.buildService(TestService::class.java).create()
        service = controller.get()
        // Exercise the retained driver's lifecycle independently of the shipped
        // reader policy. AccessibilityModeTest verifies the default is disabled.
        capture = ScreenCapture(service, { hidden++ }, { restored++ }, captureEnabled = true)
    }

    @After fun cleanup() { capture.cancel(); controller.destroy() }

    @Test fun weChatIsRejectedAtTheApiBoundaryWithoutHidingOrTakingAScreenshot() {
        capture.capture(target.copy(packageName = "com.tencent.mm"), { true }, results::add)
        advance(4000)
        assertTrue(service.windowIds.isEmpty())
        assertEquals(0, service.displayShots)
        assertEquals(0, hidden)
        assertEquals(ScreenCapture.CODE_WECHAT_DISABLED, (results.single() as ScreenCapture.Result.Failed).code)
    }

    @Test fun invalidWindowNeverFallsBackToTheDisplay() {
        capture.capture(target.copy(windowId = -1), { true }, results::add)
        advance(4000)
        assertTrue(service.windowIds.isEmpty())
        assertEquals(0, service.displayShots)
        assertEquals(0, hidden)
        assertEquals(1, results.size)
    }

    @Test fun manualCaptureUsesTheVerifiedWindowAndStopsAfterASecurityRefusal() {
        capture.capture(target, { true }, results::add)
        advance(120)
        assertEquals(listOf(7), service.windowIds)
        service.callbacks.single().onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW)
        advance(60_000)
        assertEquals(listOf(7), service.windowIds)
        assertEquals(0, service.displayShots)
        assertEquals(1, restored)
        assertEquals(1, results.size)
    }

    @Test fun windowApiExceptionNeverStartsAWholeDisplayScreenshot() {
        service.throwOnWindow = true
        capture.capture(target, { true }, results::add)
        advance(4000)
        assertEquals(listOf(7), service.windowIds)
        assertEquals(0, service.displayShots)
        assertEquals(1, restored)
        assertEquals(1, results.size)
    }

    @Test fun changingTheTargetBeforeTheScheduledShotMakesNoPlatformRequest() {
        var current = true
        capture.capture(target, { current }, results::add)
        current = false
        advance(4000)
        assertTrue(service.windowIds.isEmpty())
        assertEquals(0, service.displayShots)
        assertEquals(1, restored)
        assertEquals(1, results.size)
    }

    @Test fun cancellingBeforeTheShotRemovesItsScheduledWork() {
        capture.capture(target, { true }, results::add)
        capture.cancel()
        advance(4000)
        assertTrue(service.windowIds.isEmpty())
        assertEquals(1, restored)
        assertEquals(1, results.size)
    }

    @Test fun losingWindowAccessDuringTheDelayRestoresUiWithoutTakingAScreenshot() {
        capture.capture(target, { throw SecurityException("access revoked") }, results::add)
        advance(4000)
        assertTrue(service.windowIds.isEmpty())
        assertEquals(0, service.displayShots)
        assertEquals(1, restored)
        assertEquals(1, results.size)
    }

    @Test fun cancellingAnInflightShotIgnoresItsLateFailureAndTimeout() {
        capture.capture(target, { true }, results::add)
        advance(120)
        capture.cancel()
        service.callbacks.single().onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        advance(4000)
        assertEquals(1, results.size)
        assertEquals(1, restored)
    }

    @Test fun timeoutFinishesOnceWithoutRetryingAndLateFailureCannotReopenUi() {
        capture.capture(target, { true }, results::add)
        advance(4000)
        assertEquals(ScreenCapture.CODE_TIMEOUT, (results.single() as ScreenCapture.Result.Failed).code)
        service.callbacks.single().onFailure(AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR)
        advance(60_000)
        assertEquals(1, results.size)
        assertEquals(1, service.windowIds.size)
        assertEquals(1, restored)
    }

    @Test fun overlappingManualRequestsDoNotTakeTwoScreenshots() {
        capture.capture(target, { true }, results::add)
        val second = mutableListOf<ScreenCapture.Result>()
        capture.capture(target, { true }, second::add)
        assertEquals(ScreenCapture.CODE_BUSY, (second.single() as ScreenCapture.Result.Failed).code)
        advance(120)
        assertEquals(listOf(7), service.windowIds)
        assertEquals(1, hidden)
    }

    @Test fun lateCallbackCannotCancelTheNextUserRequestedCapture() {
        capture.capture(target, { true }, results::add)
        advance(120)
        capture.cancel()
        advance(1000)
        val next = mutableListOf<ScreenCapture.Result>()
        capture.capture(target.copy(windowId = 8), { true }, next::add)
        advance(120)
        service.callbacks.first().onFailure(1)
        assertTrue(next.isEmpty())
        service.callbacks.last().onFailure(6)
        assertEquals(listOf(7, 8), service.windowIds)
        assertEquals(1, next.size)
        assertEquals(2, restored)
    }

    private fun advance(ms: Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms)) }
}
