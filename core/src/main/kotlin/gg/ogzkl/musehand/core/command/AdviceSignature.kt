package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.serialization.json.*

/** Process-local equality keys. Field lengths keep separators inside user text unambiguous. */
object AdviceSignature {
    private val salt = java.util.UUID.randomUUID().toString()
    private fun digest(parts: List<String>): String {
        val value = salt + parts.joinToString("") { it.length.toString() + ":" + it }
        return java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }
    }
    fun arguments(plan: PilotPlan): String? {
        val inputs = plan.steps.flatMap { step ->
            when (step) {
                is Step.Fill -> listOf("fill", step.labels.size.toString()) + step.labels + step.text
                is Step.Type -> listOf("type", step.text)
                is Step.Tap -> listOf("tap", step.labels.size.toString()) + step.labels
                is Step.See -> listOf("see", step.labels.size.toString()) + step.labels
                Step.Enter -> listOf("enter")
                else -> emptyList()
            }
        }
        return inputs.takeIf { it.isNotEmpty() }?.let(::digest)
    }

    fun plan(encoded: String): String? = runCatching { arguments(parseDevicePlan(encoded)) }.getOrNull()
    fun typed(text: String, label: String?, enter: Boolean? = null): String =
        if (enter == null) digest(listOf("fill", "1", label.orEmpty(), text))
        else digest(listOf("fill", "1", label.orEmpty(), text, if (enter) "enter:1" else "enter:0"))
    fun list(params: JsonObject): String = digest(listOf("package", "container", "direction", "max_items",
        "max_scrolls", "timeout_ms", "stop_text", "item_key", "resume_after").map { params[it]?.toString().orEmpty() })
}
