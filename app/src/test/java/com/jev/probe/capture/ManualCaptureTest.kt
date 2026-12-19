package com.jev.probe.capture

import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import org.junit.Assert.*
import org.junit.Test

class ManualCaptureTest {
    @Test fun unadaptedAppsCanAnalyzeWithoutAnyCachedMessages() {
        // WhatsApp/Telegram have no adapter: the original nullable cache callback did nothing here.
        assertEquals(ManualCaptureRoute.SCREENSHOT, ManualCaptureRoute.select(false, null, true))
    }

    @Test fun reanalyzingUnadaptedAppsRequiresANewScreenInsteadOfOldOcrText() {
        val old = ChatSnapshot("上一位客户", listOf(Msg("other", "Jutro dzwonię, ok?")), speakersKnown = false)
        assertEquals(ManualCaptureRoute.SCREENSHOT, ManualCaptureRoute.select(false, old, true))
    }

    @Test fun explicitUnadaptedCaptureDoesNotDependOnAutomaticFallbackSetting() {
        assertEquals(ManualCaptureRoute.SCREENSHOT, ManualCaptureRoute.select(false, null, false))
    }

    @Test fun adaptedChatUsesReadableUnicodeTextWithoutRequiringOcr() {
        val current = ChatSnapshot("客户", listOf(Msg("other", "ą ć č ř ő ű ł")))
        assertEquals(ManualCaptureRoute.CHAT_TEXT, ManualCaptureRoute.select(true, current, false))
    }

    @Test fun knownNonChatScreenIsNotMistakenForAnEmptyChat() {
        assertEquals(ManualCaptureRoute.NOT_IN_CHAT, ManualCaptureRoute.select(true, null, true))
    }

    @Test fun textlessAdaptedChatRespectsDisabledFallback() {
        val current = ChatSnapshot("客户", emptyList())
        assertEquals(ManualCaptureRoute.SCREENSHOT, ManualCaptureRoute.select(true, current, true))
        assertEquals(ManualCaptureRoute.OCR_DISABLED, ManualCaptureRoute.select(true, current, false))
    }

    @Test fun captureBelongsToTheRequestedAppWindowAndConversation() {
        val target = CaptureTarget("com.whatsapp", 12, "客户 A")
        assertTrue(target.matches(CaptureTarget("com.whatsapp", 12, "客户 A")))
        assertFalse(target.matches(CaptureTarget("org.telegram.messenger", 12, "客户 A")))
        assertFalse(target.matches(CaptureTarget("com.whatsapp", 13, "客户 A")))
        assertFalse(target.matches(CaptureTarget("com.whatsapp", 12, "客户 B")))
        assertFalse(target.matches(CaptureTarget("com.whatsapp", 12, null)))
        assertFalse(target.matches(CaptureTarget("com.jev.probe", 12, "客户 A")))
        assertFalse(target.matches(null))
    }

    @Test fun unreadableTitleStillRequiresTheSameAppWindow() {
        val target = CaptureTarget("org.telegram.messenger", 25, null)
        assertTrue(target.matches(CaptureTarget("org.telegram.messenger", 25, null)))
        assertFalse(target.matches(CaptureTarget("org.telegram.messenger", 26, null)))
        assertFalse(target.matches(CaptureTarget("com.whatsapp", 25, null)))
    }

    @Test fun invalidCaptureIdentityCannotAuthorizeAResult() {
        val blank = CaptureTarget("", 0, null)
        val missingWindow = CaptureTarget("com.whatsapp", -1, null)
        assertFalse(blank.matches(blank))
        assertFalse(missingWindow.matches(missingWindow))
    }
}
