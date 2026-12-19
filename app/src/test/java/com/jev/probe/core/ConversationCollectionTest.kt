package com.jev.probe.core

import com.jev.probe.jev.JevQuestions
import com.jev.probe.jev.Lang
import com.jev.probe.jev.detectReplyLanguage
import com.jev.probe.jev.replyPeerMessages
import org.junit.Assert.*
import org.junit.Test

class ConversationCollectionTest {
    private val origin = CollectionOrigin("com.whatsapp", 7, "客户 A")
    private fun active() = ConversationCollection().apply { start(this@ConversationCollectionTest.origin) }
    private fun ConversationCollection.append(text: String) = add(text, this@ConversationCollectionTest.origin, revision)

    @Test fun defaultOffAndStartingDoesNotImportTheOldClipboard() {
        val state = ConversationCollection()
        assertFalse(state.active); assertFalse(state.inUse)
        assertThrows(IllegalArgumentException::class.java) { state.append("此前复制的文字") }
        state.start(origin)
        assertTrue(state.active); assertEquals(0, state.size)
        assertThrows(IllegalArgumentException::class.java) { state.finish() }
        assertTrue(state.active)
    }

    @Test fun preservesOriginalUnicodeLineBreaksAndAmountsExactly() {
        val original = "  Jutro dzwonię, ok?\ną ć č ř ő ű ł · 500 zł\nhttps://example.test/order/A1036  "
        val state = active(); state.append(original)
        assertEquals(original, state.items.single().text)
        assertEquals(original, state.finish().messages.single().text)
    }

    @Test fun duplicatesRequireAnExplicitChoiceButRealRepetitionsAreAllowed() {
        val state = active(); state.append("OK")
        val revision = state.revision
        assertEquals(ConversationCollection.AddResult.DUPLICATE, state.append("OK"))
        assertEquals(1, state.size); assertEquals(revision, state.revision)
        assertEquals(ConversationCollection.AddResult.ADDED, state.add("OK", origin, revision, allowDuplicate = true))
        assertEquals(listOf("OK", "OK"), state.finish().messages.map { it.text })
    }

    @Test fun aPendingClipboardReadCannotAppendAfterCancelOrToANewSession() {
        val state = active(); val old = state.revision
        state.clear(); state.start(origin)
        assertThrows(IllegalArgumentException::class.java) { state.add("过期剪贴板", origin, old) }
        assertEquals(0, state.size)
    }

    @Test fun editingWhileReadIsPendingInvalidatesItsCallback() {
        val state = active(); state.append("hello")
        val old = state.revision
        state.toggleSide(state.items.first().id)
        assertThrows(IllegalArgumentException::class.java) { state.add("晚到的剪贴板", origin, old) }
        assertEquals(1, state.size); assertEquals("me", state.items.single().side)
    }

    @Test fun rejectsAnotherAppWindowOrCustomerWithoutChangingTheList() {
        val state = active(); state.append("客户 A 的消息")
        val others = listOf(CollectionOrigin("org.telegram.messenger", 7, "客户 A"),
            CollectionOrigin("com.whatsapp", 8, "客户 A"), CollectionOrigin("com.whatsapp", 7, "客户 B"),
            CollectionOrigin("com.whatsapp", 7, null))
        for (other in others) assertThrows(IllegalArgumentException::class.java) { state.add("不能混入", other, state.revision) }
        assertEquals(1, state.size)
        assertEquals("客户 A 的消息", state.items.single().text)
    }

    @Test fun reordersAndDeletesWholeMessagesWithoutLosingTheirSpeaker() {
        val state = active(); state.append("old"); state.append("my answer"); state.append("new")
        val ids = state.items.map { it.id }
        state.toggleSide(ids[1]); state.move(ids[2], -1); state.remove(ids[0])
        assertEquals(listOf(Msg("other", "new"), Msg("me", "my answer")), state.finish().messages)
    }

    @Test fun markingEverythingAsMineCannotAccidentallyGenerateAPeerReply() {
        val state = active(); state.append("我的回复"); state.toggleSide(state.items.single().id)
        assertThrows(IllegalArgumentException::class.java) { state.finish() }
        assertTrue(state.active)
        state.toggleSide(state.items.single().id)
        assertEquals("other", state.finish().latestFrom)
    }

    @Test fun completeStopsCollectionAndRequiresResumeBeforeChanges() {
        val state = active(); state.append("first")
        val result = state.finish()
        assertFalse(state.active); assertTrue(state.inUse)
        assertThrows(IllegalArgumentException::class.java) { state.append("should not arrive") }
        assertThrows(IllegalArgumentException::class.java) { state.remove(state.items.first().id) }
        state.resume(); state.append("second")
        assertEquals(1, result.messages.size)
        assertEquals(2, state.finish().messages.size)
    }

    @Test fun rejectsOversizeAndBlankInputWithoutTruncation() {
        val state = active()
        for (text in listOf(" ", "x".repeat(12_001))) {
            assertThrows(IllegalArgumentException::class.java) { state.append(text) }
        }
        assertEquals(0, state.size)
        state.append("a".repeat(12_000)); state.append("b".repeat(12_000))
        assertEquals(24_000, state.totalChars)
        assertThrows(IllegalArgumentException::class.java) { state.append("extra") }
        assertEquals(24_000, state.finish().messages.sumOf { it.text.length })
    }

    @Test fun messageLimitRejectsTheExtraItemInsteadOfDroppingTheOldest() {
        val state = active(); repeat(30) { state.append("message ${it}") }
        assertThrows(IllegalArgumentException::class.java) { state.append("31st") }
        assertEquals("message 0", state.items.first().text)
        assertEquals("message 29", state.items.last().text)
    }

    @Test fun allCollectedMessagesReachJudgmentAndReplyContextInOrder() {
        val state = active(); repeat(15) { state.append("message ${it}") }
        state.toggleSide(state.items[2].id)
        val snapshot = state.finish()
        val chat = JevQuestions.buildState(snapshot, "客服").getJSONObject("chat")
        val sent = chat.getJSONArray("messages")
        assertEquals(15, sent.length())
        assertEquals("message 0", sent.getJSONObject(0).getString("text"))
        assertEquals("me", sent.getJSONObject(2).getString("from"))
        assertEquals("message 14", sent.getJSONObject(14).getString("text"))
        assertEquals(snapshot.messages, snapshot.analysisMessages())
        assertTrue(snapshot.manuallyCollected)
    }

    @Test fun ordinaryScreenCaptureRetainsItsTenMessageWindow() {
        val snapshot = ChatSnapshot("客户", (0..14).map { Msg("other", "${it}") })
        assertEquals(10, snapshot.analysisMessages().size)
        val sent = JevQuestions.buildState(snapshot, "").getJSONObject("chat").getJSONArray("messages")
        assertEquals(10, sent.length()); assertEquals("5", sent.getJSONObject(0).getString("text"))
    }

    @Test fun translateAllExcludesMineAndReplyLanguageUsesTheActualPeer() {
        val state = active(); repeat(14) { state.append("customer ${it}") }
        state.append("Jutro dzwonię, ok?"); state.append("我之前用中文回复")
        state.toggleSide(state.items.last().id)
        val snapshot = state.finish()
        assertEquals(15, IncomingMessages.select(snapshot, IncomingMessages.ALL_COLLECTED).size)
        assertEquals(3, IncomingMessages.select(snapshot, 3).size)
        val peer = replyPeerMessages(snapshot.messages)
        assertEquals("Jutro dzwonię, ok?", peer.last())
        assertEquals(Lang.PL, detectReplyLanguage(peer).language)
    }

    @Test fun endingClearsAllContentAndOrigin() {
        val state = active(); state.append("private email body"); state.finish(); state.clear()
        assertFalse(state.inUse); assertNull(state.origin); assertEquals(0, state.totalChars)
        assertTrue(state.items.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { state.snapshot() }
    }
}
