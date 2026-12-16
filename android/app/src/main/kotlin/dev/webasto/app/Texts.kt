package dev.webasto.app

// German texts, worded like pwa/i18n.js where it has one. Visit messages are stored in the database, so they live here
// and not in resources.
object Texts {
    const val APP = "Standheizung"
    const val NOTIFICATION_TITLE = "Receiver"
    const val CONNECTING = "Verbinde …"
    const val SETTING_TIME = "Uhrzeit setzen …"
    const val READING_TRIPS = "Fahrten werden geladen …"
    const val STORING_TRIPS = "Fahrten speichern …"

    const val TIMEOUT = "Zeitüberschreitung"
    const val NOT_CONNECTED = "Nicht verbunden"
    const val WRONG_PASSPHRASE = "Passphrase falsch oder fremdes Gerät"
    const val KEY_MISSING = "Passphrase fehlt"
    const val FIRMWARE_TOO_OLD = "Fahrten: Receiver-Firmware zu alt"
    const val NOT_A_RECEIVER = "Das Gerät ist kein Receiver"
    const val COMMAND_RUNNING = "Befehl läuft noch"
    const val FGS_DENIED = "Hintergrundstart nicht erlaubt"

    const val SETUP = "Einrichtung"
    const val PASSPHRASE_LABEL = "Passphrase (mindestens 12 Zeichen)"
    const val PASSPHRASE_SAVE = "Passphrase speichern"
    const val KEY_STORED = "Schlüssel gespeichert."
    const val KEY_NOT_STORED = "Keine Passphrase gespeichert. Ohne sie lässt das Gerät keine Verbindung zu."
    const val PERMISSIONS = "Berechtigungen anfordern"
    const val PERMISSIONS_OK = "Berechtigungen erteilt."
    const val PERMISSIONS_MISSING = "Berechtigungen fehlen."
    const val ASSOCIATE = "Receiver zuordnen"
    const val ASSOCIATE_AGAIN = "Receiver neu zuordnen"
    const val ASSOCIATED = "Receiver zugeordnet"
    const val NOT_ASSOCIATED = "Kein Receiver zugeordnet."
    const val ASSOCIATE_FAILED = "Zuordnung fehlgeschlagen"
    const val LAST_VISIT = "Letzter Besuch"
    const val NO_VISIT = "Noch kein Besuch."

    const val STATUS = "Status"
    const val ODOMETER = "Kilometerstand"
    const val IGNITION = "Zündung"
    const val ON = "an"
    const val OFF = "aus"

    const val TRIPS = "Fahrten"
    const val EXPORT_CSV = "CSV exportieren"
    const val NO_TRIPS = "Noch keine Fahrten"
    const val UNKNOWN_TIME = "Zeit unbekannt"
    const val EXPORT_FAILED = "Export fehlgeschlagen"

    const val FORWARDING = "Weiterleitung"
    const val NEXTCLOUD = "Nextcloud Tables (Fahrtenbuch)"
    const val NC_URL = "Nextcloud-Adresse (https://…)"
    const val NC_USER = "Benutzer"
    const val NC_PASSWORD = "App-Passwort"
    const val NC_TABLE = "Tabellen-ID"
    const val NC_SEND_OLD = "Vorhandene Fahrten auch senden"
    const val MQTT = "MQTT (Status für Home Assistant)"
    const val MQTT_HOST = "Broker"
    const val MQTT_PORT = "Port"
    const val MQTT_TLS = "TLS"
    const val MQTT_USER = "Benutzer"
    const val MQTT_PASSWORD = "Passwort"
    const val MQTT_BASE = "Topic-Basis"
    const val FORWARDING_SAVE = "Weiterleitung speichern"
    const val FORWARDING_SAVED = "Weiterleitung gespeichert."
    const val FORWARDING_INVALID = "Nextcloud: Adresse, Benutzer, Passwort und Tabellen-ID nötig. MQTT: Broker und Port nötig."
    const val SEND_NOW = "Jetzt senden"
    const val NOTHING_TO_SEND = "Nichts zu senden."
    const val SENDING = "Sende …"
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

    fun minChars(n: Int) = "Mindestens $n Zeichen"
    fun onTheRoad(day: String) = "$day, unterwegs"
    fun tripCount(n: String, km: String) = "$n Fahrten, $km km"
    fun visitOk(read: Int, total: Int) = "$read Fahrten gelesen, $total gespeichert"
    fun tripsFailed(why: String) = "Fahrten konnten nicht geladen werden: $why"

    // Reasons of TripReader (webasto.protocol) in the wording of pwa/i18n.js.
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
}
