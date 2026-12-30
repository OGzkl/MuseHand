package gg.ogzkl.musehand.core.link

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.asContextElement

/** Carries local correlation only. No identifiers are added to the wire. */
class InvocationContext(val id: Long, val batch: Long, val reply: (JsonObject, Boolean) -> Unit) :
    (JsonObject, Boolean) -> Unit {
    var sendMs = -1L
    var sendQueueMs = -1L
    var replyBytes = -1
    var job = 0L
    var turn = 0L
    var operationId: String? = null
    var connectionGeneration: Long = 0L
    @Volatile var attempted = false
    @Volatile var terminalState = ""
    private val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    private var delivery: ((Boolean) -> Unit)? = null
    fun beforeReply(hook: (Boolean) -> Unit) = apply { delivery = hook }
    fun finishOnce(result: JsonObject, sent: Boolean, state: String) {
        if (!finished.compareAndSet(false, true)) return
        terminalState = state
        delivery?.invoke(sent)
        reply(result, sent)
    }
    override fun invoke(result: JsonObject, sent: Boolean) {
        val state = when {
            sent -> "completed_queued"
            attempted -> "attempted_unknown"
            else -> "not_executed"
        }
        finishOnce(result, sent, state)
    }
    companion object { val current = ThreadLocal<InvocationContext?>() }
}

internal suspend fun withInvocation(receipt:Any?, block:suspend ()->JsonObject):JsonObject =
    if (receipt is InvocationContext) kotlinx.coroutines.withContext(InvocationContext.current.asContextElement(receipt)) {
        block()
    } else block()

typealias InvocationAudit = (String, JsonObject) -> ((JsonObject, Boolean) -> Unit)?
