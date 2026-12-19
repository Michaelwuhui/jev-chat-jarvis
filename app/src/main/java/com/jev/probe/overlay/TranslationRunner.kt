package com.jev.probe.overlay

import android.os.Handler
import android.os.Looper
import com.jev.probe.core.Prefs
import com.jev.probe.core.TranslationSource
import com.jev.probe.core.TranslationResult
import com.jev.probe.jev.Lang
import com.jev.probe.jev.ReplyClient
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Separate from judgment/ranking so a slow translation never holds up their UI. */
internal class TranslationRunner(private val prefs: Prefs) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(2)
    private var closed = false

    fun translate(items: List<TranslationSource>, target: Lang, done: (Result<Map<Int, TranslationResult>>) -> Unit) {
        if (closed) return
        try {
            worker.execute {
                val result = runCatching { ReplyClient(prefs).translate(items, target) }
                main.post { if (!closed) done(result) }
            }
        } catch (_: RejectedExecutionException) { }
    }

    fun close() { closed = true; worker.shutdownNow() }
}
