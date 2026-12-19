package com.jev.probe.capture

/**
 * Only one accessibility-service instance may drive the overlay at a time.
 *
 * A service can be reconnected while its old instance is still tearing down; each
 * instance would otherwise build its own floating window and run its own model
 * calls (two bubbles, double tokens). This registry makes the newest connection
 * the active one and asks the previous owner to stand down.
 *
 * Tokens are compared by identity, so tests can use plain objects.
 */
internal object ServiceOwnership {

    private var owner: Any? = null
    private var standDown: (() -> Unit)? = null

    /**
     * Make [token] the active instance. Returns true when it displaced another
     * instance — the caller can then tell the user that a switch happened. The
     * previous owner's [onStandDown] runs before this call returns.
     */
    fun claim(token: Any, onStandDown: () -> Unit): Boolean {
        val previous = synchronized(this) {
            val displaced = owner != null && owner !== token
            val callback = if (displaced) standDown else null
            owner = token
            standDown = onStandDown
            callback
        }
        if (previous != null) runCatching { previous() }
        return previous != null
    }

    fun release(token: Any) {
        synchronized(this) {
            if (owner === token) {
                owner = null
                standDown = null
            }
        }
    }

    fun isOwner(token: Any): Boolean = synchronized(this) { owner === token }

    fun activeToken(): Any? = synchronized(this) { owner }

    /** Test hook: forget whoever claimed last. */
    fun reset() {
        synchronized(this) {
            owner = null
            standDown = null
        }
    }
}
