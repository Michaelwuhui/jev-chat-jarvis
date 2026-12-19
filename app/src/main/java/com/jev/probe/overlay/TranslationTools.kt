package com.jev.probe.overlay

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.jev.probe.core.AssistantStore
import com.jev.probe.core.PhraseInsertion
import com.jev.probe.core.QuickPhrase
import com.jev.probe.core.QuickPhrases
import com.jev.probe.core.TranslationDraftState
import com.jev.probe.core.TranslationSource
import com.jev.probe.jev.Lang

/** Persistent View instances keep caret, keyboard and unsent text stable during analysis updates. */
internal class TranslationTools(
    private val ctx: Context,
    private val store: AssistantStore,
    private val runner: TranslationRunner,
    private val fill: (String) -> Unit,
    private val analyzeOriginal: (String) -> Unit
) {
    private val ui = AssistantViews(ctx)
    val view = ui.column()
    private val readState = TranslationDraftState(Lang.ZH)
    private val writeState = TranslationDraftState(store.target)
    private val readEdit = ui.input("粘贴客户发来的原文")
    private val writeEdit = ui.input("写中文，或点“常用句”快速插入")
    private val readPane = ui.column()
    private val writePane = ui.column()
    private var outgoing = false
    private var readMessage = "自动识别原文语言，完整翻译成中文"
    private var writeMessage = "忠实翻译你写的内容，核对后再填入"
    private lateinit var readTab: TextView
    private lateinit var writeTab: TextView
    private lateinit var readButton: TextView
    private lateinit var writeButton: TextView
    private lateinit var generateButton: TextView
    private lateinit var readOutput: LinearLayout
    private lateinit var writeOutput: LinearLayout
    private lateinit var readText: TextView
    private lateinit var readSourceLanguage: TextView
    private lateinit var writeText: TextView
    private lateinit var reference: TextView
    private lateinit var readStatus: TextView
    private lateinit var writeStatus: TextView
    private lateinit var targetButton: TextView
    private val targetOptions = ui.column()

    private val phrasePanel = ui.column()
    private val phraseList = ui.column()
    private val phraseEditor = ui.column()
    private val phraseEdit = ui.input("输入你经常使用的中文句子（最多 ${QuickPhrases.MAX_LENGTH} 字符）")
    private val phraseEditorLabel = ui.text("新增常用句")
    private val phraseStatus = ui.text("点一句，插入光标处；可连续插入多句", 12f, "#6B7280")
    private val phraseError = ui.text("", 12f, "#B42318")
    private var phrases = try { store.phrases() } catch (_: Exception) {
        phraseError.text = "常用句读取失败，可重新添加"; emptyList()
    }
    private var managing = false
    private var editingId: String? = null
    private var deleted: Pair<Int, QuickPhrase>? = null
    private var cleared: List<QuickPhrase>? = null
    private val clearConfirmation = ui.column()
    private lateinit var clearButton: TextView
    private lateinit var manageButton: TextView
    private lateinit var undoButton: TextView

    init {
        val tabs = ui.row()
        readTab = ui.button("读懂来信") { show(false) }
        writeTab = ui.button("中文写回复") { show(true) }
        ui.addEven(tabs, readTab); ui.addEven(tabs, writeTab); view.addView(tabs)

        val readHeading = ui.row()
        ui.addEven(readHeading, ui.text("粘贴客户原文"))
        ui.addEven(readHeading, ui.button("粘贴") {
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val value = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
            if (!value.isNullOrBlank()) { readEdit.setText(value); readEdit.setSelection(readEdit.length()) }
            else { readMessage = "剪贴板没有文字，也可以长按输入框粘贴"; updateDraftViews() }
        })
        readPane.addView(readHeading); readPane.addView(readEdit)
        readButton = ui.button("翻译成中文", true) { translate(readState, false) }
        readPane.addView(readButton)
        readStatus = ui.text(readMessage, 12f, "#6B7280"); readPane.addView(readStatus)
        readOutput = ui.column().apply { background = ui.background("#EAF1FF"); setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(8)) }
        readSourceLanguage = ui.text("", 13f, "#2762D5"); readOutput.addView(readSourceLanguage)
        readOutput.addView(ui.text("中文译文", 12f, "#6B7280"))
        readText = ui.text("", 14f, "#111827").apply { setTextIsSelectable(true) }; readOutput.addView(readText)
        readOutput.addView(ui.button("复制译文") { readState.result?.let { copy(it) } })
        readPane.addView(readOutput)
        generateButton = ui.button("根据原文生成回复") { if (readState.source.isNotBlank()) analyzeOriginal(readState.source) }
        readPane.addView(generateButton)

        val heading = ui.row()
        ui.addEven(heading, ui.text("我想表达的中文"))
        ui.addEven(heading, ui.button("常用句") { phrasePanel.visibility = if (phrasePanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        writePane.addView(heading); writePane.addView(writeEdit)
        buildPhrases(); writePane.addView(phrasePanel)
        targetButton = ui.button("") { targetOptions.visibility = if (targetOptions.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        writePane.addView(targetButton); writePane.addView(targetOptions)
        writeButton = ui.button("翻译我的回复", true) { translate(writeState, true) }; writePane.addView(writeButton)
        writeStatus = ui.text(writeMessage, 12f, "#6B7280"); writePane.addView(writeStatus)
        writeOutput = ui.column().apply { background = ui.background("#EAF1FF"); setPadding(ui.dp(10), 0, ui.dp(10), ui.dp(8)) }
        writeOutput.addView(ui.text("将要填入的内容", 12f, "#6B7280"))
        writeText = ui.text("", 15f, "#111827").apply { setTextIsSelectable(true) }; writeOutput.addView(writeText)
        reference = ui.text("", 13f, "#4B5563"); writeOutput.addView(reference)
        val actions = ui.row()
        ui.addEven(actions, ui.button("复制原文") { writeState.result?.let { copy(it) } })
        ui.addEven(actions, ui.button("填入", true) { writeState.result?.let(fill) })
        writeOutput.addView(actions); writePane.addView(writeOutput)
        writePane.addView(ui.text("只填入所选语言的译文，发送仍由你手动完成", 12f, "#6B7280"))
        view.addView(readPane); view.addView(writePane)
        watch(readEdit) { readState.setSource(it); readMessage = "自动识别原文语言，完整翻译成中文"; updateDraftViews() }
        watch(writeEdit) { writeState.setSource(it); writeMessage = "中文已更新，请翻译后核对"; updateDraftViews() }
        renderTargets(); updateDraftViews(); show(false)
    }

    fun show(write: Boolean) {
        outgoing = write
        readPane.visibility = if (write) View.GONE else View.VISIBLE
        writePane.visibility = if (write) View.VISIBLE else View.GONE
        readTab.alpha = if (write) 0.6f else 1f; writeTab.alpha = if (write) 1f else 0.6f
    }

    fun setTarget(language: Lang) {
        writeState.setTarget(language); store.target = language
        writeMessage = "目标语言已选择，请翻译后核对"
        renderTargets(); updateDraftViews()
    }

    fun cancel() {
        readState.invalidate(); writeState.invalidate()
        readMessage = "点击翻译可重新生成中文译文"; writeMessage = "点击翻译可重新生成所选语言的回复"
        updateDraftViews()
    }
    fun resetConversation() {
        cancel(); readEdit.setText(""); writeEdit.setText("")
        readMessage = "自动识别原文语言，完整翻译成中文"; writeMessage = "忠实翻译你写的内容，核对后再填入"
        updateDraftViews()
    }

    private fun translate(state: TranslationDraftState, write: Boolean) {
        if (state.busy) return
        val request = try { state.begin() } catch (e: IllegalArgumentException) {
            if (write) writeMessage = e.message.orEmpty() else readMessage = e.message.orEmpty()
            updateDraftViews(); return
        }
        updateDraftViews()
        runner.translate(listOf(TranslationSource(0, request.text)), request.target) completed@ { result ->
            if (!state.complete(request, result.getOrNull()?.get(0))) return@completed
            val message = result.exceptionOrNull()?.message ?: if (write) "译文已生成，核对后再填入" else "已完整翻译，可展开选择文字复制"
            if (write) writeMessage = message else readMessage = message
            updateDraftViews()
        }
    }

    private fun updateDraftViews() {
        readButton.text = if (readState.busy) "翻译中…" else "翻译成中文"; readButton.isEnabled = !readState.busy
        writeButton.text = if (writeState.busy) "翻译中…" else "翻译我的回复"; writeButton.isEnabled = !writeState.busy
        readStatus.text = if (readState.busy) "正在识别原文语言并翻译…" else readMessage
        writeStatus.text = if (writeState.busy) "正在翻译成${writeState.target.name}…" else writeMessage
        readOutput.visibility = if (readState.result == null) View.GONE else View.VISIBLE
        writeOutput.visibility = if (writeState.result == null) View.GONE else View.VISIBLE
        readText.text = readState.result.orEmpty(); writeText.text = writeState.result.orEmpty()
        readSourceLanguage.text = if (readState.result == null) "" else "原文语言：${readState.sourceLanguage?.name ?: "未能确定"}"
        reference.text = "中文原意：${writeState.source}"
        generateButton.isEnabled = readState.source.isNotBlank()
    }

    private fun renderTargets() {
        targetButton.text = "翻译成：${writeState.target.name} ▾"
        targetOptions.removeAllViews(); targetOptions.visibility = View.GONE
        (listOf(Lang.ZH, Lang.EN, Lang.PL, Lang.CS, Lang.HU) + writeState.target).distinct().chunked(3).forEach { group ->
            val row = ui.row()
            group.forEach { language -> ui.addEven(row, ui.button(language.name) { setTarget(language) }) }
            targetOptions.addView(row)
        }
    }

    private fun buildPhrases() {
        phrasePanel.visibility = View.GONE
        phrasePanel.background = ui.background(); phrasePanel.setPadding(ui.dp(8), ui.dp(5), ui.dp(8), ui.dp(8))
        val actions = ui.row()
        ui.addEven(actions, ui.button("＋新增") { editPhrase(null) })
        manageButton = ui.button("管理") { managing = !managing; closeEditor(); renderPhrases() }
        ui.addEven(actions, manageButton)
        phrasePanel.addView(actions); phrasePanel.addView(phraseList)
        clearButton = ui.button("清空常用句") { clearConfirmation.visibility = View.VISIBLE }
        phrasePanel.addView(clearButton)
        clearConfirmation.addView(ui.text("清空全部常用句？清空后可立即撤销。", 12f, "#9A5C00"))
        val clearActions = ui.row()
        ui.addEven(clearActions, ui.button("确认清空") {
            val previous = phrases.toList()
            if (persist { emptyList() }) {
                cleared = previous; deleted = null; closeEditor()
                clearConfirmation.visibility = View.GONE; phraseStatus.text = "已清空，可撤销"; renderPhrases()
            }
        })
        ui.addEven(clearActions, ui.button("取消") { clearConfirmation.visibility = View.GONE })
        clearConfirmation.addView(clearActions); clearConfirmation.visibility = View.GONE
        phrasePanel.addView(clearConfirmation)
        phraseEditor.addView(phraseEditorLabel); phraseEditor.addView(phraseEdit)
        val editing = ui.row()
        ui.addEven(editing, ui.button("保存常用句", true) {
            persist { QuickPhrases.save(phrases, editingId, phraseEdit.text.toString()) }.let { saved ->
                if (saved) { closeEditor(); phraseStatus.text = "已保存，点击常用句即可插入" }
            }
        })
        ui.addEven(editing, ui.button("取消") { closeEditor() })
        phraseEditor.addView(editing); phraseEditor.visibility = View.GONE
        phrasePanel.addView(phraseEditor); phrasePanel.addView(phraseError); phrasePanel.addView(phraseStatus)
        undoButton = ui.button("撤销删除") {
            cleared?.let { old ->
                if (persist {
                    val restored = old.filter { saved -> phrases.none { it.id == saved.id || it.text == saved.text } } + phrases
                    require(restored.size <= QuickPhrases.MAX_COUNT) { "常用句已满，请先整理再恢复" }
                    restored
                }) { cleared = null; renderPhrases(); phraseStatus.text = "已恢复清空的常用句" }
                return@button
            }
            val (index, phrase) = deleted ?: return@button
            if (phrases.any { it.text == phrase.text }) { deleted = null; renderPhrases(); return@button }
            if (persist {
                require(phrases.size < QuickPhrases.MAX_COUNT) { "常用句已满，请先删除一条再恢复" }
                phrases.toMutableList().apply { add(index.coerceAtMost(size), phrase) }
            }) { deleted = null; renderPhrases(); phraseStatus.text = "已恢复" }
        }
        phrasePanel.addView(undoButton); renderPhrases()
    }

    private fun renderPhrases() {
        phraseList.removeAllViews()
        manageButton.text = if (managing) "完成" else "管理"
        clearButton.visibility = if (managing && phrases.isNotEmpty()) View.VISIBLE else View.GONE
        if (!managing) clearConfirmation.visibility = View.GONE
        if (phrases.isEmpty()) phraseList.addView(ui.text("还没有常用句，点击“＋新增”添加"))
        phrases.forEachIndexed { index, phrase ->
            phraseList.addView(ui.button(phrase.text) {
                val insertion = PhraseInsertion.insert(writeEdit.text.toString(), phrase.text, writeEdit.selectionEnd)
                writeEdit.setText(insertion.text); writeEdit.setSelection(insertion.cursor.coerceAtMost(writeEdit.length()))
                writeEdit.requestFocus(); phraseStatus.text = "已插入，可继续选择其他常用句"
            }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; background = ui.background("#FFFFFF") })
            if (managing) {
                val row = ui.row()
                ui.addEven(row, ui.button("编辑") { editPhrase(phrase) })
                ui.addEven(row, ui.button("删除") {
                    if (persist { phrases.filterNot { it.id == phrase.id } }) {
                        deleted = index to phrase; cleared = null
                        if (editingId == phrase.id) closeEditor()
                        phraseStatus.text = "已删除，可撤销"; renderPhrases()
                    }
                })
                phraseList.addView(row)
            }
        }
        undoButton.text = if (cleared != null) "撤销清空" else "撤销删除"
        undoButton.visibility = if (deleted == null && cleared == null) View.GONE else View.VISIBLE
    }

    private fun editPhrase(phrase: QuickPhrase?) {
        editingId = phrase?.id
        phraseEditorLabel.text = if (phrase == null) "新增常用句" else "编辑常用句"
        phraseEdit.setText(phrase?.text.orEmpty()); phraseEdit.setSelection(phraseEdit.length())
        phraseError.text = ""; phraseEditor.visibility = View.VISIBLE; phraseEdit.requestFocus()
    }
    private fun closeEditor() { phraseEditor.visibility = View.GONE; editingId = null; phraseError.text = "" }
    private fun persist(change: () -> List<QuickPhrase>): Boolean = try {
        val next = change(); store.savePhrases(next); phrases = next; phraseError.text = ""; renderPhrases(); true
    } catch (e: Exception) { phraseError.text = e.message ?: "保存失败，请重试"; false }

    private fun copy(text: String) {
        (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("jev_translation", text))
        android.widget.Toast.makeText(ctx, "已复制", android.widget.Toast.LENGTH_SHORT).show()
    }
    private fun watch(edit: EditText, changed: (String) -> Unit) {
        edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed(s?.toString().orEmpty()) }
            override fun afterTextChanged(s: Editable?) {}
        })
    }
}
