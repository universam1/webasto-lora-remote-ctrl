'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const P = require('../parser.js');
const V = JSON.parse(fs.readFileSync(path.join(__dirname, 'vectors.json'), 'utf8'));
const view = (hex) => new DataView(P.hexToBytes(hex).buffer);

const RAW = ['powerW', 'fuelUsedMl', 'fuelRate_mlph', 'interior_dC', 'outside_dC', 'coolant_dC', 'engineCoolant_dC',
  'starter_mV', 'odometer_km', 'targetC', 'durationMin', 'remainingMin', 'rssi', 'snr', 'linkAgeS', 'lastCmdId', 'lastCmdResult',
  'rpm', 'speed_dKmh', 'fuelLevel_l', 'gear'];

for (const v of V.bleStatusV1) {
  test('status ' + v.name, () => {
    const s = P.parseStatus(view(v.hex));
    for (const [k, want] of Object.entries(v.expect)) {
      if (RAW.includes(k)) assert.strictEqual(s.raw[k], want, 'raw.' + k);
      else assert.strictEqual(s[k], want, k);
    }
    const e = v.expect;
    const t = (x) => (x === -32768 ? null : x / 10);
    assert.strictEqual(s.interior, t(e.interior_dC));
    assert.strictEqual(s.outside, t(e.outside_dC));
    assert.strictEqual(s.coolant, t(e.coolant_dC));
    assert.strictEqual(s.engineCoolant, t(e.engineCoolant_dC));
    assert.strictEqual(s.starterV, e.starter_mV === 0 ? null : e.starter_mV / 1000);
    assert.strictEqual(s.odometer, e.odometer_km === 4294967295 ? null : e.odometer_km);
    assert.strictEqual(s.rpm, e.rpm === 0xFFFF ? null : e.rpm);
    assert.strictEqual(s.speedKmh, e.speed_dKmh === 0xFFFF ? null : e.speed_dKmh / 10);
    assert.strictEqual(s.fuelLevelL, e.fuelLevel_l === 0xFF ? null : e.fuelLevel_l);
    assert.strictEqual(s.gear, e.gear === 0xFF ? null : e.gear);
  });
}

test('sentinels give null in the unknown sample', () => {
  const s = P.parseStatus(view(V.bleStatusV1[2].hex));
  for (const k of ['interior', 'outside', 'coolant', 'engineCoolant', 'starterV', 'boardV', 'odometer', 'rpm', 'speedKmh', 'fuelLevelL',
    'engineRunning', 'clutchPressed', 'brakePressed', 'driverDoorOpen', 'lowBeam', 'reverseGear', 'cabinBlowerOn', 'gear'])
    assert.strictEqual(s[k], null, k);
  assert.strictEqual(s.auxHeater, false);
});

test('vehicle block: values in the driving sample, unknown in 34/35-byte status of older firmware', () => {
  const b = P.hexToBytes(V.bleStatusV1[1].hex);
  assert.strictEqual(b.length, P.STATUS_LEN_SOLAR);
  const s = P.parseStatus(b);
  assert.strictEqual(s.rpm, 1547);
  assert.strictEqual(s.speedKmh, 31.5);
  assert.strictEqual(s.fuelLevelL, 33);
  assert.strictEqual(s.engineRunning, true);
  assert.strictEqual(s.clutchPressed, false);
  assert.strictEqual(s.brakePressed, true);
  for (const n of [34, 35]) {
    const o = P.parseStatus(b.slice(0, n));
    assert.strictEqual(o.powerW, 4989);
    assert.strictEqual(o.txDbm, n === 35 ? 10 : null);
    for (const k of ['rpm', 'speedKmh', 'fuelLevelL', 'engineRunning', 'clutchPressed', 'brakePressed']) assert.strictEqual(o[k], null, n + ' ' + k);
  }
});

test('body block: Zuheizer and every vehicle row in the driving sample, unknown in 41-byte status of older firmware', () => {
  const v = V.bleStatusV1[3];
  assert.strictEqual(v.name, 'aux_heater_driving');
  const b = P.hexToBytes(v.hex);
  const s = P.parseStatus(b);
  assert.strictEqual(s.phase, 2);
  assert.strictEqual(s.auxHeater, true);
  assert.strictEqual(s.driverDoorOpen, false);
  assert.strictEqual(s.lowBeam, true);
  assert.strictEqual(s.reverseGear, false);
  assert.strictEqual(s.cabinBlowerOn, true);
  assert.strictEqual(s.gear, 2);
  assert.strictEqual(s.rpm, 1800);
  assert.strictEqual(s.speedKmh, 25);
  const old = P.parseStatus(b.slice(0, P.STATUS_LEN_VEHICLE));
  assert.strictEqual(old.rpm, 1800);
  for (const k of ['driverDoorOpen', 'lowBeam', 'reverseGear', 'cabinBlowerOn', 'gear']) assert.strictEqual(old[k], null, k);
  assert.strictEqual(old.auxHeater, false);
  // off_idle: body known, door open, blower known off, gear none
  const o = P.parseStatus(P.hexToBytes(V.bleStatusV1[0].hex));
  assert.strictEqual(o.driverDoorOpen, true);
  assert.strictEqual(o.cabinBlowerOn, false);
  assert.strictEqual(o.gear, P.GEAR.NONE);
});

test('resultText', () => {
  assert.strictEqual(P.resultText(1), 'OK');
  assert.strictEqual(P.resultText(3), 'Nicht übernommen');
  assert.strictEqual(P.resultText(42), 'Ergebnis 42');
});

test('accepts Uint8Array and longer buffers', () => {
  const b = P.hexToBytes(V.bleStatusV1[1].hex);
  assert.strictEqual(P.parseStatus(b).powerW, 4989);
  const longer = new Uint8Array(60); longer.set(b);
  assert.strictEqual(P.parseStatus(longer).targetC, 20);
});

test('rejects wrong version and short buffer', () => {
  const b = P.hexToBytes(V.bleStatusV1[0].hex); b[0] = 2;
  assert.throws(() => P.parseStatus(new DataView(b.buffer)), /Firmware inkompatibel/);
  assert.throws(() => P.parseStatus(view(V.bleStatusV1[0].hex.slice(0, 66))), /Firmware inkompatibel/);
  assert.throws(() => P.parseStatus(new DataView(new ArrayBuffer(0))), /Firmware inkompatibel/);
});

for (const c of V.commands) {
  test('command ' + c.name, () => {
    const args = c.op === 3 ? { targetC: 20, durationMin: 120 } : undefined;
    assert.strictEqual(P.bytesToHex(P.encodeCommand(c.op, c.cmdId, args)), c.hex);
  });
}

test('climateSet clamps and encodes LE', () => {
  assert.strictEqual(P.bytesToHex(P.encodeCommand(3, 9, { targetC: 30, durationMin: 480 })), '030918e001');
  assert.strictEqual(P.bytesToHex(P.encodeCommand(3, 9, { targetC: 5, durationMin: 10 })), '03090a0a00');
  assert.throws(() => P.encodeCommand(99, 1));
});

test('result', () => {
  const r = P.parseResult(view(V.result.hex));
  assert.strictEqual(r.cmdId, V.result.cmdId);
  assert.strictEqual(r.stage, V.result.stage);
  assert.strictEqual(r.result, V.result.result);
  assert.strictEqual(r.detail, V.result.detail);
  assert.strictEqual(r.final, true);
  assert.strictEqual(r.resultText, 'OK');
  assert.strictEqual(P.parseResult(view('07010000')).final, false);
  assert.strictEqual(P.parseResult(view('07040800')).final, true);
  assert.throws(() => P.parseResult(view('0703')));
});

test('cmdId never 0 and wraps', () => {
  assert.strictEqual(P.nextCmdId(1), 2);
  assert.strictEqual(P.nextCmdId(254), 255);
  assert.strictEqual(P.nextCmdId(255), 1);
  assert.strictEqual(P.nextCmdId(0), 1);
});

test('error texts', () => {
  assert.strictEqual(P.errorText(0), 'Kein Fehler');
  assert.strictEqual(P.errorText(3), 'Heizung defekt');
  assert.strictEqual(P.errorText(6), 'Überhitzung');
  assert.strictEqual(P.errorText(8), 'Befehl nicht übernommen');
  assert.strictEqual(P.errorText(10), 'Kein Bus');
  assert.strictEqual(P.errorText(7), 'Fehler 7');
});

test('duration label', () => {
  assert.strictEqual(P.formatDuration(120), '2 h 0 min');
  assert.strictEqual(P.formatDuration(90), '1 h 30 min');
  assert.strictEqual(P.formatDuration(45), '45 min');
  assert.strictEqual(P.formatDuration(480), '8 h 0 min');
});

test('LoRa sender fallback fields', () => {
  const b = P.hexToBytes(V.bleStatusV1[1].hex);
  b[31] = 255; b[27] = 0; b[28] = 0; b[25] = 0; b[26] = 0;
  let s = P.parseStatus(new DataView(b.buffer));
  assert.strictEqual(s.linkAgeS, 255);
  assert.strictEqual(s.linkAgeSaturated, true);
  assert.strictEqual(s.durationMin, 0);
  assert.strictEqual(s.remainingMin, 0);
  b[31] = 254;
  s = P.parseStatus(new DataView(b.buffer));
  assert.strictEqual(s.linkAgeSaturated, false);
});

test('info', () => {
  const i = P.parseInfo(new DataView(Uint8Array.from([1, 1, 0, 0x76, 0x35]).buffer));
  assert.strictEqual(i.roleText, 'Sender');
  assert.strictEqual(i.transportText, 'CAN');
  assert.strictEqual(i.fw, 'v5');
});

test('parser.js has no DOM dependency', () => {
  const src = fs.readFileSync(path.join(__dirname, '..', 'parser.js'), 'utf8');
  assert.doesNotMatch(src, /\b(document|navigator|localStorage)\b/);
  assert.strictEqual(typeof globalThis.window, 'undefined');
  assert.strictEqual(typeof globalThis.document, 'undefined');
  assert.ok(P.parseStatus);
});

// ---- TX power in dBm (hand-built buffers, independent of vectors.json) ----
function statusBytes(len, txByte) {
  const b = new Uint8Array(len);
  b[0] = 1; b[10] = 0x00; b[11] = 0x80; // interior_dC = INT16_MIN
  if (len > 34) b[34] = txByte;
  return b;
}

test('encodeCommand TX_POWER valid dBm', () => {
  assert.strictEqual(P.OP.TX_POWER, 6);
  for (const d of [2, 10, 14, 20]) assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.TX_POWER, 9, { dbm: d })), [6, 9, d]);
});

test('encodeCommand TX_POWER Auto is value 0', () => {
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.TX_POWER, 9, { auto: true })), [6, 9, 0]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.TX_POWER, 9, { auto: true, dbm: 14 })), [6, 9, 0]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.TX_POWER, 9, { auto: false, dbm: 14 })), [6, 9, 14]);
});

test('encodeCommand TX_POWER rejects invalid dBm', () => {
  for (const d of [1, 21, 0, -1, 10.5, NaN, '10', Infinity, undefined, null]) assert.throws(() => P.encodeCommand(P.OP.TX_POWER, 1, { dbm: d }), String(d));
  assert.throws(() => P.encodeCommand(P.OP.TX_POWER, 1));
  assert.throws(() => P.encodeCommand(99, 1, {}));
});

test('encodeCommand keeps the old ops', () => {
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.QUERY, 4)), [5, 4]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.HEAT, 4)), [1, 4]);
});

test('parseStatus 34 bytes (old firmware): txDbm null', () => {
  assert.strictEqual(P.parseStatus(statusBytes(34)).txDbm, null);
});

test('parseStatus 35 bytes: txDbm 2..20, others null', () => {
  for (const d of [2, 10, 20]) assert.strictEqual(P.parseStatus(statusBytes(35, d)).txDbm, d);
  for (const d of [0, 1, 21, 255]) assert.strictEqual(P.parseStatus(statusBytes(35, d)).txDbm, null, String(d));
  assert.strictEqual(P.parseStatus(statusBytes(36, 14)).txDbm, 14);
});

test('parseStatus txAuto: S_BODY bit 7 of the 43-byte layout, null for shorter ones', () => {
  const b = statusBytes(43, 15);
  assert.strictEqual(P.parseStatus(b).txAuto, false);
  b[41] = 0x80;
  const s = P.parseStatus(b);
  assert.strictEqual(s.txAuto, true); assert.strictEqual(s.txDbm, 15);
  assert.strictEqual(s.auxHeater, false); assert.strictEqual(s.reverseGear, null);  // no other body flag
  assert.strictEqual(P.parseStatus(statusBytes(41, 15)).txAuto, null);
  assert.strictEqual(P.parseStatus(statusBytes(35, 15)).txAuto, null);
  assert.strictEqual(P.parseStatus(statusBytes(34)).txAuto, null);
});

test('txSettingText', () => {
  assert.strictEqual(P.txSettingText(10, true), 'Auto, gerade 10 dBm');
  assert.strictEqual(P.txSettingText(15, false), '15 dBm');
});

test('txControlState with Auto', () => {
  const a = P.txControlState(10, null, true, false, true);
  assert.ok(a.auto && a.autoChip.pressed && !a.autoChip.disabled);
  assert.ok(a.chips.every((c) => !c.pressed));  // 10 dBm is the current level but not the setting
  assert.strictEqual(a.canSet, true);           // a fixed level can be set at once, also the current one
  const f = P.txControlState(10, null, true, false, false);
  assert.ok(!f.auto && !f.autoChip.pressed && f.chips[1].pressed);
  assert.ok(P.txControlState(10, null, true, false).chips[1].pressed);  // argument omitted = fixed
  const off = P.txControlState(10, null, false, false, true);
  assert.ok(off.autoChip.disabled && !off.autoChip.pressed);
});

test('parseStatus rejects fewer than 34 bytes', () => {
  assert.throws(() => P.parseStatus(statusBytes(33)));
});

test('TX constants', () => {
  assert.deepStrictEqual([P.TX_DBM_MIN, P.TX_DBM_MAX, P.TX_DBM_DEFAULT, P.TX_DBM_LEGAL], [2, 20, 10, 10]);
});

test('txMilliwattText', () => {
  const want = { 2: '1,6', 5: '3,2', 6: '4,0', 4: '2,5', 8: '6,3', 10: '10', 12: '16', 14: '25', 16: '40', 18: '63', 20: '100' };
  for (const [d, t] of Object.entries(want)) assert.strictEqual(P.txMilliwattText(+d), t, d + ' dBm');
  assert.ok(Math.abs(P.txMilliwatt(20) - 100) < 1e-9);
});

test('txControlState', () => {
  const s = P.txControlState(10, null, true, false);
  assert.strictEqual(s.value, 10); assert.strictEqual(s.canSet, false); assert.strictEqual(s.needsConfirm, false); assert.strictEqual(s.aboveLegal, false);
  assert.deepStrictEqual(s.chips.map((c) => [c.dbm, c.pressed, c.disabled, c.needsConfirm]), [[2, false, false, false], [10, true, false, false], [20, false, false, true]]);
  const p = P.txControlState(10, 14, true, false);
  assert.strictEqual(p.value, 14); assert.strictEqual(p.canSet, true); assert.strictEqual(p.needsConfirm, true); assert.strictEqual(p.aboveLegal, true);
  assert.strictEqual(P.txControlState(10, 11, true, true).canSet, false);
  const off = P.txControlState(10, null, false, false);
  assert.ok(off.disabled && off.chips.every((c) => c.disabled && !c.pressed));
  const old = P.txControlState(null, null, true, false);
  assert.strictEqual(old.value, 10); assert.strictEqual(old.current, null); assert.ok(old.chips.every((c) => !c.pressed && !c.disabled));
  assert.strictEqual(old.canSet, true);
  assert.strictEqual(P.txControlState(20, 99, true, false).value, 20);
});

test('firmware update op 0x33: encoding and result texts', () => {
  assert.strictEqual(P.OP.UPDATE, 0x33);
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.UPDATE, 9)), [0x33, 9]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(0x33, 200, { ignored: 1 })), [0x33, 200]);
  for (const bad of [0, 9, 0x30, 0x32, 0x34, 0x40]) assert.throws(() => P.encodeCommand(bad, 1), /Unbekannter Befehl/, String(bad));
  const r = (stage, result) => P.parseResult(Uint8Array.of(1, stage, result, 0));
  assert.strictEqual(P.updateText(r(0, 0)), 'Läuft, das kann bis zu 5 Minuten dauern');
  assert.strictEqual(P.updateText(r(3, 1)), 'Installiert. Das Gerät startet in etwa 2 s neu.');
  assert.strictEqual(P.updateText(r(4, 3)), 'Schon auf dem neuesten Stand');
  assert.strictEqual(P.updateText(r(4, 5)), 'Gerät beschäftigt (Heizung läuft, ein Befehl oder eine Einrichtung ist in Arbeit)');
  assert.strictEqual(P.updateText(r(4, 4)), 'Kein eingerichtetes WLAN in Reichweite, oder keins eingerichtet (unter „Gerät einrichten“)');
  assert.strictEqual(P.updateText(r(4, 8)), 'WLAN oder Download: Zeitüberschreitung');
  assert.strictEqual(P.updateText(r(4, 9)), 'Download oder Installation fehlgeschlagen, das Gerät behält seine bisherige Firmware');
  assert.strictEqual(P.updateText(r(4, 1)), 'Fehlgeschlagen: OK', 'a code that is only special for DONE');
  assert.strictEqual(P.updateText(r(4, 200)), 'Fehlgeschlagen: Ergebnis 200');
  assert.strictEqual(P.updateText(r(3, 3)), 'Fertig: Nicht übernommen', 'DONE with another code is generic');
});

// ---- solar block (Victron SmartSolar), 53 bytes ----
function solarStatus(o) {
  o = Object.assign({ batt: 13250, pv: 87, yieldWh: 412, cur: 65, state: 4, err: 0 }, o || {});
  const b = new Uint8Array(P.STATUS_LEN_SOLAR);
  b.set(P.hexToBytes(V.bleStatusV1[1].hex));
  const dv = new DataView(b.buffer);
  dv.setUint16(43, o.batt, true); dv.setUint16(45, o.pv, true); dv.setUint16(47, o.yieldWh, true);
  dv.setInt16(49, o.cur, true); dv.setUint8(51, o.state); dv.setUint8(52, o.err);
  return b;
}

test('solar block: values of a 53-byte status', () => {
  assert.strictEqual(P.STATUS_LEN_SOLAR, 53);
  const s = P.parseStatus(solarStatus());
  assert.deepStrictEqual(Object.assign({}, s.solar), { pvW: 87, yieldWh: 412, currentA: 6.5, state: 4, stateText: 'Laden (Absorption)', error: 0 });
  assert.deepStrictEqual([s.raw.board_mV, s.raw.solarPv_W, s.raw.solarYield_Wh, s.raw.solarCurrent_dA, s.raw.solarState, s.raw.solarError], [13250, 87, 412, 65, 4, 0]);
  assert.strictEqual(s.powerW, 4989, 'the older fields stay');
  assert.strictEqual(P.parseStatus(solarStatus({ cur: -23 })).solar.currentA, -2.3);
});

test('solar block: shorter statuses give solar null', () => {
  const b = solarStatus();
  for (const n of [34, 35, 41, 43, 48, 52]) assert.strictEqual(P.parseStatus(b.slice(0, n)).solar, null, String(n));
  const fw = P.hexToBytes(V.bleStatusV1[1].hex);  // generated from the C++ codec: Victron record present
  assert.deepStrictEqual(Object.assign({}, P.parseStatus(fw).solar),
    { pvW: 87, yieldWh: 412, currentA: -3.5, state: 5, stateText: 'Erhaltungsladung (Float)', error: 0 });
  assert.strictEqual(P.parseStatus(fw.slice(0, 43)).solar, null);
  for (const i of [0, 2, 3]) assert.strictEqual(P.parseStatus(P.hexToBytes(V.bleStatusV1[i].hex)).solar, null, 'vector ' + i + ' has no Victron record');
});

test('solar block: sentinels give null, battery 0 gives no solar', () => {
  const s = P.parseStatus(solarStatus({ pv: 0xFFFF, yieldWh: 0xFFFF, cur: -32768, state: 0xFF, err: 0xFF })).solar;
  assert.deepStrictEqual(Object.assign({}, s), { pvW: null, yieldWh: null, currentA: null, state: null, stateText: null, error: null });
  assert.strictEqual(P.parseStatus(solarStatus({ batt: 0 })).solar, null);
  assert.strictEqual(P.parseStatus(solarStatus({ pv: 0 })).solar.pvW, 0, '0 W is a value, not unknown');
});

test('solar block: state texts, unlisted code and error', () => {
  const st = (n) => P.parseStatus(solarStatus({ state: n })).solar.stateText;
  assert.strictEqual(st(0), 'Aus'); assert.strictEqual(st(3), 'Laden (Bulk)'); assert.strictEqual(st(5), 'Erhaltungsladung (Float)');
  assert.strictEqual(st(252), 'Externe Steuerung');
  assert.strictEqual(st(77), 'Laderegler-Zustand 77');
  assert.strictEqual(P.parseStatus(solarStatus({ err: 2 })).solar.error, 2);
});

test('a 48-byte buffer is a valid status without solar', () => {
  const longer = new Uint8Array(48); longer.set(P.hexToBytes(V.bleStatusV1[1].hex).slice(0, 48));
  assert.strictEqual(P.parseStatus(longer).solar, null);
});

test('encodeCommand CONSOLE carries the ASCII command and rejects anything else', () => {
  const P = require('../parser.js');
  assert.deepStrictEqual(Array.from(P.encodeCommand(P.OP.CONSOLE, 9, { text: 'can wake' })), [0x37, 9, ...Buffer.from('can wake')]);
  assert.throws(() => P.encodeCommand(P.OP.CONSOLE, 9, { text: 'a;b' }));
  assert.throws(() => P.encodeCommand(P.OP.CONSOLE, 9, { text: '' }));
});
