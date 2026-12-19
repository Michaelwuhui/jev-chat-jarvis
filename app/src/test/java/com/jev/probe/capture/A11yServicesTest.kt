package com.jev.probe.capture

import org.junit.Assert.*
import org.junit.Test

/**
 * Pure parsing of `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`. The home
 * screen tells the user whether the service is really on, so the parser must
 * accept the forms different OEM builds write (full class, `pkg/.Class` short
 * form, mixed case) and must never match a different package that happens to
 * reuse the class name.
 */
class A11yServicesTest {

    private val pkg = "com.jev.probe"
    private val component = "com.jev.probe/com.jev.probe.capture.ChatCaptureService"

    @Test fun componentNameIsTheOneTheManifestDeclares() {
        assertEquals("com.jev.probe.capture.ChatCaptureService", A11yServices.CLASS)
        assertEquals(component, A11yServices.component(pkg))
    }

    @Test fun nothingEnabledIsOff() {
        assertFalse(A11yServices.isEnabled(null, pkg))
        assertFalse(A11yServices.isEnabled("", pkg))
        assertFalse(A11yServices.isEnabled(":", pkg))
        assertFalse(A11yServices.isEnabled(
            "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService", pkg))
    }

    @Test fun ourFullComponentIsOn() {
        assertTrue(A11yServices.isEnabled(component, pkg))
        assertTrue(A11yServices.isEnabled(
            "com.android.systemui/com.android.systemui.Some.$component:$component", pkg))
    }

    @Test fun shortFormAndMixedCaseAreTolerated() {
        assertTrue(A11yServices.isEnabled("com.jev.probe/.capture.ChatCaptureService", pkg))
        assertTrue(A11yServices.isEnabled(
            "COM.JEV.PROBE/com.jev.probe.capture.chatcaptureservice", pkg))
    }

    @Test fun anotherPackagesServiceIsNotOurs() {
        assertFalse(A11yServices.isEnabled(
            "com.other.pkg/com.jev.probe.capture.ChatCaptureService", pkg))
        assertFalse(A11yServices.isEnabled(
            "com.jev.probesayer/com.jev.probe.capture.ChatCaptureService", pkg))
        // Same class name, different application id (e.g. a renamed build) is not ours.
        assertFalse(A11yServices.isEnabled(component, "com.jev.assistant"))
    }

    @Test fun malformedEntriesAreIgnored() {
        assertTrue(A11yServices.isEnabled("  :::garbage:: $component ::", pkg))
        assertFalse(A11yServices.isEnabled("com.jev.probe/", pkg))
        assertFalse(A11yServices.isEnabled("/com.jev.probe.capture.ChatCaptureService", pkg))
    }

    @Test fun bothStatesExplainThemselves() {
        assertTrue(A11yServices.summary(true).isNotBlank())
        assertTrue(A11yServices.summary(false).isNotBlank())
        assertNotEquals(A11yServices.summary(true), A11yServices.summary(false))
    }
}
