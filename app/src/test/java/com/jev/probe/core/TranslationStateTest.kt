package com.jev.probe.core

import com.jev.probe.jev.Lang
import org.junit.Assert.*
import org.junit.Test

class TranslationStateTest {
    @Test fun onlyPeerMessagesCountAndOriginalIdsStayStable() {
        val snapshot = ChatSnapshot("客户", listOf(Msg("other", "first"), Msg("me", "自己中文"), Msg("other", " "),
            Msg("other", "A1036"), Msg("me", "second self"), Msg("other", "third"), Msg("other", "fourth")))
        assertEquals(listOf(3, 5, 6), IncomingMessages.select(snapshot, 3).map { it.id })
        assertEquals(4, IncomingMessages.select(snapshot, 10).size)
    }
    @Test fun unknownOcrSpeakersRequireExplicitSelection() {
        val snapshot = ChatSnapshot(null, listOf(Msg("other", "my message"), Msg("other", "customer message")), speakersKnown = false)
        assertTrue(IncomingMessages.select(snapshot, 3).isEmpty())
        assertEquals(listOf(TranslationSource(1, "customer message")), IncomingMessages.select(snapshot, 3, setOf(1, 999)))
    }
    @Test fun olderRequestCannotOverwriteEditedText() {
        val draft = TranslationDraftState(Lang.PL)
        draft.setSource("先查订单"); val first = draft.begin()
        draft.setSource("先查库存"); val second = draft.begin()
        assertFalse(draft.complete(first, TranslationResult("旧译文", Lang.EN))); assertNull(draft.result)
        assertNull(draft.sourceLanguage)
        assertTrue(draft.complete(second, TranslationResult("nowa odpowiedź", Lang.ZH))); assertEquals("nowa odpowiedź", draft.result)
        assertEquals(Lang.ZH, draft.sourceLanguage)
    }
    @Test fun changingLanguageImmediatelyRemovesSendableText() {
        val draft = TranslationDraftState(Lang.EN)
        draft.setSource("你好"); val request = draft.begin(); draft.complete(request, TranslationResult("Hello", Lang.ZH))
        draft.setTarget(Lang.HU); assertNull(draft.result); assertNull(draft.sourceLanguage)
        val next = draft.begin(); assertEquals(Lang.HU, next.target)
        assertFalse(draft.complete(request, TranslationResult("Hello again", Lang.ZH))); assertTrue(draft.busy)
        assertNull(draft.sourceLanguage)
    }
    @Test fun cancelledAndDuplicateCallbacksAreIgnored() {
        val draft = TranslationDraftState(Lang.CS)
        draft.setSource("谢谢"); val request = draft.begin(); draft.invalidate()
        assertFalse(draft.complete(request, TranslationResult("stale", Lang.PL))); assertFalse(draft.busy)
        val next = draft.begin(); assertTrue(draft.complete(next, TranslationResult("Díky", Lang.ZH)))
        assertFalse(draft.complete(next, TranslationResult("second result", Lang.EN))); assertEquals("Díky", draft.result)
        assertEquals(Lang.ZH, draft.sourceLanguage)
    }
    @Test fun editingSourceClearsItsLanguageAndLateCallbackCannotRestoreIt() {
        val draft = TranslationDraftState(Lang.ZH)
        draft.setSource("Jutro dzwonię, ok?")
        val first = draft.begin(); draft.complete(first, TranslationResult("明天打电话，好吗？", Lang.PL))
        assertEquals(Lang.PL, draft.sourceLanguage)
        draft.setSource("Can you call me tomorrow?")
        assertNull(draft.sourceLanguage); assertNull(draft.result)
        val second = draft.begin(); draft.complete(second, TranslationResult("明天能给我打电话吗？", Lang.EN))
        assertFalse(draft.complete(first, TranslationResult("旧译文", Lang.PL)))
        assertEquals(Lang.EN, draft.sourceLanguage)
        assertEquals("明天能给我打电话吗？", draft.result)
    }
    @Test fun retryFailureClearsBothLanguageAndTranslation() {
        val draft = TranslationDraftState(Lang.ZH)
        draft.setSource("Zavolám zítra, jo?")
        draft.complete(draft.begin(), TranslationResult("明天打电话，好吗？", Lang.CS))
        val retry = draft.begin()
        assertNull(draft.sourceLanguage); assertNull(draft.result)
        assertTrue(draft.complete(retry, null))
        assertNull(draft.sourceLanguage); assertNull(draft.result); assertFalse(draft.busy)
    }
    @Test fun resultContainsOnlyTranslatedTextAndNoLanguageLabel() {
        val draft = TranslationDraftState(Lang.PL)
        val text = "  ą ć č ř ő ű ł\n500 zł — ok?  "
        draft.setSource("好的")
        draft.complete(draft.begin(), TranslationResult(text, Lang.ZH))
        assertEquals(text, draft.result)
        assertEquals(Lang.ZH, draft.sourceLanguage)
    }
    @Test fun emptyAndExcessiveInputAreRejectedWithoutTruncation() {
        val draft = TranslationDraftState(Lang.ZH)
        assertThrows(IllegalArgumentException::class.java) { draft.begin() }
        draft.setSource("x".repeat(12_001))
        assertThrows(IllegalArgumentException::class.java) { draft.begin() }
        assertEquals(12_001, draft.source.length)
    }
    @Test fun insertsAtCaretPreservingBothSidesAndUnicode() {
        assertEquals(PhraseInsertion.Result("前常用句后", 4), PhraseInsertion.insert("前后", "常用句", 1))
        assertEquals("ąćčřőűł", PhraseInsertion.insert("ąćčř", "őűł", -1).text)
        assertEquals("😀好", PhraseInsertion.insert("😀", "好", 1).text)
    }
    @Test fun fillGuardRejectsOwnWindowAnotherAppAndAnotherConversation() {
        val target = FillTarget("chat.app", "客户 A")
        assertTrue(target.matches("chat.app", "客户 A", "jev.app", true))
        assertFalse(target.matches("chat.app", "客户 B", "jev.app", true))
        assertFalse(target.matches("other.app", "客户 A", "jev.app", true))
        assertFalse(target.matches("jev.app", "客户 A", "jev.app", false))
        assertFalse(FillTarget("jev.app", null).matches("jev.app", null, "jev.app", false))
    }
    @Test fun unknownAdapterStillRequiresTheSameExternalApp() {
        val target = FillTarget("com.whatsapp", null)
        assertTrue(target.matches("com.whatsapp", null, "jev.app", false))
        assertFalse(target.matches(null, null, "jev.app", false))
        assertFalse(FillTarget("", null).matches("", null, "jev.app", false))
    }
}
