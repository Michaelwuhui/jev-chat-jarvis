package com.jev.probe

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The backup card is the only way out of the "uninstall to test, reinstall to use"
 * loop, so it has to be reachable from the settings screen without hunting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h915dp-xxhdpi")
class SettingsBackupEntryTest {

    @Test fun settingsScreenOffersExportAndImport() {
        val controller = Robolectric.buildActivity(SettingsActivity::class.java).setup()
        try {
            val labels = texts(controller.get().findViewById(android.R.id.content))
            listOf(
                "导出 / 导入 API 配置",
                "导出到文件",
                "复制配置到剪贴板",
                "从文件导入",
                "粘贴配置文本导入",
                "导出内容包含 API 密钥"
            ).forEach { assertTrue("missing settings entry: $it", labels.contains(it)) }
        } finally { controller.pause().stop().destroy() }
    }

    private fun texts(view: View): List<String> =
        descendants(view).filterIsInstance<TextView>().map { it.text.toString() }.toList()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
