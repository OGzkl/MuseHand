package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.coroutines.*
import gg.ogzkl.musehand.core.link.InvocationContext

enum class PrepMode { BASELINE, SHADOW, L1, L2, AUTO }

/**
 * Independent, zero-side-effect capability coordinator (14.3).
 * No cross-command full-screen index, no shared cooldown across unrelated capabilities,
 * and command-name prediction is strictly shadow telemetry (never controls runtime decisions).
 */
class Preparation(
    private val mode: () -> PrepMode,
    private val allowed: () -> Boolean,
    private val warm: () -> Unit,
    private val report: (String, String, Long) -> Unit,
    private val switches: () -> Switches = { Switches() },
) {
    /** Independent ablation switches so each optimization can be evaluated or disabled on its own. */
    data class Switches(
        val ocrWarmup: Boolean = true,
        val planLookahead: Boolean = true,
        val expectCompile: Boolean = true,
        val textCache: Boolean = true,
        val adaptiveWait: Boolean = true,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var worker: Job? = null
    @Volatile private var serial = 0L
    private var shadowPredicted = ""
    private var shadowPrevious = ""
    private val tools = setOf("phone.tap","phone.type","phone.screen","phone.swipe","phone.run","phone.read_list","phone.open","phone.key","phone.back")
    private var lastMode = PrepMode.BASELINE
    private val timings = mutableMapOf<String,Long>()
    private var action = ""
    private var currentCommand = ""
    private var priorFailure = ""
    private var diag: InputDiagnostics? = null
    private var jobKey: Triple<Long,Long,Long>? = null
    private var pendingId = ""
    private var issued = 0L
    private var predictedGeneration = 0L
    private var predictedTouch = 0L
    private val transitions = mutableMapOf<String, MutableMap<String,Int>>()
    private var context = ""
    private fun discard() {
        if (pendingId.isNotEmpty()) emit("prediction_unmatched", shadowPredicted)
        pendingId = ""
        context = ""
        shadowPredicted = ""
    }
    @Volatile private var lastWarm = 0L
    private var warmPrepId = ""
    private var warmCostMs = 0L
    private var warmHits = 0
    private var warmExpired = 0
    private var totalSavedMs = 0L
    private var totalWastedMs = 0L
    private fun now() = System.nanoTime() / 1_000_000
    internal fun estimatedNetBenefitMs(expectedSaveMs: Long = 180L): Long {
        val total = warmHits + warmExpired
        val hitRate = if (total == 0) 0.5 else warmHits.toDouble() / total
        val avgCost = if (warmCostMs > 0L) warmCostMs else 65L
        val waste = if (total > 0) (totalWastedMs / total) else 25L
        return (expectedSaveMs * hitRate).toLong() - avgCost - waste
    }
    private fun emit(event: String, type: String, ms: Long = 0) { runCatching { report(event, type, ms) } }

    internal fun smartVision(): Boolean =
        mode() in setOf(PrepMode.AUTO, PrepMode.L2) && switches().ocrWarmup && allowed()

    internal fun enabled(): Boolean = mode() in setOf(PrepMode.L1, PrepMode.L2, PrepMode.AUTO)

    internal fun textCacheEnabled(): Boolean = enabled() && switches().textCache

    @Synchronized fun cancel() {
        serial++
        worker?.cancel()
        worker = null
        discard()
        priorFailure = ""
        shadowPrevious = ""
        diag = null
    }

    @Synchronized fun arrive(command: String, d: InputDiagnostics? = null, generation: Long? = null, touch: Long? = null) {
        val current = mode()
        if (current != lastMode) {
            cancel()
            action = ""
            timings.clear()
            transitions.clear()
            lastMode = current
        }
        worker?.cancel()
        serial++
        if (current == PrepMode.BASELINE) return
        val key = InvocationContext.current.get()?.let { Triple(it.batch,it.job,it.turn) }
        if (key != jobKey) {
            discard()
            priorFailure = ""
            jobKey = key
        }
        diag = d
        currentCommand = command
        if (pendingId.isNotEmpty()) {
            d?.mark("prediction_id",pendingId)
            d?.mark("predicted_command",shadowPredicted)
            val stale = now()-issued !in 0..15000 || generation != null && generation != predictedGeneration ||
                touch != null && touch != predictedTouch
            val event = when {
                stale -> "prediction_unmatched"
                command == shadowPredicted -> "prediction_hit"
                else -> "prediction_miss"
            }
            d?.mark("prediction_result", event)
            emit(event, shadowPredicted)
            if (warmPrepId.isNotEmpty()) {
                if (event == "prediction_hit") {
                    warmHits++
                    totalSavedMs += 180L
                    d?.mark("prep_consumed_id", warmPrepId)
                    emit("prep_consumed", warmPrepId, 180L)
                } else {
                    warmExpired++
                    totalWastedMs += warmCostMs.coerceAtLeast(10L)
                    d?.mark("prep_expired_id", warmPrepId)
                    emit("prep_expired", warmPrepId, warmCostMs)
                }
                warmPrepId = ""
            }
            if (!stale && command in tools) {
                val counts = transitions.getOrPut(context) { mutableMapOf() }
                counts[command] = (counts[command] ?: 0) + 1
            }
            pendingId = ""
        }
        shadowPrevious = command.takeIf { it in tools }.orEmpty()
        shadowPredicted = ""
    }

    @Synchronized internal fun prepare(s: ScreenSnapshot?, generation: Long, touch: Long) {
        val current = mode()
        if (current == PrepMode.BASELINE || s == null) return
        if (s.protectedContent || s.incomplete ||
            s.isLoading() || ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages, s.packageName) ||
            s.items.size > 400 || s.items.any { it.dialogPart != null || it.guardedClick }) {
            emit("guard_rejected","context")
            return
        }
        val visual = s.visualFallbackSuggested || s.items.isEmpty()
        if (current != PrepMode.SHADOW && diag == null) {
            if (visual) requestWarm()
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
        context = shadowPrevious + "/" + kind
        val counts = transitions[context]
        val learned = counts?.maxByOrNull { it.value }?.takeIf { it.value >= 3 && it.value * 5 >= counts.values.sum() * 3 }
        shadowPredicted = learned?.key ?: when {
            visual -> "phone.screen"
            kind == "editor" -> "phone.type"
            shadowPrevious == "phone.swipe" -> "phone.screen"
            kind == "list" && shadowPrevious == "phone.read_list" -> "phone.read_list"
            else -> "phone.tap"
        }
        issued = now()
        predictedGeneration = generation
        predictedTouch = touch
        pendingId = java.util.UUID.randomUUID().toString()
        diag?.mark("next_prediction_id",pendingId)
        diag?.mark("next_command",shadowPredicted)
        diag?.mark("prediction_context",kind)
        diag?.mark("prediction_samples",counts?.values?.sum() ?: 0)
        learned?.let { diag?.mark("prediction_confidence_pct",100L*it.value/counts.values.sum()) }
        diag?.mark("prediction_source",if (learned == null) "rule" else "history")
        emit("predicted", shadowPredicted)
        if (visual && current != PrepMode.SHADOW) {
            val net = estimatedNetBenefitMs()
            diag?.mark("prep_net_benefit_ms", net)
            if (net >= 0L) requestWarm() else {
                diag?.mark("prep_skipped_low_benefit", true)
                emit("prep_skipped_low_benefit", "ocr", net)
            }
        }
    }

    @Synchronized internal fun finish(ok: Boolean) {
        if (mode() == PrepMode.BASELINE) return
        diag?.mark("prediction_execution", if (ok) "ok" else "failed")
        if (currentCommand == priorFailure) diag?.mark("same_tool_after_failure",true)
        if (!ok) cancel()
        priorFailure = if (ok) "" else currentCommand
    }

    @Synchronized fun requestWarm() {
        if (!enabled() || !switches().ocrWarmup || worker?.isActive == true ||
            (lastWarm != 0L && now() - lastWarm <= 30_000L)) return
        val ticket = ++serial
        val start = now()
        worker = scope.launch(InvocationContext.current.asContextElement()) {
            try {
                if (!allowed()) { emit("resource_skip", "ocr"); return@launch }
                ensureActive()
                if (serial != ticket || !enabled() || !switches().ocrWarmup) return@launch
                val prepId = java.util.UUID.randomUUID().toString()
                warmPrepId = prepId
                emit("prep_started", prepId, 0L)
                lastWarm = now()
                warm()
                val elapsed = (now() - start).coerceAtLeast(0L)
                warmCostMs = if (warmCostMs == 0L) elapsed else (warmCostMs * 3 + elapsed) / 4
                emit(if (serial == ticket) "warm_attempt" else "cancelled", "ocr", elapsed)
            } catch (_: CancellationException) {
                emit("cancelled", "ocr", now() - start)
            } catch (_: Exception) {
                emit("failed", "ocr")
            }
        }
    }

    internal fun compile(p: Params): PreparedExpectation? {
        if (!enabled() || !switches().expectCompile) return null
        val exp = Expectation.from(p) ?: return null
        return PreparedExpectation(exp)
    }

    internal fun depth(): Int = when {
        !enabled() || !switches().planLookahead -> 0
        mode() == PrepMode.L2 || mode() == PrepMode.AUTO -> 2
        mode() == PrepMode.L1 -> 1
        else -> 0
    }

    internal fun begin(step: Step) { action = step.javaClass.simpleName }

    internal fun interval(default: Long, nodes: Int = 0, repeats: Int = 0): Long {
        if (mode() != PrepMode.AUTO || !switches().adaptiveWait) return default
        val base = timings[action]?.div(3)?.coerceIn(minOf(default,50L),default) ?: default
        val gap = base + minOf(nodes / 8,50) + (repeats - 1).coerceIn(0,4) * 40L
        diag?.mark("poll_ms",gap)
        return gap
    }

    internal fun latency(ms: Long, step: Step) {
        if (step is Step.Wait || mode() != PrepMode.AUTO || !switches().adaptiveWait || ms <= 0) return
        val sample = minOf(ms,3000L)
        timings[action] = timings[action]?.let { (it*3+sample)/4 } ?: sample
        emit("wait_sample",action,ms)
    }

    internal fun planEvent(type: String) = emit("plan", type)
}

internal class PreparedExpectation(private val source: Expectation) {
    private val want = source.text?.let(ScreenText::fold)
    private val gone = source.gone?.let(ScreenText::fold)
    fun check(expect: Expectation, items: List<ScreenItem>, fold: (String) -> String = ScreenText::fold): Boolean? {
        if (expect != source) return null
        var found = want == null
        for (item in items) {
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
    fun advance(steps: List<Step>, index: Int) {
        val depth = prep?.depth() ?: 0
        if (depth == 0) { ready.clear(); return }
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
            if (labels.none { it.startsWith("id:") })
                ready.getOrPut(labels) { labels.map(ScreenText::fold).filter(String::isNotEmpty).toSet() }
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
}
