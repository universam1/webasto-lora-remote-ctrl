// Language of the app. The German text is the key: t('Verbinden') returns it unchanged in German and
// the English entry below otherwise. {0}, {1} ... are replaced by the extra arguments. The language
// follows the first browser language ("de*" = German, everything else English). ?lang=de|en or
// localStorage 'lang' override it. Without a DOM (Node tests) it is always German.
(function (root) {
  'use strict';

  var EN = {
    // ---- static page (index.html) ----
    "Standheizung": "Parking heater",
    "Getrennt": "Disconnected",
    "Web Bluetooth ist hier nicht verfügbar. Bitte Chrome auf Android verwenden und die Seite über https oder localhost öffnen.": "Web Bluetooth is not available here. Use Chrome on Android and open the page over https or localhost.",
    "Daten veraltet": "Data outdated",
    "Kein Gerät": "No device",
    "Noch nicht verbunden": "Not connected yet",
    "Verbinden": "Connect",
    "Erneut suchen": "Search again",
    "Trennen": "Disconnect",
    "Erste Verbindung – so geht’s": "First connection: how to",
    "pair1": "Under <b>Settings → Access</b> enter the <b>passphrase</b> from <code>include/credentials.h</code> (<code>BLE_PASSPHRASE</code>) once.",
    "pair2": "Tap <b>“Connect”</b> here and choose the device <b>Webasto-RX-…</b> or <b>Webasto-TX-…</b>. There is no Bluetooth pairing and no code dialog.",
    "Danach verbindet die App künftig von selbst.": "After that the app connects by itself.",
    "„Passphrase falsch“: unter Einstellungen → Zugang neu eingeben. War das Gerät früher mit Code gekoppelt, kann die alte Kopplung in den Android-Bluetooth-Einstellungen entfernt werden; sie wird nicht mehr gebraucht.": "“Wrong passphrase”: enter it again under Settings → Access. If the device was paired with a code before, the old pairing can be removed in the Android Bluetooth settings; it is no longer needed.",
    "innen": "inside",
    "Ziel": "Target",
    "Keine Daten": "No data",
    "Verbinde das Fahrzeug oder die Fernbedienung.": "Connect the vehicle or the remote.",
    "Heizen": "Heat",
    "Aus": "Off",
    "Außen": "Outside",
    "Bordnetz": "Supply",
    "Heizleistung": "Heater power",
    "Kraftstoff": "Fuel",
    "Weitere Werte": "More values",
    "Heizung": "Heater",
    "Kühlmittel Heizung": "Heater coolant",
    "Verbindung zur Heizung": "Link to the heater",
    "Letzter Befehl": "Last command",
    "Fahrzeug": "Vehicle",
    "Zündung": "Ignition",
    "Kilometerstand": "Odometer",
    "Motor, Türen, Licht und Tank sieht nur das Gerät im Fahrzeug. Über Funk kommen sie nicht an.": "Engine, doors, lights and tank are only seen by the device in the vehicle. They do not arrive over radio.",
    "Motor": "Engine",
    "Kühlmittel Motor": "Engine coolant",
    "Geschwindigkeit": "Speed",
    "Gang": "Gear",
    "Rückwärtsgang": "Reverse gear",
    "Pedale": "Pedals",
    "Fahrertür": "Driver door",
    "Abblendlicht": "Low beam",
    "Gebläse": "Blower",
    "Tankinhalt": "Tank level",
    "Noch kein Befehl gesendet": "No command sent yet",
    "Noch keine Daten": "No data yet",
    "Teilen": "Share",
    "Abfragen": "Query",
    "Klima aus": "Climate off",
    "Schnellauswahl": "Quick select",
    "Zieltemperatur": "Target temperature",
    "Neue Sitzung:": "New session:",
    "Feineinstellung": "Fine adjustment",
    "Klima starten": "Start climate",
    "So lange hält die Klima-Sitzung die Zieltemperatur. Sie startet die Heizung, sobald es innen kälter wird. Wie lange ein einzelner Heizlauf dauert, legt das Dachbedienteil fest, meist 30 Minuten.": "The climate session holds the target temperature for this long. It starts the heater as soon as it gets colder inside. How long a single heating run lasts is set by the roof unit, usually 30 minutes.",
    "Temperaturen": "Temperatures",
    "Heizlauf": "Heating run",
    "Bordspannung": "Supply voltage",
    "Verbrauch je Heizlauf": "Fuel per heating run",
    "CSV exportieren": "Export CSV",
    "Verlauf löschen": "Clear history",
    "Gerät": "Device",
    "Nicht verbunden": "Not connected",
    "„Verbinden“ zeigt beide Geräte: Webasto-RX-… sitzt im Fahrzeug, Webasto-TX-… ist die Fernbedienung, die über Funk mit dem Fahrzeug spricht. Danach verbindet sich die App von selbst mit dem zuletzt gewählten Gerät. Zum Wechseln auf „Trennen“ tippen und neu verbinden.": "“Connect” lists both devices: Webasto-RX-… sits in the vehicle, Webasto-TX-… is the remote that talks to the vehicle over radio. After that the app connects to the device you chose last by itself. To switch, tap “Disconnect” and connect again.",
    "Zugang": "Access",
    "Keine Passphrase gespeichert.": "No passphrase stored.",
    "Passphrase (BLE_PASSPHRASE, mindestens 12 Zeichen)": "Passphrase (BLE_PASSPHRASE, at least 12 characters)",
    "Speichern": "Save",
    "Vergessen": "Forget",
    "Gespeichert wird nur ein daraus abgeleiteter Schlüssel, nicht die Passphrase selbst. Sie gilt für Fahrzeug und Fernbedienung.": "Only a key derived from it is stored, not the passphrase itself. It applies to the vehicle and the remote.",
    "Sendeleistung (LoRa) dieses Geräts": "LoRa transmit power of this device",
    "Verbundenes Gerät: {0}": "Connected device: {0}",
    "Verbundenes Gerät: –": "Connected device: –",
    "über dem Standard (10 dBm)": "above the default (10 dBm)",
    "Auto": "Auto",
    "Standard 10": "Default 10",
    "Setzen": "Set",
    "Gilt nur für das verbundene Gerät, nichts geht über Funk. Auto beginnt mit 5 dBm und geht bei fehlender Antwort in 5-dB-Schritten bis 20 dBm; das Fahrzeug folgt der Fernbedienung. Nach einem Neustart gilt wieder Auto.": "Applies to the connected device only, nothing goes over radio. Auto starts at 5 dBm and rises in 5 dB steps up to 20 dBm when there is no answer; the vehicle follows the remote. After a restart Auto applies again.",
    "Anzeige erst ab neuer Firmware. ": "Display needs newer firmware. ",
    "Anzeige": "Display",
    "Farbschema": "Color scheme",
    "Automatisch": "Automatic",
    "Hell": "Light",
    "Dunkel": "Dark",
    "Nachtlicht (gedimmt)": "Night light (dimmed)",
    "Kraftstoff anzeigen als": "Show fuel as",
    "Verbrauchte Menge (ml)": "Amount used (ml)",
    "Verbrauchsrate (l/h)": "Rate (l/h)",
    "24-Stunden-Uhr": "24-hour clock",
    "Bildschirm anlassen": "Keep screen on",
    "Daten": "Data",
    "Demo-Modus": "Demo mode",
    "App": "App",
    "Als App installieren": "Install as app",
    "Zum Installieren im Browsermenü „Zum Startbildschirm hinzufügen“ wählen.": "To install, choose “Add to home screen” in the browser menu.",
    "Version": "Version",
    "Übersicht": "Overview",
    "Klima": "Climate",
    "Verlauf": "History",
    "Einstellungen": "Settings",
    "Heizung ausschalten?": "Switch the heater off?",
    "Abbrechen": "Cancel",
    "Ausschalten": "Switch off",
    "Voreinstellungen": "Presets",
    "Zieltemperatur senken": "Lower target temperature",
    "Zieltemperatur erhöhen": "Raise target temperature",
    "Dauer": "Duration",
    "Zeitraum": "Time range",
    "Sendeleistung in dBm": "Transmit power in dBm",
    "Schnellauswahl Sendeleistung": "Transmit power quick select",
    "Hauptnavigation": "Main navigation",

    // ---- app.js ----
    "Daten {0}": "Data {0}",
    "aus": "off",
    "an": "on",
    "Verbrauchsrate": "Fuel rate",
    "letzter Lauf {0} ml": "last run {0} ml",
    "Verbrauch, dieser Lauf": "Fuel, this run",
    "Verbrauch, letzter Lauf": "Fuel, last run",
    "in Ordnung": "OK",
    "gestört": "faulty",
    "Nr. {0}, {1}": "No. {0}, {1}",
    "Fehler ist gespeichert": "Error is stored",
    "Klemme 30 verloren": "Terminal 30 lost",
    "Keine Klima-Sitzung": "No climate session",
    "Ziel {0} °C": "Target {0} °C",
    "bis {0}": "until {0}",
    "Wähle Ziel und Dauer und starte eine Sitzung.": "Choose a target and a duration and start a session.",
    "noch": "left",
    "Klima-Sitzung noch {0}": "Climate session: {0} left",
    "Funkkontakt zum Fahrzeug vor mehr als 4 min, Empfang {0} ({1} dBm, Rauschabstand {2} dB)": "Radio contact to the vehicle more than 4 min ago, reception {0} ({1} dBm, SNR {2} dB)",
    "Funkkontakt zum Fahrzeug vor {3} s, Empfang {0} ({1} dBm, Rauschabstand {2} dB)": "Radio contact to the vehicle {3} s ago, reception {0} ({1} dBm, SNR {2} dB)",
    "gut": "good",
    "schwach": "weak",
    "sehr schwach": "very weak",
    "Verlauf vom Receiver konnte nicht geladen werden: {0}": "History could not be loaded from the receiver: {0}",
    "Aktualisiert {0}": "Updated {0}",
    "Daten veraltet, letzte Aktualisierung {0}.": "Data outdated, last update {0}.",
    "Nicht verbunden.": "Not connected.",
    "Befehl läuft …": "Command running …",
    ", Status über Funk vom Fahrzeug": ", status over radio from the vehicle",
    "{0}: {1}, {2}, Firmware {3}": "{0}: {1}, {2}, firmware {3}",
    ", Sendeleistung {0}": ", transmit power {0}",
    "Sendeleistung Auto": "Transmit power Auto",
    "Sendeleistung {0} dBm?": "Transmit power {0} dBm?",
    "{0} dBm sind etwa {1} mW und liegen über dem Standard von 10 dBm (erlaubt sind 10 mW ERP im 433-MHz-Band, je nach Antennengewinn). Nur für den Antennentest verwenden. Nach einem Neustart gilt wieder Standard.": "{0} dBm is about {1} mW and above the default of 10 dBm (10 mW ERP are allowed in the 433 MHz band, depending on antenna gain). Use it for antenna tests only. After a restart the default applies again.",
    "{0} dBm setzen": "Set {0} dBm",
    "Sendeleistung {0} dBm": "Transmit power {0} dBm",
    "Innen": "Inside",
    "Kühlmittel": "Coolant",
    "Noch keine Daten in diesem Zeitraum": "No data in this time range yet",
    "Temperaturverlauf": "Temperature history",
    "Heizleistung in kW": "Heater power in kW",
    "Leistung": "Power",
    "Bordspannung in Volt": "Supply voltage in volts",
    "Spannung": "Voltage",
    "Gesamt {0} ml": "Total {0} ml",
    "Verbrauch je Heizlauf in ml": "Fuel per heating run in ml",
    "{0} Messpunkte seit {1}": "{0} samples since {1}",
    ", davon {0} Messpunkte vom Receiver (letzte 24 h)": ", {0} of them from the receiver (last 24 h)",
    " (nur im Arbeitsspeicher)": " (in memory only)",
    "Noch kein Verlauf aufgezeichnet.": "No history recorded yet.",
    "CSV exportiert": "CSV exported",
    "Export fehlgeschlagen": "Export failed",
    "Verlauf löschen?": "Clear history?",
    "Alle aufgezeichneten Messwerte werden entfernt. Das kann nicht rückgängig gemacht werden.": "All recorded values are removed. This cannot be undone.",
    "Löschen": "Delete",
    "Verlauf gelöscht": "History cleared",
    "Wird von diesem Browser nicht unterstützt.": "Not supported by this browser.",
    "Hält den Bildschirm an, solange die App sichtbar ist.": "Keeps the screen on while the app is visible.",
    "App installiert": "App installed",
    "Die App ist installiert.": "The app is installed.",
    "Passphrase gespeichert.": "Passphrase stored.",
    "Keine Passphrase gespeichert. Ohne sie lässt das Gerät keine Verbindung zu.": "No passphrase stored. Without it the device accepts no connection.",
    "Passphrase gespeichert": "Passphrase stored",
    "Verbindung fehlgeschlagen: {0}": "Connection failed: {0}",
    "Das Heizgerät läuft gerade ({0}). Es wird abgeschaltet und läuft kurz nach.": "The heater is running ({0}). It will be switched off and runs on briefly.",
    "Automatisches Verbinden wird hier nicht unterstützt. Bitte „Verbinden“ wählen.": "Automatic connecting is not supported here. Please choose “Connect”.",
    "Noch kein Gerät gekoppelt. Bitte einmal „Verbinden“ wählen.": "No device paired yet. Please choose “Connect” once.",
    "Demo-Modus aktiv": "Demo mode active",

    // ---- util.js ----
    "Komfort": "Comfort",
    "Eco": "Eco",
    "Frostschutz": "Frost protection",
    "Batterie leer": "Battery empty",
    "Fahrzeugbatterie laden oder den Motor kurz laufen lassen, danach erneut versuchen.": "Charge the vehicle battery or let the engine run briefly, then try again.",
    "Tank leer": "Tank empty",
    "Kraftstoff nachfüllen. Danach das Heizgerät erneut starten.": "Add fuel. Then start the heater again.",
    "Heizgerät defekt": "Heater faulty",
    "Heizgerät kurz stromlos machen und neu starten. Bei Wiederholung die Werkstatt aufsuchen.": "Disconnect the heater from power briefly and restart. If it happens again, see a workshop.",
    "Crash erkannt": "Crash detected",
    "Fahrzeug auf Schäden prüfen. Zündung aus und wieder ein, dann den Fehler am Bedienteil quittieren.": "Check the vehicle for damage. Switch the ignition off and on, then acknowledge the error on the control unit.",
    "Sonstige Störung": "Other fault",
    "Heizgerät aus- und wieder einschalten. Bleibt der Fehler, den Fehlerspeicher auslesen lassen.": "Switch the heater off and on. If the error stays, have the fault memory read out.",
    "Überhitzung": "Overheating",
    "Heizgerät abkühlen lassen. Luftwege und Kühlmittelstand prüfen, bevor erneut gestartet wird.": "Let the heater cool down. Check the air paths and the coolant level before starting again.",
    "Befehl nicht übernommen": "Command not accepted",
    "Zündung und Bus prüfen und den Befehl erneut senden.": "Check the ignition and the bus and send the command again.",
    "Nicht unterstützt": "Not supported",
    "Dieser Befehl wird vom Gerät nicht unterstützt.": "The device does not support this command.",
    "Kein Bus": "No bus",
    "Fahrzeug aufwecken oder die Verbindung zum Bus prüfen.": "Wake the vehicle or check the connection to the bus.",
    "Fehler {0}": "Error {0}",
    "Fehler": "Error",
    "Heizgerät aus- und wieder einschalten. Bleibt der Fehler, die Werkstatt aufsuchen.": "Switch the heater off and on. If the error stays, see a workshop.",
    "vor {0} s": "{0} s ago",
    "vor {0} min": "{0} min ago",
    "vor {0} h": "{0} h ago",
    "Zuheizer läuft": "Auxiliary heater running",
    "Unbekannt": "Unknown",
    "Standheizung: {0}": "Parking heater: {0}",
    "Fehler: {0}": "Error: {0}",
    "Innen {0} °C": "Inside {0} °C",
    "Außen {0} °C": "Outside {0} °C",
    "Kühlmittel {0} °C": "Coolant {0} °C",
    "Leistung {0} kW": "Power {0} kW",
    "Spannung {0} V": "Voltage {0} V",
    "Klima {0} °C, Rest {1} h": "Climate {0} °C, {1} h left",
    "Stand {0}": "As of {0}",
    "{0}. Gang": "Gear {0}",
    "höherer Gang (4./5.)": "higher gear (4/5)",
    "steht": "stationary",
    "ausgekuppelt": "clutch in",
    "nicht erkannt": "not detected",
    "{0} U/min": "{0} rpm",
    "läuft, {0}": "running, {0}",
    "läuft": "running",
    "Kupplung": "Clutch",
    "Bremse": "Brake",
    "{0} getreten": "{0} pressed",
    "nicht getreten": "not pressed",
    "eingelegt": "engaged",
    "nicht eingelegt": "not engaged",
    "offen": "open",
    "zu": "closed",
    "nur mit Zündung": "only with ignition",
    "Fernbedienung": "Remote",
    "Heizung über CAN": "Heater over CAN",
    "Heizung über W-Bus": "Heater over W-Bus",
    "Status über Funk vom Fahrzeug": "Status over radio from the vehicle",
    "Ziel erreicht": "Target reached",
    "Startet": "Starting",
    "Klima pausiert": "Climate paused",
    "Fühlerfehler": "Sensor fault",
    "Spannung zu niedrig": "Voltage too low",
    "Start fehlgeschlagen": "Start failed",
    "Wartet nach dem letzten Heizlauf": "Waiting after the last heating run",
    "Der Innenfühler liefert keinen Wert": "The inside sensor delivers no value",
    "Startet erst wieder bei mehr Bordspannung": "Starts again only with higher supply voltage",
    "Klima-Sitzung neu starten": "Restart the climate session",
    "Heizt": "Heating",
    "Nachlauf": "Run-on",
    "Lüftet": "Ventilating",
    "Klima wartet": "Climate waiting",
    "Wasserpumpe läuft nach": "Water pump runs on",
    "Vom Fahrzeug gestartet, Motor läuft": "Started by the vehicle, engine running",
    "Startet unter {0} °C": "Starts below {0} °C",
    "Klima bis {0}": "Climate until {0}",
    "angenommen": "assumed",
    "veraltet": "outdated",
    "Bus schläft": "Bus asleep",

    // ---- parser.js ----
    "Bereit": "Ready",
    "Heizung läuft": "Heater running",
    "Pause": "Pause",
    "Fehlgeschlagen": "Failed",
    "Ausstehend": "Pending",
    "OK": "OK",
    "OK, unbestätigt": "OK, unconfirmed",
    "Nicht übernommen": "Not accepted",
    "Belegt": "Busy",
    "Bus-Off": "Bus-off",
    "Zeitüberschreitung": "Timeout",
    "Zu wenig Speicher": "Out of memory",
    "Eingereiht": "Queued",
    "Gesendet": "Sent",
    "Bestätigt": "Confirmed",
    "Fertig": "Done",
    "Kein Fehler": "No error",
    "Batterie schwach": "Battery low",
    "Kraftstoff niedrig": "Fuel low",
    "Heizung defekt": "Heater faulty",
    "Crash-Abschaltung": "Crash shutdown",
    "Sonstiger Fehler": "Other error",
    "Firmware inkompatibel": "Firmware incompatible",
    "Ergebnis zu kurz": "Result too short",
    "Stufe {0}": "Stage {0}",
    "Ergebnis {0}": "Result {0}",
    "Ungültige Sendeleistung {0}": "Invalid transmit power {0}",
    "Unbekannter Befehl {0}": "Unknown command {0}",
    "Auto, gerade {0} dBm": "Auto, currently {0} dBm",
    "{0} min": "{0} min",
    "{0} h {1} min": "{0} h {1} min",
    "Verlauf: Paket zu kurz": "History: packet too short",
    "Verlauf unvollständig (Paket fehlt)": "History incomplete (packet missing)",
    "Verlauf: ungültiger Kopf": "History: invalid header",
    "Verlauf: Format nicht unterstützt": "History: format not supported",
    "Verlauf: Kopf fehlt": "History: header missing",
    "Verlauf: ungültiges Paket": "History: invalid packet",
    "Verlauf: zu viele Messpunkte": "History: too many samples",
    "Verlauf: ungültiges Ende": "History: invalid end",
    "Verlauf vom Receiver abgebrochen": "History aborted by the receiver",
    "Verlauf unvollständig": "History incomplete",
    "Verlauf: unbekanntes Paket": "History: unknown packet",

    // ---- ble.js ----
    "Mindestens {0} Zeichen": "At least {0} characters",
    "Web Bluetooth nicht verfügbar": "Web Bluetooth not available",
    "Suche Gerät …": "Searching for device …",
    "Gerät nicht in Reichweite": "Device out of range",
    "Verbinde …": "Connecting …",
    "Firmware inkompatibel (BLE-Profil v2 nötig)": "Firmware incompatible (BLE profile v2 needed)",
    "Verbunden": "Connected",
    "Passphrase falsch": "Wrong passphrase",
    "Passphrase fehlt": "Passphrase missing",
    "Anmeldung: Zeitüberschreitung": "Login: timeout",
    "Passphrase falsch oder fremdes Gerät": "Wrong passphrase or foreign device",
    "Anmeldung fehlgeschlagen": "Login failed",
    "Verbindung getrennt": "Connection lost",
    "Verbindung fehlgeschlagen": "Connection failed",
    "Getrennt, neuer Versuch in {0} s": "Disconnected, retrying in {0} s",
    "Verlauf: Zeitüberschreitung": "History: timeout",
    "Kein Verlauf auf diesem Gerät": "No history on this device",
    "Befehl läuft noch": "A command is still running",
    "Senden fehlgeschlagen: {0}": "Sending failed: {0}",
    "Verbunden (Demo)": "Connected (demo)",

    // ---- charts.js, history.js ----
    "Lauf": "Run"
  };

  var CSV_HEAD_EN = ['Time', 'Phase', 'Phase_Text', 'Power_W', 'Fuel_ml', 'Coolant_C', 'Inside_C', 'Outside_C', 'Voltage_V', 'Climate_Status', 'Target_C', 'Gap'];

  function detect() {
    if (!root.document) return 'de';
    try {
      var m = /[?&]lang=(en|de)\b/.exec((root.location && root.location.search) || '');
      if (m) return m[1];
    } catch (e) { /* no location */ }
    try {
      var s = root.localStorage && root.localStorage.getItem('lang');
      if (s === 'en' || s === 'de') return s;
    } catch (e) { /* no storage */ }
    var nav = root.navigator || {};
    var l = (nav.languages && nav.languages[0]) || nav.language || '';
    return !l || /^de\b/i.test(l) ? 'de' : 'en';
  }

  var lang = detect();

  function t(key) {
    var s = lang === 'en' && Object.prototype.hasOwnProperty.call(EN, key) ? EN[key] : key;
    for (var i = 1; i < arguments.length; i++) s = s.split('{' + (i - 1) + '}').join(String(arguments[i]));
    return s;
  }

  function norm(s) { return s.replace(/\s+/g, ' ').trim(); }

  // Translates the static page: text nodes, aria-label, title, and the two list items with markup.
  function apply(doc) {
    if (!doc) return;
    if (doc.documentElement) doc.documentElement.lang = lang;
    if (lang !== 'en' || !doc.createTreeWalker) return;
    if (doc.title) doc.title = t(doc.title);
    var w = doc.createTreeWalker(doc.body, 4 /* SHOW_TEXT */), n, list = [];
    while ((n = w.nextNode())) list.push(n);
    list.forEach(function (node) {
      var p = node.parentNode, raw = node.nodeValue;
      if (p && /^(SCRIPT|STYLE)$/.test(p.nodeName)) return;
      var key = norm(raw);
      if (!key || !Object.prototype.hasOwnProperty.call(EN, key)) return;
      node.nodeValue = raw.replace(/\S[\s\S]*\S|\S/, EN[key]);
    });
    Array.prototype.forEach.call(doc.querySelectorAll('[aria-label],[title]'), function (el) {
      ['aria-label', 'title'].forEach(function (a) {
        var v = el.getAttribute(a);
        if (v && Object.prototype.hasOwnProperty.call(EN, v)) el.setAttribute(a, EN[v]);
      });
    });
    Array.prototype.forEach.call(doc.querySelectorAll('[data-i18n-html]'), function (el) {
      var k = el.getAttribute('data-i18n-html');
      if (Object.prototype.hasOwnProperty.call(EN, k)) el.innerHTML = EN[k];
    });
  }

  var api = {
    t: t, apply: apply, EN: EN,
    get lang() { return lang; },
    setLang: function (l) { lang = l === 'en' ? 'en' : 'de'; },
    get dec() { return lang === 'en' ? '.' : ','; },
    get locale() { return lang === 'en' ? 'en-US' : 'de-DE'; },
    csvHeader: function (german) { return lang === 'en' ? CSV_HEAD_EN : german; }
  };
  if (typeof module === 'object' && module.exports) module.exports = api;
  root.I18n = api;
}(typeof window !== 'undefined' ? window : globalThis));
