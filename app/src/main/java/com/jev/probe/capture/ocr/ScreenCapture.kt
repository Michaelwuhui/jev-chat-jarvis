package com.jev.probe.capture.ocr

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import com.jev.probe.R
import com.jev.probe.capture.CaptureTarget
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One screenshot, taken through the accessibility service (no MediaProjection,
 * no root, no cast permission dialog). Requires `android:canTakeScreenshot="true"`
 * in the service config — and that flag only takes effect after the user turns
 * the accessibility service OFF and ON again.
 *
 * Contract: [capture] is called on the main thread and answers on the main
 * thread, exactly once, with either a software [Result.Ok] bitmap or a
 * [Result.Failed] carrying a sentence the overlay can show as-is.
 *
 * The shipped reader has screenshot capability disabled. Its shared resource
 * policy rejects calls before hiding the overlay or touching a platform API.
 * The retained driver remains testable with an explicit injected capability;
 * a future enabled host would still require a verified non-WeChat window.
 *
 * Resource ownership:
 * - The result arrives as a [android.hardware.HardwareBuffer]. It must be copied
 *   into an ARGB_8888 bitmap and closed immediately; leaking buffers starves the
 *   system compositor after a handful of shots.
 * - Only one request per instance can run; cancellation removes scheduled work,
 *   restores the overlay and makes late callbacks release their buffers.
 * - Manual taps are throttled (>= 1s, increasing after failures).
 * - Our own floating overlay is part of the display and would be baked into the
 *   picture, so the caller hands us hide/restore callbacks.
 */
class ScreenCapture internal constructor(
    private val service: AccessibilityService,
    private val hideOverlay: () -> Unit = {},
    private val restoreOverlay: () -> Unit = {},
    private val captureEnabled: Boolean = isEnabled(service)
) {

    sealed class Result {
        /**
         * [scaleX]/[scaleY] = bitmap size / captured area size, and
         * [originX]/[originY] = where that area starts on screen.
         *
         * A window shot (API 34+) is NOT the whole display: in split screen, or
         * whenever the window excludes the status bar, the picture is both
         * smaller than the display and offset from its origin. So node rects map
         * as `bitmapX = (screenX - originX) * scaleX`, and OCR boxes map back the
         * other way. For the whole-display fallback the origin is (0,0) and the
         * size is the display's, which is the old behaviour.
         */
        data class Ok(
            val bitmap: Bitmap,
            val scaleX: Float,
            val scaleY: Float,
            val originX: Int = 0,
            val originY: Int = 0
        ) : Result()
        data class Failed(val code: Int, val humanMessage: String) : Result()
    }

    private val main = Handler(Looper.getMainLooper())
    private var pending: Request? = null

    /** Take one screenshot. [onResult] runs on the main thread, exactly once. */
    internal fun capture(target: CaptureTarget, isCurrent: () -> Boolean, onResult: (Result) -> Unit) {
        if (!captureEnabled) {
            onResult(Result.Failed(CODE_SCREENSHOT_DISABLED, TEXT_ONLY_MESSAGE)); return
        }
        if (!isPackageAllowed(target.packageName)) {
            onResult(Result.Failed(CODE_WECHAT_DISABLED, WECHAT_PROTECTION_MESSAGE)); return
        }
        if (target.packageName.isBlank() || target.windowId < 0) {
            onResult(Result.Failed(5, humanMessage(5))); return
        }
        if (pending != null) {
            onResult(Result.Failed(CODE_BUSY, "正在处理上一次截屏，请稍候")); return
        }
        val now = SystemClock.elapsedRealtime()
        val need = requiredInterval()
        if (now - lastAttemptAt < need) {
            onResult(Result.Failed(CODE_THROTTLED, "截屏太频繁"))
            return
        }
        lastAttemptAt = now
        val request = Request(target, isCurrent, onResult)
        pending = request
        runCatching { hideOverlay() }
        main.postDelayed(request.start, HIDE_SETTLE_MS)
    }

    /** Called when the assistant is hidden, disabled or its service is destroyed. */
    fun cancel() { pending?.finish(Result.Failed(CODE_TARGET_CHANGED, "本次截屏已取消")) }

    private inner class Request(
        val target: CaptureTarget,
        val isCurrent: () -> Boolean,
        val onResult: (Result) -> Unit
    ) {
        val done = AtomicBoolean(false)
        val timeout = Runnable { finish(Result.Failed(CODE_TIMEOUT, humanMessage(CODE_TIMEOUT))) }
        val start = Runnable {
            if (!done.get()) {
                if (runCatching { isCurrent() }.getOrDefault(false)) shoot(this)
                else finish(Result.Failed(CODE_TARGET_CHANGED, "界面已变化，请回到要识别的聊天后重试"))
            }
        }

        fun finish(r: Result) {
            if (done.compareAndSet(false, true)) {
                main.removeCallbacks(start)
                main.removeCallbacks(timeout)
                pending = null
                runCatching { restoreOverlay() }
                if (r is Result.Ok) failStreak = 0
                else if (r is Result.Failed && r.code != CODE_TARGET_CHANGED) {
                    failStreak = (failStreak + 1).coerceAtMost(MAX_STREAK)
                }
                onResult(r)
            } else if (r is Result.Ok) {
                r.bitmap.recycle()
            }
        }
    }

    private fun shoot(request: Request) {
        val exec = service.mainExecutor
        val windowBounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                service.windows.firstOrNull { it.id == request.target.windowId }?.let { window ->
                    Rect().also { window.getBoundsInScreen(it) }
                }
            }.getOrNull()?.takeIf { it.width() > 0 && it.height() > 0 }
        } else null
        val cb = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                if (request.done.get()) { runCatching { result.hardwareBuffer.close() }; return }
                if (!runCatching { request.isCurrent() }.getOrDefault(false)) {
                    runCatching { result.hardwareBuffer.close() }
                    request.finish(Result.Failed(CODE_TARGET_CHANGED, "界面已变化，本次截屏已丢弃"))
                    return
                }
                request.finish(toBitmap(result, windowBounds))
            }
            override fun onFailure(errorCode: Int) {
                request.finish(Result.Failed(errorCode, humanMessage(errorCode)))
            }
        }
        // Register first: synchronous failures must also remove the watchdog.
        main.postDelayed(request.timeout, TIMEOUT_MS)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Use the verified target, never the newly active assistant window.
                service.takeScreenshotOfWindow(request.target.windowId, exec, cb)
            } else {
                service.takeScreenshot(Display.DEFAULT_DISPLAY, exec, cb)
            }
        } catch (e: Throwable) {
            // A refusal must not trigger a second whole-display request.
            request.finish(Result.Failed(CODE_INTERNAL, "截屏失败，已停止：${e.javaClass.simpleName}"))
        }
    }

    /**
     * HardwareBuffer -> software bitmap. The buffer is closed no matter what.
     *
     * [window] is the area the shot covers, in screen coordinates, or null for a
     * whole-display shot (then the display metrics are the frame, as before).
     */
    private fun toBitmap(result: AccessibilityService.ScreenshotResult, window: Rect?): Result {
        val buffer = result.hardwareBuffer
        var hw: Bitmap? = null
        return try {
            hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
            val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
            if (bmp == null) {
                Result.Failed(CODE_INTERNAL, "截屏失败：拿到的画面读不出来")
            } else {
                val dm = service.resources.displayMetrics
                val w = window?.width() ?: dm.widthPixels
                val h = window?.height() ?: dm.heightPixels
                val sx = if (w > 0) bmp.width / w.toFloat() else 1f
                val sy = if (h > 0) bmp.height / h.toFloat() else 1f
                Result.Ok(bmp, sx, sy, window?.left ?: 0, window?.top ?: 0)
            }
        } catch (e: Throwable) {
            Result.Failed(CODE_INTERNAL, "截屏失败：${e.javaClass.simpleName}")
        } finally {
            runCatching { hw?.recycle() }
            runCatching { buffer.close() }
        }
    }

    companion object {
        /** Our own throttle, not a platform code. */
        const val CODE_THROTTLED = -1
        /** Our own watchdog: the platform callback never arrived. */
        const val CODE_TIMEOUT = -2
        private const val CODE_TARGET_CHANGED = -3
        const val CODE_WECHAT_DISABLED = -4
        const val CODE_BUSY = -5
        const val CODE_SCREENSHOT_DISABLED = -6
        private const val CODE_INTERNAL = 1

        const val WECHAT_PROTECTION_MESSAGE = "为减少对微信系统截屏的影响，Jev 已停用微信内的截屏识别。请复制消息后使用“收集会话”或“翻译工具”。可读取的聊天文字仍可正常分析。"

        const val TEXT_ONLY_MESSAGE = "Jev 已停用截屏识别，保留无障碍文字读取与填入。读不到正文时，请复制原文使用“收集会话”或“翻译工具”，无障碍可保持开启。"

        fun isEnabled(context: Context): Boolean =
            context.resources.getBoolean(R.bool.accessibility_screenshot_enabled)

        fun isPackageAllowed(packageName: String): Boolean = packageName != "com.tencent.mm"

        private const val MIN_INTERVAL_MS = 1000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val MAX_STREAK = 6
        private const val HIDE_SETTLE_MS = 120L

        /** How long we wait for the screenshot callback before giving up. */
        private const val TIMEOUT_MS = 3000L

        // Global across instances on purpose: the system limit is per service,
        // and the service may build a new ScreenCapture per call site.
        @Volatile private var lastAttemptAt = -MIN_INTERVAL_MS
        @Volatile private var failStreak = 0

        /** 1s normally; 1s, 2s, 4s ... capped at 30s while failures repeat. */
        private fun requiredInterval(): Long {
            if (failStreak <= 0) return MIN_INTERVAL_MS
            val shifted = MIN_INTERVAL_MS shl (failStreak - 1).coerceAtMost(MAX_STREAK)
            return shifted.coerceAtMost(MAX_BACKOFF_MS)
        }

        /** Platform error codes, in words a user can act on. */
        fun humanMessage(code: Int): String = when (code) {
            CODE_THROTTLED -> "截屏太频繁"
            CODE_TIMEOUT -> "截屏超时，已停止；可复制原文使用翻译或收集会话"
            1 -> "截屏失败：内部错误（系统拒绝，可能是该无障碍服务不被允许截屏）"
            2 -> "截屏访问被系统拒绝，已停止；请复制原文使用翻译或收集会话"
            3 -> "截屏失败：间隔太短，等一秒再试"
            4 -> "截屏失败：没有有效的显示"
            5 -> "截屏失败：当前窗口已失效，请回到目标会话后再操作"
            6 -> "当前窗口禁止截屏，已停止；请复制原文使用翻译或收集会话"
            else -> "截屏失败（码 ${code}）"
        }
    }
}
