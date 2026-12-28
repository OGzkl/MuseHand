package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.plan.PilotPlan.Step
import kotlinx.coroutines.*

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
    private val shadowTransitions = mutableMapOf<String, MutableMap<String, Int>>()
    private var lastMode = PrepMode.BASELINE
    private var elapsed = 0L
    @Volatile private var lastWarm = 0L
    private fun now() = System.nanoTime() / 1_000_000
    private fun emit(event: String, type: String, ms: Long = 0) { runCatching { report(event, type, ms) } }

    internal fun smartVision(): Boolean =
        mode() in setOf(PrepMode.AUTO, PrepMode.L2) && switches().ocrWarmup && allowed()

    internal fun enabled(): Boolean = mode() in setOf(PrepMode.L1, PrepMode.L2, PrepMode.AUTO)

    internal fun textCacheEnabled(): Boolean = enabled() && switches().textCache

    @Synchronized fun cancel() {
        serial++
        worker?.cancel()
        worker = null
        shadowPredicted = ""
        shadowPrevious = ""
    }

    @Synchronized fun arrive(command: String) {
        val current = mode()
        if (current != lastMode) {
            cancel()
            shadowTransitions.clear()
            elapsed = 0L
            lastMode = current
        }
        worker?.cancel()
        serial++
        // Command-name prediction is strictly shadow-only telemetry; never controls live strategy or cooldown.
        if (current != PrepMode.SHADOW) return
        if (shadowPredicted.isNotEmpty()) {
            emit(if (shadowPredicted == command) "prediction_hit" else "prediction_miss", shadowPredicted)
        }
        if (shadowPrevious.isNotEmpty()) {
            val counts = shadowTransitions.getOrPut(shadowPrevious) { mutableMapOf() }
            counts[command] = (counts[command] ?: 0) + 1
        }
        shadowPrevious = command
        shadowPredicted = ""
    }

    @Synchronized internal fun prepare(s: ScreenSnapshot?, generation: Long, touch: Long) {
        val current = mode()
        if (current == PrepMode.BASELINE || s == null || s.protectedContent || s.incomplete ||
            s.isLoading() || ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages, s.packageName)) return
        val visual = s.visualFallbackSuggested || s.items.isEmpty()
        if (current == PrepMode.SHADOW) {
            val learned = shadowTransitions[shadowPrevious]?.maxByOrNull { it.value }?.takeIf { it.value >= 3 }?.key
            shadowPredicted = learned ?: when {
                visual -> "phone.screen"
                s.items.any { it.focused && it.editable } -> "phone.type"
                shadowPrevious == "phone.swipe" -> "phone.screen"
                else -> "phone.tap"
            }
            emit("predicted", shadowPredicted)
            return
        }
        // Only perform targeted, zero-side-effect OCR warmup when the page actually needs visual fallback.
        if (!switches().ocrWarmup || !visual || (lastWarm != 0L && now() - lastWarm <= 30_000L)) return
        val ticket = ++serial
        val start = now()
        worker = scope.launch {
            try {
                if (!allowed()) { emit("resource_skip", "ocr"); return@launch }
                ensureActive()
                lastWarm = now()
                warm()
                if (serial == ticket) emit("prepared", "ocr", now() - start)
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

    internal fun interval(default: Long): Long =
        if (mode() == PrepMode.AUTO && switches().adaptiveWait && elapsed > 0)
            (elapsed / 3).coerceIn(minOf(default, 50L), default)
        else default

    internal fun latency(ms: Long) {
        if (ms > 0) elapsed = if (elapsed == 0L) ms else (elapsed * 3 + ms) / 4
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
        return items.filter { (cache?.fold(it.text) ?: ScreenText.fold(it.text)) in wanted }
    }

    fun match(
        snap: ScreenSnapshot,
        labels: List<String>,
        activePackage: String? = snap.packageName,
        cache: ScreenText.FoldCache? = null,
    ): List<ScreenItem> {
        if (labels.any { it.startsWith("id:") }) return TargetResolver.matchSelectors(snap, labels, activePackage)
        return match(snap.items, labels, cache)
    }
}
