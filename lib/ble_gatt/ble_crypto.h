#pragma once
// mbedtls primitives for ble::auth (lib/webasto_core/ble_session.h). Firmware only.
#include <stddef.h>
#include <stdint.h>

#include "../webasto_core/ble_session.h"
#include "../webasto_core/prov.h"

namespace ble {
namespace auth {

// K = PBKDF2-HMAC-SHA256(passphrase, kSalt, kPbkdf2Iter) is computed by the PWA and written to NVS by the
// setup; the device never runs PBKDF2.

// HMAC-SHA256 and AES-128-GCM through mbedtls.
const Crypto& mbedCrypto();

// Kp = PBKDF2-HMAC-SHA256(code, "webasto-prov-v1", 4000 iterations, 32 bytes): the key of a provisioning
// handshake (lib/webasto_core/prov.h). Takes a fraction of a second.
bool deriveProvKey(const char* code, uint8_t out[kKeyLen]);

// 16 random bytes from the hardware RNG.
void randomNonce(uint8_t out[kNonceLen]);

}  // namespace auth
}  // namespace ble
