// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps connection generation, task identity, turn identity and operation ledger orthogonal.
 * - Switching tasks clears volatile observation/focus/advice caches without erasing the write
 *   deduplication journal ([Operations]).
 * - Connection drops only force a read-only resync when uncertain/unconfirmed writes exist.
 */
internal class SessionIsolation {
    private val connGen = AtomicLong(0L)
    private val taskGen = AtomicLong(0L)
    private val turnGen = AtomicLong(0L)

    @Volatile var lastScope: String? = null
        private set
    @Volatile var lastTaskId: Long = 0L
        private set

    fun connectionGeneration(): Long = connGen.get()
    fun taskId(): Long = taskGen.get()
    fun turnId(): Long = turnGen.get()

    fun onConnection(generation: Long): Boolean {
        val prev = connGen.getAndSet(generation)
        return prev != 0L && prev != generation
    }

    fun onTask(taskId: Long): Boolean {
        val prev = taskGen.getAndSet(taskId)
        val changed = prev != taskId && taskId != 0L
        if (changed) lastTaskId = taskId
        return changed
    }

    fun onTurn(turnId: Long) {
        turnGen.set(turnId)
    }

    /** Returns true when scope changed since last command execution. */
    fun observeScope(scope: String, allowInitialPreview: Boolean = false): Boolean {
        // Initial binding may consume a validated prewarm. Only a previous scope can become stale.
        val changed = (lastScope != null || !allowInitialPreview) && lastScope != scope
        lastScope = scope
        return changed
    }
}
