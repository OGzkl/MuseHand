package gg.ogzkl.musehand.a11y

import android.os.SystemClock
import gg.ogzkl.musehand.core.command.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock

internal class ObservationBuffer(
    private val base: PhoneActions,
    private val eligible: () -> Boolean,
    private val generation: () -> Long,
    private val allowed: (String) -> Boolean,
    private val report: (String, PageState?, Long) -> Unit = { _, _, _ -> },
    private val serviceEvents: () -> StateFlow<Long>? = { PilotAccessibilityService.current?.changes },
    private val refresh: () -> Unit = { PilotAccessibilityService.current?.freshWindowState() },
    private val confirmingAction: () -> Boolean = { PilotAccessibilityService.current?.actionGuard?.active == true },
    private val tieredEnabled: () -> Boolean = { false },
    private val speculative: (suspend (() -> Boolean) -> ScreenSnapshot?)? = null,
) : PhoneActions by base, PageObserver {
    private val budget = ObservationBudget()
    private val sampleSeq = AtomicLong(0L)

    private suspend fun prefetch(): ScreenSnapshot? {
        val reader = speculative ?: return base.snapshot()
        val deadline = now() + 450
        val job = currentCoroutineContext()[Job]
        return reader { foreground.get() > 0 || now() >= deadline || job?.isActive == false }
    }

    private data class Stamp(
        val pkg: String,
        val window: Int,
        val rotation: Int,
        val touch: Long,
        val generation: Long,
        val event: Long,
        val visible: Set<String>,
        val inputEpoch: Long,
    )

    private data class Entry(
        val stamp: Stamp,
        val snapshot: ScreenSnapshot,
        val state: PageState,
        val sampleId: Long,
        val source: SnapshotSource,
        val costMs: Long = 0L,
    )

    private fun lifetime(e: Entry): Long {
        val s = e.snapshot
        if (!tieredEnabled() || !e.state.stable || !budget.hasPositiveNetBenefit()) return e.state.ttl
        if (s.incomplete || s.protectedContent || s.visualFallbackSuggested ||
            s.items.any { it.guardedClick || it.editable || it.dialogPart != null }) return minOf(450L, e.state.ttl)
        return when {
            s.items.any { it.role in setOf("WebView", "SurfaceView", "TextureView", "ProgressBar") } -> 600L
            s.items.any { it.scrollable || it.listKey != null } -> 1400L
            else -> maxOf(2300L, e.state.ttl)
        }
    }

    private val timeline = PageTimeline()
    private var slot: Entry? = null
    private var listeningSlot: Entry? = null
    private var read: Entry? = null
    private var published: Entry? = null
    private var lastObservation: ObservedSnapshot? = null
    private var lastStamp: Stamp? = null
    private var pixels: IntArray? = null
    private var session = 0L
    private var revision = 0L
    private var windowOpen = false
    private var windowDeadline = 0L
    private var sampleBy = 0L
    private var windowSamples = 0
    private var windowMaxSamples = DEFAULT_WINDOW_SAMPLES
    private var lateRefreshAllowed = false
    private var pausedAfterSettled = false
    private var suppressedMetadataStamp: Stamp? = null
    private var lastCommandAtMs = 0L
    private var emaIntervalMs = 2000L
    private val foregroundCosts = linkedMapOf<Triple<String?, Int, PageDynamics>, Long>()
    private fun estimate(entry: Entry, verifyMs: Long): Long {
        val key = Triple(entry.snapshot.packageName, entry.stamp.window, PageDynamics.classify(entry.snapshot))
        val baseline = foregroundCosts[key] ?: return 0L
        return (baseline - verifyMs).coerceAtLeast(0L).also { diagnostics?.mark("preview_estimated_saved_ms", it) }
    }
    private val windowWake = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private val foreground = AtomicInteger()
    private val snapshotLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var running = false

    internal fun budgetMetrics(): PrepMetrics = budget.metrics()
    internal fun hasPositiveNetBenefit(minSamples: Int = 3): Boolean = budget.hasPositiveNetBenefit(minSamples)
    internal fun shouldThrottlePrefetch(minSamples: Int = 3): Boolean = budget.shouldThrottlePrefetch(minSamples)

    private fun accountEvictedSlots() {
        slot?.let { budget.recordInvalidation(0L) }
        listeningSlot?.let { budget.recordInvalidation(0L) }
    }

    @Synchronized override fun inputStarting() {
        accountEvictedSlots()
        read = null
        slot = null
        listeningSlot = null
        published = null
        pixels = null
        lastObservation = null
        revision++
    }

    @Synchronized override fun forget() {
        accountEvictedSlots()
        revision++
        slot = null
        listeningSlot = null
        pixels = null
        published = null
        read = null
        lastObservation = null
        timeline.invalidate()
    }

    @Synchronized override fun onDisconnected() {
        clear(false)
    }

    @Synchronized override fun latestObservation(): ObservedSnapshot? = lastObservation

    private fun now() = SystemClock.uptimeMillis()

    private fun buildObserved(
        entry: Entry,
        readStart: Long,
        readEnd: Long,
        after: Stamp,
        source: SnapshotSource,
        detached: Boolean,
    ): ObservedSnapshot = ObservedSnapshot(
        snap = entry.snapshot,
        readStart = readStart,
        readEnd = readEnd,
        eventBefore = entry.stamp.event,
        eventAfter = after.event,
        pkg = entry.snapshot.packageName,
        visible = entry.snapshot.visiblePackages,
        windowBefore = entry.stamp.window,
        windowAfter = after.window,
        rotationBefore = entry.stamp.rotation,
        rotationAfter = after.rotation,
        touchBefore = entry.stamp.touch,
        touchAfter = after.touch,
        structural = TreeSignature.structural(entry.snapshot),
        sampleId = entry.sampleId,
        pageVersion = entry.state.version,
        generation = entry.stamp.generation,
        inputEpochBefore = entry.stamp.inputEpoch,
        inputEpochAfter = after.inputEpoch,
        source = source,
        detached = detached,
    )

    @Synchronized internal fun openWindow(
        reason: String,
        maxSamples: Int = DEFAULT_WINDOW_SAMPLES,
        budgetMs: Long = DEFAULT_WINDOW_BUDGET_MS,
    ) {
        if (budget.shouldThrottlePrefetch()) {
            diagnostics?.mark("preview_throttled", true)
            return
        }
        windowOpen = true
        pausedAfterSettled = false
        windowSamples = 0
        windowMaxSamples = maxSamples.coerceIn(1, 4)
        windowDeadline = now() + budgetMs
        sampleBy = now() + 550L
        suppressedMetadataStamp = null
        report("window_open", null, windowMaxSamples.toLong())
        windowWake.trySend(Unit)
    }

    @Synchronized private fun closeWindow(reason: String, afterSettled: Boolean = false) {
        val wasOpen = windowOpen
        windowOpen = false
        if (afterSettled) pausedAfterSettled = true
        if (wasOpen) report("window_close", null, windowSamples.toLong())
    }

    private fun rawStamp(): Stamp? {
        refresh()
        val pkg = base.activePackage() ?: return null
        val visible = base.visiblePackages().toSet()
        if (pkg !in visible || visible.any { !allowed(it) } || ScreenSafety.privateWindow(visible, pkg)) return null
        val w = base.windowId()
        if (w < 0) return null
        return Stamp(pkg, w, base.rotation(), base.touchEpoch(), generation(), base.lastEventMs(), visible, base.inputEpoch())
    }

    private fun stamp(): Stamp? {
        if (!running || !eligible() || confirmingAction()) return null
        return rawStamp()
    }

    /** Zero-side-effect foreground snapshot prewarm during the voice/text sending window. */
    suspend fun warmListening() {
        if (confirmingAction() || budget.shouldThrottlePrefetch()) return
        val key = rawStamp() ?: return
        if (!budget.allows(now()) || !snapshotLock.tryLock()) return
        val start = now()
        val snap = try { prefetch() } finally {
            snapshotLock.unlock()
            budget.recordPrepCost((now() - start).coerceAtLeast(0L))
        } ?: return
        val cost = (now() - start).coerceAtLeast(0L)
        if (confirmingAction()) {
            budget.recordInvalidation(0L)
            return
        }
        if (snap.incomplete || snap.protectedContent || snap.items.isEmpty() || snap.keyboardVisible || snap.isLoading() ||
            snap.visualFallbackSuggested || snap.items.any { it.isActiveInput() || it.dialogPart != null } ||
            snap.packageName != key.pkg || ScreenSafety.privateWindow(snap.visiblePackages, snap.packageName) ||
            ScreenSafety.risky(snap.items)) {
            budget.recordInvalidation(0L)
            return
        }
        val afterKey = rawStamp() ?: run { budget.recordInvalidation(0L); return }
        if (afterKey != key) {
            budget.recordInvalidation(0L)
            return
        }
        val at = now()
        val sid = sampleSeq.incrementAndGet()
        val detachedSnap = snap.detached()
        val state = PageState(
            version = 0L,
            change = "listening_warm",
            nodes = detachedSnap.items.size,
            changed = 0,
            stable = true,
            loading = false,
            popup = detachedSnap.items.any { it.dialogPart != null },
            keyboard = detachedSnap.keyboardVisible,
            ttl = LISTENING_WARM_TTL_MS,
            at = at,
            sampleId = sid,
            windowId = key.window,
            rotation = key.rotation,
            touchEpoch = key.touch,
            inputEpoch = key.inputEpoch,
        )
        synchronized(this) {
            if (!running) {
                listeningSlot?.let { budget.recordInvalidation(0L) }
                listeningSlot = Entry(key, detachedSnap, state, sid, SnapshotSource.PREVIEW_CACHE, cost)
            } else {
                budget.recordInvalidation(0L)
            }
        }
    }

    @Synchronized private fun clear(end: Boolean) {
        accountEvictedSlots()
        revision++
        slot = null
        listeningSlot = null
        read = null
        published = null
        lastObservation = null
        pixels = null
        lastStamp = null
        suppressedMetadataStamp = null
        windowOpen = false
        pausedAfterSettled = false
        if (end) {
            running = false
            budget.reset()
            session++
            timeline.reset()
        } else {
            timeline.invalidate()
        }
    }

    @Synchronized private fun observe(s: ScreenSnapshot?, key: Stamp?, start: Long, background: Boolean): PageState? {
        revision++
        slot?.let { budget.recordInvalidation(0L) }
        slot = null
        if (!background) { read = null; lastObservation = null }
        val after = stamp()
        val end = now()
        val elapsed = (end - start).coerceAtLeast(0L)
        if (key == null || s == null || s.packageName != key.pkg || key != after) {
            timeline.invalidate()
            if (background) budget.recordInvalidation(0L)
            if (running) {
                val cause = when {
                    key == null -> "no_window"
                    s == null -> "empty"
                    s.packageName != key.pkg -> "app"
                    after == null -> "unavailable"
                    after.inputEpoch != key.inputEpoch -> "input_epoch"
                    after.touch != key.touch -> "touch"
                    after.generation != key.generation -> "generation"
                    after.window != key.window || after.pkg != key.pkg -> "window"
                    after.rotation != key.rotation -> "rotation"
                    else -> "event"
                }
                report("invalid", null, elapsed)
                report("invalid_$cause", null, if (background) 1L else 0L)
            }
            return null
        }
        val eventChanged = lastStamp != key
        val interrupted = lastStamp?.copy(event = key.event) != key
        if (interrupted) pixels = null
        lastStamp = key
        val sid = sampleSeq.incrementAndGet()
        val state = timeline.record(
            s = s,
            id = key.window,
            now = end,
            interrupted = interrupted,
            rotation = key.rotation,
            touchEpoch = key.touch,
            inputEpoch = key.inputEpoch,
            sampleId = sid,
        )
        if (state.change == "protected") {
            pixels = null
            read = null
            lastObservation = null
            if (background) {
                suppressedMetadataStamp = key
                closeWindow("protected")
            }
        } else if (state.change == "metadata") {
            if (background) {
                suppressedMetadataStamp = key
                closeWindow("metadata")
            }
        } else {
            suppressedMetadataStamp = null
            if (background) {
                val detachedSnap = s.detached()
                val entry = Entry(key, detachedSnap, state, sid, SnapshotSource.PREVIEW_CACHE, elapsed)
                if (state.stable && s.items.none { it.text.length > ScreenItems.MAX_CHARS }) {
                    slot = if (tieredEnabled()) entry.copy(state = state.copy(ttl = lifetime(entry))) else entry
                    report("published", state, elapsed)
                    closeWindow("published")
                }
            } else {
                val entry = Entry(key, s, state, sid, SnapshotSource.FRESH_READ, elapsed)
                read = entry
                lastObservation = buildObserved(entry, start, end, after, SnapshotSource.FRESH_READ, detached = false)
            }
        }
        report(if (background) "sample" else "read", state, elapsed)
        if (eventChanged && key.event > 0 && end - key.event in 0..5000)
            report("event_lag", state, end - key.event)
        return state
    }
    // Event-driven bounded on-demand observation window (14.3 / #24):
    // sleeps with zero IPC when settled, paused for human confirmation, or throttled by negative net benefit.
    fun watch(scope: CoroutineScope, active: Flow<Boolean>) = scope.launch {
        active.distinctUntilChanged().collectLatest { on ->
            if (!on) {
                clear(true)
                return@collectLatest
            }
            running = true
            openWindow("task_start", maxSamples = 3, budgetMs = 3_500L)
            try {
                var next = 0L
                var wait = 150L
                var debounce = 150L
                var confirming = false
                while (isActive) {
                    try {
                        val events = serviceEvents()
                        if (confirmingAction()) {
                            synchronized(this@ObservationBuffer) {
                                slot?.let { budget.recordInvalidation(0L) }
                                slot = null
                                closeWindow("guard")
                            }
                            report("guard_paused", null, 0L)
                            delay(250)
                            continue
                        }
                        if (events == null || !eligible()) {
                            synchronized(this@ObservationBuffer) { if (lastStamp != null) clear(false) }
                            delay(1000)
                            continue
                        }
                        if (budget.shouldThrottlePrefetch()) {
                            synchronized(this@ObservationBuffer) { closeWindow("negative_net_benefit") }
                            diagnostics?.mark("preview_throttled", true)
                            delay(1000)
                            continue
                        }
                        val canSample = synchronized(this@ObservationBuffer) {
                            if (windowOpen && (windowSamples >= windowMaxSamples || now() >= windowDeadline)) {
                                closeWindow("budget")
                            }
                            windowOpen
                        }
                        if (!canSample) {
                            val event = events.value
                            val woke = withTimeoutOrNull(1_500L) {
                                merge(
                                    windowWake.receiveAsFlow().map { "wake" },
                                    events.filter { it != event }.map { "event" },
                                ).first()
                            }
                            if (woke == "event") {
                                synchronized(this@ObservationBuffer) {
                                    val delayed = pausedAfterSettled && lateRefreshAllowed && tieredEnabled() &&
                                        budget.hasPositiveNetBenefit() && slot?.let { cached ->
                                        val current = stamp()
                                        current != null && current.event != cached.stamp.event &&
                                            cached.stamp.copy(event = current.event) == current &&
                                            now() - cached.state.at in 0..cached.state.ttl &&
                                            base.lastStructuralMs() > cached.stamp.event
                                    } == true
                                    if ((!pausedAfterSettled || delayed) && !confirmingAction()) {
                                        val cur = stamp()
                                        if (cur != null && cur != suppressedMetadataStamp) {
                                            openWindow("event", maxSamples = 2, budgetMs = 2_000L)
                                            if (delayed) {
                                                pausedAfterSettled = true
                                                lateRefreshAllowed = false
                                                report("late_refresh", null, 0)
                                            }
                                        }
                                    }
                                }
                            }
                            wait = 150L
                            confirming = false
                            continue
                        }
                        val event = events.value
                        val changed = withTimeoutOrNull(maxOf(wait, next - now()).coerceAtLeast(1L)) {
                            events.first { it != event }
                        }
                        if (changed != null) {
                            val remaining = synchronized(this@ObservationBuffer) { sampleBy - now() }
                            if (remaining > 0 || next > now()) {
                                wait = minOf(debounce, remaining.coerceAtLeast(1L))
                                delay(minOf(40L, maxOf(1L, wait, next - now())))
                                continue
                            }
                        }
                        if (!synchronized(this@ObservationBuffer) { windowOpen && now() < windowDeadline }) continue
                        if (confirmingAction()) continue
                        val start = now()
                        val token = synchronized(this@ObservationBuffer) { revision }
                        val key = stamp()
                        if (key == null) {
                            synchronized(this@ObservationBuffer) { if (token == revision) clear(false) }
                            wait = 1000
                            continue
                        }
                        val reusable = synchronized(this@ObservationBuffer) {
                            slot?.let { it.stamp == key && it.state.stable && start - it.state.at in 0..it.state.ttl } == true
                        }
                        if (reusable) {
                            report("sample_avoided", null, 0)
                            wait = 200
                            continue
                        }
                        val suppressed = synchronized(this@ObservationBuffer) { suppressedMetadataStamp == key }
                        if (suppressed) {
                            closeWindow("metadata_same")
                            continue
                        }
                        val cooldown = budget.remaining(now())
                        if (cooldown > 0L) {
                            report("backoff", null, cooldown)
                            if (synchronized(this@ObservationBuffer) { now() + cooldown >= windowDeadline }) closeWindow("backoff")
                            else delay(cooldown)
                            continue
                        }
                        if (foreground.get() > 0 || !snapshotLock.tryLock()) {
                            wait = 250
                            continue
                        }
                        val snap = try {
                            synchronized(this@ObservationBuffer) { windowSamples++; sampleBy = now() + 550L }
                            report("sample_start", null, start - key.event)
                            prefetch()
                        } finally {
                            snapshotLock.unlock()
                            budget.recordPrepCost((now() - start).coerceAtLeast(0L))
                        }
                        currentCoroutineContext().ensureActive()
                        if (tieredEnabled() && budget.hasPositiveNetBenefit() && snap != null && foreground.get() == 0 &&
                            now() - start < 400 && snap.prepareAdvice())
                            report("advice_prepared", null, snap.advicePrepUs() ?: 0L)
                        currentCoroutineContext().ensureActive()
                        val state = synchronized(this@ObservationBuffer) {
                            if (revision == token) observe(snap, key, start, true) else null
                        }
                        val cost = (now() - start).coerceAtLeast(0L)
                        budget.cost(now(), cost, snap?.let(PageDynamics::classify), nodes = snap?.items?.size ?: 0)
                        if (state == null) budget.feedback(now(), false)
                        debounce = (cost / 2 + 120L).coerceIn(150L, 420L)
                        next = start + maxOf(250L, debounce)
                        confirming = !confirming && state != null && !state.stable && !state.popup && !state.loading &&
                            state.change !in setOf("protected", "metadata") && cost <= 500 && foreground.get() == 0
                        wait = when {
                            confirming -> debounce
                            cost > 500 -> 3000
                            cost > 180 -> maxOf(650L, cost * 3)
                            state == null -> 500
                            state.stable -> state.ttl
                            state.change == "protected" || state.change == "metadata" || state.popup -> 3000
                            state.loading || state.change == "unchanged" -> 1000
                            else -> 150
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        clear(false)
                        report("error", null, 0)
                        delay(1500)
                    }
                }
            } finally { clear(true) }
        }
    }

    override suspend fun snapshot(): ScreenSnapshot? {
        if (!running || !eligible()) return base.snapshot()
        val start = now()
        foreground.incrementAndGet()
        try {
            val lockStart = now()
            return snapshotLock.withLock {
                val lockWait = (now() - lockStart).coerceAtLeast(0L)
                diagnostics?.mark("fg_lock_wait_ms", lockWait)
                report("fg_lock_wait", null, lockWait)
                if (lockWait > 0L) budget.recordContention(lockWait)
                budget.cost(now(), 0, null, lockWait)
                val token = synchronized(this) { session }
                val key = stamp()
                val readStart = now()
                val s = base.snapshot()
                val fgReadMs = (now() - readStart).coerceAtLeast(0L)
                synchronized(this) {
                    if (session == token) {
                        if (s != null && fgReadMs > 0L) {
                            if (key != null && !s.incomplete && !s.protectedContent && s.packageName == key.pkg) {
                                val group = Triple(s.packageName, key.window, PageDynamics.classify(s))
                                foregroundCosts[group] = foregroundCosts[group]?.let { (it * 3 + fgReadMs) / 4 } ?: fgReadMs
                                if (foregroundCosts.size > 32) foregroundCosts.remove(foregroundCosts.keys.first())
                            }
                        }
                        observe(s, key, start, false)
                        budget.cost(now(), now() - start, s?.let(PageDynamics::classify))
                    }
                }
                s
            }
        } finally { foreground.decrementAndGet() }
    }

    @Synchronized override fun preview(): ScreenSnapshot? {
        if (confirmingAction()) {
            diagnostics?.mark("preview_skipped", "guard_active")
            return null
        }
        if (diagnostics?.wantsBody() == true) {
            diagnostics?.mark("preview_skipped", "body_requested")
            return null
        }
        val warm = listeningSlot
        listeningSlot = null
        if (warm != null) {
            val verifyStart = now()
            val warmAge = verifyStart - warm.state.at
            val cur = rawStamp()
            if (warmAge in 0..warm.state.ttl && warm.stamp == cur) {
                val verifyMs = (now() - verifyStart).coerceAtLeast(0L)
                val savedMs = estimate(warm, verifyMs)
                budget.recordReuse(savedMs)
                read = warm
                lastObservation = buildObserved(warm, warm.state.at, warm.state.at, cur, SnapshotSource.PREVIEW_CACHE, detached = true)
                revision++
                diagnostics?.mark("preview_change", warm.state.change)
                diagnostics?.mark("preview_age_ms", warmAge)
                diagnostics?.mark("preview_net_benefit_ms", budget.metrics().netBenefitMs)
                report("hit", warm.state, warmAge)
                return warm.snapshot
            } else {
                budget.recordInvalidation(0L)
            }
        }
        if (!running || !eligible()) {
            diagnostics?.mark("preview_skipped", "inactive")
            return null
        }
        val e = slot
        slot = null
        val verifyStart = now()
        val age = if (e == null) 0L else verifyStart - e.state.at
        val current = if (e != null) stamp() else null
        val verifyMs = (now() - verifyStart).coerceAtLeast(0L)
        if (e != null) {
            report("consume_age", e.state, age)
            diagnostics?.mark("snapshot_age_ms", age)
            diagnostics?.mark("snapshot_effective_ttl_ms", e.state.ttl)
            diagnostics?.mark("snapshot_validation_ms", verifyMs)
            diagnostics?.mark("snapshot_invalid_reason", when {
                current == null -> "unavailable"
                current.inputEpoch != e.stamp.inputEpoch -> "input_epoch"
                current.touch != e.stamp.touch -> "touch"
                current.generation != e.stamp.generation -> "generation"
                current.event != e.stamp.event -> "event"
                current != e.stamp -> "window"
                age !in 0..e.state.ttl -> "expired"
                else -> "hit"
            })
        }
        if (e == null || age !in 0..e.state.ttl || e.stamp != current) {
            diagnostics?.mark("preview_skipped", when {
                e == null -> "no_stable_sample"
                age !in 0..e.state.ttl -> "expired"
                else -> "window_changed"
            })
            if (e != null) {
                budget.recordInvalidation(0L)
                budget.feedback(now(), false)
                diagnostics?.mark("preview_net_benefit_ms", budget.metrics().netBenefitMs)
            }
            report(if (e == null) "miss" else "expired", e?.state, age)
            return null
        }
        val savedMs = estimate(e, verifyMs)
        budget.recordReuse(savedMs)
        budget.feedback(now(), true)
        diagnostics?.mark("preview_net_benefit_ms", budget.metrics().netBenefitMs)
        read = e
        lastObservation = buildObserved(e, e.state.at, e.state.at, current, SnapshotSource.PREVIEW_CACHE, detached = true)
        revision++
        diagnostics?.mark("preview_change", e.state.change)
        diagnostics?.mark("preview_age_ms", age)
        e.snapshot.advicePrepUs()?.let { diagnostics?.mark("advice_preview_us", it) }
        report("hit", e.state, age)
        return e.snapshot
    }

    @Synchronized override fun completed(command: String, ok: Boolean, attempted: Boolean, needsFollowup: Boolean) {
        val nowMs = now()
        if (lastCommandAtMs > 0L) {
            val delta = (nowMs - lastCommandAtMs).coerceIn(200L, 12_000L)
            emaIntervalMs = (emaIntervalMs * 3 + delta) / 4
        }
        lastCommandAtMs = nowMs
        if (!running || !eligible()) { read = null; published = null; return }
        val throttled = budget.shouldThrottlePrefetch() && !needsFollowup
        if (throttled) diagnostics?.mark("preview_throttled", true)
        val tiered = tieredEnabled() && budget.hasPositiveNetBenefit()
        val ready = read?.takeIf { ok && !needsFollowup && !confirmingAction() &&
            it.state.stable && !it.state.keyboard && !it.state.popup && !it.state.loading &&
            !it.snapshot.incomplete && !it.snapshot.protectedContent &&
            it.stamp == stamp() && now() - it.state.at in 0..minOf(if (tiered) 700L else 400L, it.state.ttl) &&
            it.snapshot.items.none { n -> n.password || n.isActiveInput() || n.text.length > ScreenItems.MAX_CHARS } }
        if (command == "phone.screen" || attempted) diagnostics?.mark("snapshot_write", when {
            ready != null -> "ready"
            !ok -> "failed"
            needsFollowup -> "followup"
            read == null -> "no_read"
            read?.state?.stable != true -> "unstable"
            else -> "stale_or_guarded"
        })
        if (!ok && attempted && !confirmingAction() && tiered && read?.state?.popup == false && read?.state?.keyboard == false) {
            published = null
            slot = null
            revision++
            openWindow("failure_observe", maxSamples = 1, budgetMs = 900L)
        } else if (command == "phone.screen") {
            published = if (ok) read?.takeIf { it.state.change != "metadata" }?.let { e ->
                val safe = e.snapshot.items.filter { !it.isActiveInput() && !it.password && it.app == e.snapshot.packageName }
                    .take(400).map { it.copy(ref = null) }
                e.copy(snapshot = e.snapshot.copy(items = safe))
            } else null
            report(if (ok) "screen" else "failed", read?.state, 0)
            if (ok && !confirmingAction() && (needsFollowup || read?.state?.stable == false))
                openWindow("screen_followup", maxSamples = 2, budgetMs = 2_500L)
            else closeWindow("screen_done", afterSettled = true)
        } else if (attempted) {
            report(if (ok) "action_ok" else "action_failed", read?.state, 0)
            published = null
            slot = null
            revision++
            if (ready == null && !confirmingAction() && (needsFollowup || ok && read != null))
                openWindow("action_followup", maxSamples = if (needsFollowup) 3 else 2, budgetMs = 3_000L)
            else closeWindow("action_settled", afterSettled = true)
        }
        lateRefreshAllowed = ready != null && (attempted || command == "phone.screen")
        if (!throttled && ready != null && (command == "phone.screen" || attempted)) {
            val ttl = if (tiered) lifetime(ready) else if (attempted) minOf(ready.state.ttl, 450L) else ready.state.ttl
            diagnostics?.mark("snapshot_base_ttl_ms", ready.state.ttl)
            diagnostics?.mark("snapshot_effective_ttl_ms", ttl)
            val source = if (attempted) SnapshotSource.SETTLED_ACTION else SnapshotSource.PREVIEW_CACHE
            slot = ready.copy(
                state = ready.state.copy(ttl = ttl),
                snapshot = ready.snapshot.detached(),
                source = source,
            )
            diagnostics?.mark("snapshot_source", if (attempted) "settled_action" else "foreground")
            if (attempted) diagnostics?.mark("action_preview", true)
        }
        read = null
    }

    // Preserve existing strict observation_id/frame validation. A bare label may only move uniquely.
    @Synchronized override fun accepts(target: ScreenItem?): Boolean {
        val observed = lastObservation
        if (target?.ref != null && observed != null && observed.snap === read?.snapshot &&
            (observed.generation != generation() || !observed.canAuthorizeWrite(this, now()))) {
            diagnostics?.mark("stale_reason", "live_sample")
            return false
        }
        val prior = published ?: return true
        if (!running || !eligible()) return true
        val fresh = read
        val curStamp = stamp()
        val valid = fresh != null && curStamp != null && fresh.stamp == curStamp &&
            prior.stamp.copy(event = fresh.stamp.event) == fresh.stamp &&
            prior.stamp.inputEpoch == fresh.stamp.inputEpoch &&
            !fresh.snapshot.incomplete && !fresh.snapshot.protectedContent &&
            !fresh.state.loading &&
            prior.state.popup == fresh.state.popup && prior.state.keyboard == fresh.state.keyboard
        if (valid) {
            if (prior.state.version == fresh.state.version) return true
            if (target != null && !base.strictFreshness && !prior.state.popup &&
                SearchRegion.rematch(prior.snapshot, fresh.snapshot, fresh.stamp.window, target)) {
                diagnostics?.mark("search_region_valid", true)
                return true
            }
            if (target != null && !target.editable && target.text.isNotBlank()) {
                fun matches(n: ScreenItem) = n.text == target.text && n.resourceId == target.resourceId &&
                    n.app == target.app && n.role == target.role && n.enabled && n.within == target.within &&
                    n.description == target.description && n.listKey == target.listKey && n.row == target.row
                val before = prior.snapshot.items.singleOrNull(::matches)
                if (before != null && before.checked == target.checked && before.selected == target.selected &&
                    before.clickable == target.clickable && before.dialogPart == target.dialogPart &&
                    fresh.snapshot.items.singleOrNull(::matches)?.let {
                        it.checked == target.checked && it.selected == target.selected && it.clickable == target.clickable &&
                            it.dialogPart == target.dialogPart && it.windowId == target.windowId
                    } == true) {
                    report("revalidated", fresh.state, prior.state.version)
                    return true
                }
            }
            if (prior.snapshot == fresh.snapshot.detached()) return true
        }
        diagnostics?.mark("stale_reason", if (!valid) "page_context" else "target_identity")
        report("stale", fresh?.state, prior.state.version)
        return false
    }

    override suspend fun screenshot(request: ShotRequest): Screenshot {
        val key = stamp()
        val result = base.screenshot(request)
        val grid = request.vision?.grid
        if (key != null && grid?.size == 384 && request.crop == null && key == stamp()) synchronized(this) {
            if (lastStamp == key && read?.state?.change !in listOf(null, "protected", "metadata")) {
                val old = pixels
                if (old != null) {
                    val delta = grid.indices.count { (old[it] and 0xf0f0f0) != (grid[it] and 0xf0f0f0) }
                    if (delta > 0) {
                        slot?.let { budget.recordInvalidation(0L) }
                        slot = null
                        lastObservation = null
                        timeline.invalidate()
                        revision++
                        report("visual", timeline.current, delta.toLong())
                    }
                }
                pixels = grid.copyOf()
            }
        }
        return result
    }

    private companion object {
        const val LISTENING_WARM_TTL_MS = 6_000L
        const val DEFAULT_WINDOW_SAMPLES = 2
        const val DEFAULT_WINDOW_BUDGET_MS = 2_500L
    }
}