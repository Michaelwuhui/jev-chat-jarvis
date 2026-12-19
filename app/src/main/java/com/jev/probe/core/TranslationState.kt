package com.jev.probe.core

import com.jev.probe.jev.Lang

/** IDs refer to captured messages, not model-provided text or list positions after ranking. */
data class TranslationSource(val id: Int, val text: String)
data class TranslatedMessage(val source: TranslationSource, val chinese: String)
/** Language metadata is for display only and must never be appended to copied/filled text. */
data class TranslationResult(val text: String, val sourceLanguage: Lang? = null)

object IncomingMessages {
    val counts = listOf(3, 5, 10)
    const val ALL_COLLECTED = Int.MAX_VALUE

    fun available(snapshot: ChatSnapshot): List<TranslationSource> = snapshot.messages.mapIndexedNotNull { i, msg ->
        if (msg.text.isBlank() || (snapshot.speakersKnown && msg.side != "other")) null
        else TranslationSource(i, msg.text)
    }

    fun select(snapshot: ChatSnapshot, count: Int, confirmedIds: Set<Int> = emptySet()): List<TranslationSource> =
        available(snapshot).filter { snapshot.speakersKnown || it.id in confirmedIds }
            .takeLast(if (snapshot.manuallyCollected && count == ALL_COLLECTED) ALL_COLLECTED else count.takeIf { it in counts } ?: 3)
}

/** Editing source/target invalidates both pending responses and sendable output. */
class TranslationDraftState(initialTarget: Lang) {
    data class Request(val version: Long, val text: String, val target: Lang)
    var source: String = ""; private set
    var target: Lang = initialTarget; private set
    private var translation: TranslationResult? = null
    val result: String? get() = translation?.text
    val sourceLanguage: Lang? get() = translation?.sourceLanguage
    var busy: Boolean = false; private set
    private var version = 0L

    fun setSource(value: String) { if (value != source) { source = value; invalidate() } }
    fun setTarget(value: Lang) { if (value != target) { target = value; invalidate() } }
    fun invalidate() { version++; translation = null; busy = false }
    fun begin(): Request {
        require(source.isNotBlank()) { "请先输入文字" }
        require(source.length <= 12_000) { "文字过长，请分段翻译（每段最多 12000 字符）" }
        invalidate(); busy = true
        return Request(version, source, target)
    }
    fun complete(request: Request, value: TranslationResult?): Boolean {
        if (request.version != version || !busy) return false
        translation = value; busy = false
        return true
    }
}

/** Insert at the caret without removing existing text (including a selected range). */
object PhraseInsertion {
    data class Result(val text: String, val cursor: Int)
    fun insert(original: String, phrase: String, selectionEnd: Int): Result {
        val at = if (selectionEnd < 0) original.length else selectionEnd.coerceIn(0, original.length)
        // Do not split an emoji/supplementary Unicode code point.
        val safe = if (at in 1 until original.length && Character.isHighSurrogate(original[at - 1]) &&
            Character.isLowSurrogate(original[at])) at + 1 else at
        return Result(original.substring(0, safe) + phrase + original.substring(safe), safe + phrase.length)
    }
}

data class FillTarget(val packageName: String, val title: String?) {
    fun matches(actualPackage: String?, actualTitle: String?, ownPackage: String, checkTitle: Boolean): Boolean =
        packageName.isNotBlank() && actualPackage == packageName && actualPackage != ownPackage &&
            (!checkTitle || title == null || actualTitle == title)
}
