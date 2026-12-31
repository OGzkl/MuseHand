// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.asContextElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Minimal always-created local correlation context (#04, #06).
 *
 * Separates:
 * - execution state (`not_executed` / `delivered` / `verified` / `attempted_unknown`)
 * - reply queue state (`replyQueued`)
 * - mandatory once-only safety hooks ([addSafetyHook] / [beforeReply]) from optional
 *   exception-isolated audit observers ([attachAudit]).
 *
 * No identifiers are ever added to the wire.
 */
class InvocationContext(
    val id: Long = 0L,
    val batch: Long = 0L,
    val reply: ((JsonObject, Boolean) -> Unit)? = null,
) : (JsonObject, Boolean) -> Unit {
    var sendMs = -1L
    var sendQueueMs = -1L
    var replyBytes = -1
    var rawBytes = -1
    var trimmed = false
    var trimReason: String? = null
    // Internal, per-invocation collection proof. Never serialized in the tool response.
    @Volatile var collectionSlice: gg.ogzkl.musehand.core.muse.CollectionSlice? = null
    var invokeId = ""
    var command = ""
    var job = 0L
    var turn = 0L
    var taskId = 0L
    var turnId = 0L
    var pairingScope = ""
    var isolated = false
    var operationId: String? = null
    var idGenerated = false
    var connectionGeneration: Long = 0L
    @Volatile var attempted = false
    @Volatile var replyQueued = false
    @Volatile var executionState = "not_executed"
    @Volatile var terminalState = ""

    private val finished = AtomicBoolean(false)
    private val safetyHooks = CopyOnWriteArrayList<(InvocationContext, JsonObject, Boolean) -> Unit>()
    private val auditHooks = CopyOnWriteArrayList<(InvocationContext, JsonObject, Boolean) -> Unit>()

    init {
        if (reply != null) {
            auditHooks += { _, res, sent -> reply.invoke(res, sent) }
        }
    }

    /** Registers a mandatory safety hook that runs before audit hooks, strictly once. */
    fun addSafetyHook(hook: (InvocationContext, JsonObject, Boolean) -> Unit): InvocationContext = apply {
        safetyHooks += hook
    }

    /** Backwards-compatible alias for registering a mandatory delivery safety hook. */
    fun beforeReply(hook: (Boolean) -> Unit): InvocationContext = apply {
        safetyHooks += { _, _, sent -> hook(sent) }
    }

    /** Registers an optional read-only audit observer isolated from safety hooks. */
    fun attachAudit(hook: (InvocationContext, JsonObject, Boolean) -> Unit): InvocationContext = apply {
        auditHooks += hook
    }

    val isFinished: Boolean get() = finished.get()

    fun finishOnce(result: JsonObject, sent: Boolean, state: String) {
        if (!finished.compareAndSet(false, true)) return
        replyQueued = sent
        terminalState = state
        executionState = resolveExecutionState(result, state)
        for (hook in safetyHooks) {
            runCatching { hook(this, result, sent) }
        }
        for (hook in auditHooks) {
            runCatching { hook(this, result, sent) }
        }
    }

    override fun invoke(result: JsonObject, sent: Boolean) {
        val state = when {
            sent -> "completed_queued"
            attempted -> "attempted_unknown"
            else -> "not_executed"
        }
        finishOnce(result, sent, state)
    }

    private fun resolveExecutionState(result: JsonObject, state: String): String {
        if (executionState in setOf("verified", "delivered", "attempted_unknown")) {
            return executionState
        }
        if (state == "attempted_unknown") return "attempted_unknown"
        if (state == "not_executed" && !attempted) return "not_executed"
        val ok = result["ok"] == JsonPrimitive(true)
        val payload = result["payload"] as? JsonObject
        val delivery = (payload?.get("delivery") as? JsonPrimitive)?.content
        val outcome = (payload?.get("outcome") as? JsonPrimitive)?.content
        return when {
            delivery == "verified" || outcome == "verified" -> "verified"
            delivery == "delivered" -> "delivered"
            delivery == "unknown" -> "attempted_unknown"
            delivery == "not_sent" -> "not_executed"
            ok && attempted -> "delivered"
            ok -> "delivered"
            attempted -> "attempted_unknown"
            else -> "not_executed"
        }
    }

    companion object {
        val current = ThreadLocal<InvocationContext?>()
    }
}

internal suspend fun withInvocation(receipt: Any?, block: suspend () -> JsonObject): JsonObject =
    if (receipt is InvocationContext) kotlinx.coroutines.withContext(InvocationContext.current.asContextElement(receipt)) {
        block()
    } else block()

typealias InvocationAudit = (String, JsonObject) -> ((JsonObject, Boolean) -> Unit)?