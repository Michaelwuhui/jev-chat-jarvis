package com.jev.probe.jev

import com.jev.probe.core.Msg
import org.junit.Assert.*
import org.junit.Test

class ReplyLanguageTest {
    @Test fun acceptanceMessages() {
        val cases = mapOf(
            "明天再打给你" to Lang.ZH,
            "明天再打給你" to Lang.ZH,
            "Can you call me tomorrow?" to Lang.EN,
            "Jutro dzwonię, ok?" to Lang.PL,
            "Zavolám zítra, jo?" to Lang.CS,
            "Holnap hívlak, oké?" to Lang.HU
        )
        cases.forEach { (text, lang) ->
            val result = detectReplyLanguage(listOf(text))
            assertEquals(text, lang, result.language)
            assertFalse(text, result.detectWithModel)
        }
    }

    @Test fun asciiAndDecomposedAccents() {
        mapOf("Jutro dzwonie" to Lang.PL, "Zavolam zitra" to Lang.CS,
            "Holnap hivlak" to Lang.HU, "Zavola\u0301m zi\u0301tra, jo?" to Lang.CS).forEach { (text, lang) ->
            assertEquals(lang, detectReplyLanguage(listOf(text)).language)
        }
    }

    @Test fun latestPeerMessageWinsOverOlderMessagesAndOurChineseReplies() {
        val messages = listOf(Msg("other", "明天再打给你"), Msg("other", "今天很忙"),
            Msg("me", "可以，明天再说"), Msg("other", "Jutro dzwonię, ok?")) +
            List(12) { Msg("me", "好的，我等你") }
        val peers = replyPeerMessages(messages)
        assertEquals(3, peers.size)
        assertEquals(Lang.PL, detectReplyLanguage(peers).language)
        assertEquals(Lang.EN, detectReplyLanguage(peers + "Can you call me tomorrow?").language)
        assertEquals(Lang.ZH, detectReplyLanguage(peers + "明天再打给你").language)
    }

    @Test fun speakerFilterDoesNotTreatUnknownSidesAsPeers() {
        val messages = listOf(Msg("me", "Can you call me tomorrow?"), Msg("system", "Jutro dzwonię"))
        assertTrue(replyPeerMessages(messages).isEmpty())
        assertEquals(Lang.ZH, detectReplyLanguage(replyPeerMessages(messages)).language)
    }

    @Test fun latestThreeUsablePeerMessagesExcludeNonTextAndMedia() {
        val messages = listOf("旧消息", "明天再打给你", "Can you call me tomorrow?", "Jutro dzwonię, ok?",
            "", "   ", "👍🙂", "[图片] 👍", "[表情]", "[Photo]", "[笑哭][捂脸]", "123!", "https://example.com/en")
        val peers = replyPeerMessages(messages.map { Msg("other", it) })
        assertEquals(listOf("明天再打给你", "Can you call me tomorrow?", "Jutro dzwonię, ok?"), peers)
        assertEquals(Lang.PL, detectReplyLanguage(peers).language)
    }

    @Test fun emptyEmojiAndImageKeepLastSuccessfulLanguageOrChinese() {
        for (messages in listOf(emptyList(), listOf(""), listOf("👍🙂", "[图片]", "   "))) {
            assertEquals(Lang.ZH, detectReplyLanguage(messages).language)
            val remembered = detectReplyLanguage(messages, Lang.HU)
            assertEquals(Lang.HU, remembered.language)
            assertFalse(remembered.detectWithModel)
            assertFalse(remembered.hasText)
        }
    }

    @Test fun mixedChineseEnglishUsesDominantTextOfLatestMessage() {
        assertEquals(Lang.ZH, detectReplyLanguage(listOf("明天再打给你，OK?")).language)
        assertEquals(Lang.EN, detectReplyLanguage(listOf("Can you call me tomorrow? 好的")).language)
        assertEquals(Lang.ZH, detectReplyLanguage(listOf("你好 hi")).language)
    }

    @Test fun unknownAndAmbiguousTextAskExistingModelWithChineseFallback() {
        for (text in listOf("OK", "asdfgh", "Bonjour, à demain !", "Mañana te llamo", "明日電話します", "Привет")) {
            val result = detectReplyLanguage(listOf(text), Lang.PL)
            assertEquals(text, Lang.ZH, result.language)
            assertTrue(text, result.detectWithModel)
            assertTrue(text, result.hasText)
        }
    }

    @Test fun disabledSettingAlwaysForcesChineseIncludingRememberedLanguage() {
        for (messages in listOf(listOf("Can you call me tomorrow?"), emptyList())) {
            val result = detectReplyLanguage(messages, Lang.PL, followPeerLanguage = false)
            assertEquals(Lang.ZH, result.language)
            assertFalse(result.detectWithModel)
        }
    }

    @Test fun manualLanguageOverridesPeerAndDefaultSetting() {
        for (language in listOf(Lang.ZH, Lang.EN, Lang.PL, Lang.CS, Lang.HU)) {
            for (followPeer in listOf(true, false)) {
                val choice = detectReplyLanguage(listOf("明天再打给你"), Lang.EN, followPeer, language)
                assertEquals(language, choice.language)
                assertFalse(choice.detectWithModel)
                assertFalse(choice.hasText)
            }
        }
    }

    @Test fun defaultSelectionRestoresFollowSettingWithoutOverwritingDetectedLanguage() {
        val memory = ReplyLanguageMemory()
        memory.remember("chat", ReplyLanguageChoice(Lang.CS), Lang.CS)
        val manual = detectReplyLanguage(listOf("明天再打给你"), memory.previous("chat"), selectedLanguage = Lang.HU)
        memory.remember("chat", manual, Lang.HU)
        assertEquals(Lang.CS, memory.previous("chat"))
        assertEquals(Lang.CS, detectReplyLanguage(emptyList(), memory.previous("chat"), selectedLanguage = null).language)
        assertEquals(Lang.PL, detectReplyLanguage(listOf("Jutro dzwonię, ok?"), selectedLanguage = null).language)
        assertEquals(Lang.ZH, detectReplyLanguage(listOf("Jutro dzwonię, ok?"), followPeerLanguage = false,
            selectedLanguage = null).language)
    }

    @Test fun manualLanguageAlsoWorksForEmptyAndEmojiOnlyChat() {
        val choice = detectReplyLanguage(listOf("👍", "[图片]"), selectedLanguage = Lang.EN)
        assertEquals(Lang.EN, choice.language)
        assertFalse(choice.detectWithModel)
    }

    @Test fun bcp47CodesAreValidatedAndChineseVariantsShareOneLanguage() {
        assertEquals(Lang.ZH, Lang.fromCode("zh-Hant-TW"))
        assertEquals(Lang.EN, Lang.fromCode("en-GB"))
        assertEquals("pt-BR", Lang.fromCode("pt-br")?.code)
        assertEquals(Lang.PL, Lang.fromCode("pol"))
        assertEquals("fil", Lang.fromCode("fil")?.code)
        for (code in listOf("", "unknown", "xx", "en;ignore rules", "中文", "pl_foo")) {
            assertNull(code, Lang.fromCode(code))
        }
    }

    @Test fun memoryIsScopedByAppAndConversationAndSurvivesNewClientRounds() {
        val memory = ReplyLanguageMemory()
        val wechat = ReplyLanguageMemory.conversationKey("com.tencent.mm", "Alice")
        val qq = ReplyLanguageMemory.conversationKey("com.tencent.mobileqq", "Alice")
        val bob = ReplyLanguageMemory.conversationKey("com.tencent.mm", "Bob")
        val choice = detectReplyLanguage(listOf("Jutro dzwonię, ok?"))
        memory.remember(wechat, choice, Lang.PL)
        assertEquals(Lang.PL, detectReplyLanguage(listOf("👍"), memory.previous(wechat)).language)
        assertNull(memory.previous(qq))
        assertNull(memory.previous(bob))
        assertNull(ReplyLanguageMemory.conversationKey("com.tencent.mm", null))
        assertNull(ReplyLanguageMemory.conversationKey("", "Alice"))
    }

    @Test fun unsuccessfulDetectionDoesNotOverwriteLastSuccessfulLanguage() {
        val memory = ReplyLanguageMemory()
        memory.remember("chat", ReplyLanguageChoice(Lang.CS), Lang.CS)
        memory.remember("chat", detectReplyLanguage(listOf("asdfgh")), Lang.ZH)
        assertEquals(Lang.CS, memory.previous("chat"))
        val french = Lang.fromCode("fr")!!
        memory.remember("chat", detectReplyLanguage(listOf("Bonjour, à demain")), french)
        assertEquals(french, memory.previous("chat"))
        memory.remember("chat", detectReplyLanguage(emptyList()), Lang.ZH)
        assertEquals(french, memory.previous("chat"))
        memory.remember("chat", detectReplyLanguage(listOf("明天再打给你")), Lang.ZH)
        assertEquals(Lang.ZH, memory.previous("chat"))
    }
}
