// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.SearchRegion
import gg.ogzkl.musehand.core.plan.PilotPlan.Step

internal enum class EvidenceKind {
    NONE,
    FOREGROUND_PACKAGE,
    FIELD_READBACK,
    SEARCH_SUBMITTED,
    SEARCH_RESULT,
    VISUAL_STATE,
    ELEMENT_GONE,
    FORM_PERSISTED,
    EXTERNAL_TRANSITION,
}

internal enum class StepPhase {
    NAVIGATION,
    INPUT,
    SUBMIT,
    VERIFY,
    WAIT,
    GUARD,
}

internal enum class RiskTier {
    READ_ONLY,
    LOW_WRITE,
    COMMIT_ACTION,
    HIGH_RISK,
}

internal enum class FailureExit {
    STOP_PLAN,
    OBSERVE_AND_DISAMBIGUATE,
    VERIFY_ONLY_NO_RESUBMIT,
    SKIP_OPTIONAL,
}

/** Single-pass structural annotation attached to each original [Step] without mutating wire protocol (#10). */
internal data class StepConstraint(
    val index: Int,
    val dependsOn: Int? = null,
    val phase: StepPhase,
    val requiresSearchBinding: Boolean = false,
    val requiresIdentityCheck: Boolean = false,
    val expectedEvidence: EvidenceKind = EvidenceKind.NONE,
    val requiresExternalProof: Boolean = false,
    val riskTier: RiskTier = RiskTier.READ_ONLY,
    val reusableRead: Boolean = false,
    val failureExit: FailureExit = FailureExit.STOP_PLAN,
    val segmentId: Int = 0,
    val explicitWaitMs: Long? = null,
)

internal fun annotatePlan(plan: PilotPlan): List<StepConstraint> {
    val out = ArrayList<StepConstraint>(plan.steps.size)
    var segmentId = 0
    var lastSearchFillIdx: Int? = null
    var inSearchResultPhase = false
    var lastActionIdx: Int? = null
    var hasFormFill = false

    plan.steps.forEachIndexed { idx, step ->
        val constraint = when (step) {
            Step.Home, is Step.Open, is Step.OpenPage, is Step.OpenUri -> {
                segmentId++
                lastSearchFillIdx = null
                inSearchResultPhase = false
                hasFormFill = false
                lastActionIdx = null
                StepConstraint(
                    index = idx,
                    phase = StepPhase.NAVIGATION,
                    expectedEvidence = EvidenceKind.FOREGROUND_PACKAGE,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.STOP_PLAN,
                    segmentId = segmentId,
                )
            }
            is Step.Fill -> {
                val isSearch = SearchRegion.entryLabel(step.labels)
                if (isSearch) {
                    lastSearchFillIdx = idx
                    inSearchResultPhase = true
                } else {
                    lastSearchFillIdx = null
                    inSearchResultPhase = false
                    hasFormFill = true
                }
                val dep = if (!isSearch && hasFormFill) lastActionIdx else null
                lastActionIdx = idx
                StepConstraint(
                    index = idx,
                    dependsOn = dep,
                    phase = StepPhase.INPUT,
                    expectedEvidence = EvidenceKind.FIELD_READBACK,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
            }
            is Step.Type -> {
                lastSearchFillIdx = null
                val dep = lastActionIdx
                lastActionIdx = idx
                StepConstraint(
                    index = idx,
                    dependsOn = dep,
                    phase = StepPhase.INPUT,
                    expectedEvidence = EvidenceKind.FIELD_READBACK,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
            }
            Step.Enter -> {
                val bound = lastSearchFillIdx != null
                val dep = lastSearchFillIdx ?: lastActionIdx
                if (bound) inSearchResultPhase = true
                lastSearchFillIdx = null
                lastActionIdx = idx
                StepConstraint(
                    index = idx,
                    dependsOn = dep,
                    phase = StepPhase.SUBMIT,
                    requiresSearchBinding = bound,
                    expectedEvidence = if (bound) EvidenceKind.SEARCH_SUBMITTED else EvidenceKind.VISUAL_STATE,
                    requiresExternalProof = true,
                    riskTier = RiskTier.COMMIT_ACTION,
                    failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
            }
            is Step.Tap -> {
                val isSave = PlanObligations.isSaveAction(step.labels)
                val needsIdentity = inSearchResultPhase && !isSave
                val dep = if (needsIdentity || (hasFormFill && isSave)) lastActionIdx else null
                val evidence = when {
                    hasFormFill && isSave -> EvidenceKind.FORM_PERSISTED
                    needsIdentity -> EvidenceKind.EXTERNAL_TRANSITION
                    else -> EvidenceKind.VISUAL_STATE
                }
                val c = StepConstraint(
                    index = idx,
                    dependsOn = dep,
                    phase = if (isSave) StepPhase.SUBMIT else StepPhase.NAVIGATION,
                    requiresIdentityCheck = needsIdentity,
                    expectedEvidence = evidence,
                    requiresExternalProof = true,
                    riskTier = if (isSave) RiskTier.COMMIT_ACTION else RiskTier.LOW_WRITE,
                    failureExit = if (needsIdentity) FailureExit.OBSERVE_AND_DISAMBIGUATE else FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
                lastSearchFillIdx = null
                if (needsIdentity) inSearchResultPhase = false
                lastActionIdx = idx
                c
            }
            is Step.OptTap -> {
                lastSearchFillIdx = null
                StepConstraint(
                    index = idx,
                    phase = StepPhase.GUARD,
                    expectedEvidence = EvidenceKind.VISUAL_STATE,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.SKIP_OPTIONAL,
                    segmentId = segmentId,
                )
            }
            is Step.Ensure -> {
                lastSearchFillIdx = null
                inSearchResultPhase = false
                StepConstraint(
                    index = idx,
                    phase = StepPhase.NAVIGATION,
                    expectedEvidence = EvidenceKind.VISUAL_STATE,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.STOP_PLAN,
                    segmentId = segmentId,
                )
            }
            Step.Back -> {
                segmentId++
                lastSearchFillIdx = null
                inSearchResultPhase = false
                hasFormFill = false
                lastActionIdx = idx
                StepConstraint(
                    index = idx,
                    phase = StepPhase.NAVIGATION,
                    expectedEvidence = EvidenceKind.VISUAL_STATE,
                    requiresExternalProof = true,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
            }
            is Step.Scroll -> {
                lastSearchFillIdx = null
                lastActionIdx = idx
                StepConstraint(
                    index = idx,
                    phase = StepPhase.NAVIGATION,
                    expectedEvidence = EvidenceKind.VISUAL_STATE,
                    requiresExternalProof = true,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                    segmentId = segmentId,
                )
            }
            is Step.ScrollUntil -> {
                lastSearchFillIdx = null
                StepConstraint(
                    index = idx,
                    phase = StepPhase.NAVIGATION,
                    expectedEvidence = EvidenceKind.VISUAL_STATE,
                    riskTier = RiskTier.LOW_WRITE,
                    failureExit = FailureExit.STOP_PLAN,
                    segmentId = segmentId,
                )
            }
            is Step.Wait -> StepConstraint(
                index = idx,
                dependsOn = lastActionIdx,
                phase = StepPhase.WAIT,
                expectedEvidence = EvidenceKind.NONE,
                riskTier = RiskTier.READ_ONLY,
                reusableRead = true,
                failureExit = FailureExit.STOP_PLAN,
                segmentId = segmentId,
                explicitWaitMs = (step.seconds * 1000.0).toLong(),
            )
            is Step.See -> StepConstraint(
                index = idx,
                dependsOn = lastActionIdx,
                phase = StepPhase.VERIFY,
                expectedEvidence = if (inSearchResultPhase) EvidenceKind.SEARCH_RESULT else EvidenceKind.VISUAL_STATE,
                riskTier = RiskTier.READ_ONLY,
                reusableRead = true,
                failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                segmentId = segmentId,
            )
            is Step.ExpectGone -> StepConstraint(
                index = idx,
                dependsOn = lastActionIdx,
                phase = StepPhase.VERIFY,
                expectedEvidence = EvidenceKind.ELEMENT_GONE,
                riskTier = RiskTier.READ_ONLY,
                reusableRead = true,
                failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                segmentId = segmentId,
            )
            is Step.WaitUntil -> StepConstraint(
                index = idx,
                dependsOn = lastActionIdx,
                phase = StepPhase.VERIFY,
                expectedEvidence = EvidenceKind.VISUAL_STATE,
                riskTier = RiskTier.READ_ONLY,
                reusableRead = true,
                failureExit = FailureExit.VERIFY_ONLY_NO_RESUBMIT,
                segmentId = segmentId,
            )
        }
        out += constraint
    }
    return out
}