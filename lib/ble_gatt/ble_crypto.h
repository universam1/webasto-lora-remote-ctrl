#pragma once
// mbedtls primitives for ble::auth (lib/webasto_core/ble_session.h). Firmware only.
#include <stddef.h>
#include <stdint.h>

#include "../webasto_core/ble_session.h"

namespace ble {
namespace auth {

// K = PBKDF2-HMAC-SHA256(passphrase, kSalt, kPbkdf2Iter) is computed at build time
// (tools/ble_key.py); the device never runs PBKDF2.

// HMAC-SHA256 and AES-128-GCM through mbedtls.
const Crypto& mbedCrypto();

// 16 random bytes from the hardware RNG.
void randomNonce(uint8_t out[kNonceLen]);

}  // namespace auth
}  // namespace ble
