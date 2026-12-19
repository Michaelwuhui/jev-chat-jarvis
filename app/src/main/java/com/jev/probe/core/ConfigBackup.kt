package com.jev.probe.core

import org.json.JSONArray
import org.json.JSONObject
import java.time.OffsetDateTime

/**
 * A partial snapshot of the saved configuration — the API routes and the analysis
 * settings — so that reinstalling Jev (which wipes app-private storage) does not
 * cost the user every key again.
 *
 * Every field is nullable: whatever is missing in an imported file is simply left
 * as it is on the phone, so an old file, a hand-trimmed file, or a file exported
 * without keys can still be applied.
 *
 * Key handling: [ConfigBackup.encode] is the only place a key is ever serialised,
 * it runs only on an explicit user action, and the caller decides whether keys are
 * included at all. Errors from [ConfigBackup.decode] are fixed sentences — the
 * input text (which may contain keys) is never echoed into a message or a log.
 */
data class ConfigSnapshot(
    val containsKeys: Boolean,
    val judgeProvider: String? = null,
    val judgeBaseUrl: String? = null,
    val judgeKey: String? = null,
    val judgeModel: String? = null,
    val replyBaseUrl: String? = null,
    val replyKey: String? = null,
    val replyModel: String? = null,
    val visionBaseUrl: String? = null,
    val visionKey: String? = null,
    val visionModel: String? = null,
    val replyFollowPeerLanguage: Boolean? = null,
    val relationship: String? = null,
    val whitelist: Set<String>? = null,
    val autoAnalyze: Boolean? = null,
    val contextEnabled: Boolean? = null,
    val contextHistoryCount: Int? = null,
    val overlayOpacity: Int? = null
)

object ConfigBackup {

    /** Marker so a random JSON file is rejected with a sentence, not applied. */
    const val APP = "jev"

    /** Bump when a field changes meaning; older files keep importing. */
    const val SCHEMA = 1

    /** Bigger than any real config; refuses to read a picked video into memory. */
    private const val MAX_TEXT_BYTES = 256 * 1024

    // ------------------------------------------------------------------ export

    /** Read the saved configuration. Unsaved edits in the settings screen are not seen. */
    fun capture(prefs: Prefs, includeKeys: Boolean): ConfigSnapshot = ConfigSnapshot(
        containsKeys = includeKeys,
        judgeProvider = prefs.judgeProvider,
        judgeBaseUrl = prefs.judgeBaseUrl,
        judgeKey = if (includeKeys) prefs.judgeKey else null,
        judgeModel = prefs.judgeModel,
        replyBaseUrl = prefs.replyBaseUrl,
        replyKey = if (includeKeys) prefs.replyKey else null,
        replyModel = prefs.replyModel,
        visionBaseUrl = prefs.visionBaseUrl,
        visionKey = if (includeKeys) prefs.visionKey else null,
        visionModel = prefs.visionModel,
        replyFollowPeerLanguage = prefs.replyFollowPeerLanguage,
        relationship = prefs.relationship,
        whitelist = prefs.whitelist,
        autoAnalyze = prefs.autoAnalyze,
        contextEnabled = prefs.contextEnabled,
        contextHistoryCount = prefs.contextHistoryCount,
        overlayOpacity = prefs.overlayOpacity
    )

    /** Pretty-printed JSON, UTF-8 friendly (org.json keeps the raw characters). */
    fun encode(snapshot: ConfigSnapshot, now: OffsetDateTime = OffsetDateTime.now()): String {
        val root = JSONObject()
        root.put("app", APP)
        root.put("schema", SCHEMA)
        root.put("exportedAt", now.toString())
        root.put("containsKeys", snapshot.containsKeys)

        val judge = JSONObject()
        snapshot.judgeProvider?.let { judge.put("provider", it) }
        snapshot.judgeBaseUrl?.let { judge.put("baseUrl", it) }
        snapshot.judgeModel?.let { judge.put("model", it) }
        snapshot.judgeKey?.let { judge.put("key", it) }
        if (judge.length() > 0) root.put("judge", judge)

        val reply = JSONObject()
        snapshot.replyBaseUrl?.let { reply.put("baseUrl", it) }
        snapshot.replyModel?.let { reply.put("model", it) }
        snapshot.replyKey?.let { reply.put("key", it) }
        if (reply.length() > 0) root.put("reply", reply)

        val vision = JSONObject()
        snapshot.visionBaseUrl?.let { vision.put("baseUrl", it) }
        snapshot.visionModel?.let { vision.put("model", it) }
        snapshot.visionKey?.let { vision.put("key", it) }
        if (vision.length() > 0) root.put("vision", vision)

        val settings = JSONObject()
        snapshot.replyFollowPeerLanguage?.let { settings.put("replyFollowPeerLanguage", it) }
        snapshot.relationship?.let { settings.put("relationship", it) }
        snapshot.whitelist?.let { settings.put("whitelist", JSONArray(it.sorted())) }
        snapshot.autoAnalyze?.let { settings.put("autoAnalyze", it) }
        snapshot.contextEnabled?.let { settings.put("contextEnabled", it) }
        snapshot.contextHistoryCount?.let { settings.put("contextHistoryCount", it) }
        snapshot.overlayOpacity?.let { settings.put("overlayOpacity", it) }
        if (settings.length() > 0) root.put("settings", settings)

        return root.toString(2)
    }

    // ------------------------------------------------------------------ import

    /**
     * Parse and validate. Failures carry a sentence for the UI; never the input.
     */
    fun decode(text: String): Result<ConfigSnapshot> = runCatching {
        val body = text.trim()
        require(body.isNotEmpty()) { "内容为空，请先导出或粘贴配置文本" }
        require(body.length <= MAX_TEXT_BYTES) { "内容太大，不像是 Jev 的配置文件" }
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            throw IllegalArgumentException("这段内容不是合法的 JSON，请确认完整复制了整个文件")
        }
        require(root.optString("app") == APP) { "这不是 Jev 的配置文件（缺少 app 标记）" }
        val schema = root.optInt("schema", 0)
        require(schema >= 1) { "配置文件缺少版本号，无法确认格式" }
        require(schema <= SCHEMA) { "配置来自更新版本的 Jev（schema $schema），请先升级 Jev 再导入" }

        val judge = root.optJSONObject("judge")
        val reply = root.optJSONObject("reply")
        val vision = root.optJSONObject("vision")
        val settings = root.optJSONObject("settings")
        require(judge != null || reply != null || vision != null || settings != null) {
            "文件里没有可导入的 Jev 配置"
        }
        val keysPresent = listOfNotNull(judge, reply, vision).any { it.has("key") }
        val containsKeys = root.optBoolean("containsKeys", keysPresent)

        ConfigSnapshot(
            containsKeys = containsKeys,
            judgeProvider = judge?.optStringOrNull("provider"),
            judgeBaseUrl = judge?.optStringOrNull("baseUrl"),
            judgeKey = judge?.optStringOrNull("key"),
            judgeModel = judge?.optStringOrNull("model"),
            replyBaseUrl = reply?.optStringOrNull("baseUrl"),
            replyKey = reply?.optStringOrNull("key"),
            replyModel = reply?.optStringOrNull("model"),
            visionBaseUrl = vision?.optStringOrNull("baseUrl"),
            visionKey = vision?.optStringOrNull("key"),
            visionModel = vision?.optStringOrNull("model"),
            replyFollowPeerLanguage = settings?.optBooleanOrNull("replyFollowPeerLanguage"),
            relationship = settings?.optStringOrNull("relationship"),
            whitelist = settings?.optStringSet("whitelist"),
            autoAnalyze = settings?.optBooleanOrNull("autoAnalyze"),
            contextEnabled = settings?.optBooleanOrNull("contextEnabled"),
            contextHistoryCount = settings?.optIntOrNull("contextHistoryCount"),
            overlayOpacity = settings?.optIntOrNull("overlayOpacity")
        )
    }

    /**
     * Write the snapshot into the live config. Returns how many values changed, so
     * the screen can say what happened. Keys are only written when the file says
     * it contains them — importing a "without keys" file must never erase a key
     * that is already on the phone.
     */
    fun apply(snapshot: ConfigSnapshot, prefs: Prefs): Int {
        var n = 0
        snapshot.judgeProvider?.let { prefs.judgeProvider = it; n++ }
        snapshot.judgeBaseUrl?.let { prefs.judgeBaseUrl = it; n++ }
        snapshot.judgeModel?.let { prefs.judgeModel = it; n++ }
        if (snapshot.containsKeys) snapshot.judgeKey?.let { prefs.judgeKey = it; n++ }
        snapshot.replyBaseUrl?.let { prefs.replyBaseUrl = it; n++ }
        snapshot.replyModel?.let { prefs.replyModel = it; n++ }
        if (snapshot.containsKeys) snapshot.replyKey?.let { prefs.replyKey = it; n++ }
        snapshot.visionBaseUrl?.let { prefs.visionBaseUrl = it; n++ }
        snapshot.visionModel?.let { prefs.visionModel = it; n++ }
        if (snapshot.containsKeys) snapshot.visionKey?.let { prefs.visionKey = it; n++ }
        snapshot.replyFollowPeerLanguage?.let { prefs.replyFollowPeerLanguage = it; n++ }
        snapshot.relationship?.let { prefs.relationship = it; n++ }
        snapshot.whitelist?.let { prefs.whitelist = it; n++ }
        snapshot.autoAnalyze?.let { prefs.autoAnalyze = it; n++ }
        snapshot.contextEnabled?.let { prefs.contextEnabled = it; n++ }
        snapshot.contextHistoryCount?.let { prefs.contextHistoryCount = it.coerceIn(0, 100); n++ }
        snapshot.overlayOpacity?.let { prefs.overlayOpacity = it; n++ }
        return n
    }

    /** Default file name offered by the save dialog. */
    fun fileName(now: OffsetDateTime = OffsetDateTime.now()): String =
        "jev-config-${now.toLocalDate().toString().replace("-", "")}.json"

    // --------------------------------------------------------------- json bits

    /** `optString` turns a JSON null into "null"; this keeps null/blank out. */
    private fun JSONObject.optStringOrNull(name: String): String? {
        if (!has(name) || isNull(name)) return null
        return optString(name, "")
    }

    private fun JSONObject.optBooleanOrNull(name: String): Boolean? =
        if (has(name) && !isNull(name)) optBoolean(name) else null

    private fun JSONObject.optIntOrNull(name: String): Int? =
        if (has(name) && !isNull(name)) optInt(name) else null

    private fun JSONObject.optStringSet(name: String): Set<String>? {
        if (!has(name) || isNull(name)) return null
        val array = optJSONArray(name) ?: return null
        val out = LinkedHashSet<String>()
        for (i in 0 until array.length()) {
            val v = array.optString(i, "")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }
}
