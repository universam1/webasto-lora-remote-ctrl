'use strict';
const test = require('node:test');
const assert = require('node:assert');
const U = require('../util.js');

const rx1 = { id: 'a1', name: 'Webasto-RX-AB0C' }, rx2 = { id: 'a2', name: 'Webasto-RX-1234' };
const tx1 = { id: 'b1', name: 'Webasto-TX-AB0C' };
const other = { id: 'c1', name: 'Kopfhoerer' }, noName = { id: 'd1' };

test('pickDevice matches by stored id, whatever the role', () => {
  assert.strictEqual(U.pickDevice([rx2, rx1, tx1], { id: 'a1' }), rx1);
  assert.strictEqual(U.pickDevice([rx1, tx1], { id: 'b1' }), tx1);
  assert.strictEqual(U.pickDevice([noName], { id: 'd1' }), noName);
});

test('pickDevice falls back to the stored name when the id changed', () => {
  assert.strictEqual(U.pickDevice([other, tx1, rx1], { id: 'zz', name: 'Webasto-TX-AB0C' }), tx1);
  assert.strictEqual(U.pickDevice([rx1, rx2], { name: 'Webasto-RX-1234' }), rx2);
});

test('pickDevice prefers the id over the name', () => {
  assert.strictEqual(U.pickDevice([rx1, tx1], { id: 'a1', name: 'Webasto-TX-AB0C' }), rx1);
});

test('pickDevice picks nothing without a match or saved data', () => {
  assert.strictEqual(U.pickDevice([rx1, tx1], { id: 'zz', name: 'Webasto-RX-FFFF' }), null);
  assert.strictEqual(U.pickDevice([rx1], {}), null);
  assert.strictEqual(U.pickDevice([rx1], null), null);
  assert.strictEqual(U.pickDevice([], { id: 'a1' }), null);
  assert.strictEqual(U.pickDevice(null, { id: 'a1' }), null);
});

test('ROLE_PREFIX names stay available for display', () => {
  assert.strictEqual(U.ROLE_PREFIX.receiver, 'Webasto-RX');
  assert.strictEqual(U.ROLE_PREFIX.sender, 'Webasto-TX');
});

const base = { phase: 1, errorCode: 0, climateActive: false, climateStatus: 0, targetC: 21, remainingMin: 0,
  interior: 18.4, interiorValid: true, assumed: false, stale: false, busAwake: true };
const st = (o) => Object.assign({}, base, o);
const now = new Date(2026, 10, 29, 20, 0).getTime();

test('stateSummary: plain off, no climate, no target', () => {
  const r = U.stateSummary(st({}), { now });
  assert.deepStrictEqual([r.kind, r.title, r.sub, r.target, r.interior], ['off', 'Aus', '', null, 18.4]);
});

test('stateSummary: Idle (target reached) names the start threshold and the end time', () => {
  const r = U.stateSummary(st({ climateActive: true, climateStatus: 1, remainingMin: 90, interior: 21.4 }), { now });
  assert.strictEqual(r.title, 'Ziel erreicht');
  assert.strictEqual(r.sub, 'Startet unter 21 °C, Klima bis 21:30');
  assert.strictEqual(r.target, 21);
});

test('stateSummary: Pause never claims a start threshold', () => {
  const r = U.stateSummary(st({ climateActive: true, climateStatus: 4, remainingMin: 90 }), { now });
  assert.strictEqual(r.title, 'Klima pausiert');
  assert.strictEqual(r.sub, 'Wartet nach dem letzten Heizlauf, Klima bis 21:30');
});

test('stateSummary: climate faults keep their reason', () => {
  assert.strictEqual(U.stateSummary(st({ climateActive: true, climateStatus: 5 })).title, 'Fühlerfehler');
  assert.strictEqual(U.stateSummary(st({ climateActive: true, climateStatus: 6 })).title, 'Spannung zu niedrig');
  const f = U.stateSummary(st({ climateActive: true, climateStatus: 7 }));
  assert.deepStrictEqual([f.title, f.sub], ['Start fehlgeschlagen', 'Klima-Sitzung neu starten']);
});

test('stateSummary: heating inside a climate session', () => {
  const r = U.stateSummary(st({ phase: 2, climateActive: true, climateStatus: 3, remainingMin: 30 }), { now });
  assert.deepStrictEqual([r.kind, r.title, r.sub], ['heating', 'Heizt', 'Klima bis 20:30']);
});

test('stateSummary: run-on and ventilation', () => {
  assert.strictEqual(U.stateSummary(st({ phase: 3 })).sub, 'Wasserpumpe läuft nach');
  assert.strictEqual(U.stateSummary(st({ phase: 4 })).title, 'Lüftet');
});

test('stateSummary: an error wins over the phase and uses the error title', () => {
  const r = U.stateSummary(st({ phase: 2, errorCode: 6 }));
  assert.deepStrictEqual([r.kind, r.title], ['error', 'Überhitzung']);
});

test('stateSummary: no interior without a valid sensor value', () => {
  assert.strictEqual(U.stateSummary(st({ interiorValid: false })).interior, null);
  assert.strictEqual(U.stateSummary(st({ interior: null })).interior, null);
});

test('stateSummary: staleness flags stay visible', () => {
  assert.deepStrictEqual(U.stateSummary(st({ stale: true, busAwake: false, assumed: true })).flags, ['angenommen', 'veraltet', 'Bus schläft']);
  assert.deepStrictEqual(U.stateSummary(st({ errorCode: 1, busAwake: false })).flags, []);
});

test('roleLabel and transportLabel use plain words', () => {
  assert.strictEqual(U.roleLabel(0), 'Fahrzeug');
  assert.strictEqual(U.roleLabel(1), 'Fernbedienung');
  assert.strictEqual(U.roleLabel(9), 'Gerät');
  assert.strictEqual(U.transportLabel(0), 'Heizung über CAN');
});

test('vehicleText', () => {
  const unk = { rpm: null, speedKmh: null, fuelLevelL: null, engineRunning: null, clutchPressed: null, brakePressed: null };
  assert.deepStrictEqual(U.vehicleText(unk), { engine: '–', speed: '–', fuel: '–', pedals: '–' });
  assert.deepStrictEqual(U.vehicleText({}), { engine: '–', speed: '–', fuel: '–', pedals: '–' });
  const drive = { rpm: 1547, speedKmh: 31.5, fuelLevelL: 33, engineRunning: true, clutchPressed: false, brakePressed: true };
  assert.deepStrictEqual(U.vehicleText(drive), { engine: 'läuft, 1547 U/min', speed: '32 km/h', fuel: '33 l', pedals: 'Bremse getreten' });
  assert.strictEqual(U.vehicleText({ engineRunning: false, rpm: 0 }).engine, 'aus');
  assert.strictEqual(U.vehicleText({ rpm: 900 }).engine, '900 U/min');
  assert.strictEqual(U.vehicleText({ clutchPressed: true, brakePressed: true }).pedals, 'Kupplung, Bremse getreten');
  assert.strictEqual(U.vehicleText({ clutchPressed: false, brakePressed: false }).pedals, 'nicht getreten');
});
