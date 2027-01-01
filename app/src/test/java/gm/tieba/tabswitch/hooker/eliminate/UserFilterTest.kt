package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserFilterTest {
    @Test
    fun fullMapPrioritizesListedUsersAndAllowsUpdates() {
        val map = (1..4999).associateTo(LinkedHashMap()) { it.toString() to "old" }
        val listed = setOf("1", "5001")
        assertTrue(mergeUserMappings(map, mapOf("5000" to "new")) { listed })
        assertFalse(mergeUserMappings(map, mapOf("5002" to "passive")) { listed })
        assertTrue(mergeUserMappings(map, mapOf("1" to "changed", "5001" to "new")) { listed })
        assertEquals(5000, map.size)
        assertEquals("changed", map["1"])
        assertEquals("new", map["5001"])
        assertFalse(mergeUserMappings(map, mapOf("1" to "changed")) { listed })
    }

    @Test
    fun noSelfMappingOrEvictionOfProtectedEntries() {
        val map = (1..5000).associateTo(HashMap()) { it.toString() to "old" }
        val all = map.keys + "5001"
        assertFalse(mergeUserMappings(map, mapOf("5001" to "new")) { all })
        assertFalse(map.containsKey("5001"))
        assertFalse(mergeUserMappings(map, mapOf("1" to "1")) { all })
        assertEquals("old", map["1"])
    }

    @Test
    fun overlappingBatchesIgnoreLateResponsesAfterCompletion() {
        val ids = (1..120).map { it.toString() }.toSet()
        val first = ResolveBatch(ids)
        val second = ResolveBatch(ids)
        // 模拟两个批次回到主线程，按相反顺序结算，失败项随后又收到成功响应。
        for (index in 1..120) {
            val forward = index.toString()
            val reverse = (121 - index).toString()
            assertEquals(index == 120, first.record(forward, index % 2 == 0))
            assertEquals(index == 120, second.record(reverse, index % 3 == 0))
            assertFalse(first.record(forward, true))
            assertFalse(second.record(reverse, true))
        }
        for (id in ids) {
            assertFalse(first.record(id, true))
            assertFalse(second.record(id, true))
        }
        assertEquals(60, first.saved)
        assertEquals(40, second.saved)
    }

    @Test
    fun onlyUniqueMatchingResponsesSettleTheirOwnBatch() {
        val first = ResolveBatch(setOf("1", "2"))
        val second = ResolveBatch(setOf("1"))
        assertFalse(first.record("3", true))
        assertEquals(0, first.processed)
        assertFalse(first.record("1", true))
        assertFalse(first.record("1", true))
        assertEquals(1, first.processed)
        assertEquals(0, second.saved)
        assertTrue(first.record("2", false))
        assertEquals(2, first.processed)
        assertEquals(1, first.saved)
        assertTrue(second.record("1", true))
        assertEquals(1, second.saved)
    }
}
