package com.jev.probe.capture

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jev.probe.capture.ocr.MlKitOcr
import com.jev.probe.capture.ocr.OcrLine
import com.jev.probe.capture.ocr.ScreenCapture
import com.jev.probe.core.BubbleRect
import com.jev.probe.core.AssistantSession
import com.jev.probe.core.ChatSnapshot
import com.jev.probe.core.CollectionOrigin
import com.jev.probe.core.ConversationCollection
import com.jev.probe.core.FillTarget
import com.jev.probe.core.Msg
import com.jev.probe.core.Prefs
import com.jev.probe.core.RankedReply
import com.jev.probe.core.kb.ContextBuilder
import com.jev.probe.core.kb.KbStore
import com.jev.probe.jev.JevClient
import com.jev.probe.jev.Lang
import com.jev.probe.jev.ReplyLanguageMemory
import com.jev.probe.overlay.OverlayController
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The live capture service. It reads whichever adapted chat app is in the
 * foreground, detects a new incoming message from the other person, runs Jev
 * analysis off the main thread, and drives the floating overlay.
 *
 * Per-app node rules live in [ChatAppAdapter] implementations; everything here
 * is app-agnostic.
 *
 * It never sends a message. The only write action is ACTION_SET_TEXT (or a
 * clipboard PASTE fallback) to fill the chat input box when the user taps
 * "填入"; the user still presses send.
 */
open class ChatCaptureService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    /** Recreated on (re)connect: a passivated instance shuts its pool down. */
    private var worker = Executors.newFixedThreadPool(2)

    /** True while this instance owns the overlay; see [ServiceOwnership]. */
    @Volatile private var active = false

    /** Adapted chat apps, keyed by package name. */
    private val adapters = listOf(WeChatAdapter(), QQAdapter(), XAdapter(), FeishuAdapter()).associateBy { it.pkg }

    /** Submit to the worker, ignoring rejection after the service is torn down
     *  (a stale overlay callback must never crash the process). */
    private fun submit(task: () -> Unit) {
        try { worker.execute(task) } catch (_: RejectedExecutionException) { }
    }
    private lateinit var prefs: Prefs
    private var overlay: OverlayController? = null
    private val collection = ConversationCollection()

    private var lastSignature: String = ""
    private var activePkg: String? = null
    private var analyzing = false
    private val replyLanguages = ReplyLanguageMemory()
    private var selectedReplyLanguage: Lang? = null
    @Volatile private var analysisVersion = 0L

    /** Last known-good (non-transient) title per package. See [isTransientTitle]:
     *  a page like X's DM thread briefly shows "连接中…" as `snapshot.title`
     *  right after opening, which must never overwrite a real conversation
     *  title or get saved as a contact name. Never cleared on app switch — the
     *  next real title for that package simply replaces it. */
    private val lastGoodTitle: MutableMap<String, String> = HashMap()
    private val debounce = Runnable { runAnalysis() }
    private var pendingSnapshot: ChatSnapshot? = null
    private var lastAnalyzedSnapshot: ChatSnapshot? = null
    @Volatile private var currentSnapshot: ChatSnapshot? = null
    private var foregroundPkg: String? = null

    // ---- OCR path (B stage). Everything here runs on the main thread: the
    // screenshot callback and the ML Kit callback are both posted back to it.
    private val screenCapture by lazy {
        ScreenCapture(this,
            hideOverlay = { overlay?.setHiddenForShot(true) },
            restoreOverlay = { overlay?.setHiddenForShot(false) })
    }
    private val ocr = MlKitOcr()
    private var ocrBusy = false
    private var ocrVersion = 0L
    private var ocrTarget: CaptureTarget? = null

    /** Keep a manual OCR result visible while the same empty-node screen emits events. */
    private var lastOcrSignature: String = ""

    /** Restore only the entry; a notification tap must not itself launch analysis or OCR. */
    private val restoreSessionOverlay = Runnable {
        if (!prefs.enabled || AssistantSession.hidden) return@Runnable
        val root = captureRoot() ?: return@Runnable
        if (collection.inUse) overlay?.restoreCollection()
        else showManualOverlayFor(root.packageName.toString())
    }
    private val sessionListener: (Boolean) -> Unit = { hidden ->
        main.removeCallbacks(restoreSessionOverlay)
        if (hidden) {
            // Both the bubble menu and Quick Settings must invalidate pending work.
            pauseForHiddenSession()
            overlay?.hide()
        } else main.post(restoreSessionOverlay)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = Prefs(this)
        // The system can reconnect while an old instance is still alive; only the
        // newest connection may build an overlay, the previous one is stood down.
        val tookOver = ServiceOwnership.claim(this) { passivate() }
        active = true
        if (worker.isShutdown) worker = Executors.newFixedThreadPool(2)
        if (tookOver) {
            Log.w(TAG, "accessibility service reconnected; took over from the previous instance")
            runCatching {
                android.widget.Toast.makeText(this,
                    "Jev 已重新连接无障碍服务，旧的实例已停止。",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        AssistantSession.addListener(sessionListener)
        overlay = OverlayController(this, collection)
        overlay?.onManualAnalyze = { analyzeCurrentScreen() }
        overlay?.onCollectionOrigin = { if (ocrBusy) null else currentCollectionOrigin() }
        overlay?.onCollectionEditing = {
            val origin = collection.origin
            if (origin != null) {
                val empty = ChatSnapshot(origin.title, emptyList(), manuallyCollected = true)
                prepareReplyConversation(origin.packageName, empty)
                activePkg = origin.packageName; currentSnapshot = empty; lastSignature = ""
            }
            analysisVersion++; analyzing = false; pendingSnapshot = null; lastAnalyzedSnapshot = null
            main.removeCallbacks(debounce)
            overlay?.resetForNewConversation(resetTools = true)
        }
        overlay?.onCollectionFinished = { analyzeCollection(it) }
        overlay?.onCollectionEnded = {
            analysisVersion++; analyzing = false; pendingSnapshot = null; currentSnapshot = null; lastAnalyzedSnapshot = null
            main.removeCallbacks(debounce)
            selectedReplyLanguage = null; lastSignature = ""
            overlay?.setReplyLanguage(null); overlay?.resetForNewConversation(resetTools = true); overlay?.showIdle(null)
            main.post { maybeCapture() }
        }
        overlay?.onTranslatedFill = { text -> fillInput(text) }
        overlay?.onAnalyzePasted = { text ->
            if (collection.inUse) {
                overlay?.showCollectionNotice("请先完成或结束本次收集，再单独分析粘贴的内容。")
            } else if (text.isNotBlank()) {
                analysisVersion++; analyzing = false; main.removeCallbacks(debounce)
                // The pasted original remains peer text. Its Chinese translation is display-only.
                pendingSnapshot = ChatSnapshot(currentSnapshot?.title, listOf(Msg("other", text)))
                runAnalysis()
            }
        }
        overlay?.onReplyLanguageSelected = { language ->
            if (!analyzing) {
                (lastAnalyzedSnapshot ?: currentSnapshot)?.let {
                    selectedReplyLanguage = language
                    overlay?.setReplyLanguage(language)
                    pendingSnapshot = it
                    main.removeCallbacks(debounce)
                    runAnalysis(repliesOnly = true)
                }
            }
        }
        // Bubble menu: file the open conversation as a knowledge-base contact.
        // Contacts are never created automatically — this is the one-tap way in.
        overlay?.onSaveContact = {
            val title = currentSnapshot?.title
            val pkg = activePkg ?: foregroundPkg ?: ""
            when {
                title.isNullOrBlank() -> overlay?.toast("当前会话没有标题，存不了")
                isTransientTitle(title) -> overlay?.toast("当前会话标题还没加载出来，稍后再试")
                else -> submit {
                    val msg = try {
                        KbStore.get(this).saveOrMergeContact(title, pkg)
                    } catch (e: Exception) { "保存失败：${e.javaClass.simpleName}" }
                    main.post { overlay?.toast(msg) }
                }
            }
        }
        // Bubble menu: one manual screenshot + OCR, for any app at all.
        overlay?.onOcrCapture = { ocrCaptureManual() }
        // Keep the process at foreground importance so MIUI does not freeze us.
        runCatching { KeepAliveService.start(this) }
        // Load the bundled OCR model now, off the main thread: the first
        // recognize() otherwise pays for it inside the screenshot callback.
        submit { MlKitOcr.warmUp() }
        // HyperOS may kill and restart us. On (re)connect, proactively re-show the
        // bubble for whatever chat is already open, so it comes back on its own
        // instead of waiting for the user to scroll.
        main.postDelayed({ if (prefs.enabled) runCatching { maybeCapture() } }, 900)
        isConnected = true
        Log.i(TAG, "capture service connected")
    }

    /** A user dismissal cancels work, unlike hiding for Home, settings or a screenshot. */
    private fun pauseForHiddenSession() {
        analysisVersion++; ocrVersion++
        screenCapture.cancel()
        analyzing = false; ocrBusy = false; ocrTarget = null
        pendingSnapshot = null; currentSnapshot = null; lastAnalyzedSnapshot = null
        lastSignature = ""; lastOcrSignature = ""
        main.removeCallbacks(debounce)
        overlay?.resetForNewConversation()
        // The explicit collection remains in memory for every restore entry.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // A passivated duplicate must never touch the overlay or read the screen —
        // unless its owner has since been destroyed, in which case nobody else can
        // bring the overlay back (see reclaimIfOrphaned).
        if (!active) { reclaimIfOrphaned(); return }
        if (!prefs.enabled) {
            if (ocrBusy) pauseForHiddenSession()
            main.post { overlay?.hide() }; return
        }
        if (AssistantSession.hidden) return

        val type = event.eventType
        // Translation editors belong to our overlay, not to a new conversation.
        // In particular, their text changes must never be captured as peer messages.
        val eventRoot = rootInActiveWindow
        if (eventRoot != null && windows.any { it.id == eventRoot.windowId && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return
        if (eventRoot?.packageName?.toString() == packageName &&
            (overlay?.ownsInputFocus() == true || overlay?.ownsAccessibilityWindow(eventRoot.windowId) == true)) return
        // Scrolling/selecting/copying must not replace the explicit collection with screen/OCR text.
        if (collection.inUse) {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_VIEW_SCROLLED) {
                val fg = eventRoot?.packageName?.toString()
                if (fg != null && fg != packageName) foregroundPkg = fg
                if (fg == packageName || fg == "com.android.systemui" || fg == "com.miui.home" ||
                    fg?.contains("launcher", ignoreCase = true) == true) {
                    // Keep the collected list, but late responses must not reopen the overlay on Home/settings.
                    analysisVersion++; analyzing = false; pendingSnapshot = null
                    overlay?.hide()
                }
                else if (fg != null && overlay?.isShowing() != true) overlay?.restoreCollection()
            }
            return
        }
        // Decide "did we leave the chat app" from the REAL active window, not the
        // event's package. The event package can be an IME (e.g. com.tencent.wetype)
        // or the status bar while the chat app is still foreground — keying off it
        // made the bubble flicker (hide → re-show → hide…). rootInActiveWindow stays
        // on the chat app while the keyboard is up, so this is stable.
        //
        // An app with no adapter is NOT a reason to take the bubble away: the only
        // way into DingTalk / Telegram / anything else is a manual analysis or
        // "截屏识别一次", and a bubble that is gone cannot be tapped. So we park
        // the idle bubble there instead — still no automatic capture, no analysis.
        // The bubble does come off for places where it would only be in the way:
        // our own settings screens, the launcher, and the system UI.
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val fg = rootInActiveWindow?.packageName?.toString()
            if (fg != null && fg != packageName) foregroundPkg = fg
            // Hiding/restoring the overlay for a screenshot must not erase its progress.
            if (ocrBusy && fg == ocrTarget?.packageName) return
            if (fg != null && fg !in adapters) {
                showManualOverlayFor(fg)
                return
            }
        }

        when (type) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> maybeCapture()
        }
    }

    /** Manual tools must remain reachable even when automatic capture cannot read a chat. */
    private fun showManualOverlayFor(pkg: String, discardCapturedChat: Boolean = false) {
        if (AssistantSession.hidden) return
        val drop = pkg == packageName || pkg.contains("launcher", ignoreCase = true) ||
            pkg == "com.miui.home" || pkg == "com.android.systemui"
        if (drop) {
            analysisVersion++; analyzing = false; pendingSnapshot = null
            main.removeCallbacks(debounce)
            overlay?.hide()
            return
        }
        foregroundPkg = pkg
        val reset = pkg != activePkg || (discardCapturedChat && currentSnapshot != null)
        if (reset) {
            analysisVersion++; analyzing = false; currentSnapshot = null; pendingSnapshot = null
            lastAnalyzedSnapshot = null; activePkg = pkg; lastSignature = ""; selectedReplyLanguage = null
            lastOcrSignature = ""
            main.removeCallbacks(debounce)
            overlay?.setReplyLanguage(null)
            overlay?.resetForNewConversation(resetTools = true)
        }
        if (reset || overlay?.isShowing() != true) overlay?.showIdle(null)
    }

    private fun maybeCapture() {
        if (!prefs.enabled || AssistantSession.hidden || ocrBusy || collection.inUse) return
        val root = rootInActiveWindow ?: return
        val pkg = root.packageName?.toString()
        if (windows.any { it.id == root.windowId && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return
        if (pkg == packageName && (overlay?.ownsInputFocus() == true ||
                overlay?.ownsAccessibilityWindow(root.windowId) == true)) return
        // Apps with no adapter are never handled automatically (v1.3 revision):
        // restore their manual entry on service reconnect/content events as well as app switches.
        // This displays a bubble only; it never reads the clipboard, takes a screenshot or calls a model.
        val adapter = adapters[pkg] ?: run {
            if (!pkg.isNullOrBlank()) showManualOverlayFor(pkg)
            return
        }
        // A hidden/unsupported node tree (or a non-chat page) blocks automatic
        // capture, not access to translation and explicit clipboard collection.
        val rawSnapshot = adapter.extract(root, resources) ?: run {
            showManualOverlayFor(pkg ?: "", discardCapturedChat = true)
            return
        }
        // Stabilize the title BEFORE anything below reads it: some apps (X) show
        // a transient "连接中…" title for a moment right after opening a thread.
        val snapshot = stabilizeTitle(pkg ?: "", rawSnapshot)
        if (!prefs.isAllowed(snapshot.title)) {
            showManualOverlayFor(pkg ?: "", discardCapturedChat = true)
            return
        }
        // Empty nodes never authorize a background screenshot. Older settings
        // may still enable OCR; they now apply only to an explicit manual tap.
        if (snapshot.messages.isEmpty()) {
            val sig = ocrSignature(pkg ?: "", snapshot.title, snapshot.bubbleRects)
            showManualOverlayFor(pkg ?: "", discardCapturedChat = sig != lastOcrSignature)
            return
        }

        // Switching to another adapted app resets the dedupe signature, so two apps
        // whose last few messages happen to match cannot swallow each other.
        prepareReplyConversation(pkg ?: "", snapshot)
        if (pkg != activePkg) { activePkg = pkg; lastSignature = "" }

        currentSnapshot = snapshot
        val sig = snapshot.signature()
        val showing = overlay?.isShowing() == true
        // Same content and the bubble is already up → nothing to do.
        if (sig == lastSignature && showing) return
        // Same content but the bubble is gone (killed by MIUI, or we left and came
        // back) → just put the bubble back, do NOT re-analyze (saves tokens/time).
        if (sig == lastSignature && !showing) { main.post { overlay?.showIdle(snapshot.title) }; return }
        // Anything else reaching here is a genuinely different conversation (new
        // app, or new content in this one) — a leftover judgment/candidates from
        // whatever was shown before must not leak into it.
        main.post { overlay?.resetForNewConversation(); overlay?.setConversation(snapshot) }
        lastSignature = sig
        Log.d(TAG, "snapshot[$pkg] title=${snapshot.title} n=${snapshot.messages.size} " +
            snapshot.messages.takeLast(6).joinToString(" | ") { "${it.side}:${it.text.length}" }) // sides + lengths only, never content

        // Trigger only when the newest message is from the other person, and only
        // if auto-analyze is on. Otherwise show the idle bubble (tap to analyze).
        if (snapshot.latestFrom != "other" || !prefs.autoAnalyze) {
            main.post { overlay?.showIdle(snapshot.title) }; return
        }

        pendingSnapshot = snapshot
        main.removeCallbacks(debounce)
        main.postDelayed(debounce, 800) // debounce bursts of content-changed events
    }

    /** A placeholder title an app shows only for a moment (e.g. X's "连接中…"
     *  right after opening a DM thread) — never a real conversation title.
     *  Blank/null counts too, so a caller can always fall back the same way. */
    private fun isTransientTitle(t: String?): Boolean {
        val trimmed = t?.trim()?.removeSuffix("…")?.removeSuffix("...")?.trim()
        if (trimmed.isNullOrEmpty()) return true
        val lower = trimmed.lowercase()
        return TRANSIENT_TITLE_WORDS.any { lower.contains(it.lowercase()) }
    }

    /** Replace a transient title with the last known-good one for this package
     *  (if any), and otherwise remember the current title as the new good one. */
    private fun stabilizeTitle(pkg: String, snapshot: ChatSnapshot): ChatSnapshot {
        if (isTransientTitle(snapshot.title)) {
            val good = lastGoodTitle[pkg] ?: return snapshot
            return snapshot.copy(title = good)
        }
        snapshot.title?.let { lastGoodTitle[pkg] = it }
        return snapshot
    }

    /** A manual language choice belongs to this chat, never the next chat/app. */
    private fun prepareReplyConversation(pkg: String, snapshot: ChatSnapshot) {
        val changedChat = activePkg != pkg || currentSnapshot?.title != snapshot.title
        if (changedChat || currentSnapshot?.signature() != snapshot.signature()) {
            analysisVersion++ // ignore responses still in flight for old content
            analyzing = false
            pendingSnapshot = null
            main.removeCallbacks(debounce)
        }
        if (changedChat) {
            lastAnalyzedSnapshot = null
            selectedReplyLanguage = null
            overlay?.setReplyLanguage(null)
            overlay?.resetForNewConversation(resetTools = true)
            lastSignature = ""
        }
    }

    private fun runAnalysis(repliesOnly: Boolean = false) {
        if (!prefs.enabled || AssistantSession.hidden) return
        val snapshot = pendingSnapshot ?: return
        if (analyzing) return
        lastAnalyzedSnapshot = snapshot
        overlay?.setConversation(snapshot)
        if (!prefs.hasKey()) {
            overlay?.translateIncoming()
            main.post { overlay?.showError("未设置判断接口密钥，去设置里填；单独翻译只需配置回复接口") }; return
        }
        analyzing = true
        val version = ++analysisVersion
        val language = selectedReplyLanguage
        val reuseJudgment = repliesOnly && overlay?.showRepliesLoading() == true
        if (!reuseJudgment) overlay?.showLoading()
        overlay?.setNote(snapshot.note)
        val client = JevClient(prefs, replyLanguages)
        val rel = prefs.relationship
        val pkg = activePkg ?: ""
        val conversationKey = ReplyLanguageMemory.conversationKey(pkg, snapshot.title)
        // Read/written only on the main thread. A quick draft must wait for its
        // judgment, and a language change must never show older candidates.
        var judgmentDone = reuseJudgment
        var repliesDone = false
        var judgmentError: String? = null
        var replyError: String? = null
        var ranked = emptyList<RankedReply>()
        fun showCompletedReplies() {
            if (version != analysisVersion || !judgmentDone || !repliesDone) return
            analyzing = false
            val error = judgmentError
            if (error != null) overlay?.showError(error)
            else overlay?.showReplies(ranked, replyError) { text -> fillInput(text) }
        }
        // Knowledge context first (local file reads only, a few ms), then the two
        // network calls in parallel on the pool. A failure here must never stop
        // the analysis — it just means no extra context this round.
        submit {
            if (version != analysisVersion || AssistantSession.hidden) return@submit
            val ctx = try {
                ContextBuilder.build(this, snapshot, pkg, prefs)
            } catch (e: Exception) {
                Log.w(TAG, "context build failed: ${e.javaClass.simpleName}"); null
            }
            main.post {
                if (version == analysisVersion) overlay?.setContextInfo(ctx?.notes?.size ?: 0, ctx?.history?.size ?: 0)
            }

            // Judgment is fast (~1s) — show it immediately.
            if (!reuseJudgment) submit judgmentTask@ {
                if (version != analysisVersion || AssistantSession.hidden) return@judgmentTask
                val judgment = client.judge(snapshot, rel, ctx)
                main.post {
                    if (version != analysisVersion) return@post
                    judgmentDone = true
                    judgmentError = judgment.error
                    if (judgment.error != null) overlay?.showError(judgment.error)
                    else overlay?.showJudgment(judgment)
                    showCompletedReplies()
                }
            }
            // Candidate replies are slower (generative + rank) — fill in when ready.
            submit replyTask@ {
                if (version != analysisVersion || AssistantSession.hidden) return@replyTask
                var error: String? = null
                val replies = try { client.draftAndRank(snapshot, rel, ctx, conversationKey, language) } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                    emptyList()
                }
                main.post {
                    if (version != analysisVersion) return@post
                    ranked = replies
                    replyError = error
                    repliesDone = true
                    showCompletedReplies()
                }
            }
        }
    }

    // ------------------------------------------------------------------ OCR

    /** Both analyze buttons refresh from the current app, never from stale cached text. */
    private fun analyzeCurrentScreen() {
        if (collection.active) { overlay?.showCollectionNotice("请先核对收集列表，点击“完成并分析”。"); return }
        if (collection.phase == ConversationCollection.Phase.READY) { analyzeCollection(collection.snapshot()); return }
        if (ocrBusy) { overlay?.toast("正在识别当前屏幕，请稍候"); return }
        analysisVersion++; analyzing = false; pendingSnapshot = null; lastAnalyzedSnapshot = null
        main.removeCallbacks(debounce)
        overlay?.resetForNewConversation()
        val root = captureRoot()
        if (root == null) {
            overlay?.showCaptureError("暂时无法读取聊天窗口。请先打开具体聊天，收起键盘后重试；仍读不到时，重新开启 Jev 无障碍服务。")
            return
        }
        val pkg = root.packageName.toString()
        val adapter = adapters[pkg]
        val snapshot = adapter?.extract(root, resources)?.let { stabilizeTitle(pkg, it) }
        if (snapshot?.messages.isNullOrEmpty() && !ScreenCapture.isEnabled(this)) {
            showTextOnlyCaptureHint()
            return
        }
        if (snapshot?.messages.isNullOrEmpty() && !ScreenCapture.isPackageAllowed(pkg)) {
            showScreenshotProtection()
            return
        }
        when (ManualCaptureRoute.select(adapter != null, snapshot, prefs.ocrFallback)) {
            ManualCaptureRoute.NOT_IN_CHAT -> overlay?.showCaptureError("未识别到聊天消息节点。请先打开具体聊天；若已在聊天中，可点“截屏识别一次”，或重新开启 Jev 无障碍服务后重试。")
            ManualCaptureRoute.OCR_DISABLED -> overlay?.showCaptureError("当前窗口读不到消息正文，请在设置中开启 OCR 兜底，或粘贴原文翻译。")
            ManualCaptureRoute.SCREENSHOT -> ocrCaptureManual()
            ManualCaptureRoute.CHAT_TEXT -> {
                val fresh = snapshot ?: return
                if (!prefs.isAllowed(fresh.title)) { overlay?.showCaptureError("当前会话不在允许分析的名单中，请检查设置。"); return }
                prepareReplyConversation(pkg, fresh)
                activePkg = pkg; currentSnapshot = fresh; lastSignature = fresh.signature()
                overlay?.resetForNewConversation()
                pendingSnapshot = fresh
                runAnalysis()
            }
        }
    }

    /** Resolve the live chat even when tapping our overlay makes it the active window. */
    private fun captureRoot(): AccessibilityNodeInfo? {
        if (!prefs.enabled || AssistantSession.hidden) return null
        val activeRoot = rootInActiveWindow ?: return null
        val currentWindows = windows
        val root = if (activeRoot.packageName?.toString() == packageName &&
            overlay?.ownsAccessibilityWindow(activeRoot.windowId) == true) {
            // Active means "being touched", not necessarily the foreground app.
            // Only our exact overlay may defer to the currently focused app window.
            // Never use a remembered package, an unfocused window or a settings screen.
            val focused = currentWindows.singleOrNull { it.isFocused } ?: return null
            if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION || focused.id < 0) return null
            focused.root?.takeIf { it.windowId == focused.id } ?: return null
        } else activeRoot
        val pkg = root.packageName?.toString() ?: return null
        if (pkg == packageName || pkg.contains("launcher", ignoreCase = true) ||
            pkg == "com.miui.home" || pkg == "com.android.systemui") return null
        if (currentWindows.any { it.id == root.windowId && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return null
        return root
    }

    private fun captureTarget(): CaptureTarget? = captureRoot()?.let { root ->
        CaptureTarget(root.packageName.toString(), root.windowId,
            findTitleInActionBar(root, Int.MAX_VALUE, resources.displayMetrics.widthPixels, resources, 0.15, 0.85))
    }

    private fun currentCollectionOrigin(): CollectionOrigin? {
        val root = captureRoot() ?: return null
        val pkg = root.packageName.toString()
        val adapter = adapters[pkg]
        // Collection is an explicit copy workflow, so missing adapter nodes must
        // not prevent it. Still bind to the live app/window, and use copy-only
        // filling when its title cannot be confirmed (see chatRoot).
        val title = adapter?.extract(root, resources)?.title
            ?: findTitleInActionBar(root, Int.MAX_VALUE, resources.displayMetrics.widthPixels, resources, 0.15, 0.85)
        return CollectionOrigin(pkg, root.windowId, title)
    }

    private fun analyzeCollection(snapshot: ChatSnapshot) {
        val origin = collection.origin ?: return
        if (collection.phase != ConversationCollection.Phase.READY) return
        prepareReplyConversation(origin.packageName, snapshot)
        analysisVersion++; analyzing = false; main.removeCallbacks(debounce)
        activePkg = origin.packageName; currentSnapshot = snapshot; lastSignature = snapshot.signature()
        overlay?.resetForNewConversation()
        pendingSnapshot = snapshot
        runAnalysis()
    }

    private fun rejectChangedCapture(manual: Boolean, version: Long = ocrVersion) {
        if (version != ocrVersion) return
        ocrBusy = false; ocrTarget = null; lastOcrSignature = ""
        if (manual && prefs.enabled && !AssistantSession.hidden) overlay?.showCaptureError("界面已变化，请回到要分析的聊天后重试。")
    }

    /**
     * Bubble menu → "截屏识别一次". Works on allowed apps, adapted or not: one
     * screenshot, every line OCR'd, lines grouped into pseudo-bubbles by line
     * spacing. Nobody can tell who said what this way, so everything is filed as
     * the other person and the panel says so.
     */
    private fun ocrCaptureManual() {
        if (!ScreenCapture.isEnabled(this)) { showTextOnlyCaptureHint(); return }
        if (collection.inUse) { overlay?.showCollectionNotice("请先结束本次收集，再使用截屏识别。"); return }
        if (ocrBusy) { overlay?.toast("正在识别当前屏幕，请稍候"); return }
        val target = captureTarget()
        if (target == null) {
            overlay?.showCaptureError("无法确认当前聊天窗口，请打开要识别的聊天、收起键盘后重试，或粘贴原文翻译。")
            return
        }
        if (!ScreenCapture.isPackageAllowed(target.packageName)) { showScreenshotProtection(); return }
        analysisVersion++; analyzing = false; pendingSnapshot = null; lastAnalyzedSnapshot = null
        main.removeCallbacks(debounce)
        overlay?.resetForNewConversation()
        overlay?.showCaptureLoading()
        ocrCapture(target.title, emptyList(), target.packageName, manual = true)
    }

    private fun showScreenshotProtection() {
        overlay?.showCaptureError(ScreenCapture.WECHAT_PROTECTION_MESSAGE, allowScreenshot = false)
    }

    private fun showTextOnlyCaptureHint() {
        overlay?.showCaptureError(ScreenCapture.TEXT_ONLY_MESSAGE, allowScreenshot = false)
    }

    /**
     * What the screen would look like to a camera, as far as the tree can tell.
     *
     * Feishu: the conversation title plus every bubble rectangle and its side —
     * the bubbles move whenever the list scrolls or a message arrives, and stay
     * put when only chrome (caret, presence dot, timestamp) redraws. Apps that
     * give us no rectangles use package + title. This only preserves the manual
     * result while the same screen emits events; it never authorizes a screenshot.
     */
    private fun ocrSignature(pkg: String, title: String?, rects: List<BubbleRect>): String {
        if (rects.isEmpty()) return pkg + "|" + (title ?: "")
        return (title ?: "") + "|" + rects.joinToString(";") { br ->
            val r = br.rect
            "${r.left},${r.top},${r.right},${r.bottom},${br.side}"
        }
    }

    /**
     * Screenshot, then either OCR each known bubble rect (Feishu: the tree knows
     * where the bubbles are and who sent them, just not what they say) or OCR
     * the whole screen (everything else).
     */
    private fun ocrCapture(treeTitle: String?, rects: List<BubbleRect>, pkg: String, manual: Boolean) {
        if (!ScreenCapture.isEnabled(this)) { showTextOnlyCaptureHint(); return }
        if (!manual || ocrBusy) return
        if (!ScreenCapture.isPackageAllowed(pkg)) { showScreenshotProtection(); return }
        val target = captureTarget()
        if (target == null || target.packageName != pkg) { rejectChangedCapture(manual); return }
        val version = ++ocrVersion
        val isCurrent = { version == ocrVersion && target.matches(runCatching { captureTarget() }.getOrNull()) }
        ocrBusy = true; ocrTarget = target
        screenCapture.capture(target, isCurrent) { res ->
            if (!isCurrent()) {
                if (res is ScreenCapture.Result.Ok) res.bitmap.recycle()
                rejectChangedCapture(manual, version)
                return@capture
            }
            when (res) {
                is ScreenCapture.Result.Failed -> {
                    ocrBusy = false; ocrTarget = null
                    Log.i(TAG, "ocr: screenshot failed code=${res.code}")
                    // No event-driven retry, even for transient platform errors.
                    overlay?.showCaptureError(res.humanMessage)
                }
                is ScreenCapture.Result.Ok -> {
                    ocr.scaleX = res.scaleX; ocr.scaleY = res.scaleY
                    ocr.originX = res.originX; ocr.originY = res.originY
                    if (rects.isNotEmpty() && !manual) {
                        // Re-measure inside the callback. The rects handed in were
                        // read before the 120ms overlay-hide wait and the shot
                        // itself; one scroll tick in between and we would crop the
                        // rows next to the ones in the picture. Fall back to the
                        // old rects only if the tree gives us nothing now.
                        val fresh = rootInActiveWindow?.let { collectFeishuBubbleRects(it, resources) }
                        ocrByRects(res.bitmap, if (fresh.isNullOrEmpty()) rects else fresh, treeTitle, pkg, version, isCurrent)
                    } else ocrWholeScreen(res.bitmap, treeTitle, pkg, manual, version, isCurrent)
                }
            }
        }
    }

    /** One OCR pass per bubble rectangle; each rect becomes exactly one message. */
    private fun ocrByRects(bmp: Bitmap, rects: List<BubbleRect>, title: String?, pkg: String, version: Long, isCurrent: () -> Boolean) {
        val sx = ocr.scaleX; val sy = ocr.scaleY
        // Screen -> bitmap: drop the window origin first. A window shot does not
        // start at (0,0) in split screen or when it excludes the status bar.
        val ox = ocr.originX; val oy = ocr.originY
        val out = arrayOfNulls<Msg>(rects.size)
        var remaining = rects.size
        rects.forEachIndexed { i, br ->
            val region = Rect(
                ((br.rect.left - ox) * sx).toInt(), ((br.rect.top - oy) * sy).toInt(),
                ((br.rect.right - ox) * sx).toInt(), ((br.rect.bottom - oy) * sy).toInt())
            ocr.recognize(bmp, region) { lines ->
                val text = cleanBubbleText(lines.joinToString(" ") { it.text })
                if (text.isNotEmpty()) out[i] = Msg(br.side, text)
                remaining--
                if (remaining == 0) {
                    runCatching { bmp.recycle() }
                    if (!isCurrent()) { rejectChangedCapture(manual = false, version = version); return@recognize }
                    finishOcrSnapshot(ChatSnapshot(title, out.filterNotNull()), pkg, manual = false)
                }
            }
        }
    }

    /** Whole screen minus the top bar and the input area, grouped by line gaps. */
    private fun ocrWholeScreen(bmp: Bitmap, treeTitle: String?, pkg: String, manual: Boolean, version: Long, isCurrent: () -> Boolean) {
        val region = Rect(0, (bmp.height * TOP_CROP).toInt(), bmp.width, (bmp.height * BOTTOM_CROP).toInt())
        ocr.recognize(bmp, region) { lines ->
            runCatching { bmp.recycle() }
            if (!isCurrent()) { rejectChangedCapture(manual, version); return@recognize }
            val msgs = groupOcrLines(lines)
            val title = treeTitle?.takeIf { it.isNotBlank() }
                ?: lines.firstOrNull()?.text?.trim()?.take(24)
            finishOcrSnapshot(ChatSnapshot(title, msgs, note = OCR_NOTE, speakersKnown = false), pkg, manual)
        }
    }

    /**
     * OCR lines → "bubbles": a gap larger than 1.2x the previous line's height
     * starts a new one. Side is unknowable from a flat screen read, so every
     * group is filed as the other person (and [OCR_NOTE] says so on the panel).
     */
    private fun groupOcrLines(lines: List<OcrLine>): List<Msg> {
        val usable = lines
            .filter { it.text.isNotBlank() && !PURE_TIME.matches(it.text.trim()) }
            .sortedBy { it.bounds.top }
        val out = ArrayList<Msg>()
        val buf = StringBuilder()
        var prev: OcrLine? = null
        for (l in usable) {
            val p = prev
            if (p != null) {
                val gap = l.bounds.top - p.bounds.bottom
                val lineHeight = maxOf(p.bounds.height(), 1)
                if (gap > lineHeight * 1.2f) {
                    if (buf.isNotEmpty()) { out.add(Msg("other", buf.toString())); buf.setLength(0) }
                }
            }
            if (buf.isNotEmpty()) buf.append(' ')
            buf.append(l.text.trim())
            prev = l
        }
        if (buf.isNotEmpty()) out.add(Msg("other", buf.toString()))
        return out
    }

    /** Strip the read receipt and the timestamp Feishu glues onto a bubble. */
    private fun cleanBubbleText(raw: String): String {
        var t = raw.trim()
        var changed = true
        while (changed && t.isNotEmpty()) {
            changed = false
            for (tail in arrayOf("已读", "未读")) {
                if (t.endsWith(tail)) { t = t.removeSuffix(tail).trim(); changed = true }
            }
            TAIL_TIME.find(t)?.let { t = t.substring(0, it.range.first).trim(); changed = true }
        }
        return t
    }

    /** Shared tail of both OCR paths: dedupe, then analyze or park the bubble. */
    private fun finishOcrSnapshot(snapshot: ChatSnapshot, pkg: String, manual: Boolean) {
        ocrBusy = false; ocrTarget = null
        // Counts only — OCR'd chat text never goes to logcat.
        Log.i(TAG, "ocr[$pkg] msgs=${snapshot.messages.size} manual=$manual")
        if (snapshot.messages.isEmpty()) {
            if (manual) overlay?.showCaptureError("这一屏没认出消息文字。请让聊天正文显示在屏幕中间、收起键盘后重试，或复制客户原文到翻译工具。")
            return
        }
        if (!prefs.isAllowed(snapshot.title)) {
            if (manual) overlay?.showCaptureError("当前会话不在允许分析的名单中，请检查设置。") else overlay?.hide()
            return
        }

        prepareReplyConversation(pkg, snapshot)
        if (pkg.isNotEmpty() && pkg != activePkg) { activePkg = pkg; lastSignature = "" }
        // Preserve an explicit OCR result across empty-node events for this screen.
        // This signature is only a display/cache guard; it never triggers a shot.
        val tree = captureRoot()?.takeIf { it.packageName?.toString() == pkg }
            ?.let { adapters[pkg]?.extract(it, resources) }
        lastOcrSignature = tree?.let { ocrSignature(pkg, stabilizeTitle(pkg, it).title, it.bubbleRects) } ?: ""
        currentSnapshot = snapshot
        val sig = snapshot.signature()
        // Manual taps always re-run; the automatic path dedupes like the tree path.
        if (!manual && sig == lastSignature) {
            if (overlay?.isShowing() != true) overlay?.showIdle(snapshot.title)
            return
        }
        // Same rule as the tree path: past this point the conversation is either
        // new or being force-refreshed, so drop whatever was shown before.
        overlay?.resetForNewConversation()
        overlay?.setConversation(snapshot)
        lastSignature = sig

        val auto = prefs.ocrAutoAnalyze && prefs.autoAnalyze && snapshot.latestFrom == "other"
        if (manual || auto) {
            pendingSnapshot = snapshot
            main.removeCallbacks(debounce)
            runAnalysis()
        } else {
            overlay?.setNote(snapshot.note)
            overlay?.showIdle(snapshot.title)
        }
    }

    /** Fill the chat input box with the chosen reply (never sends). */
    private fun fillInput(text: String) {
        if (AssistantSession.hidden) return
        val target = FillRequest(FillTarget(activePkg ?: foregroundPkg ?: "", currentSnapshot?.title),
            collection.origin.takeIf { collection.inUse }, analysisVersion)
        submit {
            // The overlay drops input focus before invoking us. Give Android time
            // to restore the real chat; every write below rechecks its identity.
            Thread.sleep(180)
            // Fast path: SET_TEXT works when the box already has input focus and no
            // IME composing session is active.
            var ok = trySetText(text, target)
            if (!ok) {
                // Otherwise focus the box (pops the keyboard) and retry SET_TEXT;
                // if the IME composing region still swallows it (WeChat), PASTE from
                // the clipboard. The box is cleared before PASTE so a SET_TEXT that
                // silently took (but failed verification) never gets doubled.
                // Never clicks send.
                val edit = chatRoot(target)?.let { findEditable(it) }
                if (edit != null) {
                    edit.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    Thread.sleep(300)
                    ok = trySetText(text, target)
                    if (!ok) {
                        val focused = chatRoot(target)?.let { findEditable(it) }
                        if (focused != null) {
                            copyToClipboard(text)
                            setTextRaw(focused, "")
                            val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                            Thread.sleep(150)
                            val after = readInput(target)
                            ok = after == text
                            Log.i(TAG, "fill: paste=$pasted readback=${after?.length ?: -1}")
                        }
                    }
                }
            }
            main.post {
                if (target.version != analysisVersion) return@post
                if (ok) overlay?.toast("已填入，确认后自己发送")
                else { copyToClipboard(text); overlay?.toast("未能确认当前聊天输入框，已复制，请手动粘贴") }
            }
        }
    }

    /** Set text on the chat input box, verifying it actually took. */
    private fun trySetText(text: String, target: FillRequest): Boolean {
        val edit = chatRoot(target)?.let { findEditable(it) } ?: return false
        if (!setTextRaw(edit, text)) return false
        // SET_TEXT can report success without filling an unfocused box; verify.
        // Read back through refresh() — the node cache can still hold the old
        // (empty) text right after the action, which made Feishu look like a
        // failure and triggered a second PASTE on top.
        Thread.sleep(150)
        val after = readInput(target)
        Log.i(TAG, "fill: setText readback=${after?.length ?: -1} want=${text.length}")
        return after == text
    }

    private fun setTextRaw(edit: AccessibilityNodeInfo, text: String): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Current text of the input box, fetched fresh (bypassing the node cache). */
    private fun readInput(target: FillRequest): String? {
        val edit = chatRoot(target)?.let { findEditable(it) } ?: return null
        runCatching { edit.refresh() }
        return edit.text?.toString()
    }

    private data class FillRequest(val identity: FillTarget, val collectionOrigin: CollectionOrigin?, val version: Long)

    private fun chatRoot(target: FillRequest): AccessibilityNodeInfo? {
        if (AssistantSession.hidden || target.version != analysisVersion) return null
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString()
        if (!target.identity.matches(pkg, null, packageName, checkTitle = false)) return null
        target.collectionOrigin?.let { origin ->
            // Copied email text has no verified mail-composer adapter. Keep its output copy-only.
            if (pkg in setOf("com.google.android.gm", "com.microsoft.office.outlook") || origin.title.isNullOrBlank()) return null
            if (!origin.matches(currentCollectionOrigin())) return null
        }
        val adapter = adapters[pkg]
        if (adapter != null) {
            val chat = adapter.extract(root, resources) ?: return null
            if (!target.identity.matches(pkg, chat.title, packageName, checkTitle = true)) return null
        }
        return root
    }

    private fun findEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.addLast(root)
        var guard = 0
        while (stack.isNotEmpty() && guard < 5000) {
            guard++
            val node = stack.removeLast()
            if (node.isEditable) return node
            for (i in node.childCount - 1 downTo 0) node.getChild(i)?.let { stack.addLast(it) }
        }
        return null
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("jev_reply", text))
    }

    override fun onInterrupt() {}

    /**
     * Stand down without being destroyed: another instance took over. Everything
     * this instance owns is released so two overlays never coexist.
     */
    private fun passivate() {
        if (!active) return
        active = false
        isConnected = false
        Log.i(TAG, "accessibility service passivated (a newer connection took over)")
        tearDown()
    }

    /**
     * A passivated duplicate can outlive the instance it made way for: both
     * services enabled, then the active one switched off. Nothing would rebuild
     * the overlay until the system reconnects a service, so the survivor takes
     * ownership back on the next event it receives.
     */
    private fun reclaimIfOrphaned() {
        if (!this::prefs.isInitialized) return
        if (ServiceOwnership.activeToken() != null) return
        ServiceOwnership.claim(this) { passivate() }
        if (!ServiceOwnership.isOwner(this)) return
        Log.i(TAG, "previous owner is gone; reclaiming the overlay")
        onServiceConnected()
    }

    /** Release every UI callback, pending result and worker this instance owns. */
    private fun tearDown() {
        runCatching { AssistantSession.removeListener(sessionListener) }
        main.removeCallbacks(restoreSessionOverlay)
        // Tear the overlay down and cut its callback so a stale button tap can
        // never call back into this dead instance.
        overlay?.onManualAnalyze = null
        overlay?.onReplyLanguageSelected = null
        overlay?.onTranslatedFill = null
        overlay?.onAnalyzePasted = null
        overlay?.onSaveContact = null
        overlay?.onOcrCapture = null
        overlay?.onCollectionOrigin = null
        overlay?.onCollectionEditing = null
        overlay?.onCollectionFinished = null
        overlay?.onCollectionEnded = null
        collection.clear()
        analysisVersion++; ocrVersion++; main.removeCallbacks(debounce)
        runCatching { screenCapture.cancel() }
        runCatching { overlay?.destroy() }
        overlay = null
        runCatching { worker.shutdownNow() }
    }

    override fun onDestroy() {
        isConnected = false
        active = false
        ServiceOwnership.release(this)
        tearDown()
        // With no accessibility service left there is nothing to keep alive, so
        // stop the foreground notification too: "无障碍关掉" must mean Jev is not
        // running at all when checking whether Jev affects another app.
        runCatching { KeepAliveService.stop(this) }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "JEVASSIST"
        @Volatile var isConnected = false
            private set

        /** Whole-screen OCR keeps the middle: no action bar, no input area. */
        private const val TOP_CROP = 0.12f
        private const val BOTTOM_CROP = 0.84f

        /** Said on the panel whenever a snapshot came from flat-screen OCR. */
        private const val OCR_NOTE = "OCR 未分边，把全部消息当作对方所说"

        private val PURE_TIME = Regex("""\d{1,2}[:：]\d{2}""")
        private val TAIL_TIME = Regex("""\d{1,2}[:：]\d{2}$""")

        /** Transient placeholder titles apps show while a chat page is still
         *  connecting/loading — see [isTransientTitle]. Matched as a substring,
         *  case-insensitive, after trimming a trailing ellipsis. */
        private val TRANSIENT_TITLE_WORDS = listOf(
            "连接中", "正在连接", "未连接", "Connecting",
            "加载中", "Loading", "同步中", "Syncing"
        )
    }
}
