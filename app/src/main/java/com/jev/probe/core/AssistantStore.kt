package com.jev.probe.core

import android.content.Context
import com.jev.probe.jev.Lang

/** Separate private UI store; existing API settings and their migration are untouched. */
class AssistantStore(context: Context) {
    private val prefs = context.getSharedPreferences("jev_translation_tools", Context.MODE_PRIVATE)
    var recentCount: Int
        get() = prefs.getInt("recent_count", 3).takeIf { it in IncomingMessages.counts } ?: 3
        set(value) { prefs.edit().putInt("recent_count", value).apply() }
    var target: Lang
        get() = Lang.fromCode(prefs.getString("target_language", "en") ?: "en") ?: Lang.EN
        set(value) { prefs.edit().putString("target_language", value.code).apply() }
    fun phrases(): List<QuickPhrase> = QuickPhrases.decode(prefs.getString("quick_phrases", null))
    fun savePhrases(items: List<QuickPhrase>) {
        check(prefs.edit().putString("quick_phrases", QuickPhrases.encode(items)).commit()) { "常用句保存失败，请重试" }
    }
}
