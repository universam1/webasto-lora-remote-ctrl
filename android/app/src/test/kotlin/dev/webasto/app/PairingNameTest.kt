package dev.webasto.app

import org.junit.Assert.assertEquals
import org.junit.Test

class PairingNameTest {
    @Test
    fun eachRoleMatchesOnlyItsOwnName() {
        val names = mapOf(UnitRole.RECEIVER to "Webasto-RX-AB12", UnitRole.SENDER to "Webasto-TX-AB12", UnitRole.LIGHT to "Webasto-LT-AB12")
        for (role in UnitRole.entries) {
            assertEquals(listOf(names[role]), names.values.filter { Pairing.namePattern(role).matcher(it).matches() })
        }
    }
}
