package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.core.command.PageDynamics

internal data class PrepMetrics(
    val samples: Int = 0,
    val prepCostMs: Long = 0L,
    val contentionMs: Long = 0L,
    val reuseSavedMs: Long = 0L,
    val invalidationLossMs: Long = 0L,
    val reuses: Int = 0,
    val invalidations: Int = 0,
) {
    val netBenefitMs: Long get() = reuseSavedMs - prepCostMs - contentionMs - invalidationLossMs
}

internal class ObservationBudget(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private val recent = ArrayDeque<Long>()
    private var probeAfter = 0L
    private fun account(delta: Long) {
        if (recent.size >= 32) recent.removeFirst()
        recent.addLast(delta)
        if (recent.sum() > 0) probeAfter = 0L
    }
    private var until = 0L
    private var averageRead = 0L
    private var misses = 0

    // Persistent real-cost / real-benefit ledger (#24). Never erased by short-term reset().
    private var prepSamples = 0
    private var totalPrepCostMs = 0L
    private var totalContentionMs = 0L
    private var totalReuseSavedMs = 0L
    private var totalInvalidationLossMs = 0L
    private var reuseCount = 0
    private var invalidationCount = 0

    @Synchronized fun remaining(now: Long) = (until - now).coerceAtLeast(0L)
    @Synchronized fun allows(now: Long) = now >= until

    /** Clears only short-term cooldown state; preserves negative net-benefit history across sessions. */
    @Synchronized fun reset() {
        until = 0L
        averageRead = 0L
        misses = 0
    }

    /** Full reset for explicit diagnostics or tests. */
    @Synchronized fun resetAll() {
        reset()
        recent.clear(); probeAfter = 0L
        prepSamples = 0
        totalPrepCostMs = 0L
        totalContentionMs = 0L
        totalReuseSavedMs = 0L
        totalInvalidationLossMs = 0L
        reuseCount = 0
        invalidationCount = 0
    }

    @Synchronized fun recordPrepCost(ms: Long) {
        if (ms < 0L) return
        prepSamples++
        totalPrepCostMs += ms
        account(-ms)
        probeAfter = clock() + 30_000L
    }

    @Synchronized fun recordContention(ms: Long) {
        if (ms > 0L) { totalContentionMs += ms; account(-ms) }
    }

    @Synchronized fun recordReuse(savedMs: Long) {
        if (savedMs < 0L) return
        reuseCount++
        totalReuseSavedMs += savedMs
        account(savedMs)
    }

    @Synchronized fun recordInvalidation(lossMs: Long) {
        if (lossMs < 0L) return
        invalidationCount++
        totalInvalidationLossMs += lossMs
        if (lossMs > 0) account(-lossMs)
    }

    @Synchronized fun metrics(): PrepMetrics = PrepMetrics(
        samples = maxOf(prepSamples, reuseCount + invalidationCount),
        prepCostMs = totalPrepCostMs,
        contentionMs = totalContentionMs,
        reuseSavedMs = totalReuseSavedMs,
        invalidationLossMs = totalInvalidationLossMs,
        reuses = reuseCount,
        invalidations = invalidationCount,
    )

    @Synchronized fun hasPositiveNetBenefit(minSamples: Int = 3): Boolean {
        val m = metrics()
        return m.samples >= minSamples && recent.sum() > 0L
    }

    @Synchronized fun shouldThrottlePrefetch(minSamples: Int = 3): Boolean {
        val m = metrics()
        if (m.samples < minSamples || recent.sum() > 0L) return false
        if (probeAfter == 0L) probeAfter = clock() + 30_000L
        // The next actual sample consumes the probe. Polling eligibility must not consume it.
        return clock() < probeAfter
    }

    @Synchronized fun feedback(now: Long, hit: Boolean) {
        misses = if (hit) 0 else (misses + 1).coerceAtMost(6)
        if (misses >= 3) until = maxOf(until, now + 500L * misses)
    }

    @Synchronized fun cost(now: Long, millis: Long, page: PageDynamics?, blocked: Long = 0, nodes: Int = 0) {
        if (millis > 0) averageRead = if (averageRead == 0L) millis else (averageRead * 3 + millis) / 4
        val cooldown = when {
            blocked >= 80 || millis >= 500 -> 3000L
            averageRead >= 250 && misses > 0 -> (averageRead * 4).coerceAtMost(3000L)
            page == PageDynamics.COUNTDOWN || page == PageDynamics.CAROUSEL -> 1500L
            nodes > 400 && millis >= 100 -> 1200L
            millis >= 300 && page == PageDynamics.LIST -> 800L
            else -> 0L
        }
        until = maxOf(until, now + cooldown)
    }
}