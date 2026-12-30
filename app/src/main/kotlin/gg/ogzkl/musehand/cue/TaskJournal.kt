package gg.ogzkl.musehand.cue

import android.content.Context
import gg.ogzkl.musehand.core.muse.Interaction
import gg.ogzkl.musehand.core.muse.CollectionProgress
import gg.ogzkl.musehand.R
import kotlinx.coroutines.flow.MutableStateFlow

/** Only a lifecycle marker and a reason code survive process death. Never persist the conversation. */
internal class TaskJournal(private val context: Context) {
    private val app = context.applicationContext as? gg.ogzkl.musehand.MuseHandApp
    private val prefs = context.getSharedPreferences("task_outcome", Context.MODE_PRIVATE)
    private val saved = prefs.getString("state", null)
    @Volatile var listening=false
    private var active = false
    val end = MutableStateFlow(if (saved == "active") TaskEnd.INTERRUPTED
        else TaskEnd.values().firstOrNull { it.name == saved })
    val dock = MutableStateFlow(false)
    val waiting = MutableStateFlow<Interaction?>(null)
    private var candidate: Interaction? = null
    val advice = gg.ogzkl.musehand.core.command.TaskAdvice { app?.evaluation?.capabilityEnabled(it) != false }
    val stateMachine = gg.ogzkl.musehand.core.cue.TaskStateMachine()
    private val taskSeq = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile var currentTaskId = 0L
        private set
    private var progress = CollectionProgress()
    private var waitingSince = 0L

    @Synchronized fun reply(value: Interaction) {
        val prior = candidate
        candidate = when {
            prior != null && value.widget && value.text.isBlank() -> prior.copy(widget = true)
            prior?.kind == "choice" && value.kind == null ->
                Interaction.parse(prior.text.takeLast(800) + "\n" + value.text)
                    .takeIf { it.options.size > prior.options.size }?.copy(widget = prior.widget)
            else -> value.takeIf { it.kind != null }
        }
    }
    @Synchronized fun commandStarted() { candidate = null; waiting.value = null }
    @Synchronized fun awaiting() = candidate != null
    @Synchronized fun closeDialogue(): Boolean {
        val prompt = candidate ?: return false
        waiting.value = prompt
        waitingSince = android.os.SystemClock.elapsedRealtime()
        if (!active) end.value = TaskEnd.WAITING_INPUT
        return true
    }
    @Synchronized fun remainingWait() =
        (600000L - (android.os.SystemClock.elapsedRealtime() - waitingSince)).coerceAtLeast(0L)

    @Synchronized fun expire(prompt: Interaction) {
        if (waiting.value === prompt && remainingWait() == 0L) newTurn()
    }

    @Synchronized fun startDialogue(): Boolean {
        val resume = waiting.value != null && remainingWait() > 0L
        if (!resume) {
            newTurn()
            currentTaskId = taskSeq.incrementAndGet()
            stateMachine.startTask(currentTaskId, android.os.SystemClock.uptimeMillis())
        }
        waiting.value = null
        candidate = null
        end.value = null
        return resume
    }
    @Synchronized fun collection(scope: String, ids: List<String>, uncertain: Boolean) {
        if (!active) return
        val added = progress.add(scope, ids, uncertain)
        app?.evaluation?.collection(progress.count, added, progress.target, progress.uncertain)
    }
    @Synchronized fun countHint(): Pair<Int,Int?> = progress.count to progress.target

    @Synchronized fun begin() {
        app?.evaluation?.begin()
        active = true
        prefs.edit().putString("state", "active").apply()
        end.value = null
        dock.value = false
    }

    @Synchronized fun finish(reason: TaskEnd) {
        if (!active) return
        if (reason != TaskEnd.WAITING_INPUT) {
            advice.reset()
            candidate = null
            waiting.value = null
        }
        app?.evaluation?.finish(reason.name)
        active = false
        prefs.edit().putString("state", reason.name).apply()
        end.value = reason
        if (reason != TaskEnd.WAITING_INPUT && app != null && app.prefs.agreed.value && app.pairing.paired.value)
            app.chat.add(message(reason), notice = true)
        dock.value = true
    }

    fun message(reason: TaskEnd): String {
        val extra = if (reason == TaskEnd.PARTIAL || reason == TaskEnd.UNVERIFIED) missing() else emptySet()
        return (listOf(context.getString(reason.message)) + extra.map {
            context.getString(when (it) {
                "quote" -> R.string.no_quote
                "route" -> R.string.no_route
                "collection" -> R.string.no_collection
                "note_read" -> R.string.no_note_read
                else -> R.string.no_note
            })
        }).joinToString(" ")
    }

    private val requested = mutableSetOf<String>()
    private val seen = mutableSetOf<String>()
    @Synchronized fun goals(text: String, continuing: Boolean = false) {
        progress.goal(text)
        advice.goal(text, progress.target, continuing)
        if (Regex("路线|导航|怎么走|公交换乘").containsMatchIn(text)) requested.add("route")
        if (Regex("价格|报价|比价|多少钱|最低价").containsMatchIn(text)) requested.add("quote")
        gg.ogzkl.musehand.core.command.NoteIntent.parse(text)?.let {
            requested.add(if (it.readOnly) "note_read" else "note")
        }
    }

    @Synchronized fun observe(signal: String?) {
        if (active && signal != null) seen.add(signal)
    }

    @Synchronized fun proven() = app?.evaluation?.capabilityEnabled("evidence_finish")!=false && requested.isNotEmpty() && missing().isEmpty()

    @Synchronized fun missing(): Set<String> {
        val missing = (requested - seen).toMutableSet()
        // #10: Zero collected evidence MUST still mark collection missing when collection intent is active.
        if (progress.isMissing()) missing.add("collection")
        return missing
    }

    @Synchronized fun newTurn() {
        candidate = null
        waiting.value = null
        advice.reset()
        progress = CollectionProgress()
        requested.clear()
        seen.clear()
        if (!active) {
            end.value = null
            prefs.edit().remove("state").apply()
        }
    }

    @Synchronized fun clear() {
        active = false
        dock.value = false
        newTurn()
    }
}
