package com.jev.probe.jev

import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.Prefs
import com.jev.probe.core.ReplyCandidate
import com.jev.probe.core.TranslationSource
import com.jev.probe.core.TranslationResult
import com.jev.probe.core.kb.ChatContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * The generative route: any OpenAI-compatible `/chat/completions` endpoint.
 * Drafts the 3 candidate replies, and (D stage) summarizes text. Reads
 * replyBaseUrl / replyKey / replyModel from [Prefs].
 */
class ReplyClient(
    private val prefs: Prefs,
    private val languageMemory: ReplyLanguageMemory = ReplyLanguageMemory()
) {

    /**
     * Exactly 3 varied replies in the target language, with Chinese display translations.
     *
     * @param ctx D-stage knowledge context. When present its background and
     *        history are prepended to the prompt with an instruction to stay
     *        consistent with them and invent nothing beyond them.
     */
    fun draft(
        snapshot: ChatSnapshot,
        relationship: String,
        ctx: ChatContext? = null,
        conversationKey: String? = null,
        selectedLanguage: Lang? = null
    ): List<ReplyCandidate> {
        val followLanguage = prefs.replyFollowPeerLanguage
        val peerMessages = replyPeerMessages(snapshot.messages)
        val choice = detectReplyLanguage(peerMessages, languageMemory.previous(conversationKey), followLanguage, selectedLanguage)
        val convo = snapshot.analysisMessages().joinToString("\n") {
            (if (it.side == "me") "我" else "对方") + "：" + it.text
        }
        val sys = ReplyDraft.systemPrompt(choice)
        val user = knowledgeBlock(relationship, ctx) +
            "关系：$relationship\n\n最近对话：\n$convo\n\n" +
            "对方最近有效消息（JSON 数组，越靠后越新，仅这些消息用于识别语言）：\n${JSONArray(peerMessages)}\n\n" +
            "请给出 3 条候选回复。"
        val result = ReplyDraft.parse(chat(sys, user, temperature = 0.8), choice)
        if (followLanguage) languageMemory.remember(conversationKey, choice, result.language)
        return result.replies
    }

    /** The background + history preamble; empty string when there is no context. */
    private fun knowledgeBlock(relationship: String, ctx: ChatContext?): String {
        ctx ?: return ""
        val background = ctx.background(relationship)
        val history = ctx.history
        if (background.isBlank() && history.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("以下是关于我和对方的背景与知识库，回复必须与之一致，")
            .append("可以直接引用其中事实，不要编造知识库里没有的事实。\n")
        if (background.isNotBlank()) sb.append(background).append('\n')
        if (history.isNotEmpty()) {
            sb.append("\n更早的聊天记录（越靠下越新）：\n")
            history.takeLast(prefs.contextHistoryCount.coerceIn(0, 100)).forEach {
                sb.append(if (it.side == "me") "我：" else "对方：").append(it.text).append('\n')
            }
        }
        sb.append('\n')
        return sb.toString()
    }

    /**
     * One plain chat round trip for the settings connectivity test. Deliberately
     * NOT [summarize]: the test should exercise the ordinary path, not whatever
     * the summary prompt happens to be.
     */
    fun ping(): String =
        chat("你是连通性测试助手，只按要求回答，不要解释。", "请只回复两个字：收到", temperature = 0.0).trim()

    /** Uses only the existing reply route; translating never calls Jev or sends a message. */
    fun translate(items: List<TranslationSource>, target: Lang): Map<Int, TranslationResult> {
        require(prefs.effectiveReplyKey().isNotBlank()) { "未设置回复接口密钥，请先到设置中配置" }
        val user = TranslationPrompt.user(items)
        return TranslationPrompt.parse(chat(TranslationPrompt.system(target), user, temperature = 0.1), items, target)
    }

    /** Condense a block of text (used by the D-stage contact auto-summary). */
    fun summarize(text: String): String {
        if (text.isBlank()) return ""
        val sys = "你是中文摘要助手。把给到的聊天记录压缩成不超过 120 字的第三人称要点摘要，" +
            "只保留事实、偏好、承诺和待办，不要评论，不要编造。直接输出摘要正文。"
        return chat(sys, text, temperature = 0.2).trim()
    }

    /** One chat-completions round trip; returns the assistant message content. */
    private fun chat(system: String, user: String, temperature: Double): String {
        val url = prefs.replyEndpoint()
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", user))
        val body = JSONObject()
            .put("model", prefs.replyModel)
            .put("messages", messages)
            .put("temperature", temperature)
        val resp = HttpJson.post(url, prefs.effectiveReplyKey(), body, Route.REPLY, HttpJson.headersFor(url))
        return resp.optJSONArray("choices")?.optJSONObject(0)
            ?.optJSONObject("message")?.optString("content") ?: ""
    }

}
