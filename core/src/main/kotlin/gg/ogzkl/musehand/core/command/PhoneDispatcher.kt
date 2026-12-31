// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.command.ActionResults.Companion.fail
import gg.ogzkl.musehand.core.link.GadgetTools
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.link.LinkResult
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

/**
 * Carries out Muse's `phone.*`, `camera.capture` and `device.health` calls on [phone], one at a time in arrival
 * order, and answers with the iPhone's result shapes. `device.guide` is answered by the session itself.
 */
class PhoneDispatcher(
    phone: PhoneActions,
    private val clock: Clock,
    private val owner: () -> OwnerPolicy = { OwnerPolicy() },
    museConnected: () -> Boolean = { true },
    upload: suspend (ByteArray) -> String? = { null },
    private val listener: CommandListener = CommandListener.None,
    val trace: CommandTrace = CommandTrace(),
    private val gate: CommandGate = CommandGate(),
    private val preparation: Preparation? = null,
    private val awaitOwner: (suspend () -> Boolean)? = null,
    private val onHandoff: (() -> Unit)? = null,
) {
    private val device = phone; private val isMuseConnected = museConnected; private class StalePage : RuntimeException()
    private var allowPreview = false; private val reads = ReadPolicy(device, clock, preparation)
    private var readMs = 0L; private var screenReads = 0; private var settleMs = 0L; private var uploadMs = 0L
    private var capture = CaptureStats(); private var steps = emptyList<Long>()
    private val operations = Operations(nowMs = clock::nowMs); private var active: Operations.Entry? = null
    private var epoch = 0L; private var inspected: Triple<String?, Int, Long>? = null
    private fun stamp() = Triple(device.activePackage(), device.windowId(), if (device.strictFreshness) device.lastEventMs() else 0L)
    private val pendingSync = java.util.concurrent.atomic.AtomicBoolean(false)
    private val syncVersion = java.util.concurrent.atomic.AtomicLong()
    private val steeringVersion = java.util.concurrent.atomic.AtomicLong(0L)
    private val steered = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var screenLocked = false
    private var steeringAtStart = 0L; private var touchAtStart = 0L; private var lastScreen: ScreenSnapshot? = null
    private var proofStamp: List<Long>? = null
    private var proofAt = 0L
    private fun proofKey() = listOf(device.windowId().toLong(),device.inputEpoch(),device.touchEpoch(),device.rotation().toLong(),device.lastEventMs())
    private var hadImage = false; private val isolation = SessionIsolation()
    private class SubmitBlocked(val verdict: SubmitVerdict.Blocked) : Exception()

    fun steeringRevision(): Long = steeringVersion.get()
    fun markReplyLost(scope: String, operationId: String) = operations.markReplyLost(scope, operationId)
    fun requireResync() { preparation?.cancel(); pendingSync.set(true) }
    fun steer() { steeringVersion.incrementAndGet(); steered.set(true); device.taskAdvice?.clearDeclined(); requireResync(); stopAll() }
    fun onScreenLocked() { screenLocked = true; requireResync(); stopAll() }
    fun onScreenUnlocked() { screenLocked = false }
    fun onTaskChanged(taskId: Long) { device.taskAdvice?.bindTask(taskId); if (isolation.onTask(taskId)) { device.taskAdvice?.clearDeclined(); preparation?.cancel(); reads.reset(); resetObservations() } }
    fun onConnectionChanged(gen: Long) { if (isolation.onConnection(gen) && operations.hasUncertainMutations(isolation.lastScope)) requireResync() }
    private fun checkTouch() { if (device.touchEpoch() != touchAtStart) throw HumanRequired("owner_touch") }

    private fun resetObservations() {
        verificationMemory.clear(); screens.icons = null; frames.clear(); history.clear(); results.clearDsl()
        results.feedback.reset(); results.navigation.clear(); results.regions.clear(); results.hints.reset()
        (device as? PageObserver)?.forget()
    }

    private suspend fun resync(command: String): JsonObject {
        resetObservations()
        notAllowed("phone.screen")?.let { return it }
        val read = screens.screen(Params(JsonObject(mapOf("include_image" to JsonPrimitive(false),
            "upload" to JsonPrimitive(false), "ocr" to JsonPrimitive(false)))))
        val payload = read["payload"] as? JsonObject ?: return read
        checkTouch()
        if (epoch != gate.generation || "observation_id" !in payload || payload["tree_complete"] != JsonPrimitive(true))
            return fail("resync incomplete; read screen again")
        pendingSync.set(false); syncVersion.incrementAndGet()
        val steerExtra = if (steered.getAndSet(false)) mapOf("steering_realigned" to JsonPrimitive(true), "steering_revision" to JsonPrimitive(steeringVersion.get())) else emptyMap()
        val fresh = JsonObject(payload + mapOf("resynced" to JsonPrimitive(true), "require_replan" to JsonPrimitive(true), "previous_actions_invalid" to JsonPrimitive(true)) + steerExtra)
        return if (command == "phone.screen") LinkResult.ok(fresh) else fail("resynced; command not executed, replan", fresh)
    }

    private fun guardWindow() {
        if (onHandoff != null && ScreenSafety.privateWindow(device.visiblePackages(), device.activePackage()))
            throw HumanRequired("private_window")
    }

    private suspend fun checkPermit() {
        val v = ExecutionPermit.checkBeforeInput(PermitState(owner().paused, device.touchEpoch(), touchAtStart,
            steeringVersion.get(), steeringAtStart, screenLocked, isMuseConnected(), gate.generation, epoch, coroutineContext.isActive))
        if (v is PermitVerdict.Denied) {
            device.diagnostics?.mark("permit_denied", v.reason)
            if (v.requiresHuman) throw HumanRequired(v.reason) else throw InputStopped()
        }
    }

    private suspend fun beforeInput() {
        checkPermit()
        val entry = active ?: throw InputStopped()
        if (notAllowed(entry.command) != null) throw InputStopped()
        guardWindow()
        if (onHandoff != null && inspected != stamp()) {
            if (entry.command == "phone.tap") throw InputStopped()
            if (entry.command !in setOf("phone.home", "phone.back", "phone.open") &&
                (phone.snapshot() == null || inspected != stamp())) throw InputStopped()
            checkPermit()
            if (notAllowed(entry.command) != null) throw InputStopped()
        }
        checkPermit()
        (device as? PageObserver)?.inputStarting(); device.controlLight(true)
        entry.attempted = true; InvocationContext.current.get()?.attempted = true
    }

    private val phone: PhoneActions = object : CheckedInputs(device, ::beforeInput) {
        override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String? {
            checkTouch(); val snap = lastScreen
            if (active?.command == "phone.tap" && (device as? PageObserver)?.accepts(target) == false) throw StalePage()
            if (target != null && snap != null) { ConsistencyAudit.check(this, frames, snap, target, results.feedback.retrying(), hadImage); hadImage = false }
            if (snap != null && ConfirmSnapshot.guardYellowTap(device, snap, target) { epoch == gate.generation && !owner().paused }) {
                touchAtStart = device.touchEpoch(); inspected = stamp()
            }
            if (snap != null && !results.feedback.allowTap(snap, target, x, y)) throw DuplicateSubmit()
            return super.tap(x, y, kind, target)
        }
        override suspend fun enter(field: TextField): String? {
            (SubmitGuard.checkEnter(device, field, lastScreen) as? SubmitVerdict.Blocked)?.let { SubmitGuard.recordBlocked(device, it); throw SubmitBlocked(it) }
            return super.enter(field)
        }
        override suspend fun snapshot(): ScreenSnapshot? {
            val start = clock.nowMs(); guardWindow(); val before = stamp(); val key = proofKey(); screenReads++
            val snap = try { (if (allowPreview && screenReads == 1 && !pendingSync.get()) device.preview() else null) ?: device.snapshot() } finally { readMs += clock.nowMs() - start }
            if (onHandoff != null && snap != null) { snap.checkSafety(); inspected = before.takeIf { !snap.incomplete && before == stamp() } }
            proofStamp = key.takeIf { key == proofKey() }; proofAt = clock.nowMs()
            lastScreen = snap; return snap
        }
        override suspend fun focusedField(): TextField? {
            guardWindow()
            return device.focusedField()?.also { if (onHandoff != null && it.password) throw HumanRequired("password_field") }
        }
        override suspend fun screenshot(request: ShotRequest): Screenshot { guardWindow(); return capture.capture(device, request, clock) }
    }
    private class DuplicateSubmit : Exception()

    private val frames = VisualFrame(this.phone, clock, gate, owner)
    private val history = DeltaHistory(clock)
    private val results = ActionResults(this.phone, clock, owner, frames, history) { settleMs += it }
    private var foldCache = ScreenText.FoldCache(enabled = false)
    private val actions = ActionCommands(this.phone, clock, results, owner, frames) { _, items, label -> foldCache.exactMatches(items, listOf(label)) }
    private val typing = TypeCommand(this.phone, clock, results, actions)
    private val screens = ScreenCommands(this.phone, results, owner, museConnected, frames, clock, history, trace) { bytes ->
        val start = clock.nowMs(); try { upload(bytes) } finally { uploadMs += clock.nowMs() - start }
    }
    private val policy = ExecutionPolicy(this.phone, owner, ::requireResync)
    private val verificationMemory = VerificationMemory()
    private val router = MuseCommandRouter(this.phone, clock, owner, screens, actions, typing, results, frames,
        plan = { PlanCommand(this.phone, clock, owner, operations, results, listener, ::checkTouch, preparation, verificationMemory, epoch) { steps = it } },
        active = { active })
    @Volatile private var running: Deferred<JsonObject>? = null
    @Volatile private var stopping = false

    suspend fun handle(command: String, params: JsonObject) = handlePaired("local", command, params)

    suspend fun handlePaired(scope: String, command: String, params: JsonObject): JsonObject {
        if (command == "device.health") return screens.health()
        if (command !in GadgetTools.names) return fail("unknown command: $command")
        val generation = gate.generation
        if (command !in GadgetTools.mutations && command != "phone.operation")
            return dispatch(command, params, null, generation, scope)
        notAllowed(command)?.let { return JsonObject(it + ("payload" to JsonObject(mapOf(
            "delivery" to JsonPrimitive("not_sent"), "status" to JsonPrimitive("blocked"))))) }
        val ctx = InvocationContext.current.get()
        val idSource = if (ctx?.idGenerated == true || "operation_id" !in params) IdSource.CONNECTION_SCOPED else IdSource.EXPLICIT
        val connGen = ctx?.connectionGeneration?.takeIf { it > 0L } ?: isolation.connectionGeneration()
        var cached: JsonObject? = null
        val op = operations.begin(scope, command, params, idSource, connGen, highRisk = false) { cached = it }
            ?: return checkNotNull(cached)
        try {
            return checkNotNull(op.finish(dispatch(command, params, op, generation, scope))).also { syncCtx(ctx, op) }
        } finally {
            if (op.state == "in_flight") op.finish(null)
            syncCtx(ctx, op)
        }
    }

    private fun syncCtx(ctx: InvocationContext?, op: Operations.Entry) {
        if (ctx != null) ctx.executionState = when (op.state) {
            "verified" -> "verified"; "delivered" -> "delivered"; "unknown" -> "attempted_unknown"
            else -> if (op.attempted) "attempted_unknown" else "not_executed"
        }
    }

    private suspend fun dispatch(command: String, params: JsonObject, op: Operations.Entry?, generation: Long, scope: String): JsonObject {
        val arrived = clock.nowMs(); val version = syncVersion.get(); val steering = steeringVersion.get(); val touch = device.touchEpoch()
        val ticket = gate.reserve(CommandLimits.queueLimitMs(GadgetTools.timeoutSeconds(command), command))
        var enteredExecute = false
        return try {
            listener.tracked(command, params) { record ->
                enteredExecute = true
                execute(command, params, op, generation, scope, arrived, version, steering, touch, ticket, record)
            }
        } catch (t: Throwable) {
            if (!enteredExecute) gate.cancel(ticket)
            throw t
        }
    }

    private suspend fun execute(command: String, params: JsonObject, op: Operations.Entry?, generation: Long,
        scope: String, arrived: Long, version: Long, steering: Long, touch: Long, ticket: CommandGate.Ticket,
        record: (CommandTrace.Entry) -> Unit): JsonObject {
        if (!gate.enter(ticket)) {
            return done(record, command, arrived, fail("another phone action is still running (queue timeout)"))
        }
        try {
            val queue = clock.nowMs() - arrived
            steeringAtStart = steering; touchAtStart = touch; lastScreen = null
            active = op; device.diagnostics?.reset(generation)
            GadgetTools.timeoutSeconds(command)?.let { device.diagnostics?.responseDeadline = arrived + (it * 1000).toLong() - 2000 }
            InvocationContext.current.get()?.let { ctx ->
                if (ctx.taskId > 0L || ctx.turnId > 0L) device.taskAdvice?.bindTask(ctx.taskId, ctx.turnId)
            }
            device.taskAdvice?.begin(command, device.diagnostics, params)
            val scopeChanged = isolation.observeScope(scope, allowInitialPreview = command == "phone.screen" && !pendingSync.get())
            if (scopeChanged || pendingSync.get()) reads.reset()
            if (scopeChanged) { preparation?.cancel(); resetObservations() }
            preparation?.arrive(command, device.diagnostics, generation, touchAtStart)
            foldCache = ScreenText.FoldCache(preparation?.textCacheEnabled() ?: true)
            results.foldCache = foldCache
            results.response = Params(params); results.compiled = preparation?.compile(results.response)
            results.messageStart = device.messageSequence(); results.feedback.begin(command, params, clock.nowMs())
            inspected = null; epoch = generation
            readMs = 0; screenReads = 0; settleMs = 0; capture = CaptureStats(); uploadMs = 0; steps = emptyList()
            if (command != "phone.screen" || params.isNotEmpty() || pendingSync.get()) screens.icons = null
            allowPreview = reads.prepare(command, params, pendingSync.get(), screens)

            if (command == "phone.read_list") device.diagnostics?.mark("plan_param_digest", AdviceSignature.list(params))
            val result = try {
                hadImage = command in setOf("phone.tap", "phone.type", "phone.run") && frames.hasFreshImage()
                if (steering != steeringVersion.get()) fail("interrupted by user steering", mapOf("steering_interrupted" to JsonPrimitive(true), "steering_revision" to JsonPrimitive(steeringVersion.get())))
                else if (screenLocked) fail("input stopped by owner or session change")
                else if (generation != gate.generation || version != syncVersion.get()) fail("stale command")
                else notAllowed(command) ?: stoppable {
                    if (!(command in setOf("phone.tap", "phone.highlight") && "frame_id" in params) &&
                        !(command in setOf("phone.tap", "phone.type", "phone.highlight") && "observation_id" in params))
                        frames.clear(keepSignature = command in setOf("phone.swipe", "phone.key", "phone.back", "phone.home", "phone.open"))
                    checkTouch(); guardWindow()
                    if (pendingSync.get() && command != "phone.operation") resync(command) else {
                        listener.progress(command, 0, 0)
                        router.perform(command, Params(params), arrived).also { response ->
                            checkTouch()
                            if (response["ok"] == JsonPrimitive(true) && epoch == gate.generation) {
                                lastScreen?.let(owner()::readable)?.takeIf { s ->
                                    proofStamp == proofKey() && clock.nowMs()-proofAt in 0L..750L &&
                                        s.packageName == device.activePackage() && !s.isLoading() &&
                                        (s.activeWindow == null || s.activeWindow == device.windowId()) &&
                                        response["payload"]?.jsonObject?.get("settled") != JsonPrimitive(false)
                                }?.let { s -> device.taskAdvice?.let { advice ->
                                    if (command in setOf("phone.screen","phone.wait")) advice.pendingWrite.verify(s, device, clock.nowMs(), advice)
                                    advice.readback(s, clock.nowMs(), device.diagnostics)
                                } }
                            }
                            if (command == "phone.tap" || command == "phone.run" || command == "phone.type") {
                                lastScreen?.let { snap ->
                                    if (SearchRegion.rating(snap)) device.diagnostics?.mark("rating_dialog", true)
                                    device.taskAdvice?.searchFeedback(snap, device, clock.nowMs())
                                }
                            }
                            if (command == "phone.run" || command == "phone.screen" || command == "phone.swipe")
                                device.taskAdvice?.result(command, response["payload"] as? JsonObject,
                                    (response["payload"] as? JsonObject)?.get("package")?.let { (it as? JsonPrimitive)?.content }
                                        ?: device.activePackage(), clock.nowMs(), device.diagnostics)
                        }
                    }
                }
            } catch (declined: OwnerDeclined) {
                frames.clear(); history.clear()
                val extra = mapOf("owner_declined" to JsonPrimitive(true), "risk_tier" to JsonPrimitive("yellow"),
                    "next" to JsonPrimitive("ask_owner_or_adjust_plan")) +
                    if (declined.alreadyDeclined) mapOf("already_declined" to JsonPrimitive(true)) else emptyMap()
                fail("owner declined sensitive action", extra)
            } catch (blocked: SubmitBlocked) { frames.clear(); history.clear(); fail(SubmitGuard.blockedError(blocked.verdict), SubmitGuard.blockedFields(blocked.verdict, "enter"))
            } catch (_: DuplicateSubmit) {
                preparation?.tripCapability("single_advice", SafetyTripReason.DUPLICATE_WRITE)
                frames.clear(); history.clear()
                fail("duplicate submit; verify previous result", mapOf("next" to JsonPrimitive("verify_only_do_not_resubmit"), "loop_warning" to JsonPrimitive("duplicate_submit")))
            } catch (conflict: AuditBlocked) { frames.clear(); history.clear(); conflict.result()
            } catch (_: StalePage) { ActionRecovery.staleObservationReply(this.phone, clock, owner, frames, results)
            } catch (_: InputStopped) { ConfirmSnapshot.reverifyFailure(device.diagnostics) ?: fail("input stopped by owner or session change") }

            SubmitGuard.tripIfBlocked(device.diagnostics, preparation)
            val response = reads.finished(command, result, generation == gate.generation, params)
            device.diagnostics?.mark("input_attempted", op?.attempted == true)
            device.diagnostics?.let { diag -> if (diag.snapshot().containsKey("local_flow")) diag.mark("local_total_ms", clock.nowMs() - arrived) }
            device.diagnostics?.mark("generation_changed", generation != gate.generation)
            val success = result["ok"] == JsonPrimitive(true) && generation == gate.generation && !owner().paused && device.touchEpoch() == touchAtStart
            results.hints.completed(command,arrived,clock.nowMs(),device,success)
            preparation?.finish(success)
            if (success) preparation?.prepare(lastScreen?.let(owner()::readable), generation, touchAtStart)
            val needsFollowup = ObservationFeedback.needsFollowup(command, response)
            (device as? PageObserver)?.completed(command, result["ok"] == JsonPrimitive(true), op?.attempted == true, needsFollowup)
            return done(record, command, arrived, response, queue)
        } finally {
            ExecutionPermit.runIsolatedCleanup(
                { if (op?.attempted == true) device.controlLight(false, generation != gate.generation) },
                { foldCache.clear(); results.foldCache = null },
                { lastScreen = null; results.compiled = null; active = null },
                { gate.leave() },
            )
        }
    }

    /** The owner pressed Stop: the running command ends and the waiting ones are dropped. */
    fun stopAll() { preparation?.cancel(); device.controlLight(false, immediate = true); stopping = true; gate.expireAll(); running?.cancel() }

    /** Muse went away: cancel running work and drop queued waiters (#05). */
    fun museGone() { stopping = true; preparation?.cancel(); gate.expireAll(); running?.cancel(); device.controlLight(false, immediate = true) }

    private fun done(record: (CommandTrace.Entry) -> Unit, command: String, arrived: Long, result: JsonObject, queue: Long? = null): JsonObject {
        val entry = recordResult(result, command, arrived, clock.nowMs(), queue, trace, readMs, settleMs,
            capture.imageMs, uploadMs, steps, capture.visionMs, screenReads, capture.captures, capture.encodes, capture.imageBytes, device.diagnostics?.snapshot().orEmpty())
        record(entry); return result
    }

    private fun notAllowed(command: String) = policy.notAllowed(command)

    private suspend fun stoppable(work: suspend () -> JsonObject): JsonObject = coroutineScope {
        stopping = false; val job = async {
            try { work() } catch (risk: HumanRequired) {
                requireResync(); resetObservations()
                ownerHandoff(risk, device, gate, owner, awaitOwner, onHandoff, clock)
            }
        }; running = job
        try { job.await() } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive || !stopping) throw e
            if (steeringAtStart != steeringVersion.get()) fail("interrupted by user steering", mapOf("steering_interrupted" to JsonPrimitive(true), "steering_revision" to JsonPrimitive(steeringVersion.get())))
            else if (pendingSync.get() && device.touchEpoch() != touchAtStart) fail("human_required", mapOf("requires_human" to JsonPrimitive(true)))
            else fail("stopped by the owner")
        } finally { running = null }
    }

    companion object { const val NOT_READY = "Android not ready: turn on MuseHand in Settings > Accessibility" }
}
