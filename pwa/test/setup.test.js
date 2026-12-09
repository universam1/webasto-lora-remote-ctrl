'use strict';
const test = require('node:test');
const assert = require('node:assert');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const nodeCrypto = require('node:crypto');
const B = require('../blecrypto.js');
const S = require('../setup.js');

const hex = (u) => Buffer.from(u).toString('hex');
const bytes = (...a) => Uint8Array.from(a);
const str = (s) => [s.length, ...Buffer.from(s, 'utf8')];
const CODE = 'ABCDEFGHJK';
// Python: hashlib.pbkdf2_hmac('sha256', b'ABCDEFGHJK', b'webasto-prov-v1', 4000, 32).hex()
const KP_REF = 'cfcbb69767685ba4426fa11678116b994e4202fb7deda1828ceb8288977a546b';

test('provisioning key matches the hashlib reference and differs from K', async () => {
  assert.strictEqual(hex(await B.deriveProvKey(CODE)), KP_REF);
  assert.strictEqual(B.C.PROV_ITER, 4000);
  assert.strictEqual(B.C.PROV_SALT, 'webasto-prov-v1');
  assert.notStrictEqual(hex(await B.deriveProvKey('ABCDEFGHJL')), KP_REF);
});

test('code normalisation and validation', () => {
  assert.strictEqual(S.normalizeCode(' abcd efgh\tjk\n'), CODE);
  assert.ok(S.validCode('abcdefghjk'));
  assert.ok(S.validCode('A B C D E 2 3 4 5 6'));
  assert.ok(!S.validCode('ABCDEFGHJ'), '9 characters');
  assert.ok(!S.validCode('ABCDEFGHJKL'), '11 characters');
  for (const bad of ['0', '1', 'I', 'O']) assert.ok(!S.validCode('ABCDEFGHJ' + bad), bad);
  assert.ok(!S.validCode(''));
  assert.ok(!S.validCode(null));
  assert.strictEqual(S.CODE_LEN, 10);
});

// Python: hashlib.pbkdf2_hmac('sha256', b'ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2', b'webasto-lora-v1', 600000, 16).hex()
const LORA_REF = 'a63f721171576e80ded3e1ab7761c3da';
test('LoRa key comes from the passphrase with its own salt, the BLE key stays as before', async () => {
  const pass = 'ABCDE-FGHJK-LMNPQ-RSTUV-WXYZ2';
  assert.strictEqual(B.C.LORA_ITER, 600000);
  assert.strictEqual(B.C.LORA_SALT, 'webasto-lora-v1');
  const lora = await B.deriveLoraKey(pass);
  assert.strictEqual(lora.length, 16);
  assert.strictEqual(hex(lora), LORA_REF);
  assert.notStrictEqual(hex(lora), hex((await B.deriveKey(pass)).slice(0, 16)), 'independent of the BLE key');
  assert.strictEqual(hex(await B.deriveLoraKey(pass)), hex(lora), 'deterministic');
  assert.notStrictEqual(hex(await B.deriveLoraKey(pass + 'x')), hex(lora));
});

test('random passphrase: 24 characters of the code alphabet, different every time', () => {
  const a = B.randomPassphrase(), b = B.randomPassphrase();
  assert.match(a, /^[A-HJ-NP-Z2-9]{24}$/);
  assert.ok(a.length >= B.C.MIN_PASSPHRASE);
  assert.notStrictEqual(a, b);
});

test('command builders for SET, CLEAR and COMMIT', () => {
  assert.deepStrictEqual(Array.from(S.buildClear(7)), [0x31, 7]);
  assert.deepStrictEqual(Array.from(S.buildCommit(8)), [0x32, 8]);
  const lora = Uint8Array.from({ length: 16 }, (_, i) => i);
  assert.deepStrictEqual(Array.from(S.buildSet(3, S.TYPE.LORA, lora)), [0x30, 3, 1, ...lora]);
  const ble = Uint8Array.from({ length: 32 }, (_, i) => 0xff - i);
  assert.deepStrictEqual(Array.from(S.buildSet(4, S.TYPE.BLE, ble)), [0x30, 4, 2, ...ble]);
  assert.strictEqual(S.OP.SET, 0x30); assert.strictEqual(S.OP.CLEAR, 0x31); assert.strictEqual(S.OP.COMMIT, 0x32);
  assert.deepStrictEqual([S.TYPE.LORA, S.TYPE.BLE, S.TYPE.WIFI, S.TYPE.MQTT], [1, 2, 3, 4]);
});

test('SET length rules and command id', () => {
  assert.throws(() => S.buildSet(1, S.TYPE.LORA, new Uint8Array(15)));
  assert.throws(() => S.buildSet(1, S.TYPE.LORA, new Uint8Array(17)));
  assert.throws(() => S.buildSet(1, S.TYPE.BLE, new Uint8Array(16)));
  assert.throws(() => S.buildSet(1, S.TYPE.BLE, new Uint8Array(33)));
  assert.throws(() => S.buildSet(1, 5, new Uint8Array(1)));
  assert.throws(() => S.buildSet(1, 0, new Uint8Array(1)));
  assert.throws(() => S.buildClear(0));
  assert.throws(() => S.buildCommit(256));
});

test('payload limit of one command is 224 bytes', () => {
  assert.strictEqual(S.encodeCommand(S.OP.SET, 1, new Uint8Array(222)).length, 224);
  assert.throws(() => S.encodeCommand(S.OP.SET, 1, new Uint8Array(223)));
  // The largest WiFi slot: 1 + 5 length bytes... = slot + (1+32) + (1+64) + (1+64) + (1+32) = 197 payload
  const w = { ssid: 'a'.repeat(32), user: 'b'.repeat(64), password: 'c'.repeat(64), anonymousId: 'd'.repeat(32) };
  const p = S.encodeWifiSlot(0, w);
  assert.strictEqual(p.length, 1 + 33 + 65 + 65 + 33);
  assert.strictEqual(S.buildSet(1, S.TYPE.WIFI, p).length, 2 + 1 + p.length);
  assert.ok(S.buildSet(1, S.TYPE.WIFI, p).length <= S.MAX_CMD);
  const m = S.encodeMqtt({ port: 8883, broker: 'x'.repeat(64), user: 'u'.repeat(64), password: 'p'.repeat(64) });
  assert.ok(S.buildSet(1, S.TYPE.MQTT, m).length <= S.MAX_CMD);
});

test('WiFi slot encoding, exact bytes', () => {
  assert.deepStrictEqual(Array.from(S.encodeWifiSlot(0, { ssid: 'Corp', user: 'bob', password: 'pw', anonymousId: 'anon' })),
    [0, ...str('Corp'), ...str('bob'), ...str('pw'), ...str('anon')]);
  // slots 1 and 2 are PSK: user and anonymousId are forced empty
  assert.deepStrictEqual(Array.from(S.encodeWifiSlot(1, { ssid: 'Home', user: 'ignored', password: 'secret12', anonymousId: 'ignored' })),
    [1, ...str('Home'), 0, ...str('secret12'), 0]);
  assert.deepStrictEqual(Array.from(S.encodeWifiSlot(2, { ssid: 'Van', password: '' })), [2, ...str('Van'), 0, 0, 0]);
  // empty ssid disables a slot
  assert.deepStrictEqual(Array.from(S.encodeWifiSlot(1, { ssid: '' })), [1, 0, 0, 0, 0]);
  assert.throws(() => S.encodeWifiSlot(3, { ssid: 'x' }));
  assert.throws(() => S.encodeWifiSlot(-1, { ssid: 'x' }));
});

test('strings count UTF-8 bytes, not characters', () => {
  assert.strictEqual(S.utf8Len('ä'), 2);
  assert.strictEqual(S.utf8Len('€'), 3);
  assert.deepStrictEqual(Array.from(S.encodeString('Bär', 32)), [4, 0x42, 0xc3, 0xa4, 0x72]);
  assert.ok(S.encodeString('ä'.repeat(16), 32));
  assert.throws(() => S.encodeString('ä'.repeat(17), 32), 'ssid of 34 bytes');
  assert.throws(() => S.encodeWifiSlot(1, { ssid: 'ä'.repeat(17) }));
  assert.throws(() => S.encodeWifiSlot(1, { ssid: 'x', password: 'a'.repeat(65) }));
  assert.throws(() => S.encodeWifiSlot(0, { ssid: 'x', user: 'a'.repeat(65), password: '' }));
  assert.throws(() => S.encodeWifiSlot(0, { ssid: 'x', anonymousId: 'a'.repeat(33) }));
});

test('MQTT encoding, exact bytes', () => {
  assert.deepStrictEqual(Array.from(S.encodeMqtt({ port: 1883, broker: 'mq.local', user: 'ha', password: 'pw' })),
    [0x5b, 0x07, ...str('mq.local'), ...str('ha'), ...str('pw')]);
  assert.deepStrictEqual(Array.from(S.encodeMqtt({ port: '8883', broker: 'b', user: '', password: '' })), [0xb3, 0x22, ...str('b'), 0, 0]);
  assert.deepStrictEqual(Array.from(S.encodeMqtt({ port: 65535, broker: 'b' })), [0xff, 0xff, 1, 0x62, 0, 0]);
  assert.deepStrictEqual(Array.from(S.encodeMqtt({ port: 1, broker: 'b' })), [1, 0, 1, 0x62, 0, 0]);
  for (const port of [0, -1, 65536, 1.5, 'x', '', null, undefined, NaN]) assert.throws(() => S.encodeMqtt({ port, broker: 'b' }), 'port ' + port);
  assert.throws(() => S.encodeMqtt({ port: 1883, broker: '' }));
  assert.throws(() => S.encodeMqtt({ port: 1883, broker: 'x'.repeat(65) }));
  assert.throws(() => S.encodeMqtt({ port: 1883, broker: 'b', user: 'u'.repeat(65) }));
  assert.throws(() => S.encodeMqtt({ port: 1883, broker: 'b', password: 'p'.repeat(65) }));
});

const LORA_KEY = Uint8Array.from({ length: 16 }, (_, i) => i + 1);
const form = (o) => Object.assign({ code: CODE, bleKey: null, loraKey: null, wifi: [{}, {}, {}], mqtt: {} }, o);
const fields = (f) => S.validate(f).map((e) => e.field);

test('validation of the whole form', () => {
  assert.deepStrictEqual(fields(form({})), ['none']);
  assert.deepStrictEqual(fields(form({ code: 'ABC', loraKey: LORA_KEY })), ['code']);
  assert.deepStrictEqual(fields(form({ loraKey: LORA_KEY })), []);
  assert.deepStrictEqual(fields(form({ bleKey: new Uint8Array(32).fill(1) })), [], 'a stored key alone is something to send');
  assert.deepStrictEqual(fields(form({ code: '', loraKey: LORA_KEY })), ['code'], 'everything else can be valid without the code');
  assert.deepStrictEqual(fields(form({ code: '' })), ['none', 'code'], 'the code is reported last');
  assert.match(S.codeErrors('abc')[0].text, /3 von 10/);
  assert.match(S.codeErrors('ABCDEFGHJ1')[0].text, /ungültig sind 1/);
  assert.deepStrictEqual(S.codeErrors('abcde-fghjk'), [], 'case and a dash do not matter');
  // WiFi
  assert.deepStrictEqual(fields(form({ wifi: [{}, { password: 'x' }, {}] })), ['ssid1']);
  assert.deepStrictEqual(fields(form({ wifi: [{ ssid: 'Corp', user: 'u', password: 'p' }, {}, {}] })), []);
  assert.deepStrictEqual(fields(form({ wifi: [{ ssid: 'Corp', password: 'p' }, {}, {}] })), [], 'the device accepts an empty user');
  assert.deepStrictEqual(fields(form({ wifi: [{}, { ssid: 'ä'.repeat(17) }, {}] })), ['ssid1']);
  assert.deepStrictEqual(fields(form({ wifi: [{}, {}, { ssid: 'x', password: 'ä'.repeat(33) }] })), ['pass2']);
  assert.deepStrictEqual(fields(form({ wifi: [{ ssid: 'c', user: 'ä'.repeat(33), password: '' }, {}, {}] })), ['user0']);
  assert.deepStrictEqual(fields(form({ wifi: [{ ssid: 'c', user: 'u', anonymousId: 'ä'.repeat(17) }, {}, {}] })), ['anon0']);
  // MQTT
  assert.deepStrictEqual(fields(form({ mqtt: { broker: 'b', port: '1883' } })), []);
  assert.deepStrictEqual(fields(form({ mqtt: { broker: 'b', port: '0' } })), ['port']);
  assert.deepStrictEqual(fields(form({ mqtt: { broker: 'b', port: '70000' } })), ['port']);
  assert.deepStrictEqual(fields(form({ mqtt: { user: 'u' } })), ['broker']);
  assert.deepStrictEqual(fields(form({ mqtt: { broker: 'x'.repeat(65), port: '1' } })), ['broker']);
  assert.deepStrictEqual(fields(form({ mqtt: { broker: 'b', port: '1', password: 'ä'.repeat(33) } })), ['mpass']);
});

test('steps per role', async () => {
  const f = form({
    loraKey: LORA_KEY, wifi: [{ ssid: 'Corp', user: 'u', password: 'p', anonymousId: 'a' }, {}, { ssid: 'Van', password: 'pppppppp' }],
    mqtt: { broker: 'b', port: '1883' }
  });
  const k = new Uint8Array(32).fill(7);
  const rx = S.buildSteps(f, 0, k);
  assert.deepStrictEqual(rx.steps.map((s) => s.type), [1, 3, 3, 4, 2]);
  assert.strictEqual(rx.skipped, false);
  assert.strictEqual(rx.steps[1].payload[0], 0); assert.strictEqual(rx.steps[2].payload[0], 2);
  const tx = S.buildSteps(f, 1, k);
  assert.deepStrictEqual(tx.steps.map((s) => s.type), [1, 3, 3, 2], 'the sender keeps the WLAN slots (firmware update), MQTT is skipped');
  assert.strictEqual(tx.steps[1].payload[0], 0); assert.strictEqual(tx.steps[2].payload[0], 2);
  assert.strictEqual(tx.skipped, true);
  const txNoMqtt = S.buildSteps(form({ wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}] }), 1, null);
  assert.deepStrictEqual(txNoMqtt.steps.map((s) => s.type), [3]);
  assert.strictEqual(txNoMqtt.skipped, false, 'nothing was skipped without MQTT input');
  assert.deepStrictEqual(S.buildSteps(form({}), 0, null).steps, []);
});

// ---------- the flow against a fake device (server end on node:crypto) ----------
function fakeServer(k, role) {
  const sn = nodeCrypto.randomBytes(16);
  const lab = (l, cn) => nodeCrypto.createHmac('sha256', Buffer.from(k)).update(Buffer.concat([Buffer.from(l), Buffer.from(cn), sn])).digest();
  let cn = null, sk = null, tx = 0, rx = 0;
  const iv = (dir, ctr) => { const b = Buffer.alloc(12); b[0] = dir; b.writeUInt32LE(ctr, 8); return b; };
  const seal = (chr, pt) => {
    const ctr = ++tx, c = nodeCrypto.createCipheriv('aes-128-gcm', sk, iv(0x53, ctr));
    c.setAAD(Buffer.of(chr));
    const head = Buffer.alloc(4); head.writeUInt32LE(ctr, 0);
    return Buffer.concat([head, c.update(Buffer.from(pt)), c.final(), c.getAuthTag()]);
  };
  const open = (chr, f) => {
    f = Buffer.from(f); const ctr = f.readUInt32LE(0);
    if (!(ctr > rx)) return null;
    const d = nodeCrypto.createDecipheriv('aes-128-gcm', sk, iv(0x43, ctr));
    d.setAAD(Buffer.of(chr)); d.setAuthTag(f.subarray(f.length - 16));
    try { const pt = Buffer.concat([d.update(f.subarray(4, f.length - 16)), d.final()]); rx = ctr; return pt; } catch (e) { return null; }
  };
  return {
    role, commands: [],
    hello(m) { cn = Buffer.from(m.slice(1)); return Buffer.concat([Buffer.of(2), sn, lab('WBS2', cn).subarray(0, 16)]); },
    proof(m) {
      if (!lab('WBC2', cn).subarray(0, 16).equals(Buffer.from(m.slice(1)))) return Buffer.of(5);
      sk = lab('WBK2', cn).subarray(0, 16);
      return Buffer.concat([Buffer.of(4), seal(2, [1, role, role === 1 ? 2 : 0, ...Buffer.from('1.2.3')])]);
    },
    command(f) { const pt = open(4, f); return pt && Array.from(pt); },
    result(id, stage, res) { return seal(5, [id, stage, res, 0]); }
  };
}

// Loads ble.js and setup.js in a vm with a fake Web Bluetooth. opts.key is the key the device accepts,
// opts.answer(cmd) decides the reply: undefined = DONE/Ok, a number = FAILED with that result, 'drop' = link drops without a result.
function loadBle(opts) {
  const root = path.join(__dirname, '..');
  const log = { storage: [], timers: 0, delays: [], gattConnects: 0, subscribed: [], requestDevice: 0 };
  const store = {};
  const server = fakeServer(opts.key, opts.role === undefined ? 0 : opts.role);
  const listeners = new Map();
  const mk = (name) => {
    const ev = new Map();
    return {
      name, value: null,
      addEventListener(t, f) { if (!ev.has(t)) ev.set(t, []); ev.get(t).push(f); },
      removeEventListener(t, f) { if (ev.has(t)) ev.set(t, ev.get(t).filter((x) => x !== f)); },
      fire(v) { this.value = new DataView(Uint8Array.from(v).buffer); (ev.get('characteristicvaluechanged') || []).forEach((f) => f({ target: this })); },
      startNotifications() { log.subscribed.push(name); return Promise.resolve(); },
      readValue() { return Promise.resolve(new DataView(Uint8Array.of(2).buffer)); },
      writeValueWithResponse() { return Promise.resolve(); }
    };
  };
  const chr = { info: mk('info'), status: mk('status'), command: mk('command'), result: mk('result'), history: mk('history'), auth: mk('auth') };
  chr.auth.writeValueWithResponse = (v) => {
    const m = Buffer.from(v);
    const reply = m[0] === 1 ? server.hello(m) : server.proof(m);
    setImmediate(() => chr.auth.fire(reply));
    return Promise.resolve();
  };
  chr.command.writeValueWithResponse = (v) => {
    const cmd = server.command(v);
    if (!cmd) return Promise.resolve();
    server.commands.push(cmd);
    const a = opts.answer ? opts.answer(cmd) : undefined;
    const script = opts.results ? opts.results(cmd) : null; // [[stage, result], ...] fired in order, replaces the default answer
    setImmediate(() => {
      if (script) { script.forEach((x) => chr.result.fire(server.result(cmd[1], x[0], x[1]))); return; }
      if (a === 'drop') { gatt.connected = false; dev.fire('gattserverdisconnected'); return; }
      if (typeof a === 'number') chr.result.fire(server.result(cmd[1], 4, a));
      else {
        chr.result.fire(server.result(cmd[1], 3, 1));
        if (cmd[0] === 0x32 || cmd[0] === 0x35) setTimeout(() => { gatt.connected = false; dev.fire('gattserverdisconnected'); }, 40); // reboot 1.5 s later on the device
      }
    });
    return Promise.resolve();
  };
  const svc = { getCharacteristic: (u) => { const n = Object.keys(chr).find((k) => u.startsWith('7e5a000' + ({ info: 2, status: 3, command: 4, result: 5, history: 6, auth: 7 })[k])); return n ? Promise.resolve(chr[n]) : Promise.reject(new Error('no ' + u)); } };
  const gatt = { connected: false, connect() { log.gattConnects++; gatt.connected = true; return Promise.resolve({ getPrimaryService: () => Promise.resolve(svc) }); }, disconnect() { gatt.connected = false; } };
  const devEv = new Map();
  const dev = {
    id: 'dev1', name: 'Webasto-RX-0001', gatt,
    addEventListener(t, f) { if (!devEv.has(t)) devEv.set(t, []); devEv.get(t).push(f); },
    removeEventListener(t, f) { if (devEv.has(t)) devEv.set(t, devEv.get(t).filter((x) => x !== f)); },
    fire(t) { (devEv.get(t) || []).forEach((f) => f({})); }
  };
  const ctx = vm.createContext({
    console, Promise, Uint8Array, DataView, ArrayBuffer, Error, Math, Date, JSON, Array, Object, String, Number, RegExp, Map, Set, TextEncoder, TextDecoder,
    crypto: nodeCrypto.webcrypto, setImmediate,
    setTimeout: (f, ms) => { log.timers++; log.delays.push(ms); return setTimeout(f, ms); }, clearTimeout,
    localStorage: {
      getItem: (k) => { log.storage.push(['get', k]); return k in store ? store[k] : null; },
      setItem: (k, v) => { log.storage.push(['set', k]); store[k] = String(v); },
      removeItem: (k) => { log.storage.push(['remove', k]); delete store[k]; }
    },
    navigator: { bluetooth: { requestDevice: () => { log.requestDevice++; return opts.cancel ? Promise.reject(Object.assign(new Error('x'), { name: 'NotFoundError' })) : Promise.resolve(dev); } } }
  });
  ctx.self = ctx; ctx.window = ctx; ctx.globalThis = ctx;
  ['i18n.js', 'parser.js', 'blecrypto.js', 'setup.js', 'ble.js'].forEach((f) => vm.runInContext(fs.readFileSync(path.join(root, f), 'utf8'), ctx, { filename: f }));
  return { ctx, log, server, store, dev, gatt };
}

test('provisioning connection uses Kp and leaves the normal key and state alone', async () => {
  const kp = await B.deriveProvKey(CODE);
  const h = loadBle({ key: kp });
  const ble = h.ctx.Ble.create({});
  const r = await ble.connectProv(CODE);
  assert.ok(r.ok, r.text);
  assert.strictEqual(r.info.role, 0);
  assert.deepStrictEqual(h.log.storage, [], 'no read or write of localStorage (bleKeyV2, bleDevice*)');
  assert.deepStrictEqual(h.log.subscribed.sort(), ['auth', 'result'], 'no status or history subscription');
  const ok = await ble.provSend(S.OP.CLEAR, new Uint8Array(0));
  assert.ok(ok.ok); assert.strictEqual(ok.result.result, 1);
  const c = await ble.provSend(S.OP.COMMIT, new Uint8Array(0));
  assert.ok(c.ok);
  const before = h.log.timers;
  await new Promise((res) => setTimeout(res, 120)); // the device reboots: link drop
  assert.strictEqual(h.gatt.connected, false, 'the drop happened');
  assert.strictEqual(h.log.timers, before, 'no reconnect timer after the drop');
  assert.strictEqual(h.log.gattConnects, 1, 'no reconnect after the drop');
  assert.deepStrictEqual(h.server.commands.map((x) => [x[0], x.length]), [[0x31, 2], [0x32, 2]]);
  assert.ok(h.server.commands.every((x) => x[1] !== 0));
  assert.ok(!h.log.storage.length);
});

test('wrong code: authentication error text, no retry', async () => {
  const h = loadBle({ key: await B.deriveProvKey('ZZZZZZZZZZ') });
  const ble = h.ctx.Ble.create({});
  const r = await ble.connectProv(CODE);
  assert.strictEqual(r.ok, false);
  assert.strictEqual(r.auth, true);
  assert.strictEqual(r.text, 'Code falsch oder Gerät nicht im Einrichtungsmodus');
  assert.strictEqual(h.log.gattConnects, 1);
  assert.strictEqual(h.log.requestDevice, 1);
  assert.deepStrictEqual(h.log.storage, []);
  assert.strictEqual(h.gatt.connected, false);
});

test('chooser cancelled', async () => {
  const h = loadBle({ key: await B.deriveProvKey(CODE), cancel: true });
  const r = await h.ctx.Ble.create({}).connectProv(CODE);
  assert.deepStrictEqual([r.ok, r.cancelled], [false, true]);
  assert.strictEqual(h.log.gattConnects, 0);
});

test('runSetup sends the filled parts one by one, then COMMIT', async () => {
  const kp = await B.deriveProvKey(CODE);
  const progress = [];
  const f = form({
    code: 'abcde fghjk', bleKey: await B.deriveKey('correct horse battery'), loraKey: LORA_KEY,
    wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}], mqtt: { broker: 'mq', port: '1883', user: 'ha', password: 'pw' }
  });
  const h2 = loadBle({ key: kp });
  const dev2 = h2.ctx.Ble.create({});
  const res2 = await h2.ctx.Setup.runSetup(dev2, f, (t) => progress.push(t));
  assert.ok(res2.ok, res2.text);
  assert.ok(progress.length >= 5);
  assert.strictEqual(res2.role, 0);
  const cmds = h2.server.commands;
  assert.deepStrictEqual(cmds.map((c) => [c[0], c[2]]), [[0x30, 1], [0x30, 3], [0x30, 4], [0x30, 2], [0x32, undefined]]);
  assert.strictEqual(hex(cmds[0].slice(3)), hex(LORA_KEY));
  assert.deepStrictEqual(cmds[1].slice(3), [1, ...str('Home'), 0, ...str('secret12'), 0]);
  assert.deepStrictEqual(cmds[2].slice(3), [0x5b, 0x07, ...str('mq'), ...str('ha'), ...str('pw')]);
  assert.strictEqual(hex(cmds[3].slice(3)), B.hex(await B.deriveKey('correct horse battery')));
  assert.strictEqual(new Set(cmds.map((c) => c[1])).size, cmds.length, 'distinct command ids');
  assert.deepStrictEqual(h2.log.storage, [], 'the setup never touches the stored key itself');
});

test('sender: WiFi is sent, MQTT is skipped, keys are sent', async () => {
  const kp = await B.deriveProvKey(CODE);
  const h = loadBle({ key: kp, role: 1 });
  const f = form({ loraKey: LORA_KEY, wifi: [{ ssid: 'x', user: 'u' }, {}, {}], mqtt: { broker: 'b', port: '1883' } });
  const res = await h.ctx.Setup.runSetup(h.ctx.Ble.create({}), f);
  assert.ok(res.ok, res.text);
  assert.strictEqual(res.role, 1); assert.strictEqual(res.skipped, true);
  assert.deepStrictEqual(h.server.commands.map((c) => c[0] + ':' + c[2]), ['48:1', '48:3', '50:undefined']);
  const wifi = h.server.commands[1];
  assert.deepStrictEqual(wifi.slice(3, 4), [0], 'slot 0');
  assert.ok(/MQTT/.test(res.text) && /übersprungen/.test(res.text));
});

test('a failed SET stops the run: no COMMIT, no stored key', async () => {
  const kp = await B.deriveProvKey(CODE);
  const h = loadBle({ key: kp, answer: (c) => (c[2] === 3 ? 4 : undefined) }); // WiFi: Unsupported
  const f = form({ bleKey: await B.deriveKey('correct horse battery'), loraKey: LORA_KEY, wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}] });
  const res = await h.ctx.Setup.runSetup(h.ctx.Ble.create({}), f);
  assert.strictEqual(res.ok, false);
  assert.match(res.text, /Nicht unterstützt/);
  assert.ok(!h.server.commands.some((c) => c[0] === 0x32), 'COMMIT must not follow a failure');
  assert.strictEqual(h.gatt.connected, false);
});

test('COMMIT without a result is unconfirmed, with Ok it is success', async () => {
  const kp = await B.deriveProvKey(CODE);
  const h = loadBle({ key: kp, answer: (c) => (c[0] === 0x32 ? 'drop' : undefined) });
  const res = await h.ctx.Setup.runSetup(h.ctx.Ble.create({}), form({ loraKey: LORA_KEY }));
  assert.strictEqual(res.ok, false);
  assert.strictEqual(res.unconfirmed, true);
  assert.deepStrictEqual(h.log.storage, [], 'the setup never writes the stored key');
});

test('runClear sends CLEAR then COMMIT', async () => {
  const h = loadBle({ key: await B.deriveProvKey(CODE) });
  const res = await h.ctx.Setup.runClear(h.ctx.Ble.create({}), { code: ' abcdefghjk ' });
  assert.ok(res.ok, res.text);
  assert.deepStrictEqual(h.server.commands.map((c) => c[0]), [0x31, 0x32]);
});

test('invalid input never opens the chooser', async () => {
  const h = loadBle({ key: await B.deriveProvKey(CODE) });
  const bad = await h.ctx.Setup.runSetup(h.ctx.Ble.create({}), form({ code: 'SHORT', loraKey: LORA_KEY }));
  assert.strictEqual(bad.invalid, true);
  const bad2 = await h.ctx.Setup.runClear(h.ctx.Ble.create({}), { code: '' });
  assert.strictEqual(bad2.invalid, true);
  assert.strictEqual(h.log.requestDevice, 0);
});

test('a normal instance in back-off does not reconnect when the setup connection drops', async () => {
  const h = loadBle({ key: await B.deriveProvKey('ZZZZZZZZZZ') });
  const normal = h.ctx.Ble.create({});
  normal._attach(h.dev);                 // same BluetoothDevice object, normal instance listens for drops
  normal.userDisconnect = false; normal.attempt = 0;
  normal.disconnect();                   // what the app does before a setup
  const timers = h.log.timers;
  const r = await h.ctx.Ble.create({}).connectProv(CODE);  // wrong code: the link is dropped
  assert.strictEqual(r.auth, true);
  await new Promise((res) => setTimeout(res, 20));
  assert.strictEqual(h.log.gattConnects, 1, 'no reconnect by the normal instance');
  assert.ok(h.log.timers <= timers + 2, 'no back-off timer');
  assert.ok(!h.log.storage.some((x) => x[1] === 'bleKeyV2'));
});

// ---------- firmware update over the normal connection (op 0x33) ----------
async function normalConnection(opts) {
  const k = Uint8Array.from({ length: 32 }, (_, i) => i + 1);
  const h = loadBle(Object.assign({ key: k }, opts));
  h.ctx.Ble.storeKey(k);
  const seen = { results: [], busy: [] };
  const ble = h.ctx.Ble.create({ onResult: (r, t) => seen.results.push(t), onBusy: (b) => seen.busy.push(b) });
  assert.strictEqual(await ble.connect(), true);
  return { h, ble, seen };
}

test('update: command bytes, long timeout, queued then done', async () => {
  const { h, ble, seen } = await normalConnection({ results: (c) => (c[0] === 0x33 ? [[0, 0], [3, 1]] : null) });
  const p = ble.update();
  assert.ok(h.log.delays.includes(300000), 'pending timer of 300 s');
  assert.ok(!h.log.delays.includes(25000) || h.log.delays.lastIndexOf(300000) > h.log.delays.lastIndexOf(25000), 'not the 25 s timer');
  const r = await p;
  assert.deepStrictEqual(h.server.commands.map((c) => [c[0], c.length]), [[0x33, 2]]);
  assert.ok(h.server.commands[0][1] >= 1, 'cmdId set');
  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.text, 'Installiert. Das Gerät startet in etwa 2 s neu.');
  assert.deepStrictEqual(seen.results, ['Läuft, das kann bis zu 5 Minuten dauern', 'Installiert. Das Gerät startet in etwa 2 s neu.']);
  assert.deepStrictEqual(seen.busy, [true, false]);
  assert.strictEqual(ble.isBusy(), false);
  ble.disconnect();
});

test('update: a normal command keeps the 25 s timeout', async () => {
  const { h, ble } = await normalConnection({});
  const before = h.log.delays.length;
  const r = await ble.send(h.ctx.Parser.OP.QUERY, null);
  assert.strictEqual(r.ok, true);
  assert.deepStrictEqual(h.log.delays.slice(before), [25000]);
  assert.strictEqual(h.ctx.Ble.CMD_TIMEOUT_MS, 25000);
  assert.strictEqual(h.ctx.Ble.UPDATE_TIMEOUT_MS, 300000);
  ble.disconnect();
});

test('update: every failure code has its own text, others get the generic text', async () => {
  const want = {
    3: 'Schon auf dem neuesten Stand',
    4: 'Kein eingerichtetes WLAN in Reichweite, oder keins eingerichtet (unter „Gerät einrichten“)',
    5: 'Gerät beschäftigt (Heizung läuft, ein Befehl oder eine Einrichtung ist in Arbeit)',
    8: 'WLAN oder Download: Zeitüberschreitung',
    9: 'Download oder Installation fehlgeschlagen, das Gerät behält seine bisherige Firmware',
    6: 'Fehlgeschlagen: Kein Bus',
    42: 'Fehlgeschlagen: Ergebnis 42'
  };
  let code = 0;
  const { ble } = await normalConnection({ results: () => [[0, 0], [4, code]] });
  for (const c of Object.keys(want)) {
    code = +c;
    const r = await ble.update();
    assert.strictEqual(r.ok, false, c);
    assert.strictEqual(r.text, want[c], c);
    assert.ok(r.result && r.result.result === code);
  }
  ble.disconnect();
});

test('update: DONE with another code than 1 is not the install text', async () => {
  const { ble } = await normalConnection({ results: () => [[3, 2]] });
  const r = await ble.update();
  assert.strictEqual(r.ok, true);
  assert.strictEqual(r.text, 'Fertig: OK, unbestätigt');
  ble.disconnect();
});

test('update: a second command while it runs is refused', async () => {
  const { h, ble } = await normalConnection({ results: (c) => (c[0] === 0x33 ? [[0, 0]] : null) });
  const p = ble.update();
  const again = await ble.send(h.ctx.Parser.OP.QUERY, null);
  assert.strictEqual(again.ok, false);
  assert.strictEqual(again.text, 'Befehl läuft noch');
  assert.strictEqual(ble.isBusy(), true);
  ble.disconnect();  // finishes the pending command and clears the 300 s timer
  assert.strictEqual((await p).ok, false);
});

test('names lose blanks at the edges, passwords keep them', async () => {
  const f = S.cleanForm(form({
    wifi: [{ ssid: ' Corp ', user: ' slang ', anonymousId: ' anon ', password: ' p w ' }, { ssid: 'Home ', password: 'secret12 ' }, {}],
    mqtt: { broker: ' mq.example ', port: ' 1883 ', user: 'mobibluectrl ', password: ' pw ' }
  }));
  assert.deepStrictEqual([f.wifi[0].ssid, f.wifi[0].user, f.wifi[0].anonymousId, f.wifi[0].password], ['Corp', 'slang', 'anon', ' p w ']);
  assert.deepStrictEqual([f.wifi[1].ssid, f.wifi[1].password], ['Home', 'secret12 ']);
  assert.deepStrictEqual([f.mqtt.broker, f.mqtt.port, f.mqtt.user, f.mqtt.password], ['mq.example', '1883', 'mobibluectrl', ' pw ']);
  const h = loadBle({ key: await B.deriveProvKey(CODE) });
  const res = await h.ctx.Setup.runSetup(h.ctx.Ble.create({}), form({ mqtt: { broker: 'mq', port: '1883', user: 'ha ', password: 'pw' } }));
  assert.ok(res.ok, res.text);
  assert.deepStrictEqual(h.server.commands[0].slice(3), [0x5b, 0x07, ...str('mq'), ...str('ha'), ...str('pw')], 'the user goes out without the blank');
  assert.match(res.text, /keine Schlüssel gesendet/, 'a setup without keys says so');
});

test('a blank at the edge of the passphrase does not change the keys', async () => {
  const a = loadBle({ key: new Uint8Array(32) }), b = loadBle({ key: new Uint8Array(32) });
  await a.ctx.Ble.setPassphrase('correct horse battery');
  await b.ctx.Ble.setPassphrase(' correct horse battery ');
  assert.strictEqual(hex(a.ctx.Ble.getKey()), hex(b.ctx.Ble.getKey()));
  assert.strictEqual(hex(a.ctx.Ble.getLoraKey()), hex(b.ctx.Ble.getLoraKey()));
});

// ---------- WLAN and MQTT over the normal connection (ops 0x34, 0x35) ----------
const NET = { wifi: [{ ssid: 'Corp', user: 'u', password: 'p', anonymousId: 'a' }, {}, { ssid: 'Van', password: 'pppppppp' }], mqtt: { broker: 'mq', port: '1883', user: 'ha', password: 'pw' } };

test('validateNet: no code needed, keys do not count, nothing filled is an error', () => {
  const nf = (o) => S.validateNet(form(Object.assign({ code: '' }, o))).map((e) => e.field);
  assert.deepStrictEqual(nf({}), ['none']);
  assert.deepStrictEqual(nf({ loraKey: LORA_KEY, bleKey: new Uint8Array(32).fill(1) }), ['none'], 'keys are not sent by this path');
  assert.deepStrictEqual(nf({ wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}] }), []);
  assert.deepStrictEqual(nf({ mqtt: { broker: 'b', port: '1883' } }), []);
  assert.deepStrictEqual(nf({ mqtt: { broker: 'b', port: '0' } }), ['port']);
  assert.deepStrictEqual(nf({ wifi: [{}, { password: 'x' }, {}] }), ['ssid1']);
  assert.deepStrictEqual(fields(form({ code: '' })), ['none', 'code'], 'validate() of the setup is unchanged');
});

test('runNetChange on the receiver: WLAN slots, MQTT, then NET_COMMIT; the link drop starts the reconnect', async () => {
  const { h, ble } = await normalConnection({});
  const progress = [];
  const res = await h.ctx.Setup.runNetChange(ble, form(Object.assign({ code: '', loraKey: LORA_KEY, bleKey: new Uint8Array(32).fill(9) }, NET)), 0, (t) => progress.push(t));
  assert.ok(res.ok, res.text);
  assert.strictEqual(res.text, 'Übernommen. Das Gerät startet neu.');
  const cmds = h.server.commands;
  assert.deepStrictEqual(cmds.map((c) => [c[0], c[2]]), [[0x34, 3], [0x34, 3], [0x34, 4], [0x35, undefined]]);
  assert.deepStrictEqual(cmds[0].slice(3), Array.from(S.encodeWifiSlot(0, NET.wifi[0])));
  assert.deepStrictEqual(cmds[1].slice(3), Array.from(S.encodeWifiSlot(2, NET.wifi[2])));
  assert.deepStrictEqual(cmds[2].slice(3), Array.from(S.encodeMqtt(NET.mqtt)));
  assert.ok(!cmds.some((c) => c[0] === 0x30 || c[2] === 1 || c[2] === 2), 'no keys');
  assert.ok(progress.length >= 4);
  await new Promise((r) => setTimeout(r, 120));  // the device restarts
  assert.strictEqual(h.gatt.connected, false);
  assert.strictEqual(ble.userDisconnect, false, 'not a user disconnect');
  assert.ok(h.log.delays.includes(1000), 'reconnect back-off scheduled');
  ble.disconnect();
});

test('runNetChange on the sender: MQTT is skipped', async () => {
  const { h, ble } = await normalConnection({ role: 1 });
  const res = await h.ctx.Setup.runNetChange(ble, form(Object.assign({ code: '' }, NET)), 1);
  assert.ok(res.ok, res.text);
  assert.strictEqual(res.skipped, true);
  assert.match(res.text, /MQTT wurde übersprungen/);
  assert.deepStrictEqual(h.server.commands.map((c) => [c[0], c[2]]), [[0x34, 3], [0x34, 3], [0x35, undefined]]);
  ble.disconnect();
});

test('runNetChange: only MQTT on the sender sends nothing', async () => {
  const { h, ble } = await normalConnection({ role: 1 });
  const res = await h.ctx.Setup.runNetChange(ble, form({ mqtt: NET.mqtt }), 1);
  assert.strictEqual(res.ok, false);
  assert.deepStrictEqual(h.server.commands, []);
  ble.disconnect();
});

test('runNetChange: a failed NET_SET stops without COMMIT, Busy has its own text', async () => {
  const a = await normalConnection({ answer: (c) => (c[0] === 0x34 && c[2] === 4 ? 4 : undefined) });
  const r = await a.h.ctx.Setup.runNetChange(a.ble, form(NET), 0);
  assert.strictEqual(r.ok, false);
  assert.match(r.text, /^MQTT: .*Nicht unterstützt/);
  assert.deepStrictEqual(a.h.server.commands.map((c) => c[0]), [0x34, 0x34, 0x34]);
  a.ble.disconnect();
  const b = await normalConnection({ answer: (c) => (c[0] === 0x34 ? 5 : undefined) });
  const rb = await b.h.ctx.Setup.runNetChange(b.ble, form(NET), 0);
  assert.strictEqual(rb.busy, true);
  assert.strictEqual(rb.text, 'Gerät beschäftigt (Heizung läuft oder Einrichtung offen). Später erneut versuchen.');
  assert.deepStrictEqual(b.h.server.commands.map((c) => c[0]), [0x34]);
  b.ble.disconnect();
});

test('runNetChange: COMMIT refused with Busy, or the link drops without a result', async () => {
  const a = await normalConnection({ answer: (c) => (c[0] === 0x35 ? 5 : undefined) });
  const r = await a.h.ctx.Setup.runNetChange(a.ble, form({ wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}] }), 0);
  assert.deepStrictEqual([r.ok, r.busy], [false, true]);
  a.ble.disconnect();
  const b = await normalConnection({ answer: (c) => (c[0] === 0x35 ? 'drop' : undefined) });
  const rb = await b.h.ctx.Setup.runNetChange(b.ble, form({ wifi: [{}, { ssid: 'Home', password: 'secret12' }, {}] }), 0);
  assert.deepStrictEqual([rb.ok, rb.unconfirmed], [false, true]);
  assert.strictEqual(rb.text, 'Keine Bestätigung vom Gerät. Es hat möglicherweise neu gestartet.');
  b.ble.disconnect();
});

test('runNetChange: nothing filled sends nothing and is invalid', async () => {
  const { h, ble } = await normalConnection({});
  const res = await h.ctx.Setup.runNetChange(ble, form({ code: '', loraKey: LORA_KEY }), 0);
  assert.deepStrictEqual([res.ok, res.invalid, res.field], [false, true, 'none']);
  assert.deepStrictEqual(h.server.commands, []);
  assert.strictEqual(h.log.requestDevice, 1, 'only the chooser of the normal connect');
  ble.disconnect();
});

// ---------- Victron key over the normal connection (op 0x36) ----------
const VKEY = '00112233445566778899aabbccddeeff';
const VBYTES = Array.from(Buffer.from(VKEY, 'hex'));

test('parseVictronKey: hex in any case, blanks and 0x ignored, empty clears, the rest is rejected', () => {
  assert.strictEqual(S.OP.VICTRON_SET, 0x36);
  const ok = S.parseVictronKey(' 0x' + VKEY.toUpperCase().replace(/(.{8})/g, '$1 ') + '\n');
  assert.deepStrictEqual([ok.ok, ok.clear, Array.from(ok.key)], [true, false, VBYTES]);
  assert.deepStrictEqual(Array.from(S.parseVictronKey(VKEY).key), VBYTES);
  const c = S.parseVictronKey('  ');
  assert.deepStrictEqual([c.ok, c.clear, c.key.length], [true, true, 0]);
  assert.strictEqual(S.parseVictronKey(null).clear, true);
  for (const bad of [VKEY.slice(1), VKEY + '0', VKEY.slice(0, 31) + 'g', VKEY.slice(0, 31) + 'é', '0'.repeat(32), '0x' + '0'.repeat(32)]) {
    const r = S.parseVictronKey(bad);
    assert.strictEqual(r.ok, false, bad);
    assert.ok(r.text, bad);
  }
});

test('runVictronKey: a valid key goes out as op 0x36 with exactly 16 bytes', async () => {
  const { h, ble } = await normalConnection({});
  const progress = [];
  const res = await h.ctx.Setup.runVictronKey(ble, VKEY, (t) => progress.push(t));
  assert.ok(res.ok, res.text);
  assert.strictEqual(res.clear, false);
  assert.strictEqual(res.text, 'Victron-Key gesendet. Das Gerät nutzt ihn sofort.');
  assert.strictEqual(h.server.commands.length, 1);
  const c = h.server.commands[0];
  assert.deepStrictEqual([c[0], c.length], [0x36, 2 + 16]);
  assert.deepStrictEqual(c.slice(2), VBYTES);
  assert.ok(progress.length >= 1);
  assert.ok(ble.isConnected(), 'no restart, the link stays');
  ble.disconnect();
});

test('runVictronKey: empty text clears with empty args', async () => {
  const { h, ble } = await normalConnection({});
  const res = await h.ctx.Setup.runVictronKey(ble, '');
  assert.ok(res.ok, res.text);
  assert.strictEqual(res.clear, true);
  assert.strictEqual(res.text, 'Victron-Key gelöscht.');
  assert.deepStrictEqual(h.server.commands.map((c) => c.length), [2]);
  assert.strictEqual(h.server.commands[0][0], 0x36);
  ble.disconnect();
});

test('runVictronKey: invalid input is rejected before anything is sent', async () => {
  const { h, ble } = await normalConnection({});
  for (const bad of ['abc', VKEY + '00', 'zz' + VKEY.slice(2), '0'.repeat(32)]) {
    const res = await h.ctx.Setup.runVictronKey(ble, bad);
    assert.deepStrictEqual([res.ok, res.invalid], [false, true], bad);
  }
  assert.deepStrictEqual(h.server.commands, []);
  ble.disconnect();
});

test('runVictronKey: Busy, Unsupported and NotAdopted have their own texts', async () => {
  const run = async (code) => {
    const { h, ble } = await normalConnection({ answer: (c) => (c[0] === 0x36 ? code : undefined) });
    const res = await h.ctx.Setup.runVictronKey(ble, VKEY);
    assert.strictEqual(h.server.commands.length, 1);
    ble.disconnect();
    return res;
  };
  const busy = await run(5);
  assert.deepStrictEqual([busy.ok, busy.busy], [false, true]);
  assert.strictEqual(busy.text, 'Gerät beschäftigt (Heizung läuft oder Einrichtung offen). Später erneut versuchen.');
  const uns = await run(4);
  assert.strictEqual(uns.ok, false);
  assert.match(uns.text, /^Victron-Key abgelehnt: nur der Receiver/);
  const na = await run(3);
  assert.strictEqual(na.ok, false);
  assert.strictEqual(na.text, 'Das Gerät konnte den Victron-Key nicht speichern.');
});

test('runVictronKey: a link drop without a result is a failure with the generic text', async () => {
  const { h, ble } = await normalConnection({ answer: (c) => (c[0] === 0x36 ? 'drop' : undefined) });
  const res = await h.ctx.Setup.runVictronKey(ble, VKEY);
  assert.strictEqual(res.ok, false);
  assert.match(res.text, /^Victron-Key: /);
  ble.disconnect();
});

test('setPassphrase stores the trimmed passphrase, forgetKey removes it', async () => {
  const h = loadBle({ key: new Uint8Array(32) });
  assert.strictEqual(h.ctx.Ble.getPassphrase(), null);
  await h.ctx.Ble.setPassphrase('  correct horse battery ');
  assert.strictEqual(h.store.passphraseV1, 'correct horse battery');
  assert.strictEqual(h.ctx.Ble.getPassphrase(), 'correct horse battery');
  h.ctx.Ble.forgetKey();
  assert.strictEqual(h.ctx.Ble.getPassphrase(), null);
  assert.ok(!('passphraseV1' in h.store) && !('bleKeyV2' in h.store) && !('loraKeyV1' in h.store));
});
