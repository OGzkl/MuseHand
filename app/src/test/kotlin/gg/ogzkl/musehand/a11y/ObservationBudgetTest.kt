package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.core.command.PageDynamics
import org.junit.Assert.*
import org.junit.Test

class ObservationBudgetTest {
    @Test fun invalidationHasNoSecondCostAndProbeExpires() {
        var at = 1L
        val b = ObservationBudget { at }
        repeat(3) { b.recordPrepCost(10); b.recordInvalidation(0) }
        assertTrue(b.metrics().netBenefitMs == -30L)
        assertTrue(b.shouldThrottlePrefetch())
        at += 30_001
        assertFalse(b.shouldThrottlePrefetch())
        b.recordPrepCost(2)
        assertTrue(b.shouldThrottlePrefetch())
    }

    @Test fun pressureAndRecovery() {
        val budget = ObservationBudget()
        budget.cost(100, 10, PageDynamics.SETTINGS)
        assertTrue(budget.allows(100))
        budget.cost(110, 10, PageDynamics.COUNTDOWN)
        assertFalse(budget.allows(120))
        assertTrue(budget.allows(1610))
        repeat(3) { budget.feedback(1700, false) }
        assertFalse(budget.allows(1800))
        budget.reset()
        assertTrue(budget.allows(1800))
        budget.cost(1800, 0, null, 90)
        assertFalse(budget.allows(1900))
        assertTrue(budget.allows(4800))
    }
}
