package com.jev.probe.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class QuickPhrase(val id: String, val text: String)

/** Plain data; custom text never goes into logs or model requests until inserted and translated. */
object QuickPhrases {
    const val MAX_COUNT = 50
    const val MAX_LENGTH = 1000
    val defaults = listOf(
        QuickPhrase("greeting", "你好，有什么可以帮你？"),
        QuickPhrase("order-number", "麻烦发一下订单号，我帮你查一下。"),
        QuickPhrase("check-order", "我先帮你查一下订单，确认后回复你。"),
        QuickPhrase("thanks", "谢谢你的耐心等待。")
    )

    fun save(items: List<QuickPhrase>, id: String?, raw: String): List<QuickPhrase> {
        val text = raw.trim()
        require(text.isNotEmpty()) { "请先输入常用句" }
        require(text.length <= MAX_LENGTH) { "常用句最多 ${MAX_LENGTH} 字符" }
        require(items.none { it.id != id && it.text == text }) { "这句话已经保存了" }
        if (id == null) {
            require(items.size < MAX_COUNT) { "最多保存 ${MAX_COUNT} 条常用句，请先整理已有句子" }
            return items + QuickPhrase(UUID.randomUUID().toString(), text)
        }
        require(items.any { it.id == id }) { "这条常用句已被删除" }
        return items.map { if (it.id == id) it.copy(text = text) else it }
    }

    fun encode(items: List<QuickPhrase>): String = JSONArray(items.map {
        JSONObject().put("id", it.id).put("text", it.text)
    }).toString()

    fun decode(raw: String?): List<QuickPhrase> {
        if (raw == null) return defaults
        val array = JSONArray(raw)
        require(array.length() <= MAX_COUNT)
        val items = (0 until array.length()).map { i ->
            val obj = array.getJSONObject(i)
            val id = obj.get("id"); val text = obj.get("text")
            require(id is String && id.isNotBlank() && text is String && text.isNotBlank() && text.length <= MAX_LENGTH)
            QuickPhrase(id, text)
        }
        require(items.map { it.id }.distinct().size == items.size)
        return items // An explicitly empty list stays empty; never re-seed deleted phrases.
    }
}
