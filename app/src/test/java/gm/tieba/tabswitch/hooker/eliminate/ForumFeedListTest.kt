package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ForumFeedListTest {
    private fun filter(list: List<*>): List<*> = Fs9Api.filterCopy(list) { it == "隐藏" }

    @Test
    fun delegatedSubmissionRetainsSourceThroughSingleAndBatchDeletion() {
        val source = mutableListOf("甲", "隐藏", "乙", "丙")
        val displayed = ForumFeedList.submit(source, ::filter)
        assertSame(displayed, ForumFeedList.submit(displayed) { error("重复过滤") })
        assertTrue(displayed.refresh { error("常规通知重复过滤") })
        assertEquals(listOf("甲", "乙", "丙"), displayed)
        source.remove("乙")
        assertTrue(displayed.refresh(::filter))
        assertEquals(listOf("甲", "丙"), displayed)
        source.subList(0, 2).clear()
        assertTrue(displayed.refresh(::filter))
        assertEquals(listOf("丙"), displayed)
        source.clear()
        assertFalse(displayed.refresh(::filter))
        assertTrue(displayed.isEmpty())
    }

    @Test
    fun insertionsOnlyRequireFullNotificationWhenOffsetsCanDiffer() {
        val source = mutableListOf("乙")
        val displayed = ForumFeedList.submit(source, ::filter)
        source.add(0, "甲")
        assertFalse(displayed.refresh(::filter))
        source.add(1, "隐藏")
        assertTrue(displayed.refresh(::filter))
        assertEquals(listOf("甲", "乙"), displayed)
        source.add(2, "丙")
        assertTrue(displayed.refresh(::filter))
        assertEquals(listOf("甲", "丙", "乙"), displayed)
        assertEquals(listOf("甲", "隐藏", "丙", "乙"), source)
    }

    @Test
    fun sameSizeReplacementsUseIdentityAndPaginationPreservesOldCount() {
        val source = mutableListOf("甲", "乙")
        val displayed = ForumFeedList.submit(source, ::filter)
        val replacement = String(charArrayOf('甲'))
        source[0] = replacement
        assertFalse(displayed.refresh(::filter))
        assertSame(replacement, displayed[0])
        source[1] = "隐藏"
        assertTrue(displayed.refresh(::filter))
        source.addAll(listOf("丙", "隐藏"))
        val next = ForumFeedList.submit(source, ::filter)
        assertEquals(1, displayed.size)
        assertEquals(listOf("甲", "丙"), next)
    }
}
