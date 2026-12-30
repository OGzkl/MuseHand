// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.link

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Coordinates one `link.invoke` from receipt through reply transmission so that:
 * 1. Temporary `operation_id` is generated BEFORE audit & execution so both hold the exact same ID.
 * 2. Every received invocation (including cancellation during queue, execution or send) produces
 *    exactly one terminal receipt with a clear state (`not_executed` / `attempted_unknown` /
 *    `completed_queued`), and active invocation counts always return to zero.
 */
internal object InvocationRunner {
    fun withOperationId(command: String?, params: JsonObject, invocationScope: String, invokeId: String): JsonObject {
        if (command == null || command !in GadgetTools.mutations || "operation_id" in params) return params
        // Deduplicate retransmissions inside this connection only; IDs may restart on reconnect.
        val key = UUID.nameUUIDFromBytes((invocationScope + invokeId).toByteArray())
        return JsonObject(params + ("operation_id" to JsonPrimitive("link-$key")))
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
    ) {
        val request = withOperationId(command, params, invocationScope, invokeId)
        val receipt = runCatching { audit?.invoke(command.orEmpty(), request) }.getOrNull()
        val ctx = receipt as? InvocationContext
        ctx?.operationId = (request["operation_id"] as? JsonPrimitive)?.content
        ctx?.connectionGeneration = connectionGeneration

        if (command == null) {
            invokes.launch {
                val err = LinkResult.error("command must be a string")
                sendResult(invokeId, err, receipt)
                finishIfPending(receipt, invokeId, err, "not_executed")
            }
            return
        }
        if (command == "device.guide") {
            invokes.launch {
                val ok = LinkResult.ok(buildJsonObject {
                    put("format", JsonPrimitive("markdown"))
                    put("guide", JsonPrimitive(guide))
                })
                sendResult(invokeId, ok, receipt)
                finishIfPending(receipt, invokeId, ok, "not_executed")
            }
            return
        }

        // Start UNDISPATCHED so queued commands preserve wire arrival order before the next frame is read.
        invokes.launch(start = CoroutineStart.UNDISPATCHED) {
            invocations.begin()
            var enteredInvoke = false
            try {
                val result = try {
                    enteredInvoke = true
                    withInvocation(receipt) { onInvoke(command, request) }
                } catch (e: CancellationException) {
                    val state = if (ctx?.attempted == true) "attempted_unknown" else "not_executed"
                    val err = LinkResult.error("invocation cancelled ($state)")
                    finishIfPending(receipt, invokeId, err, state)
                    throw e
                } catch (e: Exception) {
                    LinkResult.error(e.message ?: "command failed")
                }
                try {
                    sendResult(invokeId, result, receipt)
                } catch (e: CancellationException) {
                    val state = if (ctx?.attempted == true || enteredInvoke) "attempted_unknown" else "not_executed"
                    finishIfPending(receipt, invokeId, result, state)
                    throw e
                }
            } finally {
                val fallbackState = if (ctx?.attempted == true) "attempted_unknown" else "not_executed"
                finishIfPending(receipt, invokeId, LinkResult.error("invocation interrupted"), fallbackState)
                invocations.end()
            }
        }
    }

    private fun finishIfPending(
        receipt: ((JsonObject, Boolean) -> Unit)?,
        invokeId: String,
        result: JsonObject,
        state: String,
    ) {
        if (receipt == null) return
        val fitted = LinkResult.fitted(invokeId, result)
        if (receipt is InvocationContext) {
            receipt.finishOnce(fitted, sent = false, state = state)
        }
    }
}
