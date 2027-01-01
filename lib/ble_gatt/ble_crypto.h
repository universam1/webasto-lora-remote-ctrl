#pragma once
// mbedtls primitives for ble::auth (lib/webasto_core/ble_session.h). Firmware only.
#include <stddef.h>
#include <stdint.h>

#include "../webasto_core/ble_session.h"
#include "../webasto_core/prov.h"

namespace ble {
namespace auth {

// K = PBKDF2-HMAC-SHA256(passphrase, kSalt, kPbkdf2Iter) is computed by the app and written to NVS by the
// setup; the device never runs PBKDF2.

// HMAC-SHA256 and AES-128-GCM through mbedtls.
const Crypto& mbedCrypto();

// Kp = PBKDF2-HMAC-SHA256(code, "webasto-prov-v1", 4000 iterations, 32 bytes): the key of a provisioning
// handshake (lib/webasto_core/prov.h). Takes a fraction of a second.
bool deriveProvKey(const char* code, uint8_t out[kKeyLen]);

// A fresh P-256 key pair per call. devPub = its public key, kp = SHA-256(kKeyxSalt || shared x || clientPub || devPub).
bool deriveEcdhKey(const uint8_t clientPub[kPubLen], uint8_t devPub[kPubLen], uint8_t kp[kKeyLen]);

// 16 random bytes from the hardware RNG.
void randomNonce(uint8_t out[kNonceLen]);

}  // namespace auth
}  // namespace ble
