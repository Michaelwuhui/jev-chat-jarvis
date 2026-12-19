package com.jev.probe.jev

import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Msg
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyDraftTest {
    private fun response(
        code: String,
        replies: List<String>,
        translations: List<String> = replies.indices.map { if (code == "zh") "" else "测试译文${it + 1}" }
    ) = JSONObject().put("reply_language", code).put("replies", JSONArray(replies.mapIndexed { i, text ->
        JSONObject().put("text", text).put("chinese_translation", translations.getOrNull(i))
    })).toString()

    @Test fun allFiveLanguagePromptsHaveMandatoryLanguageAndChatStyleRules() {
        for (language in listOf(Lang.ZH, Lang.EN, Lang.PL, Lang.CS, Lang.HU)) {
            val prompt = ReplyDraft.systemPrompt(ReplyLanguageChoice(language))
            assertTrue(prompt.contains("reply_language 必须为 ${language.code}"))
            assertTrue(prompt.contains("全部 3 条候选回复"))
            assertTrue(prompt.contains("不要加翻译"))
            assertTrue(prompt.contains("不总结、不客套、不三段式"))
            assertTrue(prompt.contains("不编造知识库或聊天上下文以外的事实"))
            assertTrue(prompt.contains("separate chinese_translation field"))
            assertTrue(prompt.contains("must never be appended to the sendable text"))
        }
    }

    @Test fun uncertainLanguageUsesOnlyLatestPeerMessageWithChineseFallback() {
        val prompt = ReplyDraft.systemPrompt(detectReplyLanguage(listOf("Bonjour")))
        assertTrue(prompt.contains("other person's latest usable message"))
        assertTrue(prompt.contains("If uncertain, use zh"))
        assertTrue(prompt.contains("不限于 zh/en/pl/cs/hu"))
    }

    @Test fun acceptsThreeRepliesInEveryRequiredLanguageWithoutChangingText() {
        val cases = mapOf(
            Lang.ZH to listOf("可以，明天聊", "明天等你电话", "好，明天再说"),
            Lang.EN to listOf("Sure, call me tomorrow.", "Yes, tomorrow works.", "Let's talk tomorrow."),
            Lang.PL to listOf("Jasne, jutro pogadamy.", "Dobrze, czekam na telefon.", "Jutro będzie dobrze."),
            Lang.CS to listOf("Jasně, zítra si zavoláme.", "Jo, zítra mám čas.", "Dobře, budu čekat."),
            Lang.HU to listOf("Rendben, holnap beszélünk.", "Jó, várom a hívásod.", "Oké, holnap jó lesz.")
        )
        cases.forEach { (lang, replies) ->
            val result = ReplyDraft.parse(response(lang.code, replies), ReplyLanguageChoice(lang))
            assertEquals(lang, result.language)
            assertEquals(replies, result.replies.map { it.text })
        }
    }

    @Test fun modelCanIdentifyOtherLanguagesInSameResponse() {
        val choice = detectReplyLanguage(listOf("Bonjour, à demain !"))
        val replies = listOf("Oui, à demain !", "D'accord, on s'appelle demain.", "Ça marche !")
        val result = ReplyDraft.parse(response("fr", replies), choice)
        assertEquals("fr", result.language.code)
        assertEquals(replies, result.replies.map { it.text })
    }

    @Test fun uncertainModelFallsBackToChinese() {
        val choice = detectReplyLanguage(listOf("asdfgh"))
        val result = ReplyDraft.parse(response("zh", listOf("没看懂", "这是什么意思？", "能再说一次吗？")), choice)
        assertEquals(Lang.ZH, result.language)
    }

    @Test fun disabledModeRejectsForeignLanguageEvenIfPeerUsedIt() {
        val choice = detectReplyLanguage(listOf("Can you call me tomorrow?"), followPeerLanguage = false)
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(response("en", listOf("Sure", "OK", "Yes")), choice)
        }
    }

    @Test fun selectedLanguageIsMandatoryEvenWhenPeerUsesAnotherLanguage() {
        val choice = detectReplyLanguage(listOf("明天再打给你"), selectedLanguage = Lang.EN)
        val replies = listOf("Sure, call me tomorrow.", "Yes, tomorrow works.", "Let's talk tomorrow.")
        assertTrue(ReplyDraft.systemPrompt(choice).contains("reply_language 必须为 en"))
        assertEquals(replies, ReplyDraft.parse(response("en", replies), choice).replies.map { it.text })
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(response("zh", listOf("可以", "好", "没问题")), choice)
        }
    }

    @Test fun rejectsMismatchedLanguageOrChineseBodyDisguisedAsEnglish() {
        val choice = ReplyLanguageChoice(Lang.EN)
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(response("zh", listOf("可以", "好", "没问题")), choice)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(response("en", listOf("可以", "好", "没问题")), choice)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(response("en", listOf("Sure, call me tomorrow.", "Jutro dzwonię, ok?", "Yes")), choice)
        }
    }

    @Test fun malformedRepliesAreNeverPaddedWithChineseOrPassedAsExplanations() {
        val choice = ReplyLanguageChoice(Lang.PL)
        for (raw in listOf("", "Here are your replies:\nOne\nTwo\nThree", "[\"one\",\"two\",\"three\"]",
            response("pl", listOf("Jasne")), response("pl", listOf("Jasne", "Dobrze", "")),
            response("pl", listOf("Jasne", "Dobrze", "Tak", "Nie")), response("unknown", listOf("a", "b", "c")),
            "{\"reply_language\":\"pl\",\"replies\":[1,null,{}]}")) {
            assertThrows(raw, IllegalArgumentException::class.java) { ReplyDraft.parse(raw, choice) }
        }
    }

    @Test fun jsonFencesAndAccentsArePreservedWithoutTransliterationOrTrimming() {
        val texts = listOf("  ą, ć, č, ř, ő, ű, ł  ", "Zítra 📞", "Cafe\u0301")
        val raw = "```json\n${response("pl", texts)}\n```"
        assertEquals(texts, ReplyDraft.parse(raw, ReplyLanguageChoice(Lang.PL)).replies.map { it.text })
    }

    @Test fun foreignRepliesKeepFaithfulFixtureTranslationsInSeparateFields() {
        val originals = listOf("I can't call tomorrow.", "Is it 500?", "Thanks, I'll think about it.")
        val translations = listOf("我明天不能打电话。", "是 500 吗？", "谢谢，我会考虑一下。")
        val result = ReplyDraft.parse(response("en", originals, translations), ReplyLanguageChoice(Lang.EN))
        assertEquals(originals, result.replies.map { it.text })
        assertEquals(translations, result.replies.map { it.chineseTranslation })
    }

    @Test fun everyForeignReplyMustHaveANonBlankChineseTranslation() {
        val texts = listOf("Sure", "Yes", "OK")
        for (translations in listOf(emptyList(), listOf("可以", "好"), listOf("可以", "", "好"),
            listOf("可以", "   ", "好"), listOf("可以", "See you tomorrow", "好"))) {
            assertThrows(IllegalArgumentException::class.java) {
                ReplyDraft.parse(response("en", texts, translations), ReplyLanguageChoice(Lang.EN))
            }
        }
        for (bad in listOf<Any>(5, JSONObject(), JSONArray(), JSONObject.NULL)) {
            val json = JSONObject(response("en", texts))
            json.getJSONArray("replies").getJSONObject(1).put("chinese_translation", bad)
            assertThrows(IllegalArgumentException::class.java) {
                ReplyDraft.parse(json.toString(), ReplyLanguageChoice(Lang.EN))
            }
        }
    }

    @Test fun chineseRepliesNeverShowDuplicateChineseTranslation() {
        val texts = listOf("可以", "好", "没问题")
        for (translations in listOf(emptyList(), listOf("", "", ""), texts)) {
            val result = ReplyDraft.parse(response("zh", texts, translations), ReplyLanguageChoice(Lang.ZH))
            assertEquals(texts, result.replies.map { it.text })
            assertTrue(result.replies.all { it.chineseTranslation == null })
        }
    }

    @Test fun bareForeignStringsCannotBypassChineseReferenceRequirement() {
        val raw = JSONObject().put("reply_language", "en")
            .put("replies", JSONArray(listOf("Sure", "Yes", "OK"))).toString()
        assertThrows(IllegalArgumentException::class.java) {
            ReplyDraft.parse(raw, ReplyLanguageChoice(Lang.EN))
        }
    }

    @Test fun sendableTextCannotBeMissingOrReplacedByATranslation() {
        for (bad in listOf<Any>("", 5, JSONObject(), JSONObject.NULL)) {
            val json = JSONObject(response("en", listOf("Sure", "Yes", "OK")))
            json.getJSONArray("replies").getJSONObject(1).put("text", bad)
            assertThrows(IllegalArgumentException::class.java) {
                ReplyDraft.parse(json.toString(), ReplyLanguageChoice(Lang.EN))
            }
        }
    }

    @Test fun judgeStateAndRankCriteriaKeepOriginalUnicode() {
        val texts = listOf("Jutro dzwonię, ok?", "Zavolám zítra, jo?", "Holnap hívlak, oké? ą ć č ř ő ű ł")
        val snapshot = ChatSnapshot("会话", texts.map { Msg("other", it) } + Msg("me", "好的"))
        val state = JevQuestions.buildState(snapshot, "朋友").getJSONObject("chat").getJSONArray("messages")
        texts.forEachIndexed { i, text -> assertEquals(text, state.getJSONObject(i).getString("text")) }
        val criteria = JevQuestions.rankQuestion(texts).getJSONObject("best_reply").getJSONObject("criteria")
        listOf("reply_a", "reply_b", "reply_c").forEachIndexed { i, key -> assertEquals(texts[i], criteria.getString(key)) }
    }
}
