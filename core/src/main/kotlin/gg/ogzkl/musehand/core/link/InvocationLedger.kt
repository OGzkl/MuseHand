// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

/**
 * Per-(connectionGeneration, invokeId) invocation lifecycle ledger (#02).
 *
 * Tracks every received `link.invoke` — including invalid `command == null` and `device.guide` —
 * across QUEUED -> EXECUTING -> AWAITING_REPLY -> settled (removed) so pending invocation
 * counts never drift or double-decrement.
 */
class InvocationLedger {
    enum class Phase { QUEUED, EXECUTING, AWAITING_REPLY }

    data class Entry(
        val connectionGeneration: Long,
        val invokeId: String,
        val command: String,
        val operationId: String? = null,
        var phase: Phase = Phase.QUEUED,
        var executionState: String = "not_executed",
        var replyQueued: Boolean? = null,
    )

    private val lock = Any()
    private val active = LinkedHashMap<Pair<Long, String>, Entry>()
    private var settledCount = 0L
    private var lostReplyCount = 0L

    fun onQueued(
        connectionGeneration: Long,
        invokeId: String,
        command: String,
        operationId: String? = null,
    ): Entry = synchronized(lock) {
        val key = connectionGeneration to invokeId
        val entry = Entry(connectionGeneration, invokeId, command, operationId, Phase.QUEUED)
        active[key] = entry
        entry
    }

    fun onExecuting(connectionGeneration: Long, invokeId: String) = synchronized(lock) {
        active[connectionGeneration to invokeId]?.phase = Phase.EXECUTING
    }

    fun onExecuted(connectionGeneration: Long, invokeId: String, executionState: String) = synchronized(lock) {
        active[connectionGeneration to invokeId]?.let {
            it.phase = Phase.AWAITING_REPLY
            it.executionState = executionState
        }
    }

    /** Idempotent settlement: returns true only the first time this call is settled. */
    fun onSettled(
        connectionGeneration: Long,
        invokeId: String,
        replyQueued: Boolean,
        executionState: String,
    ): Boolean = synchronized(lock) {
        val removed = active.remove(connectionGeneration to invokeId) ?: return@synchronized false
        removed.replyQueued = replyQueued
        removed.executionState = executionState
        settledCount++
        if (!replyQueued) lostReplyCount++
        true
    }

    fun pendingCount(connectionGeneration: Long? = null): Int = synchronized(lock) {
        if (connectionGeneration == null) active.size
        else active.values.count { it.connectionGeneration == connectionGeneration }
    }

    fun hasPending(connectionGeneration: Long? = null): Boolean = pendingCount(connectionGeneration) > 0

    fun snapshot(): List<Entry> = synchronized(lock) { active.values.map { it.copy() } }

    fun settledTotal(): Long = synchronized(lock) { settledCount }

    fun lostRepliesTotal(): Long = synchronized(lock) { lostReplyCount }

    fun clearGeneration(connectionGeneration: Long) = synchronized(lock) {
        val iter = active.entries.iterator()
        while (iter.hasNext()) {
            if (iter.next().key.first == connectionGeneration) iter.remove()
        }
    }
}
