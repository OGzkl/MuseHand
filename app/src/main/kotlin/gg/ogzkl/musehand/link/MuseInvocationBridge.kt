package gg.ogzkl.musehand.link

import gg.ogzkl.musehand.Evaluation
import gg.ogzkl.musehand.core.command.PhoneDispatcher
import gg.ogzkl.musehand.core.link.InvocationAudit
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.link.LinkResult
import gg.ogzkl.musehand.core.muse.MusePairingRecord
import gg.ogzkl.musehand.cue.WorkNotifier
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Keeps every remote invocation and its mandatory safety receipt scoped to the same pairing (#01, #06).
 *
 * Guarantees:
 * - Safety hooks (`markReplyLost`, `requireResync`, `workNotifier.onReplySettled`) are ALWAYS registered
 *   on a freshly created [InvocationContext], completely independent of [Evaluation] state or errors.
 * - Remote calls that do not match the active local session or connection generation are tagged
 *   `isolated = true` and never borrow the active task's identity.
 */
internal class MuseInvocationBridge(
    private val record: MusePairingRecord,
    private val evaluation: Evaluation,
    private val dispatcher: PhoneDispatcher,
    private val journal: gg.ogzkl.musehand.cue.TaskJournal? = null,
    private val workNotifier: WorkNotifier? = null,
    private val connectionGeneration: () -> Long = { 0L },
) {
    private val scope get() = record.nodeId + "/" + record.preferredVmId
    private companion object { val localSeq = AtomicLong(0L) }

    val audit: InvocationAudit = { command, params ->
        val invocationScope = scope
        val opId = (params["operation_id"] as? JsonPrimitive)?.content
        val connGen = connectionGeneration()
        val ctx = InvocationContext(id = localSeq.incrementAndGet(), batch = 0L).apply {
            this.command = command
            this.operationId = opId
            this.pairingScope = invocationScope
            this.connectionGeneration = connGen
            val current = journal?.activeIdentity(invocationScope, connGen)
            if (current != null) {
                this.taskId = current.taskId
                this.turnId = current.turnId
                this.isolated = false
            } else {
                this.taskId = 0L
                this.turnId = 0L
                this.isolated = true
            }
        }
        // Mandatory once-only safety channel: completely decoupled from evaluation logging (#06).
        ctx.addSafetyHook { context, _, sent ->
            val id = context.operationId ?: opId
            if (!sent && id != null) {
                dispatcher.markReplyLost(invocationScope, id)
                if (context.attempted || context.terminalState == "attempted_unknown" ||
                    context.executionState == "attempted_unknown"
                ) {
                    dispatcher.requireResync()
                }
            }
            workNotifier?.onReplySettled(
                context = context,
                replyQueued = sent,
                attemptedUnknown = context.terminalState == "attempted_unknown" ||
                    context.executionState == "attempted_unknown",
            )
        }
        // Optional read-only audit observer: failure or disabled logging never affects safety hooks.
        runCatching { evaluation.attachInvocation(ctx, command, params) }
        ctx
    }

    private suspend fun traced(block: suspend () -> JsonObject): JsonObject {
        if (android.os.Build.VERSION.SDK_INT < 29 || !android.os.Trace.isEnabled()) return block()
        val cookie = InvocationContext.current.get()?.id?.toInt() ?: 0
        android.os.Trace.beginAsyncSection("MuseHand.dispatch", cookie)
        return try { block() } finally { android.os.Trace.endAsyncSection("MuseHand.dispatch", cookie) }
    }

    suspend fun invoke(command: String, params: JsonObject): JsonObject =
        if (evaluation.testGuard?.invoke(command, params) == false)
            LinkResult.error("read-only benchmark: unsupported action")
        else traced { dispatcher.handlePaired(scope, command, evaluation.experimentParams(command, params)) }.also { response ->
            if (command == "phone.read_list" && response["ok"] == JsonPrimitive(true)) {
                InvocationContext.current.get()?.let { journal?.collection(it) }
            }
        }
}