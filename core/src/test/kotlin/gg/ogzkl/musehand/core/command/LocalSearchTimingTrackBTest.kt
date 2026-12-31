// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.ogzkl.musehand.core.command

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*

class LocalSearchTimingTrackBTest {
    private val clock = FakeClock(1_000L)
    private val base = FakePhone(clock)
    private val diag = InputDiagnostics()
    private val advice = TaskAdvice()
    private var touchVal = 0L
    private var inputVal = 0L

    private val phone = object : PhoneActions by base {
        override val diagnostics: InputDiagnostics = diag
        override val taskAdvice: TaskAdvice = advice
        override fun touchEpoch(): Long = touchVal
        override fun inputEpoch(): Long = inputVal
    }

    private val bar = ScreenItem(
        "", 50.0, 40.0, 350.0, 90.0,
        clickable = true, resourceId = "app:id/searchBar", app = base.pkg, windowId = 1,
    )
    private val editor = bar.copy(
        editable = true, focused = true, resourceId = "app:id/search_input", ref = "query", windowId = 2,
    )

    private fun setupOpen(delayMs: Long = 30L, text: String = "") {
        base.windowValue = 1
        base.items = mutableListOf(bar)
        base.field = null
        base.onTap = { _, _ ->
            clock.now += delayMs
            base.windowValue = 2
            base.items = mutableListOf(editor)
            base.field = TextField(text, text.length, text.length, ref = editor.ref)
            base.changed()
        }
    }

    @Test
    fun acquireRetimesPerCallAndSplitsMetrics() = runBlocking {
        setupOpen(delayMs = 40L)
        val local = LocalSearch(phone, clock)
        // Advance virtual clock far past 1800ms AFTER constructing LocalSearch (#09).
        clock.now += 5_000L
        val snap1 = base.snapshot()
        val e1 = assertNotNull(local.acquire(snap1, limit = 1800L))
        assertEquals("query", e1.field.ref)
        assertEquals(0, e1.rotation)
        assertTrue((diag.snapshot()["local_entry_ms"]?.toLong() ?: -1L) >= 40L)
        assertTrue((diag.snapshot()["local_focus_ms"]?.toLong() ?: -1L) >= 0L)
        assertTrue((diag.snapshot()["local_acquire_ms"]?.toLong() ?: -1L) >= 40L)

        // Second independent acquire on same LocalSearch instance after another 5000ms.
        clock.now += 5_000L
        diag.reset()
        setupOpen(delayMs = 25L)
        val e2 = assertNotNull(local.acquire(base.snapshot(), limit = 1800L))
        assertEquals("query", e2.field.ref)
        assertEquals(25L, diag.snapshot()["local_acquire_ms"]?.toLong())
    }

    @Test
    fun acquireRejectsBudgetExhaustedBeforeTappingEntry() = runBlocking {
        setupOpen()
        val local = LocalSearch(phone, clock)
        val snap = base.snapshot()
        val result = local.acquire(snap, limit = 1800L, deadlineMs = clock.now)
        assertNull(result)
        assertEquals("budget_exhausted", diag.snapshot()["local_stop"])
        assertEquals(0, base.taps.size, "must never tap non-editable entry when budget is exhausted")
    }

    @Test
    fun acquireHandlesNearMaxLongWithoutOverflow() = runBlocking<Unit> {
        clock.now = Long.MAX_VALUE - 500L
        base.windowValue = 2
        base.items = mutableListOf(editor)
        base.field = TextField("", 0, 0, ref = editor.ref)
        val local = LocalSearch(phone, clock)
        val found = local.acquire(base.snapshot(), limit = 1800L, deadlineMs = Long.MAX_VALUE)
        assertNotNull(found)
    }

    @Test
    fun confirmedValidatesRotationTouchRefAndSafeSnapshot() = runBlocking {
        base.windowValue = 2
        base.items = mutableListOf(editor)
        base.field = TextField("hello  world", 12, 12, ref = editor.ref)
        val local = LocalSearch(phone, clock)
        val e = assertNotNull(local.acquire(base.snapshot(), limit = 1800L))

        assertNull(local.confirmed(e, "hello world", allowSpaceNormalization = false))
        assertNotNull(local.confirmed(e, "hello world", allowSpaceNormalization = true, requireSafeSnapshot = true))

        // Popup dialog fails requireSafeSnapshot.
        base.items.add(ScreenItem("Confirm", 40.0, 200.0, 300.0, 260.0, dialogPart = "android:id/alertTitle", app = base.pkg, windowId = 2))
        assertNull(local.confirmed(e, "hello world", allowSpaceNormalization = true, requireSafeSnapshot = true))
        base.items.removeLast()

        // Rotation drift fails confirmed.
        base.rotationValue = 1
        assertNull(local.confirmed(e, "hello world", allowSpaceNormalization = true))
        base.rotationValue = 0

        // Touch drift fails confirmed.
        touchVal = 9L
        assertNull(local.confirmed(e, "hello world", allowSpaceNormalization = true))
    }

    @Test
    fun writeAndConfirmEnforcesReplacePolicyAndMarksDiagnostics() = runBlocking {
        base.windowValue = 2
        base.items = mutableListOf(editor)
        base.field = TextField("old", 3, 3, ref = editor.ref)
        val local = LocalSearch(phone, clock)
        val typer = TextTyper(phone, clock)
        val methods = TypeMethod.chain(null, imeAccess = true)!!
        val e = assertNotNull(local.acquire(base.snapshot()))

        val blocked = local.writeAndConfirm(e, "星空", typer, methods, LocalSearch.ReplacePolicy.FORBID_NON_EMPTY)
        assertFalse(blocked.verified)
        assertEquals("non_empty", blocked.reason)

        val replaced = local.writeAndConfirm(e, "星空", typer, methods, LocalSearch.ReplacePolicy.CLEAR_AND_REPLACE)
        assertTrue(replaced.verified)
        assertFalse(replaced.skippedWrite)
        assertEquals("true", diag.snapshot()["fill_verified"])
        assertNotNull(diag.snapshot()["fill_readback_ms"])

        val skipped = local.writeAndConfirm(e, "星空", typer, methods, LocalSearch.ReplacePolicy.FORBID_NON_EMPTY)
        assertTrue(skipped.verified)
        assertTrue(skipped.skippedWrite)
        assertEquals(0L, skipped.readbackMs)
    }

    @Test
    fun typeCommandUnifiesReadbackFilledQueryAndSpaceNormalizedEnter() = runBlocking {
        advice.goal("搜索《hello world》", null)
        setupOpen(delayMs = 15L)
        // Simulate search field collapsing double spaces on setText.
        base.transform = { it.replace("  ", " ") }
        val dispatcher = PhoneDispatcher(phone, clock)

        // enter = false still verifies readback, marks fill_verified/fill_readback_ms, and calls filledQuery.
        val fillOnly = dispatcher.handle("phone.type", buildJsonObject {
            put("label", "search box")
            put("text", "hello  world")
            put("enter", false)
            put("operation_id", "type-no-enter")
        })
        assertEquals(JsonPrimitive(true), fillOnly["ok"], fillOnly.toString())
        assertEquals("true", diag.snapshot()["fill_verified"])
        assertNotNull(diag.snapshot()["fill_readback_ms"])
        assertEquals("hello  world", advice.filledQueryText())
        assertEquals(0, base.enterSent)

        // enter = true with normalized whitespace succeeds without confirmed() contradiction.
        diag.reset()
        setupOpen(delayMs = 15L)
        base.transform = { it.replace("  ", " ") }
        val withEnter = dispatcher.handle("phone.type", buildJsonObject {
            put("label", "search box")
            put("text", "hello  world")
            put("enter", true)
            put("operation_id", "type-with-enter")
        })
        assertEquals(JsonPrimitive(true), withEnter["ok"], withEnter.toString())
        assertEquals(1, base.enterSent)
        assertEquals("true", diag.snapshot()["query_readback"])
        assertEquals("true", diag.snapshot()["fill_verified"])
    }
}