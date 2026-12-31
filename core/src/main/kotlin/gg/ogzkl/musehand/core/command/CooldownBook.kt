// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

/**
 * Bounded per-key cooldown book with separate in-flight staging and atomic commit/release.
 * Ensures dropped, trimmed, or stale advice replies never consume cooldown capacity while
 * preventing concurrent duplicate offers.
 */
internal class CooldownBook(
    private val cooldownMs: Long = 12_000L,
    private val inFlightTtlMs: Long = 15_000L,
    private val maxEntries: Int = 64,
) {
    private val committed = LinkedHashMap<String, Long>()
    private val inFlight = mutableMapOf<String, Long>()

    @Synchronized fun prune(now: Long) {
        committed.entries.removeIf { (_, at) -> now - at !in 0L until cooldownMs }
        inFlight.entries.removeIf { (_, at) -> now - at !in 0L until inFlightTtlMs }
    }

    @Synchronized fun isCoolingDown(key: String, now: Long): Boolean {
        prune(now)
        val committedAt = committed[key]
        if (committedAt != null && now - committedAt in 0L until cooldownMs) return true
        val pendingAt = inFlight[key]
        return pendingAt != null && now - pendingAt in 0L until inFlightTtlMs
    }

    @Synchronized fun commit(key: String, now: Long) {
        inFlight.remove(key)
        committed.remove(key)
        committed[key] = now
        while (committed.size > maxEntries) {
            committed.remove(committed.keys.first())
        }
    }

    @Synchronized fun releaseInFlight(key: String, stagedAt: Long) {
        if (inFlight[key] == stagedAt) inFlight.remove(key)
    }

    @Synchronized fun stage(key: String, now: Long, onCommit: (((Boolean) -> Unit) -> Unit)?) {
        if (onCommit == null) {
            commit(key, now)
        } else {
            inFlight[key] = now
            onCommit { delivered ->
                if (delivered) commit(key, now) else releaseInFlight(key, now)
            }
        }
    }

    @Synchronized fun removeMatching(predicate: (String) -> Boolean): Boolean {
        val a = committed.keys.removeAll(predicate)
        val b = inFlight.keys.removeAll(predicate)
        return a || b
    }

    @Synchronized fun copyFrom(other: CooldownBook) {
        committed.clear(); committed.putAll(other.committed)
        inFlight.clear(); inFlight.putAll(other.inFlight)
    }

    @Synchronized fun clear() {
        committed.clear()
        inFlight.clear()
    }
}
