package gg.neighbor.musedive.core.link

import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.asContextElement

/** Carries local correlation only. No identifiers are added to the wire. */
class InvocationContext(val id: Long, val batch: Long, val reply: (JsonObject, Boolean) -> Unit) :
    (JsonObject, Boolean) -> Unit {
    var job = 0L
    var turn = 0L
    override fun invoke(result: JsonObject, sent: Boolean) = reply(result, sent)
    companion object { val current = ThreadLocal<InvocationContext?>() }
}

internal suspend fun withInvocation(receipt:Any?, block:suspend ()->JsonObject):JsonObject =
    if (receipt is InvocationContext) kotlinx.coroutines.withContext(InvocationContext.current.asContextElement(receipt)) {
        block()
    } else block()

typealias InvocationAudit = (String, JsonObject) -> ((JsonObject, Boolean) -> Unit)?
