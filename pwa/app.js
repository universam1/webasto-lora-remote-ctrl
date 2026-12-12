(function () {
  'use strict';
  var P = window.Parser, U = window.Util, H = window.Hist, C = window.Charts, I = window.I18n, _t = I.t;
  var $ = function (id) { return document.getElementById(id); };
  var reduce = window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : { matches: false };
  var MIN = 60000;

  function store(k, v) { try { if (v === undefined) return localStorage.getItem(k); localStorage.setItem(k, v); } catch (e) { /* no storage */ } return null; }
  var demo = /[?&]demo=1\b/.test(location.search) || store('demo') === '1';

  var ble = null, connected = false, busy = false, lastStatus = null, lastStatusAt = 0, roleOfDevice = null;
  var hist = H.create(), recorder = H.createRecorder(), db = demo ? null : H.openStore('standheizung'), storageOk = null;
  var settings = {
    theme: (/[?&]theme=(light|dark|night)\b/.exec(location.search) || [0, store('theme')])[1] || 'auto', fuelUnit: store('fuelUnit') || 'ml', clock24: store('clock24') !== '0', wake: store('wake') === '1'
  };
  var rangeMin = +store('range') || 120, hidden = {}, dirty = false;
  var target = +store('target') || 20, duration = +store('duration') || 120;

  function haptic(p) { try { if (navigator.vibrate) navigator.vibrate(p); } catch (e) { /* unsupported */ } }
  function nf(n) { return n.toLocaleString(I.locale); }
  function clockFmt(t) { return U.clock(t, !settings.clock24); }
  function dayFmt(t) { var d = new Date(t); return d.getDate() + '.' + (d.getMonth() + 1) + '.'; }
  function dateClockFmt(t) { return dayFmt(t) + ' ' + clockFmt(t); }

  // ---------- number tween ----------
  function setNum(el, v, fmt) {
    if (el._raf) cancelAnimationFrame(el._raf);
    var from = el._v; el._v = v;
    if (v === null || v === undefined) { el.textContent = '–'; el._v = null; return; }
    if (reduce.matches || from === null || from === undefined || from === v) { el.textContent = fmt(v); return; }
    var t0 = performance.now(), dur = 450;
    (function frame(now) {
      var k = Math.max(0, Math.min(1, (now - t0) / dur)), e = 1 - Math.pow(1 - k, 3);
      el.textContent = fmt(from + (v - from) * e);
      if (k < 1) el._raf = requestAnimationFrame(frame);
    }(t0));
  }

  // ---------- toast, sheet, ripple ----------
  function toast(text, kind) {
    var box = $('toasts');
    while (box.children.length >= 3) box.removeChild(box.firstChild);
    var t = document.createElement('div'); t.className = 'toast'; t.dataset.kind = kind || 'info';
    var icon = kind === 'ok' ? 'i-check' : kind === 'err' ? 'i-x' : 'i-info';
    t.innerHTML = '<svg class="ico" aria-hidden="true"><use href="#' + icon + '"/></svg><span></span>';
    t.lastChild.textContent = text;
    box.appendChild(t);
    setTimeout(function () { t.classList.add('out'); setTimeout(function () { if (t.parentNode) t.parentNode.removeChild(t); }, 320); }, 3400);
  }

  function confirmSheet(o) {
    return new Promise(function (resolve) {
      var root = $('sheetRoot'), prev = document.activeElement;
      $('sheetTitle').textContent = o.title; $('sheetText').textContent = o.text; $('sheetOk').textContent = o.ok;
      root.hidden = false; $('sheetCancel').focus();
      function done(v) {
        root.hidden = true;
        $('sheetOk').removeEventListener('click', yes); $('sheetCancel').removeEventListener('click', no);
        $('sheetBackdrop').removeEventListener('click', no); document.removeEventListener('keydown', key);
        if (prev && prev.focus) prev.focus();
        resolve(v);
      }
      function yes() { done(true); } function no() { done(false); }
      function key(e) {
        if (e.key === 'Escape') no();
        else if (e.key === 'Tab') { var a = [$('sheetCancel'), $('sheetOk')], i = a.indexOf(document.activeElement); e.preventDefault(); a[i === 0 ? 1 : 0].focus(); }
      }
      $('sheetOk').addEventListener('click', yes); $('sheetCancel').addEventListener('click', no);
      $('sheetBackdrop').addEventListener('click', no); document.addEventListener('keydown', key);
    });
  }

  document.addEventListener('pointerdown', function (e) {
    var b = e.target.closest && e.target.closest('button');
    if (!b || b.disabled) return;
    haptic(8);
    if (reduce.matches) return;
    var r = b.getBoundingClientRect(), s = Math.max(r.width, r.height) * 2, d = document.createElement('span');
    d.className = 'rip'; d.style.width = d.style.height = s + 'px';
    d.style.left = (e.clientX - r.left - s / 2) + 'px'; d.style.top = (e.clientY - r.top - s / 2) + 'px';
    b.appendChild(d); setTimeout(function () { if (d.parentNode) d.parentNode.removeChild(d); }, 520);
  });

  // ---------- status rendering ----------
  var fmtC = function (v) { return U.fmtNum(v, 1) + ' °C'; };

  function renderStatus(s) {
    var phaseChanged = !lastStatus || lastStatus.phase !== s.phase;
    lastStatus = s; lastStatusAt = Date.now();
    var seen = s.txDbm + (s.txAuto ? 'a' : '');
    if (!txDragging && seen !== txSeen) txPending = null;  // device reported a new value: the slider follows
    txSeen = seen;
    renderInfoLine(); updateTx();
    $('stateTile').classList.remove('loading'); $('values').classList.remove('loading'); $('conn').classList.remove('loading');
    var sum = U.stateSummary(s, { now: Date.now(), hour12: !settings.clock24 });
    var hasErr = sum.kind === 'error';
    $('stateTile').dataset.kind = sum.kind;
    $('stateText').textContent = sum.title;
    var sub = [];
    if (sum.sub) sub.push(sum.sub);
    if (sum.flags.length) sub.push(_t('Daten {0}', sum.flags.join(', ')));
    $('stateSub').textContent = sub.join('. ');

    // Hero: interior against the target of a running climate session. Without a sensor value the
    // heater state leads (hero-temps hidden), so the first thing on screen is never a dash.
    $('heroTemps').hidden = sum.interior === null;
    $('stateTile').classList.toggle('no-temp', sum.interior === null);
    setNum($('vInterior'), sum.interior, function (v) { return U.fmtNum(v, 1); });
    $('heroTarget').hidden = sum.target === null;
    $('vTarget').textContent = sum.target === null ? '–' : sum.target + ' °C';

    setNum($('vOutside'), s.outside, fmtC);
    setNum($('vCoolant'), s.coolant, fmtC);
    var burning = s.phase === 2;
    setNum($('vPower'), burning ? s.powerW / 1000 : 0, function (v) { return burning ? U.fmtNum(v, 1) + ' kW' : _t('aus'); });
    setNum($('vStarter'), s.starterV, function (v) { return U.fmtNum(v, 1) + ' V'; });
    renderSolar(s.solar, s.boardV);
    var rate = burning ? U.fmtNum(s.fuelRateLph, 2) + ' l/h' : '';
    if (settings.fuelUnit === 'lph') {
      $('fuelLbl').textContent = _t('Verbrauchsrate');
      setNum($('vFuel'), burning ? s.fuelRateLph : null, function (v) { return U.fmtNum(v, 2) + ' l/h'; });
      $('vFuelSub').textContent = s.fuelUsedMl ? _t('letzter Lauf {0} ml', nf(s.fuelUsedMl)) : '';
    } else {
      $('fuelLbl').textContent = _t(burning ? 'Verbrauch, dieser Lauf' : 'Verbrauch, letzter Lauf');
      setNum($('vFuel'), s.fuelUsedMl ? s.fuelUsedMl : null, function (v) { return nf(Math.round(v)) + ' ml'; });
      $('vFuelSub').textContent = rate;
    }
    $('vOdo').textContent = s.odometer === null ? '–' : nf(s.odometer) + ' km';
    $('vTransport').textContent = _t(s.transportHealthy ? 'in Ordnung' : 'gestört');
    $('vLastCmd').textContent = s.lastCmdId ? _t('Nr. {0}, {1}', s.lastCmdId, P.resultText(s.lastCmdResult)) : '–';
    $('vIgnition').textContent = _t(s.ignitionOn ? 'an' : 'aus');
    var veh = U.vehicleText(s);
    $('vEngine').textContent = veh.engine;
    $('vEngineCoolant').textContent = veh.engineCoolant;
    $('vSpeed').textContent = veh.speed;
    $('vGear').textContent = veh.gear;
    $('vReverse').textContent = veh.reverse;
    $('vPedals').textContent = veh.pedals;
    $('vDoor').textContent = veh.door;
    $('vLowBeam').textContent = veh.lowBeam;
    $('vBlower').textContent = veh.blower;
    $('vTank').textContent = veh.fuel;
    applyRole();

    var eb = $('errBox');
    if (hasErr) {
      var info = U.errorInfo(s.errorCode);
      $('errTitle').textContent = info.title; $('errHelp').textContent = info.help;
      var ex = []; if (s.errorStored) ex.push(_t('Fehler ist gespeichert')); if (s.kl30Lost) ex.push(_t('Klemme 30 verloren'));
      $('errExtra').textContent = ex.join(', ');
    }
    eb.hidden = !hasErr;

    // Climate tab: same wording as the overview. The ring is the running session, the duration
    // card below sets the next one.
    var rem = s.climateActive && s.remainingMin > 0;
    $('climState').textContent = s.climateActive ? sum.title : _t('Keine Klima-Sitzung');
    var cs = [];
    if (sum.target !== null) cs.push(_t('Ziel {0} °C', sum.target));
    if (rem) cs.push(_t('bis {0}', U.clock(Date.now() + s.remainingMin * MIN, !settings.clock24)));
    $('climSub').textContent = s.climateActive ? cs.join(', ') : _t('Wähle Ziel und Dauer und starte eine Sitzung.');
    var dur = s.durationMin || 0;
    $('ringFg').style.strokeDashoffset = rem && dur > 0 ? 100 - Math.max(0, Math.min(100, 100 * s.remainingMin / dur)) : 100;
    $('ringVal').textContent = rem ? U.hm(s.remainingMin) + ' h' : '–';
    $('ringLbl').textContent = _t(rem ? 'noch' : 'aus');
    $('remainRing').setAttribute('role', 'img');
    $('remainRing').setAttribute('aria-label', rem ? _t('Klima-Sitzung noch {0}', P.formatDuration(s.remainingMin)) : _t('Keine Klima-Sitzung'));

    var la = $('linkAge');
    if (roleOfDevice === 1) {
      la.hidden = false;
      var recv = _t(s.rssi > -100 ? 'gut' : s.rssi > -115 ? 'schwach' : 'sehr schwach'), rs = String(s.rssi).replace('-', '−'), sn = String(s.snr).replace('-', '−');
      la.textContent = s.linkAgeSaturated ? _t('Funkkontakt zum Fahrzeug vor mehr als 4 min, Empfang {0} ({1} dBm, Rauschabstand {2} dB)', recv, rs, sn)
        : _t('Funkkontakt zum Fahrzeug vor {3} s, Empfang {0} ({1} dBm, Rauschabstand {2} dB)', recv, rs, sn, s.linkAgeS);
    } else la.hidden = true;
    $('btnShare').hidden = !navigator.share;

    var smp = recorder.offer(s, lastStatusAt);
    if (smp && hist.add(smp)) dirty = true;
    if (roleOfDevice === 0 && !histAsked && ble) requestHistory();
    if (phaseChanged) updateSparks();
    updateAge();
  }

  // Board battery and Victron SmartSolar rows: only with a solar block (sender, old firmware, no key or a stale
  // record give solar = null and boardV = null).
  function renderSolar(sol, boardV) {
    $('solarRows').hidden = !sol;
    if (!sol) return;
    setNum($('vBoard'), boardV, function (v) { return U.fmtNum(v, 2) + ' V'; });
    setNum($('vSolarPv'), sol.pvW, function (v) { return nf(Math.round(v)) + ' W'; });
    $('vSolarYield').textContent = sol.yieldWh === null ? '' : _t('Ertrag heute {0} Wh', nf(sol.yieldWh));
    setNum($('vSolarCurrent'), sol.currentA, function (v) { return (v > 0 ? '+' : '') + U.fmtNum(v, 1).replace('-', '−') + ' A'; });
    $('vSolarState').textContent = sol.stateText === null ? '–' : sol.stateText;
    var err = sol.error !== null && sol.error !== 0;
    $('solarErrRow').hidden = !err;
    if (err) $('vSolarError').textContent = _t('Fehler {0}', sol.error);
  }

  // History of the receiver: once per connection after the first status, only what the own recording is missing.
  // The trips follow when the download has ended, whatever its result (the firmware answers Busy while one runs).
  var histAsked = false;
  function requestHistory() {
    histAsked = true;
    var gen = tripGen;
    if (!ble.fetchHistory) { requestTrips(gen, false); return; }
    var last = hist.last(), now = Date.now(), age = last ? Math.ceil((now - last.t) / MIN) + 2 : 0;
    if (age >= H.DEFAULTS.maxMs / MIN) age = Math.floor(H.DEFAULTS.maxMs / MIN);  // the app keeps 30 days; the receiver holds more
    (ble.setTime ? ble.setTime() : Promise.resolve()).then(function () { return ble.fetchHistory(age); }).then(function (r) {
      if (!r.ok && !r.unsupported) toast(_t('Verlauf vom Receiver konnte nicht geladen werden: {0}', r.text), 'err');
    }).catch(function (e) { console.error(e); }).then(function () { requestTrips(gen, false); });
  }
  // Trips of the receiver (op 0x20): once per connection after the history. Shown newest first.
  // The card is there whenever a receiver is connected; tripState says what it shows while the list is empty.
  var trips = [], tripsAt = 0, tripState = 'idle', tripText = '', tripGen = 0;
  function dayTime(t) { return t === null ? _t('Zeit unbekannt') : dayFmt(t) + ' ' + clockFmt(t); }
  function renderTrips() {
    var card = $('tripCard');
    // The list stays after a disconnect, like the last status; only a connection to another device clears it.
    card.hidden = !(roleOfDevice === 0 && (connected || trips.length));
    var list = $('tripList');
    list.textContent = '';
    $('btnTripCsv').hidden = !trips.length;
    $('btnTripShare').hidden = !trips.length || !navigator.share;
    var note = tripState === 'unsupported' ? _t('Fahrten: Receiver-Firmware zu alt')
      : tripState === 'error' ? _t('Fahrten konnten nicht geladen werden: {0}', tripText)
      : tripState === 'ok' ? _t('Noch keine Fahrten') : _t('Fahrten werden geladen …');
    $('tripNote').hidden = !!trips.length;
    $('tripNote').textContent = note;
    if (!trips.length) { $('tripInfo').textContent = ''; return; }
    var total = 0;
    trips.slice().reverse().forEach(function (t) {
      if (t.km) total += t.km;
      var row = document.createElement('div'); row.className = 'trip-row';
      var a = document.createElement('span'); a.className = 't';
      a.textContent = t.open ? _t('{0}, unterwegs', dayTime(t.start)) : t.dated ? dayTime(t.start) + ' – ' + (t.end ? clockFmt(t.end) : '?') : _t('Zeit unbekannt');
      var d = document.createElement('span'); d.className = 'd';
      d.textContent = t.km !== null ? nf(t.km) + ' km' : '–';
      var m = document.createElement('span'); m.className = 'm';
      m.textContent = (t.startKm !== null ? nf(t.startKm) : '?') + ' → ' + (t.endKm !== null ? nf(t.endKm) : '?') + ' km' + (t.guess ? _t(', Ankunft geschätzt') : '') + (t.startHome && t.endHome ? _t(', von und nach Hause') : t.startHome ? _t(', ab Zuhause') : t.endHome ? _t(', zu Hause angekommen') : '');
      row.appendChild(a); row.appendChild(d); row.appendChild(m);
      list.appendChild(row);
    });
    $('tripInfo').textContent = _t('{0} Fahrten, {1} km', nf(trips.length), nf(total)) + (connected ? '' : ' · ' + _t('Stand {0}', dayTime(tripsAt)));
  }
  function tripCsvFile() { return '\ufeff' + U.tripsCsv(trips); }
  function downloadTripCsv() {
    try {
      var url = URL.createObjectURL(new Blob([tripCsvFile()], { type: 'text/csv;charset=utf-8' })), a = document.createElement('a');
      a.href = url; a.download = 'fahrten.csv'; document.body.appendChild(a); a.click(); a.remove();
      setTimeout(function () { URL.revokeObjectURL(url); }, 1000);
    } catch (e) { toast(_t('Export fehlgeschlagen'), 'err'); }
  }
  // Share sheet: the CSV as a file where the browser can share files, else as text.
  function shareTrips() {
    if (!trips.length || !navigator.share) return;
    var data = { title: _t('Fahrten') };
    try {
      var f = new File([tripCsvFile()], 'fahrten.csv', { type: 'text/csv' });
      if (navigator.canShare && navigator.canShare({ files: [f] })) data.files = [f];
    } catch (e) { /* no File constructor: text */ }
    if (!data.files) data.text = U.tripsCsv(trips);
    navigator.share(data).catch(function () { /* cancelled */ });
  }
  var TRIP_RETRY_MS = 1500;
  function requestTrips(gen, retried) {
    if (gen !== tripGen) return;
    if (!ble || !ble.fetchTrips) { tripState = 'unsupported'; renderTrips(); return; }
    tripState = 'loading'; renderTrips();
    ble.fetchTrips().then(function (r) {
      if (gen !== tripGen) return;  // the connection changed meanwhile
      if (r.ok) { trips = r.trips; tripsAt = Date.now(); tripState = 'ok'; }
      else if (r.unsupported) tripState = 'unsupported';
      else if (r.busy && !retried) { setTimeout(function () { requestTrips(gen, true); }, TRIP_RETRY_MS); return; }
      else { tripState = 'error'; tripText = r.text; toast(_t('Fahrten konnten nicht geladen werden: {0}', r.text), 'err'); }
      renderTrips();
    });
  }
  function receiveHistory(download) {
    var now = Date.now(), n = hist.fill(H.fromReceiver(download), now);
    if (!n) return;
    hist.compact(now); dirty = true; persist();
    renderCharts(false); updateSparks();
  }

  // The remote (sender) gets no engine, body or tank values over LoRa: hide those rows there.
  function applyRole() {
    var sender = roleOfDevice === 1;
    $('moreGrid').classList.toggle('is-sender', sender);
    $('rxHint').hidden = !sender;
  }

  function updateAge() {
    var age = lastStatusAt ? Date.now() - lastStatusAt : null;
    $('ageText').textContent = lastStatusAt ? _t('Aktualisiert {0}', U.agoText(age)) : _t('Noch keine Daten');
    var stale = connected && lastStatusAt && U.isStale(age);
    $('staleBanner').hidden = !stale;
    if (stale) $('staleText').textContent = _t('Daten veraltet, letzte Aktualisierung {0}.', U.agoText(age));
  }

  var connKind = 'off', devLabel = '', searching = false, retryable = false;
  function setConn(text, kind) {
    connKind = kind || 'off';
    // The chip carries only the state; the device name sits in the connection card below.
    $('connState').textContent = text;
    $('connChip').dataset.kind = connKind;
    connected = !!(ble && ble.isConnected());
    $('pairHelp').hidden = connKind === 'ok';
    $('conn').classList.toggle('compact', connKind === 'ok');
    if (!connected || connKind !== 'ok') recorder.markGap();
    if (connKind !== 'ok' && connKind !== 'busy') { histAsked = false; tripGen++; tripState = trips.length ? 'ok' : 'idle'; }
    $('btnConnect').hidden = connKind === 'ok' || connKind === 'busy';
    $('btnDisconnect').hidden = !(connKind === 'ok' || connKind === 'busy');
    $('btnRetry').hidden = !(retryable && connKind === 'off');
    $('btnDisconnect').textContent = _t(searching ? 'Abbrechen' : 'Trennen');
    var load = connKind === 'busy' && !lastStatus;
    $('stateTile').classList.toggle('loading', load); $('values').classList.toggle('loading', load); $('conn').classList.toggle('loading', load);
    renderTrips(); updateButtons(); updateAge();
  }

  function updateButtons() {
    var reason = '';
    if (!connected) reason = _t('Nicht verbunden.');
    else if (busy) reason = _t('Befehl läuft …');
    ['btnClimOn', 'btnClimOff', 'btnHeat', 'btnStop', 'btnQuery'].forEach(function (id) { $(id).disabled = !!reason; });
    $('reason').textContent = reason;
    updateTx(); updateFw(); updateNet(); updateVictron(); updateLog();
  }

  // ---------- TX power of the connected device (2..20 dBm, nothing goes over the air) ----------
  var lastInfo = null, txPending = null, txDragging = false, txSeen = null;
  // Overview: plain words ("Fahrzeug", "Fernbedienung"). Settings: the technical details.
  function renderInfoLine() {
    if (!lastInfo) return;
    var d = lastStatus ? lastStatus.txDbm : null;
    $('devInfo').textContent = U.roleLabel(lastInfo.role) + (lastInfo.role === 1 ? _t(', Status über Funk vom Fahrzeug') : '');
    $('devTech').textContent = _t('{0}: {1}, {2}, Firmware {3}', devLabel || U.roleLabel(lastInfo.role), U.roleLabel(lastInfo.role),
      U.transportLabel(lastInfo.transport), lastInfo.fw || '?') + (d ? _t(', Sendeleistung {0}', P.txSettingText(d, lastStatus.txAuto)) : '');
  }
  // Renders the control. The slider follows the device unless the user is dragging it or has a
  // pending value of their own. Event listeners are added once in bindTx(), never here.
  function updateTx() {
    var cur = lastStatus ? lastStatus.txDbm : null;
    var st = P.txControlState(cur, txPending, connected, busy, lastStatus ? lastStatus.txAuto === true : false);
    var sl = $('txSlider');
    sl.disabled = st.disabled;
    if (!txDragging) sl.value = st.value;
    $('txVal').textContent = (st.auto && txPending === null ? P.txSettingText(st.value, true) : st.value + ' dBm') + ' · ' + P.txMilliwattText(st.value) + ' mW';
    $('txOver').hidden = !st.aboveLegal;
    $('txSet').disabled = !st.canSet;
    Array.prototype.forEach.call($('txChips').querySelectorAll('button'), function (b) {
      var c = +b.dataset.dbm === 0 ? { disabled: st.autoChip.disabled, pressed: st.autoChip.pressed }
        : st.chips.filter(function (x) { return x.dbm === +b.dataset.dbm; })[0];
      b.disabled = !c || c.disabled;
      b.setAttribute('aria-pressed', c && c.pressed ? 'true' : 'false');
    });
    $('txDevice').textContent = _t('Verbundenes Gerät: {0}', connected ? (devLabel || (lastInfo ? lastInfo.roleText : '?')) : '–');
    $('txHint').textContent = (connected && st.current === null ? _t('Anzeige erst ab neuer Firmware. ') : '') +
      _t('Gilt nur für das verbundene Gerät, nichts geht über Funk. Auto beginnt mit 5 dBm und geht bei fehlender Antwort in 5-dB-Schritten bis 20 dBm; das Fahrzeug folgt der Fernbedienung. Nach einem Neustart gilt wieder Auto.');
  }
  async function setTxPower(dbm) {
    if (dbm === 0) {  // Auto: no confirmation, the level is chosen by the device
      txPending = null; updateTx();
      await run(P.OP.TX_POWER, { auto: true }, _t('Sendeleistung Auto'));
      return;
    }
    if (P.txNeedsConfirm(dbm)) {
      var ok = await confirmSheet({
        title: _t('Sendeleistung {0} dBm?', dbm),
        text: _t('{0} dBm sind etwa {1} mW und liegen über dem Standard von 10 dBm (erlaubt sind 10 mW ERP im 433-MHz-Band, je nach Antennengewinn). Nur für den Antennentest verwenden. Nach einem Neustart gilt wieder Standard.', dbm, P.txMilliwattText(dbm)),
        ok: _t('{0} dBm setzen', dbm)
      });
      if (!ok) return;
    }
    txPending = dbm; updateTx();
    await run(P.OP.TX_POWER, { dbm: dbm }, _t('Sendeleistung {0} dBm', dbm));
  }
  function bindTx() {
    var sl = $('txSlider');
    sl.addEventListener('input', function () { txPending = +sl.value; updateTx(); });
    ['pointerdown', 'touchstart'].forEach(function (n) { sl.addEventListener(n, function () { txDragging = true; }, { passive: true }); });
    ['pointerup', 'pointercancel', 'touchend', 'change', 'blur'].forEach(function (n) { sl.addEventListener(n, function () { txDragging = false; }); });
    $('txSet').addEventListener('click', function () { setTxPower(+sl.value); });
    Array.prototype.forEach.call($('txChips').querySelectorAll('button'), function (b) {
      b.addEventListener('click', function () { setTxPower(+b.dataset.dbm); });
    });
  }

  // ---------- firmware update (op 0x33): the device joins a stored WLAN and installs the newest GitHub release ----------
  var fwRunning = false;
  function fwStatus(t, kind) { var e = $('fwStatus'); e.textContent = t; e.dataset.kind = kind || ''; }
  function updateFw() {
    var show = !demo && connected;
    $('fwCard').hidden = !show;
    if (!show) return;
    $('fwInfo').textContent = lastInfo ? _t('{0}, {1}, Firmware {2}', devLabel || lastInfo.roleText, U.roleLabel(lastInfo.role), lastInfo.fw || '?') : '';
    $('fwRun').disabled = fwRunning || busy;
  }
  async function runUpdate() {
    if (fwRunning || !ble || !ble.update) return;
    var ok = await confirmSheet({
      title: _t('Firmware aktualisieren?'),
      text: _t('Das Gerät lädt die neueste Version von GitHub. Es braucht dafür ein eingerichtetes WLAN mit Internet in Reichweite. Die Heizung muss aus sein. Das Gerät startet danach neu.'),
      ok: _t('Aktualisieren')
    });
    if (!ok) return;
    fwRunning = true; fwStatus(_t('Sende Befehl …'), ''); updateFw();
    var r;
    try { r = await ble.update(); } finally { fwRunning = false; }
    fwStatus(r.text, r.ok ? 'ok' : 'err'); toast(r.text, r.ok ? 'ok' : 'err'); haptic(r.ok ? 25 : [40, 60, 40]);
    updateFw();
  }

  function setCmdLine(t, kind) { var e = $('cmdLine'); e.textContent = t; e.dataset.kind = kind || ''; }

  var callbacks = {
    onState: function (t, k) { setConn(t, k); },
    onSearch: function (kind) { searching = kind === 'searching'; retryable = kind === 'timeout'; },
    onInfo: function (info, name) {
      // The trips belong to one receiver: another device (or a sender) starts with an empty list.
      if (info.role !== 0 || (name || '') !== devLabel) trips = [];
      roleOfDevice = info.role; devLabel = name || ''; lastInfo = info;
      $('devName').textContent = name || info.roleText;
      renderInfoLine(); updateTx(); applyRole(); renderTrips(); updateFw(); updateVictron(); updateLog();
    },
    onStatus: renderStatus,
    onHistory: receiveHistory,
    onAuthFailed: function () { renderAuth(); showView('einstellungen'); $('passphrase').focus(); },
    onError: function (m) { setCmdLine(m, 'err'); toast(m, 'err'); if (m.indexOf(_t('Verbindung fehlgeschlagen')) === 0) openPairHelp(); },
    onBusy: function (b) { busy = b; updateButtons(); },
    onResult: function (r, t) { setCmdLine(t, r.stage === 4 ? 'err' : ''); if (fwRunning) fwStatus(t, r.stage === 4 ? 'err' : ''); }
  };

  async function run(op, args, label) {
    setCmdLine(label + ' …', '');
    var r = await ble.send(op, args);
    setCmdLine(label + ': ' + r.text, r.ok ? 'ok' : 'err');
    toast(label + ': ' + r.text, r.ok ? 'ok' : 'err');
    haptic(r.ok ? 25 : [40, 60, 40]);
  }

  // ---------- tabs ----------
  var TABS = ['uebersicht', 'klima', 'verlauf', 'einstellungen'], tab = null;
  function showView(name, first) {
    if (TABS.indexOf(name) < 0) name = 'uebersicht';
    if (name === tab) return;
    var dir = first || tab === null ? 0 : TABS.indexOf(name) > TABS.indexOf(tab) ? 1 : -1;
    tab = name;
    TABS.forEach(function (n) {
      var v = $('view-' + n), on = n === name;
      v.hidden = !on; v.classList.remove('in-right', 'in-left');
      if (on && dir) { void v.offsetWidth; v.classList.add(dir > 0 ? 'in-right' : 'in-left'); }
    });
    Array.prototype.forEach.call(document.querySelectorAll('#tabbar a'), function (a) {
      if (a.dataset.tab === name) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current');
    });
    window.scrollTo(0, 0);
    if (name === 'verlauf') renderCharts(true);
  }
  function goTo(name) { if (location.hash !== '#' + name) location.hash = name; else showView(name); }
  window.addEventListener('hashchange', function () { showView(location.hash.slice(1)); });

  var sx = 0, sy = 0, sTarget = null;
  document.addEventListener('touchstart', function (e) {
    var t = e.touches[0]; sx = t.clientX; sy = t.clientY;
    sTarget = e.touches.length === 1 && !(e.target.closest && e.target.closest('.noswipe, input, select, .sheet, #tabbar')) ? 1 : null;
  }, { passive: true });
  document.addEventListener('touchend', function (e) {
    if (!sTarget) return;
    var t = e.changedTouches[0], dx = t.clientX - sx, dy = t.clientY - sy; sTarget = null;
    if (Math.abs(dx) < 70 || Math.abs(dy) > Math.abs(dx) * 0.6) return;
    var i = TABS.indexOf(tab) + (dx < 0 ? 1 : -1);
    if (i >= 0 && i < TABS.length) { haptic(10); goTo(TABS[i]); }
  }, { passive: true });

  // ---------- climate controls ----------
  var CX = 100, CY = 100, R = 80, A0 = 150, SWEEP = 240;
  function polar(a) { var r = a * Math.PI / 180; return [CX + R * Math.cos(r), CY + R * Math.sin(r)]; }
  function arcPath(a0, a1) {
    var p0 = polar(a0), p1 = polar(a1);
    return 'M' + p0[0].toFixed(2) + ' ' + p0[1].toFixed(2) + 'A' + R + ' ' + R + ' 0 ' + (a1 - a0 > 180 ? 1 : 0) + ' 1 ' + p1[0].toFixed(2) + ' ' + p1[1].toFixed(2);
  }
  function setTarget(v, save) {
    target = U.clamp(Math.round(v), 10, 24);
    var a = A0 + SWEEP * (target - 10) / 14, k = polar(a);
    $('arcBg').setAttribute('d', arcPath(A0, A0 + SWEEP)); $('arcFg').setAttribute('d', arcPath(A0, a));
    $('arcKnob').setAttribute('cx', k[0]); $('arcKnob').setAttribute('cy', k[1]);
    $('arcVal').textContent = target;
    $('arc').setAttribute('aria-valuenow', target); $('arc').setAttribute('aria-valuetext', target + ' °C');
    $('tMinus').disabled = target <= 10; $('tPlus').disabled = target >= 24;
    if (save) store('target', target);
    markPresets();
  }
  function setDuration(m, save) {
    duration = U.clamp(Math.round(m / 10) * 10, 10, 480);
    $('duration').value = duration; $('durationLbl').textContent = duration % 60 ? P.formatDuration(duration) : duration / 60 + ' h';
    if (save) store('duration', duration);
    markPresets();
  }
  function markPresets() {
    var m = U.matchPreset(target, duration);
    Array.prototype.forEach.call($('presets').children, function (b) { b.setAttribute('aria-pressed', b.dataset.id === m); });
    Array.prototype.forEach.call($('durChips').children, function (b) { b.setAttribute('aria-pressed', +b.dataset.min === duration); });
  }
  function pointerTarget(e) {
    var svg = $('arc'), r = svg.getBoundingClientRect(), sc = 200 / r.width;
    var x = (e.clientX - r.left) * sc - CX, y = (e.clientY - r.top) * sc - CY;
    var d = ((Math.atan2(y, x) * 180 / Math.PI) - A0 + 720) % 360;
    if (d > SWEEP) d = d > SWEEP + (360 - SWEEP) / 2 ? 0 : SWEEP;
    var v = 10 + Math.round(d / SWEEP * 14);
    if (v !== target) { haptic(6); setTarget(v, true); }
  }
  function buildClimate() {
    U.PRESETS.forEach(function (p) {
      var b = document.createElement('button'); b.textContent = U.presetLabel(p); b.dataset.id = p.id;
      b.addEventListener('click', function () { setTarget(p.targetC, true); setDuration(p.durationMin, true); });
      $('presets').appendChild(b);
    });
    U.DURATIONS.forEach(function (m) {
      var b = document.createElement('button'); b.textContent = m / 60 + ' h'; b.dataset.min = m;
      b.addEventListener('click', function () { setDuration(m, true); });
      $('durChips').appendChild(b);
    });
    var drag = false, svg = $('arc');
    svg.addEventListener('pointerdown', function (e) { drag = true; svg.setPointerCapture(e.pointerId); pointerTarget(e); });
    svg.addEventListener('pointermove', function (e) { if (drag) pointerTarget(e); });
    svg.addEventListener('pointerup', function () { drag = false; });
    svg.addEventListener('pointercancel', function () { drag = false; });
    svg.addEventListener('keydown', function (e) {
      var d = { ArrowUp: 1, ArrowRight: 1, ArrowDown: -1, ArrowLeft: -1 }[e.key];
      if (d) { e.preventDefault(); setTarget(target + d, true); }
      else if (e.key === 'Home') { e.preventDefault(); setTarget(10, true); } else if (e.key === 'End') { e.preventDefault(); setTarget(24, true); }
    });
    $('tMinus').addEventListener('click', function () { setTarget(target - 1, true); });
    $('tPlus').addEventListener('click', function () { setTarget(target + 1, true); });
    $('duration').addEventListener('input', function () { setDuration(+this.value, true); });
    setTarget(target); setDuration(duration);
  }

  // ---------- charts ----------
  var RANGES = [[30, '30 min'], [120, '2 h'], [720, '12 h'], [1440, '24 h'], [10080, '7 d'], [43200, '30 d']];
  var SERIES = [
    { key: 'interior', name: _t('Innen'), color: 'var(--s1)' }, { key: 'outside', name: _t('Außen'), color: 'var(--s3)' },
    { key: 'coolant', name: _t('Kühlmittel'), color: 'var(--s2)' }, { key: 'targetC', name: _t('Ziel'), color: 'var(--muted)', dash: true }
  ];

  var BATT_SERIES = [
    { key: 'starterV', name: _t('Starterbatterie'), color: 'var(--s1)' }, { key: 'boardV', name: _t('Boardbatterie'), color: 'var(--s3)' }
  ];

  function pts(samples, key, scale) { return samples.map(function (s) { return { t: s.t, v: s[key] === null ? null : s[key] * (scale || 1), g: s.g, p: s.p }; }); }
  function thin(data, t0, t1, width) { return data.length > width * 1.5 ? C.bucketize(data, t0, t1, Math.round(width)) : data; }

  function buildChartUi() {
    RANGES.forEach(function (r) {
      var b = document.createElement('button'); b.textContent = r[1]; b.dataset.min = r[0];
      b.addEventListener('click', function () { rangeMin = r[0]; store('range', rangeMin); renderCharts(true); });
      $('rangeChips').appendChild(b);
    });
    [[SERIES, 'legTemp'], [BATT_SERIES, 'legBatt']].forEach(function (g) {
      g[0].forEach(function (s) {
        var b = document.createElement('button'); b.dataset.key = s.key; b.setAttribute('aria-pressed', 'true');
        b.innerHTML = '<i class="sw' + (s.dash ? ' dashsw' : '') + '"></i><span></span>'; b.lastChild.textContent = s.name;
        if (!s.dash) b.firstChild.style.background = s.color;
        b.addEventListener('click', function () { hidden[s.key] = !hidden[s.key]; b.setAttribute('aria-pressed', !hidden[s.key]); renderCharts(false); });
        $(g[1]).appendChild(b);
      });
    });
  }

  function renderCharts(animate) {
    if (tab !== 'verlauf') return;
    Array.prototype.forEach.call($('rangeChips').children, function (b) { b.setAttribute('aria-pressed', +b.dataset.min === rangeMin); });
    var now = Date.now(), t0 = now - rangeMin * MIN, samples = hist.since(t0), w = Math.max(240, $('chTemp').clientWidth || 320);
    var common = { t0: t0, t1: now, fmtX: rangeMin > 1440 ? dateClockFmt : clockFmt, fmtTick: rangeMin > 2880 ? dayFmt : null, animate: animate, emptyText: _t('Noch keine Daten in diesem Zeitraum'), runName: _t('Lauf') };
    function opt(o) { for (var k in common) o[k] = common[k]; return o; }
    // keep an open tooltip while the user reads values
    function redraw(id, fn) { var h = $(id); if (!animate && h.querySelector('.tip:not([hidden])')) return; fn(h); }

    redraw('chTemp', function (h) {
      C.line(h, opt({
        height: 210, label: _t('Temperaturverlauf'), fmtY: String, fmtV: fmtC,
        series: SERIES.map(function (s) { return { key: s.key, name: s.name, color: s.color, dash: s.dash, hidden: !!hidden[s.key], data: thin(pts(samples, s.key), t0, now, w / 2) }; })
      }));
    });
    redraw('chPower', function (h) {
      C.line(h, opt({
        height: 170, label: _t('Heizleistung in kW'), yMin: 0, yMax: 5, fmtY: function (v) { return U.fmtNum(v, v % 1 ? 1 : 0); },
        fmtV: function (v) { return U.fmtNum(v, 2) + ' kW'; }, bands: H.bands(samples),
        series: [{ key: 'powerW', name: _t('Leistung'), color: 'var(--s2)', area: true, data: thin(pts(samples, 'powerW', 0.001), t0, now, w / 2) }]
      }));
    });
    redraw('chBatt', function (h) {
      C.line(h, opt({
        height: 190, label: _t('Spannung von Starterbatterie und Boardbatterie in Volt'), yMin: 11.5, yMax: 14.5,
        fmtY: function (v) { return U.fmtNum(v, 1); }, fmtV: function (v) { return U.fmtNum(v, 2) + ' V'; },
        series: BATT_SERIES.map(function (s) { return { key: s.key, name: s.name, color: s.color, hidden: !!hidden[s.key], data: thin(pts(samples, s.key), t0, now, w / 2) }; })
      }));
    });
    var yieldWh = null;
    for (var yi = samples.length - 1; yi >= 0; yi--) if (samples[yi].solarYieldWh !== null) { yieldWh = samples[yi].solarYieldWh; break; }
    $('solarYieldNote').textContent = yieldWh === null ? '' : _t('Ertrag heute {0} Wh', nf(yieldWh));
    redraw('chSolar', function (h) {
      C.line(h, opt({
        height: 170, label: _t('Solarleistung in Watt'), yMin: 0, yMax: 100, fmtY: function (v) { return U.fmtNum(v, 0); },
        fmtV: function (v) { return U.fmtNum(v, 0) + ' W'; },
        series: [{ key: 'solarPvW', name: _t('Leistung'), color: 'var(--s2)', area: true, data: thin(pts(samples, 'solarPvW'), t0, now, w / 2) }]
      }));
    });
    var fr = H.fuelRuns(samples);
    $('fuelTotal').textContent = _t('Gesamt {0} ml', nf(Math.round(fr.total)));
    redraw('chFuel', function (h) {
      C.bars(h, opt({ height: 160, label: _t('Verbrauch je Heizlauf in ml'), runs: fr.runs, color: 'var(--s2)', fmtY: String, fmtV: function (v) { return nf(Math.round(v)) + ' ml'; } }));
    });
    var first = hist.samples()[0];
    $('histInfo').textContent = hist.size() ? _t('{0} Messpunkte seit {1}', nf(hist.size()), clockFmt(first.t)) + (hist.remoteCount() ? _t(', davon {0} Messpunkte vom Receiver', nf(hist.remoteCount())) : '') + (db && storageOk === false ? _t(' (nur im Arbeitsspeicher)') : '') : _t('Noch kein Verlauf aufgezeichnet.');
    $('btnCsv').disabled = !hist.size();
  }

  function updateSparks() {
    var now = Date.now(), t0 = now - 30 * MIN, s = hist.since(t0);
    var warm = lastStatus && lastStatus.phase === 2;  // the cabin curve glows with the burner
    [['spInterior', 'interior', 1, warm ? 'var(--ember)' : 'var(--s1)'], ['spPower', 'powerW', 0.001, 'var(--s2)'], ['spStarter', 'starterV', 1, 'var(--s1)'], ['spBoard', 'boardV', 1, 'var(--s3)']].forEach(function (d) {
      var host = $(d[0]); host.style.color = d[3];
      C.spark(host, pts(s, d[1], d[2]), { t0: t0, t1: now, color: d[3], w: Math.max(60, host.clientWidth || 100), h: 26 });
    });
  }

  // ---------- history persistence ----------
  function persist() {
    if (!db || !dirty) return;
    dirty = false; hist.compact(Date.now());
    db.save(hist.rows()).then(function (ok) { storageOk = ok; });
  }
  function downloadCsv() {
    var csv = '﻿' + hist.toCsv({ phaseText: P.PHASE_TEXT, decimal: I.dec, header: I.csvHeader(null) });
    try {
      var url = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8' })), a = document.createElement('a');
      a.href = url; a.download = 'standheizung-verlauf.csv'; document.body.appendChild(a); a.click(); document.body.removeChild(a);
      setTimeout(function () { URL.revokeObjectURL(url); }, 2000);
      toast(_t('CSV exportiert'), 'ok');
    } catch (e) { toast(_t('Export fehlgeschlagen'), 'err'); }
  }
  async function clearHistory() {
    var ok = await confirmSheet({ title: _t('Verlauf löschen?'), text: _t('Alle aufgezeichneten Messwerte werden entfernt. Das kann nicht rückgängig gemacht werden.'), ok: _t('Löschen') });
    if (!ok) return;
    hist.clear(); dirty = false;
    if (db) await db.clear();
    renderCharts(true); updateSparks(); toast(_t('Verlauf gelöscht'), 'ok');
  }

  // ---------- settings ----------
  // The browser bar follows the theme: navy by day and in the dark theme, black in Nachtlicht.
  var THEME_BAR = { light: '#0a2f5a', dark: '#08182a', night: '#0a0705' };
  function applyTheme() {
    var t = settings.theme;
    if (THEME_BAR[t]) document.documentElement.dataset.theme = t; else delete document.documentElement.dataset.theme;
    var meta = document.querySelector('meta[name="theme-color"]');
    if (meta && meta.setAttribute) meta.setAttribute('content', THEME_BAR[t] || THEME_BAR.light);
  }

  var wl = null;
  async function applyWake() {
    try {
      if (settings.wake && document.visibilityState === 'visible' && navigator.wakeLock) {
        if (!wl) { wl = await navigator.wakeLock.request('screen'); wl.addEventListener('release', function () { wl = null; }); }
      } else if (wl) { var l = wl; wl = null; await l.release(); }
    } catch (e) { wl = null; }
  }

  var installEvt = null;
  function bindSettings() {
    $('theme').value = settings.theme; $('fuelUnit').value = settings.fuelUnit;
    $('clock24').checked = settings.clock24; $('wake').checked = settings.wake; $('demoToggle').checked = demo;
    $('appVersion').textContent = U.VERSION;
    $('theme').addEventListener('change', function () { settings.theme = this.value; store('theme', this.value); applyTheme(); });
    $('fuelUnit').addEventListener('change', function () { settings.fuelUnit = this.value; store('fuelUnit', this.value); if (lastStatus) { var s = lastStatus; $('vFuel')._v = null; renderStatus(s); } });
    $('clock24').addEventListener('change', function () { settings.clock24 = this.checked; store('clock24', this.checked ? '1' : '0'); renderCharts(true); });
    $('wake').addEventListener('change', function () { settings.wake = this.checked; store('wake', this.checked ? '1' : '0'); applyWake(); });
    if (!navigator.wakeLock) { $('wake').disabled = true; $('wakeHint').textContent = _t('Wird von diesem Browser nicht unterstützt.'); }
    else $('wakeHint').textContent = _t('Hält den Bildschirm an, solange die App sichtbar ist.');
    $('demoToggle').addEventListener('change', function () {
      store('demo', this.checked ? '1' : '0');
      location.replace(location.pathname + (this.checked ? '?demo=1' : '') + location.hash);
    });
    $('btnClearHist2').addEventListener('click', clearHistory);
    window.addEventListener('beforeinstallprompt', function (e) {
      e.preventDefault(); installEvt = e; $('btnInstall').hidden = false; $('installHint').hidden = true;
    });
    window.addEventListener('appinstalled', function () { installEvt = null; $('btnInstall').hidden = true; toast(_t('App installiert'), 'ok'); });
    $('btnInstall').addEventListener('click', function () {
      if (!installEvt) return;
      installEvt.prompt(); installEvt.userChoice.then(function () { installEvt = null; $('btnInstall').hidden = true; });
    });
    if (window.matchMedia && matchMedia('(display-mode: standalone)').matches) $('installHint').textContent = _t('Die App ist installiert.');
    document.addEventListener('visibilitychange', function () {
      applyWake();
      if (document.visibilityState === 'hidden') persist();
      else if (!demo && ble && !connected && !ble.userDisconnect) autoConnect(!!ble.device);
    });
    window.addEventListener('pagehide', persist);
  }

  function renderAuth() {
    var have = window.Ble && window.Ble.hasKey && window.Ble.hasKey();
    var pass = window.Ble && window.Ble.getPassphrase ? window.Ble.getPassphrase() : null;
    $('authState').textContent = have && pass ? _t('Passphrase gespeichert.')
      : have ? _t('Schlüssel gespeichert, Passphrase nicht. Zum Anzeigen hier noch einmal eingeben und speichern.')
      : _t('Keine Passphrase gespeichert. Ohne sie lässt das Gerät keine Verbindung zu.');
    var lora = window.Ble && window.Ble.getLoraKey && window.Ble.getLoraKey();
    if ($('setupKeyState')) $('setupKeyState').textContent = have && lora ? _t('BLE- und LoRa-Schlüssel der gespeicherten Passphrase werden mitgesendet. Jedes Gerät bekommt dieselben Schlüssel.')
      : have ? _t('Nur der BLE-Schlüssel ist gespeichert. Unter Zugang die Passphrase noch einmal speichern, damit auch der LoRa-Schlüssel mitgesendet wird.')
      : _t('Keine Passphrase gespeichert: die Schlüssel auf dem Gerät bleiben unverändert. Unter Zugang eine Passphrase erzeugen oder eingeben und speichern, um sie zu setzen.');
  }

  function bindAuth() {
    var stored = window.Ble.getPassphrase();
    if (stored) $('passphrase').value = stored;  // plain text field: the user can read it back
    renderAuth();
    $('authSave').addEventListener('click', async function () {
      var v = $('passphrase').value;
      try {
        $('authSave').disabled = true;
        await window.Ble.setPassphrase(v);
        $('passphrase').value = window.Ble.getPassphrase() || v;
        renderAuth(); toast(_t('Passphrase gespeichert.'), 'ok');
        if (!ble.isConnected()) autoConnect(true);
      } catch (e) { toast(e.message, 'err'); }
      finally { $('authSave').disabled = false; }
    });
    $('authGen').addEventListener('click', function () { $('passphrase').value = window.BleCrypto.randomPassphrase(); $('passphrase').focus(); toast(_t('Passphrase erzeugt: notieren und speichern'), 'ok'); });
    $('authForget').addEventListener('click', function () { window.Ble.forgetKey(); $('passphrase').value = ''; ble.disconnect(); renderAuth(); });
  }

  // ---------- device setup (provisioning over BLE) ----------
  // Passphrase and LoRa key stay in the input fields (memory only) so a second device gets the same values.
  // The passwords of WLAN and MQTT are cleared after a success.
  var S = window.Setup, setupRunning = false, netRunning = false;
  function setupVal(id) { return $(id).value; }
  function setupForm() {
    return {
      code: setupVal('setupCode'), bleKey: window.Ble.getKey(), loraKey: window.Ble.getLoraKey(),
      wifi: [0, 1, 2].map(function (i) {
        return { ssid: setupVal('setupSsid' + i), user: i === 0 ? setupVal('setupUser0') : '', anonymousId: i === 0 ? setupVal('setupAnon0') : '', password: setupVal('setupWpass' + i) };
      }),
      mqtt: { broker: setupVal('setupBroker').trim(), port: setupVal('setupPort'), user: setupVal('setupMuser'), password: setupVal('setupMpass') }
    };
  }
  var SETUP_FIELD = { code: 'setupCode', ssid0: 'setupSsid0', ssid1: 'setupSsid1', ssid2: 'setupSsid2', user0: 'setupUser0', anon0: 'setupAnon0',
    pass0: 'setupWpass0', pass1: 'setupWpass1', pass2: 'setupWpass2', broker: 'setupBroker', port: 'setupPort', muser: 'setupMuser', mpass: 'setupMpass' };
  function setupStatus(t, kind) { var e = $('setupStatus'); e.textContent = t; e.dataset.kind = kind || ''; }
  function setupMarkField(field) {
    Object.keys(SETUP_FIELD).forEach(function (k) { $(SETUP_FIELD[k]).setAttribute('aria-invalid', k === field ? 'true' : 'false'); });
    if (field && SETUP_FIELD[field]) $(SETUP_FIELD[field]).focus();
  }
  function setupBusy(b) {
    setupRunning = b; $('setupRun').disabled = b || netRunning; $('setupClear').disabled = b || netRunning; updateNet();
  }
  // "WLAN und MQTT übernehmen": stays clickable while disconnected so the click can say why nothing happens.
  function updateNet() {
    if (!$('netApply')) return;
    $('netApply').disabled = setupRunning || netRunning || busy || !!(ble && ble.isBusy && ble.isBusy());
  }
  // WLAN for both roles (the sender uses it for firmware updates), MQTT only for the receiver. null: device unknown, show all.
  function setupRole(role) {
    $('setupMqtt').hidden = role === 1;
    $('setupNetHint').textContent = role === 1 ? _t('Der Sender nutzt das WLAN nur für Firmware-Updates. Leere Felder werden nicht gesendet und lassen den Wert auf dem Gerät unverändert.')
      : _t('Leere Felder werden nicht gesendet und lassen den Wert auf dem Gerät unverändert. MQTT gilt nur für den Receiver.');
  }
  function setupClearSecrets() { ['setupWpass0', 'setupWpass1', 'setupWpass2', 'setupMpass'].forEach(function (id) { $(id).value = ''; }); }

  async function setupFinish(res) {
    setupBusy(false);
    if (res.role === 0 || res.role === 1) setupRole(res.role);
    if (res.invalid) { setupMarkField(res.field); setupStatus(res.text, 'err'); return; }
    if (res.cancelled) { setupStatus('', ''); return; }
    setupMarkField(null);
    if (res.ok) {
      setupClearSecrets(); $('setupCode').value = '';  // the code is single-use
      setupStatus(res.text, 'ok'); toast(_t('Einrichtung abgeschlossen'), 'ok'); haptic(25);
      return;
    }
    setupStatus(res.text, 'err'); toast(res.text, 'err'); haptic([40, 60, 40]);
  }

  function bindSetup() {
    $('setupCode').addEventListener('input', function () { setupMarkField(null); setupRole(null); });  // a new code means a new device: show every field again
    async function go(clearAll) {
      if (setupRunning) return;
      var f = setupForm();
      var errs = clearAll ? S.codeErrors(f.code) : S.validate(f);
      if (errs.length) { setupMarkField(errs[0].field); setupStatus(errs[0].text, 'err'); return; }
      if (clearAll && !(await confirmSheet({ title: _t('Alles auf dem Gerät löschen?'), text: _t('Alle gespeicherten Schlüssel, WLAN- und MQTT-Daten werden vom Gerät gelöscht. Das Gerät startet neu und hat danach keine Schlüssel, kein WLAN und kein MQTT. Erreichbar ist es dann nur über eine neue Einrichtung (am Gerät im Menü „Einrichten“).'), ok: _t('Löschen') }))) return;
      setupMarkField(null); setupBusy(true); setupStatus(_t('Wähle das Gerät im Auswahlfenster …'), '');
      if (ble && ble.disconnect) ble.disconnect();  // always: stops a pending reconnect of the normal link, which must not compete
      var dev = window.Ble.create({});
      var res;
      try { res = clearAll ? await S.runClear(dev, f, function (t) { setupStatus(t, ''); }) : await S.runSetup(dev, f, function (t) { setupStatus(t, ''); }); }
      catch (e) { try { dev.disconnect(); } catch (x) { /* ignore */ } res = { ok: false, text: _t('Einrichtung fehlgeschlagen: {0}', e && e.message ? e.message : e) }; }
      setupFinish(res);
    }
    $('setupRun').addEventListener('click', function () { go(false); });
    $('setupClear').addEventListener('click', function () { go(true); });
    $('netApply').addEventListener('click', netApply);
    $('logToggle').addEventListener('click', logToggle);
    $('logFilter').addEventListener('input', logRender);
    $('logStatus').addEventListener('click', function () { logConsole('status'); });
    $('logCan').addEventListener('click', function () { logConsole('can'); });
    $('logWake').addEventListener('click', function () { logConsole('can wake'); });
    $('victronSend').addEventListener('click', function () { victronApply(false); });
    $('victronClear').addEventListener('click', function () { victronApply(true); });
  }

  // Log view (characteristic 0008 and op 0x37): receiver only. Subscribing keeps the receiver awake, so it is explicit.
  var logOn = false, logLines = [], logPartial = '';
  var LOG_MAX = 500;
  function logRender() {
    var f = ($('logFilter').value || '').trim().toLowerCase();
    var out = logLines.filter(function (l) { return !f || l.toLowerCase().indexOf('[' + f) === 0 || l.toLowerCase().indexOf(f) >= 0; });
    var el = $('logOut'), stick = el.scrollTop + el.clientHeight >= el.scrollHeight - 20;
    el.textContent = out.join('\n');
    if (stick) el.scrollTop = el.scrollHeight;
  }
  function logPush(txt) {
    var parts = (logPartial + txt).split('\n');
    logPartial = parts.pop();
    for (var i = 0; i < parts.length; i++) logLines.push(parts[i]);
    if (logLines.length > LOG_MAX) logLines.splice(0, logLines.length - LOG_MAX);
    logRender();
  }
  function updateLog() {
    if (!$('logCard')) return;
    var show = !demo && connected && !!lastInfo && lastInfo.role === 0 && !!ble && ble.hasLog && ble.hasLog();
    $('logCard').hidden = !show;
    if (!show) { logOn = false; $('logToggle').textContent = _t('Log starten'); return; }
    $('logToggle').textContent = logOn ? _t('Log stoppen') : _t('Log starten');
    ['logStatus', 'logCan', 'logWake'].forEach(function (id) { $(id).disabled = !logOn; });
  }
  async function logToggle() {
    if (!ble || !ble.hasLog()) return;
    if (logOn) { await ble.logStop(); logOn = false; }
    else { ble.cb.onLog = logPush; try { logOn = await ble.logStart(); } catch (e) { logOn = false; toast(_t('Senden fehlgeschlagen: {0}', e && e.message ? e.message : e), 'err'); } }
    updateLog();
  }
  async function logConsole(cmd) {
    if (!logOn) return;
    var r = await ble.console(cmd);
    if (!r.ok) toast(r.text, 'err');
  }

  // Victron SmartSolar key (op 0x36): receiver only, normal connection. The key is never stored in the browser.
  var victronRunning = false;
  function victronStatus(t, kind) { var e = $('victronStatus'); e.textContent = t; e.dataset.kind = kind || ''; }
  function updateVictron() {
    if (!$('victronCard')) return;
    var show = !demo && connected && !!lastInfo && lastInfo.role === 0;
    $('victronCard').hidden = !show;
    if (!show) return;
    var off = victronRunning || busy || setupRunning || netRunning;
    $('victronSend').disabled = off; $('victronClear').disabled = off;
  }
  async function victronApply(clear) {
    if (victronRunning || setupRunning || netRunning || busy || (ble && ble.isBusy && ble.isBusy())) return;
    if (!ble || !ble.isConnected()) { victronStatus(_t('Erst verbinden, dann senden.'), 'err'); return; }
    var text = clear ? '' : $('victronKey').value;
    if (!clear && !String(text).trim()) { victronStatus(_t('Victron-Key fehlt. Zum Löschen „Victron-Key löschen“ wählen.'), 'err'); return; }  // empty must not clear by accident
    victronRunning = true; updateVictron();
    var res;
    try { res = await S.runVictronKey(ble, text, function (t) { victronStatus(t, ''); }); }
    catch (e) { res = { ok: false, text: _t('Senden fehlgeschlagen: {0}', e && e.message ? e.message : e) }; }
    victronRunning = false; updateVictron();
    if (res.ok) { $('victronKey').value = ''; victronStatus(res.text, 'ok'); toast(res.text, 'ok'); haptic(25); return; }
    victronStatus(res.text, 'err');
    if (!res.invalid) { toast(res.text, 'err'); haptic([40, 60, 40]); }
  }

  // WLAN and MQTT over the normal connection (ops 0x34, 0x35): no code, keys unchanged. The device restarts
  // after the COMMIT and the app reconnects by itself (no user disconnect here).
  async function netApply() {
    if (setupRunning || netRunning || busy || (ble && ble.isBusy && ble.isBusy())) return;
    if (!ble || !ble.isConnected()) { setupMarkField(null); setupStatus(_t('Erst verbinden, dann übernehmen.'), 'err'); return; }
    var f = setupForm();
    var errs = S.validateNet(f);
    if (errs.length) { setupMarkField(errs[0].field); setupStatus(errs[0].text, 'err'); return; }
    if (!(await confirmSheet({ title: _t('WLAN und MQTT übernehmen?'), text: _t('Das Gerät speichert die Werte und startet neu. Die Schlüssel bleiben unverändert.'), ok: _t('Übernehmen') }))) return;
    if (!ble.isConnected()) { setupStatus(_t('Erst verbinden, dann übernehmen.'), 'err'); return; }
    var role = lastInfo ? lastInfo.role : roleOfDevice;
    setupMarkField(null); netRunning = true; setupBusy(false);
    var res;
    try { res = await S.runNetChange(ble, f, role, function (t) { setupStatus(t, ''); }); }
    catch (e) { res = { ok: false, text: _t('Übernehmen fehlgeschlagen: {0}', e && e.message ? e.message : e) }; }
    netRunning = false; setupBusy(false);
    if (res.role === 0 || res.role === 1) setupRole(res.role);
    if (res.invalid) { setupMarkField(res.field); setupStatus(res.text, 'err'); return; }
    if (res.ok) { setupClearSecrets(); setupStatus(res.text, 'ok'); toast(res.text, 'ok'); haptic(25); return; }
    setupStatus(res.text, 'err'); toast(res.text, 'err'); haptic([40, 60, 40]);
  }

  function bind() {
    bindTx();
    if (!demo) { bindAuth(); bindSetup(); $('fwRun').addEventListener('click', runUpdate); } else { $('authCard').hidden = true; $('setupCard').hidden = true; }
    $('fwCard').hidden = true;
    $('btnRetry').addEventListener('click', function () { retryable = false; autoConnect(true); });

    $('btnConnect').addEventListener('click', function () {
      ble.connect().catch(function (e) { var m = _t('Verbindung fehlgeschlagen: {0}', (e && e.name ? e.name + ' – ' : '') + (e && e.message ? e.message : e)); setCmdLine(m, 'err'); toast(m, 'err'); setConn(_t('Getrennt'), 'off'); openPairHelp(); });
    });
    $('btnDisconnect').addEventListener('click', function () { ble.disconnect(); });
    $('btnHeat').addEventListener('click', function () { run(P.OP.HEAT, null, _t('Heizen')); });
    $('btnStop').addEventListener('click', async function () {
      var running = lastStatus && (lastStatus.phase === 2 || lastStatus.phase === 3 || lastStatus.phase === 4);
      if (running && !(await confirmSheet({ title: _t('Heizung ausschalten?'), text: _t('Das Heizgerät läuft gerade ({0}). Es wird abgeschaltet und läuft kurz nach.', P.PHASE_TEXT[lastStatus.phase]), ok: _t('Ausschalten') }))) return;
      run(P.OP.STOP, null, _t('Aus'));
    });
    $('btnQuery').addEventListener('click', function () { run(P.OP.QUERY, null, _t('Abfragen')); });
    $('btnClimOff').addEventListener('click', function () { run(P.OP.CLIMATE_OFF, null, _t('Klima aus')); });
    $('btnClimOn').addEventListener('click', function () { run(P.OP.CLIMATE_SET, { targetC: target, durationMin: duration }, _t('Klima starten')); });
    $('btnShare').addEventListener('click', function () {
      if (!lastStatus || !navigator.share) return;
      navigator.share({ title: _t('Standheizung'), text: U.shareText(lastStatus, { phaseText: P.PHASE_TEXT, hour12: !settings.clock24, now: lastStatusAt }) }).catch(function () { /* cancelled */ });
    });
    $('btnCsv').addEventListener('click', downloadCsv);
    $('btnTripCsv').addEventListener('click', downloadTripCsv);
    $('btnTripShare').addEventListener('click', shareTrips);
    $('btnClearHist').addEventListener('click', clearHistory);
    Array.prototype.forEach.call(document.querySelectorAll('#tabbar a'), function (a) { a.addEventListener('click', function () { haptic(8); }); });
  }

  // Reconnect without the chooser (only once the device was paired through the chooser).
  function openPairHelp() { var d = $('pairHelp'); if (d) d.open = true; }
  var AUTO_TEXT = { unsupported: _t('Automatisches Verbinden wird hier nicht unterstützt. Bitte „Verbinden“ wählen.'), none: _t('Noch kein Gerät gekoppelt. Bitte einmal „Verbinden“ wählen.') };
  function autoConnect(manual) {
    if (demo || !ble.autoConnect) return;
    var p = manual ? ble.resume() : ble.autoConnect();
    p.then(function (r) {
      if (AUTO_TEXT[r] && !connected) { $('devInfo').textContent = AUTO_TEXT[r]; setConn(_t('Getrennt'), 'off'); }
    }).catch(function (e) { setConn(_t('Getrennt'), 'off'); setCmdLine(_t('Verbindung fehlgeschlagen: {0}', e && e.message ? e.message : e), 'err'); });
  }

  function init() {
    I.apply(document); applyTheme(); buildClimate(); buildChartUi(); bind(); bindSettings();
    if (!demo && !window.Ble.supported()) { $('unsupported').hidden = false; $('btnConnect').disabled = true; }
    ble = demo ? window.Demo.create(callbacks) : window.Ble.create(callbacks);
    showView(location.hash.slice(1), true);
    setConn(_t('Getrennt'), 'off');
    if (demo) {
      hist.addMany(ble.backfill()); hist.compact(Date.now());
      $('devName').textContent = _t('Demo-Modus'); ble.connect(); renderCharts(true); updateSparks();
    } else {
      db.load().then(function (rows) { storageOk = rows !== null; if (rows) hist.load(rows); renderCharts(true); updateSparks(); });
      autoConnect(false);
      if ('serviceWorker' in navigator) navigator.serviceWorker.register('sw.js').catch(function () { /* offline cache is optional */ });
    }
    var n = 0;
    setInterval(function () {
      updateAge(); n++;
      if (n % 5 === 0) { renderCharts(false); updateSparks(); }
      if (n % 30 === 0) persist();
    }, 1000);
    applyWake();
    var lastW = 0;
    function onResize() { var w = $('chTemp').getBoundingClientRect().width; if (w && Math.abs(w - lastW) > 2) { lastW = w; renderCharts(false); updateSparks(); } }
    if (window.ResizeObserver) new ResizeObserver(onResize).observe(document.body); else window.addEventListener('resize', onResize);
  }
  init();
}());
