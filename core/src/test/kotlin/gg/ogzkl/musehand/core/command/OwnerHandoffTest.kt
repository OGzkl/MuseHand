package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.link.GadgetTools
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*

@OptIn(ExperimentalCoroutinesApi::class)
class OwnerHandoffTest {
    private val clock = FakeClock()
    private val phone = FakePhone(clock)
    private val gate = CommandGate()
    private var paused = false
    private fun dispatcher(prompt: suspend () -> Boolean): PhoneDispatcher =
        PhoneDispatcher(phone,clock,gate=gate,onHandoff={ paused=true },awaitOwner=prompt)
    private val args = buildJsonObject { put("include_image",false); put("upload",false) }

    @Test fun returnsOnSafePageWithoutButtonAndDismissesPrompt() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        var closed = false
        val d = dispatcher { try { awaitCancellation() } finally { closed = true } }
        val reply = async { d.handle("phone.screen",args) }
        advanceTimeBy(1700)
        phone.show("密码错误" to (20.0 to 30.0))
        advanceTimeBy(800)
        assertFalse(reply.isCompleted)
        phone.show("首页" to (20.0 to 30.0))
        advanceTimeBy(150)
        phone.show("输入密码" to (20.0 to 30.0))
        advanceTimeBy(600)
        assertFalse(reply.isCompleted)
        phone.show("首页" to (20.0 to 30.0))
        advanceTimeBy(800)
        assertTrue(reply.isCompleted && closed)
        assertTrue("owner_handled" in reply.await().toString())
        assertFalse(paused)
        assertTrue(phone.taps.isEmpty())
        assertTrue("resynced" in d.handle("phone.screen",args).toString())
    }

    @Test fun switchingAppsDoesNotCountAsAuthentication() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        val d = dispatcher { awaitCancellation() }
        val reply = async { d.handle("phone.screen",args) }
        advanceTimeBy(900)
        phone.pkg = "other.app"
        phone.show("首页" to (20.0 to 30.0))
        advanceTimeBy(2000)
        assertFalse(reply.isCompleted)
        d.stopAll()
        reply.await()
    }

    @Test fun paymentDisappearingDoesNotAutoApprove() = runTest {
        phone.show("输入支付密码" to (20.0 to 30.0))
        val d = dispatcher { awaitCancellation() }
        val reply = async { d.handle("phone.screen",args) }
        advanceTimeBy(900)
        phone.show("首页" to (20.0 to 30.0))
        advanceTimeBy(2000)
        assertFalse(reply.isCompleted)
        d.stopAll()
        reply.await()
    }

    @Test fun permissionNeedsAnExplicitDecisionAndReturnToOriginalApp() = runTest {
        for (decision in listOf(OwnerDecision.ALLOWED,OwnerDecision.DENIED)) {
            var choice = OwnerDecision.NONE
            val target = "com.example.app"
            phone.pkg = "com.android.permissioncontroller"
            phone.visible = setOf(target,phone.pkg!!)
            val device = object : PhoneActions by phone {
                override fun ownerDecision() = choice
                override suspend fun ownerSnapshot() = phone.snapshot()
            }
            val d = PhoneDispatcher(device,clock,onHandoff={ paused=true },awaitOwner={ awaitCancellation() })
            val reply = async { d.handle("phone.screen",args) }
            advanceTimeBy(500)
            phone.pkg = target
            phone.visible = setOf(target)
            phone.show("首页" to (20.0 to 30.0))
            advanceTimeBy(1000)
            assertFalse(reply.isCompleted)
            choice = decision
            advanceTimeBy(800)
            assertTrue(reply.isCompleted)
            val key = if (choice == OwnerDecision.DENIED) "owner_declined" else "owner_handled"
            assertTrue(key in reply.await().toString())
            assertFalse(paused)
        }
    }

    @Test fun expiresAtThirtySecondsAndRejectsQueuedActions() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        val d = dispatcher { awaitCancellation() }
        val result = async { d.handle("phone.screen",args) }
        advanceTimeBy(29_999)
        assertFalse(paused)
        assertFalse(result.isCompleted)
        assertFalse(gate.enter(gate.reserve(1000)))
        advanceTimeBy(1)
        runCurrent()
        assertTrue(paused)
        assertEquals(JsonPrimitive("human_required"),result.await()["error"])
        assertFalse(gate.isOccupied)
        assertTrue(GadgetTools.commands.getValue("phone.screen").jsonObject.getValue("timeout_ms").jsonPrimitive.long >= 60_000)
    }

    @Test fun requiresSafeScreenAndFreshObservation() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        val d = dispatcher { delay(25000); phone.show("Home" to (20.0 to 30.0)); true }
        val reply = d.handle("phone.screen",args).getValue("payload").jsonObject
        assertEquals(JsonPrimitive(true),reply["owner_handled"])
        assertFalse(paused)
        assertTrue(phone.taps.isEmpty())
        assertTrue("resynced" in d.handle("phone.screen",args).toString())
    }

    @Test fun stillSensitiveStaysPaused() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        dispatcher { true }.handle("phone.screen",args)
        assertTrue(paused)
    }

    @Test fun stopCancelsWaitImmediately() = runTest {
        phone.show("输入密码" to (20.0 to 30.0))
        val d = dispatcher { awaitCancellation() }
        val reply = async { d.handle("phone.screen",args) }
        runCurrent()
        d.stopAll()
        assertEquals(JsonPrimitive(false),reply.await()["ok"])
        assertEquals(0L,currentTime)
        assertFalse(gate.isOccupied)
    }
}
