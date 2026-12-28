package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.serialization.json.JsonObject

internal fun parseDevicePlan(raw: String): PilotPlan =
    if (StructuredPlan.looksJson(raw)) StructuredPlan.parse(raw)
    else PlanText.parse(raw).also(PlanValidator::validate)

/** Fail closed for benchmarks, including all alternatives and expanded inline guards. */
object ReadOnlyPlan {
    fun allowed(params: JsonObject, allowedLabels: Set<String>? = null): Boolean {
        if (params.keys.any { it !in setOf("plan", "operation_id", "format", "receipt") }) return false
        val text = Params(params).planText()?.takeIf { it.length <= 4096 } ?: return false
        val steps = try { parseDevicePlan(text).steps } catch (_: Exception) { return false }
        fun permitted(labels: List<String>) = labels.isNotEmpty() && labels.all {
            !it.startsWith("id:") && (allowedLabels == null || it in allowedLabels)
        }
        return steps.size in 1..4 && steps.last() is Step.See && steps.all {
            when (it) {
                is Step.See -> permitted(it.labels)
                is Step.WaitUntil -> permitted(it.labels)
                is Step.Wait -> it.seconds <= 1.0
                else -> false
            }
        }
    }
}
