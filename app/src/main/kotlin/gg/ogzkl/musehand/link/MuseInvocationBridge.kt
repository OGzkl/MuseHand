package gg.ogzkl.musehand.link

import gg.ogzkl.musehand.Evaluation
import gg.ogzkl.musehand.core.command.PhoneDispatcher
import gg.ogzkl.musehand.core.link.InvocationAudit
import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.muse.MusePairingRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Keep the invocation and its delivery acknowledgement scoped to the same pairing. */
internal class MuseInvocationBridge(
    private val record: MusePairingRecord,
    private val evaluation: Evaluation,
    private val dispatcher: PhoneDispatcher,
) {
    private val scope get() = record.nodeId + "/" + record.preferredVmId

    val audit: InvocationAudit = { command, params ->
        val evalDone = evaluation.invocation(command, params)
        val opId = (params["operation_id"] as? JsonPrimitive)?.content
        val invocationScope = scope
        val delivery: (Boolean) -> Unit = { sent ->
            if (!sent && opId != null) dispatcher.markReplyLost(invocationScope, opId)
        }
        if (evalDone is gg.ogzkl.musehand.core.link.InvocationContext) evalDone.beforeReply(delivery)
        else { reply, sent ->
            delivery(sent)
            evalDone?.invoke(reply, sent)
        }
    }

    suspend fun invoke(command: String, params: JsonObject): JsonObject =
        if (evaluation.testGuard?.invoke(command, params) == false)
            LinkResult.error("read-only benchmark: unsupported action")
        else dispatcher.handlePaired(scope, command, evaluation.experimentParams(command, params))
}
