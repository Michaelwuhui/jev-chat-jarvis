package com.jev.probe.overlay

import android.content.Context
import android.text.TextUtils
import com.jev.probe.core.CollectionOrigin
import com.jev.probe.core.ConversationCollection

internal class CollectionPanel(
    ctx: Context,
    private val collection: ConversationCollection,
    private val start: () -> Unit,
    private val collect: () -> Unit,
    private val finish: () -> Unit,
    private val resume: () -> Unit,
    private val exit: () -> Unit,
    private val changed: () -> Unit
) {
    private val ui = AssistantViews(ctx)
    val view = ui.column()
    private var message = "开启后，复制一条文字，再点“收集这条”；最后统一分析。"
    private data class Duplicate(val text: String, val origin: CollectionOrigin, val revision: Long)
    private var duplicate: Duplicate? = null
    private var reading = false

    init { render() }

    fun setReading(value: Boolean) { reading = value; render() }
    fun showMessage(value: String) { message = value; render() }
    fun resetMessage() {
        duplicate = null
        message = "按从旧到新的顺序收集；默认标为对方，可修改说话方和顺序。"
        render()
    }

    fun received(text: String, origin: CollectionOrigin, revision: Long): Boolean {
        return try {
            if (collection.add(text, origin, revision) == ConversationCollection.AddResult.DUPLICATE) {
                duplicate = Duplicate(text, origin, revision)
                message = "列表里已有相同文字；如果对方确实重复说了这句，可以仍然加入。"
                render(); false
            } else {
                duplicate = null; message = "已加入第 ${collection.size} 条，可以继续复制下一条。"
                changed(); render(); true
            }
        } catch (e: IllegalArgumentException) { showMessage(e.message.orEmpty()); false }
    }

    fun render() {
        view.removeAllViews()
        val active = collection.active
        view.addView(ui.text(when (collection.phase) {
            ConversationCollection.Phase.IDLE -> "收集会话 · 未开启"
            ConversationCollection.Phase.COLLECTING -> "收集中 · 已收集 ${collection.size} 条"
            ConversationCollection.Phase.READY -> "收集已完成 · 共 ${collection.size} 条"
        }, 15f, "#111827"))
        view.addView(ui.text("每次只收集同一个客户的聊天或邮件正文。", 12f, "#6B7280"))
        if (!collection.inUse) {
            view.addView(ui.text(message))
            view.addView(ui.button("开启收集会话", true, start))
            view.addView(ui.text("只在你点击时读一次剪贴板；完成或取消后停止。内容仅保留在本次内存中。", 12f, "#6B7280"))
            return
        }
        collection.origin?.title?.let { view.addView(ui.text("本次会话：${it}", 12f)) }
        view.addView(ui.text("${collection.size}/30 条 · ${collection.totalChars}/24000 字符", 12f, "#6B7280"))
        view.addView(ui.text(message, 12f, "#2762D5"))
        if (active) {
            view.addView(ui.button(if (reading) "正在读取剪贴板…" else "收集这条（从剪贴板）", true, collect).apply { isEnabled = !reading })
        } else {
            view.addView(ui.button("继续收集／修改列表", action = resume))
        }
        val pending = duplicate?.takeIf { active && it.revision == collection.revision }
        if (pending != null) {
            val actions = ui.row()
            ui.addEven(actions, ui.button("相同内容仍加入") {
                mutate {
                    collection.add(pending.text, pending.origin, pending.revision, allowDuplicate = true)
                    message = "已加入重复消息，共 ${collection.size} 条。"
                }
            })
            ui.addEven(actions, ui.button("忽略这次重复") { duplicate = null; message = "未重复加入，可继续复制下一条。"; render() })
            view.addView(actions)
        }
        collection.items.forEachIndexed { index, entry ->
            val card = ui.column().apply { background = ui.background(); setPadding(ui.dp(8), ui.dp(4), ui.dp(8), ui.dp(6)) }
            card.addView(ui.text("${index + 1} · ${if (entry.side == "other") "对方" else "我"}", 13f, "#2762D5"))
            val body = ui.text(entry.text, 13f).apply { maxLines = 5; ellipsize = TextUtils.TruncateAt.END; setTextIsSelectable(true) }
            card.addView(body)
            card.addView(ui.button("展开／收起原文") {
                body.maxLines = if (body.maxLines == 5) Int.MAX_VALUE else 5
                body.ellipsize = if (body.maxLines == 5) TextUtils.TruncateAt.END else null
            })
            if (active) {
                val actions = ui.row()
                ui.addEven(actions, ui.button(if (entry.side == "other") "改为我" else "改为对方") { mutate { collection.toggleSide(entry.id) } })
                ui.addEven(actions, ui.button("上移") { mutate { collection.move(entry.id, -1) } }.apply { isEnabled = index > 0 })
                ui.addEven(actions, ui.button("下移") { mutate { collection.move(entry.id, 1) } }.apply { isEnabled = index < collection.size - 1 })
                ui.addEven(actions, ui.button("删除") { mutate { collection.remove(entry.id) } })
                card.addView(actions)
            }
            view.addView(card)
        }
        if (active) view.addView(ui.button("完成并分析", true, finish).apply { isEnabled = collection.size > 0 && !reading })
        view.addView(ui.button(if (active) "取消并清空本次收集" else "结束本次，返回自动采集", action = exit))
    }

    private fun mutate(action: () -> Unit) {
        try { action(); duplicate = null; changed() } catch (e: IllegalArgumentException) { message = e.message.orEmpty() }
        render()
    }
}
