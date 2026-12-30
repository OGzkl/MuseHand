package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import gg.ogzkl.musehand.core.plan.RunReport
import kotlinx.serialization.json.*

internal object PlanVerification {
    fun canResume(phone: PhoneActions, previous: Operations.Entry?, plan: PilotPlan, offset: Int): Boolean {
        val rest = plan.steps.drop(offset)
        if (previous == null || previous.window < 0 || previous.pkg == null ||
            phone.windowId() != previous.window || phone.activePackage() != previous.pkg ||
            rest.lastOrNull() !is Step.See ||
            rest.any { it !is Step.See &&
                it !is Step.Wait })
            return false
        return true
    }

    suspend fun finish(results: ActionResults, start: Long, plan: PilotPlan, report: RunReport, checks: gg.ogzkl.musehand.core.plan.PlanChecks): JsonObject {
        val verified = report.outcome.wire == "verified"
        val fields = buildMap<String, JsonElement> {
            put("outcome", JsonPrimitive(report.outcome.wire))
            put("reason", JsonPrimitive(report.reason.wire))
            put("failed_step", report.failedStep?.let { JsonPrimitive(it) } ?: JsonNull)
            put("total_steps", JsonPrimitive(plan.steps.size))
            put("executed_steps", JsonPrimitive(report.steps.count { it.reason == RunReport.Reason.OK && !it.skipped }))
            val skippedCount = report.steps.count { it.reason == RunReport.Reason.OK && it.skipped }
            if (skippedCount > 0) put("skipped_steps", JsonPrimitive(skippedCount))
            put("completed_steps", JsonPrimitive(report.failedStep ?: plan.steps.size))
            if (report.reason==RunReport.Reason.LABEL_NOT_FOUND) put("reobserve",buildJsonObject {
                put("command",JsonPrimitive("phone.screen"))
                put("read_only",JsonPrimitive(true))
                put("repeat_completed_steps",JsonPrimitive(false))
                put("check_overlay",JsonPrimitive(true))
            })
            if (verified) put("plan_verified", JsonPrimitive(true))
            else put("next", JsonPrimitive(when (report.reason) {
                RunReport.Reason.CANCELLED, RunReport.Reason.POLICY -> "wait_for_owner"
                RunReport.Reason.LABEL_AMBIGUOUS -> "observe_and_disambiguate"
                else -> "verify_only_do_not_resubmit"
            }))
        }
        val lastVerifiedStep = verified && when (plan.steps.lastOrNull()) {
            Step.Home, is Step.Open, is Step.OpenPage, is Step.OpenUri, is Step.See, is Step.Fill,
            is Step.ExpectGone, is Step.WaitUntil, is Step.ScrollUntil, is Step.Ensure -> true
            else -> false
        }
        val labels = if (verified && plan.steps.firstOrNull() is Step.Open &&
            plan.steps.drop(1).all { it is Step.See && it.labels.size == 1 } &&
            results.response.string("format") == null)
            plan.steps.drop(1).map { (it as Step.See).labels.single() } else emptyList()
        val proof = if (labels.size >= 2) checks.proof(labels) else null
        val passiveMiss = report.reason == RunReport.Reason.NOT_SEEN && checks.treeState != null
        val retryRead = if (passiveMiss) checks.stableRead else null
        val response = results.finish(start, null, fields, verified = verified,
            error = report.failureText(plan.steps.size), skipSettle = lastVerifiedStep, proof = proof ?: retryRead, checks = labels)
        if (verified) return response
        val body = response["payload"] as? JsonObject ?: return response
        val independent = if (passiveMiss) checks.independent(plan) else null
        val recovery = buildJsonObject {
            put("repeat_input", false)
            if (report.reason == RunReport.Reason.NOT_SEEN) {
                checks.treeState?.let { put("tree_state",it) }
                independent?.let { put("independent_checks",it) }
                checks.kind?.let { put("last_page_type",it) }
                if (checks.candidates.isNotEmpty()) put("possible_labels",JsonArray(checks.candidates.map(::JsonPrimitive)))
                put("evidence_only", true)
                val rest = plan.steps.drop(report.failedStep ?: plan.steps.size)
                if ((report.failedStep ?: 0) > 0 && rest.lastOrNull() is Step.See &&
                    rest.all { it is Step.See || it is Step.Wait }) put("resume_scope", "same_window_exact_read_only_tail")
            }
            put("action", when {
                report.reason in setOf(RunReport.Reason.POLICY, RunReport.Reason.CANCELLED) -> "wait_for_owner"
                independent != null -> "report_visible_and_unknown_without_replay"
                passiveMiss && checks.treeState in setOf("empty_tree","sparse_tree") -> "wait_for_change_or_ask_owner"
                body["settled"] == JsonPrimitive(true) && "observation_id" in body && body["truncated"] != JsonPrimitive(true) -> "inspect_returned_screen"
                else -> "phone.screen"
            })
        }
        return JsonObject(response + ("payload" to JsonObject(body + ("recovery" to recovery))))
    }
}
