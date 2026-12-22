package com.vinicius741.webnovelarchiver.notification

import android.os.SystemClock

/**
 * Paces a progress notification: every post wakes the system's notification service, and generation
 * and downloads report far more often than anyone reads. A change of the urgent key (another
 * chapter, waiting, paused, finished) posts at once; plain progress waits its turn.
 */
internal class NotificationThrottle(
    private val intervalMs: Long = INTERVAL_MS,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private var postedKey: Any? = null
    private var postedAt: Long? = null

    /** How long a post for [urgentKey] must still wait; 0 means post it now. */
    fun waitMs(urgentKey: Any): Long {
        val last = postedAt ?: return 0L
        if (urgentKey != postedKey) return 0L
        return (last + intervalMs - now()).coerceIn(0L, intervalMs)
    }

    fun posted(urgentKey: Any) {
        postedKey = urgentKey
        postedAt = now()
    }

    /** Forgets the last post, so the next one goes out at once. */
    fun reset() {
        postedKey = null
        postedAt = null
    }

    private companion object {
        const val INTERVAL_MS = 3_000L
    }
}
