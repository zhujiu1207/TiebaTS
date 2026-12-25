package gm.tieba.tabswitch.hooker

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TSPreferenceHelperTest {
    @Test
    fun missingEnabledKeyKeepsConfiguredLegacyFilterOn() {
        assertTrue(dialogSwitchShouldBeOn(textConfigured = true, enabledKeyExists = false, enabled = false))
    }

    @Test
    fun explicitDisabledKeyShowsConfiguredFilterOff() {
        assertFalse(dialogSwitchShouldBeOn(textConfigured = true, enabledKeyExists = true, enabled = false))
    }

    @Test
    fun missingFilterTextKeepsSwitchOff() {
        assertFalse(dialogSwitchShouldBeOn(textConfigured = false, enabledKeyExists = false, enabled = true))
    }
}
