package dev.webasto.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

// The pages of the tab Einstellungen: the list (Home) and one detail page per row. No secrets live here.
enum class SettingsPage { Home, Units, Light, Access, Setup, Tx, Victron, Log, Firmware, Forwarding, HomeNet, Display, About }

// Pages that do not exist in demo mode (the demo unit has no keys, no provisioning, no console, no update).
fun SettingsPage.inDemo(): Boolean = this !in setOf(SettingsPage.Light, SettingsPage.Access, SettingsPage.Setup, SettingsPage.Victron, SettingsPage.Log, SettingsPage.Firmware)

// Which rows the list shows. Victron and Log are for a connected receiver, Firmware for any connected unit. Light needs
// an associated light; TX power is LoRa, which the light does not have.
fun availablePages(demo: Boolean, ready: Boolean, receiver: Boolean, light: Boolean = false, lightSelected: Boolean = false): List<SettingsPage> = SettingsPage.entries.filter { p ->
    when {
        p == SettingsPage.Home -> false
        demo -> p.inDemo()
        p == SettingsPage.Victron || p == SettingsPage.Log -> ready && receiver
        p == SettingsPage.Firmware -> ready
        p == SettingsPage.Light -> light
        p == SettingsPage.Tx -> !lightSelected
        else -> true
    }
}

// State based navigation: one level below the list, the system Back returns to it. Held by the controller, so a tab
// change or a rotation keeps the open page.
class SettingsNav {
    var page by mutableStateOf(SettingsPage.Home)
        private set

    fun open(p: SettingsPage) { page = p }

    // False when the list is shown already (the system Back then leaves the tab as before).
    fun back(): Boolean {
        if (page == SettingsPage.Home) return false
        page = SettingsPage.Home
        return true
    }

    // Demo mode closes a page that the demo does not have. A lost connection keeps the page: a firmware update or a
    // setup run drops the link on purpose and its result line must stay visible.
    fun demoChanged(demo: Boolean) {
        if (demo && !page.inDemo()) page = SettingsPage.Home
    }
}

// Host of a server address for a one line summary: no scheme, no path, no credentials.
fun hostOf(address: String): String =
    address.trim().replace(Regex("^[A-Za-z][A-Za-z0-9+.-]*://"), "").substringBefore('/').substringAfterLast('@').trim()

// Which forwarding targets the typed form configures (a half filled group counts as off until it is complete).
class ForwardingSummary(val nextcloud: String?, val mqtt: String?) {
    val none: Boolean get() = nextcloud == null && mqtt == null
}

fun forwardingSummary(f: ForwardingForm): ForwardingSummary {
    val nc = hostOf(f.ncUrl).takeIf { it.isNotEmpty() && f.ncTable.isNotBlank() }
    val mqtt = hostOf(f.mqttHost).takeIf { it.isNotEmpty() }?.let { if (f.mqttPort.isNotBlank()) "$it:${f.mqttPort.trim()}" else it }
    return ForwardingSummary(nc, mqtt)
}
