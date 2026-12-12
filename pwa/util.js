// Small pure helpers (formatting, error help, presets, share text). No DOM, usable in browser and Node.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Util = factory();
}(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  var I = typeof module === 'object' && module.exports ? require('./i18n.js') : (typeof self !== 'undefined' ? self : this).I18n;
  var _t = I.t;

  // App build shown under Einstellungen. Bump it with every PWA change, together with CACHE in sw.js
  // ('standheizung-v' + VERSION); test/util.test.js fails when the two disagree.
  var VERSION = '39';
  var STALE_MS = 30000;

  var PRESETS = [
    { id: 'comfort', label: 'Komfort', targetC: 21, durationMin: 240 },
    { id: 'eco', label: 'Eco', targetC: 16, durationMin: 480 },
    { id: 'frost', label: 'Frostschutz', targetC: 10, durationMin: 480 }
  ];  // label is the German key; presetLabel() translates
  var DURATIONS = [60, 120, 240, 480];

  var ERR_HELP = {
    1: { title: 'Boardbatterie leer', help: 'Boardbatterie laden, danach erneut versuchen.' },
    2: { title: 'Tank leer', help: 'Kraftstoff nachfüllen. Danach das Heizgerät erneut starten.' },
    3: { title: 'Heizgerät defekt', help: 'Heizgerät kurz stromlos machen und neu starten. Bei Wiederholung die Werkstatt aufsuchen.' },
    4: { title: 'Crash erkannt', help: 'Fahrzeug auf Schäden prüfen. Zündung aus und wieder ein, dann den Fehler am Bedienteil quittieren.' },
    5: { title: 'Sonstige Störung', help: 'Heizgerät aus- und wieder einschalten. Bleibt der Fehler, den Fehlerspeicher auslesen lassen.' },
    6: { title: 'Überhitzung', help: 'Heizgerät abkühlen lassen. Luftwege und Kühlmittelstand prüfen, bevor erneut gestartet wird.' },
    8: { title: 'Befehl nicht übernommen', help: 'Zündung und Bus prüfen und den Befehl erneut senden.' },
    9: { title: 'Nicht unterstützt', help: 'Dieser Befehl wird vom Gerät nicht unterstützt.' },
    10: { title: 'Kein Bus', help: 'Fahrzeug aufwecken oder die Verbindung zum Bus prüfen.' }
  };

  function errorInfo(code) {
    var e = ERR_HELP[code];
    if (e) return { title: _t(e.title), help: _t(e.help) };
    return { title: code ? _t('Fehler {0}', code) : _t('Fehler'), help: _t('Heizgerät aus- und wieder einschalten. Bleibt der Fehler, die Werkstatt aufsuchen.') };
  }

  function agoText(ms) {
    if (ms === null || ms === undefined || !isFinite(ms)) return _t('Noch keine Daten');
    var s = Math.max(0, Math.round(ms / 1000));
    if (s < 60) return _t('vor {0} s', s);
    var m = Math.floor(s / 60);
    if (m < 60) return _t('vor {0} min', m);
    return _t('vor {0} h', Math.floor(m / 60));
  }

  function isStale(ms) { return ms === null || ms === undefined || ms > STALE_MS; }

  function clock(t, hour12) {
    var d = new Date(t), h = d.getHours(), mm = ('0' + d.getMinutes()).slice(-2);
    if (!hour12) return ('0' + h).slice(-2) + ':' + mm;
    return (h % 12 || 12) + ':' + mm + (h < 12 ? ' AM' : ' PM');
  }

  function fmtNum(v, digits) {
    if (v === null || v === undefined || !isFinite(v)) return '–';
    return v.toFixed(digits === undefined ? 1 : digits).replace('.', I.dec);
  }

  function clamp(v, lo, hi) { return Math.max(lo, Math.min(hi, v)); }

  // h:mm for the ring label.
  function hm(min) {
    min = Math.max(0, Math.round(min));
    return Math.floor(min / 60) + ':' + ('0' + (min % 60)).slice(-2);
  }

  function presetLabel(p) { return _t(p.label) + ' ' + p.targetC + ' °C / ' + Math.round(p.durationMin / 60) + ' h'; }
  function matchPreset(targetC, durationMin) {
    for (var i = 0; i < PRESETS.length; i++) if (PRESETS[i].targetC === targetC && PRESETS[i].durationMin === durationMin) return PRESETS[i].id;
    return null;
  }

  // Status summary for navigator.share. opts: {phaseText, hour12, now}
  function shareText(s, opts) {
    opts = opts || {};
    var phase = isAux(s) ? _t('Zuheizer läuft') : (opts.phaseText && opts.phaseText[s.phase]) || _t('Unbekannt');
    var parts = [_t('Standheizung: {0}', phase)];
    if (s.errorCode) parts.push(_t('Fehler: {0}', errorInfo(s.errorCode).title));
    if (s.interior !== null) parts.push(_t('Innen {0} °C', fmtNum(s.interior)));
    if (s.outside !== null) parts.push(_t('Außen {0} °C', fmtNum(s.outside)));
    if (s.coolant !== null) parts.push(_t('Kühlmittel {0} °C', fmtNum(s.coolant)));
    if (s.phase === 2) parts.push(_t('Leistung {0} kW', fmtNum(s.powerW / 1000, 1)));
    if (s.starterV !== null) parts.push(_t('Starterbatterie {0} V', fmtNum(s.starterV)));
    if (s.boardV !== null) parts.push(_t('Boardbatterie {0} V', fmtNum(s.boardV)));
    if (s.climateActive && s.remainingMin > 0) parts.push(_t('Klima {0} °C, Rest {1} h', s.targetC, hm(s.remainingMin)));
    if (opts.now) parts.push(_t('Stand {0}', clock(opts.now, opts.hour12)));
    return parts.join(' · ');
  }

  // Trip list as CSV text (semicolon, CRLF, no BOM). Times are ISO 8601 UTC, empty = unknown.
  function csvCell(v) { return /[;"\n]/.test(v) ? '"' + v.replace(/"/g, '""') + '"' : v; }
  function tripsCsv(trips) {
    var rows = [['Abfahrt', 'Ankunft', 'km_Start', 'km_Ende', 'km', 'Start_Zuhause', 'Ziel_Zuhause'].join(';')];
    trips.forEach(function (t) {
      rows.push([t.start ? new Date(t.start).toISOString() : '', t.end ? new Date(t.end).toISOString() : '',
        t.startKm === null ? '' : t.startKm, t.endKm === null ? '' : t.endKm, t.km === null ? '' : t.km, t.startHome ? 1 : 0, t.endHome ? 1 : 0].map(String).map(csvCell).join(';'));
    });
    return rows.join('\r\n');
  }

  // Vehicle values from the Komfort-CAN (receiver only; null = unknown, '–' on screen).
  // Evidence is thin for some of them: fuel level, driver door, low beam and reverse gear were each
  // seen in one test only, and the speed scale rests on one reading at about 30 km/h (gear too).
  function known(v) { return v !== null && v !== undefined; }
  function yesNo(v, yes, no) { return known(v) ? (v ? yes : no) : '–'; }
  function gearText(s) {
    if (s.reverseGear === true) return _t('Rückwärtsgang');
    if (!known(s.gear)) return '–';
    if (s.gear >= 1 && s.gear <= 3) return _t('{0}. Gang', s.gear);
    if (s.gear === 4) return _t('höherer Gang (4./5.)');
    if (known(s.speedKmh) && s.speedKmh <= 5) return _t('steht');
    if (s.clutchPressed === true) return _t('ausgekuppelt');
    return _t('nicht erkannt');
  }
  function vehicleText(s) {
    var engine = '–';
    var rpm = known(s.rpm) ? _t('{0} U/min', Math.round(s.rpm)) : null;
    if (s.engineRunning === true) engine = rpm ? _t('läuft, {0}', rpm) : _t('läuft');
    else if (s.engineRunning === false) engine = _t('aus');
    else if (rpm) engine = rpm;
    var pedals = '–';
    if (known(s.clutchPressed)) {
      var p = [];
      if (s.clutchPressed) p.push(_t('Kupplung'));
      if (s.brakePressed) p.push(_t('Bremse'));
      pedals = p.length ? _t('{0} getreten', p.join(', ')) : _t('nicht getreten');
    }
    return {
      engine: engine,
      speed: known(s.speedKmh) ? fmtNum(s.speedKmh, 0) + ' km/h' : '–',
      fuel: known(s.fuelLevelL) ? s.fuelLevelL + ' l' : '–',
      pedals: pedals,
      gear: gearText(s),
      reverse: yesNo(s.reverseGear, _t('eingelegt'), _t('nicht eingelegt')),
      door: yesNo(s.driverDoorOpen, _t('offen'), _t('zu')),
      lowBeam: yesNo(s.lowBeam, _t('an'), _t('aus')),
      // the firmware reports the blower only with the ignition on (0x5E1 reads "on" with the key off too)
      blower: known(s.cabinBlowerOn) ? (s.cabinBlowerOn ? _t('an') : _t('aus')) : known(s.driverDoorOpen) && s.ignitionOn === false ? _t('nur mit Zündung') : '–',
      engineCoolant: known(s.engineCoolant) ? fmtNum(s.engineCoolant, 1) + ' °C' : '–'
    };
  }

  // Words for the user instead of firmware terms.
  var ROLE_LABEL = ['Fahrzeug', 'Fernbedienung'];
  var TRANSPORT_LABEL = ['Heizung über CAN', 'Heizung über W-Bus', 'Status über Funk vom Fahrzeug'];
  function roleLabel(role) { return _t(ROLE_LABEL[role] || 'Gerät'); }
  function transportLabel(transport) { return _t(TRANSPORT_LABEL[transport] || ''); }

  // Climate status while the heater itself is off (index = firmware ClimateStatus, heater_types.h):
  // 1 Idle = target reached, 2 Starting, 4 Pause = forced wait after a run, an early external stop
  // or failed starts, 5 SensorFault, 6 LowBoardBattery, 7 Failed (latched after repeated failed starts).
  var CLIMATE_IDLE = { 1: 'Ziel erreicht', 2: 'Startet', 3: 'Startet', 4: 'Klima pausiert', 5: 'Fühlerfehler', 6: 'Boardbatterie zu niedrig', 7: 'Start fehlgeschlagen' };
  var CLIMATE_HINT = { 4: 'Wartet nach dem letzten Heizlauf', 5: 'Der Innenfühler liefert keinen Wert', 6: 'Startet erst wieder bei mehr Spannung der Boardbatterie', 7: 'Klima-Sitzung neu starten' };
  var KIND = ['unknown', 'off', 'heating', 'runon', 'vent', 'error'];
  // Zuheizer: the heater burns (phase Heizt), but the vehicle started it with the engine running,
  // not the roof unit or this app.
  function isAux(s) { return s.phase === 2 && !!s.auxHeater; }

  // One consistent description of the state for the overview and the climate tab.
  // s: parsed status. opts: {now, hour12}. Returns {kind, title, sub, flags, interior, target}.
  // interior is null without a valid sensor value; target only while a climate session runs.
  // The firmware starts a heating run when the interior falls below the target (hysteresis 0).
  function stateSummary(s, opts) {
    opts = opts || {};
    var hasErr = !!s.errorCode || s.phase === 5;
    var kind = hasErr ? 'error' : (KIND[s.phase] || 'unknown');
    var climate = !!s.climateActive;
    var target = climate && isFinite(s.targetC) ? s.targetC : null;
    var title, sub = [];
    if (hasErr) title = errorInfo(s.errorCode).title;
    else if (kind === 'heating') title = isAux(s) ? _t('Zuheizer läuft') : _t('Heizt');
    else if (kind === 'runon') title = _t('Nachlauf');
    else if (kind === 'vent') title = _t('Lüftet');
    else if (kind === 'off') title = climate ? _t(CLIMATE_IDLE[s.climateStatus] || 'Klima wartet') : _t('Aus');
    else title = _t('Unbekannt');
    if (kind === 'runon') sub.push(_t('Wasserpumpe läuft nach'));
    if (kind === 'heating' && isAux(s)) sub.push(_t('Vom Fahrzeug gestartet, Motor läuft'));
    if (climate) {
      if (kind === 'off' && CLIMATE_HINT[s.climateStatus]) sub.push(_t(CLIMATE_HINT[s.climateStatus]));
      // Idle: at or above the target, the next run starts once the cabin drops below it (hysteresis 0).
      if (kind === 'off' && s.climateStatus === 1 && target !== null) sub.push(_t('Startet unter {0} °C', target));
      if (s.remainingMin > 0 && opts.now) sub.push(_t('Klima bis {0}', clock(opts.now + s.remainingMin * 60000, opts.hour12)));
    }
    var flags = [];
    if (s.assumed) flags.push(_t('angenommen'));
    if (s.stale) flags.push(_t('veraltet'));
    if (!s.busAwake && !hasErr) flags.push(_t('Bus schläft'));
    var interior = s.interiorValid !== false && s.interior !== null && s.interior !== undefined && isFinite(s.interior) ? s.interior : null;
    return { kind: kind, title: title, sub: sub.join(', '), flags: flags, interior: interior, target: target };
  }

  // Device selection for the reconnect without chooser. devices: BluetoothDevice-like {id, name} from getDevices().
  // saved: {id, name} of the device the user last chose in the chooser. Picks by stored id, else by the stored
  // name. Without saved data nothing is picked: the user chooses in the chooser, which shows the unique names
  // Webasto-RX-XXXX (receiver) and Webasto-TX-XXXX (sender).
  var ROLE_PREFIX = { receiver: 'Webasto-RX', sender: 'Webasto-TX' };
  function pickDevice(devices, saved) {
    if (!devices || !devices.length || !saved || (!saved.id && !saved.name)) return null;
    var i;
    if (saved.id) for (i = 0; i < devices.length; i++) if (devices[i] && devices[i].id === saved.id) return devices[i];
    if (saved.name) for (i = 0; i < devices.length; i++) if (devices[i] && devices[i].name === saved.name) return devices[i];
    return null;
  }

  return {
    ROLE_PREFIX: ROLE_PREFIX, pickDevice: pickDevice, roleLabel: roleLabel, transportLabel: transportLabel, stateSummary: stateSummary,
    VERSION: VERSION, STALE_MS: STALE_MS, PRESETS: PRESETS, DURATIONS: DURATIONS, ERR_HELP: ERR_HELP,
    errorInfo: errorInfo, agoText: agoText, isStale: isStale, clock: clock, fmtNum: fmtNum, clamp: clamp,
    hm: hm, presetLabel: presetLabel, matchPreset: matchPreset, shareText: shareText, tripsCsv: tripsCsv, vehicleText: vehicleText, isAux: isAux
  };
}));
