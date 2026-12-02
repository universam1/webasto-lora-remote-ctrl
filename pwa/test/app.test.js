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
    localStorage: { getItem: (k) => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); } },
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
  ['btnConnect', 'btnDisconnect', 'btnHeat', 'btnStop', 'btnQuery', 'btnClimOn', 'btnClimOff', 'txSet', 'btnCsv', 'setupRun', 'setupClear', 'setupLoraGen'].forEach((id) => {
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
    interior: null, interiorValid: false, outside: null, coolant: null, voltage: null, odometer: null,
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
  assert.match(els.setupStatus.textContent, /Einrichtungscode/);
  els.setupCode.value = 'ABCDEFGHJK'; els.setupRun._listeners.click[0]();
  assert.match(els.setupStatus.textContent, /Nichts zum Einrichten/);
  assert.strictEqual(chooser, 0);
});
