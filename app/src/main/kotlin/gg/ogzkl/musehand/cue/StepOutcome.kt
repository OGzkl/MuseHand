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

/**
 * Business-target failure ledger (#12):
 * - Separates pre-input rejections (stale ref, focus, ambiguous) from executed-unknown failures.
 * - Resolves a prior failure ONLY when the same business target receives sufficient evidence.
 * - Never lets a subsequent ordinary action overwrite an earlier verified milestone.
 */
internal class StepOutcome {
    data class FailureRecord(
        val command: String,
        val target: String,
        val deliveryStage: String,
        val end: TaskEnd,
    )

    private val pending = mutableMapOf<String, FailureRecord>()
    private val verifiedTargets = mutableSetOf<String>()
    private val unmet = mutableSetOf<String>()
    private var progressed = false
    private var recovered = false

    val pendingCount get() = pending.size
    val unmetCount get() = unmet.size
    val hasVerifiedEvidence get() = verifiedTargets.isNotEmpty()

    fun reset() {
        pending.clear()
        verifiedTargets.clear()
        unmet.clear()
        progressed = false
        recovered = false
    }

    fun note(command: String, target: Int, step: gg.ogzkl.musehand.core.command.CommandTrace.Entry?) {
        val businessTarget = step?.optimization?.get("pending_write_id") ?: step?.optimization?.get("business_target") ?: "$command|$target"
        val deliveryStage = step?.optimization?.get("delivery_stage") ?: if (step?.ok == true) "succeeded" else "executed_unknown"
        if (step == null || !step.ok) {
            val end = TaskEnd.failure(step?.optimization?.get("failure_code") ?: step?.code.orEmpty())
            pending[businessTarget] = FailureRecord(command, businessTarget, deliveryStage, end)
            return
        }
        progressed = true
        val stepVerified = !step.unverified && (
            step.optimization["expect_matched"] == "true" ||
                step.optimization["already_satisfied"] == "true" ||
                (command == "phone.run" && step.goalVerified && step.optimization["plan_verified"] == "true") ||
                (command == "phone.type" && step.optimization["committed"] == "true" && step.optimization["fill_verified"] != "false" && step.optimization["query_readback"] != "false")
        )
        if (stepVerified) {
            verifiedTargets.add(businessTarget)
            unmet.remove(businessTarget)
        }
        if (step.optimization["expect_matched"] == "false" || step.optimization["partial"] == "true") {
            unmet.add(businessTarget)
        }

        // Resolve matching business target failure (or stale-ref pre_input_rejected of same command when retried with fresh ref).
        val direct = pending[businessTarget]
        val staleSameCommand = if (direct == null && (stepVerified || step.goalVerified || step.recovered || step.effect.isNotEmpty())) {
            pending.values.firstOrNull { rec ->
                rec.command == command && rec.deliveryStage == "pre_input_rejected" &&
                    (rec.target == businessTarget || rec.target == "$command|generic" || businessTarget == "$command|generic")
            }
        } else null
        val match = direct ?: staleSameCommand
        if (match != null && match.end == TaskEnd.FAILED && !step.unverified) {
            val sufficient = if (match.deliveryStage == "pre_input_rejected") {
                stepVerified || step.goalVerified || step.recovered || step.effect.isNotEmpty()
            } else {
                stepVerified || step.goalVerified || step.recovered
            }
            if (sufficient) {
                pending.remove(match.target)
                recovered = true
            }
        }
    }

    fun confirmWrite(token: String) {
        val failure = pending[token] ?: return
        if (failure.command != "phone.type" || failure.deliveryStage != "executed_unknown" || failure.end != TaskEnd.FAILED) return
        pending.remove(token)
        verifiedTargets.add(token)
        recovered = true
    }

    fun resolve(ok: Boolean) = when {
        pending.values.any { it.end == TaskEnd.BLOCKED } -> TaskEnd.BLOCKED
        pending.values.any { it.end == TaskEnd.TIMEOUT } -> TaskEnd.TIMEOUT
        pending.isNotEmpty() && progressed -> TaskEnd.PARTIAL
        pending.isNotEmpty() || !ok -> TaskEnd.FAILED
        unmet.isNotEmpty() -> TaskEnd.PARTIAL
        recovered -> TaskEnd.RECOVERED
        verifiedTargets.isEmpty() -> TaskEnd.UNVERIFIED
        else -> TaskEnd.DONE
    }
}
