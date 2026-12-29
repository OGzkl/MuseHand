package gg.ogzkl.musehand.cue

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TaskJournalTest {
    @Test fun crossAppEvidenceDoesNotCarryIntoNextTurn() {
        val journal = TaskJournal(RuntimeEnvironment.getApplication())
        journal.clear()
        journal.newTurn()
        journal.goals("查询价格，规划路线并记录到备忘录")
        journal.begin()
        journal.observe("quote")
        assertEquals(setOf("route", "note"), journal.missing())
        journal.finish(TaskEnd.PARTIAL)
        journal.newTurn()
        journal.goals("查询价格")
        assertEquals(setOf("quote"), journal.missing())
        val outcome = StepOutcome()
        val opened = gg.ogzkl.musehand.core.command.CommandTrace.Entry("phone.open", true, "", 1, 1, goalVerified = true)
        outcome.note("phone.open", 1, opened)
        assertEquals(TaskEnd.UNVERIFIED, outcome.resolve(true))
        outcome.note("phone.tap", 2, opened.copy(optimization = mapOf("expect_matched" to "true")))
        assertEquals(TaskEnd.DONE, outcome.resolve(true))
    }

    @Test fun clarificationPreservesProgressOnlyAcrossExplicitContinuation() {
        val journal = TaskJournal(RuntimeEnvironment.getApplication())
        journal.clear()
        journal.goals("前2部电影")
        journal.begin()
        val key = "12345678-1234-1234"
        journal.collection("list",listOf(key,key),false)
        assertEquals(setOf("collection"),journal.missing())
        journal.reply(gg.ogzkl.musehand.core.muse.Interaction.parse("请选择\n1. 评分\n2. 热度"))
        journal.reply(gg.ogzkl.musehand.core.muse.Interaction.parse("[[hatch_widget:opaque]]"))
        assertTrue(journal.closeDialogue())
        assertEquals(2,journal.waiting.value!!.options.size)
        journal.finish(TaskEnd.WAITING_INPUT)
        assertFalse(TaskJournal(RuntimeEnvironment.getApplication()).startDialogue())
        assertTrue(journal.startDialogue())
        journal.begin()
        journal.collection("list",listOf(key,"12345678-1234-1235"),false)
        assertTrue(journal.missing().isEmpty())
        journal.finish(TaskEnd.DONE)
        assertFalse(journal.startDialogue())
        assertEquals(0,journal.countHint().first)
    }

    @Test fun unrelatedSuccessDoesNotEraseAFailure() {
        val outcome = StepOutcome()
        val failure = gg.ogzkl.musehand.core.command.CommandTrace.Entry("phone.tap", false, "tap failed", 100, 10)
        val verified = failure.copy(ok = true, goalVerified = true)
        outcome.note("phone.tap", 1, failure)
        outcome.note("phone.tap", 2, verified)
        assertEquals(TaskEnd.PARTIAL, outcome.resolve(true))
        outcome.note("phone.tap", 1, verified)
        assertEquals(TaskEnd.RECOVERED, outcome.resolve(true))
        outcome.reset()
        outcome.note("phone.tap", 1, failure.copy(code = "blocked"))
        outcome.note("phone.tap", 1, verified)
        assertEquals(TaskEnd.BLOCKED, outcome.resolve(true))
    }

    @Test fun resultsSurviveUntilNextTurnAndDoNotOverwrite() {
        val context = RuntimeEnvironment.getApplication()
        val journal = TaskJournal(context)
        journal.clear()
        for (end in TaskEnd.values()) {
            journal.begin()
            assertNull(journal.end.value)
            assertFalse(journal.dock.value)
            journal.finish(end)
            journal.finish(TaskEnd.EXIT)
            assertTrue(journal.dock.value)
            assertEquals(end, TaskJournal(context).end.value)
            journal.newTurn()
            assertNull(journal.end.value)
        }
        journal.clear()
    }

    @Test fun processDeathDoesNotReportSuccess() {
        val context = RuntimeEnvironment.getApplication()
        TaskJournal(context).begin()
        val restarted = TaskJournal(context)
        assertEquals(TaskEnd.INTERRUPTED, restarted.end.value)
        assertFalse(restarted.dock.value)
        restarted.clear()
    }

    @Test fun verifiedPhoneRunPlanResolvesToDoneWithoutSeparateExpectMatched() {
        val outcome = StepOutcome()
        val planEntry = gg.ogzkl.musehand.core.command.CommandTrace.Entry(
            "phone.run", true, "", 120, 10,
            goalVerified = true,
            optimization = mapOf("plan_verified" to "true"),
        )
        outcome.note("phone.run", 42, planEntry)
        assertEquals(TaskEnd.DONE, outcome.resolve(true))

        // Unverified plan still resolves to UNVERIFIED.
        val unverified = StepOutcome()
        unverified.note("phone.run", 42, planEntry.copy(goalVerified = false, optimization = emptyMap()))
        assertEquals(TaskEnd.UNVERIFIED, unverified.resolve(true))
    }
}
