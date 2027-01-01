package dev.webasto.app

// German texts. Visit messages are stored in the database, so they live here
// and not in resources. The texts of the screens are in res/values.
object Texts {
    const val APP = "Standheizung"
    const val NOTIFICATION_TITLE = "Receiver"
    const val CONNECTING = "Verbinde …"
    const val SETTING_TIME = "Uhrzeit setzen …"
    const val READING_TRIPS = "Fahrten werden geladen …"
    const val STORING_TRIPS = "Fahrten speichern …"
    const val RIDING = "Fahrt wird begleitet"
    const val ARRIVING = "Ankunft: Heimnetz wird geprüft …"

    const val TIMEOUT = "Zeitüberschreitung"
    const val NOT_CONNECTED = "Nicht verbunden"
    const val WRONG_PASSPHRASE = "Passphrase falsch oder fremdes Gerät"
    const val KEY_MISSING = "Passphrase fehlt"
    const val FIRMWARE_TOO_OLD = "Fahrten: Receiver-Firmware zu alt"
    const val NOT_A_RECEIVER = "Das Gerät ist kein Receiver"
    const val COMMAND_RUNNING = "Befehl läuft noch"
    const val INCOMPATIBLE_FIRMWARE = "Firmware inkompatibel"
    const val INCOMPATIBLE_PROFILE = "Firmware inkompatibel (BLE-Profil v2 nötig)"
    const val AUTH_TIMEOUT = "Anmeldung: Zeitüberschreitung"
    const val AUTH_FAILED = "Anmeldung fehlgeschlagen"
    const val PASSPHRASE_WRONG = "Passphrase falsch"
    const val DISCONNECTED = "Verbindung getrennt"
    const val CONNECT_FAILED = "Verbindung fehlgeschlagen"
    const val NO_HISTORY = "Kein Verlauf auf diesem Gerät"
    const val HISTORY_TIMEOUT = "Verlauf: Zeitüberschreitung"
    const val TRIPS_TIMEOUT = "Fahrten: Zeitüberschreitung"
    const val BLUETOOTH_UNAVAILABLE = "Bluetooth nicht verfügbar"
    const val ADDRESS_INVALID = "Ungültige Geräteadresse"
    const val SCREEN_COVERS = "Verlauf und Fahrten lädt der geöffnete Bildschirm"
    const val FGS_DENIED = "Hintergrundstart nicht erlaubt"

    const val UNKNOWN_TIME = "Zeit unbekannt"

    const val MQTT_OK = "MQTT ok"

    fun nextcloudSent(n: Int) = "Nextcloud: $n gesendet"
    fun nextcloudFailed(sent: Int, pending: Int, why: String) = "Nextcloud: ${if (sent > 0) "$sent gesendet, " else ""}$pending offen ($why)"
    fun nextcloudColumns(found: Int, need: Int) = "Tabelle hat $found Spalten, erwartet werden $need"

    fun nextcloudHttp(code: Int) = when (code) {
        401, 403 -> "Anmeldung abgelehnt"
        404 -> "Tabelle oder App nicht gefunden"
        else -> "HTTP $code"
    }
    fun mqttFailed(why: String) = "MQTT: $why"

    fun onTheRoad(day: String) = "$day, unterwegs"
    fun tripCount(n: String, km: String) = "$n Fahrten, $km km"
    fun rideEnded(reason: webasto.logbook.RideEnd, minutes: Long): String {
        val why = when (reason) {
            webasto.logbook.RideEnd.ARRIVED -> "Ankunft ausgewertet"
            webasto.logbook.RideEnd.SSID_TIMEOUT -> "Heimnetz nach 3 min nicht erkannt"
            webasto.logbook.RideEnd.LINK_LOST -> "Verbindung verloren"
            webasto.logbook.RideEnd.CAP -> "Höchstdauer erreicht"
            webasto.logbook.RideEnd.DISABLED -> "abgeschaltet"
            webasto.logbook.RideEnd.DOWNLOAD_FAILED -> "Fahrten nicht geladen"
            webasto.logbook.RideEnd.SCREEN_COVERS -> "Bildschirm lädt die Fahrten"
            webasto.logbook.RideEnd.ERROR -> "Fehler bei der Auswertung"
        }
        return "Fahrt begleitet ($minutes min): $why"
    }
    fun visitOk(read: Int, total: Int) = "$read Fahrten gelesen, $total gespeichert"
    fun tripsFailed(why: String) = "Fahrten konnten nicht geladen werden: $why"

    // Reasons of TripReader (webasto.protocol) in German wording.
    fun tripError(reason: String): String = when (reason) {
        "packet too short" -> "Fahrten: Paket zu kurz"
        "packet missing" -> "Fahrten unvollständig (Paket fehlt)"
        "invalid packet" -> "Fahrten: ungültiges Paket"
        "invalid end" -> "Fahrten: ungültiges Ende"
        "aborted by the receiver" -> "Fahrten vom Receiver abgebrochen"
        "incomplete" -> "Fahrten unvollständig"
        "unknown packet" -> "Fahrten: unbekanntes Paket"
        else -> tripsFailed(reason)
    }
    const val PAIR_CLOSED = "Einrichtungsfenster nicht offen"
}
