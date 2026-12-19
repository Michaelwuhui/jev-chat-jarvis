package com.jev.probe.core

/** One explicit collection belongs to one app/window, never to the global clipboard history. */
data class CollectionOrigin(val packageName: String, val windowId: Int, val title: String?) {
    fun matches(current: CollectionOrigin?): Boolean = current != null && packageName.isNotBlank() &&
        windowId >= 0 && packageName == current.packageName && windowId == current.windowId &&
        (title == null || title == current.title)
}

/** In-memory only. Mutations invalidate any clipboard read still waiting for window focus. */
class ConversationCollection {
    enum class Phase { IDLE, COLLECTING, READY }
    enum class AddResult { ADDED, DUPLICATE }
    data class Entry(val id: Long, val side: String, val text: String)
    private val entries = mutableListOf<Entry>()
    private var nextId = 1L
    var phase = Phase.IDLE; private set
    var origin: CollectionOrigin? = null; private set
    var revision = 0L; private set
    val active get() = phase == Phase.COLLECTING
    val inUse get() = phase != Phase.IDLE
    val items: List<Entry> get() = entries.toList()
    val size get() = entries.size
    val totalChars get() = entries.sumOf { it.text.length }

    fun start(value: CollectionOrigin) {
        require(!inUse) { "请先结束本次收集，再开始新的会话" }
        require(value.packageName.isNotBlank() && value.windowId >= 0) { "请先打开要收集的聊天或邮件" }
        origin = value; phase = Phase.COLLECTING; revision++
    }

    fun add(text: String, from: CollectionOrigin, expectedRevision: Long, allowDuplicate: Boolean = false): AddResult {
        require(active && revision == expectedRevision) { "本次收集已变化，请重新点击收集" }
        require(origin?.matches(from) == true) { "当前窗口与收集来源不同，请返回原会话，或结束本次后重新收集" }
        require(text.isNotBlank()) { "剪贴板没有文字，请先复制一条消息" }
        require(text.length <= MAX_ITEM_CHARS) { "这段文字超过 12000 字符，请分段复制" }
        require(size < MAX_ITEMS) { "本次最多收集 30 条，请先分析或删除不需要的内容" }
        require(totalChars + text.length <= MAX_TOTAL_CHARS) { "本次内容超过 24000 字符，请分批分析，不会截断原文" }
        if (!allowDuplicate && entries.any { it.text == text }) return AddResult.DUPLICATE
        entries.add(Entry(nextId++, "other", text)); revision++
        return AddResult.ADDED
    }

    fun toggleSide(id: Long) {
        require(active) { "请先继续收集，再修改内容" }
        val i = entries.indexOfFirst { it.id == id }; if (i < 0) return
        entries[i] = entries[i].copy(side = if (entries[i].side == "other") "me" else "other")
        revision++
    }

    fun move(id: Long, offset: Int) {
        require(active) { "请先继续收集，再调整顺序" }
        require(offset == -1 || offset == 1)
        val i = entries.indexOfFirst { it.id == id }; val to = i + offset
        if (i < 0 || to !in entries.indices) return
        val entry = entries.removeAt(i); entries.add(to, entry); revision++
    }

    fun remove(id: Long) {
        require(active) { "请先继续收集，再删除内容" }
        if (entries.removeAll { it.id == id }) revision++
    }

    fun finish(): ChatSnapshot {
        require(active) { "请先开启收集" }
        require(entries.isNotEmpty()) { "请先收集至少一条消息" }
        require(entries.any { it.side == "other" }) { "请至少将一条客户消息标为“对方”" }
        phase = Phase.READY; revision++
        return snapshot()
    }

    fun snapshot(): ChatSnapshot {
        require(phase == Phase.READY) { "请先点击完成并分析" }
        return ChatSnapshot(origin?.title, entries.map { Msg(it.side, it.text) },
            note = "手动收集 ${entries.size} 条 · 按列表顺序分析 · 说话方由你标记",
            manuallyCollected = true)
    }

    fun resume() {
        require(phase == Phase.READY) { "当前没有已完成的收集" }
        phase = Phase.COLLECTING; revision++
    }

    fun clear() {
        entries.clear(); origin = null; phase = Phase.IDLE; revision++
    }

    companion object {
        const val MAX_ITEMS = 30
        const val MAX_ITEM_CHARS = 12_000
        const val MAX_TOTAL_CHARS = 24_000
    }
}
