package gg.ogzkl.musehand

import gg.ogzkl.musehand.core.cue.FactKind
import gg.ogzkl.musehand.core.muse.Interaction
import gg.ogzkl.musehand.cue.TaskEnd
import gg.ogzkl.musehand.cue.TaskJournal
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TaskJournalTest {

    @Test
    fun frozenTurnIdentityRejectsStaleTurnAndPreventsCrossPairingContinue() {
        val journal = TaskJournal(RuntimeEnvironment.getApplication())
        journal.clear()

        val id1 = journal.startDialogue(pairingScope = "nodeA/vm1", connectionGeneration = 10L)
        assertTrue(id1.isValid)
        assertFalse(id1.continuing)

        journal.reply(Interaction.parse("请选择\n1. 方案A\n2. 方案B"), turnId = id1.turnId)
        assertTrue(journal.closeDialogue(turnId = id1.turnId))
        journal.stateMachine.onDialogueDone(
            id = id1.taskId,
            explicitComplete = true,
            quietTurn = true,
            waitingUser = true,
            turnId = id1.turnId,
            subscriptionCapped = true,
        )

        // Continuing on the SAME pairing reuses taskId, rotates turnId, and clears stale turn flags.
        val id2 = journal.startDialogue(pairingScope = "nodeA/vm1", connectionGeneration = 10L)
        assertTrue(id2.continuing)
        assertEquals(id1.taskId, id2.taskId)
        assertNotEquals(id1.turnId, id2.turnId)
        val snap = journal.stateMachine.snapshot()
        assertFalse(snap.dialogueDone)
        assertFalse(snap.explicitComplete)
        assertFalse(snap.quietTurn)
        assertFalse(snap.subscriptionCapped)

        // Stale turnId=id1 reply and closeDialogue MUST be ignored.
        journal.reply(Interaction.parse("旧轮提问\n1. X\n2. Y"), turnId = id1.turnId)
        assertFalse(journal.awaiting())
        assertFalse(journal.closeDialogue(turnId = id1.turnId))

        // Prepare waiting state on nodeA/vm1, then switch pairing to nodeB/vm2 -> MUST NOT continue!
        journal.reply(Interaction.parse("请确认是否继续？\n1. 是\n2. 否"), turnId = id2.turnId)
        assertTrue(journal.closeDialogue(turnId = id2.turnId))
        val idSwitched = journal.startDialogue(pairingScope = "nodeB/vm2", connectionGeneration = 11L)
        assertFalse(idSwitched.continuing)
        assertNotEquals(id2.taskId, idSwitched.taskId)
        assertTrue(journal.matchesActiveSession("nodeB/vm2", 11L))
        assertFalse(journal.matchesActiveSession("nodeA/vm1", 11L))
        assertFalse(journal.matchesActiveSession("nodeB/vm2", 99L))
        journal.clear()
    }

    @Test
    fun noteEditRequiresPersistedEvidenceAndUnmodeledTaskIsNotProven() {
        val journal = TaskJournal(RuntimeEnvironment.getApplication())
        journal.clear()

        // No modeled goals -> proven() MUST be false.
        journal.startDialogue(pairingScope = "nodeA/vm1", connectionGeneration = 1L)
        journal.begin()
        assertFalse(journal.hasModeledGoals())
        assertFalse(journal.proven())

        // Note edit requires FactKind.PERSISTED; page open / input verified alone cannot satisfy it.
        journal.goals("记到备忘录：明天上午十点开会")
        assertTrue(journal.hasModeledGoals())
        assertTrue("note" in journal.missing())
        assertFalse(journal.observeFact("note", FactKind.PAGE_OPENED, "editor"))
        assertFalse(journal.observeFact("note", FactKind.INPUT_VERIFIED, "typed"))
        assertTrue("note" in journal.missing())
        assertFalse(journal.proven())

        // Only PERSISTED fact satisfies the note edit goal.
        assertTrue(journal.observeFact("note", FactKind.PERSISTED, "saved"))
        assertTrue(journal.missing().isEmpty())
        assertTrue(journal.proven())
        journal.finish(TaskEnd.DONE)
        journal.clear()
    }
}
