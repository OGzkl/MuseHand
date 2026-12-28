package gg.ogzkl.musehand

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class GuidePreferencesTest {
    @Test fun modeChangeInvalidatesOldCommandsWithoutRemovingBlocks() {
        val app = RuntimeEnvironment.getApplication() as MuseHandApp
        val prefs = app.prefs
        assertFalse(prefs.policy.value.guideOnly)
        prefs.setBlocked(setOf("private.app"))
        val before = app.actionGate.generation
        prefs.setGuideOnly(true)
        assertTrue(app.actionGate.generation > before)
        assertTrue(AppPrefs(app).policy.value.guideOnly)
        prefs.setPaused(true)
        prefs.setGuideOnly(false)
        assertTrue(prefs.policy.value.paused)
        assertTrue(prefs.policy.value.blocksAny(setOf("private.app")))
    }
}
