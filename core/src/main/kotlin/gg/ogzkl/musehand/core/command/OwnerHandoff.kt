package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

const val OWNER_WAIT_MS = 30_000L

/** Keep the command slot while the owner acts. Never replay the interrupted input. */
internal suspend fun ownerHandoff(
    risk: HumanRequired, phone: PhoneActions, gate: CommandGate, owner: () -> OwnerPolicy,
    prompt: (suspend () -> Boolean)?, pause: (() -> Unit)?, clock: Clock,
): JsonObject {
    phone.diagnostics?.mark("handoff_source", risk.source)
    gate.isolate()
    val token = gate.generation
    if (prompt != null && risk.source != "owner_touch" && !owner().paused) {
        phone.controlLight(false, immediate = true)
        fun valid() = token == gate.generation && !owner().paused && phone.readiness().accessibility
        val outcome = withTimeoutOrNull(OWNER_WAIT_MS) {
            OwnerRecovery(phone,owner,clock,::valid).waitFor(risk,prompt)
        } ?: Recovery.STOP
        phone.diagnostics?.mark("owner_recovery",outcome.name)
        if (valid() && outcome == Recovery.DENIED) {
            return ActionResults.fail("owner declined permission", mapOf(
                "owner_declined" to JsonPrimitive(true), "repeat_input" to JsonPrimitive(false),
                "next" to JsonPrimitive("ask_owner_or_adjust_plan")))
        }
        if (valid() && (outcome == Recovery.AUTO || outcome == Recovery.MANUAL)) {
            return ActionResults.fail("owner interaction ended; call phone.screen now and replan without replaying input", mapOf(
                "outcome" to JsonPrimitive("unverified"),
                "automatic" to JsonPrimitive(outcome == Recovery.AUTO),
                "owner_handled" to JsonPrimitive(true), "require_replan" to JsonPrimitive(true),
                "repeat_input" to JsonPrimitive(false), "next" to JsonPrimitive("phone.screen")))
        }
    }
    if (token == gate.generation) pause?.invoke()
    return ActionResults.fail("human_required", mapOf("requires_human" to JsonPrimitive(true)))
}
