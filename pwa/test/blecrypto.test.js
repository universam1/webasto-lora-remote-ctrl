'use strict';
const test = require('node:test');
const assert = require('node:assert');
const nodeCrypto = require('node:crypto');
const B = require('../blecrypto.js');

const PASS = 'correct horse battery';
const CN = Uint8Array.from({ length: 16 }, (_, i) => i + 1);
const SN = Uint8Array.from({ length: 16 }, (_, i) => 0xa0 + i);
// Reference values from Python hashlib (pbkdf2_hmac / hmac), independent of WebCrypto.
const REF = {
  K: '3e77ea5eed999cfda9a8ac73ed2c99903430a1e21042c1f4e67f34fae8fa3897',
  S: 'f6a9ef0cb73debf78dabb721c0835a1c',
  C: '6a4ac6785d5f3db899ef3a94f42a17c9',
  SK: 'b56d4be6e014f52587193d7cc8dd89c4'
};

// Server end built on node:crypto, following docs/ble-app-auth.md (stands in for ble_session.h).
function server(k, sn) {
  const lab = (l, cn) => nodeCrypto.createHmac('sha256', Buffer.from(k)).update(Buffer.concat([Buffer.from(l), Buffer.from(cn), Buffer.from(sn)])).digest();
  let cn = null, sk = null, tx = 0, rx = 0;
  const iv = (dir, ctr) => { const b = Buffer.alloc(12); b[0] = dir; b.writeUInt32LE(ctr, 8); return b; };
  return {
    challenge(hello) { cn = hello.slice(1); return Buffer.concat([Buffer.of(2), Buffer.from(sn), lab('WBS2', cn).subarray(0, 16)]); },
    verify(proof) {
      if (!lab('WBC2', cn).subarray(0, 16).equals(Buffer.from(proof.slice(1)))) return false;
      sk = lab('WBK2', cn).subarray(0, 16); return true;
    },
    seal(chr, pt) {
      const ctr = ++tx, c = nodeCrypto.createCipheriv('aes-128-gcm', sk, iv(0x53, ctr));
      c.setAAD(Buffer.of(chr));
      const head = Buffer.alloc(4); head.writeUInt32LE(ctr, 0);
      return Buffer.concat([head, c.update(Buffer.from(pt)), c.final(), c.getAuthTag()]);
    },
    open(chr, f) {
      f = Buffer.from(f); const ctr = f.readUInt32LE(0);
      if (!(ctr > rx)) return null;
      const d = nodeCrypto.createDecipheriv('aes-128-gcm', sk, iv(0x43, ctr));
      d.setAAD(Buffer.of(chr)); d.setAuthTag(f.subarray(f.length - 16));
      try { const pt = Buffer.concat([d.update(f.subarray(4, f.length - 16)), d.final()]); rx = ctr; return pt; } catch (e) { return null; }
    }
  };
}

test('key derivation and labels match the hashlib reference', async () => {
  const k = await B.deriveKey(PASS);
  assert.strictEqual(B.hex(k), REF.K);
  assert.strictEqual(B.hex((await B._label(k, 'WBS2', CN, SN)).slice(0, 16)), REF.S);
  assert.strictEqual(B.hex((await B._label(k, 'WBC2', CN, SN)).slice(0, 16)), REF.C);
  assert.strictEqual(B.hex((await B._label(k, 'WBK2', CN, SN)).slice(0, 16)), REF.SK);
});

test('handshake and sealed frames both ways', async () => {
  const k = B.unhex(REF.K), srv = server(k, SN), s = new B.Session(k, CN);
  const hello = s.hello();
  assert.strictEqual(hello.length, 17);
  const proof = await s.proof(srv.challenge(hello));
  assert.ok(proof && s.ready());
  assert.ok(srv.verify(proof));

  const f = await s.seal(B.C.CHR.command, Uint8Array.of(1, 7));
  assert.strictEqual(f.length, 2 + B.C.OVERHEAD);
  assert.deepStrictEqual([...srv.open(B.C.CHR.command, f)], [1, 7]);
  assert.strictEqual(srv.open(B.C.CHR.command, f), null, 'replay');

  const g = srv.seal(B.C.CHR.result, [7, 3, 1, 0]);
  const dv = await s.open(B.C.CHR.result, g);
  assert.deepStrictEqual([...new Uint8Array(dv.buffer)], [7, 3, 1, 0]);
  assert.strictEqual(await s.open(B.C.CHR.result, g), null, 'replay');
  assert.strictEqual(await s.open(B.C.CHR.status, srv.seal(B.C.CHR.result, [1])), null, 'wrong characteristic');
});

test('wrong passphrase: client rejects the challenge', async () => {
  const srv = server(B.unhex(REF.K), SN);
  const s = new B.Session(await B.deriveKey('another long passphrase'), CN);
  assert.strictEqual(await s.proof(srv.challenge(s.hello())), null);
  assert.ok(!s.ready());
});

test('tampered frame and short frame are rejected', async () => {
  const k = B.unhex(REF.K), srv = server(k, SN), s = new B.Session(k, CN);
  srv.verify(await s.proof(srv.challenge(s.hello())));
  const g = srv.seal(B.C.CHR.status, [1, 2, 3]);
  g[5] ^= 1;
  assert.strictEqual(await s.open(B.C.CHR.status, g), null);
  assert.strictEqual(await s.open(B.C.CHR.status, new Uint8Array(19)), null);
  assert.ok(await s.open(B.C.CHR.status, srv.seal(B.C.CHR.status, [4])), 'a failed frame does not block the next one');
});

test('counter rule', () => {
  assert.ok(!B.acceptCounter(0, 0));
  assert.ok(B.acceptCounter(0, 1));
  assert.ok(B.acceptCounter(5, 9));
  assert.ok(!B.acceptCounter(5, 5));
  assert.ok(!B.acceptCounter(0xffffffff, 0xffffffff));
});

// Frame produced by the firmware code (lib/ble_gatt/ble_crypto.cpp with mbedtls, run on the host)
// for the same K, cn, sn: client counter 1, command [1, 7]. The PWA must produce exactly these bytes.
test('sealed command matches the mbedtls firmware vector', async () => {
  const s = new B.Session(B.unhex(REF.K), CN);
  const ch = new Uint8Array([2, ...SN, ...B.unhex(REF.S)]);
  assert.ok(await s.proof(ch));
  assert.strictEqual(B.hex(await s.seal(B.C.CHR.command, Uint8Array.of(1, 7))), '01000000dcb9380023ee0b32df63ba7c6190dceeac9d');
});
