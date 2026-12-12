'use strict';
// Smoke test for app.js: runs the real shell scripts in a vm against a tiny DOM stub and checks that
// init() completes and that the main buttons and the tab bar are wired up. A broken app.js (undefined
// function, lost bind()) made the whole PWA dead once and no other test noticed.
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.join(__dirname, '..');
const html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
const ids = new Set(Array.from(html.matchAll(/\bid="([^"]+)"/g), (m) => m[1]));
const scripts = Array.from(html.matchAll(/<script src="([^"]+)"/g), (m) => m[1]);

function makeEl(id) {
  const listeners = {};
  return {
    id, hidden: false, disabled: false, value: '', textContent: '', innerHTML: '', className: '', title: '',
    style: {}, dataset: {}, children: [], _listeners: listeners,
    get firstChild() { return makeEl(''); }, get lastChild() { return makeEl(''); },
    classList: { add() {}, remove() {}, toggle() {}, contains() { return false; } },
    addEventListener(t, f) { (listeners[t] = listeners[t] || []).push(f); },
    removeEventListener() {},
    setAttribute() {}, removeAttribute() {}, getAttribute() { return null; },
    appendChild(c) { return c; }, removeChild() {}, append() {}, remove() {}, focus() {}, click() {},
    querySelector() { return null; }, querySelectorAll() { return []; },
    getBoundingClientRect() { return { width: 300, height: 100, left: 0, top: 0 }; },
    getContext() { return null; }, scrollIntoView() {}, offsetWidth: 300,
  };
}

function load(search, beforeApp) {
  const els = {};
  ids.forEach((id) => { els[id] = makeEl(id); });
  const doc = {
    getElementById: (id) => els[id] || null,
    createElement: () => makeEl(''), createElementNS: () => makeEl(''),
    querySelector: () => null,
    querySelectorAll: () => [],
    addEventListener() {}, removeEventListener() {},
    body: makeEl('body'), documentElement: makeEl('html'), hidden: false,
  };
  const store = {};
  const win = {
    document: doc, addEventListener() {}, removeEventListener() {}, scrollTo() {},
    matchMedia: () => ({ matches: false, addEventListener() {} }),
    location: { search: search || '', hash: '', href: 'https://x/' },
    localStorage: { getItem: (k) => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); }, removeItem: (k) => { delete store[k]; } },
    navigator: { serviceWorker: { register: () => Promise.resolve() }, vibrate() {}, onLine: true, bluetooth: {} },
    requestAnimationFrame: () => 0, cancelAnimationFrame() {}, performance: { now: () => 0 },
    setTimeout: () => 0, clearTimeout() {}, setInterval: () => 0, clearInterval() {},
    indexedDB: undefined, console, Date, Math, JSON, Promise, Uint8Array, DataView, ArrayBuffer, Number, String,
    Array, Object, RegExp, Error, Map, Set, Blob: class {}, URL: { createObjectURL() { return ''; } }, TextEncoder,
  };
  win.window = win; win.self = win; win.globalThis = win;
  const ctx = vm.createContext(win);
  scripts.forEach((s) => {
    if (s === 'app.js' && beforeApp) beforeApp(win);
    vm.runInContext(fs.readFileSync(path.join(root, s), 'utf8'), ctx, { filename: s });
  });
  return { els, win };
}

test('index.html lists app.js and every script exists', () => {
  assert.ok(scripts.includes('app.js'));
  scripts.forEach((s) => assert.ok(fs.existsSync(path.join(root, s)), s));
});

for (const q of ['', '?demo=1', '?demo=1&lang=en']) {
  test('app.js starts without throwing (' + (q || 'live') + ')', () => {
    assert.doesNotThrow(() => load(q));
  });
}

test('main buttons and tx controls have click handlers', () => {
  const { els } = load('');
  ['btnConnect', 'btnDisconnect', 'btnHeat', 'btnStop', 'btnQuery', 'btnClimOn', 'btnClimOff', 'txSet', 'btnCsv', 'setupRun', 'setupClear', 'netApply', 'authSave', 'authGen', 'authForget'].forEach((id) => {
    assert.ok((els[id]._listeners.click || []).length > 0, id + ' has no click handler');
  });
  assert.ok(els.txSlider._listeners.input || els.txSlider._listeners.change, 'txSlider has no handler');
});

test('every tab named in TABS has a view in index.html', () => {
  const app = fs.readFileSync(path.join(root, 'app.js'), 'utf8');
  const m = /TABS\s*=\s*\[([^\]]*)\]/.exec(app);
  assert.ok(m, 'TABS not found');
  Array.from(m[1].matchAll(/'([^']+)'/g), (x) => x[1]).forEach((n) => assert.ok(ids.has('view-' + n), 'view-' + n));
});

// The timers are stubbed, so the demo never delivers a status by itself. Capture the callbacks the app
// hands to the device and feed statuses through them: a removed or renamed element id then throws here.
function withCallbacks() {
  let cb = null;
  const { els, win } = load('?demo=1', (w) => {
    const orig = w.Demo.create;
    w.Demo.create = (c) => { cb = c; return orig(c); };
  });
  assert.ok(cb, 'app.js did not create the device');
  return { cb, els, win };
}

test('renderStatus handles a full status from the demo model', () => {
  const { cb, win } = withCallbacks();
  const status = win.Demo.createModel(Date.now(), 0).status();
  cb.onInfo({ role: 0, roleText: 'Receiver', transport: 0, transportText: 'CAN', fw: 'x' }, 'Webasto-RX-TEST');
  assert.doesNotThrow(() => cb.onStatus(status));
  assert.doesNotThrow(() => cb.onStatus(Object.assign({}, status, { phase: 2, powerW: 4200, climateActive: true, climateStatus: 3, remainingMin: 40 })));
});

test('renderStatus handles a sender status with missing values', () => {
  const { cb, els, win } = withCallbacks();
  const status = Object.assign(win.Demo.createModel(Date.now(), 0).status(), {
    interior: null, interiorValid: false, outside: null, coolant: null, starterV: null, boardV: null, odometer: null,
    fuelUsedMl: 0, fuelRateLph: 0, stale: true, busAwake: false, errorCode: 0,
  });
  cb.onInfo({ role: 1, roleText: 'Sender', transport: 2, transportText: 'kein', fw: 'x' }, 'Webasto-TX-TEST');
  assert.doesNotThrow(() => cb.onStatus(status));
  assert.strictEqual(els.heroTemps.hidden, true, 'hero temperature must hide without a sensor value');
  assert.match(els.stateSub.textContent, /veraltet/);
});

// Real wire data: every status vector from vectors.json goes through the parser into the app, so a
// field the demo object has but the parser does not produce fails here and not on the phone.
test('renderStatus handles every parsed status vector', () => {
  const V = JSON.parse(fs.readFileSync(path.join(__dirname, 'vectors.json'), 'utf8'));
  const { cb, win } = withCallbacks();
  cb.onInfo({ role: 0, roleText: 'Receiver', transport: 0, transportText: 'CAN', fw: 'x' }, 'Webasto-RX-TEST');
  for (const v of V.bleStatusV1) {
    const s = win.Parser.parseStatus(win.Parser.hexToBytes(v.hex));
    assert.doesNotThrow(() => cb.onStatus(s), v.name);
  }
});

test('setup card is hidden in demo mode and shown live', () => {
  assert.strictEqual(load('?demo=1').els.setupCard.hidden, true);
  assert.strictEqual(load('').els.setupCard.hidden, false);
});

test('setup with empty fields shows an error and never opens the chooser', () => {
  let chooser = 0;
  const { els } = load('', (w) => { w.navigator.bluetooth = { requestDevice: () => { chooser++; return Promise.reject(new Error('no')); } }; });
  els.setupRun._listeners.click[0]();
  assert.strictEqual(chooser, 0);
  assert.strictEqual(els.setupStatus.dataset.kind, 'err');
  assert.match(els.setupStatus.textContent, /Nichts zum Einrichten/, 'the code is checked last');
  els.setupSsid1.value = 'Home'; els.setupRun._listeners.click[0]();
  assert.match(els.setupStatus.textContent, /Einrichtungscode fehlt/);
  els.setupCode.value = 'abc-DE'; els.setupRun._listeners.click[0]();
  assert.match(els.setupStatus.textContent, /Einrichtungscode: 5 von 10 Zeichen/);
  els.setupCode.value = 'ABCDEFGHJ0'; els.setupRun._listeners.click[0]();
  assert.match(els.setupStatus.textContent, /ungültig sind 0/);
  assert.strictEqual(chooser, 0);
});

// ---------- firmware card ----------
// Replaces Ble.create for the app's own instance (the one with the callbacks) by a connected fake.
function withFakeBle(fake) {
  let cb = null;
  const out = load('', (w) => {
    const orig = w.Ble.create;
    w.Ble.create = (c) => { if (c && c.onState) { cb = c; return Object.assign(orig(c), fake); } return orig(c); };
  });
  assert.ok(cb, 'app.js did not create the device');
  return Object.assign(out, { cb });
}
const tick = () => new Promise((r) => setImmediate(r));
async function until(fn, what) {
  const deadline = Date.now() + 5000;
  while (!fn()) { if (Date.now() > deadline) assert.fail('timeout waiting for ' + what); await tick(); }
}
const INFO = { role: 0, roleText: 'Receiver', transport: 0, transportText: 'CAN', fw: '1.2.3' };

test('firmware card: hidden in demo mode, also after the demo connected', () => {
  const { els, cb } = withCallbacks();
  assert.strictEqual(els.fwCard.hidden, true);
  cb.onInfo(INFO, 'Webasto-RX-TEST');
  cb.onState('Verbunden', 'ok');
  assert.strictEqual(els.fwCard.hidden, true);
  assert.strictEqual((els.fwRun._listeners.click || []).length, 0, 'no update handler in demo mode');
});

test('firmware card: hidden live until connected, then shows device, role and version', () => {
  let connected = false;
  const { els, cb } = withFakeBle({ isConnected: () => connected });
  assert.strictEqual(els.fwCard.hidden, true);
  assert.ok((els.fwRun._listeners.click || []).length > 0, 'fwRun has a click handler');
  connected = true;
  cb.onInfo(INFO, 'Webasto-RX-TEST'); cb.onState('Verbunden', 'ok');
  assert.strictEqual(els.fwCard.hidden, false);
  assert.match(els.fwInfo.textContent, /Webasto-RX-TEST/);
  assert.match(els.fwInfo.textContent, /Firmware 1\.2\.3/);
  assert.strictEqual(els.fwRun.disabled, false);
  connected = false; cb.onState('Getrennt', 'off');
  assert.strictEqual(els.fwCard.hidden, true);
});

test('firmware card: confirm, button disabled while it runs, result text shown', async () => {
  let connected = true, release = null, calls = 0;
  const { els, cb } = withFakeBle({
    isConnected: () => connected,
    update: () => { calls++; return new Promise((r) => { release = r; }); }
  });
  cb.onInfo(INFO, 'Webasto-RX-TEST'); cb.onState('Verbunden', 'ok');
  els.fwRun._listeners.click[0]();
  await until(() => els.sheetOk._listeners.click, 'confirm sheet');
  assert.match(els.sheetText.textContent, /GitHub/);
  assert.match(els.sheetText.textContent, /Heizung muss aus sein/);
  els.sheetCancel._listeners.click[0]();
  await tick(); await tick();
  assert.strictEqual(calls, 0, 'cancel sends nothing');
  assert.strictEqual(els.fwRun.disabled, false);

  els.fwRun._listeners.click[0]();
  await until(() => els.sheetOk._listeners.click.length > 1, 'second sheet');  // the stub never removes listeners: the last one is the new sheet's
  const ok = els.sheetOk._listeners.click; ok[ok.length - 1]();
  await until(() => calls === 1, 'update call');
  assert.strictEqual(els.fwRun.disabled, true, 'disabled while the op runs');
  cb.onResult({ stage: 0 }, 'Läuft, das kann bis zu 5 Minuten dauern');
  assert.strictEqual(els.fwStatus.textContent, 'Läuft, das kann bis zu 5 Minuten dauern');
  release({ ok: false, text: 'Schon auf dem neuesten Stand' });
  await until(() => els.fwRun.disabled === false, 'button enabled again');
  assert.strictEqual(els.fwStatus.textContent, 'Schon auf dem neuesten Stand');
  assert.strictEqual(els.fwStatus.dataset.kind, 'err');
  assert.strictEqual(calls, 1);
});

// ---------- setup form per role ----------
test('setup form: the sender keeps the WLAN block and loses only MQTT', async () => {
  let ran = 0;
  const fakeDev = {
    connectProv: () => Promise.resolve({ ok: true, info: { role: 1 } }),
    provSend: () => { ran++; return Promise.resolve({ ok: true, text: 'ok', result: {} }); },
    disconnect() {}
  };
  const { els } = load('', (w) => {
    const orig = w.Ble.create;
    w.Ble.create = (c) => (c && c.onState ? orig(c) : fakeDev);
  });
  assert.strictEqual(els.setupNet.hidden, false);
  assert.strictEqual(els.setupMqtt.hidden, false);
  els.setupCode.value = 'ABCDEFGHJK'; els.setupSsid1.value = 'Home'; els.setupWpass1.value = 'secret12';
  els.setupRun._listeners.click[0]();
  await until(() => els.setupStatus.dataset.kind === 'ok', 'setup result');
  assert.ok(ran >= 2, 'WLAN slot and COMMIT were sent');
  assert.strictEqual(els.setupNet.hidden, false, 'WLAN block stays for the sender');
  assert.strictEqual(els.setupMqtt.hidden, true, 'MQTT block hidden for the sender');
  assert.match(els.setupNetHint.textContent, /nur für Firmware-Updates/);
  els.setupCode._listeners.input[0]();  // a new code: every field again
  assert.strictEqual(els.setupMqtt.hidden, false);
  assert.match(els.setupNetHint.textContent, /MQTT gilt nur für den Receiver/);
});

// ---------- access card: one passphrase gives the BLE and the LoRa key ----------
test('Zugang: generate fills the field, save stores both keys, forget removes both', async () => {
  const { els, win } = load('', (w) => { w.crypto = require('node:crypto').webcrypto; });
  els.authGen._listeners.click[0]();
  assert.match(els.passphrase.value, /^[A-HJ-NP-Z2-9]{24}$/);
  els.authSave._listeners.click[0]();
  await until(() => win.Ble.hasKey(), 'keys stored');
  assert.strictEqual(win.Ble.getKey().length, 32);
  assert.strictEqual(win.Ble.getLoraKey().length, 16);
  assert.strictEqual(win.Ble.getPassphrase(), els.passphrase.value, 'the passphrase is stored too');
  assert.match(els.passphrase.value, /^[A-HJ-NP-Z2-9]{24}$/, 'the field keeps the value after Speichern');
  assert.match(els.setupKeyState.textContent, /BLE- und LoRa-Schlüssel/);
  els.authForget._listeners.click[0]();
  assert.strictEqual(win.Ble.hasKey(), false);
  assert.strictEqual(win.Ble.getLoraKey(), null);
  assert.strictEqual(win.Ble.getPassphrase(), null);
  assert.strictEqual(els.passphrase.value, '');
});

test('Zugang: a stored passphrase fills the field on start; keys without a passphrase say so', () => {
  const pre = (vals) => (w) => { Object.entries(vals).forEach(([k, v]) => w.localStorage.setItem(k, v)); };
  const K = 'ab'.repeat(32), L = 'cd'.repeat(16);
  const a = load('', pre({ bleKeyV2: K, loraKeyV1: L, passphraseV1: 'correct horse battery' }));
  assert.strictEqual(a.els.passphrase.value, 'correct horse battery');
  assert.strictEqual(a.els.authState.textContent, 'Passphrase gespeichert.');
  const b = load('', pre({ bleKeyV2: K, loraKeyV1: L }));
  assert.strictEqual(b.els.passphrase.value, '');
  assert.match(b.els.authState.textContent, /Schlüssel gespeichert, Passphrase nicht/);
});

test('WLAN und MQTT übernehmen while not connected: a hint, no chooser, no confirm sheet', async () => {
  let chooser = 0;
  const { els } = load('', (w) => { w.navigator.bluetooth = { requestDevice: () => { chooser++; return Promise.reject(new Error('no')); } }; });
  assert.ok((els.netApply._listeners.click || []).length > 0, 'netApply has a click handler');
  els.setupSsid1.value = 'Home'; els.setupWpass1.value = 'secret12';
  await els.netApply._listeners.click[0]();
  assert.strictEqual(chooser, 0);
  assert.strictEqual(els.setupStatus.textContent, 'Erst verbinden, dann übernehmen.');
  assert.strictEqual(els.setupStatus.dataset.kind, 'err');
  assert.strictEqual((els.sheetOk._listeners.click || []).length, 0, 'no confirm sheet');
});

test('WLAN und MQTT übernehmen when connected: confirm, NET_SET and NET_COMMIT, passwords cleared', async () => {
  const sent = []; let disconnects = 0;
  const { els, cb } = withFakeBle({
    isConnected: () => true, isBusy: () => false, disconnect: () => { disconnects++; },
    provSend: (op, args) => { sent.push([op, args[0]]); return Promise.resolve({ ok: true, text: 'ok', result: { result: 1 } }); }
  });
  cb.onInfo(INFO, 'Webasto-RX-TEST'); cb.onState('Verbunden', 'ok');
  els.setupSsid1.value = 'Home'; els.setupWpass1.value = 'secret12';
  els.netApply._listeners.click[0]();
  await until(() => els.sheetOk._listeners.click, 'confirm sheet');
  assert.strictEqual(els.sheetTitle.textContent, 'WLAN und MQTT übernehmen?');
  const ok = els.sheetOk._listeners.click; ok[ok.length - 1]();
  await until(() => els.setupStatus.dataset.kind === 'ok', 'result');
  assert.deepStrictEqual(sent, [[0x34, 3], [0x35, undefined]]);
  assert.strictEqual(els.setupStatus.textContent, 'Übernommen. Das Gerät startet neu.');
  assert.strictEqual(els.setupWpass1.value, '');
  assert.strictEqual(els.netApply.disabled, false);
  assert.strictEqual(disconnects, 0, 'no user disconnect: the app reconnects after the restart');
});

// ---------- Victron key card ----------
test('Victron card: receiver only, key sent and cleared from the field, never stored, empty field does not clear', async () => {
  const sent = [];
  const { els, cb, win } = withFakeBle({
    isConnected: () => true, isBusy: () => false,
    provSend: (op, args) => { sent.push([op, args.length]); return Promise.resolve({ ok: true, text: 'ok', result: { result: 1 } }); }
  });
  assert.strictEqual(els.victronCard.hidden, true, 'hidden until connected');
  cb.onInfo(Object.assign({}, INFO, { role: 1 }), 'Webasto-TX'); cb.onState('Verbunden', 'ok');
  assert.strictEqual(els.victronCard.hidden, true, 'hidden for the sender');
  cb.onInfo(INFO, 'Webasto-RX-TEST'); cb.onState('Verbunden', 'ok');
  assert.strictEqual(els.victronCard.hidden, false);

  await els.victronSend._listeners.click[0]();
  assert.strictEqual(els.victronStatus.dataset.kind, 'err');
  assert.deepStrictEqual(sent, [], 'an empty field sends nothing');
  els.victronKey.value = 'xyz';
  await els.victronSend._listeners.click[0]();
  assert.strictEqual(els.victronStatus.dataset.kind, 'err');
  assert.deepStrictEqual(sent, []);

  els.victronKey.value = '00112233445566778899aabbccddeeff';
  els.victronSend._listeners.click[0]();
  await until(() => els.victronStatus.dataset.kind === 'ok', 'send result');
  assert.deepStrictEqual(sent, [[0x36, 16]]);
  assert.strictEqual(els.victronKey.value, '', 'field cleared after a successful send');
  assert.strictEqual(win.localStorage.getItem('victronKey'), null);

  els.victronKey.value = 'keep';
  els.victronClear._listeners.click[0]();
  await until(() => sent.length === 2 && els.victronStatus.textContent === 'Victron-Key gelöscht.', 'clear result');
  assert.deepStrictEqual(sent[1], [0x36, 0]);
  assert.strictEqual(els.victronStatus.textContent, 'Victron-Key gelöscht.');
  assert.strictEqual(els.victronSend.disabled, false);
});

test('solar rows show with a solar block and hide without one (demo, sender, old firmware)', () => {
  const { cb, els, win } = withCallbacks();
  const status = win.Demo.createModel(Date.now(), 0).status();
  cb.onInfo({ role: 0, roleText: 'Receiver', transport: 0, transportText: 'CAN', fw: 'x' }, 'Webasto-RX-TEST');
  const sol = { pvW: 80, yieldWh: 300, currentA: -0.3, state: 4, stateText: 'Laden (Absorption)', error: 0 };
  cb.onStatus(Object.assign({}, status, { solar: sol, boardV: 13.4, starterV: 12.6 }));
  assert.strictEqual(els.solarRows.hidden, false);
  assert.strictEqual(els.vBoard.textContent, '13,40 V');  // board battery from the Victron record
  assert.strictEqual(els.vStarter.textContent, '12,6 V');  // starter battery from the CAN, a separate row
  assert.strictEqual(els.vSolarPv.textContent, '80 W');
  assert.match(els.vSolarYield.textContent, /300 Wh/);
  assert.strictEqual(els.vSolarState.textContent, 'Laden (Absorption)');
  assert.strictEqual(els.solarErrRow.hidden, true);
  cb.onStatus(Object.assign({}, status, { solar: Object.assign({}, sol, { error: 2, pvW: null, yieldWh: null, currentA: null, state: null, stateText: null }) }));
  assert.strictEqual(els.solarErrRow.hidden, false);
  assert.match(els.vSolarError.textContent, /2/);
  assert.strictEqual(els.vSolarPv.textContent, '–');
  cb.onStatus(Object.assign({}, status, { solar: null }));
  assert.strictEqual(els.solarRows.hidden, true);
  const old = Object.assign({}, status); delete old.solar;
  assert.doesNotThrow(() => cb.onStatus(old));
  assert.strictEqual(els.solarRows.hidden, true);
});

test('demo: solar block in the status, none for the sender scenario, receiver download carries the three series', async () => {
  const noon = new Date(); noon.setHours(13, 0, 0, 0);
  const win = load('?demo=1').win;
  const m = win.Demo.createModel(noon.getTime(), 0);
  m.step(noon.getTime());
  const s = m.status().solar;
  const bv = m.status().boardV;
  assert.ok(bv >= 12.9 && bv <= 13.9, 'board battery ' + bv);
  assert.ok(s.pvW > 100 && s.pvW <= 120, 'pv ' + s.pvW);
  assert.ok(s.yieldWh > 100 && s.currentA > 0);
  assert.strictEqual(typeof s.stateText, 'string');
  assert.strictEqual(typeof win.Hist.fromStatus(m.status(), noon.getTime()).boardV, 'number');

  let cbs = null;
  const rx = load('?demo=1', (w) => { const o = w.Demo.create; w.Demo.create = (c) => { cbs = c; return o(c); }; });
  assert.ok(cbs);
  const dev = rx.win.Demo.create({ onHistory() {} });
  const dl = (await dev.fetchHistory()).download;
  assert.strictEqual(dl.version, 3);
  assert.ok(dl.records.every((r) => typeof r.starterV === 'number'));
  const samples = rx.win.Hist.fromReceiver(dl);
  assert.ok(samples.length > 10);
  assert.ok(samples.every((x) => x.boardV === null || typeof x.boardV === 'number'));

  const snd = load('?demo=1&scn=sender').win;
  const sdev = snd.Demo.create({});
  const hist = sdev.backfill();
  assert.ok(hist.length > 10);
  assert.ok(hist.every((x) => x.boardV === null && x.solarPvW === null && x.solarYieldWh === null));
});

// ---------- trip card ----------
// Connects the fake receiver and feeds one status, which starts the history and then the trips.
function tripSetup(fake, info, timeouts) {
  const out = withFakeBle(Object.assign({ isConnected: () => true, setTime: () => Promise.resolve({ ok: true }) }, fake));
  if (timeouts) out.win.setTimeout = (f) => { setImmediate(f); return 0; };
  out.cb.onInfo(info || INFO, 'Webasto-RX-TEST'); out.cb.onState('Verbunden', 'ok');
  out.cb.onStatus(out.win.Demo.createModel(Date.now(), 0).status());
  return out;
}
const T1 = { id: 1, startKm: 100, endKm: 112, dated: true, open: false, guess: false, startHome: true, endHome: false, start: Date.now() - 7200000, end: Date.now() - 3600000, km: 12 };

test('trip card: empty log shows the empty text, no CSV button', async () => {
  const { els } = tripSetup({ fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => ({ ok: true, trips: [] }) });
  assert.strictEqual(els.tripCard.hidden, false);
  await until(() => els.tripNote.textContent === 'Noch keine Fahrten', 'empty text');
  assert.strictEqual(els.tripNote.hidden, false);
  assert.strictEqual(els.btnTripCsv.hidden, true);
});

test('trip card: loading text first, then the list with the CSV button', async () => {
  let release = null;
  const { els } = tripSetup({ fetchHistory: async () => ({ ok: false, unsupported: true }), fetchTrips: () => new Promise((r) => { release = r; }) });
  await until(() => release, 'fetchTrips call');
  assert.strictEqual(els.tripCard.hidden, false);
  assert.match(els.tripNote.textContent, /geladen/);
  release({ ok: true, trips: [T1, { id: 2, startKm: null, endKm: null, dated: false, open: true, guess: true, startHome: false, endHome: false, start: null, end: null, km: null }] });
  await until(() => els.tripNote.hidden === true, 'list');
  assert.strictEqual(els.btnTripCsv.hidden, false);
  assert.match(els.tripInfo.textContent, /2 Fahrten, 12 km/);
});

test('trip card: old firmware shows the unsupported text', async () => {
  const { els } = tripSetup({ fetchHistory: async () => ({ ok: false, unsupported: true }), fetchTrips: async () => ({ ok: false, unsupported: true, text: 'x' }) });
  await until(() => /zu alt/.test(els.tripNote.textContent), 'unsupported text');
  assert.strictEqual(els.tripCard.hidden, false);
  assert.strictEqual(els.btnTripCsv.hidden, true);
});

test('trips are requested after the history failed, rejected or is missing', async () => {
  for (const fh of [async () => ({ ok: false, text: 'kaputt' }), () => Promise.reject(new Error('boom')), null]) {
    const order = [];
    const fake = { fetchTrips: async () => { order.push('trips'); return { ok: true, trips: [T1] }; } };
    fake.fetchHistory = fh && (async (a) => { order.push('hist'); return fh(a); });
    const { els } = tripSetup(fake);
    await until(() => els.tripNote.hidden === true, 'trip list');
    assert.deepStrictEqual(order, fh ? ['hist', 'trips'] : ['trips']);
  }
});

test('trips wait for the history download', async () => {
  let release = null, trips = 0;
  const { els } = tripSetup({ fetchHistory: () => new Promise((r) => { release = r; }), fetchTrips: async () => { trips++; return { ok: true, trips: [] }; } });
  await until(() => release, 'fetchHistory call');
  await tick(); await tick();
  assert.strictEqual(trips, 0);
  release({ ok: true, download: null });
  await until(() => trips === 1, 'fetchTrips call');
});

test('trips: Busy is retried once, then the error shows', async () => {
  let n = 0;
  const { els } = tripSetup({ fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => (++n === 1 ? { ok: false, busy: true, text: 'Belegt' } : { ok: true, trips: [T1] }) }, null, true);
  await until(() => els.tripNote.hidden === true, 'list after retry');
  assert.strictEqual(n, 2);
  let m = 0;
  const e = tripSetup({ fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => { m++; return { ok: false, busy: true, text: 'Belegt' }; } }, null, true);
  await until(() => /Belegt/.test(e.els.tripNote.textContent), 'error text');
  await tick(); await tick();
  assert.strictEqual(m, 2);
});

test('trip card: hidden for the sender, the list stays after a disconnect', async () => {
  const s = tripSetup({ fetchTrips: async () => ({ ok: true, trips: [] }) }, Object.assign({}, INFO, { role: 1, roleText: 'Sender' }));
  assert.strictEqual(s.els.tripCard.hidden, true);
  let up = true;
  const { els, cb } = tripSetup({ isConnected: () => up, fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => ({ ok: true, trips: [T1] }) });
  await until(() => els.tripNote.hidden === true, 'list');
  assert.doesNotMatch(els.tripInfo.textContent, /Stand/);
  up = false; cb.onState('Getrennt', 'off');
  assert.strictEqual(els.tripCard.hidden, false);
  assert.strictEqual(els.tripNote.hidden, true);  // the list is still there
  assert.match(els.tripInfo.textContent, /1 Fahrten, 12 km · Stand /);
  assert.strictEqual(els.btnTripCsv.hidden, false);
  cb.onInfo(Object.assign({}, INFO, { role: 1, roleText: 'Sender' }), 'Webasto-TX-TEST');  // another device
  assert.strictEqual(els.tripCard.hidden, true);
  assert.strictEqual(els.tripInfo.textContent, '');
});

test('trip card: empty list is hidden after a disconnect', async () => {
  let up = true;
  const { els, cb } = tripSetup({ isConnected: () => up, fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => ({ ok: true, trips: [] }) });
  await until(() => els.tripNote.textContent === 'Noch keine Fahrten', 'empty text');
  up = false; cb.onState('Getrennt', 'off');
  assert.strictEqual(els.tripCard.hidden, true);
});

test('trip card: Teilen shares the CSV as a file, or as text without file support', async () => {
  for (const files of [true, false]) {
    const { els, win } = tripSetup({ fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => ({ ok: true, trips: [T1] }) });
    const shared = [];
    win.navigator.share = (d) => { shared.push(d); return Promise.resolve(); };
    win.navigator.canShare = () => files;
    win.File = class { constructor(parts, name, o) { this.parts = parts; this.name = name; this.type = o.type; } };
    await until(() => els.tripNote.hidden === true, 'list');
    assert.strictEqual(els.btnTripShare.hidden, false);
    els.btnTripShare._listeners.click[0]();
    assert.strictEqual(shared.length, 1);
    if (files) {
      assert.strictEqual(shared[0].files[0].name, 'fahrten.csv');
      assert.match(shared[0].files[0].parts[0], /^\ufeffAbfahrt;Ankunft;/);
      assert.strictEqual(shared[0].text, undefined);
    } else {
      assert.strictEqual(shared[0].files, undefined);
      assert.match(shared[0].text, /^Abfahrt;Ankunft;/);
    }
  }
});

test('trip card: no Teilen button without the share API or without trips', async () => {
  const { els } = tripSetup({ fetchHistory: async () => ({ ok: true, download: null }), fetchTrips: async () => ({ ok: true, trips: [T1] }) });
  await until(() => els.tripNote.hidden === true, 'list');
  assert.strictEqual(els.btnTripShare.hidden, true);
});

test('demo: the receiver delivers trips, the sender none', async () => {
  const rx = load('?demo=1').win.Demo.create({});
  const r = await rx.fetchTrips();
  assert.ok(r.ok && r.trips.length >= 3);
  assert.ok(r.trips.some((t) => t.open) && r.trips.some((t) => !t.dated));
  const sd = await load('?demo=1&scn=sender').win.Demo.create({}).fetchTrips();
  assert.strictEqual(sd.unsupported, true);
});
