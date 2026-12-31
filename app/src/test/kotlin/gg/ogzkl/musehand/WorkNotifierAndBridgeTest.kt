package gg.ogzkl.musehand

import gg.ogzkl.musehand.core.command.*
import gg.ogzkl.musehand.core.cue.TaskStateMachine
import gg.ogzkl.musehand.core.link.InvocationContext
import gg.ogzkl.musehand.core.muse.MusePairingRecord
import gg.ogzkl.musehand.cue.TaskEnd
import gg.ogzkl.musehand.cue.WorkNotifier
import gg.ogzkl.musehand.link.MuseInvocationBridge
import java.time.Duration
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
class WorkNotifierAndBridgeTest {

    private class StubClock(var now: Long = 1_000L) : Clock {
        override fun nowMs(): Long = now
        override suspend fun sleep(ms: Long) { now += ms }
    }

    private class StubPhone : PhoneActions {
        override fun readiness() = Readiness(accessibility = true, sdkInt = 34, screenshotSupported = false, imeAccess = false)
        override fun lastEventMs(): Long = 0L
        override fun displaySizeDp(): Point = Point(360.0, 800.0)
        override fun activePackage(): String = "com.example.app"
        override fun visiblePackages(): Set<String> = setOf("com.example.app")
        override suspend fun snapshot(): ScreenSnapshot = ScreenSnapshot(360.0, 800.0, emptyList(), "com.example.app", activeWindow = 1)
        override suspend fun tap(x: Double, y: Double, kind: TapKind, target: ScreenItem?): String = "click_action"
        override suspend fun swipe(fromX: Double, fromY: Double, toX: Double, toY: Double, durationMs: Long, fling: Boolean): Boolean = true
        override suspend fun global(action: GlobalAction): Boolean = true
        override suspend fun scroll(forward: Boolean): Boolean = true
        override suspend fun launcherApps(): List<LauncherApp> = emptyList()
        override suspend fun launch(app: LauncherApp): Boolean = true
        override fun homePackages(): Set<String> = setOf("com.android.launcher")
        override suspend fun screenshot(request: ShotRequest): Screenshot = Screenshot.Unavailable("stub")
        override suspend fun focusedField(): TextField? = null
        override suspend fun reread(field: TextField): TextField? = null
        override suspend fun setText(field: TextField, value: String, caret: Int): Boolean = true
        override suspend fun paste(field: TextField, text: String, replaceAll: Boolean): Boolean = true
        override suspend fun imeCommit(field: TextField, text: String, replaceAll: Boolean): Boolean = true
        override suspend fun enter(field: TextField): String = "enter"
        override suspend fun key(action: KeyAction, field: TextField?): String = "key"
    }

    @Test
    fun workNotifierPairsScreenReadsIdempotentlyAndCommitsTerminalStrictlyOnce() {
        val app = RuntimeEnvironment.getApplication() as MuseHandApp
        app.journal.clear()
        app.status.appInFront.value = true
        app.status.banner.value = null
        val notifier = WorkNotifier(app)

        val identity = app.journal.startDialogue("node1/vm1", connectionGeneration = 1L)
        app.journal.goals("查价格")

        // phone.screen paired registration must not start device work or underflow activeCalls on duplicate finish.
        val doneScreen = notifier.admit("phone.screen", 0)
        assertEquals(1, notifier.activeCallCount())
        assertFalse(app.status.working.value)
        doneScreen(CommandTrace.Entry("phone.screen", true, "", 20L, 100L))
        doneScreen(CommandTrace.Entry("phone.screen", true, "", 20L, 100L))
        assertEquals(0, notifier.activeCallCount())
        assertEquals(DevicePhase.IDLE, app.status.devicePhase.value)

        // Job call with verified evidence + duplicate end callback.
        val submitted = app.status.pendingMuse.begin()
        app.status.pendingMuse.accept(submitted)
        assertTrue(app.status.showingWork)
        val doneTap = notifier.admit("phone.tap", 1)
        assertTrue(app.status.showingWork)
        assertFalse(app.status.pendingMuse.accepted.value)
        app.status.pendingMuse.finish(submitted)
        assertTrue(app.status.showingWork)
        assertEquals(1, notifier.activeCallCount())
        assertTrue(app.status.working.value)
        doneTap(CommandTrace.Entry("phone.tap", true, "", 30L, 200L, goalVerified = true, optimization = mapOf("expect_matched" to "true")))
        doneTap(CommandTrace.Entry("phone.tap", true, "", 30L, 200L, goalVerified = true))
        assertEquals(0, notifier.activeCallCount())

        assertTrue(app.status.working.value)
        assertFalse(app.journal.dock.value)
        val verify = notifier.admit("phone.screen", 2)
        assertTrue(app.status.working.value)
        verify(CommandTrace.Entry("phone.screen", true, "", 20L, 300L))
        assertTrue(app.status.working.value)

        // Provide verified evidence for modeled goal "quote" and close dialogue explicitly.
        app.journal.observe("quote")
        app.journal.stateMachine.onDialogueDone(identity.taskId, explicitComplete = true, quietTurn = false, waitingUser = false, turnId = identity.turnId)
        app.status.turnComplete.value = true

        ShadowSystemClock.advanceBy(Duration.ofMillis(700))
        notifier.tick()
        assertEquals(TaskEnd.DONE, app.journal.end.value)
        val firstBanner = app.status.banner.value
        assertNotNull(firstBanner)
        assertTrue(firstBanner!!.ok)

        // Subsequent tick or stopped() MUST NOT overwrite terminal state or emit duplicate banner.
        app.status.banner.value = null
        notifier.tick()
        notifier.stopped(TaskEnd.STOP)
        assertNull(app.status.banner.value)
        assertEquals(TaskEnd.DONE, app.journal.end.value)
        assertEquals(TaskStateMachine.State.CONFIRMED_DONE, app.journal.stateMachine.snapshot().state)
        app.journal.clear()
    }

    @Test
    fun bridgeEnforcesSafetyReceiptsWithoutLoggingAndIsolatesUnmatchedRemoteCalls() = runTest {
        val app = RuntimeEnvironment.getApplication() as MuseHandApp
        app.journal.clear()
        val notifier = WorkNotifier(app)
        val clock = StubClock()
        val dispatcher = PhoneDispatcher(StubPhone(), clock)
        val evaluation = Evaluation(app) // recording disabled (0L)
        val record = MusePairingRecord(nodeId = "n1", accessToken = "a", refreshToken = "r", preferredVmId = "vm1")
        var currentGen = 7L
        val bridge = MuseInvocationBridge(record, evaluation, dispatcher, app.journal, notifier) { currentGen }

        // 1. No active local session -> isolated = true, taskId = 0L.
        val isolatedReceipt = bridge.audit("phone.tap", buildJsonObject { put("operation_id", "op-iso") })
        val isolatedCtx = isolatedReceipt as InvocationContext
        assertTrue(isolatedCtx.isolated)
        assertEquals(0L, isolatedCtx.taskId)

        // 2. Active local session with matching generation -> binds taskId/turnId; mismatched gen -> isolated.
        val id = app.journal.startDialogue("n1/vm1", connectionGeneration = 7L)
        app.journal.begin()
        val matchedCtx = bridge.audit("phone.tap", buildJsonObject { put("operation_id", "op-match") }) as InvocationContext
        assertFalse(matchedCtx.isolated)
        assertEquals(id.taskId, matchedCtx.taskId)
        assertEquals(id.turnId, matchedCtx.turnId)

        currentGen = 8L
        val genMismatchCtx = bridge.audit("phone.tap", buildJsonObject { put("operation_id", "op-old") }) as InvocationContext
        assertTrue(genMismatchCtx.isolated)

        // 3. Even with Evaluation OFF, failed delivery (sent=false) marks reply lost on dispatcher & settles WorkNotifier.
        val opParams = buildJsonObject { put("operation_id", "op-lost-1") }
        val opCtx = bridge.audit("phone.tap", opParams) as InvocationContext
        opCtx.invokeId = "inv-lost-1"
        dispatcher.handlePaired("n1/vm1", "phone.tap", opParams)
        opCtx.attempted = true
        opCtx.finishOnce(buildJsonObject { put("ok", true) }, sent = false, state = "attempted_unknown")

        val opStatus = dispatcher.handlePaired("n1/vm1", "phone.operation", opParams)
        val payload = opStatus["payload"] as JsonObject
        assertEquals(JsonPrimitive(true), payload["reply_lost"])
        assertEquals(JsonPrimitive("verify_only_do_not_resubmit"), payload["next"])
        // The dispatcher keeps the safety receipt, but the isolated call cannot fail the active dialogue.
        assertEquals(0, app.journal.stateMachine.snapshot().lostReplyCount)
        app.journal.clear()
    }
}
