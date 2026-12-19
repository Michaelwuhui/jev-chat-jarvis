package com.jev.probe.overlay

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowInsets
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.jev.probe.core.Analysis
import com.jev.probe.capture.ocr.ScreenCapture
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.AssistantStore
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.CollectionOrigin
import com.jev.probe.core.ConversationCollection
import com.jev.probe.core.Prefs
import com.jev.probe.core.RankedReply
import com.jev.probe.jev.Lang
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating overlay: a small draggable bubble that expands into a translucent
 * panel showing Jev's read of the chat plus 3 ranked candidate replies. All
 * actions are copy / fill — never send.
 *
 * Design goals: let the chat show through (adjustable opacity), keep the signal
 * scannable (danger badge + intent headline + reply cards), and stay out of the
 * way (draggable bubble that snaps to the edge and remembers its position).
 */
class OverlayController(private val ctx: Context, private val collection: ConversationCollection = ConversationCollection()) {

    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = Prefs(ctx)
    private var root: FrameLayout? = null
    private var bubble: TextView? = null
    private var dangerDot: View? = null
    private var panel: LinearLayout? = null
    private var contentBox: LinearLayout? = null
    private var contentScroll: ScrollView? = null
    private var conversationPage: LinearLayout? = null
    private var toolsPage: View? = null
    private var conversationTab: TextView? = null
    private var toolsTab: TextView? = null
    private var collectionPage: View? = null
    private var collectionTab: TextView? = null
    private var collectionBar: View? = null
    private var collectButton: TextView? = null
    private var collectFinishButton: TextView? = null
    private var collectionSelected = false
    private var toolsSelected = false
    private var expanded = false
    private var lp: WindowManager.LayoutParams? = null

    var onManualAnalyze: (() -> Unit)? = null
    var onTranslatedFill: ((String) -> Unit)? = null
    var onAnalyzePasted: ((String) -> Unit)? = null
    var onCollectionOrigin: (() -> CollectionOrigin?)? = null
    var onCollectionEditing: (() -> Unit)? = null
    var onCollectionFinished: ((ChatSnapshot) -> Unit)? = null
    var onCollectionEnded: (() -> Unit)? = null
    private val clipboardReader = FocusedClipboardReader(ctx) { setClipboardFocusable(it) }
    private val collectionPanel by lazy { CollectionPanel(ctx, collection,
        start = { startCollection() }, collect = { collectClipboard() }, finish = { finishCollection() },
        resume = {
            collection.resume(); onCollectionEditing?.invoke()
            collectionPanelReset(); if (expanded) toggle()
        },
        exit = {
            cancelClipboardRead(); collection.clear(); collectionPanelReset()
            selectPage(false); onCollectionEnded?.invoke()
        },
        changed = { updateCollectionIndicators() }) }
    private val assistantStore by lazy { AssistantStore(ctx) }
    private val translations by lazy { TranslationRunner(prefs) }
    private val incoming by lazy { IncomingTranslationPanel(ctx, assistantStore, translations) { showTools(false) } }
    private val tools by lazy { TranslationTools(ctx, assistantStore, translations,
        fill = { text -> fillAndCollapse(text) { onTranslatedFill?.invoke(it) } },
        analyzeOriginal = { text -> selectPage(false); onAnalyzePasted?.invoke(text) }) }

    /** null restores the settings default; a language overrides it for this chat. */
    var onReplyLanguageSelected: ((Lang?) -> Unit)? = null
    private var selectedReplyLanguage: Lang? = null

    /** Bubble menu → file the open conversation as a knowledge-base contact. */
    var onSaveContact: (() -> Unit)? = null

    /** Bubble menu → one manual screenshot + OCR of whatever app is open. */
    var onOcrCapture: (() -> Unit)? = null

    /** How much knowledge context the last analysis actually used. */
    private var ctxNotes = 0
    private var ctxHistory = 0

    /** A caveat about how the current snapshot was captured (OCR mode). */
    private var noteText: String? = null

    /** Whether the overlay window is currently on screen. */
    fun isShowing(): Boolean = root != null

    private var lastJudgment: Analysis? = null
    private var lastFill: ((String) -> Unit)? = null

    /** Set when [showReplies] was handed a draftAndRank failure, so the panel
     *  can say so instead of silently showing "（未生成候选回复）". */
    private var replyError: String? = null

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).roundToInt()

    /**
     * An accessibility service draws its own overlay; that is exactly what
     * TYPE_ACCESSIBILITY_OVERLAY is for, and it needs no SYSTEM_ALERT_WINDOW grant.
     * 1.7.0 stopped asking for that permission: "accessibility service + overlay
     * permission" is the classic screen-automation signature, and a system-styled
     * accessibility overlay is the honest version of the same UI.
     */
    private fun overlayType(): Int = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY

    private val screenW get() = ctx.resources.displayMetrics.widthPixels
    private val screenH get() = ctx.resources.displayMetrics.heightPixels

    /** Panel background: white with the user's opacity so the chat shows through. */
    private fun panelBg(): Int {
        val a = (prefs.overlayOpacity / 100f * 255).roundToInt().coerceIn(150, 255)
        return Color.argb(a, 255, 255, 255)
    }

    private fun card(radius: Int, color: Int, stroke: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (stroke) setStroke(dp(1), Color.parseColor("#22000000"))
    }

    // ---------------------------------------------------------------- window

    private fun ensureRoot(): Boolean {
        if (AssistantSession.hidden) return false
        if (root != null) return true
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // Saved coordinates may belong to a different display size/orientation.
            // Clamp both axes before adding the window so the entry cannot stay offscreen.
            val collapsedWidth = dp(if (collection.active) 250 else 52)
            x = (if (prefs.bubbleX >= 0) prefs.bubbleX else dp(8))
                .coerceIn(dp(8), maxOf(dp(8), screenW - collapsedWidth - dp(8)))
            y = (if (prefs.bubbleY >= 0) prefs.bubbleY else dp(150))
                .coerceIn(dp(24), maxOf(dp(24), screenH - dp(120)))
        }
        lp = params

        val r = FrameLayout(ctx)
        val p = buildPanel()
        val bubbleWrap = buildBubble(params)
        r.addView(p)
        r.addView(bubbleWrap)
        val ui = AssistantViews(ctx)
        val bar = ui.row().apply {
            background = card(12, panelBg(), stroke = true)
            setPadding(dp(4), dp(3), dp(4), dp(3))
            layoutParams = FrameLayout.LayoutParams(minOf(dp(250), screenW - dp(16)), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(56) }
        }
        collectButton = ui.button("收集这条", true) { collectClipboard() }
        bar.addView(collectButton, LinearLayout.LayoutParams(0, -2, 2f))
        ui.addEven(bar, ui.button("查看") { showCollection() })
        collectFinishButton = ui.button("完成") { finishCollection() }
        ui.addEven(bar, collectFinishButton!!)
        collectionBar = bar; r.addView(bar)
        r.setOnApplyWindowInsetsListener { _, insets ->
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            val normal = (screenH * 0.40f).roundToInt()
            val available = (screenH - keyboard - params.y - dp(190)).coerceAtLeast(dp(100))
            contentScroll?.let { scroll ->
                val height = if (keyboard > 0 && toolsSelected) minOf(normal, available) else normal
                if (scroll.layoutParams.height != height) {
                    scroll.layoutParams = scroll.layoutParams.apply { this.height = height }
                }
            }
            insets
        }
        root = r
        updateCollectionIndicators()
        try { wm.addView(r, params) } catch (e: Exception) {
            // The accessibility overlay needs no permission. If this platform
            // refuses it (or an old install still holds the overlay grant), try the
            // plain application overlay once before giving up.
            val retried = if (params.type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY &&
                Settings.canDrawOverlays(ctx)) {
                params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                runCatching { wm.addView(r, params) }.isSuccess
            } else false
            android.util.Log.e("JEVASSIST",
                "overlay addView failed: ${e.javaClass.simpleName}; retriedAsAppOverlay=$retried")
            if (!retried) root = null
        }
        return root != null
    }

    private fun buildBubble(params: WindowManager.LayoutParams): View {
        val wrap = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52))
        }
        val b = TextView(ctx).apply {
            text = "Jev"
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(235, 58, 122, 254))
            }
            layoutParams = FrameLayout.LayoutParams(dp(52), dp(52))
        }
        val dot = View(ctx).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.TRANSPARENT) }
            layoutParams = FrameLayout.LayoutParams(dp(12), dp(12)).apply {
                gravity = Gravity.TOP or Gravity.END
            }
        }
        wrap.addView(b)
        wrap.addView(dot)
        attachBubbleTouch(wrap, params)
        bubble = b; dangerDot = dot
        return wrap
    }

    private fun buildPanel(): LinearLayout {
        val p = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = card(18, panelBg(), stroke = true)
            elevation = dp(8).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(minOf(dp(316), screenW - dp(12)), FrameLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(56) // sit just below the bubble
            }
        }
        // Header
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(ctx).apply {
            text = "Jev 助手"; setTextColor(Color.parseColor("#111827")); textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(iconBtn("⚙") { openSettings() })
        header.addView(iconBtn("✕") { toggle() })
        p.addView(header)

        val tabs = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        conversationTab = pill("会话助手", false) { selectPage(false) }
        toolsTab = pill("翻译工具", false) { selectPage(true) }
        collectionTab = pill("收集会话", false) { showCollection() }
        listOf(conversationTab, toolsTab, collectionTab).forEach { tab ->
            tabs.addView(tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        }
        p.addView(tabs)

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            // Cap the height so the panel stays in the upper area and does not
            // cover the WeChat input box / keyboard. Scroll inside if taller.
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (screenH * 0.40f).roundToInt()).apply { topMargin = dp(6) }
        }
        val pages = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val conversation = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        (incoming.view.parent as? ViewGroup)?.removeView(incoming.view)
        conversation.addView(incoming.view)
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        conversation.addView(content)
        pages.addView(conversation)
        (tools.view.parent as? ViewGroup)?.removeView(tools.view)
        pages.addView(tools.view)
        (collectionPanel.view.parent as? ViewGroup)?.removeView(collectionPanel.view)
        pages.addView(collectionPanel.view)
        collectionPage = collectionPanel.view
        conversationPage = conversation; toolsPage = tools.view
        scroll.addView(pages)
        p.addView(scroll)
        contentScroll = scroll
        contentBox = content
        panel = p
        updatePageVisibility()
        return p
    }

    private fun iconBtn(glyph: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = glyph; setTextColor(Color.parseColor("#6B7280")); textSize = 16f
        setPadding(dp(10), dp(2), dp(6), dp(2))
        setOnClickListener { onClick() }
    }

    // --------------------------------------------------------------- gestures

    private fun attachBubbleTouch(v: View, params: WindowManager.LayoutParams) {
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        var moved = false; var downTime = 0L; var longFired = false
        val longPress = Runnable {
            if (!moved) { longFired = true; showBubbleMenu() }
        }
        v.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x; startY = params.y; touchX = e.rawX; touchY = e.rawY
                    moved = false; longFired = false; downTime = System.currentTimeMillis()
                    v.postDelayed(longPress, 500); true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - touchX).toInt(); val dy = (e.rawY - touchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                    // Keep a margin from both side edges: the extreme edge is MIUI's
                    // back-gesture zone, which steals touches and makes the bubble
                    // "stuck". Free positioning (no forced edge snap) also avoids it.
                    val width = if (expanded) minOf(dp(316), screenW - dp(16)) else if (collection.active) dp(250) else dp(52)
                    params.x = (startX + dx).coerceIn(dp(8), maxOf(dp(8), screenW - width - dp(8)))
                    params.y = (startY + dy).coerceIn(dp(24), screenH - dp(120))
                    root?.let { runCatching { wm.updateViewLayout(it, params) } }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPress)
                    if (longFired) { true }
                    else if (moved) {
                        prefs.bubbleX = params.x; prefs.bubbleY = params.y; true  // stays where dropped
                    } else { toggle(); true }
                }
                MotionEvent.ACTION_CANCEL -> { v.removeCallbacks(longPress); true }
                else -> false
            }
        }
    }

    private fun showBubbleMenu() {
        val menu = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(12, panelBg(), stroke = true)
            elevation = dp(8).toFloat()
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = FrameLayout.LayoutParams(dp(196), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(56) }
        }
        menu.addView(menuItem("翻译") { root?.removeView(menu); showTools(false) })
        menu.addView(menuItem("收集会话") { root?.removeView(menu); showCollection() })
        if (ScreenCapture.isEnabled(ctx)) menu.addView(menuItem("截屏识别一次") {
            root?.removeView(menu)
            if (expanded) toggle()
            onOcrCapture?.invoke()
        })
        menu.addView(menuItem("把当前会话存为联系人") { onSaveContact?.invoke(); root?.removeView(menu) })
        menu.addView(menuItem("打开设置") { openSettings(); root?.removeView(menu) })
        menu.addView(menuItem("隐藏助手（本次）") {
            AssistantSession.hide()
            hide()
            toast("已隐藏，可点控制中心“Jev 助手”、通知栏或主页恢复")
        })
        menu.addView(menuItem("取消") { root?.removeView(menu) })
        root?.addView(menu)
    }

    private fun menuItem(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label; setTextColor(Color.parseColor("#111827")); textSize = 14f
        setPadding(dp(12), dp(10), dp(12), dp(10)); setOnClickListener { onClick() }
    }

    private fun openSettings() {
        runCatching {
            ctx.startActivity(Intent().setClassName(ctx, "com.jev.probe.SettingsActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        if (expanded) toggle()
    }

    private var collapsedX = dp(6)
    private var collapsedY = dp(150)

    /** The service must not mistake this focusable editor for leaving the chat app. */
    fun ownsInputFocus(): Boolean = root != null && ((expanded && toolsSelected) || clipboardReader.busy)
    @Suppress("DEPRECATION")
    fun ownsAccessibilityWindow(windowId: Int): Boolean {
        val node = root?.createAccessibilityNodeInfo() ?: return false
        return try { windowId >= 0 && node.windowId == windowId } finally { node.recycle() }
    }

    private fun setInputMode(editing: Boolean) {
        val params = lp ?: return
        val r = root ?: return
        if (!editing) {
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(r.windowToken, 0)
            r.clearFocus()
        }
        params.flags = if (editing) (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL else params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        if (editing) params.y = dp(24)
        runCatching { wm.updateViewLayout(r, params) }
    }

    private fun updatePageVisibility() {
        conversationPage?.visibility = if (toolsSelected || collectionSelected) View.GONE else View.VISIBLE
        toolsPage?.visibility = if (toolsSelected) View.VISIBLE else View.GONE
        collectionPage?.visibility = if (collectionSelected) View.VISIBLE else View.GONE
        conversationTab?.alpha = if (toolsSelected || collectionSelected) 0.55f else 1f
        toolsTab?.alpha = if (toolsSelected) 1f else 0.55f
        collectionTab?.alpha = if (collectionSelected) 1f else 0.55f
    }

    private fun selectPage(showTools: Boolean) {
        cancelClipboardRead()
        collectionSelected = false; toolsSelected = showTools; updatePageVisibility()
        setInputMode(expanded && toolsSelected)
    }

    fun showTools(write: Boolean = false) {
        if (!ensureRoot()) return
        tools.show(write); selectPage(true)
        if (!expanded) toggle()
    }

    fun showCollection() {
        cancelClipboardRead()
        if (!ensureRoot()) return
        toolsSelected = false; collectionSelected = true
        collectionPanel.render(); updatePageVisibility(); setInputMode(false)
        if (!expanded) toggle()
    }

    fun showCollectionNotice(message: String) { showCollection(); collectionPanel.showMessage(message) }

    /** Restore a hidden bubble without changing an ongoing collection or its analysis. */
    fun restoreCollection() {
        if (root == null) {
            if (!ensureRoot()) return
            showIdle(collection.origin?.title)
            collectionSelected = true; toolsSelected = false; updatePageVisibility()
        }
        updateCollectionIndicators()
    }

    private fun startCollection() {
        val origin = onCollectionOrigin?.invoke()
        if (origin == null) { collectionPanel.showMessage("请先打开具体聊天或邮件，再开启收集；当前不能确认来源窗口。"); return }
        collection.start(origin); onCollectionEditing?.invoke()
        collectionPanelReset()
        if (expanded) toggle()
    }

    private fun collectionPanelReset() { collectionPanel.resetMessage(); updateCollectionIndicators() }

    private fun collectClipboard() {
        if (!collection.active || clipboardReader.busy) return
        val from = onCollectionOrigin?.invoke()
        if (from == null || collection.origin?.matches(from) != true) {
            showCollectionNotice("当前窗口与收集来源不同，请返回原会话继续；换客户时先结束本次收集。")
            return
        }
        val view = root ?: return
        val revision = collection.revision
        collectionPanel.setReading(true)
        clipboardReader.read(view) { result ->
            collectionPanel.setReading(false)
            result.onSuccess {
                if (collectionPanel.received(it, from, revision)) toast("已收集 ${collection.size} 条")
                else showCollection()
            }.onFailure { showCollectionNotice(it.message ?: "剪贴板读取失败，请重试") }
            updateCollectionIndicators()
        }
        updateCollectionIndicators()
    }

    private fun finishCollection() {
        if (clipboardReader.busy) { toast("正在读取，请稍候"); return }
        val snapshot = try { collection.finish() } catch (e: IllegalArgumentException) {
            showCollectionNotice(e.message.orEmpty()); return
        }
        collectionPanel.render(); updateCollectionIndicators(); selectPage(false)
        if (!expanded) toggle()
        onCollectionFinished?.invoke(snapshot)
    }

    private fun cancelClipboardRead() {
        if (clipboardReader.busy) { clipboardReader.cancel(); collectionPanel.setReading(false) }
    }

    private fun setClipboardFocusable(enabled: Boolean) {
        val params = lp ?: return; val view = root ?: return
        if (!enabled) { setInputMode(expanded && toolsSelected); return }
        params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        runCatching { wm.updateViewLayout(view, params) }
    }

    private fun updateCollectionIndicators() {
        collectionBar?.visibility = if (collection.active && !expanded) View.VISIBLE else View.GONE
        collectButton?.text = if (clipboardReader.busy) "读取中…" else "收集这条 · ${collection.size}"
        collectButton?.isEnabled = collection.active && !clipboardReader.busy
        collectFinishButton?.isEnabled = collection.size > 0 && !clipboardReader.busy
        collectionTab?.text = if (collection.inUse) "收集 ${collection.size} 条" else "收集会话"
    }

    private fun fillAndCollapse(text: String, fill: (String) -> Unit) {
        if (expanded) toggle() else setInputMode(false)
        // Capture the target synchronously; the service waits for window focus to settle.
        fill(text)
    }

    private fun toggle() {
        cancelClipboardRead()
        expanded = !expanded
        val params = lp ?: return
        if (expanded) {
            // Open the panel from the left, fully on-screen and up high (clear of the
            // input box), regardless of which edge the bubble was snapped to.
            collapsedX = params.x; collapsedY = params.y
            params.x = dp(6)
            val maxTop = (screenH * 0.14f).roundToInt()
            if (params.y > maxTop) params.y = maxTop
            panel?.visibility = View.VISIBLE
        } else {
            panel?.visibility = View.GONE
            params.x = if (collection.active) collapsedX.coerceIn(dp(8), maxOf(dp(8), screenW - dp(258))) else collapsedX
            params.y = collapsedY  // bubble returns to where it was
        }
        android.util.Log.d("JEVASSIST", "overlay: toggle expanded=$expanded x=${params.x} y=${params.y} saved=($collapsedX,$collapsedY)")
        root?.let { runCatching { wm.updateViewLayout(it, params) } }
        setInputMode(expanded && toolsSelected)
        updateCollectionIndicators()
    }

    // ------------------------------------------------------------ public API

    fun showIdle(title: String?) {
        if (!ensureRoot()) return
        bubble?.alpha = 0.55f
        // Either there is genuinely nothing to show yet, or the panel is empty
        // for some other reason (root got rebuilt after hide(), leaving
        // contentBox with zero children while lastJudgment still points at a
        // stale conversation) — either way an empty panel must never stay
        // literally blank.
        if (lastJudgment == null || contentBox?.childCount == 0) {
            setContent(listOf(bigButton("分析当前对话") { onManualAnalyze?.invoke() }))
        }
    }

    /**
     * Drop whatever judgment/candidates/note belonged to the previous
     * conversation. Call this before showing anything for a different chat
     * window (a different app, or new content in the same one) — otherwise a
     * leftover [lastJudgment] from a prior conversation can keep [showIdle]
     * from putting the "分析当前对话" button back, and a leftover [lastFill]
     * could fill the wrong chat's input box.
     */
    fun resetForNewConversation(resetTools: Boolean = false) {
        lastJudgment = null
        lastFill = null
        noteText = null
        replyError = null
        contentBox?.removeAllViews()
        incoming.setSnapshot(null)
        if (resetTools) { incoming.reset(); tools.resetConversation() }
    }

    fun setConversation(snapshot: ChatSnapshot?) { incoming.setSnapshot(snapshot) }
    fun translateIncoming() { incoming.start() }

    private fun bigButton(label: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
        background = card(12, Color.parseColor("#3A7AFE"))
        setPadding(dp(12), dp(11), dp(12), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setOnClickListener { onClick() }
    }

    fun showLoading() {
        if (!ensureRoot()) return
        bubble?.alpha = 1f
        ctxNotes = 0; ctxHistory = 0   // counts for the round that is starting
        replyError = null              // this round has not failed (yet)
        setContent(listOf(hint("分析中…")))
        incoming.start()
        if (!expanded) toggle()
    }

    fun showCaptureLoading() {
        if (!ensureRoot()) return
        selectPage(false); bubble?.alpha = 1f
        setContent(listOf(hint("正在识别当前屏幕，识别完成后开始分析…")))
        if (!expanded) toggle()
    }

    fun showCaptureError(message: String, allowScreenshot: Boolean = true) {
        if (!ensureRoot()) return
        selectPage(false); bubble?.alpha = 1f
        setContent(listOfNotNull(
            line("暂时无法读取消息", "#DC2626", 14f, true),
            line("原因：$message", "#374151", 13f),
            bigButton("重试识别") { onManualAnalyze?.invoke() },
            if (allowScreenshot && ScreenCapture.isEnabled(ctx)) bigButton("截屏识别一次") { onOcrCapture?.invoke() } else null,
            bigButton("粘贴原文翻译") { showTools(false) }))
        if (!expanded) toggle()
    }

    /** How many knowledge notes / history lines went into the pending analysis. */
    fun setContextInfo(notes: Int, history: Int) {
        ctxNotes = notes; ctxHistory = history
    }

    /** A caveat line for the panel (OCR mode); null clears it. */
    fun setNote(note: String?) {
        noteText = note
    }

    /**
     * Take the overlay out of the picture for one screenshot. INVISIBLE, not
     * removed: the window (and everything on it) must survive the round trip.
     */
    fun setHiddenForShot(hidden: Boolean) {
        root?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
    }

    fun showError(msg: String) {
        if (!ensureRoot()) return
        bubble?.alpha = 1f
        setContent(listOf(
            line("出错了", "#DC2626", 14f, true),
            hint(msg)))
    }

    fun showJudgment(a: Analysis) {
        if (AssistantSession.hidden) return
        lastJudgment = a
        render(a, generating = true)
    }

    fun setReplyLanguage(language: Lang?) {
        selectedReplyLanguage = language
        if (language != null) tools.setTarget(language)
    }

    /** Keep the judgment while replacing candidates; old text cannot be filled. */
    fun showRepliesLoading(): Boolean {
        if (AssistantSession.hidden) return false
        val a = lastJudgment?.copy(rankedReplies = emptyList()) ?: return false
        lastJudgment = a
        lastFill = null
        replyError = null
        render(a, generating = true)
        return true
    }

    fun showReplies(ranked: List<RankedReply>, error: String? = null, onFill: (String) -> Unit) {
        if (AssistantSession.hidden) return
        lastFill = onFill
        replyError = error
        val a = lastJudgment?.copy(rankedReplies = ranked) ?: return
        lastJudgment = a
        render(a, generating = false)
    }

    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

    fun hide() {
        cancelClipboardRead()
        val r = root ?: return
        setInputMode(false)
        incoming.cancel(); tools.cancel()
        runCatching { wm.removeView(r) }
        root = null; bubble = null; panel = null; contentBox = null; dangerDot = null; expanded = false
        conversationPage = null; toolsPage = null; collectionPage = null; collectionBar = null; contentScroll = null
    }

    fun destroy() { hide(); translations.close() }

    // --------------------------------------------------------------- rendering

    private fun setContent(views: List<View>) {
        val c = contentBox ?: return
        c.removeAllViews(); views.forEach { c.addView(it) }
    }

    private fun render(a: Analysis, generating: Boolean) {
        if (!ensureRoot()) return
        bubble?.alpha = 1f
        panel?.background = card(18, panelBg(), stroke = true) // re-apply in case opacity changed
        val views = ArrayList<View>()
        val details = ArrayList<View>()

        // What context this read was based on (knowledge base / remembered history).
        details.add(hint(
            if (ctxNotes == 0 && ctxHistory == 0) "未用知识库"
            else "知识库 $ctxNotes 条 · 历史 $ctxHistory 条"))

        // How this snapshot was captured, when it changes how to read it.
        noteText?.let { if (it.isNotBlank()) details.add(hint(it)) }

        // Danger badge — the alarm signal, up top and color-coded.
        a.dangerLevel?.let {
            val lvl = it.score.roundToInt()
            views.add(dangerBadge(lvl, it.maxLevel))
            tintBubbleDanger(it.score)
        }
        // Intent headline.
        a.trueIntent?.let {
            details.add(line("对方真实意图：${INTENT[it.choice] ?: it.choice}", "#111827", 15f, true))
            details.add(hint("把握 ${(it.confidence * 100).roundToInt()}%"))
        }
        // Compact secondary line: needs · action · reply-now.
        val bits = ArrayList<String>()
        a.sheNeeds?.let { bits.add("要${(NEEDS[it.choice] ?: it.choice)}") }
        a.bestAction?.let { bits.add(ACTION[it.choice] ?: it.choice) }
        a.shouldReplyNow?.let { bits.add(if (it >= 0.5) "可给实质" else "先别给实质") }
        if (bits.isNotEmpty()) details.add(line(bits.joinToString("  ·  "), "#374151", 13f))
        a.tensionResolved?.let { if (it >= 0.7) details.add(line("✓ 紧张已缓解", "#16A34A", 12f)) }
        val detailBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            details.forEach { addView(it) }
        }
        views.add(line("意图与风险说明 ▾", "#6B7280", 13f).apply {
            minHeight = dp(44)
            setOnClickListener {
                detailBox.visibility = if (detailBox.visibility == View.GONE) View.VISIBLE else View.GONE
                text = if (detailBox.visibility == View.VISIBLE) "收起说明 ▴" else "意图与风险说明 ▾"
            }
        })
        views.add(detailBox)

        views.add(divider())
        views.add(line("候选回复（Jev 排序）", "#9CA3AF", 12f))
        views.add(replyLanguageSelector(enabled = !generating))
        if (generating) {
            views.add(hint("生成中…"))
        } else {
            val fill = lastFill ?: {}
            a.rankedReplies.forEachIndexed { i, r ->
                views.add(replyCard(i + 1, r.text, r.chineseTranslation, (r.prob * 100).roundToInt(), fill))
            }
            if (a.rankedReplies.isEmpty()) {
                val msg = replyError?.let { "回复接口出错：$it" } ?: "（未生成候选回复）"
                views.add(hint(msg))
            }
        }
        views.add(bigButton("自己用中文写回复") { showTools(true) })
        views.add(reAnalyzeBtn())

        setContent(views)
        if (!expanded) toggle()
    }

    private fun dangerBadge(lvl: Int, max: Int): View {
        val color = dangerColor(lvl)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        row.addView(TextView(ctx).apply {
            text = "危险 $lvl/$max"
            setTextColor(Color.WHITE); textSize = 13f; setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = card(20, color)
        })
        row.addView(TextView(ctx).apply {
            text = "  " + dangerWord(lvl); setTextColor(color); textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
        })
        return row
    }

    private fun replyCard(rank: Int, text: String, chineseTranslation: String?, pct: Int, onFill: (String) -> Unit): View {
        val top = rank == 1
        val cardBg = if (top) Color.parseColor("#EAF1FF") else Color.parseColor("#F3F4F6")
        val c = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(12, cardBg)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = if (top) View.VISIBLE else View.GONE }
        c.addView(TextView(ctx).apply {
            this.text = "候选 ${rank} · ${pct}% ▾"; setTextColor(Color.parseColor("#3A7AFE")); textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(40); gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { body.visibility = if (body.visibility == View.GONE) View.VISIBLE else View.GONE }
        })
        body.addView(TextView(ctx).apply {
            this.text = text; setTextColor(Color.parseColor("#111827")); textSize = 14f
            setPadding(0, dp(3), 0, dp(7)); setLineSpacing(dp(2).toFloat(), 1f)
        })
        if (!chineseTranslation.isNullOrBlank()) {
            body.addView(TextView(ctx).apply {
                this.text = "中文对照：${chineseTranslation}"
                setTextColor(Color.parseColor("#4B5563")); textSize = 13f
                setPadding(0, 0, 0, dp(9)); setLineSpacing(dp(2).toFloat(), 1f)
            })
        }
        val btns = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(pill("复制", false) { copy(text) })
        // Fill, then collapse so the input box + keyboard are visible to review/send.
        btns.addView(pill("填入", true) { fillAndCollapse(text, onFill) })
        body.addView(btns); c.addView(body)
        return c
    }

    /** Expand inside the overlay so selecting never opens another window or IME. */
    private fun replyLanguageSelector(enabled: Boolean): View {
        val defaultLabel = if (prefs.replyFollowPeerLanguage) "默认（跟随对方）" else "默认（中文）"
        val currentLabel = selectedReplyLanguage?.name ?: defaultLabel
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, dp(3))
        }
        val options = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val toggle = TextView(ctx).apply {
            text = "回复语言：${currentLabel} ▾"
            textSize = 13f
            setTextColor(Color.parseColor("#3A7AFE"))
            background = card(10, Color.parseColor("#EAF1FF"))
            setPadding(dp(10), dp(9), dp(10), dp(9))
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            contentDescription = "选择回复语言，当前：${currentLabel}"
        }
        toggle.setOnClickListener {
            val open = options.visibility != View.VISIBLE
            options.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = "回复语言：${currentLabel} ${if (open) "▴" else "▾"}"
        }
        val languages = listOf(null, Lang.ZH, Lang.EN, Lang.PL, Lang.CS, Lang.HU)
        languages.chunked(3).forEach { group ->
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            group.forEach { language ->
                val label = language?.name ?: "默认"
                row.addView(TextView(ctx).apply {
                    text = if (language == selectedReplyLanguage) "✓ ${label}" else label
                    textSize = 12f
                    gravity = Gravity.CENTER
                    setTextColor(Color.parseColor("#3A7AFE"))
                    setPadding(dp(3), dp(10), dp(3), dp(10))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        options.visibility = View.GONE
                        toggle.text = "回复语言：${currentLabel} ▾"
                        if (language != selectedReplyLanguage) onReplyLanguageSelected?.invoke(language)
                    }
                })
            }
            options.addView(row)
        }
        options.addView(hint("仅当前会话有效；选择后重新生成回复"))
        box.addView(toggle)
        box.addView(options)
        return box
    }

    private fun pill(label: String, primary: Boolean, onClick: () -> Unit) = TextView(ctx).apply {
        text = label; textSize = 13f; gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(if (primary) Color.WHITE else Color.parseColor("#3A7AFE"))
        background = card(18, if (primary) Color.parseColor("#3A7AFE") else Color.parseColor("#FFFFFF"), stroke = !primary)
        setPadding(dp(18), dp(6), dp(18), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { rightMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    private fun reAnalyzeBtn() = TextView(ctx).apply {
        text = "重新分析"; textSize = 13f; gravity = Gravity.CENTER
        setTextColor(Color.parseColor("#6B7280"))
        setPadding(dp(10), dp(10), dp(10), dp(4))
        setOnClickListener { onManualAnalyze?.invoke() }
    }

    private fun tintBubbleDanger(score: Double) {
        val color = dangerColor(score.roundToInt())
        dangerDot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(color); setStroke(dp(2), Color.WHITE)
        }
    }

    // --------------------------------------------------------------- helpers

    private fun line(text: String, color: String, size: Float, bold: Boolean = false) =
        TextView(ctx).apply {
            this.text = text; setTextColor(Color.parseColor(color)); textSize = size
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, dp(2))
        }

    private fun hint(text: String) = line(text, "#9CA3AF", 12f)

    private fun divider() = View(ctx).apply {
        setBackgroundColor(Color.parseColor("#1F000000"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8); bottomMargin = dp(4)
        }
    }

    private fun copy(text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("jev_reply", text))
        toast("已复制")
    }

    private fun dangerColor(lvl: Int): Int = when {
        lvl >= 6 -> Color.parseColor("#DC2626")
        lvl >= 3 -> Color.parseColor("#D97706")
        else -> Color.parseColor("#16A34A")
    }

    private fun dangerWord(lvl: Int): String = when {
        lvl >= 8 -> "很危险"
        lvl >= 6 -> "偏危险"
        lvl >= 3 -> "留神"
        else -> "安全"
    }

    companion object {
        private val INTENT = mapOf(
            "confirm_you_care" to "确认你在不在乎", "vent_anger" to "在发泄情绪",
            "request_action" to "要你办事", "seek_explanation" to "要个解释",
            "casual_chat" to "随便聊聊", "close_topic" to "事情过去了")
        private val NEEDS = mapOf(
            "apology" to "道歉", "action" to "具体行动", "explanation" to "解释",
            "care" to "你的在乎", "nothing" to "（不用做什么）")
        private val ACTION = mapOf(
            "check_history" to "翻聊天记录", "apologize" to "先道歉", "give_commitment" to "给承诺",
            "explain" to "解释清楚", "acknowledge" to "接住情绪", "say_less" to "少说两句",
            "make_plan" to "定个安排")
    }
}
