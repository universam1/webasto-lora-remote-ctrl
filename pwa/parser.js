// Parser for the BLE profile (lib/webasto_core/ble_profile.h). No DOM, usable in browser and Node.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Parser = factory();
}(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  var I = typeof module === 'object' && module.exports ? require('./i18n.js') : (typeof self !== 'undefined' ? self : this).I18n;
  var _t = I.t;

  var STATUS_VERSION = 1, STATUS_LEN = 34;   // minimum accepted; 35 adds TX power, 41 the vehicle block, 43 the body block, 53 the solar block
  var STATUS_LEN_VEHICLE = 41, STATUS_LEN_BODY = 43, STATUS_LEN_SOLAR = 53;
  var SOLAR_PV_UNKNOWN = 0xFFFF, SOLAR_YIELD_UNKNOWN = 0xFFFF, SOLAR_STATE_UNKNOWN = 0xFF, SOLAR_ERROR_UNKNOWN = 0xFF;
  var RPM_UNKNOWN = 0xFFFF, SPEED_UNKNOWN = 0xFFFF, FUEL_UNKNOWN = 0xFF, GEAR_UNKNOWN = 0xFF;
  var GEAR = { NONE: 0, HIGHER: 4 }; // derived in the firmware from rpm / speed: 0 none, 1..3, 4 = 4th or 5th
  var OP = { HEAT: 1, STOP: 2, CLIMATE_SET: 3, CLIMATE_OFF: 4, QUERY: 5, TX_POWER: 6, HISTORY_GET: 7, TIME_SET: 8, TRIPS_GET: 0x20, UPDATE: 0x33, CONSOLE: 0x37 };
  // LoRa TX power of the connected device in dBm (not stored on the device, 10 dBm after every reboot)
  var TX_DBM_MIN = 2, TX_DBM_MAX = 20, TX_DBM_DEFAULT = 10, TX_DBM_LEGAL = 10;
  var TX_QUICK = [2, 10, 20]; // quick chips: Min, Standard, Power
  var STAGE = { QUEUED: 0, SENT: 1, ACKED: 2, DONE: 3, FAILED: 4 };
  var INT16_MIN = -32768, ODO_UNKNOWN = 0xFFFFFFFF;

  var PHASE_TEXT = ['Unbekannt', 'Aus', 'Heizt', 'Nachlauf', 'Lüftet', 'Fehler'];
  var ERROR_TEXT = {
    0: 'Kein Fehler', 1: 'Boardbatterie schwach', 2: 'Kraftstoff niedrig', 3: 'Heizung defekt',
    4: 'Crash-Abschaltung', 5: 'Sonstiger Fehler', 6: 'Überhitzung',
    8: 'Befehl nicht übernommen', 9: 'Nicht unterstützt', 10: 'Kein Bus'
  };
  // Device state of the Victron SmartSolar charger (Victron BLE advertisement, device state).
  var SOLAR_STATE = {
    0: 'Aus', 1: 'Sparmodus', 2: 'Fehler', 3: 'Laden (Bulk)', 4: 'Laden (Absorption)', 5: 'Erhaltungsladung (Float)',
    6: 'Lagerung', 7: 'Ausgleichsladung', 9: 'Wechselrichter', 11: 'Netzteil', 245: 'Startet', 247: 'Laden (wiederholte Absorption)',
    248: 'Regeneration', 249: 'Boardbatterie geschützt', 252: 'Externe Steuerung'
  };
  var CLIMATE_TEXT = ['Aus', 'Bereit', 'Startet', 'Heizung läuft', 'Pause', 'Fühlerfehler', 'Boardbatterie zu niedrig', 'Fehlgeschlagen'];
  var RESULT_TEXT = ['Ausstehend', 'OK', 'OK, unbestätigt', 'Nicht übernommen', 'Nicht unterstützt', 'Belegt', 'Kein Bus', 'Bus-Off', 'Zeitüberschreitung', 'Zu wenig Speicher'];
  var STAGE_TEXT = ['Eingereiht', 'Gesendet', 'Bestätigt', 'Fertig', 'Fehlgeschlagen'];
  // Texts of the firmware update (op 0x33), by result code; the stage decides whether DONE or FAILED applies.
  var UPDATE_FAILED_TEXT = {
    3: 'Schon auf dem neuesten Stand',
    4: 'Kein eingerichtetes WLAN in Reichweite, oder keins eingerichtet (unter „Gerät einrichten“)',
    5: 'Gerät beschäftigt (Heizung läuft, ein Befehl oder eine Einrichtung ist in Arbeit)',
    8: 'WLAN oder Download: Zeitüberschreitung',
    9: 'Download oder Installation fehlgeschlagen, das Gerät behält seine bisherige Firmware'
  };
  var UPDATE_DONE_TEXT = { 1: 'Installiert. Das Gerät startet in etwa 2 s neu.' };
  var UPDATE_QUEUED_TEXT = 'Läuft, das kann bis zu 5 Minuten dauern';
  var ROLE_TEXT = ['Receiver', 'Sender'];
  var TRANSPORT_TEXT = ['CAN', 'W-BUS', 'kein'];

  function incompatible() { var e = new Error(_t('Firmware inkompatibel')); e.code = 'INCOMPATIBLE'; return e; }

  function asView(x) {
    if (x instanceof DataView) return x;
    if (ArrayBuffer.isView(x)) return new DataView(x.buffer, x.byteOffset, x.byteLength);
    return new DataView(x);
  }

  function temp(dC) { return dC === INT16_MIN ? null : dC / 10; }

  function solarStateText(code) {
    return Object.prototype.hasOwnProperty.call(SOLAR_STATE, code) ? _t(SOLAR_STATE[code]) : _t('Laderegler-Zustand {0}', code);
  }

  function parseStatus(input) {
    var dv = asView(input);
    if (dv.byteLength < STATUS_LEN || dv.getUint8(0) !== STATUS_VERSION) throw incompatible();
    var f = dv.getUint8(1), e = dv.getUint8(2);
    var raw = {
      powerW: dv.getUint16(4, true), fuelUsedMl: dv.getUint16(6, true), fuelRate_mlph: dv.getUint16(8, true),
      interior_dC: dv.getInt16(10, true), outside_dC: dv.getInt16(12, true),
      coolant_dC: dv.getInt16(14, true), engineCoolant_dC: dv.getInt16(16, true),
      starter_mV: dv.getUint16(18, true), odometer_km: dv.getUint32(20, true),
      targetC: dv.getUint8(24), durationMin: dv.getUint16(25, true), remainingMin: dv.getUint16(27, true),
      rssi: dv.getInt8(29), snr: dv.getInt8(30), linkAgeS: dv.getUint8(31),
      lastCmdId: dv.getUint8(32), lastCmdResult: dv.getUint8(33)
    };
    // Byte 34 (current TX power in dBm) only exists in newer firmware (35 bytes); 34 bytes = old firmware = unknown.
    var txDbm = null;
    if (dv.byteLength >= 35) { var td = dv.getUint8(34); txDbm = td >= TX_DBM_MIN && td <= TX_DBM_MAX ? td : null; }
    // Bytes 35..40 (vehicle block) only in newer receiver firmware; shorter = unknown.
    var hasVeh = dv.byteLength >= STATUS_LEN_VEHICLE;
    raw.rpm = hasVeh ? dv.getUint16(35, true) : RPM_UNKNOWN;
    raw.speed_dKmh = hasVeh ? dv.getUint16(37, true) : SPEED_UNKNOWN;
    raw.fuelLevel_l = hasVeh ? dv.getUint8(39) : FUEL_UNKNOWN;
    var vf = hasVeh ? dv.getUint8(40) : 0;
    // Bytes 41..42 (body block: 0x470, 0x5E1, Zuheizer, gear) only in newer firmware; shorter = unknown.
    var hasBody = dv.byteLength >= STATUS_LEN_BODY;
    var bf = hasBody ? dv.getUint8(41) : 0;
    raw.gear = hasBody ? dv.getUint8(42) : GEAR_UNKNOWN;
    // Bytes 43..52 (board battery and solar block: Victron SmartSolar) only in newer receiver firmware; shorter or board battery 0 = none.
    var hasSolar = dv.byteLength >= STATUS_LEN_SOLAR;
    raw.board_mV = hasSolar ? dv.getUint16(43, true) : 0;
    raw.solarPv_W = hasSolar ? dv.getUint16(45, true) : SOLAR_PV_UNKNOWN;
    raw.solarYield_Wh = hasSolar ? dv.getUint16(47, true) : SOLAR_YIELD_UNKNOWN;
    raw.solarCurrent_dA = hasSolar ? dv.getInt16(49, true) : INT16_MIN;
    raw.solarState = hasSolar ? dv.getUint8(51) : SOLAR_STATE_UNKNOWN;
    raw.solarError = hasSolar ? dv.getUint8(52) : SOLAR_ERROR_UNKNOWN;
    var solar = null;
    if (raw.board_mV !== 0) {
      solar = {
        pvW: raw.solarPv_W === SOLAR_PV_UNKNOWN ? null : raw.solarPv_W,
        yieldWh: raw.solarYield_Wh === SOLAR_YIELD_UNKNOWN ? null : raw.solarYield_Wh,
        currentA: raw.solarCurrent_dA === INT16_MIN ? null : raw.solarCurrent_dA / 10,
        state: raw.solarState === SOLAR_STATE_UNKNOWN ? null : raw.solarState,
        stateText: raw.solarState === SOLAR_STATE_UNKNOWN ? null : solarStateText(raw.solarState),
        error: raw.solarError === SOLAR_ERROR_UNKNOWN ? null : raw.solarError
      };
    }
    return {
      version: 1,
      txDbm: txDbm,
      // TX power Auto: S_BODY bit 7 (43-byte layout); null = older firmware (no Auto, fixed level)
      txAuto: hasBody ? !!(bf & 0x80) : null,
      phase: f & 7, busAwake: !!(f & 8), climateActive: !!(f & 16), interiorValid: !!(f & 32),
      transportHealthy: !!(f & 64), ignitionOn: !!(f & 128),
      errorCode: e & 15, errorStored: !!(e & 16), kl30Lost: !!(e & 32), assumed: !!(e & 64), stale: !!(e & 128),
      climateStatus: dv.getUint8(3),
      powerW: raw.powerW, fuelUsedMl: raw.fuelUsedMl, fuelRate_mlph: raw.fuelRate_mlph,
      targetC: raw.targetC, durationMin: raw.durationMin, remainingMin: raw.remainingMin,
      rssi: raw.rssi, snr: raw.snr, linkAgeS: raw.linkAgeS,
      lastCmdId: raw.lastCmdId, lastCmdResult: raw.lastCmdResult,
      raw: raw,
      // display values (null = unknown)
      interior: temp(raw.interior_dC), outside: temp(raw.outside_dC),
      coolant: temp(raw.coolant_dC), engineCoolant: temp(raw.engineCoolant_dC),
      starterV: raw.starter_mV === 0 ? null : raw.starter_mV / 1000,  // starter battery (CAN 0x571)
      boardV: raw.board_mV === 0 ? null : raw.board_mV / 1000,        // board battery (Victron)
      odometer: raw.odometer_km === ODO_UNKNOWN ? null : raw.odometer_km,
      fuelRateLph: raw.fuelRate_mlph / 1000,
      linkAgeSaturated: raw.linkAgeS === 255,
      rpm: raw.rpm === RPM_UNKNOWN ? null : raw.rpm,
      speedKmh: raw.speed_dKmh === SPEED_UNKNOWN ? null : raw.speed_dKmh / 10,
      fuelLevelL: raw.fuelLevel_l === FUEL_UNKNOWN ? null : raw.fuelLevel_l,  // scale unconfirmed (one reference point)
      engineRunning: vf & 0x10 ? !!(vf & 0x01) : null,
      clutchPressed: vf & 0x20 ? !!(vf & 0x02) : null,
      brakePressed: vf & 0x20 ? !!(vf & 0x04) : null,
      // 0x470: door, low beam and reverse each confirmed in one test cycle only
      driverDoorOpen: bf & 0x20 ? !!(bf & 0x01) : null,
      lowBeam: bf & 0x20 ? !!(bf & 0x02) : null,
      reverseGear: bf & 0x20 ? !!(bf & 0x04) : null,
      cabinBlowerOn: bf & 0x40 ? !!(bf & 0x08) : null,  // only known with the ignition on
      auxHeater: !!(bf & 0x10),  // Zuheizer: phase "Heizt", but started by the vehicle with the engine running
      gear: raw.gear === GEAR_UNKNOWN ? null : raw.gear,
      solar: solar  // null: no solar block, no Victron key or no current record
    };
  }

  function parseInfo(input) {
    var dv = asView(input);
    if (dv.byteLength < 3 || dv.getUint8(0) !== 1) throw incompatible();
    var fw = '';
    for (var i = 3; i < dv.byteLength; i++) { var c = dv.getUint8(i); if (c === 0) break; fw += String.fromCharCode(c); }
    var role = dv.getUint8(1), tr = dv.getUint8(2);
    return { version: 1, role: role, roleText: ROLE_TEXT[role] || '?', transport: tr, transportText: TRANSPORT_TEXT[tr] || '?', fw: fw };
  }

  function parseResult(input) {
    var dv = asView(input);
    if (dv.byteLength < 4) throw new Error(_t('Ergebnis zu kurz'));
    var stage = dv.getUint8(1), result = dv.getUint8(2);
    return {
      cmdId: dv.getUint8(0), stage: stage, result: result, detail: dv.getUint8(3),
      final: stage === STAGE.DONE || stage === STAGE.FAILED,
      stageText: STAGE_TEXT[stage] ? _t(STAGE_TEXT[stage]) : _t('Stufe {0}', stage), resultText: RESULT_TEXT[result] ? _t(RESULT_TEXT[result]) : _t('Ergebnis {0}', result)
    };
  }

  function encodeCommand(op, cmdId, args) {
    args = args || {};
    var b;
    if (op === OP.CLIMATE_SET) {
      var t = Math.max(10, Math.min(24, Math.round(args.targetC)));
      var d = Math.max(0, Math.min(65535, Math.round(args.durationMin)));
      b = [op, cmdId, t, d & 255, d >> 8];
    } else if (op === OP.TX_POWER) {
      var dbm = args.auto === true ? 0 : args.dbm;  // value 0 = Auto (firmware with protocol v6), only via auto: true
      if (args.auto !== true && !isTxDbm(dbm)) throw new Error(_t('Ungültige Sendeleistung {0}', dbm));
      b = [op, cmdId, dbm];
    } else if (op === OP.HISTORY_GET) {
      var m = Math.max(0, Math.min(65535, Math.round(args.maxAgeMin || 0)));
      b = [op, cmdId, m & 255, m >> 8];
    } else if (op === OP.TIME_SET) {
      var e = Math.max(0, Math.min(0xFFFFFFFF, Math.floor(args.epochS))) >>> 0;
      b = [op, cmdId, e & 255, (e >>> 8) & 255, (e >>> 16) & 255, e >>> 24];
    } else if (op === OP.CONSOLE) {
      var txt = String(args.text || '').trim();
      if (!/^[a-zA-Z ]{1,15}$/.test(txt)) throw new Error(_t('Unbekannter Befehl {0}', txt));
      b = [op, cmdId];
      for (var i = 0; i < txt.length; i++) b.push(txt.charCodeAt(i));
    } else if ((op >= OP.HEAT && op <= OP.QUERY) || op === OP.UPDATE || op === OP.TRIPS_GET) {
      b = [op, cmdId];
    } else throw new Error(_t('Unbekannter Befehl {0}', op));
    return new Uint8Array(b);
  }

  // Text of a result of the firmware update (OP.UPDATE). Other codes get the generic text.
  function updateText(r) {
    var tbl = r.stage === STAGE.FAILED ? UPDATE_FAILED_TEXT : r.stage === STAGE.DONE ? UPDATE_DONE_TEXT : null;
    if (r.stage === STAGE.QUEUED) return _t(UPDATE_QUEUED_TEXT);
    if (tbl && Object.prototype.hasOwnProperty.call(tbl, r.result)) return _t(tbl[r.result]);
    return r.stageText + (r.stage >= STAGE.DONE ? ': ' + r.resultText : '');
  }

  function isTxDbm(v) { return typeof v === 'number' && isFinite(v) && v === Math.floor(v) && v >= TX_DBM_MIN && v <= TX_DBM_MAX; }

  // Milliwatt for a dBm value (display only).
  function txMilliwatt(dbm) { return Math.pow(10, dbm / 10); }
  // German display text: one decimal below 10 mW (1,6 / 2,5 / 4,0 / 6,3), whole numbers from 10 mW (10 / 16 / 25 / 100).
  function txMilliwattText(dbm) {
    var mw = txMilliwatt(dbm);
    return mw < 9.95 ? mw.toFixed(1).replace('.', I.dec) : String(Math.round(mw));
  }
  function txNeedsConfirm(dbm) { return dbm > TX_DBM_LEGAL; }
  // Text of the current setting: "Auto, gerade 10 dBm" or "10 dBm".
  function txSettingText(dbm, auto) { return auto ? _t('Auto, gerade {0} dBm', dbm) : dbm + ' dBm'; }

  // State of the TX power control. current = dBm reported by the device (null = unknown),
  // pending = value shown on the slider (null = follow current, else default).
  // auto = TX power Auto is on (the device reports the current level in `current`).
  function txControlState(current, pending, connected, busy, auto) {
    var cur = isTxDbm(current) ? current : null;
    var val = isTxDbm(pending) ? pending : (cur !== null ? cur : TX_DBM_DEFAULT);
    var off = !connected || !!busy;
    var isAuto = auto === true;
    return {
      current: cur, value: val, disabled: off, auto: isAuto,
      autoChip: { pressed: !!connected && isAuto, disabled: off },
      aboveLegal: val > TX_DBM_LEGAL, needsConfirm: txNeedsConfirm(val),
      canSet: !off && (val !== cur || isAuto),
      chips: TX_QUICK.map(function (d) { return { dbm: d, pressed: !!connected && !isAuto && cur === d, disabled: off, needsConfirm: txNeedsConfirm(d) }; })
    };
  }

  // ---- history download (lib/webasto_core/history_ble.h) ----
  // Notification: [kind u8][seq u8][payload]. kind 0 header, 1 data (8 or 16 byte records), 2 end.
  // Format version 1 and 2 carry 8 byte records, version 3 16 byte records (adds starter and board battery voltage, PV power, yield).
  var HIST_REC = 8, HIST_REC_SOLAR = 16, HIST_FORMATS = { 1: HIST_REC, 2: HIST_REC, 3: HIST_REC_SOLAR };
  var HIST_UNKNOWN_W = 0xFFFF;

  function parseHistoryRecord(dv, off, recBytes) {
    var flags = dv.getUint8(off), raw = dv.getUint8(off + 1), ti = dv.getInt16(off + 4, true), to = dv.getUint8(off + 6);
    var ext = recBytes === HIST_REC_SOLAR, sv = ext ? dv.getUint16(off + 8, true) : 0, bv = ext ? dv.getUint16(off + 10, true) : 0;
    var pv = ext ? dv.getUint16(off + 12, true) : HIST_UNKNOWN_W, yw = ext ? dv.getUint16(off + 14, true) : HIST_UNKNOWN_W;
    return {
      valid: !!(flags & 0x08), phase: flags & 7, aggregate: !!(flags & 0x10), powerRaw: raw,
      marker: !!(flags & 0x20), anchor: !!(flags & 0x20) && !!(flags & 0x40),
      anchorMs: (flags & 0x60) === 0x60 ? dv.getUint32(off + 2, true) * 1000 : null,
      powerW: Math.floor((raw * 207 + 5) / 10), fuelUsedMl: dv.getUint16(off + 2, true),
      interior: ti === INT16_MIN ? null : ti / 10, outside: to === 0xFF ? null : (to - 80) / 2, weight: dv.getUint8(off + 7),
      starterV: sv === 0 ? null : sv / 1000, boardV: bv === 0 ? null : bv / 1000,
      pvW: pv === HIST_UNKNOWN_W ? null : pv, yieldWh: yw === HIST_UNKNOWN_W ? null : yw
    };
  }

  // Reassembles one download. feed() returns {state: 'more'|'done'|'error', text}. Any gap in the sequence numbers,
  // a wrong count or a cut-short end marker is an error. result() is valid after 'done'.
  function createHistoryReader() {
    var hdr = null, recs = [], seq = 0, chunks = 0, recvAt = 0, recBytes = HIST_REC;
    function err(t) { return { state: 'error', text: t }; }
    return {
      feed: function (input, now) {
        var dv = asView(input);
        if (dv.byteLength < 2) return err(_t('Verlauf: Paket zu kurz'));
        var kind = dv.getUint8(0), sq = dv.getUint8(1);
        if (sq !== (seq & 255)) return err(_t('Verlauf unvollständig (Paket fehlt)'));
        seq++;
        if (kind === 0) {
          if (hdr || dv.byteLength < 19) return err(_t('Verlauf: ungültiger Kopf'));
          var ver = dv.getUint8(2);
          if (!Object.prototype.hasOwnProperty.call(HIST_FORMATS, ver) || dv.getUint8(18) !== HIST_FORMATS[ver]) return err(_t('Verlauf: Format nicht unterstützt'));
          recBytes = HIST_FORMATS[ver];
          hdr = {
            version: dv.getUint8(2), cmdId: dv.getUint8(3), total: dv.getUint16(4, true), n2: dv.getUint16(6, true),
            ageT1Ms: dv.getUint32(8, true), ageT2Ms: dv.getUint32(12, true),
            periodT1Ms: dv.getUint8(16) * 1000, periodT2Ms: dv.getUint8(17) * 1000
          };
          if (hdr.n2 > hdr.total) return err(_t('Verlauf: ungültiger Kopf'));
          recvAt = now; chunks = 1;
          return { state: 'more' };
        }
        if (!hdr) return err(_t('Verlauf: Kopf fehlt'));
        if (kind === 1) {
          if ((dv.byteLength - 2) % recBytes) return err(_t('Verlauf: ungültiges Paket'));
          for (var o = 2; o < dv.byteLength; o += recBytes) recs.push(parseHistoryRecord(dv, o, recBytes));
          if (recs.length > hdr.total) return err(_t('Verlauf: zu viele Messpunkte'));
          chunks++;
          return { state: 'more' };
        }
        if (kind === 2) {
          if (dv.byteLength < 7) return err(_t('Verlauf: ungültiges Ende'));
          if (dv.getUint8(6) !== 0) return err(_t('Verlauf vom Receiver abgebrochen'));
          if (dv.getUint16(2, true) !== chunks || dv.getUint16(4, true) !== recs.length || recs.length !== hdr.total) return err(_t('Verlauf unvollständig'));
          return { state: 'done' };
        }
        return err(_t('Verlauf: unbekanntes Paket'));
      },
      result: function () { var r = {}; for (var k in hdr) r[k] = hdr[k]; r.recvAt = recvAt; r.records = recs; return r; }
    };
  }

  // ---- trip list (lib/webasto_core/trip_ble.h) ----
  // Notification: kind 3 data [3][seq][19 byte trips], kind 2 end (as for the history). Oldest trip first.
  var TRIP_REC = 19;
  function parseTrip(dv, o) {
    var km = function (p) { var v = dv.getUint8(p) | (dv.getUint8(p + 1) << 8) | (dv.getUint8(p + 2) << 16); return v === 0xFFFFFF ? null : v; };
    var fl = dv.getUint8(o + 18), s = dv.getUint32(o + 4, true), e = dv.getUint32(o + 8, true);
    return {
      id: dv.getUint32(o, true), startKm: km(o + 12), endKm: km(o + 15), dated: !!(fl & 4), open: !!(fl & 1), guess: !!(fl & 2), startHome: !!(fl & 8), endHome: !!(fl & 16),
      start: fl & 4 ? s * 1000 : null, end: fl & 4 && e ? e * 1000 : null,
      km: km(o + 12) !== null && km(o + 15) !== null && km(o + 15) >= km(o + 12) ? km(o + 15) - km(o + 12) : null
    };
  }

  function createTripReader() {
    var trips = [], seq = 0, chunks = 0;
    function err(t) { return { state: 'error', text: t }; }
    return {
      feed: function (input) {
        var dv = asView(input);
        if (dv.byteLength < 2) return err(_t('Fahrten: Paket zu kurz'));
        var kind = dv.getUint8(0), sq = dv.getUint8(1);
        if (sq !== (seq & 255)) return err(_t('Fahrten unvollständig (Paket fehlt)'));
        seq++;
        if (kind === 3) {
          if ((dv.byteLength - 2) % TRIP_REC) return err(_t('Fahrten: ungültiges Paket'));
          for (var o = 2; o < dv.byteLength; o += TRIP_REC) trips.push(parseTrip(dv, o));
          chunks++;
          return { state: 'more' };
        }
        if (kind === 2) {
          if (dv.byteLength < 7) return err(_t('Fahrten: ungültiges Ende'));
          if (dv.getUint8(6) !== 0) return err(_t('Fahrten vom Receiver abgebrochen'));
          if (dv.getUint16(2, true) !== chunks || dv.getUint16(4, true) !== trips.length) return err(_t('Fahrten unvollständig'));
          return { state: 'done' };
        }
        return err(_t('Fahrten: unbekanntes Paket'));
      },
      result: function () { return trips.slice(); }
    };
  }

  function nextCmdId(id) { return id >= 255 || id < 1 ? 1 : id + 1; }

  function resultText(r) { return RESULT_TEXT[r] ? _t(RESULT_TEXT[r]) : _t('Ergebnis {0}', r); }

  function errorText(code) { return ERROR_TEXT[code] ? _t(ERROR_TEXT[code]) : _t('Fehler {0}', code); }

  function formatDuration(min) {
    min = Math.max(0, Math.round(min));
    var h = Math.floor(min / 60), m = min % 60;
    return h === 0 ? _t('{0} min', m) : _t('{0} h {1} min', h, m);
  }

  function hexToBytes(hex) {
    var a = new Uint8Array(hex.length / 2);
    for (var i = 0; i < a.length; i++) a[i] = parseInt(hex.substr(i * 2, 2), 16);
    return a;
  }
  function bytesToHex(b) {
    return Array.prototype.map.call(b, function (x) { return ('0' + x.toString(16)).slice(-2); }).join('');
  }

  return {
    STATUS_LEN: STATUS_LEN, STATUS_LEN_VEHICLE: STATUS_LEN_VEHICLE, STATUS_LEN_BODY: STATUS_LEN_BODY, STATUS_LEN_SOLAR: STATUS_LEN_SOLAR, GEAR: GEAR, OP: OP, TX_DBM_MIN: TX_DBM_MIN, TX_DBM_MAX: TX_DBM_MAX, TX_DBM_DEFAULT: TX_DBM_DEFAULT, TX_DBM_LEGAL: TX_DBM_LEGAL,
    isTxDbm: isTxDbm, txMilliwatt: txMilliwatt, txMilliwattText: txMilliwattText, txNeedsConfirm: txNeedsConfirm, txSettingText: txSettingText, txControlState: txControlState, STAGE: STAGE, get PHASE_TEXT() { return PHASE_TEXT.map(_t); }, get CLIMATE_TEXT() { return CLIMATE_TEXT.map(_t); },
    solarStateText: solarStateText, parseStatus: parseStatus, parseInfo: parseInfo, parseResult: parseResult, encodeCommand: encodeCommand, updateText: updateText,
    createHistoryReader: createHistoryReader, createTripReader: createTripReader, parseTrip: parseTrip, parseHistoryRecord: parseHistoryRecord, nextCmdId: nextCmdId, errorText: errorText, resultText: resultText, formatDuration: formatDuration,
    hexToBytes: hexToBytes, bytesToHex: bytesToHex
  };
}));
