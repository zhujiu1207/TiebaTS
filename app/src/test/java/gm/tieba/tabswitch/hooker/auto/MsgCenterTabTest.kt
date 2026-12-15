package gm.tieba.tabswitch.hooker.auto

import org.junit.Assert.assertEquals
import org.junit.Test

class MsgCenterTabTest {
    @Test
    fun opensNotificationsWhenNoChannelWasRequested() {
        assertEquals(-1L, initialMessageTab(null))
        assertEquals(-1L, initialMessageTab(0L))
    }

    @Test
    fun preservesExplicitChatNotificationAndGroupTargets() {
        for (channel in listOf(-2L, -1L, 17L)) {
            assertEquals(channel, initialMessageTab(channel))
        }
    }
}
