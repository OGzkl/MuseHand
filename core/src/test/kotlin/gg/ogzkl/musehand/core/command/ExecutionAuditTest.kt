package gg.ogzkl.musehand.core.command

import gg.ogzkl.musehand.core.cue.*
import gg.ogzkl.musehand.core.link.*
import gg.ogzkl.musehand.core.muse.*
import gg.ogzkl.musehand.core.plan.PilotPlan
import kotlin.test.*

class ExecutionAuditTest {
    @Test fun noStaleTerms() {
        val a = TaskAdvice()
        a.goal("搜索联系人张三并打开", null)
        assertEquals("张三", a.explicitQuery())
        assertTrue(a.contactSearchRequested())
        a.goal("不要搜", null, true)
        assertNull(a.explicitQuery())
        assertFalse(a.contactSearchRequested())
        assertFalse(a.canPrepareSearch())
        a.goal("搜索电影《星空》", null)
        a.goal("改搜《太阳》", null, true)
        assertEquals("太阳", a.explicitQuery())
        a.goal("改成别的", null, true)
        assertNull(a.explicitQuery())
    }

    @Test fun swipeOrderAndDelivery() {
        val a = TaskAdvice()
        a.goal("下滑两次再上滑一次", null)
        a.begin("phone.swipe", null)
        assertEquals(3, a.swipePolicy().remainingCount)
        a.recordGesture("down", false, null)
        a.recordGesture("up", true, null)
        assertEquals(3, a.swipePolicy().remainingCount)
        a.begin("phone.run", null)
        repeat(2) { a.recordGesture("down", true, null) }
        assertEquals("up", a.swipePolicy().nextDirection())
        a.begin("phone.read_list", null)
        a.recordGesture("up", true, null)
        assertEquals(1, a.swipePolicy().remainingCount)
        a.begin("phone.swipe", null)
        a.recordGesture("up", true, null)
        assertEquals(0, a.swipePolicy().remainingCount)
        assertEquals(5, a.swipePolicy().deliveredCount)
    }

    @Test fun unselectedHeaderAloneIsNotProof() {
        val n = ScreenItem("日本", 0.0, 0.0, 50.0, 25.0)
        assertNull(FilterVerifier.verify("app", 1, "root", 800.0, listOf(n), setOf("日本"), false, 1, 10, false))
    }

    @Test fun outlierDoesNotTruncateWait() {
        val budget = StageWaitBudget()
        listOf(100L,120L,180L,1600L).forEach { budget.record("Home",PageDynamics.OTHER,it) }
        assertEquals(2000L, budget.budgetMs(PilotPlan.Step.Home,PageDynamics.OTHER,3000L,9000L,true))
    }

    @Test fun verifiedGoalsNeedAllFactsAndNoConflict() {
        val ledger = GoalEvidenceLedger()
        ledger.require("open", setOf(FactKind.IDENTITY_CONFIRMED, FactKind.PAGE_OPENED))
        assertFalse(ledger.recordFact("open", FactKind.IDENTITY_CONFIRMED, 1))
        assertTrue(ledger.recordFact("open", FactKind.PAGE_OPENED, 2))
        ledger.markConflict("open")
        assertFalse(ledger.recordFact("open", FactKind.PAGE_OPENED, 3))
        assertFalse(ledger.isComplete())
        ledger.forget("open")
        ledger.require("read", setOf(FactKind.RESULT_VISIBLE, FactKind.PAGE_OPENED), FactRequirement.ANY)
        assertTrue(ledger.recordFact("read", FactKind.RESULT_VISIBLE, 4))
    }

    @Test fun gapCanOnlyBeClosedFromMatchingAnchor() {
        val p = CollectionProgress()
        p.goal("收集排名前3项")
        val start = CollectionSlice("scope", listOf(CollectionEntity("a","r1")), true, true, true, nextAnchor = "r1")
        p.add(start)
        val rest = start.copy(entities = listOf(CollectionEntity("b","r2"), CollectionEntity("c","r3")),
            fromStart = false, resumedFrom = "r1")
        p.add(rest.copy(continuous = false))
        p.add(rest.copy(resumedFrom = "other"))
        assertTrue(p.isMissing())
        assertEquals(1, p.count)
        p.add(rest)
        assertFalse(p.isMissing())
        assertEquals(3, p.count)
    }

    @Test fun delayedFirstToolTakesPriority() {
        assertEquals(SubscriptionNeed.PRE_TOOL_WAIT, VoiceTurnSubscriptionPolicy.need(0, false, true, true))
        assertEquals(SubscriptionNeed.PENDING_EVIDENCE, VoiceTurnSubscriptionPolicy.need(0, true, true, true))
        assertEquals(SubscriptionNeed.NONE, VoiceTurnSubscriptionPolicy.need(0, true, true, false))
    }
}
