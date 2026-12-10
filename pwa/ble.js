// Web Bluetooth wrapper: connection, reconnect with back-off, commands one at a time.
(function (root) {
  'use strict';
  var P = root.Parser;
  var BC = root.BleCrypto;
  var _t = root.I18n.t;
  var BASE = '-4b1d-4c5e-9a3f-2f6d0c1b8a10';
  var UUID = {
    service: '7e5a0001' + BASE, info: '7e5a0002' + BASE, status: '7e5a0003' + BASE,
    command: '7e5a0004' + BASE, result: '7e5a0005' + BASE, history: '7e5a0006' + BASE,
    auth: '7e5a0007' + BASE, log: '7e5a0008' + BASE
  };
  var AUTH_TIMEOUT_MS = 4000;
  var KEY_STORE = 'bleKeyV2';
  var LORA_STORE = 'loraKeyV1';
  var PASS_STORE = 'passphraseV1';
  var BACKOFF_S = [1, 2, 4, 8, 15];
  var CMD_TIMEOUT_MS = 25000;
  var UPDATE_TIMEOUT_MS = 300000; // the device joins a WLAN, downloads and installs: up to 5 minutes
  var HIST_IDLE_MS = 6000; // after the result: the end marker must arrive within this time

  function supported() { return !!(root.navigator && root.navigator.bluetooth); }

  // Callbacks: onSearch('searching'|'timeout'|'idle'), onState(text, kind), onInfo(info), onStatus(status), onError(msg), onBusy(bool), onResult(res, text), onHistory(download)
  function Ble(cb) {
    this.cb = cb || {};
    this.device = null; this.chr = null; this.info = null;
    this.userDisconnect = false; this.attempt = 0; this.timer = null;
    this._watch = null; this._opening = false; this.needsResume = false;
    this.cmdId = 0; this.pending = null;
    var self = this;
    this.sess = null;
    // Sealed frames are opened in arrival order: each handler waits for the previous one.
    this._rx = Promise.resolve();
    function sealed(chr, fn) {
      return function (ev) {
        var v = ev.target.value, s = self.sess;
        self._rx = self._rx.then(function () { return s ? s.open(chr, v) : null; })
          .then(function (dv) { if (dv && s === self.sess) fn(dv); })
          .catch(function () { /* dropped */ });
      };
    }
    this._onStatus = sealed(BC.C.CHR.status, function (dv) { self._handleStatus(dv); });
    this._onResult = sealed(BC.C.CHR.result, function (dv) { self._handleResult(dv); });
    this._onHist = sealed(BC.C.CHR.history, function (dv) { self._handleHistory(dv); });
    this._onAuth = function (ev) { if (self._authWait) self._authWait(ev.target.value); };
    this._onLog = sealed(BC.C.CHR.log, function (dv) {
      var txt = new TextDecoder('utf-8').decode(new Uint8Array(dv.buffer, dv.byteOffset, dv.byteLength));
      if (self.cb.onLog) self.cb.onLog(txt);
    });
    this._hist = null;
    this._onDisc = function () { self._handleDisconnect(); };
  }

  Ble.prototype._state = function (t, kind) { if (this.cb.onState) this.cb.onState(t, kind || ''); };

  Ble.prototype._handleStatus = function (dv) {
    try { var s = P.parseStatus(dv); if (this.cb.onStatus) this.cb.onStatus(s); }
    catch (e) { if (this.cb.onError) this.cb.onError(e.message); }
  };

  Ble.prototype._handleResult = function (dv) {
    var r;
    try { r = P.parseResult(dv); } catch (e) { return; }
    var p = this.pending;
    if (!p || r.cmdId !== p.id) return;
    var text = p.format ? p.format(r) : r.stageText + (r.stage >= 3 ? ': ' + r.resultText : '');
    if (this.cb.onResult && !p.quiet) this.cb.onResult(r, text);
    if (r.final) this._finish(r.stage === P.STAGE.DONE, text, r);
  };

  Ble.prototype._finish = function (ok, text, r) {
    var p = this.pending; if (!p) return;
    clearTimeout(p.timer); this.pending = null;
    if (this.cb.onBusy && !p.quiet) this.cb.onBusy(false);
    p.resolve({ ok: ok, text: text, result: r || null });
  };

  var WATCH_TIMEOUT_MS = 8000;  // then one direct connect (some platforms deliver no advertisements)
  var MAX_ATTEMPTS = 8; // automatic retries after a failed connect, then wait for a visibility change or the button
  var ROLE_NAME = ['receiver', 'sender'];

  function save(k, v) { try { root.localStorage.setItem(k, v); } catch (e) { /* no storage */ } }
  function load(k) { try { return root.localStorage.getItem(k); } catch (e) { return null; } }
  function loadKey() { var h = load(KEY_STORE); return h && h.length === 64 ? BC.unhex(h) : null; }

  // Derives the BLE key K and the LoRa key from the passphrase and stores both keys (hex) and the passphrase on
  // this phone. The stored K already gives full control of the devices, so keeping the passphrase next to it adds
  // no new risk; it lets the user read it back and set up a second phone.
  async function setPassphrase(p) {
    p = String(p === undefined || p === null ? '' : p).trim(); // a keyboard blank at the edge would give other keys
    if (!p || p.length < BC.C.MIN_PASSPHRASE) throw new Error(_t('Mindestens {0} Zeichen', BC.C.MIN_PASSPHRASE));
    var k = await BC.deriveKey(p), l = await BC.deriveLoraKey(p);
    save(KEY_STORE, BC.hex(k));
    save(LORA_STORE, BC.hex(l));
    save(PASS_STORE, p);
  }
  // Stores an already derived K (after a setup that wrote the same K into the device).
  function storeKey(k) { save(KEY_STORE, BC.hex(k)); }
  function hasKey() { return !!loadKey(); }
  function getKey() { return loadKey(); }
  function getPassphrase() { var p = load(PASS_STORE); return p ? p : null; }
  function getLoraKey() { var h = load(LORA_STORE); return h && h.length === 32 ? BC.unhex(h) : null; }
  function forgetKey() { try { root.localStorage.removeItem(KEY_STORE); root.localStorage.removeItem(LORA_STORE); root.localStorage.removeItem(PASS_STORE); } catch (e) { /* no storage */ } }
  function visible() { return !root.document || root.document.visibilityState !== 'hidden'; }
  function canList() { return supported() && typeof root.navigator.bluetooth.getDevices === 'function'; }

  Ble.prototype._search = function (kind) { if (this.cb.onSearch) this.cb.onSearch(kind); };

  Ble.prototype._attach = function (dev) {
    if (this.device && this.device !== dev) this.device.removeEventListener('gattserverdisconnected', this._onDisc);
    this.device = dev;
    dev.removeEventListener('gattserverdisconnected', this._onDisc);
    dev.addEventListener('gattserverdisconnected', this._onDisc);
  };

  // First pairing or switching the unit. Must be called from a user gesture. The chooser lists every unit with
  // the service; the names (Webasto-RX-XXXX / Webasto-TX-XXXX) tell receiver and sender apart.
  Ble.prototype.connect = async function () {
    if (!supported()) throw new Error(_t('Web Bluetooth nicht verfügbar'));
    this.cancelSearch(); this.userDisconnect = false; this.attempt = 0; clearTimeout(this.timer);
    this._state(_t('Suche Gerät …'), 'busy');
    var dev;
    try {
      dev = await root.navigator.bluetooth.requestDevice({
        filters: [{ services: [UUID.service] }],
        optionalServices: [UUID.service]
      });
    } catch (e) {
      this._state(_t('Getrennt'), 'off');
      if (e && e.name === 'NotFoundError') return false; // user cancelled
      throw e;
    }
    this._attach(dev);
    return this._open();
  };

  // Reconnect without the chooser. Resolves with 'connected' | 'failed' | 'unsupported' | 'none' | 'timeout' | 'busy' | 'cancel'.
  Ble.prototype.autoConnect = async function () {
    if (!canList()) return 'unsupported';
    if (this.isConnected() || this._watch || this._opening) return 'busy';
    if (!visible()) { this.needsResume = true; return 'timeout'; }
    var list;
    try { list = await root.navigator.bluetooth.getDevices(); } catch (e) { return 'unsupported'; }
    var dev = root.Util.pickDevice(list, { id: load('bleDeviceId'), name: load('bleDeviceName') });
    if (!dev) return 'none';
    this.userDisconnect = false; this.attempt = 0; clearTimeout(this.timer);
    return this._watchAndOpen(dev);
  };

  // Continue after the page became visible again (or from the retry button).
  Ble.prototype.resume = function () {
    if (this.userDisconnect || this.isConnected() || this._watch || this._opening || !visible()) return Promise.resolve('busy');
    this.needsResume = false; clearTimeout(this.timer);
    if (this.device) return this._watchAndOpen(this.device);
    return this.autoConnect();
  };

  // Waits for one advertisement of dev (so it is known to be in range), then connects. Never loops.
  Ble.prototype._watchAndOpen = async function (dev) {
    var self = this;
    this._attach(dev);
    if (typeof dev.watchAdvertisements !== 'function') return (await this._open()) ? 'connected' : 'failed';
    var ac = new root.AbortController(), done = false, result = 'timeout', t, onAdv;
    var finished = new Promise(function (resolve) {
      function end(r) {
        if (done) return; done = true; result = r; clearTimeout(t);
        dev.removeEventListener('advertisementreceived', onAdv);
        try { ac.abort(); } catch (e) { /* ignore */ }
        resolve();
      }
      onAdv = function () { end('found'); };
      dev.addEventListener('advertisementreceived', onAdv);
      ac.signal.addEventListener('abort', function () { end('cancel'); });
      t = setTimeout(function () { end('timeout'); }, WATCH_TIMEOUT_MS);
      self._watch = { cancel: function () { end('cancel'); } };
    });
    this._search('searching'); this._state(_t('Suche Gerät …'), 'busy');
    try { await dev.watchAdvertisements({ signal: ac.signal }); }
    catch (e) { // not allowed or not supported: plain connect instead
      if (!done) { this._watch = null; done = true; clearTimeout(t); dev.removeEventListener('advertisementreceived', onAdv); this._search('idle'); return (await this._open()) ? 'connected' : 'failed'; }
    }
    await finished;
    this._watch = null; this._search('idle');
    if (result === 'found') return (await this._open()) ? 'connected' : 'failed';
    if (result === 'cancel') { this._state(_t('Getrennt'), 'off'); return 'cancel'; }
    // No advertisement seen. On Linux/BlueZ (and macOS) Chrome often delivers none for an already
    // bonded device, although a direct connect works at once (measured 2026-11-27, Chrome 158).
    // Try one direct connect before reporting "not in range".
    if (await this._open(true)) return 'connected';
    this.needsResume = true;
    this._search('timeout'); this._state(_t('Gerät nicht in Reichweite'), 'off');
    return 'timeout';
  };

  Ble.prototype.cancelSearch = function () { if (this._watch) this._watch.cancel(); };

  // quiet: a failed attempt neither reports an error nor schedules a reconnect (used for the
  // direct-connect fallback after an advertisement watch that saw nothing).
  Ble.prototype._open = async function (quiet) {
    if (this._opening) return false;
    this._opening = true;
    try { return await this._openInner(!!quiet); } finally { this._opening = false; }
  };

  Ble.prototype._openInner = async function (quiet) {
    var self = this;
    this._state(_t('Verbinde …'), 'busy');
    try {
      var server = await this.device.gatt.connect();
      var svc = await server.getPrimaryService(UUID.service);
      var c = {
        info: await svc.getCharacteristic(UUID.info), status: await svc.getCharacteristic(UUID.status),
        command: await svc.getCharacteristic(UUID.command), result: await svc.getCharacteristic(UUID.result)
      };
      try { c.history = await svc.getCharacteristic(UUID.history); } catch (x) { c.history = null; } // sender: none
      try { c.log = await svc.getCharacteristic(UUID.log); } catch (x) { c.log = null; } // firmware before 2.15
      var ver = new DataView((await c.info.readValue()).buffer);
      if (ver.byteLength < 1 || ver.getUint8(0) !== 2) { var ie = new Error(_t('Firmware inkompatibel (BLE-Profil v2 nötig)')); ie.code = 'INCOMPATIBLE'; throw ie; }
      try { c.auth = await svc.getCharacteristic(UUID.auth); } catch (x) { var ae = new Error(_t('Firmware inkompatibel')); ae.code = 'INCOMPATIBLE'; throw ae; }
      var info = await this._authenticate(c.auth);
      this.chr = c; this.info = info;
      save('bleDeviceId', this.device.id || ''); save('bleDeviceName', this.device.name || ''); save('bleDeviceRole', ROLE_NAME[info.role] || '');
      if (this.cb.onInfo) this.cb.onInfo(this.info, this.device.name || '');
      c.status.removeEventListener('characteristicvaluechanged', this._onStatus);
      c.result.removeEventListener('characteristicvaluechanged', this._onResult);
      c.status.addEventListener('characteristicvaluechanged', this._onStatus);
      c.result.addEventListener('characteristicvaluechanged', this._onResult);
      if (c.history) {
        c.history.removeEventListener('characteristicvaluechanged', this._onHist);
        c.history.addEventListener('characteristicvaluechanged', this._onHist);
        await c.history.startNotifications();
      }
      await c.result.startNotifications();
      await c.status.startNotifications(); // the unit then sends the current status once
      this.attempt = 0; this.needsResume = false;
      this._state(_t('Verbunden'), 'ok');
      return true;
    } catch (e) {
      if (e && e.code === 'AUTH') {
        this.userDisconnect = true; // a wrong passphrase does not get better by retrying
        this.chr = null; this.sess = null;
        if (this.cb.onError) this.cb.onError(e.message);
        if (this.cb.onAuthFailed) this.cb.onAuthFailed(e.message);
        this._state(_t('Passphrase falsch'), 'err');
        try { if (this.device.gatt.connected) this.device.gatt.disconnect(); } catch (x) { /* ignore */ }
        return false;
      }
      if (e && e.code === 'INCOMPATIBLE') {
        this.userDisconnect = true; // do not retry against incompatible firmware
        this.chr = null;
        if (this.cb.onError) this.cb.onError(e.message);
        this._state(_t('Firmware inkompatibel'), 'err');
        try { if (this.device.gatt.connected) this.device.gatt.disconnect(); } catch (x) { /* ignore */ }
        return false;
      }
      if (quiet) { this.chr = null; return false; }
      if (this.cb.onError) this.cb.onError(_t('Verbindung fehlgeschlagen: {0}', e && e.message ? e.message : e));
      this._schedule();
      return false;
    }
  };

  // Handshake on the Auth characteristic (docs/ble-pwa.md). Resolves with the parsed info.
  Ble.prototype._authenticate = async function (auth, keyOverride) {
    var self = this;
    var key = keyOverride || loadKey();
    if (!key) { var ne = new Error(_t('Passphrase fehlt')); ne.code = 'AUTH'; throw ne; }
    var s = new BC.Session(key);
    function next() {
      return new Promise(function (resolve, reject) {
        var t = setTimeout(function () { self._authWait = null; reject(new Error(_t('Anmeldung: Zeitüberschreitung'))); }, AUTH_TIMEOUT_MS);
        self._authWait = function (v) { clearTimeout(t); self._authWait = null; resolve(new Uint8Array(v.buffer, v.byteOffset, v.byteLength)); };
      });
    }
    auth.removeEventListener('characteristicvaluechanged', this._onAuth);
    auth.addEventListener('characteristicvaluechanged', this._onAuth);
    await auth.startNotifications();
    var w = next(); await auth.writeValueWithResponse(s.hello());
    var proof = await s.proof(await w);
    if (!proof) { var pe = new Error(_t('Passphrase falsch oder fremdes Gerät')); pe.code = 'AUTH'; throw pe; }
    w = next(); await auth.writeValueWithResponse(proof);
    var ok = await w;
    if (ok[0] !== BC.C.OK) { var fe = new Error(_t('Passphrase falsch')); fe.code = 'AUTH'; throw fe; }
    var dv = await s.open(BC.C.CHR.info, ok.slice(1));
    if (!dv) { var be = new Error(_t('Anmeldung fehlgeschlagen')); be.code = 'AUTH'; throw be; }
    this.sess = s; this._rx = Promise.resolve();
    return P.parseInfo(dv);
  };

  Ble.prototype._handleDisconnect = function () {
    if (this.pending) this._finish(false, _t('Verbindung getrennt'), null);
    this.chr = null; this.sess = null;
    if (this.userDisconnect) { this._state(_t('Getrennt'), 'off'); return; }
    this._schedule();
  };

  // After a link drop or a failed connect: wait (back-off), then look for the device's advertisement first
  // (it may be out of range) and connect only if it is seen. Gives up after MAX_ATTEMPTS.
  Ble.prototype._schedule = function () {
    var self = this;
    if (this.userDisconnect || !this.device) { this._state(_t('Getrennt'), 'off'); return; }
    if (this.attempt >= MAX_ATTEMPTS) {
      this.needsResume = true; this._search('timeout'); this._state(_t('Verbindung fehlgeschlagen'), 'off'); return;
    }
    var s = BACKOFF_S[Math.min(this.attempt, BACKOFF_S.length - 1)];
    this.attempt++;
    this._state(_t('Getrennt, neuer Versuch in {0} s', s), 'busy');
    clearTimeout(this.timer);
    this.timer = setTimeout(function () {
      if (self.userDisconnect || self.isConnected() || self._watch || self._opening) return;
      if (!visible()) { self.needsResume = true; self._search('timeout'); self._state(_t('Getrennt'), 'off'); return; }
      self._watchAndOpen(self.device);
    }, s * 1000);
  };

  Ble.prototype.disconnect = function () {
    this.userDisconnect = true; clearTimeout(this.timer); this.cancelSearch();
    if (this.pending) this._finish(false, _t('Verbindung getrennt'), null);
    try { if (this.device && this.device.gatt.connected) this.device.gatt.disconnect(); } catch (e) { /* ignore */ }
    this._state(_t('Getrennt'), 'off');
  };

  Ble.prototype.isConnected = function () {
    return !!(this.chr && this.sess && this.device && this.device.gatt && this.device.gatt.connected);
  };
  Ble.prototype.isBusy = function () { return !!this.pending; };

  Ble.prototype._handleHistory = function (dv) {
    var h = this._hist;
    if (!h) return;
    if (h.trips) {  // kind 3 and the end marker of the trip list
      var rt = h.reader.feed(dv);
      if (rt.state === 'more') { clearTimeout(h.timer); h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Fahrten: Zeitüberschreitung') }); }, HIST_IDLE_MS); return; }
      if (rt.state === 'done') h.finish({ ok: true, trips: h.reader.result() });
      else h.finish({ ok: false, text: rt.text });
      return;
    }
    var r = h.reader.feed(dv, Date.now());
    if (r.state === 'more') { clearTimeout(h.timer); h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Verlauf: Zeitüberschreitung') }); }, HIST_IDLE_MS); return; }
    if (r.state === 'done') h.finish({ ok: true, download: h.reader.result() });
    else h.finish({ ok: false, text: r.text });
  };

  Ble.prototype._historyOnce = function (maxAgeMin) {
    var self = this;
    return new Promise(function (resolve) {
      var done = false;
      var h = { reader: P.createHistoryReader(), timer: null };
      h.finish = function (res) {
        if (done) return; done = true; clearTimeout(h.timer);
        if (self._hist === h) self._hist = null;
        resolve(res);
      };
      self._hist = h;
      h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Verlauf: Zeitüberschreitung') }); }, CMD_TIMEOUT_MS);
      self.send(P.OP.HISTORY_GET, { maxAgeMin: maxAgeMin }, { quiet: true }).then(function (r) {
        if (!r.ok) h.finish({ ok: false, text: r.text, final: !!r.result }); // an answer of the device (Unsupported, Busy, low memory) is final
        else { clearTimeout(h.timer); h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Verlauf: Zeitüberschreitung') }); }, HIST_IDLE_MS); }
      });
    });
  };

  // Trip list of the receiver (op 0x20). Never rejects; old firmware answers Unsupported. Resolves {ok, trips, text, unsupported, busy}.
  Ble.prototype.fetchTrips = function () {
    var self = this;
    if (!this.isConnected() || !this.chr || !this.chr.history) return Promise.resolve({ ok: false, unsupported: true, text: _t('Kein Verlauf auf diesem Gerät') });
    return new Promise(function (resolve) {
      var done = false, h = { reader: P.createTripReader(), timer: null, trips: true };
      h.finish = function (res) {
        if (done) return; done = true; clearTimeout(h.timer);
        if (self._hist === h) self._hist = null;
        resolve(res);
      };
      if (self._hist || self.pending) { resolve({ ok: false, busy: true, text: _t('Befehl läuft noch') }); return; }
      self._hist = h;
      h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Fahrten: Zeitüberschreitung') }); }, CMD_TIMEOUT_MS);
      self.send(P.OP.TRIPS_GET, null, { quiet: true }).then(function (r) {
        if (!r.ok) h.finish({ ok: false, text: r.text, unsupported: !!r.result && r.result.result === 4, busy: !!r.result && r.result.result === 5 });  // r.result is the parsed answer of the device (null on timeout or disconnect)
        else { clearTimeout(h.timer); h.timer = setTimeout(function () { h.finish({ ok: false, text: _t('Fahrten: Zeitüberschreitung') }); }, HIST_IDLE_MS); }
      });
    });
  };

  // Fetches the history of the receiver (only call for role receiver, after the first status). Never rejects.
  // Resolves {ok, download, text, unsupported}; a failed download is retried once, "not supported" or "refused" is not.
  Ble.prototype.fetchHistory = async function (maxAgeMin) {
    if (!this.isConnected() || !this.chr || !this.chr.history) return { ok: false, unsupported: true, text: _t('Kein Verlauf auf diesem Gerät') };
    var res = null;
    for (var attempt = 0; attempt < 2; attempt++) {
      if (!this.isConnected()) break;
      res = await this._historyOnce(maxAgeMin);
      if (res.ok || res.final) break;
    }
    if (res && res.ok && this.cb.onHistory) this.cb.onHistory(res.download);
    return res || { ok: false, text: _t('Nicht verbunden') };
  };

  // Resolves with {ok, text, result}. Only one command at a time. opts.quiet: no busy / result callbacks.
  // opts.timeoutMs: wait this long for the final result (default CMD_TIMEOUT_MS). opts.format(result): text of a result.
  Ble.prototype.send = function (op, args, opts) {
    var self = this;
    if (!this.isConnected()) return Promise.resolve({ ok: false, text: _t('Nicht verbunden') });
    if (this.pending) return Promise.resolve({ ok: false, text: _t('Befehl läuft noch') });
    this.cmdId = P.nextCmdId(this.cmdId);
    return this._sendRaw(this.cmdId, P.encodeCommand(op, this.cmdId, args), opts);
  };

  // Tells the receiver the phone's time for the history anchors (op 8). Never rejects; old firmware answers Unsupported.
  Ble.prototype.setTime = function () {
    return this.send(P.OP.TIME_SET, { epochS: Date.now() / 1000 }, { quiet: true }).catch(function () { return { ok: false }; });
  };

  // Log stream (receiver, firmware 2.15+). Subscribing keeps the receiver awake, so it only runs while the log view is open.
  Ble.prototype.hasLog = function () { return !!(this.isConnected() && this.chr && this.chr.log); };
  Ble.prototype.logStart = async function () {
    if (!this.hasLog()) return false;
    this.chr.log.removeEventListener('characteristicvaluechanged', this._onLog);
    this.chr.log.addEventListener('characteristicvaluechanged', this._onLog);
    await this.chr.log.startNotifications();
    return true;
  };
  Ble.prototype.logStop = async function () {
    if (!this.hasLog()) return;
    this.chr.log.removeEventListener('characteristicvaluechanged', this._onLog);
    try { await this.chr.log.stopNotifications(); } catch (e) { /* link gone */ }
  };
  // Allow-listed console command (status, can, can wake). The output arrives in the log stream.
  Ble.prototype.console = function (text) { return this.send(P.OP.CONSOLE, { text: text }, { quiet: true }); };

  // Firmware update from the newest GitHub release (op 0x33). Resolves like send(); ok means installed, the device restarts.
  Ble.prototype.update = function () {
    return this.send(P.OP.UPDATE, null, { timeoutMs: UPDATE_TIMEOUT_MS, format: P.updateText });
  };

  // Sends ready command bytes (cmdId already inside) and waits for the final result.
  Ble.prototype._sendRaw = function (id, data, opts) {
    var self = this, sess = this.sess;
    return new Promise(function (resolve) {
      self.pending = {
        id: id, resolve: resolve, quiet: !!(opts && opts.quiet), format: opts && opts.format,
        timer: setTimeout(function () { self._finish(false, _t('Zeitüberschreitung'), null); }, (opts && opts.timeoutMs) || CMD_TIMEOUT_MS)
      };
      if (self.cb.onBusy && !(opts && opts.quiet)) self.cb.onBusy(true);
      sess.seal(BC.C.CHR.command, data).then(function (f) { return self.chr.command.writeValueWithResponse(f); }).catch(function (e) {
        self._finish(false, _t('Senden fehlgeschlagen: {0}', e && e.message ? e.message : e), null);
      });
    });
  };

  // ---------- device setup (provisioning window) ----------
  // Use a separate instance (Ble.create({})) so the normal connection and its stored key stay untouched.
  // The handshake runs with Kp from the setup code. Nothing is stored, no status or history is subscribed,
  // and no reconnect is ever scheduled. Resolves {ok, info} or {ok: false, auth, cancelled, text}.
  // Must be called from a user gesture (chooser).
  Ble.prototype.connectProv = async function (code) {
    if (!supported()) return { ok: false, text: _t('Web Bluetooth nicht verfügbar') };
    this.cancelSearch(); clearTimeout(this.timer);
    this.userDisconnect = true; // a link drop (also the reboot after COMMIT) never starts a reconnect
    var dev;
    try {
      dev = await root.navigator.bluetooth.requestDevice({ filters: [{ services: [UUID.service] }], optionalServices: [UUID.service] });
    } catch (e) {
      if (e && e.name === 'NotFoundError') return { ok: false, cancelled: true, text: _t('Abgebrochen') };
      return { ok: false, text: _t('Verbindung fehlgeschlagen: {0}', e && e.message ? e.message : e) };
    }
    this._attach(dev);
    try {
      var kp = await BC.deriveProvKey(code);
      var server = await dev.gatt.connect();
      var svc = await server.getPrimaryService(UUID.service);
      var ver = new DataView((await (await svc.getCharacteristic(UUID.info)).readValue()).buffer);
      if (ver.byteLength < 1 || ver.getUint8(0) !== 2) { var ie = new Error(_t('Firmware inkompatibel (BLE-Profil v2 nötig)')); ie.code = 'INCOMPATIBLE'; throw ie; }
      var c = { command: await svc.getCharacteristic(UUID.command), result: await svc.getCharacteristic(UUID.result), auth: await svc.getCharacteristic(UUID.auth) };
      var info = await this._authenticate(c.auth, kp);
      this.chr = c; this.info = info;
      c.result.removeEventListener('characteristicvaluechanged', this._onResult);
      c.result.addEventListener('characteristicvaluechanged', this._onResult);
      await c.result.startNotifications();
      return { ok: true, info: info };
    } catch (e) {
      this.chr = null; this.sess = null;
      try { if (dev.gatt.connected) dev.gatt.disconnect(); } catch (x) { /* ignore */ }
      if (e && e.code === 'AUTH') return { ok: false, auth: true, text: _t('Code falsch oder Gerät nicht im Einrichtungsmodus') };
      return { ok: false, text: _t('Verbindung fehlgeschlagen: {0}', e && e.message ? e.message : e) };
    }
  };

  // op: Setup.OP.*, args: Uint8Array. Resolves {ok, text, result} like send().
  Ble.prototype.provSend = function (op, args) {
    if (!this.isConnected()) return Promise.resolve({ ok: false, text: _t('Nicht verbunden') });
    if (this.pending) return Promise.resolve({ ok: false, text: _t('Befehl läuft noch') });
    this.cmdId = P.nextCmdId(this.cmdId);
    var data;
    try { data = root.Setup.encodeCommand(op, this.cmdId, args); } catch (e) { return Promise.resolve({ ok: false, text: e.message }); }
    return this._sendRaw(this.cmdId, data, { quiet: true });
  };

  root.Ble = { UUID: UUID, supported: supported, setPassphrase: setPassphrase, storeKey: storeKey, hasKey: hasKey, getKey: getKey, getLoraKey: getLoraKey, getPassphrase: getPassphrase, forgetKey: forgetKey, canList: canList, WATCH_TIMEOUT_MS: WATCH_TIMEOUT_MS, create: function (cb) { return new Ble(cb); }, BACKOFF_S: BACKOFF_S, CMD_TIMEOUT_MS: CMD_TIMEOUT_MS, UPDATE_TIMEOUT_MS: UPDATE_TIMEOUT_MS };
}(typeof self !== 'undefined' ? self : this));
