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
    private val journal: gg.ogzkl.musehand.cue.TaskJournal? = null,
) {
    private val scope get() = record.nodeId + "/" + record.preferredVmId

    val audit: InvocationAudit = { command, params ->
        val evalDone = evaluation.invocation(command, params)
        val opId = (params["operation_id"] as? JsonPrimitive)?.content
        val invocationScope = scope
        val ctx = evalDone as? gg.ogzkl.musehand.core.link.InvocationContext
        val delivery: (Boolean) -> Unit = { sent ->
            val id = ctx?.operationId ?: opId
            if (!sent && id != null) {
                dispatcher.markReplyLost(invocationScope, id)
                if (ctx == null || ctx.attempted || ctx.terminalState == "attempted_unknown") {
                    dispatcher.requireResync()
                }
            }
        }
        if (ctx != null) ctx.beforeReply(delivery)
        else { reply, sent ->
            delivery(sent)
            evalDone?.invoke(reply, sent)
        }
    }

    suspend fun invoke(command: String, params: JsonObject): JsonObject =
        if (evaluation.testGuard?.invoke(command, params) == false)
            LinkResult.error("read-only benchmark: unsupported action")
        else dispatcher.handlePaired(scope, command, evaluation.experimentParams(command, params)).also { response ->
            if (command == "phone.read_list" && response["ok"] == JsonPrimitive(true)) {
                val body = response["payload"] as? JsonObject ?: return@also
                val cards = body["cards"] as? kotlinx.serialization.json.JsonArray
                val keys = cards?.mapNotNull { ((it as? JsonObject)?.get("item_key") as? JsonPrimitive)?.content }.orEmpty()
                val source = params["package"].toString() + "/" + body["container"].toString()
                val uncertain = body["uncertain"] != JsonPrimitive(0) || body["coverage_uncertain"] == JsonPrimitive(true) ||
                    body["partial"] == JsonPrimitive(true)
                journal?.collection(source, keys, uncertain)
            }
        }
}
