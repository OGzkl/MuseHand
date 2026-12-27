package gg.neighbor.musedive.core.command

import gg.neighbor.musedive.core.plan.PilotPlan.Step
import kotlinx.coroutines.*

enum class PrepMode { BASELINE, SHADOW, L1, L2, AUTO }

/** No input, screenshot, node handles or network access. One cancellable worker per dispatcher. */
class Preparation(
    private val mode: () -> PrepMode,
    private val allowed: () -> Boolean,
    private val warm: () -> Unit,
    private val report: (String, String, Long) -> Unit,
) {
    private data class Index(val items: List<ScreenItem>, val labels: Map<String,List<Int>>,
                             val pkg: String?, val visible: Set<String>, val width: Double, val height: Double,
                             val start: Long, val generation: Long, val touch: Long)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var worker: Job? = null
    @Volatile private var index: Index? = null
    @Volatile private var serial = 0L
    private var predicted = ""
    private var previous = ""
    private val transitions = mutableMapOf<String,MutableMap<String,Int>>()
    private var hits = 0
    private var samples = 0
    private var wasted=0
    private var lastMode = PrepMode.BASELINE
    @Volatile private var pauseUntil = 0L
    private var elapsed = 0L
    @Volatile private var lastWarm = 0L
    private fun now() = System.nanoTime()/1000000
    internal fun enabled() = active()
    private fun active() = mode() in setOf(PrepMode.L1,PrepMode.L2,PrepMode.AUTO) && now()>=pauseUntil
    private fun emit(event: String, type: String, ms: Long=0) { runCatching { report(event,type,ms) } }

    @Synchronized fun cancel() {
        serial++
        worker?.cancel()
        worker = null
        index = null
        predicted = ""
        previous = ""
    }

    @Synchronized fun arrive(command: String) {
        val current = mode()
        if (current!=lastMode) {
            cancel()
            transitions.clear()
            hits=0
            samples=0
            pauseUntil=0
            wasted=0
            lastMode=current
        }
        if (current==PrepMode.BASELINE) return
        worker?.cancel()
        serial++
        if (predicted.isNotEmpty()) {
            val hit = predicted==command
            if (hit) hits++
            samples++
            emit(if (hit) "prediction_hit" else "prediction_miss",predicted)
            if (samples>=12) {
                if (current==PrepMode.AUTO && hits*3<samples) {
                    pauseUntil=now()+15000
                    emit("cooldown","low_hit_rate")
                }
                hits=0
                samples=0
            }
        }
        if (previous.isNotEmpty()) {
            val counts=transitions.getOrPut(previous) { mutableMapOf() }
            counts[command]=(counts[command] ?: 0)+1
        }
        previous=command
        predicted=""
    }

    @Synchronized internal fun prepare(s: ScreenSnapshot?, generation: Long, touch: Long) {
        index?.let { emit("unused","index",now()-it.start); miss() }
        index=null
        if (mode()==PrepMode.BASELINE || s==null || s.protectedContent || s.incomplete ||
            s.isLoading() || ScreenSafety.risky(s.items) || ScreenSafety.privateWindow(s.visiblePackages,s.packageName)) return
        val visual=s.visualFallbackSuggested || s.items.isEmpty()
        val learned=transitions[previous]?.maxByOrNull { it.value }?.takeIf { it.value>=3 }?.key
        predicted=learned ?: when {
            visual -> "phone.screen"
            s.items.any { it.focused && it.editable } -> "phone.type"
            previous=="phone.swipe" -> "phone.screen"
            else -> "phone.tap"
        }
        emit("predicted",predicted)
        if (!active()) return
        val ocr=visual && (lastWarm==0L || now()-lastWarm>30000)
        if (!ocr && (s.items.size !in 16..600 || s.items.any { it.editable || it.password })) return
        val copy=if (ocr) emptyList() else s.items.map { it.copy(ref=null) }
        val ticket=++serial
        val type=if (ocr) "ocr" else "index"
        val start=now()
        worker=scope.launch {
            try {
                if (!allowed()) { emit("resource_skip",type); return@launch }
                ensureActive()
                if (ocr) {
                    lastWarm=now()
                    warm()
                } else {
                    val labels=copy.indices.groupBy { ensureActive(); ScreenText.fold(copy[it].text) }
                    synchronized(this@Preparation) {
                        if (serial==ticket && isActive && active() && now()-start<500)
                            index=Index(copy,labels,s.packageName,s.visiblePackages.toSet(),s.width,s.height,start,generation,touch)
                    }
                }
                emit("prepared",type,now()-start)
                if (ocr) return@launch
                delay(1500)
                synchronized(this@Preparation) {
                    if (ticket==serial && index!=null) {
                        index=null
                        emit("expired",type)
                        miss()
                    }
                }
            } catch (_: CancellationException) { if (index==null) emit("cancelled",type,now()-start) }
            catch (_: Exception) { emit("failed",type) }
        }
    }

    private fun miss() {
        if (mode()==PrepMode.AUTO && ++wasted>=6) {
            wasted=0
            pauseUntil=now()+15000
            emit("cooldown","unused_index")
        }
    }

    @Synchronized internal fun exact(s: ScreenSnapshot, candidates: List<ScreenItem>, label: String,
                       generation: Long, touch: Long): List<ScreenItem>? {
        val cached=index ?: return null
        if (!active() || now()-cached.start>1500 || cached.touch!=touch || generation!=cached.generation ||
            cached.pkg!=s.packageName || cached.visible!=s.visiblePackages || cached.width!=s.width || cached.height!=s.height ||
            candidates.size!=s.items.size || cached.items.size!=s.items.size ||
            s.items.indices.any { cached.items[it]!=s.items[it].copy(ref=null) }) {
            emit("guard_rejected","index")
            return null
        }
        val key=ScreenText.fold(label)
        if (key.isEmpty()) return null
        index=null
        wasted=0
        emit("reused","index",now()-cached.start)
        return cached.labels[key].orEmpty().map { s.items[it] }
    }

    internal fun compile(p: Params): PreparedExpectation? {
        if (!active()) return null
        val exp = Expectation.from(p) ?: return null
        return PreparedExpectation(exp)
    }

    internal fun depth() = when {
        !active() -> 0
        mode()==PrepMode.L2 -> 2
        mode()==PrepMode.AUTO -> if (hits>=3) 2 else 1
        else -> 0
    }
    internal fun interval(default: Long): Long =
        if (mode()==PrepMode.AUTO && active() && elapsed>0) (elapsed/3).coerceIn(minOf(default,50L),default) else default
    internal fun latency(ms: Long) {
        if (ms>0) elapsed=if (elapsed==0L) ms else (elapsed*3+ms)/4
    }
    internal fun planEvent(type: String) = emit("plan",type)
}

internal class PreparedExpectation(private val source: Expectation) {
    private val want=source.text?.let(ScreenText::fold)
    private val gone=source.gone?.let(ScreenText::fold)
    fun check(expect: Expectation, items: List<ScreenItem>): Boolean? {
        if (expect!=source) return null
        var found=want==null
        for (item in items) {
            val key=ScreenText.fold(item.text)
            if (key.isBlank()) continue
            if (key==gone) return false
            if (key==want) found=true
        }
        return found
    }
}

/** Only precompile explicitly authorized labels. Never retain TYPE or FILL values. */
internal class PlanLookahead(private val prep: Preparation?) {
    private val ready=mutableMapOf<List<String>,Set<String>>()
    fun advance(steps: List<Step>, index: Int) {
        val depth=prep?.depth() ?: 0
        if (depth==0) { ready.clear(); return }
        for (i in index+1..minOf(index+depth,steps.lastIndex)) {
            val labels=when(val step=steps[i]) {
                is Step.Tap -> step.labels
                is Step.OptTap -> step.labels
                is Step.See -> step.labels
                is Step.Fill -> step.labels
                is Step.WaitUntil -> step.labels
                else -> continue
            }
            ready.getOrPut(labels) { labels.map(ScreenText::fold).filter(String::isNotEmpty).toSet() }
        }
    }
    fun match(items: List<ScreenItem>, labels: List<String>): List<ScreenItem> {
        val wanted=ready[labels] ?: return ScreenText.exactMatches(items,labels)
        return items.filter { ScreenText.fold(it.text) in wanted }
    }
}
