package gg.ogzkl.musehand.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DockSwipeTest {
    @Test fun directionAtReleaseSelectsAction() {
        assertEquals(DockSwipe.OPEN, DockSwipe.resolve(5f, -36f, 36f))
        assertEquals(DockSwipe.HIDE, DockSwipe.resolve(-6f, 40f, 36f))
        assertEquals(DockSwipe.OPEN, DockSwipe.resolve(0f, -18f, 16f))
    }

    @Test fun returnToCenterAndSidewaysMotionCancel() {
        assertNull(DockSwipe.resolve(0f, 0f, 36f))
        assertNull(DockSwipe.resolve(0f, -35f, 36f))
        assertNull(DockSwipe.resolve(56f, 40f, 36f))
    }
}
