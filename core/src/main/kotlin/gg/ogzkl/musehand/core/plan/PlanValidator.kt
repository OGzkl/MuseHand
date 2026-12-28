// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.plan.PilotPlan.Step

/**
 * Single source of truth for plan constraints shared by both [PlanText] (`ADVPILOT 1`) and [StructuredPlan] (JSON).
 * Runs before step 0 executes so malformed or unsafe trailing steps are rejected up front.
 */
internal object PlanValidator {
    const val MAX_ALTERNATIVES = 4
    const val MAX_LABEL_LENGTH = 40
    const val MAX_ID_LENGTH = 80
    const val MAX_TYPED_LENGTH = 200
    val WAIT_SECONDS = 0.2..5.0

    fun hasControlChars(text: String): Boolean = text.any { it.code < 0x20 || it.code == 0x7F }

    fun validSelector(label: String, allowId: Boolean): Boolean {
        if (label.isEmpty() || hasControlChars(label)) return false
        return if (allowId && label.startsWith("id:")) PlanChars.length(label) in 4..MAX_ID_LENGTH
        else PlanChars.length(label) in 1..MAX_LABEL_LENGTH
    }

    fun validTypedText(text: String): Boolean =
        text.isNotEmpty() && PlanChars.length(text) <= MAX_TYPED_LENGTH && !hasControlChars(text)

    fun validate(plan: PilotPlan) {
        if (plan.steps.isEmpty()) throw IllegalArgumentException("empty plan")
        if (plan.steps.size > PilotPlan.MAX_STEPS) throw IllegalArgumentException("too many steps (max ${PilotPlan.MAX_STEPS})")
        plan.steps.forEachIndexed { idx, step ->
            val pos = idx + 1
            when (step) {
                Step.Home, Step.Back, Step.Enter, is Step.OpenPage, is Step.Scroll -> Unit
                is Step.Open -> validateLabels(step.names, allowId = false, pos)
                is Step.OpenUri -> if (!step.route.accepts(step.uri)) throw IllegalArgumentException("step $pos: route not allowed")
                is Step.Tap -> validateLabels(step.labels, allowId = true, pos)
                is Step.OptTap -> validateLabels(step.labels, allowId = true, pos)
                is Step.See -> validateLabels(step.labels, allowId = true, pos)
                is Step.ExpectGone -> validateLabels(step.labels, allowId = true, pos)
                is Step.ScrollUntil -> validateLabels(step.labels, allowId = true, pos)
                is Step.WaitUntil -> validateLabels(step.labels, allowId = true, pos)
                is Step.Ensure -> {
                    if ('|' in step.control || '|' in step.goal ||
                        !validSelector(step.control, allowId = false) || !validSelector(step.goal, allowId = false) ||
                        step.control.equals(step.goal, ignoreCase = true)
                    ) {
                        throw IllegalArgumentException("step $pos: invalid ensure arguments")
                    }
                }
                is Step.Wait -> {
                    if (!step.seconds.isFinite() || step.seconds !in WAIT_SECONDS) {
                        throw IllegalArgumentException("step $pos: wait seconds out of range (${WAIT_SECONDS.start}..${WAIT_SECONDS.endInclusive})")
                    }
                }
                is Step.Type -> if (!validTypedText(step.text)) throw IllegalArgumentException("step $pos: text not typeable")
                is Step.Fill -> {
                    validateLabels(step.labels, allowId = true, pos)
                    if (!validTypedText(step.text)) throw IllegalArgumentException("step $pos: text not typeable")
                }
            }
        }
    }

    private fun validateLabels(labels: List<String>, allowId: Boolean, stepNumber: Int) {
        if (labels.isEmpty()) throw IllegalArgumentException("step $stepNumber: missing label")
        if (labels.size > MAX_ALTERNATIVES) throw IllegalArgumentException("step $stepNumber: too many alternatives (max $MAX_ALTERNATIVES)")
        if (!labels.all { validSelector(it, allowId) }) throw IllegalArgumentException("step $stepNumber: invalid selector length or characters")
    }
}
