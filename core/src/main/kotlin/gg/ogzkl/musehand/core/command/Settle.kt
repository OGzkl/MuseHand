// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

fun ScreenSnapshot.isLoading() = items.any {
    !it.editable && !it.password && (it.role == "ProgressBar" ||
        it.text.trim().lowercase() in loadingLabels)
}
private val loadingLabels = setOf("加载中", "加载中...", "加载中…", "loading...", "loading…", "読み込み中…")

enum class ActionSpeed(val firstMs: Long, val quietMs: Long, val pollMs: Long) {
    STABLE(600, 250, 50), BALANCED(400, 175, 35), FAST(275, 125, 25)
}

/**
 * When the screen is still enough to read after an action, from the time of the latest accessibility event.
 * Uses structural-hash stability detection (ignoring ticking clocks/counters via [TreeSignature.structural])
 * to converge early under continuous animations or noisy updates.
 */
object Settle {
    enum class Decision { WAITING, SETTLED, CAPPED }

    /** How long a still screen may take to start answering an action (quiet < this < cap). */
    const val FIRST_CHANGE_MS = 600L
    /** Event-free time that ends an animation. */
    const val QUIET_MS = 250L
    /** Upper bound for continuous motion. */
    const val CAP_MS = 2_500L
    const val POLL_MS = 50L
    private const val STRUCTURAL_PROBE_START_MS = 450L
    private const val FAST_PROBE_START_MS = 120L

    internal fun timings(speed: ActionSpeed, noAnim: Boolean): Triple<Long, Long, Long> =
        if (!noAnim) Triple(speed.firstMs, speed.quietMs, speed.pollMs)
        else when (speed) {
            ActionSpeed.STABLE -> Triple(360L, 125L, 40L)
            ActionSpeed.BALANCED -> Triple(240L, 90L, 25L)
            ActionSpeed.FAST -> Triple(165L, 65L, 20L)
        }

    fun decision(actionMs: Long, latestMs: Long, nowMs: Long, verified: Boolean = false,
                 speed: ActionSpeed = ActionSpeed.STABLE, animationsDisabled: Boolean = false,
                 capMs: Long = CAP_MS): Decision {
        val (firstMs, quietMs, _) = timings(speed, animationsDisabled)
        val effectiveCap = capMs.coerceIn(0L, CAP_MS)
        val ready = if (verified || latestMs > actionMs) latestMs + quietMs else actionMs + firstMs
        val deadline = actionMs + effectiveCap
        if (ready <= nowMs && ready < deadline) return Decision.SETTLED
        return if (nowMs >= deadline) Decision.CAPPED else Decision.WAITING
    }

    /** Waits until the screen settles or the cap passes; true when it settled. */
    suspend fun waitForQuiet(
        phone: PhoneActions,
        clock: Clock,
        actionMs: Long,
        verified: Boolean = false,
        beforeStructural: Int? = null,
        onObserved: ((ObservedSnapshot) -> Unit)? = null,
        expectedNavigation: String? = null,
        scroll: Boolean = false, launching: Boolean = false,
        maxWaitMs: Long = CAP_MS,
        onStable: ((ScreenSnapshot) -> Unit)? = null,
    ): Boolean {
        val effectiveCap = maxWaitMs.coerceIn(0L, CAP_MS)
        if (effectiveCap == 0L) return false
        val speed = phone.speed
        val noAnim = phone.animationsDisabled
        val (firstMs, quietMs, _) = timings(speed, noAnim)
        val fastPath = speed != ActionSpeed.STABLE || noAnim
        val adaptive = fastPath && !verified && beforeStructural != null && (onStable != null || onObserved != null)
        // Let ongoing scroll events settle before an expensive full tree probe.
        val probeStart = if (fastPath && scroll) maxOf(quietMs, 180L)
            else if (fastPath && launching) maxOf(quietMs, 240L)
            else if (fastPath) maxOf(if (noAnim) 80L else FAST_PROBE_START_MS, quietMs)
            else maxOf(STRUCTURAL_PROBE_START_MS, quietMs * 2)
        var probeGap = if (fastPath) minOf(quietMs, 100L) else quietMs
        var stableKey: Triple<String?, Int, Int>? = null
        var lastProbeMs: Long? = null
        var lastProbe: ObservedSnapshot? = null
        var priorRegion: List<ScreenItem>? = null
        var unchangedProbes = 0
        var probeCount = 0
        var probeTotalMs = 0L
        fun canReuse(p: ObservedSnapshot, now: Long): Boolean {
            if (!p.isReusable(phone, now)) return false
            if (fastPath && beforeStructural != null && p.structural == beforeStructural && now - actionMs < firstMs) return false
            return true
        }
        fun emit(p: ObservedSnapshot) {
            onStable?.invoke(p.snap)
            onObserved?.invoke(p)
        }
        fun finishStats(reused: Boolean) {
            if (probeCount > 0) {
                phone.diagnostics?.mark("settle_probe_count", probeCount)
                phone.diagnostics?.mark("settle_probe_ms", probeTotalMs)
                phone.diagnostics?.mark("settle_probe_reused", reused)
            }
        }
        while (true) {
            val latest = phone.lastEventMs()
            val now = clock.nowMs()
            when (decision(actionMs, latest, now, verified, speed, noAnim, effectiveCap)) {
                Decision.SETTLED -> {
                    val reusable = lastProbe?.takeIf { (onStable != null || onObserved != null) && canReuse(it, now) }
                    if (reusable != null) {
                        emit(reusable)
                        finishStats(true)
                    } else {
                        finishStats(false)
                    }
                    return true
                }
                Decision.CAPPED -> {
                    finishStats(false)
                    return false
                }
                Decision.WAITING -> {
                    // Some apps update the tree without sending an accessibility event.
                    val silent = adaptive && latest <= actionMs && (lastProbeMs == null || stableKey != null)
                    if ((latest > actionMs || silent) && now - actionMs >= probeStart && (lastProbeMs == null || now - lastProbeMs >= probeGap)) {
                        val probe = ObservedSnapshot.capture(phone, clock)
                        probeCount++
                        if (probe != null) probeTotalMs += probe.readMs
                        lastProbeMs = probe?.readEnd ?: clock.nowMs()
                        if (fastPath && probe != null && probe.readMs >= quietMs) {
                            // Avoid a series of expensive tree walks during animations. The quiet
                            // deadline stays unchanged and always wins over this backoff.
                            probeGap = maxOf(probeGap, probe.readMs.coerceAtMost(300L))
                            phone.diagnostics?.mark("probe_backoff_ms", probeGap)
                        }
                        val snap = probe?.snap
                        // A long read may itself cover the quiet interval. Reuse only if the event stamp
                        // is unchanged throughout, the app is ready and the ordinary timing check passes.
                        if (fastPath && probe!=null && snap!=null && !snap.isLoading() &&
                            latest==phone.lastEventMs() && probe.readMs>=quietMs && canReuse(probe,clock.nowMs()) &&
                            decision(actionMs,latest,clock.nowMs(),verified,speed,noAnim,effectiveCap)==Decision.SETTLED) {
                            emit(probe)
                            finishStats(true)
                            return true
                        }
                        if (probe != null && snap != null && !snap.incomplete && !snap.protectedContent && snap.items.isNotEmpty()) {
                            val key = Triple(snap.packageName, probe.windowAfter, probe.structural)
                            if (fastPath && verified && expectedNavigation != null) {
                                val region = if (probe.isReusable(phone, probe.readEnd))
                                    NavigationRegion.region(snap, probe.windowAfter, expectedNavigation) else null
                                val old = lastProbe
                                if (region != null && region == priorRegion && old != null &&
                                    old.pkg == probe.pkg && old.visible == probe.visible && old.windowAfter == probe.windowAfter &&
                                    old.rotationAfter == probe.rotationAfter && old.touchAfter == probe.touchAfter &&
                                    probe.readEnd - old.readEnd >= quietMs && canReuse(probe, clock.nowMs())) {
                                    phone.diagnostics?.mark("region_settled", true)
                                    emit(probe)
                                    finishStats(true)
                                    return true
                                }
                                priorRegion = region
                            }
                            if (scroll && fastPath && phone.taskAdvice?.feature("region_wait")!=false && latest > phone.lastStructuralMs() &&
                                probe.readEnd-phone.lastStructuralMs()>=quietMs && probe.structural!=beforeStructural &&
                                canReuse(probe,probe.readEnd) && ScrollRegion.stable(lastProbe,probe,quietMs)) {
                                phone.diagnostics?.mark("scroll_region_settled",true)
                                emit(probe)
                                finishStats(true)
                                return true
                            }
                            lastProbe = probe
                            val changed = beforeStructural == null || probe.structural != beforeStructural
                            val noisyUnchangedStable = !changed && latest > actionMs && now - actionMs >= firstMs &&
                                key == stableKey && ++unchangedProbes >= 2
                            if (!snap.isLoading() && key == stableKey && (!fastPath || changed || noisyUnchangedStable)) {
                                val reused = (onStable != null || onObserved != null) && canReuse(probe, probe.readEnd)
                                if (reused) emit(probe)
                                finishStats(reused)
                                return true
                            }
                            if (key != stableKey) unchangedProbes = 0
                            stableKey = key.takeUnless { silent && !changed }
                        } else {
                            priorRegion = null
                            lastProbe = null
                            stableKey = null
                            unchangedProbes = 0
                        }
                    }
                    val ready = if (verified || latest > actionMs) latest + quietMs else actionMs + firstMs
                    val remaining = minOf(ready, actionMs + effectiveCap) - clock.nowMs()
                    val probeIn = if (silent) (lastProbeMs?.plus(probeGap) ?: (actionMs + probeStart)) - now else 100L
                    if (remaining > 0) phone.awaitChange(clock, latest, minOf(remaining, probeIn).coerceIn(1L, 100L))
                }
            }
        }
    }
}
