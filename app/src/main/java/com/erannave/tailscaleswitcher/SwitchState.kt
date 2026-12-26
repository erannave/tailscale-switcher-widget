package com.erannave.tailscaleswitcher

import android.os.SystemClock

object SwitchState {
    const val TIMEOUT_MS = 8_000L

    enum class Phase {
        IDLE,
        NAVIGATING,
        RETURNING_HOME,
    }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    @Volatile
    var targetSlot: Int = 1
        private set

    @Volatile
    var targetMatchText: String = ""
        private set

    @Volatile
    var deadlineElapsedMs: Long = 0L
        private set

    @Volatile
    var lastActionElapsedMs: Long = 0L

    @Volatile
    var hasClickedAccount: Boolean = false

    fun start(slot: Int, matchText: String) {
        targetSlot = if (slot == 2) 2 else 1
        targetMatchText = matchText.trim()
        deadlineElapsedMs = SystemClock.elapsedRealtime() + TIMEOUT_MS
        lastActionElapsedMs = 0L
        hasClickedAccount = false
        phase = Phase.NAVIGATING
    }

    fun markReturningHome() {
        hasClickedAccount = true
        phase = Phase.RETURNING_HOME
    }

    fun clear() {
        phase = Phase.IDLE
        targetMatchText = ""
        deadlineElapsedMs = 0L
        lastActionElapsedMs = 0L
        hasClickedAccount = false
    }

    fun isActive(): Boolean = phase != Phase.IDLE

    fun isExpired(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        isActive() && nowElapsedMs >= deadlineElapsedMs
}
