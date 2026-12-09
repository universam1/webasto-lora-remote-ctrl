// Device setup over BLE (docs/ble-pwa.md): secrets are written to a device during its provisioning
// window. Pure encoders and validation plus the setup flow; no DOM, usable in browser and Node.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory(require('./i18n.js'), require('./blecrypto.js'));
  else root.Setup = factory(root.I18n, root.BleCrypto);
}(typeof self !== 'undefined' ? self : this, function (I, BC) {
  'use strict';
  var _t = I.t;

  var OP = { SET: 0x30, CLEAR: 0x31, COMMIT: 0x32, NET_SET: 0x34, NET_COMMIT: 0x35, VICTRON_SET: 0x36 };  // NET_*, VICTRON_SET: normal connection; NET_* WiFi and MQTT only
  var TYPE = { LORA: 1, BLE: 2, WIFI: 3, MQTT: 4 };
  var ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  var CODE_LEN = 10;
  var MAX_CMD = 224;                 // plaintext of one command, op and cmdId included
  var LIM = { ssid: 32, user: 64, password: 64, anonymousId: 32, broker: 64 };
  var NAME = { ssid: 'SSID', user: 'Benutzer', password: 'Passwort', anonymousId: 'Anonyme Identität', broker: 'Broker' };
  var CODE_RE = new RegExp('^[' + ALPHABET + ']{' + CODE_LEN + '}$');
  var enc = function (s) { return new TextEncoder().encode(s); };

  function normalizeCode(s) { return String(s === undefined || s === null ? '' : s).replace(/[\s-]+/g, '').toUpperCase(); }
  function validCode(s) { return CODE_RE.test(normalizeCode(s)); }

  function utf8Len(s) { return enc(String(s === undefined || s === null ? '' : s)).length; }

  function concat(parts) {
    var n = 0, i;
    for (i = 0; i < parts.length; i++) n += parts[i].length;
    var out = new Uint8Array(n), o = 0;
    for (i = 0; i < parts.length; i++) { out.set(parts[i], o); o += parts[i].length; }
    return out;
  }

  // [len u8][utf8 bytes]; throws above max bytes.
  function encodeString(s, max) {
    var b = enc(String(s === undefined || s === null ? '' : s));
    if (b.length > max) throw new Error(_t('Text länger als {0} Byte', max));
    return concat([Uint8Array.of(b.length), b]);
  }

  // slot 0 is WPA2-Enterprise (PEAP: user, anonymousId), slots 1 and 2 are WPA2-PSK (user and anonymousId stay empty).
  function encodeWifiSlot(slot, w) {
    if (slot !== 0 && slot !== 1 && slot !== 2) throw new Error(_t('Ungültiger WLAN-Platz {0}', slot));
    w = w || {};
    var peap = slot === 0;
    return concat([Uint8Array.of(slot), encodeString(w.ssid, LIM.ssid), encodeString(peap ? w.user : '', LIM.user),
      encodeString(w.password, LIM.password), encodeString(peap ? w.anonymousId : '', LIM.anonymousId)]);
  }

  function parsePort(p) {
    var s = String(p === undefined || p === null ? '' : p).trim();
    if (!/^\d{1,5}$/.test(s)) return 0;
    var n = parseInt(s, 10);
    return n >= 1 && n <= 65535 ? n : 0;
  }

  function encodeMqtt(m) {
    m = m || {};
    var port = typeof m.port === 'number' ? (m.port >= 1 && m.port <= 65535 && m.port === Math.floor(m.port) ? m.port : 0) : parsePort(m.port);
    if (!port) throw new Error(_t('MQTT: Port 1 bis 65535'));
    if (utf8Len(m.broker) < 1) throw new Error(_t('MQTT: Broker fehlt'));
    return concat([Uint8Array.of(port & 255, port >> 8), encodeString(m.broker, LIM.broker), encodeString(m.user, LIM.user), encodeString(m.password, LIM.password)]);
  }

  // [op][cmdId][args], at most MAX_CMD bytes.
  function encodeCommand(op, cmdId, args) {
    if (!(cmdId >= 1 && cmdId <= 255)) throw new Error(_t('Ungültige Befehlsnummer {0}', cmdId));
    var a = args || new Uint8Array(0);
    if (2 + a.length > MAX_CMD) throw new Error(_t('Befehl länger als {0} Byte', MAX_CMD));
    return concat([Uint8Array.of(op, cmdId), a]);
  }

  // Arguments of SET: [type][payload]. LoRa key exactly 16 bytes, BLE key exactly 32.
  function setArgs(type, payload) {
    var p = payload || new Uint8Array(0);
    if (type === TYPE.LORA && p.length !== 16) throw new Error(_t('LoRa-Schlüssel: genau 16 Byte'));
    if (type === TYPE.BLE && p.length !== 32) throw new Error(_t('BLE-Schlüssel: genau 32 Byte'));
    if (type < TYPE.LORA || type > TYPE.MQTT) throw new Error(_t('Unbekannter Typ {0}', type));
    return concat([Uint8Array.of(type), p]);
  }
  function buildSet(cmdId, type, payload) { return encodeCommand(OP.SET, cmdId, setArgs(type, payload)); }
  function buildClear(cmdId) { return encodeCommand(OP.CLEAR, cmdId); }
  function buildCommit(cmdId) { return encodeCommand(OP.COMMIT, cmdId); }

  // ---------- validation ----------
  // f = { code, bleKey and loraKey (the keys stored on the phone, or null), wifi: [{ssid, user, password, anonymousId} x3], mqtt: {broker, port, user, password} }
  // Returns a list of { field, text }; empty = valid. The code comes last: everything else can be filled in before the device window opens.
  // Field keys: ssid0..2, user0, anon0, pass0..2, broker, port, muser, mpass, none, code.
  function codeErrors(code) {
    var c = normalizeCode(code), bad = '', i;
    if (!c) return [{ field: 'code', text: _t('Einrichtungscode fehlt: am Gerät im Menü Einrichten starten und den Code vom Display eintragen') }];
    for (i = 0; i < c.length; i++) if (ALPHABET.indexOf(c.charAt(i)) < 0 && bad.indexOf(c.charAt(i)) < 0) bad += c.charAt(i);
    if (bad) return [{ field: 'code', text: _t('Einrichtungscode: ungültig sind {0} (erlaubt: A–Z ohne I und O, 2–9)', bad) }];
    if (c.length !== CODE_LEN) return [{ field: 'code', text: _t('Einrichtungscode: {0} von {1} Zeichen', c.length, CODE_LEN) }];
    return [];
  }

  function filledWifi(w) { return !!(w && w.ssid); }
  function filledMqtt(m) { return !!(m && m.broker); }

  // Blanks at the edges of names (SSID, users, broker) come from phone keyboards and break the login (MQTT rc=5).
  // Passwords stay as typed: a blank can be part of them.
  function trim(s) { return String(s === undefined || s === null ? '' : s).trim(); }
  function cleanForm(f) {
    var o = Object.assign({}, f);
    o.wifi = (f.wifi || []).map(function (w) { w = w || {}; return Object.assign({}, w, { ssid: trim(w.ssid), user: trim(w.user), anonymousId: trim(w.anonymousId) }); });
    var m = f.mqtt || {};
    o.mqtt = Object.assign({}, m, { broker: trim(m.broker), user: trim(m.user), port: trim(m.port) });
    return o;
  }

  // Errors of the WLAN and MQTT fields only (f already cleaned).
  function netErrors(f) {
    var errs = [];
    function add(field, text) { errs.push({ field: field, text: text }); }
    function limit(field, where, key, value) {
      if (utf8Len(value) > LIM[key]) add(field, _t('{0}: {1} ist länger als {2} Byte', where, _t(NAME[key]), LIM[key]));
    }
    var wifi = f.wifi || [], i;
    for (i = 0; i < 3; i++) {
      var w = wifi[i] || {}, where = _t('WLAN {0}', i + 1);
      if (!w.ssid) {
        if (w.password || (i === 0 && (w.user || w.anonymousId))) add('ssid' + i, _t('WLAN {0}: SSID fehlt', i + 1));
        continue;
      }
      limit('ssid' + i, where, 'ssid', w.ssid);
      limit('pass' + i, where, 'password', w.password);
      if (i === 0) {
        limit('user0', where, 'user', w.user);
        limit('anon0', where, 'anonymousId', w.anonymousId);
      }
    }

    var m = f.mqtt || {};
    if (!m.broker) {
      if (m.user || m.password) add('broker', _t('MQTT: Broker fehlt'));
    } else {
      limit('broker', 'MQTT', 'broker', m.broker);
      limit('muser', 'MQTT', 'user', m.user);
      limit('mpass', 'MQTT', 'password', m.password);
      if (!parsePort(m.port)) add('port', _t('MQTT: Port 1 bis 65535'));
    }

    return errs;
  }
  function filledNet(f) { return filledMqtt(f.mqtt) || (f.wifi || []).some(filledWifi); }

  function validate(f) {
    f = cleanForm(f);
    var errs = netErrors(f);
    if (!errs.length && !(f.loraKey || f.bleKey || filledNet(f))) errs.push({ field: 'none', text: _t('Nichts zum Einrichten eingetragen.') });
    return errs.concat(codeErrors(f.code));
  }

  // WLAN and MQTT change on a connected device: no code, no keys.
  function validateNet(f) {
    f = cleanForm(f);
    var errs = netErrors(f);
    if (!errs.length && !filledNet(f)) errs.push({ field: 'none', text: _t('Nichts zum Einrichten eingetragen.') });
    return errs;
  }

  // The steps for a validated input. role 1 (sender): MQTT is skipped, WLAN is used for firmware updates. bleKey: the derived K or null.
  function buildSteps(f, role, bleKey) {
    var steps = [], skipped = false, i;
    if (f.loraKey) steps.push({ label: _t('LoRa-Schlüssel'), type: TYPE.LORA, payload: f.loraKey });
    var wifi = f.wifi || [];
    for (i = 0; i < 3; i++) {
      if (!filledWifi(wifi[i])) continue;
      steps.push({ label: _t('WLAN {0}', i + 1), type: TYPE.WIFI, payload: encodeWifiSlot(i, wifi[i]) });
    }
    if (filledMqtt(f.mqtt)) {
      if (role === 1) skipped = true;
      else steps.push({ label: 'MQTT', type: TYPE.MQTT, payload: encodeMqtt(f.mqtt) });
    }
    if (bleKey) steps.push({ label: _t('BLE-Schlüssel'), type: TYPE.BLE, payload: bleKey });
    return { steps: steps, skipped: skipped };
  }

  // ---------- flow ----------
  // dev: object with connectProv(code), provSend(op, args), disconnect() (the Ble wrapper). progress(text) is optional.
  function say(progress, text) { if (progress) progress(text); }

  async function connect(dev, code, progress) {
    say(progress, _t('Verbinde mit dem Gerät …'));
    var c;
    try { c = await dev.connectProv(code); }
    catch (e) { return { ok: false, text: _t('Verbindung fehlgeschlagen: {0}', e && e.message ? e.message : e) }; }
    if (!c || !c.ok) return { ok: false, cancelled: !!(c && c.cancelled), auth: !!(c && c.auth), text: c && c.text ? c.text : '' };
    return { ok: true, info: c.info };
  }

  // COMMIT: the device answers Ok, then reboots. A link drop after the Ok result is success; a drop
  // without the result is unconfirmed.
  async function commit(dev, progress) {
    say(progress, _t('Übernehme und starte das Gerät neu …'));
    var r = await dev.provSend(OP.COMMIT, new Uint8Array(0));
    dev.disconnect();
    if (r.ok) return { ok: true };
    if (!r.result) return { ok: false, unconfirmed: true, text: _t('Keine Bestätigung vom Gerät. Es hat möglicherweise neu gestartet, die Werte sind dann übernommen.') };
    return { ok: false, text: _t('Übernehmen fehlgeschlagen: {0}', r.text) };
  }

  function failText(label, r) { return _t('{0}: {1}', label, r.text); }

  async function runSetup(dev, f, progress) {
    f = cleanForm(f);
    var errs = validate(f);
    if (errs.length) return { ok: false, invalid: true, field: errs[0].field, text: errs[0].text };
    var c = await connect(dev, normalizeCode(f.code), progress);
    if (!c.ok) return c;
    var role = c.info.role, plan;
    try {
      plan = buildSteps(f, role, f.bleKey || null);
    } catch (e) { dev.disconnect(); return { ok: false, role: role, text: e && e.message ? e.message : String(e) }; }
    if (!plan.steps.length) {
      dev.disconnect();
      return { ok: false, role: role, text: _t('Nichts zu senden: MQTT gilt nur für den Receiver.') };
    }
    for (var i = 0; i < plan.steps.length; i++) {
      var st = plan.steps[i];
      say(progress, _t('Sende {0} ({1} von {2}) …', st.label, i + 1, plan.steps.length));
      var r = await dev.provSend(OP.SET, setArgs(st.type, st.payload));
      if (!r.ok) { dev.disconnect(); return { ok: false, role: role, text: failText(st.label, r) }; }
    }
    var cm = await commit(dev, progress);
    if (!cm.ok) { cm.role = role; return cm; }
    var text = _t('Fertig. Das Gerät startet neu.');
    if (plan.skipped) text += ' ' + _t('MQTT wurde übersprungen, es gilt nur für den Receiver.');
    if (!f.bleKey && !f.loraKey) text += ' ' + _t('Achtung: keine Schlüssel gesendet, das Gerät behält seine bisherigen. Unter Zugang die Passphrase speichern und erneut einrichten.');
    return { ok: true, role: role, sent: plan.steps.map(function (s) { return s.label; }), skipped: plan.skipped, text: text };
  }

  var BUSY = 5;  // CmdResult Busy

  // WLAN and MQTT over the normal connection (ops 0x34 and 0x35). dev: the connected Ble instance with provSend().
  // role 1 (sender): MQTT is skipped. Keys are never sent. After an Ok NET_COMMIT the device restarts and the link
  // drops; dev is not disconnected here, so its normal reconnect runs.
  async function runNetChange(dev, f, role, progress) {
    f = cleanForm(f);
    var errs = validateNet(f);
    if (errs.length) return { ok: false, invalid: true, field: errs[0].field, text: errs[0].text };
    var plan;
    try { plan = buildSteps({ wifi: f.wifi, mqtt: f.mqtt }, role, null); }
    catch (e) { return { ok: false, role: role, text: e && e.message ? e.message : String(e) }; }
    if (!plan.steps.length) return { ok: false, role: role, text: _t('Nichts zu senden: MQTT gilt nur für den Receiver.') };
    var busyText = _t('Gerät beschäftigt (Heizung läuft oder Einrichtung offen). Später erneut versuchen.');
    function isBusy(r) { return !!(r.result && r.result.result === BUSY); }
    for (var i = 0; i < plan.steps.length; i++) {
      var st = plan.steps[i];
      say(progress, _t('Sende {0} ({1} von {2}) …', st.label, i + 1, plan.steps.length));
      var r = await dev.provSend(OP.NET_SET, setArgs(st.type, st.payload));
      if (!r.ok) return { ok: false, role: role, busy: isBusy(r), text: isBusy(r) ? busyText : failText(st.label, r) };
    }
    say(progress, _t('Übernehme und starte das Gerät neu …'));
    var c = await dev.provSend(OP.NET_COMMIT, new Uint8Array(0));
    if (!c.ok) {
      if (!c.result) return { ok: false, role: role, unconfirmed: true, text: _t('Keine Bestätigung vom Gerät. Es hat möglicherweise neu gestartet.') };
      return { ok: false, role: role, busy: isBusy(c), text: isBusy(c) ? busyText : _t('Übernehmen fehlgeschlagen: {0}', c.text) };
    }
    var text = _t('Übernommen. Das Gerät startet neu.');
    if (plan.skipped) text += ' ' + _t('MQTT wurde übersprungen, es gilt nur für den Receiver.');
    return { ok: true, role: role, sent: plan.steps.map(function (s) { return s.label; }), skipped: plan.skipped, text: text };
  }

  var UNSUPPORTED = 4, NOT_ADOPTED = 3;  // CmdResult Unsupported, NotAdopted
  var VICTRON_KEY_RE = /^[0-9a-f]{32}$/i;

  // The 'Instant readout' key of VictronConnect: 32 hex characters, blanks and a leading 0x are ignored.
  // Empty text clears the key on the device. Returns { ok, clear, key } (key: 16 bytes, empty when clearing) or { ok: false, text }.
  function parseVictronKey(text) {
    var s = String(text === undefined || text === null ? '' : text).replace(/\s+/g, '').replace(/^0x/i, '');
    if (!s) return { ok: true, clear: true, key: new Uint8Array(0) };
    if (!VICTRON_KEY_RE.test(s)) return { ok: false, text: _t('Victron-Key: genau 32 Hex-Zeichen (0–9, A–F)') };
    var key = new Uint8Array(16);
    for (var i = 0; i < 16; i++) key[i] = parseInt(s.substr(i * 2, 2), 16);
    if (key.every(function (b) { return b === 0; })) return { ok: false, text: _t('Victron-Key: nur Nullen sind ungültig') };
    return { ok: true, clear: false, key: key };
  }

  // Sends the Victron key (op 0x36) over the normal connection; empty text clears it. The device applies it at once.
  async function runVictronKey(dev, text, progress) {
    var k = parseVictronKey(text);
    if (!k.ok) return { ok: false, invalid: true, text: k.text };
    say(progress, k.clear ? _t('Lösche den Victron-Key …') : _t('Sende den Victron-Key …'));
    var r = await dev.provSend(OP.VICTRON_SET, k.key);
    if (r.ok) return { ok: true, clear: k.clear, text: k.clear ? _t('Victron-Key gelöscht.') : _t('Victron-Key gesendet. Das Gerät nutzt ihn sofort.') };
    var code = r.result ? r.result.result : undefined;
    if (code === BUSY) return { ok: false, busy: true, text: _t('Gerät beschäftigt (Heizung läuft oder Einrichtung offen). Später erneut versuchen.') };
    if (code === UNSUPPORTED) return { ok: false, text: _t('Victron-Key abgelehnt: nur der Receiver nimmt ihn an, und er darf nicht nur aus Nullen bestehen.') };
    if (code === NOT_ADOPTED) return { ok: false, text: _t('Das Gerät konnte den Victron-Key nicht speichern.') };
    return { ok: false, text: failText(_t('Victron-Key'), r) };
  }

  async function runClear(dev, f, progress) {
    var errs = codeErrors(f.code);
    if (errs.length) return { ok: false, invalid: true, field: errs[0].field, text: errs[0].text };
    var c = await connect(dev, normalizeCode(f.code), progress);
    if (!c.ok) return c;
    say(progress, _t('Lösche die Werte auf dem Gerät …'));
    var r = await dev.provSend(OP.CLEAR, new Uint8Array(0));
    if (!r.ok) { dev.disconnect(); return { ok: false, role: c.info.role, text: failText(_t('Löschen'), r) }; }
    var cm = await commit(dev, progress);
    if (!cm.ok) { cm.role = c.info.role; return cm; }
    return { ok: true, role: c.info.role, text: _t('Alles gelöscht. Das Gerät startet neu, ohne Schlüssel, WLAN und MQTT. Zum Verbinden neu einrichten (am Gerät im Menü „Einrichten“).') };
  }

  return {
    OP: OP, TYPE: TYPE, ALPHABET: ALPHABET, CODE_LEN: CODE_LEN, MAX_CMD: MAX_CMD, LIM: LIM,
    normalizeCode: normalizeCode, validCode: validCode, utf8Len: utf8Len, cleanForm: cleanForm,
    parsePort: parsePort, encodeString: encodeString, encodeWifiSlot: encodeWifiSlot, encodeMqtt: encodeMqtt,
    encodeCommand: encodeCommand, setArgs: setArgs, buildSet: buildSet, buildClear: buildClear, buildCommit: buildCommit,
    validate: validate, validateNet: validateNet, codeErrors: codeErrors, buildSteps: buildSteps, runSetup: runSetup, runClear: runClear,
    runNetChange: runNetChange, parseVictronKey: parseVictronKey, runVictronKey: runVictronKey
  };
}));
