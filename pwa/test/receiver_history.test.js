'use strict';
// Receiver history: wire format (parser.js), conversion and merge into the own history (history.js).
const test = require('node:test');
const assert = require('node:assert');
const P = require('../parser.js');
const H = require('../history.js');

const MIN = 60000, T0 = Date.UTC(2026, 0, 1, 12, 0, 0);
const hex = (s) => P.hexToBytes(s.replace(/\s+/g, ''));
const mk = (t, o) => Object.assign({ t, phase: 1, powerW: 0, fuelUsedMl: 0, coolant: 20, interior: 18, outside: 5, voltage: 12.6, climateStatus: 0, targetC: null }, o || {});
const marker = (o) => Object.assign({ valid: false, phase: 0, aggregate: false, powerW: 0, fuelUsedMl: 0, interior: null, outside: null, weight: 0, marker: true, anchor: false, anchorMs: null }, o || {});
const rrec = (o) => Object.assign({ valid: true, phase: 1, aggregate: false, powerW: 0, fuelUsedMl: 0, interior: 18, outside: 5, weight: 1 }, o || {});
const dl = (recvAt, records, n2, ageT2Ms) => ({ recvAt, records, n2: n2 || 0, ageT1Ms: 4000, ageT2Ms: ageT2Ms === undefined ? 480000 : ageT2Ms, periodT1Ms: 10000, periodT2Ms: 240000 });
const remoteOf = (t, o) => Object.assign(H.norm(mk(t, o)), { r: 1 });

// header: ver 1, cmd 9, total 3, n2 1, ageT1 4000 ms, ageT2 125000 ms, 10 s, 240 s (4-min buckets), 8 bytes
const HDR = '00 00 01 09 0300 0100 a00f0000 48e80100 0a f0 08';
// heating aggregate (raw 4, 12 ml, 21.5 C, -1.5 C, weight 6 of 12) | invalid | off, -3.2 C, outside unknown
const DATA = '01 01 1a 04 0c00 d700 4d 06   00 00 0000 0080 ff 00   09 00 0000 e0ff ff 01';
const END = '02 02 0200 0300 00';

test('OP.HISTORY_GET encodes maxAgeMin little endian', () => {
  assert.strictEqual(P.OP.HISTORY_GET, 7);
  assert.deepStrictEqual(Array.from(P.encodeCommand(7, 5, { maxAgeMin: 300 })), [7, 5, 0x2c, 0x01]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(7, 5, {})), [7, 5, 0, 0]);
  assert.deepStrictEqual(Array.from(P.encodeCommand(7, 5, { maxAgeMin: 99999 })), [7, 5, 255, 255]);
  assert.strictEqual(P.resultText(9), 'Zu wenig Speicher');
});

test('history reader reassembles header, data and end', () => {
  const r = P.createHistoryReader();
  assert.strictEqual(r.feed(hex(HDR), 1000).state, 'more');
  assert.strictEqual(r.feed(hex(DATA), 1001).state, 'more');
  assert.strictEqual(r.feed(hex(END), 1002).state, 'done');
  const d = r.result();
  assert.deepStrictEqual([d.total, d.n2, d.ageT1Ms, d.ageT2Ms, d.periodT1Ms, d.periodT2Ms, d.recvAt], [3, 1, 4000, 125000, 10000, 240000, 1000]);
  const [a, b, c] = d.records;
  assert.deepStrictEqual([a.valid, a.phase, a.aggregate, a.powerRaw, a.fuelUsedMl, a.interior, a.outside, a.weight], [true, 2, true, 4, 12, 21.5, -1.5, 6]);
  assert.strictEqual(a.powerW, 83);
  assert.strictEqual(b.valid, false);
  assert.deepStrictEqual([c.valid, c.phase, c.interior, c.outside], [true, 1, -3.2, null]);
});

test('history reader detects lost, reordered and cut-short data', () => {
  let r = P.createHistoryReader();
  r.feed(hex(HDR), 0);
  assert.strictEqual(r.feed(hex('01 02 ' + DATA.slice(6)), 0).state, 'error');     // sequence gap
  r = P.createHistoryReader(); r.feed(hex(HDR), 0); r.feed(hex(DATA), 0);
  assert.strictEqual(r.feed(hex('02 02 0200 0200 00'), 0).state, 'error');          // wrong record count
  r = P.createHistoryReader(); r.feed(hex(HDR), 0); r.feed(hex(DATA), 0);
  assert.strictEqual(r.feed(hex('02 02 0200 0300 01'), 0).state, 'error');          // end says cut short
  r = P.createHistoryReader();
  assert.strictEqual(r.feed(hex(DATA), 0).state, 'error');                          // data before the header
  r = P.createHistoryReader();
  assert.strictEqual(r.feed(hex(HDR.replace('00 00 01', '00 00 03')), 0).state, 'error'); // unknown format version
  r = P.createHistoryReader(); r.feed(hex(HDR), 0);
  assert.strictEqual(r.feed(hex('01 01 aabb'), 0).state, 'error');                  // partial record
});

test('fromReceiver: times from the age, g at the start and after invalid slots, other fields null', () => {
  const NOW = T0 + 10 * MIN;
  const s = H.fromReceiver(dl(NOW, [rrec(), rrec(), rrec({ valid: false }), rrec({ interior: null }), rrec({ phase: 2, powerW: 80, fuelUsedMl: 5 })]));
  assert.strictEqual(s.length, 4);
  assert.strictEqual(s[3].t, NOW - 4000);          // newest: age 4 s, spacing 10 s
  assert.strictEqual(s[2].t, NOW - 14000);
  assert.strictEqual(s[0].t, NOW - 44000);
  assert.deepStrictEqual(s.map((x) => x.g), [1, 0, 1, 0]);
  assert.strictEqual(s[2].interior, null);
  assert.strictEqual(s[3].powerW, 80);
  ['coolant', 'voltage', 'climateStatus', 'targetC'].forEach((k) => assert.strictEqual(s[0][k], null));
  assert.ok(s.every((x) => x.r === 1));
});

test('fromReceiver: tier 2 buckets are centred, weight becomes n, unknown phase hides power', () => {
  const NOW = T0 + 60 * MIN;
  const s = H.fromReceiver(dl(NOW, [rrec({ aggregate: true, weight: 24 }), rrec({ aggregate: true, weight: 24, phase: 0, powerW: 50, fuelUsedMl: 9 }), rrec()], 2));
  assert.strictEqual(s[1].t, NOW - 480000 + 115000);  // bucket began 480 s ago, centre = start + (240 s - 10 s) / 2
  assert.strictEqual(s[0].t, s[1].t - 240000);
  assert.strictEqual(s[0].n, 24);
  assert.deepStrictEqual([s[0].p, s[2].p], [240000, 10000]);  // period of the tier
  const h = H.create();  // 4-min buckets are further apart than GAP_MS, the tier period keeps them one line
  assert.strictEqual(h.fill(s.slice(0, 2), NOW), 2);
  assert.deepStrictEqual(h.samples().map((x) => x.g), [1, 0]);
  assert.strictEqual(s[1].powerW, null);
  assert.strictEqual(s[1].fuelUsedMl, null);
});

test('fill puts receiver samples only into gaps, never over own samples', () => {
  const h = H.create(), NOW = T0 + 60 * MIN;
  for (let t = T0; t <= T0 + 10 * MIN; t += 5000) h.add(mk(t, { g: t === T0 ? 1 : 0 }));
  for (let t = T0 + 40 * MIN; t <= NOW; t += 5000) h.add(mk(t, { g: t === T0 + 40 * MIN ? 1 : 0 }));
  const ownCount = h.size();
  const remote = [];
  for (let t = T0; t <= NOW; t += 10000) remote.push(remoteOf(t, { interior: 99 }));
  const n = h.fill(remote, NOW);
  assert.ok(n > 0 && n < remote.length);
  assert.strictEqual(h.size(), ownCount + n);
  const all = h.samples();
  assert.ok(all.every((s, i) => i === 0 || s.t > all[i - 1].t), 'strictly ordered');
  const own = all.filter((s) => !s.r), rem = all.filter((s) => s.r);
  assert.strictEqual(own.length, ownCount);
  assert.ok(rem.every((s) => s.t > T0 + 10 * MIN && s.t < T0 + 40 * MIN), 'only inside the gap');
  assert.ok(own.every((s) => s.interior === 18), 'own values untouched');
  assert.strictEqual(h.remoteCount(), n);
  assert.strictEqual(h.fill(remote, NOW), 0);   // the same download again adds nothing
});

test('fill: empty history, before the first own sample; old and future samples are ignored', () => {
  const NOW = T0 + 30 * MIN;
  const remote = [10, 20, 30].map((m) => remoteOf(NOW - m * MIN));
  remote.push(remoteOf(NOW - 31 * 24 * 3600000), remoteOf(NOW + 5 * MIN));
  let h = H.create();
  assert.strictEqual(h.fill(remote, NOW), 3);
  h = H.create();
  h.add(mk(NOW - 5 * MIN, { g: 1 }));
  assert.strictEqual(h.fill(remote.slice(0, 3), NOW), 3);
  assert.strictEqual(h.samples()[h.size() - 1].r, 0);
});

test('gap flags: no g between receiver data and an own sample right after it, g when they are far apart', () => {
  const NOW = T0 + 60 * MIN, h = H.create();
  h.add(mk(NOW - 1000, { g: 1 }));
  h.fill(H.fromReceiver(dl(NOW, [rrec(), rrec(), rrec()])), NOW);   // newest receiver sample 4 s old
  assert.deepStrictEqual(h.samples().map((x) => x.g), [1, 0, 0, 0]);
  const h2 = H.create();
  h2.add(mk(NOW, { g: 1 }));
  h2.fill(H.fromReceiver(dl(NOW - 10 * MIN, [rrec(), rrec()])), NOW);
  assert.deepStrictEqual(h2.samples().map((x) => x.g), [1, 0, 1]);
});

test('receiver samples survive rows(), load() and compact(); r only when every merged sample has it', () => {
  const NOW = T0 + 5 * 3600000, h = H.create(), rem = [];
  for (let t = NOW - 4 * 3600000; t < NOW - 3 * 3600000; t += 10000) rem.push(remoteOf(t));
  h.fill(rem, NOW);
  h.compact(NOW);
  assert.ok(h.size() < 100 && h.remoteCount() === h.size());
  const h2 = H.create();
  h2.load(h.rows());
  assert.strictEqual(h2.remoteCount(), h.remoteCount());
  assert.strictEqual(H.merge([remoteOf(T0), H.norm(mk(T0 + 1000))]).r, 0);
});

test('line breaks follow the tier period of receiver samples; own 5 s samples keep GAP_MS', () => {
  assert.strictEqual(H.gapLimit({ t: 0 }, { t: 1 }), H.GAP_MS);
  assert.strictEqual(H.gapLimit({ t: 0, p: 240000 }, { t: 1 }), 2.5 * 240000);
  assert.strictEqual(H.gapLimit({ t: 0, p: 10000 }, { t: 1, p: 10000 }), H.GAP_MS);
  const NOW = T0 + 24 * 3600000, recs = [];
  for (let i = 0; i < 20; i++) recs.push(rrec({ aggregate: true, weight: 24 }));
  for (let i = 0; i < 6; i++) recs.push(rrec());
  // the newest bucket ends right before the oldest tier-1 slot: its start is ageT1 + 6 * 10 s + 240 s - 10 s old
  const d = Object.assign(dl(NOW, recs, 20), { ageT2Ms: 4000 + 60000 + 230000 });
  const h = H.create();
  assert.strictEqual(h.fill(H.fromReceiver(d), NOW), 26);
  // one line from the first bucket to the newest tier-1 sample (bucket centre -> first tier-1 slot: 125 s)
  assert.deepStrictEqual(h.samples().map((x) => x.g), [1].concat(new Array(25).fill(0)));
  // a real hole in the buckets still breaks the line: 3 periods without a record
  const holed = H.fromReceiver(Object.assign(dl(NOW, recs.slice(0, 4), 4), { ageT2Ms: 40 * MIN }));
  holed[2].t += 2 * 240000; holed[3].t += 2 * 240000;
  const h2 = H.create();
  h2.fill(holed, NOW);
  assert.deepStrictEqual(h2.samples().map((x) => x.g), [1, 0, 1, 0]);
  // own samples (no p): 160 s silence is a gap, as before
  const h3 = H.create();
  h3.add(mk(T0, { g: 1 })); h3.add(mk(T0 + 160000));
  assert.strictEqual(h3.lastGapStart(), T0);
  // heating bands do not break between 4-min buckets
  const heat = H.fromReceiver(dl(NOW, [rrec({ phase: 2, aggregate: true, weight: 24 }), rrec({ phase: 2, aggregate: true, weight: 24 }), rrec({ phase: 1, aggregate: true, weight: 24 })], 3));
  assert.deepStrictEqual(H.bands(heat), [[heat[0].t, heat[2].t]]);
});

test('the tier period survives rows() / load() and merge; old rows without it still load', () => {
  const s = H.norm(mk(T0, { r: 1, p: 240000 }));
  assert.strictEqual(H.unpack(JSON.parse(JSON.stringify(H.pack(s)))).p, 240000);
  assert.strictEqual(H.unpack(H.pack(H.norm(mk(T0)))).p, undefined);
  const old = H.pack(H.norm(mk(T0))).slice(0, -1);  // row written by an older PWA version
  assert.strictEqual(H.unpack(old).p, undefined);
  assert.strictEqual(H.merge([H.norm(mk(T0, { r: 1, p: 10000 })), H.norm(mk(T0 + 1, { r: 1, p: 240000 }))]).p, 240000);
});

test('OP.TIME_SET encodes the epoch little endian', () => {
  assert.strictEqual(P.OP.TIME_SET, 8);
  assert.deepStrictEqual(Array.from(P.encodeCommand(8, 3, { epochS: 0x6A1B2C3D })), [8, 3, 0x3D, 0x2C, 0x1B, 0x6A]);
});

test('history reader accepts version 2 and parses markers and anchors', () => {
  const r = P.createHistoryReader();
  // v2 header, 2 flash records (RunStart, Anchor 0x6A1B2C3D), 0 tier 1
  assert.strictEqual(r.feed(hex('00 00 02 09 0200 0200 a00f0000 ffffffff 0a f0 08'), 0).state, 'more');
  assert.strictEqual(r.feed(hex('01 01 20 00 0000 0000 ff 00   60 00 3d2c 1b6a ff 00'), 0).state, 'more');
  assert.strictEqual(r.feed(hex('02 02 0200 0200 00'), 0).state, 'done');
  const [a, b] = r.result().records;
  assert.deepStrictEqual([a.marker, a.anchor, a.valid], [true, false, false]);
  assert.deepStrictEqual([b.marker, b.anchor, b.anchorMs], [true, true, 0x6A1B2C3D * 1000]);
  assert.strictEqual(r.result().ageT2Ms, 0xFFFFFFFF);
});

test('fromReceiver: earlier runs are dated by their anchors, an undated run is left out', () => {
  const NOW = T0 + 600 * MIN, E = 1700000000000;
  const b = (o) => rrec(Object.assign({ aggregate: true, weight: 24 }, o));
  const recs = [
    marker(), b({ interior: 10 }), marker({ anchor: true, anchorMs: E + 240000 }), b({ interior: 11 }), b({ interior: 12 }),  // run 1: anchor says bucket 1 starts at E + 4 min
    marker(), b({ interior: 20 }), b({ interior: 21 }),                                                                        // run 2 without anchor
    marker(), b({ interior: 30 }), b({ interior: 31 }), rrec({ interior: 40 })                                                 // current run
  ];
  const s = H.fromReceiver(dl(NOW, recs, 11, 480000));
  assert.deepStrictEqual(s.map((x) => x.interior), [10, 11, 12, 30, 31, 40]);
  assert.strictEqual(s[0].t, E + 115000);
  assert.strictEqual(s[1].t, E + 240000 + 115000);
  assert.strictEqual(s[2].t, s[1].t + 240000);
  assert.strictEqual(s[4].t, NOW - 480000 + 115000);   // newest bucket of the current run: ageT2
  assert.strictEqual(s[3].t, s[4].t - 240000);
  assert.deepStrictEqual(s.map((x) => x.g), [1, 0, 0, 1, 0, 0]);  // run 2 was dropped and the current run starts a new line
});

test('fromReceiver: no bucket of the current run in the stream', () => {
  const NOW = T0 + 60 * MIN;
  const s = H.fromReceiver(dl(NOW, [marker(), rrec({ aggregate: true, interior: 5 }), marker(), rrec()], 3, 0xFFFFFFFF));
  assert.strictEqual(s.length, 1);
  assert.strictEqual(s[0].interior, 18);  // only the tier-1 record: the first run has no anchor
});

test('trip list: parse, sequence check and end marker', () => {
  const trip = (id, s, e, k0, k1, fl) => {
    const b = Buffer.alloc(19);
    b.writeUInt32LE(id, 0); b.writeUInt32LE(s, 4); b.writeUInt32LE(e, 8);
    b.writeUIntLE(k0, 12, 3); b.writeUIntLE(k1, 15, 3); b[18] = fl;
    return b;
  };
  const chunk = (seq, ...ts) => Buffer.concat([Buffer.from([3, seq]), ...ts]);
  const r = P.createTripReader();
  const t1 = trip(7, 1750000000, 1750002400, 296314, 296356, 4);
  const t2 = trip(8, 0, 0, 296400, 0xFFFFFF, 1 | 2);
  assert.strictEqual(r.feed(chunk(0, t1, t2)).state, 'more');
  assert.strictEqual(r.feed(hex('02 01 0100 0200 00')).state, 'done');
  const [a, b] = r.result();
  assert.deepStrictEqual([a.id, a.start, a.end, a.startKm, a.endKm, a.km, a.dated, a.open], [7, 1750000000000, 1750002400000, 296314, 296356, 42, true, false]);
  assert.deepStrictEqual([b.id, b.start, b.end, b.endKm, b.km, b.dated, b.open, b.guess], [8, null, null, null, null, false, true, true]);
  const h = P.parseTrip(new DataView(trip(9, 0, 0, 1, 2, 8 | 16).buffer.slice(0, 19)), 0);
  assert.deepStrictEqual([h.startHome, h.endHome, a.startHome, a.endHome], [true, true, false, false]);
  const bad = P.createTripReader();
  assert.strictEqual(bad.feed(chunk(1, t1)).state, 'error');                       // sequence gap
  const short = P.createTripReader(); short.feed(chunk(0, t1));
  assert.strictEqual(short.feed(hex('02 01 0100 0200 00')).state, 'error');        // wrong count
  assert.deepStrictEqual(Array.from(P.encodeCommand(0x20, 6)), [0x20, 6]);
});
