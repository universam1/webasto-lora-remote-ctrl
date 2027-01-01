package dev.webasto.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsNavTest {
    @Test
    fun backReturnsToTheListAndLeavesTheTabFromThere() {
        val nav = SettingsNav()
        assertEquals(SettingsPage.Home, nav.page)
        assertFalse(nav.back())
        nav.open(SettingsPage.Tx)
        assertEquals(SettingsPage.Tx, nav.page)
        assertTrue(nav.back())
        assertEquals(SettingsPage.Home, nav.page)
        assertFalse(nav.back())
    }

    @Test
    fun demoClosesOnlyThePagesTheDemoDoesNotHave() {
        val nav = SettingsNav()
        nav.open(SettingsPage.Forwarding)
        nav.demoChanged(true)
        assertEquals(SettingsPage.Forwarding, nav.page)
        for (p in listOf(SettingsPage.Light, SettingsPage.Access, SettingsPage.Setup, SettingsPage.Victron, SettingsPage.Log, SettingsPage.Firmware)) {
            nav.open(p)
            nav.demoChanged(false)
            assertEquals(p, nav.page, "$p stays while the demo is off")
            nav.demoChanged(true)
            assertEquals(SettingsPage.Home, nav.page, "$p closes in demo mode")
        }
    }

    @Test
    fun theListShowsTheRowsOfTheState() {
        val all = SettingsPage.entries.filter { it != SettingsPage.Home }
        assertEquals(all, availablePages(demo = false, ready = true, receiver = true, light = true))
        assertEquals(all - SettingsPage.Light, availablePages(demo = false, ready = true, receiver = true))
        val light = availablePages(demo = false, ready = true, receiver = false, light = true, lightSelected = true)
        assertEquals(all - setOf(SettingsPage.Tx, SettingsPage.Victron, SettingsPage.Log), light)
        val sender = availablePages(demo = false, ready = true, receiver = false)
        assertFalse(SettingsPage.Victron in sender || SettingsPage.Log in sender)
        assertTrue(SettingsPage.Firmware in sender && SettingsPage.Setup in sender)
        val offline = availablePages(demo = false, ready = false, receiver = true, light = true)
        assertEquals(setOf(SettingsPage.Victron, SettingsPage.Log, SettingsPage.Firmware), (all - offline.toSet()).toSet())
        val demo = availablePages(demo = true, ready = true, receiver = true, light = true)
        assertEquals(listOf(SettingsPage.Units, SettingsPage.Tx, SettingsPage.Forwarding, SettingsPage.HomeNet, SettingsPage.Display, SettingsPage.About), demo)
    }

    @Test
    fun hostOfDropsSchemePathAndCredentials() {
        assertEquals("cloud.example.org", hostOf("https://cloud.example.org/nextcloud/"))
        assertEquals("cloud.example.org:8443", hostOf(" http://user:secret@cloud.example.org:8443/x "))
        assertEquals("broker.local", hostOf("mqtts://broker.local"))
        assertEquals("", hostOf("   "))
    }

    @Test
    fun forwardingSummaryNamesHostsOnly() {
        assertTrue(forwardingSummary(ForwardingForm(mqttPort = "8883")).none)
        val s = forwardingSummary(ForwardingForm(
            ncUrl = "https://cloud.example.org/", ncUser = "me", ncPassword = "app-secret", ncTable = "12",
            mqttHost = "broker.local", mqttPort = "1883", mqttPassword = "mqtt-secret",
        ))
        assertEquals("cloud.example.org", s.nextcloud)
        assertEquals("broker.local:1883", s.mqtt)
        assertFalse(s.none)
        assertNull(forwardingSummary(ForwardingForm(ncUrl = "https://cloud.example.org", ncTable = "")).nextcloud)
    }
}
