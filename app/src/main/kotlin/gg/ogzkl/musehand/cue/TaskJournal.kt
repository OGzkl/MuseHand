package gg.ogzkl.musehand.cue

import android.content.Context
import android.os.SystemClock
import gg.ogzkl.musehand.R
import gg.ogzkl.musehand.core.command.RolloutStage
import gg.ogzkl.musehand.core.command.TaskAdvice
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.cue.EvidenceSummary
import gg.ogzkl.musehand.core.cue.FactKind
import gg.ogzkl.musehand.core.cue.GoalEvidenceLedger
import gg.ogzkl.musehand.core.cue.TaskStateMachine
import gg.ogzkl.musehand.core.cue.TurnIdentity
import gg.ogzkl.musehand.core.muse.CollectionProgress
import gg.ogzkl.musehand.core.muse.Interaction
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow

/** Only a lifecycle marker and a reason code survive process death. Never persist the conversation. */
internal class TaskJournal(private val context: Context) {
    private val app = context.applicationContext as? gg.ogzkl.musehand.MuseHandApp
    private val prefs = context.getSharedPreferences("task_outcome", Context.MODE_PRIVATE)
    private val saved = prefs.getString("state", null)
    @Volatile var listening = false
    @Volatile var noteListReached = false
    private var active = false
    val end = MutableStateFlow(if (saved == "active") TaskEnd.INTERRUPTED
        else TaskEnd.values().firstOrNull { it.name == saved })
    val dock = MutableStateFlow(false)
    val waiting = MutableStateFlow<Interaction?>(null)
    private var candidate: Interaction? = null
    @Volatile var stageProvider: (String) -> RolloutStage = { RolloutStage.ENABLED }
    @Volatile var shadowDiff: (String, String, String) -> Unit = { _, _, _ -> }
    private val localAdvice = TaskAdvice(
        enabled = { app?.evaluation?.capabilityEnabled(it) != false },
        stageProvider = { stageProvider(it) },
        onShadowDiff = { cap, before, after -> shadowDiff(cap, before, after) },
    )
    val advice: TaskAdvice? get() {
        val remote = InvocationContext.current.get()
        return if (remote == null || owns(remote)) localAdvice else null
    }
    private var searchOpenDigest: String? = null
    val stateMachine = TaskStateMachine()
    val evidence = GoalEvidenceLedger()
    private val taskSeq = AtomicLong(0L)
    private val turnSeq = AtomicLong(0L)
    @Volatile var currentTaskId = 0L
        private set
    @Volatile var currentTurnId = 0L
        private set
    @Volatile var currentIdentity: TurnIdentity = TurnIdentity()
        private set
    private var activePairingScope: String = ""
    private var pendingDeviceIntent = false
    private var progress = CollectionProgress()
    private var waitingSince = 0L

    @Synchronized fun reply(value: Interaction, turnId: Long = 0L) {
        if (isStaleTurn(turnId)) return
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

    @Synchronized fun closeDialogue(turnId: Long = 0L): Boolean {
        if (isStaleTurn(turnId)) return false
        val prompt = candidate ?: return false
        waiting.value = prompt
        waitingSince = SystemClock.elapsedRealtime()
        if (!active) end.value = TaskEnd.WAITING_INPUT
        return true
    }

    @Synchronized fun remainingWait() =
        (600000L - (SystemClock.elapsedRealtime() - waitingSince)).coerceAtLeast(0L)

    @Synchronized fun expire(prompt: Interaction) {
        if (waiting.value === prompt && remainingWait() == 0L) newTurn()
    }

    /**
     * Starts a fresh task or continues a waiting task within the SAME pairing scope (#01).
     * Never accidentally continues across a pairing switch, and always allocates a fresh [turnId]
     * while clearing stale dialogue flags in [stateMachine].
     */
    @Synchronized fun startDialogue(
        pairingScope: String = "",
        connectionGeneration: Long = 0L,
        callbackToken: Long = 0L,
    ): TurnIdentity {
        noteListReached = false
        val samePairing = pairingScope.isEmpty() || activePairingScope.isEmpty() || pairingScope == activePairingScope
        val resume = waiting.value != null && remainingWait() > 0L && samePairing
        val now = SystemClock.uptimeMillis()
        if (!resume) {
            newTurn()
            currentTaskId = taskSeq.incrementAndGet()
            currentTurnId = turnSeq.incrementAndGet()
            activePairingScope = pairingScope
            stateMachine.startTask(currentTaskId, now, currentTurnId)
        } else {
            currentTurnId = turnSeq.incrementAndGet()
            if (pairingScope.isNotEmpty()) activePairingScope = pairingScope
            stateMachine.startTurn(currentTaskId, currentTurnId, now)
        }
        waiting.value = null
        candidate = null
        end.value = null
        val identity = TurnIdentity(
            pairingScope = activePairingScope,
            connectionGeneration = connectionGeneration,
            taskId = currentTaskId,
            turnId = currentTurnId,
            callbackToken = callbackToken,
            continuing = resume,
            isolated = false,
        )
        currentIdentity = identity
        return identity
    }

    /** Backwards-compatible zero-arg delegate returning whether this turn continued a waiting task. */
    @Synchronized fun startDialogue(): Boolean = startDialogue(pairingScope = "").continuing

    /** True when a remote invocation matches the currently active local session & connection generation (#01). */
    @Synchronized fun matchesActiveSession(pairingScope: String, connectionGeneration: Long): Boolean {
        val id = currentIdentity
        val task = stateMachine.snapshot()
        if (!id.isValid || task.terminalReason != null || task.taskId != id.taskId ||
            task.turnId != id.turnId || !active && !listening && task.dialogueDone) return false
        if (id.pairingScope.isNotEmpty() && pairingScope.isNotEmpty() && id.pairingScope != pairingScope) return false
        if (id.connectionGeneration > 0L && connectionGeneration > 0L && id.connectionGeneration != connectionGeneration) return false
        return active || listening || task.state in setOf(
            TaskStateMachine.State.WAITING_REPLY,
            TaskStateMachine.State.EXECUTING,
            TaskStateMachine.State.VERIFYING,
        )
    }

    @Synchronized fun activeIdentity(scope: String, generation: Long): TurnIdentity? =
        currentIdentity.takeIf { matchesActiveSession(scope, generation) }

    @Synchronized fun owns(remote: InvocationContext): Boolean =
        !remote.isolated && remote.taskId == currentIdentity.taskId && remote.turnId == currentIdentity.turnId &&
            matchesActiveSession(remote.pairingScope, remote.connectionGeneration)

    @Synchronized fun collection(remote: InvocationContext) {
        val slice = remote.collectionSlice ?: return
        if (!active || !owns(remote) || !progress.hasCollectionIntent) return
        val added = progress.add(slice)
        publishCollection(added)
    }

    @Synchronized fun collection(scope: String, ids: List<String>, uncertain: Boolean) {
        if (!active) return
        publishCollection(progress.add(scope, ids, uncertain))
    }

    private fun publishCollection(added: Int) {
        if (!progress.isMissing() && progress.count > 0) {
            observeFact("collection", FactKind.RESULT_VISIBLE, "count=${progress.count}")
        } else if (progress.hasCollectionIntent) {
            evidence.markMissing("collection")
        }
        app?.evaluation?.collection(progress.count, added, progress.target, progress.uncertain)
    }

    @Synchronized fun countHint(): Pair<Int, Int?> = progress.count to progress.target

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
            localAdvice.reset()
            candidate = null
            waiting.value = null
            pendingDeviceIntent = false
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
        return (listOf(context.getString(reason.message)) + (extra - "search_open").map {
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
        localAdvice.goal(text, progress.target, continuing)
        val query = localAdvice.explicitQuery()
        val digest = query?.let(::queryDigest)
        if (digest != searchOpenDigest) {
            evidence.forget("search_open")
            searchOpenDigest = null
        }
        if (digest != null && SEARCH_OPEN.containsMatchIn(text) && !NO_OPEN.containsMatchIn(text)) {
            searchOpenDigest = digest
            evidence.require("search_open", setOf(FactKind.IDENTITY_CONFIRMED, FactKind.PAGE_OPENED))
        } else if (NO_OPEN.containsMatchIn(text)) {
            evidence.forget("search_open")
            searchOpenDigest = null
        }
        if (ROUTE_PATTERN.containsMatchIn(text)) {
            requested.add("route")
            evidence.require("route", setOf(FactKind.RESULT_VISIBLE))
        }
        if (QUOTE_PATTERN.containsMatchIn(text)) {
            requested.add("quote")
            evidence.require("quote", setOf(FactKind.RESULT_VISIBLE))
        }
        gg.ogzkl.musehand.core.command.NoteIntent.parse(text)?.let {
            if (it.readOnly) {
                requested.add("note_read")
                evidence.require("note_read", setOf(FactKind.RESULT_VISIBLE))
            } else {
                requested.add("note")
                // #04: Note edits MUST observe PERSISTED proof; screen reads / draft typing alone never satisfy it.
                evidence.require("note", setOf(FactKind.PERSISTED))
            }
        }
        if (progress.hasCollectionIntent) {
            evidence.require("collection", setOf(FactKind.RESULT_VISIBLE))
        }
        if (requested.isNotEmpty() || progress.hasCollectionIntent || DEVICE_INTENT_PATTERN.containsMatchIn(text)) {
            pendingDeviceIntent = true
        }
    }

    @Synchronized fun hasPendingDeviceIntent(): Boolean =
        pendingDeviceIntent || requested.isNotEmpty() || progress.hasCollectionIntent

    @Synchronized fun observe(signal: String?, kind: FactKind? = null) {
        if (!active || signal == null) return
        val effectiveKind = kind ?: when (signal) {
            "note" -> FactKind.PERSISTED
            else -> FactKind.RESULT_VISIBLE
        }
        observeFact(signal, effectiveKind)
    }

    /** Records a typed business fact into [evidence]; only verified facts mark goals satisfied (#04). */
    @Synchronized fun observeFact(goalKey: String, kind: FactKind, tag: String = ""): Boolean {
        if (!active) return false
        val now = SystemClock.uptimeMillis()
        val satisfied = evidence.recordFact(goalKey, kind, now, tag)
        if (satisfied) {
            seen.add(goalKey)
            stateMachine.onEvidence(now)
            app?.evaluation?.recordEvidence(goalKey, kind.name, now)
        }
        return satisfied
    }

    @Synchronized fun searchOpened(digest: String?): Boolean {
        if (digest == null || digest != searchOpenDigest) return false
        observeFact("search_open", FactKind.IDENTITY_CONFIRMED)
        return observeFact("search_open", FactKind.PAGE_OPENED)
    }

    /** Factual business evidence completeness. Never falsified by fast-close experiment flags (#32). */
    @Synchronized fun proven(): Boolean {
        if (!hasModeledGoals()) return false
        return evidence.isComplete() && missing().isEmpty()
    }

    /** Controls only whether proven evidence may accelerate early quiet close, never whether facts succeeded. */
    @Synchronized fun allowFastEvidenceFinish(): Boolean =
        app?.evaluation?.capabilityEnabled("evidence_finish") != false

    @Synchronized fun hasModeledGoals(): Boolean =
        evidence.hasModeledGoals() || requested.isNotEmpty() || progress.hasCollectionIntent

    @Synchronized fun hasConflictedOrUnknown(): Boolean = evidence.hasConflictedOrUnknown()

    @Synchronized fun evidenceSummary(): EvidenceSummary = evidence.summary()

    @Synchronized fun missing(): Set<String> {
        val missing = ((requested - seen) + evidence.missingGoals()).toMutableSet()
        if (progress.isMissing()) missing.add("collection")
        return missing
    }

    @Synchronized fun newTurn() {
        candidate = null
        waiting.value = null
        localAdvice.reset()
        searchOpenDigest = null
        evidence.reset()
        progress = CollectionProgress()
        requested.clear()
        seen.clear()
        pendingDeviceIntent = false
        if (!active) {
            end.value = null
            prefs.edit().remove("state").apply()
        }
    }

    @Synchronized fun clear() {
        active = false
        dock.value = false
        activePairingScope = ""
        currentIdentity = TurnIdentity()
        stateMachine.reset()
        newTurn()
    }

    private fun isStaleTurn(turnId: Long): Boolean =
        turnId != 0L && currentTurnId != 0L && turnId != currentTurnId

    companion object {
        private val SEARCH_OPEN = Regex("""(?:并|然后|再|后|，|,)\s*(?:点击进入|打开|进入)""")
        private val NO_OPEN = Regex("""(?:不要|别|不用|禁止|无需)\s*(?:点击|打开|进入)""")
        private val ROUTE_PATTERN = Regex("路线|导航|怎么走|公交换乘")
        private val QUOTE_PATTERN = Regex("价格|报价|比价|多少钱|最低价")
        private val WHITESPACE_PATTERN = Regex("""\s+""")
        private fun queryDigest(query: String): String =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(query.trim().replace(WHITESPACE_PATTERN, " ").toByteArray())
                .take(6).joinToString("") { "%02x".format(it) }

        private val DEVICE_INTENT_PATTERN =
            Regex("打开|点击|点一下|搜索|查一下|查看|查询|记录|记到|写入|保存|备忘|笔记|导航|路线|返回|主页|首页|截屏|截图|拍照|设置|发给|发送|切换|下滑|上滑|滚动")
    }
}