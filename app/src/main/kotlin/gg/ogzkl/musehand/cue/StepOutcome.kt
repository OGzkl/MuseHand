package gg.ogzkl.musehand.cue

import gg.ogzkl.musehand.R

internal enum class TaskEnd(val message: Int) {
    WAITING_INPUT(R.string.wait_muse_input), UNVERIFIED(R.string.end_unverified),
    PARTIAL(R.string.end_partial), RECOVERED(R.string.end_recovered),
    DONE(R.string.end_done), FAILED(R.string.end_failed), STOP(R.string.end_stop),
    PAUSE(R.string.end_pause), LOST(R.string.end_lost), EXIT(R.string.end_exit),
    INTERRUPTED(R.string.end_interrupted), PAYMENT(R.string.end_payment), ACCESS(R.string.end_access),
    TIMEOUT(R.string.end_timeout), BLOCKED(R.string.end_blocked), HANDOFF(R.string.end_handoff);

    companion object {
        fun failure(code: String) = when {
            code.contains("timeout", true) || code.contains("timed out", true) -> TIMEOUT
            code.contains("blocked", true) || code.contains("excluded", true) -> BLOCKED
            else -> FAILED
        }
    }
}

/** A later, unrelated success cannot resolve a failed input. Target hashes stay in memory. */
internal class StepOutcome {
    private val pending = mutableMapOf<Pair<String, Int>, TaskEnd>()
    private var verified = false
    private val unmet = mutableSetOf<Pair<String, Int>>()
    private var progressed = false
    private var recovered = false

    val pendingCount get() = pending.size
    val unmetCount get() = unmet.size

    fun reset() {
        pending.clear()
        unmet.clear()
        verified = false
        progressed = false
        recovered = false
    }

    fun note(command: String, target: Int, step: gg.ogzkl.musehand.core.command.CommandTrace.Entry?) {
        val key = command to target
        if (step == null || !step.ok) {
            pending[key] = TaskEnd.failure(step?.optimization?.get("failure_code") ?: step?.code.orEmpty())
        } else {
            progressed = true
            verified = !step.unverified && (
                step.optimization["expect_matched"] == "true" ||
                    (command == "phone.run" && step.goalVerified && step.optimization["plan_verified"] == "true")
            )
            if (verified) unmet.remove(key)
            if (step.optimization["expect_matched"] == "false" || step.optimization["partial"] == "true") unmet.add(key)
            if ((step.goalVerified || step.recovered) && !step.unverified &&
                pending[key] == TaskEnd.FAILED) {
                pending.remove(key)
                recovered = true
            }
        }
    }

    fun resolve(ok: Boolean) = when {
        TaskEnd.BLOCKED in pending.values -> TaskEnd.BLOCKED
        TaskEnd.TIMEOUT in pending.values -> TaskEnd.TIMEOUT
        pending.isNotEmpty() && progressed -> TaskEnd.PARTIAL
        pending.isNotEmpty() || !ok -> TaskEnd.FAILED
        unmet.isNotEmpty() -> TaskEnd.PARTIAL
        recovered -> TaskEnd.RECOVERED
        !verified -> TaskEnd.UNVERIFIED
        else -> TaskEnd.DONE
    }
}
