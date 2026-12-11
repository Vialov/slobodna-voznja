package com.vyalov.slobodnavoznja

import java.time.Instant

internal class ScheduleRequestQueue<K> {
    private data class Selection<K>(
        val remaining: MutableSet<K>,
        val startsAt: Instant,
        val forced: Boolean,
        var started: Boolean = false
    )

    private var selection: Selection<K>? = null
    private var lastSelectionStart = Instant.EPOCH
    var inFlight: K? = null
        private set

    fun select(keys: List<K>, now: Instant, immediate: Boolean, forced: Boolean) {
        val earliest = now.plusSeconds(if (immediate || forced) 0 else 2)
        selection = Selection(keys.toMutableSet(), maxOf(earliest, lastSelectionStart.plusSeconds(30)), forced)
    }

    fun clearSelection() {
        selection = null
    }

    fun nextAt(
        now: Instant,
        blockedUntil: Instant,
        warmup: List<K>,
        isFresh: (K) -> Boolean
    ): Instant? {
        if (inFlight != null) return null
        val active = selection?.takeIf { selectedKey(it, isFresh) != null }
        val ready = when {
            active != null -> active.startsAt
            warmup.isNotEmpty() -> now
            else -> return null
        }
        return maxOf(ready, blockedUntil)
    }

    fun start(
        now: Instant,
        blockedUntil: Instant,
        warmup: List<K>,
        isFresh: (K) -> Boolean
    ): K? {
        val next = nextAt(now, blockedUntil, warmup, isFresh) ?: return null
        if (next > now) return null
        val active = selection?.takeIf { it.startsAt <= now }
        val selected = active?.let { selectedKey(it, isFresh) }
        if (selected != null && !active.started) {
            active.started = true
            lastSelectionStart = now
        }
        return (selected ?: warmup.firstOrNull()).also { inFlight = it }
    }

    fun finish(limited: Boolean) {
        if (!limited) inFlight?.let { selection?.remaining?.remove(it) }
        inFlight = null
    }

    private fun selectedKey(selection: Selection<K>, isFresh: (K) -> Boolean): K? =
        selection.remaining.firstOrNull { selection.forced || !isFresh(it) }
}
