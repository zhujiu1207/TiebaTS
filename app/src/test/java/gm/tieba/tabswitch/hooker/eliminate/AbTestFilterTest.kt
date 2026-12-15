package gm.tieba.tabswitch.hooker.eliminate

import org.json.JSONArray
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class AbTestFilterTest {
    @Test
    fun invalidItemsDoNotTurnRejectedInputIntoAnEmptyOrPartialUpdate() {
        for (invalid in listOf("null", "false", "0", "[]", "\"bad\"")) {
            val original = JSONArray("""[{"sid":"target_A"},$invalid,{"sid":"other"}]""")
            val result = original.withoutAbTestSid("target").withoutAbTestSid("other")
            assertSame(original, result)
            assertThrows(JSONException::class.java) { result.getJSONObject(1) }
            val single = JSONArray("[$invalid]")
            assertSame(single, single.withoutAbTestSid("target"))
        }
    }

    @Test
    fun validInputOnlyLosesMatchingExperimentsAndKeepsOrder() {
        val original = JSONArray("""[{"sid":"other"},{"sid":"target_A"},{},{"sid":"target_B"}]""")
        val result = original.withoutAbTestSid("target")
        assertEquals(4, original.length())
        assertEquals(2, result.length())
        assertSame(original.getJSONObject(0), result.getJSONObject(0))
        assertSame(original.getJSONObject(2), result.getJSONObject(1))
        assertSame(result, result.withoutAbTestSid("target"))
        assertEquals(0, JSONArray("""[{"sid":"target"}]""").withoutAbTestSid("target").length())
    }
}
