package com.jev.probe.jev

import com.jev.probe.core.Msg
import java.text.Normalizer
import java.util.Locale

/** A reply language, never an app/UI locale. Chinese variants share one policy. */
data class Lang(val code: String, val name: String) {
    companion object {
        val ZH = Lang("zh", "中文")
        val EN = Lang("en", "英语")
        val PL = Lang("pl", "波兰语")
        val CS = Lang("cs", "捷克语")
        val HU = Lang("hu", "匈牙利语")
        private val known = listOf(ZH, EN, PL, CS, HU).associateBy { it.code }
        private val iso3To2 = Locale.getISOLanguages().associateBy { Locale(it).isO3Language }
        private val supportedLanguages = Locale.getISOLanguages().toSet() +
            Locale.getAvailableLocales().map { it.language }.filter { it.isNotEmpty() }

        fun fromCode(code: String): Lang? {
            var locale = try { Locale.Builder().setLanguageTag(code).build() }
            catch (_: java.util.IllformedLocaleException) { return null }
            iso3To2[locale.language]?.let { locale = Locale.Builder().setLocale(locale).setLanguage(it).build() }
            if (locale.language !in supportedLanguages) return null
            known[locale.language]?.let { return it }
            return Lang(locale.toLanguageTag(), locale.getDisplayLanguage(Locale.SIMPLIFIED_CHINESE))
        }
    }
}

/** Unknown text gets one model-assisted detection in the existing draft request. */
data class ReplyLanguageChoice(
    val language: Lang,
    val detectWithModel: Boolean = false,
    val hasText: Boolean = true
)

private val mediaPlaceholder = Regex(
    "\\[(?:图片|照片|表情|动画表情|微笑|笑哭|捂脸|视频|语音|文件|image|photo|sticker|emoji|video|voice|file)\\]",
    RegexOption.IGNORE_CASE
)
private val links = Regex("https?://\\S+|www\\.\\S+|[\\w.+-]+@[\\w.-]+\\.[a-zA-Z]{2,}", RegexOption.IGNORE_CASE)
private val words = Regex("\\p{L}+")

private fun languageText(text: String): String {
    val cleaned = mediaPlaceholder.replace(links.replace(text.trim(), ""), "")
    return Normalizer.normalize(cleaned, Normalizer.Form.NFC)
}

private fun hasLanguageText(text: String): Boolean = languageText(text).codePoints().anyMatch { Character.isLetter(it) }

/** Filter speakers before taking the last three; never use our replies or KB text. */
fun replyPeerMessages(messages: List<Msg>): List<String> = messages.asSequence()
    .filter { it.side == "other" && hasLanguageText(it.text) }
    .map { it.text }.toList().takeLast(3)

/**
 * High-confidence local hints only. These are deliberately small vocabularies,
 * not a universal language detector; other text is resolved by the draft model.
 */
internal fun knownReplyLanguage(text: String): Lang? {
    val cleaned = languageText(text).lowercase(Locale.ROOT)
    val letters = cleaned.codePoints().filter { Character.isLetter(it) }.toArray()
    if (letters.isEmpty()) return null
    val scripts = letters.map { Character.UnicodeScript.of(it) }
    val han = scripts.count { it == Character.UnicodeScript.HAN }
    // Japanese often has more kanji than kana: never count it as Chinese.
    if (scripts.any { it == Character.UnicodeScript.HIRAGANA || it == Character.UnicodeScript.KATAKANA ||
            it == Character.UnicodeScript.HANGUL }) return null
    if (han > 0 && han * 2 >= letters.size) return Lang.ZH
    if (scripts.count { it == Character.UnicodeScript.LATIN } * 2 <= letters.size) return null

    val tokens = words.findAll(cleaned).map { it.value }.toList()
    val scores = profiles.map { (lang, vocabulary) ->
        lang to tokens.count { it in vocabulary }
    }.sortedByDescending { it.second }
    val (best, hits) = scores.first()
    // A lone international "ok", name, or accent is not enough evidence.
    if (hits < 2 || hits - scores[1].second < 2 || hits * 2 < tokens.size) return null
    return best
}

private val profiles = mapOf(
    Lang.EN to "can you call me tomorrow please hello thanks thank will would could should how what when where why the this that is are your have let's see later yes don't i'll tonight today".split(' ').toSet(),
    Lang.PL to "jutro dzwonię dzwonie zadzwonię zadzwonie zadzwonisz możesz mozesz proszę prosze cześć czesc dzięki dzieki dziękuję dziekuje jak się sie masz mam jestem jesteś jestes nie tak dzisiaj dziś dzis wieczorem dobrze do zobaczenia ciebie mnie czekam co kiedy gdzie bardzo".split(' ').toSet(),
    Lang.CS to "zavolám zavolam zítra zitra zavoláš zavolas můžeš muzes prosím prosim ahoj díky diky děkuji dekuji jak se máš mas mám mam jsem jsi není neni dnes večer vecer dobře dobre jo ano ne na shledanou tebe mě me čekám cekam co kdy kde moc".split(' ').toSet(),
    Lang.HU to "holnap hívlak hivlak felhívlak felhivlak hívsz hivsz tudsz kérlek kerlek szia köszönöm koszonom köszi koszi hogy vagy vagyok nem igen ma este rendben oké oke majd találkozunk talalkozunk veled nekem várok varok mikor miért miert nagyon".split(' ').toSet()
)

/** Newest usable peer text wins; older text cannot outvote a language switch. */
fun detectReplyLanguage(
    peerMessages: List<String>,
    previous: Lang? = null,
    followPeerLanguage: Boolean = true,
    selectedLanguage: Lang? = null
): ReplyLanguageChoice {
    // An explicit choice overrides the default setting, but is not a detection
    // to remember: switching back to automatic must still follow the peer.
    if (selectedLanguage != null) return ReplyLanguageChoice(selectedLanguage, hasText = false)
    if (!followPeerLanguage) return ReplyLanguageChoice(Lang.ZH, hasText = false)
    val latest = peerMessages.lastOrNull { hasLanguageText(it) }
        ?: return ReplyLanguageChoice(previous ?: Lang.ZH, hasText = false)
    return knownReplyLanguage(latest)?.let { ReplyLanguageChoice(it) }
        ?: ReplyLanguageChoice(Lang.ZH, detectWithModel = true)
}

/** Service-lifetime memory only; no chat text or language history is written to disk. */
class ReplyLanguageMemory {
    private val languages = LinkedHashMap<String, Lang>()

    @Synchronized fun previous(conversationKey: String?): Lang? = conversationKey?.let { languages[it] }

    @Synchronized fun remember(conversationKey: String?, choice: ReplyLanguageChoice, language: Lang) {
        if (conversationKey == null || !choice.hasText) return
        // Model fallback to Chinese is not a successful new detection.
        if (choice.detectWithModel && language == Lang.ZH) return
        languages.remove(conversationKey)
        languages[conversationKey] = language
        if (languages.size > 64) languages.remove(languages.keys.first())
    }

    companion object {
        fun conversationKey(appPackage: String, title: String?): String? =
            title?.trim()?.takeIf { it.isNotEmpty() && appPackage.isNotBlank() }?.let { "$appPackage\u0000$it" }
    }
}
