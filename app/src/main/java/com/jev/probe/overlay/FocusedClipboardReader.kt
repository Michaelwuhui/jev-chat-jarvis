package com.jev.probe.overlay

import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver

/** One read per explicit tap, after our visible overlay actually has window focus. No listener/polling. */
internal class FocusedClipboardReader(
    private val ctx: Context,
    private val setFocusable: (Boolean) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var pending: ((Result<String>) -> Unit)? = null
    private var view: View? = null
    private var observer: ViewTreeObserver? = null
    private var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    private var generation = 0L
    val busy get() = pending != null
    private val timeout = Runnable { finish(Result.failure(IllegalStateException("没有取得读取焦点，请再点一次收集"))) }

    fun read(target: View, callback: (Result<String>) -> Unit) {
        if (busy) return
        pending = callback; view = target
        val token = ++generation
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) main.post { readIfFocused(token) }
        }
        observer = target.viewTreeObserver; focusListener = listener
        observer?.addOnWindowFocusChangeListener(listener)
        setFocusable(true)
        target.isFocusableInTouchMode = true
        target.requestFocus()
        main.postDelayed(timeout, 1800)
        main.post { readIfFocused(token) }
    }

    private fun readIfFocused(token: Long) {
        if (!busy || token != generation || view?.hasWindowFocus() != true) return
        val result = runCatching {
            val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: throw IllegalStateException("未读到剪贴板，请先复制文字，再点击收集")
            require(clip.itemCount == 1) { "剪贴板包含多个项目，请改为复制一段纯文字" }
            // Do not dereference clipboard URIs, load attachments, or turn an intent into text.
            val text = clip.getItemAt(0).text?.toString()
            require(!text.isNullOrBlank()) { "剪贴板不是文字，请复制聊天或邮件正文" }
            text
        }
        finish(result)
    }

    private fun finish(result: Result<String>) {
        val callback = pending ?: return
        release()
        callback(result)
    }

    fun cancel() { if (busy) release() }

    private fun release() {
        generation++; pending = null
        main.removeCallbacks(timeout)
        focusListener?.let { if (observer?.isAlive == true) observer?.removeOnWindowFocusChangeListener(it) }
        focusListener = null; observer = null
        view?.clearFocus(); view = null
        setFocusable(false)
    }
}
