package com.jev.probe.overlay

import android.content.Context
import android.view.View
import android.widget.CheckBox
import android.widget.LinearLayout
import com.jev.probe.core.AssistantStore
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.IncomingMessages
import com.jev.probe.jev.Lang

internal class IncomingTranslationPanel(
    private val ctx: Context,
    private val store: AssistantStore,
    private val runner: TranslationRunner,
    private val openPaste: () -> Unit
) {
    private val ui = AssistantViews(ctx)
    val view: LinearLayout = ui.column()
    private var snapshot: ChatSnapshot? = null
    private var count = store.recentCount
    private val confirmed = mutableSetOf<Int>()
    private val cache = LinkedHashMap<String, String>()
    private var version = 0L
    private var busy = false
    private var started = false
    private var error: String? = null

    fun setSnapshot(value: ChatSnapshot?) {
        if (snapshot == value) return
        count = if (value?.manuallyCollected == true) IncomingMessages.ALL_COLLECTED else store.recentCount
        snapshot = value; confirmed.clear(); version++; busy = false; started = false; error = null
        render()
    }
    fun reset() { cache.clear(); setSnapshot(null) }
    fun cancel() {
        version++
        if (busy) error = "翻译已取消，点击重试"
        busy = false; render()
    }

    fun start() {
        val data = snapshot ?: return
        val items = IncomingMessages.select(data, count, confirmed)
        if (items.isEmpty()) { render(); return }
        val requestVersion = ++version
        started = true; error = null
        val missing = items.filter { it.text !in cache }
        if (missing.isEmpty()) { busy = false; render(); return }
        busy = true; render()
        val batches = missing.chunked(10)
        var remaining = batches.size
        for (batch in batches) runner.translate(batch, Lang.ZH) { result ->
            if (requestVersion != version) return@translate
            result.onSuccess { translated ->
                batch.forEach { cache[it.text] = translated.getValue(it.id).text }
                while (cache.size > 128) cache.remove(cache.keys.first())
            }.onFailure { error = it.message ?: "翻译失败，请重试" }
            remaining--; busy = remaining > 0
            render()
        }
    }

    private fun render() {
        view.removeAllViews()
        val data = snapshot ?: return
        view.addView(ui.text(if (data.speakersKnown) "客户来信 · 中文" else "识别文本 · 未区分双方", 14f, "#111827"))
        val counts = ui.row()
        IncomingMessages.counts.forEach { n -> ui.addEven(counts, ui.button(if (n == count) "✓ 最近 ${n} 条" else "最近 ${n} 条") {
            count = n; store.recentCount = n; version++; busy = false
            if (data.speakersKnown || confirmed.isNotEmpty()) start() else render()
        }) }
        view.addView(counts)
        if (data.manuallyCollected) view.addView(ui.button(if (count == IncomingMessages.ALL_COLLECTED) "✓ 翻译全部已收集的客户消息" else "翻译全部已收集的客户消息") {
            count = IncomingMessages.ALL_COLLECTED; version++; busy = false; start()
        })
        val available = IncomingMessages.available(data)
        if (!data.speakersKnown) {
            view.addView(ui.text("截图无法判断谁说的。请勾选客户原文再翻译，或直接粘贴原文。", 12f, "#9A5C00"))
            available.takeLast(30).forEach { item ->
                view.addView(CheckBox(ctx).apply {
                    text = item.text; textSize = 13f; setTextColor(android.graphics.Color.parseColor("#374151"))
                    isChecked = item.id in confirmed
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) confirmed.add(item.id) else confirmed.remove(item.id)
                        version++; busy = false; started = false; error = null
                        render()
                    }
                })
            }
            view.addView(ui.button("翻译勾选的客户消息", true) { start() }.apply { isEnabled = !busy && confirmed.isNotEmpty() })
            view.addView(ui.button("粘贴原文翻译", action = openPaste))
        }
        val selected = IncomingMessages.select(data, count, confirmed)
        view.addView(ui.text(if (data.speakersKnown) "已读取 ${available.size} 条客户来信，显示最近 ${selected.size} 条" else
            "勾选 ${confirmed.size} 条，本次翻译最近 ${selected.size} 条", 12f, "#6B7280"))
        if (available.isEmpty()) view.addView(ui.text("当前没有可翻译的客户消息"))
        if (busy) view.addView(ui.text("来信翻译中…", color = "#2762D5"))
        if (started) selected.forEach { item ->
            val translated = cache[item.text]
            if (translated != null) {
                val box = ui.column().apply {
                    background = ui.background(); setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
                }
                box.addView(ui.text(translated, 14f, "#111827").apply { setTextIsSelectable(true) })
                val original = ui.text(item.text, 13f, "#6B7280").apply { visibility = View.GONE; setTextIsSelectable(true) }
                box.addView(ui.text("查看原文 ▾", 12f, "#2762D5").apply {
                    minHeight = ui.dp(40)
                    setOnClickListener {
                        original.visibility = if (original.visibility == View.GONE) View.VISIBLE else View.GONE
                        text = if (original.visibility == View.VISIBLE) "收起原文 ▴" else "查看原文 ▾"
                    }
                })
                box.addView(original)
                view.addView(box, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(6) })
            }
        }
        error?.let { view.addView(ui.text(it, color = "#B42318")) }
        if (data.speakersKnown && selected.isNotEmpty() && !busy && (!started || error != null)) {
            view.addView(ui.button(if (error == null) "翻译客户来信" else "重试翻译") { start() })
        }
    }
}
