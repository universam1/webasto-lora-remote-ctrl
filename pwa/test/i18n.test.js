'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const I = require('../i18n.js');
const P = require('../parser.js');
const U = require('../util.js');

const root = path.join(__dirname, '..');
const read = (f) => fs.readFileSync(path.join(root, f), 'utf8');

// Every literal handed to _t('...') / t('...') must have an English entry, otherwise the English UI
// silently shows German. The regex takes the first string literal after the call.
test('every translated literal in the scripts has an English entry', () => {
  const missing = [];
  ['app.js', 'util.js', 'parser.js', 'ble.js', 'demo.js', 'setup.js'].forEach((f) => {
    const src = read(f);
    for (const m of src.matchAll(/\b_?t\(\s*'((?:[^'\\]|\\.)*)'/g)) {
      const key = m[1].replace(/\\'/g, "'");
      if (!Object.prototype.hasOwnProperty.call(I.EN, key)) missing.push(f + ': ' + key);
    }
  });
  assert.deepStrictEqual(missing, []);
});

// Texts that reach the screen through lookup tables (t(TABLE[x])) are not literals at the call.
test('table texts have English entries', () => {
  const tables = [];
  const grab = (f, re) => { const m = re.exec(read(f)); assert.ok(m, f + ' ' + re); tables.push(...Array.from(m[1].matchAll(/'((?:[^'\\]|\\.)*)'/g), (x) => x[1])); };
  grab('parser.js', /var PHASE_TEXT = \[([^\]]*)\]/);
  grab('parser.js', /var CLIMATE_TEXT = \[([^\]]*)\]/);
  grab('parser.js', /var RESULT_TEXT = \[([^\]]*)\]/);
  grab('parser.js', /var STAGE_TEXT = \[([^\]]*)\]/);
  grab('parser.js', /var ERROR_TEXT = \{([^}]*)\}/);
  grab('parser.js', /var SOLAR_STATE = \{([^}]*)\}/);
  grab('util.js', /var ROLE_LABEL = \[([^\]]*)\]/);
  grab('util.js', /var TRANSPORT_LABEL = \[([^\]]*)\]/);
  grab('util.js', /var CLIMATE_IDLE = \{([^}]*)\}/);
  grab('util.js', /var CLIMATE_HINT = \{([^}]*)\}/);
  grab('util.js', /var ERR_HELP = \{([\s\S]*?)\n  \};/);
  grab('util.js', /var PRESETS = \[([\s\S]*?)\];/);
  const skip = new Set(['comfort', 'eco', 'frost']);  // preset ids
  const missing = tables.filter((k) => !skip.has(k) && /[A-Za-zÄÖÜäöü]{2}/.test(k) && !Object.prototype.hasOwnProperty.call(I.EN, k));
  assert.deepStrictEqual(Array.from(new Set(missing)), []);
});

test('every text of index.html has an English entry', () => {
  let body = read('index.html');
  body = body.slice(body.indexOf('<body>'));
  body = body.replace(/<svg width="0"[\s\S]*?<\/svg>/, '').replace(/<!--[\s\S]*?-->/g, '').replace(/<script[\s\S]*/, '');
  const norm = (s) => s.replace(/\s+/g, ' ').trim();
  const html = new Set(['pair1', 'pair2']);
  const keys = [];
  for (const m of body.matchAll(/>([^<>]+)</g)) keys.push(norm(m[1]));
  for (const m of body.matchAll(/(?:aria-label|title)="([^"]+)"/g)) keys.push(m[1]);
  // List items with markup are translated as a whole through data-i18n-html.
  const inHtmlItems = Array.from(body.matchAll(/<li data-i18n-html="(\w+)">[\s\S]*?<\/li>/g), (m) => m[0]);
  assert.strictEqual(inHtmlItems.length, html.size);
  const itemText = inHtmlItems.join(' ');
  const missing = keys.filter((k) => /[A-Za-zÄÖÜäöü]{2}/.test(k) && !itemText.includes(k) && !Object.prototype.hasOwnProperty.call(I.EN, k));
  // Technical strings that stay the same in both languages.
  const same = new Set(['Webasto-RX-…', 'Webasto-TX-…', 'dBm', 'kW', 'ml', 'Min 2', 'Power 20', '10 dBm · 10 mW', 'CSV', 'Receiver', 'Sender']);
  assert.deepStrictEqual(Array.from(new Set(missing.filter((k) => !same.has(k)))), []);
  html.forEach((k) => assert.ok(I.EN[k], k));
});

test('English mode: placeholders, parser and util texts', () => {
  I.setLang('en');
  try {
    assert.strictEqual(I.t('Verbundenes Gerät: {0}', 'RX'), 'Connected device: RX');
    assert.strictEqual(I.t('unbekannter Text'), 'unbekannter Text');
    assert.strictEqual(I.dec, '.');
    assert.strictEqual(P.formatDuration(90), '1 h 30 min');
    assert.strictEqual(P.txMilliwattText(4), '2.5');
    assert.strictEqual(P.resultText(3), 'Not accepted');
    assert.strictEqual(P.errorText(2), 'Fuel low');
    assert.strictEqual(P.PHASE_TEXT[2], 'Heating');
    assert.strictEqual(P.txSettingText(10, true), 'Auto, currently 10 dBm');
    assert.strictEqual(U.fmtNum(12.34), '12.3');
    assert.strictEqual(U.agoText(5000), '5 s ago');
    assert.strictEqual(U.errorInfo(2).title, 'Tank empty');
    assert.strictEqual(U.presetLabel(U.PRESETS[0]), 'Comfort 21 °C / 4 h');
    const sum = U.stateSummary({ phase: 1, climateActive: false, busAwake: true, errorCode: 0 }, {});
    assert.strictEqual(sum.title, 'Off');
    const csvHead = I.csvHeader(['Zeit']);
    assert.strictEqual(csvHead[0], 'Time');
  } finally {
    I.setLang('de');
  }
  assert.strictEqual(P.formatDuration(90), '1 h 30 min');
  assert.strictEqual(U.fmtNum(12.34), '12,3');
  assert.strictEqual(U.errorInfo(2).title, 'Tank leer');
});

test('English placeholders match the German ones', () => {
  const ph = (s) => (s.match(/\{\d\}/g) || []).sort().join('');
  const bad = Object.keys(I.EN).filter((k) => ph(k) !== ph(I.EN[k]));
  assert.deepStrictEqual(bad, []);
});
