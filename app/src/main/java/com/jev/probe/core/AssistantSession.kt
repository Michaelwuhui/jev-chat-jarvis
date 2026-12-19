package com.jev.probe.core

import java.util.concurrent.CopyOnWriteArraySet

/** User dismissal lasts for this app process; it never changes the saved master switch. */
object AssistantSession {
    private val listeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    @Volatile var hidden: Boolean = false
        private set

    fun hide() = updateHidden(true)
    fun resume() = updateHidden(false)

    fun addListener(listener: (Boolean) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (Boolean) -> Unit) { listeners.remove(listener) }

    private fun updateHidden(value: Boolean) {
        if (hidden == value) return
        hidden = value
        listeners.forEach { it(value) }
    }
}
