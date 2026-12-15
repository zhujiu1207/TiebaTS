package gm.tieba.tabswitch.hooker.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
