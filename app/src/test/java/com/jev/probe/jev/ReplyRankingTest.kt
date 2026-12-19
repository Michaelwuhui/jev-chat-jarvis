package com.jev.probe.jev

import com.jev.probe.core.ReplyCandidate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReplyRankingTest {
    @Test fun reorderedRepliesKeepTheirOwnChineseTranslationAndOriginalText() {
        val candidates = listOf(
            ReplyCandidate("Jasne, jutro pogadamy.", "好，明天再聊。"),
            ReplyCandidate("Dobrze, czekam na telefon.", "好，我等你的电话。"),
            ReplyCandidate("Jutro będzie dobrze.", "明天就好。")
        )
        val response = JSONObject().put("reply_language", "pl").put("replies", JSONArray(candidates.map {
            JSONObject().put("text", it.text).put("chinese_translation", it.chineseTranslation)
        }))
        val parsed = ReplyDraft.parse(response.toString(), ReplyLanguageChoice(Lang.PL)).replies
        val ranked = JudgeClient.parseRanked(JSONObject().put("probabilities", JSONObject()
            .put("reply_a", 0.1).put("reply_b", 0.8).put("reply_c", 0.3)), parsed)
        assertEquals(listOf(1, 2, 0).map { candidates[it].text }, ranked.map { it.text })
        assertEquals(listOf(1, 2, 0).map { candidates[it].chineseTranslation }, ranked.map { it.chineseTranslation })
        assertEquals(listOf(0.8, 0.3, 0.1), ranked.map { it.prob })
        assertTrue(ranked.none { it.text.contains("中文对照") || it.text.contains(it.chineseTranslation!!) })
    }

    @Test fun duplicateOriginalsDoNotCollapseOrMisassociateTranslations() {
        val candidates = listOf(
            ReplyCandidate("OK", "好的。"),
            ReplyCandidate("OK", "可以。"),
            ReplyCandidate("Thanks", "谢谢。")
        )
        val ranked = JudgeClient.parseRanked(JSONObject().put("probabilities", JSONObject()
            .put("reply_a", 0.2).put("reply_b", 0.7).put("reply_c", 0.1)), candidates)
        assertEquals(listOf("OK", "OK", "Thanks"), ranked.map { it.text })
        assertEquals(listOf("可以。", "好的。", "谢谢。"), ranked.map { it.chineseTranslation })
    }

    @Test fun absentScoresKeepAllPairsInTheirOriginalOrderIncludingChineseReplies() {
        val candidates = listOf(ReplyCandidate("好的"), ReplyCandidate("可以"), ReplyCandidate("没问题"))
        val ranked = JudgeClient.parseRanked(null, candidates)
        assertEquals(candidates.map { it.text }, ranked.map { it.text })
        assertTrue(ranked.all { it.chineseTranslation == null && it.prob == 0.0 })
    }

    @Test fun rankingPreservesAccentsWhitespaceAndLineBreaksInBothFields() {
        val originals = listOf("  ą ć č ř ő ű ł  ", "Zítra\n📞", "Cafe\u0301")
        val translations = listOf("  重音字母示例  ", "明天\n电话", "咖啡")
        val candidates = originals.mapIndexed { i, text -> ReplyCandidate(text, translations[i]) }
        val ranked = JudgeClient.parseRanked(null, candidates)
        assertEquals(originals, ranked.map { it.text })
        assertEquals(translations, ranked.map { it.chineseTranslation })
    }
}
