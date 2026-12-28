// SPDX-License-Identifier: Apache-2.0
package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.TalkPhase
import gg.ogzkl.musehand.core.cue.WorkCue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class Version141Test {
    private val clock = FakeClock()
    private val phone = FakePhone(clock).apply {
        speed = ActionSpeed.FAST
        show("Next" to (80.0 to 80.0))
    }
    private val empty = JsonObject(emptyMap())
    private val missing = buildJsonObject { put("label", "Missing") }
    private fun smart() = Preparation({ PrepMode.AUTO }, { true }, {}, { _, _, _ -> })

    @Test fun replyAndReadCannotCloseActiveQueue() {
        val cue = WorkCue()
        cue.begin(0.0)
        cue.end(1.0, false)
        cue.replied(1.5, "checking")
        assertNull(cue.check(4.1, 0, TalkPhase.IDLE))
        cue.invoked()
        assertNull(cue.check(10.0, 1, TalkPhase.IDLE))
        cue.observed(10.5)
        assertNull(cue.check(16.0, 0, TalkPhase.IDLE))
        assertEquals(WorkCue.Event.Finished(false, null), cue.check(17.0, 0, TalkPhase.IDLE))
        assertNull(cue.check(30.0, 0, TalkPhase.IDLE))
    }

    @Test fun singleMissDoesNotCaptureAndTwoMissesUseLocalOnlyOnce() = runTest {
        val d = PhoneDispatcher(phone, clock, preparation = smart(), upload = { error("no upload") })
        d.handle("phone.tap", missing)
        d.handle("phone.screen", empty)
        assertEquals(0, phone.captures)
        d.handle("phone.tap", missing)
        val result = d.handle("phone.screen", empty)
        assertEquals(1, phone.captures)
        assertFalse("data_base64" in result.toString())
        d.handle("phone.screen", empty)
        assertEquals(1, phone.captures)
        assertTrue(phone.taps.isEmpty())
    }

    @Test fun neverReuseFailureAcrossWindowsOrExplicitOptOut() = runTest {
        val d = PhoneDispatcher(phone, clock, preparation = smart())
        repeat(2) { d.handle("phone.tap", missing) }
        phone.windowValue++
        d.handle("phone.screen", empty)
        repeat(2) { d.handle("phone.tap", missing) }
        d.handle("phone.screen", buildJsonObject { put("ocr", false) })
        repeat(2) { d.handle("phone.tap", missing) }
        clock.now += 16000
        d.handle("phone.screen", empty)
        assertEquals(0, phone.captures)
    }

    @Test fun previewOnlyForTreeAndNeverForActions() = runTest {
        var probes = 0
        val source = object : PhoneActions by phone {
            override fun preview(): ScreenSnapshot? { probes++; return null }
        }
        val d = PhoneDispatcher(source, clock)
        d.handle("phone.screen", buildJsonObject { put("compact", true); put("ocr", false) })
        assertEquals(1, probes)
        d.handle("phone.screen", buildJsonObject { put("include_image", true) })
        d.handle("phone.tap", missing)
        assertEquals(1, probes)
    }

    @Test fun cancelledAdmissionCompletesExactlyOnce() = runTest {
        var released = 0
        val listener = object : CommandListener {
            override fun finished(command: String, ok: Boolean) { assertFalse(ok); released++ }
        }
        assertFailsWith<kotlin.coroutines.cancellation.CancellationException> {
            listener.tracked("phone.screen", empty) { throw kotlin.coroutines.cancellation.CancellationException() }
        }
        assertEquals(1, released)
    }

    @Test fun privateWindowAndPasswordRemainProtected() = runTest {
        val s = phone.snapshot()
        assertEquals("password_field", assertFailsWith<HumanRequired> {
            s.copy(items = s.items.map { it.copy(password = true) }).checkSafety()
        }.source)
        assertEquals("private_window", assertFailsWith<HumanRequired> {
            s.copy(packageName = "com.android.permissioncontroller").checkSafety()
        }.source)
        assertEquals("protected_content", assertFailsWith<HumanRequired> { s.copy(protectedContent = true).checkSafety() }.source)
    }

    @Test fun failureReasonsAreEnumsNotUserData() {
        assertEquals("target_missing", failureCategory("label not found on screen"))
        assertEquals("tap_not_delivered", failureCategory("tap failed: the touch could not be delivered"))
        assertEquals("focus_lost", failureCategory("no text field has focus"))
        assertEquals("window_changed", failureCategory("input window changed"))
        assertEquals("unclassified", failureCategory("private data"))
    }
}
