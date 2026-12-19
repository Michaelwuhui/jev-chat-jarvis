package com.jev.probe.capture

import com.jev.probe.core.ChatSnapshot

/** A manual tap reads the current screen; an old OCR snapshot is never a refresh. */
internal enum class ManualCaptureRoute {
    CHAT_TEXT, SCREENSHOT, NOT_IN_CHAT, OCR_DISABLED;

    companion object {
        fun select(hasAdapter: Boolean, freshSnapshot: ChatSnapshot?, ocrFallback: Boolean): ManualCaptureRoute = when {
            !hasAdapter -> SCREENSHOT
            freshSnapshot == null -> NOT_IN_CHAT
            freshSnapshot.messages.isNotEmpty() -> CHAT_TEXT
            ocrFallback -> SCREENSHOT
            else -> OCR_DISABLED
        }
    }
}

/** Bind an asynchronous screenshot/OCR result to the screen the user requested. */
internal data class CaptureTarget(val packageName: String, val windowId: Int, val title: String?) {
    fun matches(current: CaptureTarget?): Boolean =
        packageName.isNotBlank() && windowId >= 0 && current != null &&
            packageName == current.packageName && windowId == current.windowId &&
            (title == null || title == current.title)
}
