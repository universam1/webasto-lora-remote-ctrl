# BLE application-level authentication (profile v2)

Status 2026-11-30: implemented, builds and host tests pass; not yet tested on a device.

## Why

Bonding with a 6-digit passkey needs a pairing dialog per phone, a bond slot per phone (max 3)
and re-pairing after `clearBonds()`. Decision 2026-11-30: no BLE pairing at all. The phone knows a
long passphrase; authentication and encryption run in the application. Sender and receiver use
the same `BleServer`, so both switch.

Accepted trade-off: there is no ECDH underneath. Whoever records a handshake can guess the
passphrase offline, so the passphrase must be long (build stops below 12 characters) and the key
derivation slow (PBKDF2).

## Key

`K = PBKDF2-HMAC-SHA256(passphrase, salt "webasto-ble-v2", 20000 iterations, 32 bytes)`.
The firmware derives K once when BLE starts; the PWA derives it from the passphrase the user
enters once and keeps only K (not the passphrase) in `localStorage`.

## Handshake (characteristic Auth `7e5a0007-...`, write + notify, no BLE security)

| Step | Direction | Bytes |
| --- | --- | --- |
| HELLO | C -> S | `01` `cn[16]` |
| CHALLENGE | S -> C | `02` `sn[16]` `HMAC(K, "WBS2" cn sn)[0..16]` |
| PROOF | C -> S | `03` `HMAC(K, "WBC2" cn sn)[0..16]` |
| OK | S -> C | `04` |
| FAIL | S -> C | `05` (then disconnect) |

The client checks the server MAC before it sends its proof, so it never answers a fake receiver.
Session key `SK = HMAC(K, "WBK2" cn sn)[0..16]`, AES-128. cn and sn come from `esp_random()` /
`crypto.getRandomValues()`. A connection that is not authenticated within 5 s is dropped; a
failed proof drops it at once.

## Sealed frames (Info, Status, Command, Result, History)

`[ctr u32 LE][AES-128-GCM ciphertext][tag 16]`, 20 bytes overhead.

- IV (12 bytes): `[dir][0 x 7][ctr u32 LE]`, dir `0x53` server to client, `0x43` client to server.
- AAD: one byte, the characteristic number (2 Info, 3 Status, 4 Command, 5 Result, 6 History),
  so a frame cannot be moved to another characteristic.
- One counter per direction and connection, starting at 1, shared by all characteristics.
  The receiver of a frame accepts only a counter above the last accepted one.
- No characteristic is readable any more. After OK the server notifies Info and the current
  Status once; the PWA no longer calls `readValue()`.
- Notifications go to each authenticated connection separately (own SK and counter). History
  chunks go only to the connection that asked; the usable chunk payload shrinks by 20 bytes.

## Threading

NimBLE callbacks never notify and never do crypto. They claim or free a connection slot
(atomic handle) and copy every incoming write (Auth, Command) and subscribe into one SPSC ring.
`service()` (owner task) owns all session state: it picks up connects and disconnects, runs the
handshake, opens commands, seals and notifies, and drops links after the 5 s auth timeout.

PBKDF2 runs once in `BleServer::begin()` (from `setup()`), at 240 MHz (not measured). Open: whether that is acceptable at boot, or whether K should be cached in
NVS after the first derivation.

## Checklist

- [x] `lib/webasto_core/ble_session.h`: layouts, counter check, frame build/parse (pure)
- [x] `lib/ble_gatt/ble_crypto.{h,cpp}`: PBKDF2, HMAC, GCM via mbedtls
- [x] `BleServer`: Auth characteristic, slots with session, per-connection notify, timeout,
      security flags and passkey removed
- [x] sender + receiver: `BLE_PASSPHRASE` instead of `BLE_PASSKEY`, config checks, template
- [x] native tests (`test/test_ble_session`)
- [x] PWA: passphrase entry, `blecrypto.js` (WebCrypto), handshake in `ble.js`, tests
- [x] README / power-concept: pairing text updated
- [x] build sender + receiver (espressif32 6.12.0): sender flash 53.8 %, receiver flash 67.9 %,
      RAM 18.5 %
- [ ] device test: handshake time (PBKDF2 at boot on the ESP32), free heap, PWA on
      Android, wrong passphrase, two phones at once, history download

## Verification

The same reference vector is checked in three implementations: Python `hashlib` (K, MACs),
mbedtls (`ble_crypto.cpp` compiled on the host against libmbedtls 2.28) and WebCrypto
(`pwa/test/blecrypto.test.js`). Passphrase `correct horse battery`, cn = 01..10, sn = a0..af:

| Value | Hex |
| --- | --- |
| K | `3e77ea5eed999cfda9a8ac73ed2c99903430a1e21042c1f4e67f34fae8fa3897` |
| server MAC | `f6a9ef0cb73debf78dabb721c0835a1c` |
| client MAC | `6a4ac6785d5f3db899ef3a94f42a17c9` |
| SK | `b56d4be6e014f52587193d7cc8dd89c4` |
| command `01 07`, counter 1 | `01000000dcb9380023ee0b32df63ba7c6190dceeac9d` |

## Compatibility

Old PWAs read Info version 1 and report "Firmware inkompatibel"; the new PWA (2.6.0) reports the
same for old firmware (Info version 1, no Auth characteristic). Update phone and both devices
together.
