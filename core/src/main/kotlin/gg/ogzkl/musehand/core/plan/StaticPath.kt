package gg.ogzkl.musehand.core.plan

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.plan.PilotPlan.Step

/** Per-run policy. No action is injected by a probe (#13, #20). */
internal class StaticPath(private val phone: PhoneActions, private val clock: Clock) {
    var active = false
    private var step = 0
    private var reads = 0
    private var hits = 0
    private var waitSavedMs = 0L
    private var readsSaved = 0
    private var fallbackCount = 0
    private var expected: ScreenSnapshot? = null
    private var previous: ScreenSnapshot? = null
    private val d get() = phone.diagnostics

    fun start(plan: PilotPlan, constraints: List<StepConstraint> = PlanValidator.annotate(plan)) {
        active = plan.mode == PilotPlan.PlanMode.STATIC
        reads = 0
        hits = 0
        waitSavedMs = 0L
        readsSaved = 0
        fallbackCount = 0
        expected = null
        previous = null
        d?.mark("plan_applied", "dynamic")
        if (!active) return
        d?.mark("static_requested", true)
        d?.mark("static_fast_steps", 0)
        if (plan.steps.any { it is Step.Type }) stop("use_fill")
        if (plan.steps.indices.any { i ->
                plan.steps[i] == Step.Enter && constraints.getOrNull(i)?.requiresSearchBinding != true
            }
        ) stop("unbound_enter")
    }

    fun before(index: Int) {
        step = index + 1
    }

    fun stop(reason: String): Nothing {
        d?.mark("static_stop", reason)
        d?.mark("static_fallback", reason)
        d?.mark("static_fallback_count", ++fallbackCount)
        throw PlanExecutor.Stop(RunReport.Reason.POLICY)
    }

    fun confirm(s: ScreenSnapshot, target: ScreenItem, next: Step?) {
        if (!active) return
        if (s.activeWindow != null && s.activeWindow != phone.windowId()) stop("window_changed")
        if (!FormFields.safe(s)) stop("unsafe_page")
        if (next is Step.See && ScreenText.exactMatches(s.evidence(), next.labels).isNotEmpty())
            stop("preexisting_assertion")
        previous?.let { old ->
            if (old.packageName != s.packageName || old.items.any {
                    it.centerX == target.centerX && it.centerY == target.centerY && it.text == target.text
                }
            ) stop("ambiguous_transition")
        }
        previous = null
        val e = expected ?: return
        expected = null
        if (!same(e, s) || !FormFields.safe(s)) stop("changed_after_probe")
    }

    private fun same(a: ScreenSnapshot, b: ScreenSnapshot) = a.packageName == b.packageName &&
        a.activeWindow == b.activeWindow && a.visiblePackages == b.visiblePackages && a.keyboardVisible == b.keyboardVisible &&
        a.width == b.width && a.height == b.height && a.items.map { it.copy(ref = null) } == b.items.map { it.copy(ref = null) }

    suspend fun ready(
        before: ScreenSnapshot,
        next: Step?,
        window: Int,
        start: Long,
        check: () -> Unit,
        read: suspend () -> ScreenSnapshot?,
        remaining: () -> Long = { Settle.CAP_MS },
    ): Boolean {
        fun fallback(reason: String): Boolean {
            d?.mark("static_fallback", reason)
            d?.mark("static_step_$step", reason)
            d?.mark("static_fallback_count", ++fallbackCount)
            return false
        }
        if (next is Step.Tap) previous = before
        val labels = when (next) {
            is Step.Tap -> next.labels
            is Step.See -> next.labels
            else -> return fallback("full_settle")
        }
        if (phone.strictFreshness || !FormFields.safe(before) || labels.size != 1 ||
            ScreenText.exactMatches(before.items, labels).isNotEmpty()
        ) return fallback("prior_or_unsafe")
        val touch = phone.touchEpoch()
        val rotation = phone.rotation()
        suspend fun probe(): ScreenSnapshot? {
            check()
            if (remaining() <= 0L) return null
            val s = read()
            d?.mark("static_reads", ++reads)
            if (touch != phone.touchEpoch()) stop("touch")
            if (s == null || !FormFields.safe(s) || window != phone.windowId() || rotation != phone.rotation() ||
                s.packageName != before.packageName || s.packageName != phone.activePackage() ||
                before.visiblePackages != s.visiblePackages || s.keyboardVisible != before.keyboardVisible
            ) return null
            val n = ScreenText.exactMatches(s.items, labels).singleOrNull() ?: return null
            if (n.app != s.packageName || n.windowId != window || n.editable || n.hint || n.listKey != null ||
                n.row != null || n.scrollable || ScreenSafety.yellowAction(n) != null
            ) return null
            return s
        }
        val quiet = phone.speed.quietMs
        if (clock.nowMs() - start >= quiet) return fallback("already_waited")
        if (remaining() <= 0L) return fallback("budget_exhausted")
        if (phone.lastEventMs() <= start) {
            val wait = minOf(60L, remaining())
            if (wait <= 0L) return fallback("budget_exhausted")
            phone.awaitChange(clock, start, wait)
        }
        val first = probe() ?: return fallback("missing_evidence")
        val event = phone.lastEventMs()
        val settleGap = minOf(65L, remaining())
        if (settleGap < 65L) return fallback("budget_exhausted")
        clock.sleep(settleGap)
        if (remaining() <= 0L) return fallback("budget_exhausted")
        val second = probe() ?: return fallback("unstable")
        if (!same(first, second) || phone.lastEventMs() != event) return fallback("redraw")
        if (next is Step.Tap) expected = second
        val elapsed = (clock.nowMs() - start).coerceAtLeast(0L)
        val savedMs = (quiet - elapsed).coerceAtLeast(0L)
        waitSavedMs += savedMs
        readsSaved += 1
        d?.mark("static_step_$step", "fast")
        d?.mark("static_ms_$step", elapsed)
        d?.mark("static_fast", ++hits)
        d?.mark("static_fast_steps", hits)
        d?.mark("static_wait_saved_ms", waitSavedMs)
        d?.mark("static_reads_saved", readsSaved)
        d?.mark("plan_applied", "static")
        d?.mark("static_elapsed_ms", elapsed)
        return true
    }
}