// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import gg.ogzkl.musehand.core.muse.MuseControlFraming
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Coordinates one `link.invoke` from receipt through reply transmission (#02, #04, #06, #07):
 * 1. Temporary `operation_id` is generated BEFORE audit & execution so both hold the exact same ID,
 *    with [InvocationContext.idGenerated] distinguishing generated vs explicit IDs.
 * 2. Minimal [InvocationContext] is ALWAYS built even when [audit] is null or throws.
 * 3. Every invocation (including `command == null`, `device.guide`, and cancellations) is tracked
 *    in [InvocationLedger] and settles strictly once with separated execution & reply states.
 */
internal object InvocationRunner {
    private val localIds = AtomicLong(0L)

    fun withOperationId(command: String?, params: JsonObject, invocationScope: String, invokeId: String): JsonObject =
        withOperationIdFlagged(command, params, invocationScope, invokeId).first

    fun withOperationIdFlagged(
        command: String?,
        params: JsonObject,
        invocationScope: String,
        invokeId: String,
    ): Pair<JsonObject, Boolean> {
        if (command == null || command !in GadgetTools.mutations || "operation_id" in params) {
            return params to false
        }
        // Deduplicate retransmissions inside this connection only; IDs may restart on reconnect.
        val key = UUID.nameUUIDFromBytes((invocationScope + invokeId).toByteArray())
        return JsonObject(params + ("operation_id" to JsonPrimitive("link-$key"))) to true
    }

    fun recordTrimIfNeeded(ctx: InvocationContext?, invokeId: String, raw: JsonObject, fitted: JsonObject) {
        if (ctx == null) return
        val addressedRaw = JsonObject(raw + mapOf("method" to JsonPrimitive("link.result"), "id" to JsonPrimitive(invokeId)))
        runCatching { ctx.rawBytes = MuseControlFraming.encode(addressedRaw).size }
        val payload = fitted["payload"] as? JsonObject
        val err = (fitted["error"] as? JsonPrimitive)?.content
        val reason = when {
            payload != null && "image_omitted" in payload -> (payload["image_omitted"] as? JsonPrimitive)?.content ?: "image_omitted"
            payload != null && "hints_omitted" in payload -> {
                val c = (payload["hints_omitted"] as? JsonPrimitive)?.content
                if (c.isNullOrBlank() || c == "true") "hints_omitted" else c
            }
            err == "result exceeded the 256 KiB control budget" -> "exceeded_256kb_budget"
            else -> null
        }
        if (reason != null) {
            ctx.trimmed = true
            ctx.trimReason = reason
        }
    }

    fun launch(
        invokes: CoroutineScope,
        invocations: InvocationTracker,
        invokeId: String,
        command: String?,
        params: JsonObject,
        invocationScope: String,
        connectionGeneration: Long,
        guide: String,
        audit: InvocationAudit?,
        onInvoke: suspend (String, JsonObject) -> JsonObject,
        sendResult: suspend (String, JsonObject, ((JsonObject, Boolean) -> Unit)?) -> Unit,
        ledger: InvocationLedger? = null,
        onContextCreated: ((InvocationContext, String, JsonObject) -> Unit)? = null,
        onSettled: ((InvocationContext, JsonObject, Boolean) -> Unit)? = null,
    ) {
        val (request, idGenerated) = withOperationIdFlagged(command, params, invocationScope, invokeId)
        val cmdName = command.orEmpty()
        val opId = (request["operation_id"] as? JsonPrimitive)?.content
        val auditReceipt = runCatching { audit?.invoke(cmdName, request) }.getOrNull()
        val ctx = if (auditReceipt is InvocationContext) {
            auditReceipt
        } else {
            InvocationContext(id = localIds.incrementAndGet(), batch = 0L).also { created ->
                if (auditReceipt != null) {
                    created.attachAudit { _, res, sent -> auditReceipt.invoke(res, sent) }
                }
            }
        }
        ctx.invokeId = invokeId
        ctx.command = cmdName
        ctx.operationId = opId
        ctx.idGenerated = idGenerated
        ctx.connectionGeneration = connectionGeneration

        ledger?.onQueued(connectionGeneration, invokeId, cmdName, opId)
        ctx.addSafetyHook { context, result, sent ->
            ledger?.onSettled(connectionGeneration, invokeId, sent, context.executionState)
            onSettled?.invoke(context, result, sent)
        }
        runCatching { onContextCreated?.invoke(ctx, cmdName, request) }

        if (command == null) {
            invokes.launch {
                try {
                    val err = LinkResult.error("command must be a string")
                    ctx.executionState = "not_executed"
                    ledger?.onExecuted(connectionGeneration, invokeId, "not_executed")
                    sendResult(invokeId, err, ctx)
                    finishIfPending(ctx, invokeId, err, "not_executed")
                } finally {
                    finishIfPending(ctx, invokeId, LinkResult.error("invocation interrupted"), "not_executed")
                }
            }
            return
        }
        if (command == "device.guide") {
            invokes.launch {
                try {
                    ledger?.onExecuting(connectionGeneration, invokeId)
                    val ok = LinkResult.ok(buildJsonObject {
                        put("format", JsonPrimitive("markdown"))
                        put("guide", JsonPrimitive(guide))
                    })
                    ctx.executionState = "delivered"
                    ledger?.onExecuted(connectionGeneration, invokeId, "delivered")
                    sendResult(invokeId, ok, ctx)
                    finishIfPending(ctx, invokeId, ok, "not_executed")
                } finally {
                    finishIfPending(ctx, invokeId, LinkResult.error("invocation interrupted"), "not_executed")
                }
            }
            return
        }

        // Start UNDISPATCHED so queued commands preserve wire arrival order before the next frame is read.
        invokes.launch(start = CoroutineStart.UNDISPATCHED) {
            invocations.begin()
            try {
                val result = try {
                    ledger?.onExecuting(connectionGeneration, invokeId)
                    withInvocation(ctx) { onInvoke(command, request) }
                } catch (e: CancellationException) {
                    val state = if (ctx.attempted) "attempted_unknown" else "not_executed"
                    ctx.executionState = state
                    val err = LinkResult.error("invocation cancelled ($state)")
                    finishIfPending(ctx, invokeId, err, state)
                    throw e
                } catch (e: Exception) {
                    if (ctx.attempted) ctx.executionState = "attempted_unknown"
                    LinkResult.error(e.message ?: "command failed")
                }
                val execState = deriveExecState(ctx, result)
                ctx.executionState = execState
                ledger?.onExecuted(connectionGeneration, invokeId, execState)
                try {
                    sendResult(invokeId, result, ctx)
                } catch (e: CancellationException) {
                    val state = if (ctx.attempted) "attempted_unknown" else "not_executed"
                    ctx.executionState = state
                    finishIfPending(ctx, invokeId, result, state)
                    throw e
                }
            } finally {
                val fallbackState = if (ctx.attempted) "attempted_unknown" else "not_executed"
                finishIfPending(ctx, invokeId, LinkResult.error("invocation interrupted"), fallbackState)
                invocations.end()
            }
        }
    }

    private fun deriveExecState(ctx: InvocationContext, result: JsonObject): String {
        val payload = result["payload"] as? JsonObject
        val delivery = (payload?.get("delivery") as? JsonPrimitive)?.content
        val outcome = (payload?.get("outcome") as? JsonPrimitive)?.content
        return when {
            delivery == "verified" || outcome == "verified" -> "verified"
            delivery == "delivered" -> "delivered"
            delivery == "unknown" -> "attempted_unknown"
            delivery == "not_sent" -> "not_executed"
            result["ok"] == JsonPrimitive(true) -> "delivered"
            ctx.attempted -> "attempted_unknown"
            else -> "not_executed"
        }
    }

    private fun finishIfPending(
        ctx: InvocationContext,
        invokeId: String,
        result: JsonObject,
        state: String,
    ) {
        if (ctx.isFinished) return
        val fitted = LinkResult.fitted(invokeId, result)
        recordTrimIfNeeded(ctx, invokeId, result, fitted)
        ctx.finishOnce(fitted, sent = false, state = state)
    }
}
