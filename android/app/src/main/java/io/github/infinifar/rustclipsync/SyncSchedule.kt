package io.github.infinifar.rustclipsync

/** Admission only; protocol, sensitive policy and retries remain in core. */
internal object SyncSchedule {
    enum class Tick { NONE, FOREGROUND_PENDING, FOREGROUND_RECEIVE, BACKGROUND }

    fun tick(enabled: Boolean, running: Boolean, connected: Boolean, busy: Boolean,
             foreground: Boolean, focused: Boolean, receives: Boolean, pending: Boolean = false,
             paused: Boolean = false): Tick = when {
        !connected || busy || paused -> Tick.NONE
        !foreground -> if (enabled && running) Tick.BACKGROUND else Tick.NONE
        !focused -> Tick.NONE
        pending -> Tick.FOREGROUND_PENDING
        enabled && receives -> Tick.FOREGROUND_RECEIVE
        else -> Tick.NONE
    }

    fun canReconnect(optedIn: Boolean, hasCredentials: Boolean, paused: Boolean,
                     foreground: Boolean, focused: Boolean, running: Boolean, hasSession: Boolean,
                     waitForForeground: Boolean): Boolean {
        if (!optedIn || !hasCredentials || paused || waitForForeground) return false
        return if (foreground) focused else running && hasSession
    }

    fun keepServiceOnTaskRemoval(enabled: Boolean, active: Boolean) = enabled && active
}
