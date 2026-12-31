// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step

enum class RolloutStage { OFF, SHADOW_COMPARE, ENABLED }

enum class SafetyTripReason {
    WRONG_SUBMIT,
    DUPLICATE_WRITE,
    PREMATURE_SUCCESS,
    EXPLICIT_SWIPE_VIOLATION,
}

data class SafetyTripRecord(
    val capability: String,
    val reason: SafetyTripReason,
    val atMs: Long,
)

/** Per-capability staged rollout and safety trip breaker (#31). */
internal class CapabilityRollout {
    private val tripped = linkedMapOf<String, SafetyTripRecord>()

    @Synchronized fun trip(capability: String, reason: SafetyTripReason, nowMs: Long) {
        tripped[capability] = SafetyTripRecord(capability, reason, nowMs)
    }

    @Synchronized fun isTripped(capability: String): Boolean = capability in tripped

    @Synchronized fun trips(): Map<String, SafetyTripRecord> = tripped.toMap()

    @Synchronized fun resetTrips() {
        tripped.clear()
    }

    @Synchronized fun resolve(capability: String, configured: RolloutStage): RolloutStage =
        if (capability in tripped) RolloutStage.OFF else configured
}

/**
 * Bounded per-(action, PageDynamics) percentile wait-budget estimator (#20 / #31).
 * Never shortens [Step.Wait] and safely falls back to min(defaultMs, remainingMs) when samples are sparse.
 */
internal class StageWaitBudget(
    private val maxSamplesPerBucket: Int = 32,
    private val minSamples: Int = 4,
) {
    private val buckets = mutableMapOf<Pair<String, PageDynamics>, ArrayDeque<Long>>()

    @Synchronized fun record(action: String, page: PageDynamics, elapsedMs: Long) {
        if (action == "Wait" || elapsedMs <= 0L) return
        val key = action to page
        val queue = buckets.getOrPut(key) { ArrayDeque() }
        if (queue.size >= maxSamplesPerBucket) queue.removeFirst()
        queue.addLast(elapsedMs.coerceIn(1L, 5_000L))
    }

    @Synchronized fun sampleCount(action: String, page: PageDynamics): Int =
        buckets[action to page]?.size ?: 0

    @Synchronized fun budgetMs(
        step: Step,
        page: PageDynamics,
        defaultMs: Long,
        remainingMs: Long,
        enabled: Boolean,
    ): Long {
        val cap = minOf(defaultMs, remainingMs).coerceAtLeast(0L)
        if (step is Step.Wait || !enabled || cap == 0L) return cap
        val samples = buckets[step.javaClass.simpleName to page] ?: return cap
        if (samples.size < minSamples) return cap
        val sorted = samples.sorted()
        val p90 = sorted[(sorted.size * 9 + 9) / 10 - 1]
        val headroom = maxOf(120L, p90 / 4)
        val floor = minOf(cap, 250L)
        return (p90 + headroom).coerceIn(floor, cap)
    }

    @Synchronized fun clear() {
        buckets.clear()
    }
}

internal class PreparedExpectation(private val source: Expectation) {
    private val want = source.text?.let(ScreenText::fold)
    private val gone = source.gone?.let(ScreenText::fold)
    fun check(
        expect: Expectation,
        items: List<ScreenItem>,
        excludeActiveInput: Boolean = false,
        fold: (String) -> String = ScreenText::fold,
    ): Boolean? {
        if (expect != source) return null
        var found = want == null
        for (item in items) {
            if (excludeActiveInput && item.isActiveInput()) continue
            val key = fold(item.text)
            if (key.isBlank()) continue
            if (key == gone) return false
            if (key == want) found = true
        }
        return found
    }
}

/** Only precompile explicitly authorized labels. Never retain TYPE or FILL values. */
internal class PlanLookahead(private val prep: Preparation?) {
    private val ready = mutableMapOf<List<String>, Set<String>>()

    fun resetPage() {
        ready.clear()
    }

    fun advance(steps: List<Step>, index: Int) {
        val depth = prep?.depth() ?: 0
        if (depth == 0) {
            ready.clear()
            return
        }
        for (i in index + 1..minOf(index + depth, steps.lastIndex)) {
            val labels = when (val step = steps[i]) {
                is Step.Tap -> step.labels
                is Step.OptTap -> step.labels
                is Step.See -> step.labels
                is Step.ExpectGone -> step.labels
                is Step.Fill -> step.labels
                is Step.WaitUntil -> step.labels
                else -> continue
            }
            if (labels.none { it.startsWith("id:") }) {
                ready.getOrPut(labels) { labels.map(ScreenText::fold).filter(String::isNotEmpty).toSet() }
            }
        }
    }

    fun match(items: List<ScreenItem>, labels: List<String>, cache: ScreenText.FoldCache? = null): List<ScreenItem> {
        val wanted = ready[labels]
            ?: return cache?.exactMatches(items, labels) ?: ScreenText.exactMatches(items, labels)
        prep?.planEvent("label_reuse")
        return items.filter { (cache?.fold(it.text) ?: ScreenText.fold(it.text)) in wanted }
    }

    fun match(
        snap: ScreenSnapshot,
        labels: List<String>,
        activePackage: String? = snap.packageName,
        cache: ScreenText.FoldCache? = null,
    ): List<ScreenItem> {
        if (labels.any { it.startsWith("id:") }) return TargetResolver.matchSelectors(snap, labels, activePackage)
        return match(snap.evidence(activePackage), labels, cache)
    }

    /** Read-only match over a consistent observation; always returns detached items without live refs. */
    fun matchForRead(
        obs: ObservedSnapshot,
        labels: List<String>,
        activePackage: String? = obs.pkg,
        cache: ScreenText.FoldCache? = null,
    ): List<ScreenItem> {
        if (!obs.isConsistent()) return emptyList()
        val matched = if (labels.any { it.startsWith("id:") }) {
            TargetResolver.matchSelectors(obs.snap, labels, activePackage)
        } else {
            match(obs.snap.readEvidence(activePackage), labels, cache)
        }
        return matched.map { if (it.ref == null) it else it.copy(ref = null) }
    }
}