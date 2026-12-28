package gg.ogzkl.musehand.a11y

import gg.ogzkl.musehand.MuseHandApp
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class NavigationMemoryContractTest {
    @Test fun optInAndVersionIsolation() {
        val app = RuntimeEnvironment.getApplication() as MuseHandApp
        val phone = AccessibilityPhone(app)
        app.prefs.setRememberNavigation(false)
        assertNull(phone.navigationMemory(11, "ignored"))
        app.prefs.setRememberNavigation(true)
        assertNull(phone.navigationMemory(11, null))
        assertEquals("edge", phone.navigationMemory(11, "edge"))
        assertNull(phone.navigationMemory(12, null))
        assertEquals("edge", AccessibilityPhone(app).navigationMemory(11, null))
        app.prefs.setRememberNavigation(false)
        assertNull(phone.navigationMemory(11, null))
    }
}
