// History logic (ring buffer, downsampling, run detection, CSV) and an optional IndexedDB store.
// The logic is pure and runs in Node; the store is the only part that touches the browser.
(function (root, factory) {
  if (typeof module === 'object' && module.exports) module.exports = factory();
  else root.Hist = factory();
}(typeof self !== 'undefined' ? self : this, function () {
  'use strict';

  var FIELDS = ['phase', 'powerW', 'fuelUsedMl', 'coolant', 'interior', 'outside', 'starterV', 'climateStatus', 'targetC'];
  // Board battery and solar values (Victron SmartSolar). Not part of FIELDS: pack()/unpack() address FIELDS by position
  // and stored rows exist, so these three are appended after the last element of the row (see pack).
  var EXTRA = ['boardV', 'solarPvW', 'solarYieldWh'];
  var AVG = ['powerW', 'coolant', 'interior', 'outside', 'starterV', 'boardV', 'solarPvW'];
  var GAP_MS = 150000; // lines break when two samples are further apart than this
  // Receiver samples carry the period of their tier (p, ms; 10 s or the bucket period, see fromReceiver). Between two
  // samples the line breaks only beyond GAP_FACTOR times the larger p, so coarse buckets stay one line.
  var GAP_FACTOR = 2.5;
  var DEFAULTS = { intervalMs: 5000, fullMs: 2 * 3600000, maxMs: 30 * 24 * 3600000, bucketMs: 60000, maxSamples: 50000 };
  var PHASE_HEATING = 2, PHASE_RUNON = 3;

  function num(v) { return typeof v === 'number' && isFinite(v) ? v : null; }

  // Longest distance between two neighbouring samples that is still one line.
  function gapLimit(a, b) { return Math.max(GAP_MS, GAP_FACTOR * Math.max(a.p || 0, b.p || 0)); }
  function isGap(prev, cur) { return cur.t - prev.t > gapLimit(prev, cur); }

  // Sample: {t, g (1 = first sample after a connection gap), n (weight, >1 for downsampled), ...FIELDS}; null = unknown.
  function norm(s) {
    var o = { t: s.t, g: s.g ? 1 : 0, n: s.n > 0 ? s.n : 1, r: s.r ? 1 : 0 }; // r = 1: delivered by the receiver (BLE history)
    if (s.p > 0) o.p = s.p; // sample period of a receiver sample (ms)
    for (var i = 0; i < FIELDS.length; i++) o[FIELDS[i]] = num(s[FIELDS[i]]);
    for (i = 0; i < EXTRA.length; i++) o[EXTRA[i]] = num(s[EXTRA[i]]);
    return o;
  }

  function fromStatus(s, t) {
    var climate = !!s.climateActive || (s.climateStatus >= 2 && s.climateStatus <= 4);
    var known = s.phase !== 0, sol = s.solar || null;
    return norm({
      boardV: s.boardV, solarPvW: sol ? sol.pvW : null, solarYieldWh: sol ? sol.yieldWh : null,
      t: t, phase: s.phase, powerW: known ? s.powerW : null, fuelUsedMl: known ? s.fuelUsedMl : null,
      coolant: s.coolant, interior: s.interior, outside: s.outside, starterV: s.starterV,
      climateStatus: s.climateStatus, targetC: climate && s.targetC > 0 ? s.targetC : null
    });
  }

  function dominant(group, key) {
    var w = {}, best = null, bw = -1;
    group.forEach(function (s) { if (s[key] !== null) w[s[key]] = (w[s[key]] || 0) + s.n; });
    group.forEach(function (s) { if (s[key] !== null && w[s[key]] >= bw) { bw = w[s[key]]; best = s[key]; } });
    return best;
  }

  // Merge consecutive samples into one: weighted mean for gauges, max for the fuel counter, dominant phase.
  function merge(group) {
    if (group.length === 1) return group[0];
    var o = { g: 0, n: 0, r: 1 }, tw = 0, i, k;
    group.forEach(function (s) { o.n += s.n; tw += s.t * s.n; if (s.g) o.g = 1; if (!s.r) o.r = 0; if (s.p > (o.p || 0)) o.p = s.p; });
    o.t = Math.round(tw / o.n);
    for (i = 0; i < AVG.length; i++) {
      k = AVG[i];
      var sum = 0, w = 0;
      group.forEach(function (s) { if (s[k] !== null) { sum += s[k] * s.n; w += s.n; } });
      o[k] = w ? sum / w : null;
    }
    var fuel = null;
    group.forEach(function (s) { if (s.fuelUsedMl !== null && (fuel === null || s.fuelUsedMl > fuel)) fuel = s.fuelUsedMl; });
    o.fuelUsedMl = fuel;
    var yw = null;
    group.forEach(function (s) { if (s.solarYieldWh !== null && (yw === null || s.solarYieldWh > yw)) yw = s.solarYieldWh; });
    o.solarYieldWh = yw;
    o.phase = dominant(group, 'phase');
    o.climateStatus = dominant(group, 'climateStatus');
    o.targetC = null;
    group.forEach(function (s) { if (s.targetC !== null) o.targetC = s.targetC; });
    return o;
  }

  // Full resolution for the last fullMs, bucketMs averages up to maxMs, older data dropped.
  function compactList(arr, now, o) {
    var cutoff = now - o.fullMs, minT = now - o.maxMs, out = [], group = [], key = null;
    function flush() { if (group.length) out.push(merge(group)); group = []; key = null; }
    for (var i = 0; i < arr.length; i++) {
      var s = arr[i];
      if (s.t < minT) continue;
      if (s.t >= cutoff) { flush(); out.push(s); continue; }
      var k = Math.floor(s.t / o.bucketMs);
      if (key !== null && k !== key) flush();
      key = k; group.push(s);
    }
    flush();
    return out;
  }

  // Row: t, FIELDS, g, n, r, p, EXTRA. EXTRA comes last so that rows stored before the solar values still unpack.
  function pack(s) { return [s.t].concat(FIELDS.map(function (f) { return s[f]; }), [s.g, s.n, s.r, s.p || 0], EXTRA.map(function (f) { return s[f]; })); }
  function unpack(r) {
    if (!Array.isArray(r) || typeof r[0] !== 'number' || !isFinite(r[0])) return null;
    var o = { t: r[0], g: r[FIELDS.length + 1], n: r[FIELDS.length + 2], r: r[FIELDS.length + 3], p: r[FIELDS.length + 4] }; // p: missing in old rows
    for (var i = 0; i < FIELDS.length; i++) o[FIELDS[i]] = r[i + 1];
    for (i = 0; i < EXTRA.length; i++) o[EXTRA[i]] = r[FIELDS.length + 5 + i]; // missing in old rows: null via norm
    return norm(o);
  }

  // Receiver history (see parser.js createHistoryReader) as samples. t = receive time of the header - age.
  // g = 1 on the first sample and after a stretch the receiver could not sample (inv = true on those).
  // p = period of the sample's tier (periodT1Ms or periodT2Ms), used by the line-break rule (gapLimit).
  // Fields the receiver does not keep stay null.
  // The first n2 records come from the flash log: buckets, RunStart markers (a restart) and Anchor markers (epoch of
  // the start of the next bucket of the run). The newest run is dated from ageT2Ms, earlier runs from their anchors;
  // a run without an anchor is undated and left out (the line breaks there).
  var AGE_NONE = 0xFFFFFFFF;
  function bucketStarts(res) {
    var recs = res.records, n2 = res.n2, T2 = res.periodT2Ms, start = [], cur = 0, i, k;
    for (i = 0; i < n2; i++) { start.push(null); if (recs[i].marker && !recs[i].anchor) cur = i + 1; }
    var buckets = [], anchors = [];
    function flush() {
      buckets.forEach(function (idx, kk) {
        var best = null;
        anchors.forEach(function (a) { if (best === null || Math.abs(kk - a.j) < Math.abs(kk - best.j)) best = a; });
        if (best) start[idx] = best.t + (kk - best.j) * T2;
      });
      buckets = []; anchors = [];
    }
    for (i = 0; i < cur; i++) {
      var r = recs[i];
      if (r.marker) { if (r.anchor) anchors.push({ j: buckets.length, t: r.anchorMs }); else flush(); }
      else buckets.push(i);
    }
    flush();
    var curB = [];
    for (i = cur; i < n2; i++) if (!recs[i].marker) curB.push(i);
    if (res.ageT2Ms !== AGE_NONE) for (k = 0; k < curB.length; k++) start[curB[k]] = res.recvAt - (res.ageT2Ms + (curB.length - 1 - k) * T2);
    return start;
  }

  function fromReceiver(res) {
    var out = [], afterInvalid = false, first = true, n = res.records.length, n2 = res.n2;
    var start = bucketStarts(res);
    res.records.forEach(function (r, i) {
      var t;
      if (i < n2) {
        if (r.marker) { if (!r.anchor) afterInvalid = true; return; }
        if (start[i] === null) { afterInvalid = true; return; }
        t = start[i] + (res.periodT2Ms - res.periodT1Ms) / 2;
      } else t = res.recvAt - (res.ageT1Ms + (n - 1 - i) * res.periodT1Ms);
      if (!r.valid) { afterInvalid = true; return; }
      var known = r.phase !== 0;
      var s = norm({ t: Math.round(t), g: first || afterInvalid, n: r.weight, r: 1, p: i < n2 ? res.periodT2Ms : res.periodT1Ms,
        phase: r.phase, powerW: known ? r.powerW : null,
        fuelUsedMl: known ? r.fuelUsedMl : null, interior: r.interior, outside: r.outside,
        starterV: r.starterV === undefined ? null : r.starterV, boardV: r.boardV, solarPvW: r.pvW, solarYieldWh: r.yieldWh });
      s.inv = afterInvalid;
      out.push(s); first = false; afterInvalid = false;
    });
    return out;
  }

  function create(opts) {
    var o = {}, k;
    for (k in DEFAULTS) o[k] = opts && opts[k] !== undefined ? opts[k] : DEFAULTS[k];
    var arr = [];
    var api = {
      options: o,
      add: function (s) {
        var n = norm(s);
        if (typeof n.t !== 'number' || !isFinite(n.t)) return false;
        if (arr.length && n.t < arr[arr.length - 1].t) return false;
        arr.push(n);
        if (arr.length > o.maxSamples) arr.splice(0, arr.length - o.maxSamples);
        return true;
      },
      addMany: function (list) { var c = 0; list.forEach(function (s) { if (api.add(s)) c++; }); return c; },
      samples: function () { return arr; },
      size: function () { return arr.length; },
      last: function () { return arr.length ? arr[arr.length - 1] : null; },
      since: function (t) {
        var lo = 0, hi = arr.length;
        while (lo < hi) { var mid = (lo + hi) >> 1; if (arr[mid].t < t) lo = mid + 1; else hi = mid; }
        return arr.slice(lo);
      },
      clear: function () { arr = []; },
      // Start of the newest connection gap = time of the last own sample before it, or 0 if nothing came before.
      // null: the history has no samples at all.
      lastGapStart: function () {
        for (var i = arr.length - 1; i >= 0; i--) {
          if (arr[i].g || (i > 0 && isGap(arr[i - 1], arr[i]))) return i > 0 ? arr[i - 1].t : 0;
        }
        return arr.length ? 0 : null;
      },
      remoteCount: function () { var c = 0; arr.forEach(function (s) { if (s.r) c++; }); return c; },
      // Inserts receiver samples (fromReceiver) only where there is no own coverage: before the first sample,
      // inside a gap between two samples (flagged g or further apart than gapLimit) and after the last one if that
      // is older than gapLimit. Own samples always win. Returns the number inserted.
      fill: function (remote, now) {
        var gaps = [], i, M = 1000, minT = now - o.maxMs;
        if (!arr.length) gaps.push([-Infinity, Infinity]);
        else {
          gaps.push([-Infinity, arr[0].t]);
          for (i = 1; i < arr.length; i++) if (arr[i].g || isGap(arr[i - 1], arr[i])) gaps.push([arr[i - 1].t, arr[i].t]);
          var lastS = arr[arr.length - 1];
          if (isGap(lastS, { t: now })) gaps.push([lastS.t, Infinity]);
        }
        var add = [];
        remote.slice().sort(function (a, b) { return a.t - b.t; }).forEach(function (s) {
          if (typeof s.t !== 'number' || !isFinite(s.t) || s.t < minT || s.t > now) return;
          for (var j = 0; j < gaps.length; j++) if (s.t > gaps[j][0] + M && s.t < gaps[j][1] - M) { var n = norm(s); n.r = 1; n.inv = !!s.inv; add.push(n); return; }
        });
        if (!add.length) return 0;
        var all = arr.concat(add).sort(function (a, b) { return a.t - b.t; });
        for (i = 0; i < all.length; i++) {
          var cur = all[i], prev = i ? all[i - 1] : null;
          if (cur.inv !== undefined) cur.g = (cur.inv || !prev || isGap(prev, cur)) ? 1 : 0;      // receiver sample
          else if (cur.g && prev && prev.r && !isGap(prev, cur)) cur.g = 0;                      // own sample right after receiver data
        }
        all.forEach(function (s) { delete s.inv; });
        arr = all.filter(function (s, k) { return k === 0 || s.t !== all[k - 1].t; });
        if (arr.length > o.maxSamples) arr.splice(0, arr.length - o.maxSamples);
        return add.length;
      },
      compact: function (now) { arr = compactList(arr, now, o); if (arr.length > o.maxSamples) arr.splice(0, arr.length - o.maxSamples); return arr.length; },
      rows: function () { return arr.map(pack); },
      // Merges stored rows with what was recorded meanwhile.
      load: function (rows) {
        var loaded = [];
        (rows || []).forEach(function (r) { var s = unpack(r); if (s) loaded.push(s); });
        var all = loaded.concat(arr).sort(function (a, b) { return a.t - b.t; });
        arr = all.filter(function (s, i) { return i === 0 || s.t !== all[i - 1].t; });
        if (arr.length > o.maxSamples) arr.splice(0, arr.length - o.maxSamples);
        return arr.length;
      },
      toCsv: function (copts) { return toCsv(arr, copts); }
    };
    return api;
  }

  // Decides when a status becomes a sample: every intervalMs, and immediately when phase/climate/error change.
  function createRecorder(opts) {
    var intervalMs = (opts && opts.intervalMs) || DEFAULTS.intervalMs, last = null, gap = true;
    return {
      markGap: function (v) { gap = v !== false; },
      offer: function (status, now) {
        if (!status) return null;
        var key = status.phase + '|' + status.climateStatus + '|' + status.errorCode;
        if (last && now <= last.t) return null;
        if (last && key === last.key && now - last.t < intervalMs) return null;
        var s = fromStatus(status, now);
        if (gap || (last && now - last.t > GAP_MS)) { s.g = 1; gap = false; }
        last = { t: now, key: key };
        return s;
      }
    };
  }

  // Heating runs. The fuel counter resets with every run, so each run contributes its maximum.
  // A run only counts if heating (or run-on) was seen in it.
  function fuelRuns(samples) {
    var runs = [], cur = null, prevF = null, prevPhase = null;
    function close() { if (cur && cur.active && cur.ml > 0) runs.push({ t0: cur.t0, t1: cur.t1, ml: cur.ml }); cur = null; }
    samples.forEach(function (s) {
      var entering = s.phase === PHASE_HEATING && prevPhase !== PHASE_HEATING && prevPhase !== PHASE_RUNON;
      var f = s.fuelUsedMl;
      if (f !== null) {
        if (cur === null || f < prevF || (entering && f !== prevF)) { close(); cur = { t0: s.t, t1: s.t, ml: f, active: false }; }
        if (f > cur.ml) cur.ml = f;
        cur.t1 = s.t;
        if (s.phase === PHASE_HEATING || s.phase === PHASE_RUNON) cur.active = true;
        prevF = f;
      }
      prevPhase = s.phase;
    });
    close();
    var total = 0;
    runs.forEach(function (r) { total += r.ml; });
    return { runs: runs, total: total };
  }

  // Intervals [t0, t1] where the heater was heating (for the shaded chart bands). maxGap: fixed limit instead of gapLimit.
  function bands(samples, maxGap) {
    var out = [], cur = null, prev = null;
    samples.forEach(function (s) {
      var on = s.phase === PHASE_HEATING;
      if (cur && (s.g || (maxGap ? s.t - prev.t > maxGap : isGap(prev, s)))) { cur[1] = prev.t; out.push(cur); cur = null; }
      if (on && !cur) cur = [s.t, s.t];
      else if (!on && cur) { cur[1] = s.t; out.push(cur); cur = null; }
      prev = s;
    });
    if (cur) { cur[1] = prev.t; out.push(cur); }
    return out;
  }

  function pad(n) { return ('0' + n).slice(-2); }
  function stamp(t) {
    var d = new Date(t);
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' + pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  }

  // German Excel style: ';' separator, ',' decimal. opts: {decimal, phaseText, header (column names)}
  function toCsv(samples, opts) {
    opts = opts || {};
    var dec = opts.decimal || ',';
    function f(v, d) { return v === null ? '' : v.toFixed(d).replace('.', dec); }
    var lines = [(opts.header || ['Zeit', 'Phase', 'Phase_Text', 'Leistung_W', 'Kraftstoff_ml', 'Kuehlmittel_C', 'Innen_C', 'Aussen_C', 'Starterbatterie_V', 'Klima_Status', 'Ziel_C', 'Luecke', 'Boardbatterie_V', 'Solar_PV_W', 'Solar_Ertrag_Wh']).join(';')];
    samples.forEach(function (s) {
      lines.push([
        stamp(s.t), s.phase === null ? '' : s.phase, s.phase !== null && opts.phaseText ? opts.phaseText[s.phase] || '' : '',
        f(s.powerW, 0), f(s.fuelUsedMl, 0), f(s.coolant, 1), f(s.interior, 1), f(s.outside, 1), f(s.starterV, 2),
        s.climateStatus === null ? '' : s.climateStatus, f(s.targetC, 0), s.g ? 1 : 0,
        f(s.boardV, 2), f(s.solarPvW, 0), f(s.solarYieldWh, 0)
      ].join(';'));
    });
    return lines.join('\r\n') + '\r\n';
  }

  // IndexedDB store. Every call resolves (null/false on any failure), so the app works without storage.
  function openStore(name) {
    var dbp = null;
    function db() {
      if (dbp) return dbp;
      dbp = new Promise(function (resolve) {
        try {
          if (typeof indexedDB === 'undefined') return resolve(null);
          var r = indexedDB.open(name, 1);
          r.onupgradeneeded = function () { try { r.result.createObjectStore('kv'); } catch (e) { /* ignore */ } };
          r.onsuccess = function () { resolve(r.result); };
          r.onerror = function () { resolve(null); };
          r.onblocked = function () { resolve(null); };
        } catch (e) { resolve(null); }
      });
      return dbp;
    }
    function tx(mode, fn) {
      return db().then(function (d) {
        if (!d) return null;
        return new Promise(function (resolve) {
          try {
            var t = d.transaction('kv', mode), req = fn(t.objectStore('kv'));
            t.oncomplete = function () { resolve(req && req.result !== undefined ? req.result : true); };
            t.onerror = t.onabort = function () { resolve(null); };
          } catch (e) { resolve(null); }
        });
      }).catch(function () { return null; });
    }
    return {
      load: function () { return tx('readonly', function (s) { return s.get('history'); }).then(function (v) { return Array.isArray(v) ? v : null; }); },
      save: function (rows) { return tx('readwrite', function (s) { return s.put(rows, 'history'); }).then(function (v) { return !!v; }); },
      clear: function () { return tx('readwrite', function (s) { return s.delete('history'); }).then(function (v) { return !!v; }); }
    };
  }

  return {
    FIELDS: FIELDS, EXTRA: EXTRA, GAP_MS: GAP_MS, GAP_FACTOR: GAP_FACTOR, gapLimit: gapLimit, fromReceiver: fromReceiver, DEFAULTS: DEFAULTS, fromStatus: fromStatus, norm: norm, merge: merge, pack: pack, unpack: unpack,
    create: create, createRecorder: createRecorder, fuelRuns: fuelRuns, bands: bands, toCsv: toCsv, openStore: openStore
  };
}));
