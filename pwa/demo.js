// Fake device for ?demo=1: same interface as Ble.create(). Simulates a believable 3 h history
// (backfill()) and keeps generating live samples afterwards.
// Scenarios: &scn=heat|vent|err|nosensor (no interior sensor)|stale (bus asleep, old data)|sender (remote)
//            |aux (Zuheizer: the vehicle started the heater while driving, every vehicle row filled)
(function (root) {
  'use strict';
  var P = root.Parser;
  var MIN = 60000, RUNON = 3 * MIN, RUN_LEN = 30 * MIN, HISTORY = 180 * MIN, STEP = 5000;
  var ODO = 48213;

  function rng(seed) { // mulberry32
    return function () {
      seed |= 0; seed = seed + 0x6D2B79F5 | 0;
      var t = Math.imul(seed ^ seed >>> 15, 1 | seed);
      t = t + Math.imul(t ^ t >>> 7, 61 | t) ^ t;
      return ((t ^ t >>> 14) >>> 0) / 4294967296;
    };
  }

  function scenario() {
    var m = /[?&]scn=(\w+)/.exec(root.location ? root.location.search : '');
    return m ? m[1] : '';
  }

  // Vehicle rows: parked (default), driving with the Zuheizer (aux) or nothing (sender: not over LoRa).
  var PARKED = {
    ignitionOn: false, rpm: 0, speedKmh: 0, fuelLevelL: 33, engineRunning: false, clutchPressed: false, brakePressed: false,
    driverDoorOpen: false, lowBeam: false, reverseGear: false, cabinBlowerOn: null /* only known with the ignition on */, gear: 0
  };
  var DRIVING = {
    ignitionOn: true, rpm: 1800, speedKmh: 25, fuelLevelL: 32, engineRunning: true, clutchPressed: false, brakePressed: false,
    driverDoorOpen: false, lowBeam: true, reverseGear: false, cabinBlowerOn: true, gear: 2
  };
  var REMOTE = {
    ignitionOn: false, rpm: null, speedKmh: null, fuelLevelL: null, engineRunning: null, clutchPressed: null, brakePressed: null,
    driverDoorOpen: null, lowBeam: null, reverseGear: null, cabinBlowerOn: null, gear: null
  };

  // Victron SmartSolar of the demo, a pure function of the time: PV power is a bell curve between 7:00 and 19:00 local
  // time (peak 120 W at 13:00), the yield is its integral since sunrise and resets at midnight.
  function solarAt(t) {
    var d = new Date(t), h = d.getHours() + d.getMinutes() / 60 + d.getSeconds() / 3600;
    var pv = h > 7 && h < 19 ? 120 * Math.pow(Math.sin(Math.PI * (h - 7) / 12), 2) : 0;
    var yieldWh = 0, x;
    for (x = 7; x < h && x < 19; x += 0.25) yieldWh += 120 * Math.pow(Math.sin(Math.PI * (Math.min(x + 0.125, h) - 7) / 12), 2) * (Math.min(x + 0.25, h) - x);
    var sun = pv / 120, charging = pv > 5;
    return {
      boardV: Math.round((12.9 + sun * 1.0) * 100) / 100, pvW: Math.round(pv), yieldWh: Math.round(yieldWh),
      currentA: charging ? Math.round(pv / 13.5 * 10) / 10 : -0.3, state: !charging ? 0 : sun > 0.8 ? 5 : sun > 0.3 ? 4 : 3, error: 0
    };
  }

  function mkStatus(o) {
    var phase = o.phase, v = o.vehicle || PARKED;
    return {
      version: 1, phase: phase, busAwake: o.busAwake !== false, climateActive: o.climateActive, interiorValid: o.interiorValid !== false, transportHealthy: true, ignitionOn: v.ignitionOn,
      errorCode: o.errorCode || 0, errorStored: !!o.errorCode, kl30Lost: false, assumed: !!o.stale, stale: !!o.stale,
      climateStatus: o.climateStatus, powerW: Math.round(o.powerW), fuelUsedMl: Math.round(o.fuelUsedMl), fuelRate_mlph: Math.round(o.powerW * 0.104),
      targetC: o.targetC, durationMin: o.durationMin, remainingMin: o.remainingMin, rssi: -71, snr: 8, linkAgeS: 2, linkAgeSaturated: false,
      lastCmdId: o.lastCmdId || 0, lastCmdResult: 1, raw: {}, txDbm: o.txDbm === undefined ? 10 : o.txDbm, txAuto: !!o.txAuto,
      interior: o.interiorValid === false ? null : Math.round(o.interior * 10) / 10, outside: Math.round(o.outside * 10) / 10, coolant: Math.round(o.coolant * 10) / 10,
      engineCoolant: v === REMOTE ? null : Math.round((o.coolant - (v.engineRunning ? 3 : 0)) * 10) / 10,
      starterV: Math.round((o.starterV + (v.engineRunning ? 1.9 : 0)) * 100) / 100, odometer: ODO, fuelRateLph: o.powerW * 0.104 / 1000,
      rpm: v.rpm, speedKmh: v.speedKmh, fuelLevelL: v.fuelLevelL, engineRunning: v.engineRunning, clutchPressed: v.clutchPressed,
      brakePressed: v.brakePressed, driverDoorOpen: v.driverDoorOpen, lowBeam: v.lowBeam, reverseGear: v.reverseGear,
      cabinBlowerOn: v.cabinBlowerOn, gear: v.gear, auxHeater: !!o.auxHeater && phase === 2,
      solar: null
    };
  }

  function createModel(now, shiftMin) {
    var start = now - HISTORY, rnd = rng(7);
    var sh = shiftMin * MIN;
    var m = {
      t: start, runs: [{ s: start + 45 * MIN - sh, e: start + 75 * MIN - sh }, { s: start + 125 * MIN - sh, e: start + 155 * MIN - sh }, { s: start + 205 * MIN - sh, e: start + 235 * MIN - sh }],
      vents: [{ s: start + 158 * MIN - sh, e: start + 168 * MIN - sh }],
      session: { s: start + 125 * MIN - sh, dur: 240, target: 21 }, errorCode: 0,
      txDbm: 10, txAuto: true, cmdId: 1, coolant: 14, interior: 9.5, starterV: 12.62, fuel: 0, power: 0, phase: 1, prevPhase: 1
    };
    m.outside = 3.2;
    function phaseAt(t) {
      var i;
      for (i = 0; i < m.runs.length; i++) {
        var r = m.runs[i];
        if (t >= r.s && t < r.e) return 2;
        if (t >= r.e && t < r.e + RUNON) return 3;
      }
      for (i = 0; i < m.vents.length; i++) if (t >= m.vents[i].s && t < m.vents[i].e) return 4;
      return 1;
    }
    function runStart(t) { for (var i = 0; i < m.runs.length; i++) if (t >= m.runs[i].s && t < m.runs[i].e) return m.runs[i].s; return t; }
    m.step = function (to) {
      var dt = to - m.t; if (dt <= 0) return;
      var p = phaseAt(to), dm = dt / MIN, e = (to - runStart(to)) / MIN;
      if (p === 2 && m.prevPhase !== 2) m.fuel = 0;
      m.prevPhase = p; m.phase = p;
      var target = p === 2 ? 4800 * Math.min(1, 0.25 + e / 6) * (e > 26 ? 0.8 : 1) : 0;
      m.power += (target - m.power) * Math.min(1, dm * 1.5);
      if (p !== 2 && m.power < 30) m.power = 0;
      var coolTarget = p === 2 ? 78 : (p === 4 ? m.outside + 4 : m.outside + 2);
      var tau = p === 2 ? 6 : (p === 3 ? 9 : 35);
      m.coolant += (coolTarget - m.coolant) * (1 - Math.exp(-dm / tau));
      var heat = p === 2 ? (m.coolant - m.interior) * 0.0056 * m.power / 4800 : (p === 3 ? 0.04 : 0);
      m.interior += (heat - (m.interior - m.outside) / 240) * dm;
      m.outside = 3.2 + 0.6 * Math.sin(to / (47 * MIN));
      if (p === 2) m.fuel += m.power * 0.104 / 3600000 * dt;
      var v = p === 2 ? 12.35 : (p === 3 ? 12.45 : 12.62 - Math.min(0.15, (to - start) / HISTORY * 0.1));
      if (p === 2 && e < 0.6) v -= 0.9 * (1 - e / 0.6); // glow plug dip
      m.starterV = v + (rnd() - 0.5) * 0.06;
      if (rnd() < 0.002) m.starterV -= 0.45; // other consumers
      m.t = to;
    };
    m.status = function () {
      var s = m.session, active = !!s && m.t >= s.s && m.t < s.s + s.dur * MIN;
      var rem = active ? Math.ceil((s.s + s.dur * MIN - m.t) / MIN) : 0;
      var st = mkStatus({
        phase: m.errorCode ? 5 : m.phase, climateActive: active,
        // as the firmware reports it: running, target reached (Idle) or the wait after a run (Pause)
        climateStatus: !active ? 0 : (m.phase === 2 || m.phase === 3) ? 3 : m.interior >= s.target ? 1 : 4,
        powerW: m.power, fuelUsedMl: m.fuel, coolant: m.coolant, interior: m.interior, outside: m.outside, starterV: m.starterV,
        targetC: active ? s.target : 21, durationMin: active ? s.dur : 0, remainingMin: rem, errorCode: m.errorCode, txDbm: m.txDbm, txAuto: m.txAuto,
        interiorValid: !m.noSensor, busAwake: !m.stale, stale: m.stale,
        vehicle: m.vehicle, auxHeater: m.aux, lastCmdId: m.cmdId
      });
      if (m.vehicle !== REMOTE) {  // the remote gets no solar block over LoRa
        var sl = solarAt(m.t), P = root.Parser;
        st.boardV = sl.boardV;
        st.solar = { pvW: sl.pvW, yieldWh: sl.yieldWh, currentA: sl.currentA, state: sl.state, stateText: P.solarStateText(sl.state), error: sl.error };
      }
      return st;
    };
    return m;
  }

  function create(cb) {
    var timer = null, connected = false, busy = false, cmdId = 1, model = null;
    var scn = scenario();
    // Shifts the schedule so that "now" lands inside a heating run (heat) or a ventilation phase (vent).
    var shift = scn === 'heat' || scn === 'aux' ? 37 : scn === 'vent' ? -17 : 0;

    function ensure() {
      if (model) return;
      var now = Date.now();
      model = createModel(now, shift);
      if (scn === 'err') model.errorCode = 6;
      if (scn === 'nosensor') model.noSensor = true;
      if (scn === 'stale') model.stale = true;
      if (scn === 'sender') model.vehicle = REMOTE;
      if (scn === 'aux') { model.vehicle = DRIVING; model.aux = true; }
    }

    function history() {
      ensure();
      var out = [], H = root.Hist, now = Date.now();
      model.t = now - HISTORY; model.phase = 1; model.prevPhase = 1;
      for (var t = now - HISTORY + STEP; t <= now; t += STEP) {
        model.step(t);
        out.push(H.fromStatus(model.status(), t));
      }
      out[0].g = 1;
      // The phone was away for a while: the receiver history (fetchHistory) fills this hole.
      var holeA = now - 100 * MIN, holeB = now - 40 * MIN, kept = [];
      out.forEach(function (s) {
        if (s.t > holeA && s.t < holeB) return;
        if (kept.length && s.t >= holeB && kept[kept.length - 1].t <= holeA) s.g = 1;
        kept.push(s);
      });
      return kept;
    }

    // What the receiver would deliver: the last 1 h every 10 s, the rest of the 3 h as 2-minute buckets.
    function receiverDownload() {
      ensure();
      var now = Date.now(), recs = [], H10 = 10000, T1 = 60 * MIN, B = 12, all = [], t;
      model.t = now - HISTORY; model.phase = 1; model.prevPhase = 1;
      for (t = now - HISTORY + H10; t <= now; t += H10) { model.step(t); all.push({ t: t, s: model.status() }); }
      function rec(group, aggregate) {
        var last = group[group.length - 1].s, sum = 0, ti = 0, to = 0, heat = false, fuel = 0, sv = 0, bv = 0, pv = 0, yw = 0;
        group.forEach(function (g) { sv += g.s.starterV; bv += g.s.solar ? g.s.boardV : 0; pv += g.s.solar ? g.s.solar.pvW : 0; yw = Math.max(yw, g.s.solar ? g.s.solar.yieldWh : 0); sum += g.s.powerW; ti += g.s.interior; to += g.s.outside; if (g.s.phase === 2) heat = true; fuel = Math.max(fuel, g.s.fuelUsedMl); });
        var n = group.length;
        return { valid: true, phase: heat ? 2 : last.phase, aggregate: aggregate, powerW: Math.round(sum / n), fuelUsedMl: fuel,
          interior: Math.round(ti / n * 10) / 10, outside: Math.round(to / n * 2) / 2, weight: n,
          starterV: Math.round(sv / n * 100) / 100, boardV: last.solar ? Math.round(bv / n * 100) / 100 : null, pvW: last.solar ? Math.round(pv / n) : null, yieldWh: last.solar ? yw : null };
      }
      var older = all.filter(function (x) { return x.t < now - T1; }), recent = all.filter(function (x) { return x.t >= now - T1; });
      for (var i = 0; i < older.length; i += B) recs.push(rec(older.slice(i, i + B), true));
      var n2 = recs.length;
      recent.forEach(function (x) { recs.push(rec([x], false)); });
      return {
        version: 3, cmdId: 0, total: recs.length, n2: n2, periodT1Ms: H10, periodT2Ms: B * H10, recvAt: now,
        ageT1Ms: 0, ageT2Ms: now - older[Math.floor((older.length - 1) / B) * B].t, records: recs
      };
    }

    function push() { model.step(Date.now()); cb.onStatus(model.status()); }

    var api = {
      backfill: history,
      fetchHistory: function () {
        if (scn === 'sender') return Promise.resolve({ ok: false, unsupported: true, text: root.I18n.t('Kein Verlauf auf diesem Gerät') });
        var d = receiverDownload();
        if (cb.onHistory) cb.onHistory(d);
        return Promise.resolve({ ok: true, download: d });
      },
      fetchTrips: function () {
        if (scn === 'sender') return Promise.resolve({ ok: false, unsupported: true, text: root.I18n.t('Kein Verlauf auf diesem Gerät') });
        var now = Date.now(), DAY = 24 * 60 * MIN, km = ODO - 120;
        function trip(id, startAgo, lenMin, dist, fl) {
          var s = now - startAgo, r = { id: id, startKm: km, endKm: km + dist, dated: !(fl & 32), open: !!(fl & 1), guess: !!(fl & 2), startHome: !!(fl & 8), endHome: !!(fl & 16), start: null, end: null, km: dist };
          if (r.dated) { r.start = s; r.end = r.open ? null : s + lenMin * MIN; }
          km += dist; return r;
        }
        return Promise.resolve({ ok: true, trips: [
          trip(1, 3 * DAY + 8 * 60 * MIN, 35, 24, 8 | 16), trip(2, 2 * DAY, 80, 71, 8 | 2), trip(3, DAY + 5 * 60 * MIN, 25, 12, 16),
          trip(4, 60 * MIN, 0, 18, 1 | 8), trip(5, 0, 0, 3, 32)
        ] });
      },
      connect: async function () {
        cb.onState(root.I18n.t('Verbinde …'), 'busy');
        await new Promise(function (r) { setTimeout(r, 900); });
        ensure();
        connected = true;
        if (scn === 'sender') cb.onInfo({ role: 1, roleText: 'Sender', transport: 2, transportText: 'kein', fw: 'demo' }, 'Webasto-TX-DEMO');
        else cb.onInfo({ role: 0, roleText: 'Receiver', transport: 0, transportText: 'CAN', fw: 'demo' }, 'Webasto-RX-DEMO');
        cb.onState(root.I18n.t('Verbunden (Demo)'), 'ok');
        push();
        timer = setInterval(push, 2000);
        return true;
      },
      disconnect: function () { connected = false; clearInterval(timer); cb.onState(root.I18n.t('Getrennt'), 'off'); },
      isConnected: function () { return connected; },
      isBusy: function () { return busy; },
      send: function (op, args) {
        if (busy) return Promise.resolve({ ok: false, text: root.I18n.t('Befehl läuft noch') });
        cmdId = P.nextCmdId(cmdId); model.cmdId = cmdId; busy = true; cb.onBusy(true);
        var stages = ['Eingereiht', 'Gesendet', 'Bestätigt'].map(root.I18n.t), now = Date.now();
        if (op === P.OP.HEAT) model.runs.push({ s: now, e: now + RUN_LEN });
        else if (op === P.OP.STOP) model.runs.forEach(function (r) { if (now >= r.s && now < r.e) r.e = now; });
        else if (op === P.OP.CLIMATE_SET) model.session = { s: now, dur: args.durationMin, target: args.targetC };
        else if (op === P.OP.CLIMATE_OFF) model.session = null;
        else if (op === P.OP.TX_POWER) { model.txAuto = !args.dbm; if (args.dbm) model.txDbm = args.dbm; }
        return new Promise(function (resolve) {
          var i = 0;
          (function step() {
            if (i < stages.length) { cb.onResult({ stage: i }, stages[i]); i++; setTimeout(step, 450); return; }
            busy = false; cb.onBusy(false);
            push();
            resolve({ ok: true, text: root.I18n.t('Fertig') + ': ' + root.I18n.t('OK') });
          }());
        });
      }
    };
    return api;
  }
  root.Demo = { create: create, createModel: createModel };
}(typeof self !== 'undefined' ? self : this));
