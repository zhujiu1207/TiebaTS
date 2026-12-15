package gm.tieba.tabswitch.hooker.eliminate

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PurgeAdKeysTest {

    @Test
    fun matchesOnlyDynamicNpsCardIds() {
        assertTrue(PurgeAdKeys.isDynamicNpsCardKey("pb_nps_card_123"))
        assertTrue(PurgeAdKeys.isDynamicNpsCardKey("pb_nps_card_0"))
        assertFalse(PurgeAdKeys.isDynamicNpsCardKey("nps_card"))
        assertFalse(PurgeAdKeys.isDynamicNpsCardKey("pb_nps_card_"))
        assertFalse(PurgeAdKeys.isDynamicNpsCardKey("pb_nps_card_12x"))
        assertFalse(PurgeAdKeys.isDynamicNpsCardKey("pb_nps_card_12_other"))
    }
}
