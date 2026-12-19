package com.jev.probe.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Looper
import com.jev.probe.capture.ocr.ScreenCapture
import com.jev.probe.capture.ocr.ScreenCaptureTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 35])
class AccessibilityModeTest {
    @Test fun onlyOneReaderServiceIsInstalledAndItCannotScreenshot() {
        val context = RuntimeEnvironment.getApplication()
        val services = context.packageManager.queryIntentServices(
            Intent(AccessibilityService.SERVICE_INTERFACE).setPackage(context.packageName),
            PackageManager.GET_META_DATA)
        // 1.5.1 removed the disguised second component: impersonating a system
        // class buys nothing on current WeChat builds and is exactly the kind of
        // declaration another app's scanner may distrust.
        assertEquals("Exactly one accessibility service may be installed", 1, services.size)
        val resolved = services.single()
        assertEquals(A11yServices.CLASS, resolved.serviceInfo.name)
        val info = ReflectionHelpers.callConstructor(AccessibilityServiceInfo::class.java,
            ReflectionHelpers.ClassParameter.from(ResolveInfo::class.java, resolved),
            ReflectionHelpers.ClassParameter.from(Context::class.java, context))
        assertTrue(info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0)
        assertTrue(info.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS != 0)
        assertEquals("Keeping the reader enabled must not advertise screenshot access",
            0, info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT)
    }

    @Test fun defaultCaptureHelperRefusesAllAppsBeforeTouchingTheOverlayOrPlatform() {
        val controller = Robolectric.buildService(ScreenCaptureTest.TestService::class.java).create()
        val service = controller.get()
        var hidden = 0
        var restored = 0
        val capture = ScreenCapture(service, { hidden++ }, { restored++ })
        val results = mutableListOf<ScreenCapture.Result>()
        try {
            for (pkg in listOf("com.tencent.mm", "org.telegram.messenger", "com.tencent.mobileqq")) {
                ReflectionHelpers.setStaticField(ScreenCapture::class.java, "lastAttemptAt", -1000L)
                ReflectionHelpers.setStaticField(ScreenCapture::class.java, "failStreak", 0)
                capture.capture(CaptureTarget(pkg, 7, "客户"), { true }, results::add)
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4))
            }
            assertTrue("No window screenshot API calls", service.windowIds.isEmpty())
            assertEquals("No display screenshot API calls", 0, service.displayShots)
            assertEquals(0, hidden)
            assertEquals(0, restored)
            assertEquals(3, results.size)
            assertTrue(results.all { it is ScreenCapture.Result.Failed })
        } finally { capture.cancel(); controller.destroy() }
    }
}
