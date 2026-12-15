package gm.tieba.tabswitch.hooker.auto

import org.junit.Assert.assertEquals
import org.junit.Test

class DefaultWifiGateTest {
    @Test
    fun onlyValidatedDefaultWifiEnablesOriginalImages() {
        val events = mutableListOf<Boolean>()
        val gate = DefaultWifiGate<Int> { events.add(it) }
        gate.available(1)
        gate.changed(1, wifi = true, validated = false)
        gate.changed(1, wifi = true, validated = true)
        gate.changed(2, wifi = false, validated = true)
        gate.available(1)
        gate.lost(1)
        gate.changed(1, wifi = true, validated = true)
        assertEquals(listOf(false, false, true, false), events)
    }

    @Test
    fun switchingDefaultsImmediatelyDisablesAndIgnoresLateEvents() {
        val events = mutableListOf<Boolean>()
        val gate = DefaultWifiGate<String> { events.add(it) }
        gate.available("wifi")
        gate.changed("wifi", true, true)
        gate.available("mobile")
        gate.changed("wifi", true, true)
        gate.changed("mobile", false, true)
        gate.available("wifi2")
        gate.changed("wifi2", true, true)
        gate.lost("mobile")
        gate.changed("wifi2", true, false)
        assertEquals(listOf(false, true, false, false, false, true, false), events)
    }
}
