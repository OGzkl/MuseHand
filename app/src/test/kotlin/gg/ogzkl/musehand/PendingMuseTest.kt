package gg.ogzkl.musehand

import org.junit.Assert.*
import org.junit.Test

class PendingMuseTest {
    @Test fun acknowledgementLightsChatWithoutClaimingDeviceControl() {
        val status = AppStatus()
        val turn = status.pendingMuse.begin()
        assertFalse(status.showingWork)
        status.pendingMuse.accept(turn)
        assertTrue(status.showingWork)
        assertFalse(status.working.value)
        status.pendingMuse.finish(turn)
        assertFalse(status.showingWork)
    }

    @Test fun cancelledAndSupersededTurnsCannotRelightOrExtinguishCurrentTurn() {
        val state = PendingMuse()
        val first = state.begin()
        val next = state.begin()
        state.accept(first)
        assertFalse(state.accepted.value)
        state.accept(next)
        state.finish(first)
        assertTrue(state.accepted.value)
        state.clear()
        state.accept(next)
        assertFalse(state.accepted.value)
    }
}
