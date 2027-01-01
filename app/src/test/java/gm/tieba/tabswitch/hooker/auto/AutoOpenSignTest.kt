package gm.tieba.tabswitch.hooker.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.GregorianCalendar

class AutoOpenSignTest {
    @Test
    fun rejectsAndExceptionsLeaveTheDayAvailable() {
        var recorded = 0
        for (launch in listOf<() -> Boolean>({ false }, { error("unavailable") })) {
            val attempt = runCatching { launchSignPageIfNeeded(true, false, launch) { recorded++ } }
            assertTrue(attempt.isFailure)
            assertEquals(0, recorded)
        }
        launchSignPageIfNeeded(true, false, { true }) { recorded++ }
        assertEquals(1, recorded)
    }

    @Test
    fun detachedPageAndRepeatedCallbacksDoNotConsumeAnotherLaunch() {
        var launches = 0
        var records = 0
        for (ready in listOf(false, true, true)) {
            launchSignPageIfNeeded(ready, records > 0, { launches++; true }) { records++ }
            assertEquals(if (ready) 1 else 0, records)
        }
        assertEquals(1, launches)
    }

    @Test
    fun peakHourGateBlocksOnlyBeforeOneAm() {
        // 0 点到 1 点整点前(含 0:59)拦截, 1 点及以后放行; 跨日边界(23 点)不受影响
        for (hour in intArrayOf(0, 23)) {
            val cal = GregorianCalendar(2026, Calendar.DECEMBER, 27, hour, 59)
            assertEquals("hour=$hour 应拦截", hour == 0, isPeakHourBlocked(cal))
        }
        for (hour in intArrayOf(1, 12, 23)) {
            val cal = GregorianCalendar(2026, Calendar.DECEMBER, 27, hour, 0)
            assertFalse("hour=$hour 应放行", isPeakHourBlocked(cal))
        }
    }
}
