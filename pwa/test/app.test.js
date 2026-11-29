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

function load(search) {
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
    Array, Object, RegExp, Error, Map, Set, Blob: class {}, URL: { createObjectURL() { return ''; } },
  };
  win.window = win; win.self = win; win.globalThis = win;
  const ctx = vm.createContext(win);
  scripts.forEach((s) => vm.runInContext(fs.readFileSync(path.join(root, s), 'utf8'), ctx, { filename: s }));
  return { els, win };
}

test('index.html lists app.js and every script exists', () => {
  assert.ok(scripts.includes('app.js'));
  scripts.forEach((s) => assert.ok(fs.existsSync(path.join(root, s)), s));
});

for (const q of ['', '?demo=1']) {
  test('app.js starts without throwing (' + (q || 'live') + ')', () => {
    assert.doesNotThrow(() => load(q));
  });
}

test('main buttons and tx controls have click handlers', () => {
  const { els } = load('');
  ['btnConnect', 'btnDisconnect', 'btnHeat', 'btnStop', 'btnQuery', 'btnClimOn', 'btnClimOff', 'txSet', 'btnCsv'].forEach((id) => {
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
