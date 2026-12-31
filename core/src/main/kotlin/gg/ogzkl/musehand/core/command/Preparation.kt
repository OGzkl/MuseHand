package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.coroutines.*

enum class PrepMode { BASELINE, SHADOW, L1, L2, AUTO }

/**
 * Independent, zero-side-effect capability coordinator (14.3 / #24 / #31).
 * Measures real OCR warm cost/savings without synthetic priors and supports per-capability staged rollout and trips.
 */
class Preparation(
    private val mode: () -> PrepMode,
    private val allowed: () -> Boolean,
    private val warm: () -> Unit,
    private val report: (String, String, Long) -> Unit,
    private val switches: () -> Switches = { Switches() },
    private val prepareWithReceipt: (((Boolean) -> Unit) -> Boolean)? = null,
) {
    /** Independent ablation & rollout switches so each capability can be rolled out or tripped independently. */
    data class Switches(
        val ocrWarmup: Boolean = true,
        val planLookahead: Boolean = true,
        val expectCompile: Boolean = true,
        val textCache: Boolean = true,
        val adaptiveWait: Boolean = true,
        val unifiedSnapshot: RolloutStage = RolloutStage.ENABLED,
        val explicitSwipePolicy: RolloutStage = RolloutStage.ENABLED,
        val filterVerify: RolloutStage = RolloutStage.ENABLED,
        val uniqueCollection: RolloutStage = RolloutStage.ENABLED,
        val singleAdvice: RolloutStage = RolloutStage.ENABLED,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val rollout = CapabilityRollout()
    private val waitBudget = StageWaitBudget()
    private var worker: Job? = null
    @Volatile private var serial = 0L
    private var shadowPredicted = ""
    private var shadowPrevious = ""
    private val tools = setOf("phone.tap", "phone.type", "phone.screen", "phone.swipe", "phone.run", "phone.read_list", "phone.open", "phone.key", "phone.back")
    private var lastMode = PrepMode.BASELINE
    private val timings = mutableMapOf<String, Long>()
    private var action = ""
    private var currentCommand = ""
    private var priorFailure = ""
    private var diag: InputDiagnostics? = null
    private var jobKey: Triple<Long, Long, Long>? = null
    private var pendingId = ""
    private var issued = 0L
    private var predictedGeneration = 0L
    private var predictedTouch = 0L
    private val transitions = mutableMapOf<String, MutableMap<String, Int>>()
    private var context = ""
    private var lastWarm = 0L
    private var warmPrepId = ""
    private var totalWarmCostMs = 0L
    private var warmHits = 0
    private var warmExpired = 0
    private var warmCancelled = 0
    private var totalSavedMs = 0L
    private val netWindow = ArrayDeque<Long>()
    private var lastProbe = 0L
    private var timeoutCount = 0
    private fun account(delta: Long) {
        if (netWindow.size == 16) netWindow.removeFirst()
        netWindow.addLast(delta)
    }
    @Synchronized internal fun censored(reason: String, elapsed: Long) {
        emit("wait_censored", reason, elapsed)
        if (reason in setOf("deadline", "notSeen", "appNotOpened") && ++timeoutCount >= 2) {
            timings.clear(); waitBudget.clear(); timeoutCount = 0
        }
    }

    private fun now() = System.nanoTime() / 1_000_000
    private fun emit(event: String, type: String, ms: Long = 0) { runCatching { report(event, type, ms) } }

    private fun discard() {
        if (pendingId.isNotEmpty()) emit("prediction_unmatched", shadowPredicted)
        pendingId = ""; context = ""; shadowPredicted = ""
    }

    @Synchronized fun tripCapability(capability: String, reason: SafetyTripReason) {
        rollout.trip(capability, reason, now())
        emit("safety_trip", "$capability:${reason.name.lowercase()}", 0L)
    }

    @Synchronized fun stageFor(capability: String): RolloutStage {
        if (mode() == PrepMode.BASELINE) return RolloutStage.OFF
        val sw = switches()
        val configured = when (capability) {
            "ocr_warmup" -> if (sw.ocrWarmup) RolloutStage.ENABLED else RolloutStage.OFF
            "plan_lookahead" -> if (sw.planLookahead) RolloutStage.ENABLED else RolloutStage.OFF
            "expect_compile" -> if (sw.expectCompile) RolloutStage.ENABLED else RolloutStage.OFF
            "text_cache" -> if (sw.textCache) RolloutStage.ENABLED else RolloutStage.OFF
            "adaptive_wait" -> if (sw.adaptiveWait) RolloutStage.ENABLED else RolloutStage.OFF
            "unified_snapshot" -> sw.unifiedSnapshot
            "explicit_swipe_policy" -> sw.explicitSwipePolicy
            "filter_verify" -> sw.filterVerify
            "unique_collection" -> sw.uniqueCollection
            "single_advice" -> sw.singleAdvice
            else -> RolloutStage.ENABLED
        }
        return rollout.resolve(capability, if (mode() == PrepMode.SHADOW && configured == RolloutStage.ENABLED) RolloutStage.SHADOW_COMPARE else configured)
    }

    @Synchronized fun resetTrips() = rollout.resetTrips()

    @Synchronized fun recordOcrWarmConsumed(actualSavedMs: Long) {
        if (warmPrepId.isEmpty()) return
        val saved = actualSavedMs.coerceAtLeast(0L)
        val id = warmPrepId
        warmPrepId = ""
        warmHits++; totalSavedMs += saved
        if (saved > 0L) account(saved)
        diag?.mark("prep_consumed_id", id)
        emit("prep_consumed", id, saved)
    }

    @Synchronized private fun settle(id: String, used: Boolean) {
        if (id != warmPrepId) return
        if (used) recordOcrWarmConsumed(0L)
        else {
            warmPrepId = ""; warmExpired++
            emit("prep_expired", id)
        }
    }

    @Synchronized internal fun estimatedNetBenefitMs(): Long = netWindow.sum()

    internal fun smartVision(): Boolean =
        mode() in setOf(PrepMode.AUTO, PrepMode.L2) && stageFor("ocr_warmup") == RolloutStage.ENABLED && allowed()

    internal fun enabled(): Boolean = mode() in setOf(PrepMode.L1, PrepMode.L2, PrepMode.AUTO)
    internal fun textCacheEnabled(): Boolean = enabled() && stageFor("text_cache") == RolloutStage.ENABLED

    @Synchronized fun cancel() {
        serial++
        worker?.cancel(); worker = null
        if (warmPrepId.isNotEmpty()) {
            warmCancelled++
            emit("prep_cancelled", warmPrepId)
            warmPrepId = ""
        }
        discard()
        priorFailure = ""; shadowPrevious = ""; diag = null
    }

    @Synchronized fun arrive(command: String, d: InputDiagnostics? = null, generation: Long? = null, touch: Long? = null) {
        val current = mode()
        if (current != lastMode) {
            cancel(); action = ""; timings.clear(); waitBudget.clear(); transitions.clear(); lastMode = current
        }
        worker?.cancel(); serial++
        if (current == PrepMode.BASELINE) return
        val key = InvocationContext.current.get()?.let { Triple(it.batch, it.job, it.turn) }
        if (key != jobKey) { discard(); priorFailure = ""; jobKey = key }
        diag = d; currentCommand = command
        if (pendingId.isNotEmpty()) {
            d?.mark("prediction_id", pendingId); d?.mark("predicted_command", shadowPredicted)
            val stale = now() - issued !in 0..15000 || generation != null && generation != predictedGeneration ||
                touch != null && touch != predictedTouch
            val event = when { stale -> "prediction_unmatched"; command == shadowPredicted -> "prediction_hit"; else -> "prediction_miss" }
            d?.mark("prediction_result", event); emit(event, shadowPredicted)
            if (warmPrepId.isNotEmpty() && event != "prediction_hit") {
                warmExpired++
                d?.mark("prep_expired_id", warmPrepId); emit("prep_expired", warmPrepId)
                warmPrepId = ""
            }
            if (!stale && command in tools) {
                val counts = transitions.getOrPut(context) { mutableMapOf() }
                counts[command] = (counts[command] ?: 0) + 1
            }
            pendingId = ""
        }
        shadowPrevious = command.takeIf { it in tools }.orEmpty(); shadowPredicted = ""
    }

    private fun tryWarmWithBenefitGate() {
        val net = estimatedNetBenefitMs()
        diag?.mark("prep_net_benefit_ms", net)
        if (net >= 0L || now() - lastProbe >= 120_000L) requestWarm() else {
            diag?.mark("prep_skipped_low_benefit", true)
            emit("prep_skipped_low_benefit", "ocr", net)
        }
    }

    @Synchronized internal fun prepare(s: ScreenSnapshot?, generation: Long, touch: Long) {
        val current = mode()
        if (current == PrepMode.BASELINE || s == null) return
        if (s.protectedContent || s.incomplete || s.isLoading() || ScreenSafety.risky(s.items) ||
            ScreenSafety.privateWindow(s.visiblePackages, s.packageName) || s.items.size > 400 ||
            s.items.any { it.dialogPart != null || it.guardedClick }) {
            emit("guard_rejected", "context"); return
        }
        val visual = s.visualFallbackSuggested || s.items.isEmpty()
        if (current != PrepMode.SHADOW && diag == null) {
            if (visual) tryWarmWithBenefitGate()
            return
        }
        val nodes = s.index.nodes
        val kind = when {
            visual -> "visual"
            nodes.any { it.focused && it.editable && it.enabled } -> "editor"
            nodes.any { it.listKey != null || it.scrollable } -> "list"
            nodes.any { it.editable && it.enabled } -> "form"
            nodes.isNotEmpty() -> "static"
            else -> return
        }
        context = "$shadowPrevious/$kind"
        val counts = transitions[context]
        val learned = counts?.maxByOrNull { it.value }?.takeIf { it.value >= 3 && it.value * 5 >= counts.values.sum() * 3 }
        shadowPredicted = learned?.key ?: when {
            visual -> "phone.screen"
            kind == "editor" -> "phone.type"
            shadowPrevious == "phone.swipe" -> "phone.screen"
            kind == "list" && shadowPrevious == "phone.read_list" -> "phone.read_list"
            else -> "phone.tap"
        }
        issued = now(); predictedGeneration = generation; predictedTouch = touch
        pendingId = java.util.UUID.randomUUID().toString()
        diag?.apply {
            mark("next_prediction_id", pendingId); mark("next_command", shadowPredicted)
            mark("prediction_context", kind); mark("prediction_samples", counts?.values?.sum() ?: 0)
            learned?.let { mark("prediction_confidence_pct", 100L * it.value / counts.values.sum()) }
            mark("prediction_source", if (learned == null) "rule" else "history")
        }
        emit("predicted", shadowPredicted)
        if (visual && current != PrepMode.SHADOW) tryWarmWithBenefitGate()
    }

    @Synchronized internal fun finish(ok: Boolean) {
        if (mode() == PrepMode.BASELINE) return
        diag?.mark("prediction_execution", if (ok) "ok" else "failed")
        if (currentCommand == priorFailure) diag?.mark("same_tool_after_failure", true)
        if (!ok) cancel()
        priorFailure = if (ok) "" else currentCommand
    }

    @Synchronized fun requestWarm() {
        if (!enabled() || stageFor("ocr_warmup") != RolloutStage.ENABLED || worker?.isActive == true ||
            (lastWarm != 0L && now() - lastWarm <= 30_000L) ||
            (estimatedNetBenefitMs() < 0 && now() - lastProbe < 120_000L)) return
        val ticket = ++serial
        worker = scope.launch(InvocationContext.current.asContextElement()) {
            if (!allowed()) { emit("resource_skip", "ocr"); return@launch }
            ensureActive()
            val id = synchronized(this@Preparation) {
                if (serial != ticket || !enabled() || stageFor("ocr_warmup") != RolloutStage.ENABLED) return@launch
                if (warmPrepId.isNotEmpty()) settle(warmPrepId, false)
                lastWarm = now(); lastProbe = lastWarm
                java.util.UUID.randomUUID().toString().also { warmPrepId = it }
            }
            emit("prep_started", id)
            val start = now()
            var ready = false
            try {
                ready = prepareWithReceipt?.invoke { consumed -> settle(id, consumed) } ?: run { warm(); true }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emit("failed", "ocr") }
            finally {
                val cost = (now() - start).coerceAtLeast(0L)
                synchronized(this@Preparation) {
                    account(-cost)
                    totalWarmCostMs += cost
                    if (!ready || serial != ticket) settle(id, false)
                }
                emit(if (ready) "warm_attempt" else "warm_skipped", id, cost)
            }
        }
    }

    internal fun compile(p: Params): PreparedExpectation? =
        if (!enabled() || stageFor("expect_compile") != RolloutStage.ENABLED) null
        else Expectation.from(p)?.let(::PreparedExpectation)

    internal fun depth(): Int = when {
        !enabled() || stageFor("plan_lookahead") != RolloutStage.ENABLED -> 0
        mode() == PrepMode.L2 || mode() == PrepMode.AUTO -> 2
        mode() == PrepMode.L1 -> 1
        else -> 0
    }

    @Synchronized internal fun begin(step: Step) { action = step.javaClass.simpleName }

    @Synchronized internal fun stageBudgetMs(step: Step, page: PageDynamics, defaultMs: Long, remainingMs: Long): Long =
        waitBudget.budgetMs(step, page, defaultMs, remainingMs, mode() == PrepMode.AUTO && stageFor("adaptive_wait") == RolloutStage.ENABLED)

    @Synchronized internal fun recordWaitSample(step: Step, page: PageDynamics, elapsedMs: Long) {
        if (step is Step.Wait || mode() != PrepMode.AUTO || stageFor("adaptive_wait") != RolloutStage.ENABLED || elapsedMs <= 0L) return
        timeoutCount = 0
        waitBudget.record(step.javaClass.simpleName, page, elapsedMs)
    }

    @Synchronized internal fun interval(default: Long, nodes: Int = 0, repeats: Int = 0): Long {
        if (mode() != PrepMode.AUTO || stageFor("adaptive_wait") != RolloutStage.ENABLED) return default
        val base = timings[action]?.div(3)?.coerceIn(minOf(default, 50L), default) ?: default
        val gap = base + minOf(nodes / 8, 50) + (repeats - 1).coerceIn(0, 4) * 40L
        diag?.mark("poll_ms", gap)
        return gap
    }

    @Synchronized internal fun latency(ms: Long, step: Step) {
        if (step is Step.Wait || mode() != PrepMode.AUTO || stageFor("adaptive_wait") != RolloutStage.ENABLED || ms <= 0) return
        val sample = minOf(ms, 3000L)
        timings[action] = timings[action]?.let { (it * 3 + sample) / 4 } ?: sample
        emit("wait_sample", action, ms)
    }

    internal fun planEvent(type: String) = emit("plan", type)
}