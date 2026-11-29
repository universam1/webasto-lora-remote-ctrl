(function () {
  'use strict';
  var P = window.Parser, U = window.Util, H = window.Hist, C = window.Charts;
  var $ = function (id) { return document.getElementById(id); };
  var reduce = window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : { matches: false };
  var MIN = 60000;

  function store(k, v) { try { if (v === undefined) return localStorage.getItem(k); localStorage.setItem(k, v); } catch (e) { /* no storage */ } return null; }
  var demo = /[?&]demo=1\b/.test(location.search) || store('demo') === '1';

  var ble = null, connected = false, busy = false, lastStatus = null, lastStatusAt = 0, roleOfDevice = null;
  var hist = H.create(), recorder = H.createRecorder(), db = demo ? null : H.openStore('standheizung'), storageOk = null;
  var settings = {
    theme: (/[?&]theme=(light|dark)\b/.exec(location.search) || [0, store('theme')])[1] || 'auto', fuelUnit: store('fuelUnit') || 'ml', clock24: store('clock24') !== '0', wake: store('wake') === '1'
  };
  var rangeMin = +store('range') || 120, hidden = {}, dirty = false;
  var target = +store('target') || 20, duration = +store('duration') || 120;

  function haptic(p) { try { if (navigator.vibrate) navigator.vibrate(p); } catch (e) { /* unsupported */ } }
  function nf(n) { return n.toLocaleString('de-DE'); }
  function clockFmt(t) { return U.clock(t, !settings.clock24); }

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
  var PHASE_KIND = ['unknown', 'off', 'heating', 'runon', 'vent', 'error'];
  var fmtC = function (v) { return U.fmtNum(v, 1) + ' °C'; };

  function renderStatus(s) {
    lastStatus = s; lastStatusAt = Date.now();
    $('stateTile').classList.remove('loading'); $('values').classList.remove('loading'); $('conn').classList.remove('loading');
    var kind = PHASE_KIND[s.phase] || 'unknown';
    var hasErr = s.errorCode !== 0 || s.phase === 5;
    $('stateTile').dataset.kind = hasErr ? 'error' : kind;
    $('stateText').textContent = P.PHASE_TEXT[s.phase] || 'Unbekannt';
    var sub = [];
    if (hasErr) sub.push(P.errorText(s.errorCode));
    if (s.assumed) sub.push('angenommen');
    if (s.stale) sub.push('veraltet');
    if (!s.busAwake && !hasErr) sub.push('Bus schläft');
    if (!sub.length && s.climateActive) sub.push('Klima aktiv');
    $('stateSub').textContent = sub.join(' · ');
    if (!txDragging && s.txDbm !== txSeen) txPending = null; // device reported a new value: slider follows it
    txSeen = s.txDbm;
    renderInfoLine(); updateTx();

    setNum($('vInterior'), s.interior, fmtC);
    setNum($('vOutside'), s.outside, fmtC);
    setNum($('vCoolant'), s.coolant, fmtC);
    setNum($('vPower'), s.powerW / 1000, function (v) { return U.fmtNum(v, 1) + ' kW'; });
    setNum($('vVoltage'), s.voltage, function (v) { return U.fmtNum(v, 1) + ' V'; });
    if (settings.fuelUnit === 'lph') {
      $('fuelLbl').textContent = 'Verbrauchsrate';
      setNum($('vFuel'), s.fuelRateLph, function (v) { return U.fmtNum(v, 2) + ' l/h'; });
      $('vFuelSub').textContent = 'Lauf: ' + nf(s.fuelUsedMl) + ' ml';
    } else {
      $('fuelLbl').textContent = 'Verbrauch (Lauf)';
      setNum($('vFuel'), s.fuelUsedMl, function (v) { return nf(Math.round(v)) + ' ml'; });
      $('vFuelSub').textContent = U.fmtNum(s.fuelRateLph, 2) + ' l/h';
    }
    $('vOdo').textContent = s.odometer === null ? '–' : nf(s.odometer) + ' km';

    var eb = $('errBox');
    if (hasErr) {
      var info = U.errorInfo(s.errorCode);
      $('errTitle').textContent = info.title; $('errHelp').textContent = info.help;
      var ex = []; if (s.errorStored) ex.push('Fehler ist gespeichert'); if (s.kl30Lost) ex.push('Klemme 30 verloren');
      $('errExtra').textContent = ex.join(', ');
    }
    eb.hidden = !hasErr;

    $('climState').textContent = P.CLIMATE_TEXT[s.climateStatus] || 'Unbekannt';
    var rem = s.climateActive && s.remainingMin > 0;
    $('climRemain').textContent = rem ? 'Rest ' + P.formatDuration(s.remainingMin) : '';
    var dur = s.durationMin || 0;
    $('ringFg').style.strokeDashoffset = rem && dur > 0 ? 100 - Math.max(0, Math.min(100, 100 * s.remainingMin / dur)) : 100;
    $('ringVal').textContent = rem ? U.hm(s.remainingMin) + ' h' : '–';
    $('ringLbl').textContent = rem ? 'Restzeit' : 'Klima aus';
    $('remainRing').setAttribute('role', 'img');
    $('remainRing').setAttribute('aria-label', rem ? 'Klima Restzeit ' + P.formatDuration(s.remainingMin) : 'Klima aus');

    var la = $('linkAge');
    if (roleOfDevice === 1) {
      la.hidden = false;
      la.textContent = 'LoRa-Status: ' + (s.linkAgeSaturated ? 'älter als 255 s' : 'vor ' + s.linkAgeS + ' s') + ' · RSSI ' + s.rssi + ' dBm · SNR ' + s.snr + ' dB';
    } else la.hidden = true;
    $('btnShare').hidden = !navigator.share;

    var smp = recorder.offer(s, lastStatusAt);
    if (smp && hist.add(smp)) dirty = true;
    updateAge();
  }

  function updateAge() {
    var age = lastStatusAt ? Date.now() - lastStatusAt : null;
    $('ageText').textContent = lastStatusAt ? 'Aktualisiert ' + U.agoText(age) : 'Noch keine Daten';
    var stale = connected && lastStatusAt && U.isStale(age);
    $('staleBanner').hidden = !stale;
    if (stale) $('staleText').textContent = 'Daten veraltet, letzte Aktualisierung ' + U.agoText(age) + '.';
  }

  var connKind = 'off', devLabel = '', searching = false, retryable = false;
  function setConn(text, kind) {
    connKind = kind || 'off';
    $('connState').textContent = text + (connKind === 'ok' && devLabel ? ' · ' + devLabel : '');
    $('connChip').dataset.kind = connKind;
    connected = !!(ble && ble.isConnected());
    if (!connected || connKind !== 'ok') recorder.markGap();
    $('btnConnect').hidden = connKind === 'ok' || connKind === 'busy';
    $('btnDisconnect').hidden = !(connKind === 'ok' || connKind === 'busy');
    $('btnRetry').hidden = !(retryable && connKind === 'off');
    $('btnDisconnect').textContent = searching ? 'Abbrechen' : 'Trennen';
    var load = connKind === 'busy' && !lastStatus;
    $('stateTile').classList.toggle('loading', load); $('values').classList.toggle('loading', load); $('conn').classList.toggle('loading', load);
    updateButtons(); updateAge();
  }

  var lastInfo = null, txPending = null, txDragging = false, txSeen = null;
  function renderInfoLine() {
    if (!lastInfo) return;
    var d = lastStatus ? lastStatus.txDbm : null;
    $('devInfo').textContent = lastInfo.roleText + ' · ' + lastInfo.transportText + ' · FW ' + (lastInfo.fw || '?') + (d ? ' · TX ' + d + ' dBm' : '');
  }

  // Slider follows the device unless the user is dragging or has a pending value of their own.
  function updateTx() {
    var cur = lastStatus ? lastStatus.txDbm : null;
    var st = P.txControlState(cur, txPending, connected, busy);
    var sl = $('txSlider');
    sl.disabled = st.disabled; sl.value = st.value;
    $('txVal').textContent = st.value + ' dBm · ' + P.txMilliwattText(st.value) + ' mW';
    $('txOver').hidden = !st.aboveLegal;
    $('txSet').disabled = !st.canSet;
    var sl = $('txSlider');
    sl.addEventListener('input', function () { txPending = +sl.value; updateTx(); });
    ['pointerdown', 'touchstart'].forEach(function (n) { sl.addEventListener(n, function () { txDragging = true; }); });
    ['pointerup', 'pointercancel', 'touchend', 'change', 'blur'].forEach(function (n) { sl.addEventListener(n, function () { txDragging = false; }); });
    $('txSet').addEventListener('click', function () { setTxPower(+sl.value); });
    Array.prototype.forEach.call($('txChips').querySelectorAll('button'), function (b) {
      b.addEventListener('click', function () { setTxPower(+b.dataset.dbm); });
    });
    $('btnQuery').addEventListener('click', function () { run(P.OP.QUERY, null, 'Abfragen'); });
    $('btnClimOff').addEventListener('click', function () { run(P.OP.CLIMATE_OFF, null, 'Klima aus'); });
    $('btnClimOn').addEventListener('click', function () { run(P.OP.CLIMATE_SET, { targetC: target, durationMin: duration }, 'Klima starten'); });
    $('btnShare').addEventListener('click', function () {
      if (!lastStatus || !navigator.share) return;
      navigator.share({ title: 'Standheizung', text: U.shareText(lastStatus, { phaseText: P.PHASE_TEXT, hour12: !settings.clock24, now: lastStatusAt }) }).catch(function () { /* cancelled */ });
    });
    $('btnCsv').addEventListener('click', downloadCsv);
    $('btnClearHist').addEventListener('click', clearHistory);
    Array.prototype.forEach.call(document.querySelectorAll('#tabbar a'), function (a) { a.addEventListener('click', function () { haptic(8); }); });
  }

  // Reconnect without the chooser (only once the device was paired through the chooser).
  var AUTO_TEXT = { unsupported: 'Automatisches Verbinden wird hier nicht unterstützt. Bitte „Verbinden“ wählen.', none: 'Noch kein Gerät gekoppelt. Bitte einmal „Verbinden“ wählen.' };
  function autoConnect(manual) {
    if (demo || !ble.autoConnect) return;
    var p = manual ? ble.resume() : ble.autoConnect();
    p.then(function (r) {
      if (AUTO_TEXT[r] && !connected) { $('devInfo').textContent = AUTO_TEXT[r]; setConn('Getrennt', 'off'); }
    }).catch(function (e) { setConn('Getrennt', 'off'); setCmdLine('Verbindung fehlgeschlagen: ' + (e && e.message ? e.message : e), 'err'); });
  }

  function init() {
    applyTheme(); buildClimate(); buildChartUi(); bind(); bindSettings();
    if (!demo && !window.Ble.supported()) { $('unsupported').hidden = false; $('btnConnect').disabled = true; }
    ble = demo ? window.Demo.create(callbacks) : window.Ble.create(callbacks);
    showView(location.hash.slice(1), true);
    setConn('Getrennt', 'off');
    if (demo) {
      hist.addMany(ble.backfill()); hist.compact(Date.now());
      $('devName').textContent = 'Demo-Modus'; ble.connect(); renderCharts(true); updateSparks();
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
