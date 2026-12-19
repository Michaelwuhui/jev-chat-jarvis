package com.jev.probe.core

import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.OffsetDateTime

/**
 * Export/import exists because reinstalling wipes app-private storage — which the
 * WeChat screenshot bisect forces the user to do repeatedly. The two rules that
 * matter: a full file restores everything, and a key-less file must never erase a
 * key that is already on the phone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConfigBackupTest {

    private val srcName = "jev_test_backup_src"
    private val dstName = "jev_test_backup_dst"
    private lateinit var context: Context
    private lateinit var src: Prefs
    private lateinit var dst: Prefs

    private val now = OffsetDateTime.parse("2026-10-30T14:00:00+08:00")

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        listOf(srcName, dstName).forEach {
            context.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        src = Prefs(context, srcName)
        dst = Prefs(context, dstName)
    }

    private fun fill(prefs: Prefs) {
        prefs.judgeProvider = Prefs.PROVIDER_CUSTOM
        prefs.judgeBaseUrl = "https://judge.example/v1/decisions"
        prefs.judgeKey = "unit-test-judge-key"
        prefs.judgeModel = "judge-model-x"
        prefs.replyBaseUrl = Prefs.DEEPSEEK_BASE
        prefs.replyKey = "unit-test-reply-key"
        prefs.replyModel = "reply-model-y"
        prefs.visionBaseUrl = Prefs.DASHSCOPE_BASE
        prefs.visionKey = "unit-test-vision-key"
        prefs.visionModel = "vision-model-z"
        prefs.replyFollowPeerLanguage = false
        prefs.relationship = "对方是客户，别太客气"
        prefs.whitelist = setOf("客户A", "群聊B")
        prefs.autoAnalyze = false
        prefs.contextEnabled = true
        prefs.contextHistoryCount = 12
        prefs.overlayOpacity = 80
    }

    @Test fun fullExportRestoresEveryField() {
        fill(src)
        val text = ConfigBackup.encode(ConfigBackup.capture(src, includeKeys = true), now)
        assertTrue("the file must announce what it is", text.contains("\"app\": \"jev\""))
        assertTrue(text.contains("\"schema\": 1"))
        assertTrue(text.contains("\"exportedAt\": \"2026-10-30T14:00+08:00\""))

        val snapshot = ConfigBackup.decode(text).getOrThrow()
        assertTrue(snapshot.containsKeys)
        assertEquals(17, ConfigBackup.apply(snapshot, dst))

        assertEquals(src.judgeProvider, dst.judgeProvider)
        assertEquals(src.judgeBaseUrl, dst.judgeBaseUrl)
        assertEquals(src.judgeKey, dst.judgeKey)
        assertEquals(src.judgeModel, dst.judgeModel)
        assertEquals(src.replyBaseUrl, dst.replyBaseUrl)
        assertEquals(src.replyKey, dst.replyKey)
        assertEquals(src.replyModel, dst.replyModel)
        assertEquals(src.visionBaseUrl, dst.visionBaseUrl)
        assertEquals(src.visionKey, dst.visionKey)
        assertEquals(src.visionModel, dst.visionModel)
        assertEquals(src.replyFollowPeerLanguage, dst.replyFollowPeerLanguage)
        assertEquals(src.relationship, dst.relationship)
        assertEquals(src.whitelist, dst.whitelist)
        assertEquals(src.autoAnalyze, dst.autoAnalyze)
        assertEquals(src.contextEnabled, dst.contextEnabled)
        assertEquals(src.contextHistoryCount, dst.contextHistoryCount)
        assertEquals(src.overlayOpacity, dst.overlayOpacity)
    }

    @Test fun keyLessExportCarriesNoKeyAndImportKeepsTheExistingOne() {
        fill(src)
        val text = ConfigBackup.encode(ConfigBackup.capture(src, includeKeys = false), now)
        assertFalse("a key-less export must not contain the key", text.contains("unit-test-judge-key"))
        assertFalse(text.contains("unit-test-reply-key"))
        assertFalse(text.contains("unit-test-vision-key"))
        assertTrue(text.contains("\"containsKeys\": false"))

        dst.judgeKey = "already-on-the-phone"
        dst.replyKey = "already-on-the-phone-reply"

        val snapshot = ConfigBackup.decode(text).getOrThrow()
        assertFalse(snapshot.containsKeys)
        ConfigBackup.apply(snapshot, dst)

        assertEquals("importing settings must not erase a stored key", "already-on-the-phone", dst.judgeKey)
        assertEquals("already-on-the-phone-reply", dst.replyKey)
        assertEquals("", dst.visionKey)
        // ...while the key-less fields are applied.
        assertEquals(src.judgeBaseUrl, dst.judgeBaseUrl)
        assertEquals(src.replyModel, dst.replyModel)
        assertEquals(src.relationship, dst.relationship)
    }

    @Test fun handWrittenPartialFileOnlyTouchesWhatItNames() {
        dst.judgeKey = "keep-me"
        dst.judgeModel = "keep-model"
        val text = """
            {"app":"jev","schema":1,"containsKeys":true,
             "reply":{"baseUrl":"https://api.deepseek.com/v1","key":"only-reply-key"}}
        """.trimIndent()
        val snapshot = ConfigBackup.decode(text).getOrThrow()
        assertEquals(2, ConfigBackup.apply(snapshot, dst))
        assertEquals("https://api.deepseek.com/v1", dst.replyBaseUrl)
        assertEquals("only-reply-key", dst.replyKey)
        assertEquals("keep-me", dst.judgeKey)
        assertEquals("keep-model", dst.judgeModel)
    }

    @Test fun foreignOrBrokenFilesAreRejectedWithASentence() {
        val cases = listOf(
            "" to "内容为空",
            "not json at all" to "不是合法的 JSON",
            "[]" to "不是合法的 JSON",
            """{"app":"something-else","schema":1}""" to "这不是 Jev 的配置文件",
            """{"app":"jev"}""" to "缺少版本号",
            """{"app":"jev","schema":99,"judge":{"key":"unit-test-judge-key"}}""" to "更新版本",
            """{"app":"jev","schema":1}""" to "没有可导入的 Jev 配置"
        )
        cases.forEach { (input, expected) ->
            val failure = ConfigBackup.decode(input).exceptionOrNull()
            assertNotNull("must reject: $input", failure)
            assertTrue("message should mention '$expected' but was '${failure!!.message}'",
                failure.message.orEmpty().contains(expected))
            // The input may hold a key; it must never come back in the message.
            assertFalse(failure.message.orEmpty().contains("unit-test-judge-key"))
        }
    }

    @Test fun outOfRangeValuesAreClampedOnApply() {
        val text = """{"app":"jev","schema":1,"containsKeys":false,
            "settings":{"contextHistoryCount":500,"overlayOpacity":5}}"""
        val snapshot = ConfigBackup.decode(text).getOrThrow()
        ConfigBackup.apply(snapshot, dst)
        assertEquals(100, dst.contextHistoryCount)
        assertEquals(60, dst.overlayOpacity)
    }

    @Test fun emptyWhitelistMeansAllConversationsAndSurvivesRoundTrip() {
        src.whitelist = emptySet()
        val text = ConfigBackup.encode(ConfigBackup.capture(src, includeKeys = false), now)
        val snapshot = ConfigBackup.decode(text).getOrThrow()
        ConfigBackup.apply(snapshot, dst)
        assertEquals(emptySet<String>(), dst.whitelist)
        assertTrue(dst.isAllowed("任何会话"))
    }

    @Test fun suggestedFileNameIsDatedJson() {
        assertEquals("jev-config-20261030.json", ConfigBackup.fileName(now))
    }
}
