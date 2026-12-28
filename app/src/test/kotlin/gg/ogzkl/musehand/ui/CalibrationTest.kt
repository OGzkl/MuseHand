package gg.ogzkl.musehand.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class CalibrationTest {
    @Test fun excludesSystemUpdatedAndUnknown() {
        val system = android.content.pm.ApplicationInfo.FLAG_SYSTEM
        val updated = android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        for (flags in listOf(system, updated, system or updated, null)) {
            assertEquals(false, calibrationEligible(flags))
        }
        assertEquals(true, calibrationEligible(android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE))
    }
    @Test fun previouslySelectedSystemAppsStayOutOfQueue() {
        val old = mapOf("system" to 1, "user" to 0, "updated" to 128)
        val order = old.filterValues { calibrationEligible(it) }.keys.toList()
        assertEquals(listOf("user"), pendingLaunches(order,old.keys,emptySet(),emptySet(),emptySet(),"self"))
    }
    @Test fun excludesSelfBlockedSkippedDoneAndDuplicates() {
        val order = listOf("self","a","b","b","c","d","e","f")
        assertEquals(listOf("b","e"), pendingLaunches(order,order.dropLast(1).toSet(),
            setOf("a"),setOf("c"),setOf("d"),"self"))
    }
    @Test fun unavailableAndUnselectedNeverLaunch() {
        assertEquals(emptyList<String>(), pendingLaunches(listOf("a"),setOf("removed"),
            emptySet(),emptySet(),emptySet(),"self"))
    }
}
