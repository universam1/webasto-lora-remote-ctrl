// BLE application-level authentication, profile v2 (docs/ble-pwa.md). Mirrors
// lib/webasto_core/ble_session.h. WebCrypto only; works in the browser and in Node >= 20.
(function (root) {
  'use strict';
  function subtleOf() { return root.crypto && root.crypto.subtle; }
  var enc = { encode: function (s) { return new root.TextEncoder().encode(s); } };

  var C = {
    KEY_LEN: 32, SK_LEN: 16, NONCE_LEN: 16, MAC_LEN: 16, TAG_LEN: 16, CTR_LEN: 4,
    OVERHEAD: 20, ITER: 20000, SALT: 'webasto-ble-v2', MIN_PASSPHRASE: 12,
    PROV_ITER: 4000, PROV_SALT: 'webasto-prov-v1',
    // LoRa AES key from the same passphrase (other salt). The device never derives it, so the count can be high.
    LORA_ITER: 600000, LORA_SALT: 'webasto-lora-v1', LORA_LEN: 16,
    PASSPHRASE_ALPHABET: 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789', PASSPHRASE_LEN: 24,
    HELLO: 1, CHALLENGE: 2, PROOF: 3, OK: 4, FAIL: 5,
    TO_CLIENT: 0x53, TO_SERVER: 0x43,
    CHR: { info: 2, status: 3, command: 4, result: 5, history: 6, log: 8 }
  };

  function u8(x) {
    if (x instanceof Uint8Array) return x;
    if (x instanceof ArrayBuffer) return new Uint8Array(x);
    if (x && x.buffer) return new Uint8Array(x.buffer, x.byteOffset, x.byteLength);
    return new Uint8Array(x);
  }
  function concat() {
    var n = 0, i;
    for (i = 0; i < arguments.length; i++) n += arguments[i].length;
    var out = new Uint8Array(n), o = 0;
    for (i = 0; i < arguments.length; i++) { out.set(arguments[i], o); o += arguments[i].length; }
    return out;
  }
  function equal(a, b) {
    if (a.length !== b.length) return false;
    var d = 0;
    for (var i = 0; i < a.length; i++) d |= a[i] ^ b[i];
    return d === 0;
  }
  function hex(b) { return Array.prototype.map.call(u8(b), function (x) { return ('0' + x.toString(16)).slice(-2); }).join(''); }
  function unhex(s) { var o = new Uint8Array(s.length / 2); for (var i = 0; i < o.length; i++) o[i] = parseInt(s.substr(i * 2, 2), 16); return o; }

  async function deriveKey(passphrase) {
    var base = await subtleOf().importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveBits']);
    var bits = await subtleOf().deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode(C.SALT), iterations: C.ITER }, base, C.KEY_LEN * 8);
    return new Uint8Array(bits);
  }

  // 16 byte LoRa key: PBKDF2-HMAC-SHA256(passphrase, "webasto-lora-v1", 600000, 16 bytes).
  async function deriveLoraKey(passphrase) {
    var base = await subtleOf().importKey('raw', enc.encode(passphrase), 'PBKDF2', false, ['deriveBits']);
    var bits = await subtleOf().deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode(C.LORA_SALT), iterations: C.LORA_ITER }, base, C.LORA_LEN * 8);
    return new Uint8Array(bits);
  }

  // A random passphrase of PASSPHRASE_LEN characters from a 32 character alphabet without 0, 1, I, O: 120 bits.
  function randomPassphrase() {
    var rnd = root.crypto.getRandomValues(new Uint8Array(C.PASSPHRASE_LEN)), out = '', i;
    for (i = 0; i < rnd.length; i++) out += C.PASSPHRASE_ALPHABET.charAt(rnd[i] & 31);
    return out;
  }

  // Kp for the provisioning window: the same handshake with the 10 character setup code as the password.
  async function deriveProvKey(code) {
    var base = await subtleOf().importKey('raw', enc.encode(code), 'PBKDF2', false, ['deriveBits']);
    var bits = await subtleOf().deriveBits({ name: 'PBKDF2', hash: 'SHA-256', salt: enc.encode(C.PROV_SALT), iterations: C.PROV_ITER }, base, C.KEY_LEN * 8);
    return new Uint8Array(bits);
  }

  async function hmac(key, data) {
    var k = await subtleOf().importKey('raw', key, { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
    return new Uint8Array(await subtleOf().sign('HMAC', k, data));
  }
  function label(k, lbl, cn, sn) { return hmac(k, concat(enc.encode(lbl), cn, sn)); }

  function iv(dir, ctr) {
    var b = new Uint8Array(12);
    b[0] = dir;
    b[8] = ctr & 0xff; b[9] = (ctr >>> 8) & 0xff; b[10] = (ctr >>> 16) & 0xff; b[11] = (ctr >>> 24) & 0xff;
    return b;
  }
  function acceptCounter(last, ctr) { return ctr !== 0 && ctr > last; }

  function randomNonce() { return root.crypto.getRandomValues(new Uint8Array(C.NONCE_LEN)); }

  // Client end of a session. k = K (32 bytes, from deriveKey).
  function Session(k, cn) {
    this.k = u8(k); this.cn = cn ? u8(cn) : randomNonce();
    this.sk = null; this.txCtr = 0; this.rxCtr = 0;
  }

  Session.prototype.hello = function () { return concat(Uint8Array.of(C.HELLO), this.cn); };

  // Checks the server MAC; returns the PROOF message or null (wrong passphrase or fake unit).
  Session.prototype.proof = async function (challenge) {
    var m = u8(challenge);
    if (m.length !== 1 + C.NONCE_LEN + C.MAC_LEN || m[0] !== C.CHALLENGE) return null;
    var sn = m.slice(1, 1 + C.NONCE_LEN);
    var s = await label(this.k, 'WBS2', this.cn, sn);
    if (!equal(s.slice(0, C.MAC_LEN), m.slice(1 + C.NONCE_LEN))) return null;
    var p = await label(this.k, 'WBC2', this.cn, sn);
    var skRaw = (await label(this.k, 'WBK2', this.cn, sn)).slice(0, C.SK_LEN);
    this.sk = await subtleOf().importKey('raw', skRaw, 'AES-GCM', false, ['encrypt', 'decrypt']);
    this.txCtr = 0; this.rxCtr = 0;
    return concat(Uint8Array.of(C.PROOF), p.slice(0, C.MAC_LEN));
  };

  Session.prototype.ready = function () { return !!this.sk; };

  Session.prototype.seal = async function (chr, pt) {
    var ctr = ++this.txCtr;
    var ct = new Uint8Array(await subtleOf().encrypt({ name: 'AES-GCM', iv: iv(C.TO_SERVER, ctr), additionalData: Uint8Array.of(chr), tagLength: 128 }, this.sk, u8(pt)));
    var head = Uint8Array.of(ctr & 0xff, (ctr >>> 8) & 0xff, (ctr >>> 16) & 0xff, (ctr >>> 24) & 0xff);
    return concat(head, ct);
  };

  // Returns a DataView of the plaintext, or null (bad tag, replay, wrong characteristic).
  Session.prototype.open = async function (chr, frame) {
    var f = u8(frame);
    if (!this.sk || f.length < C.OVERHEAD) return null;
    var ctr = (f[0] | (f[1] << 8) | (f[2] << 16) | (f[3] << 24)) >>> 0;
    if (!acceptCounter(this.rxCtr, ctr)) return null;
    var pt;
    try {
      pt = await subtleOf().decrypt({ name: 'AES-GCM', iv: iv(C.TO_CLIENT, ctr), additionalData: Uint8Array.of(chr), tagLength: 128 }, this.sk, f.slice(C.CTR_LEN));
    } catch (e) { return null; }
    this.rxCtr = ctr;
    return new DataView(pt);
  };

  var api = { C: C, deriveKey: deriveKey, deriveLoraKey: deriveLoraKey, randomPassphrase: randomPassphrase, deriveProvKey: deriveProvKey, Session: Session, acceptCounter: acceptCounter, hex: hex, unhex: unhex, _label: label, _iv: iv };
  if (typeof module !== 'undefined' && module.exports) module.exports = api;
  root.BleCrypto = api;
})(typeof window !== 'undefined' ? window : globalThis);
