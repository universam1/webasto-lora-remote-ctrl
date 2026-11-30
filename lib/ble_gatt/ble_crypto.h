#pragma once
// mbedtls primitives for ble::auth (lib/webasto_core/ble_session.h). Firmware only.
#include <stddef.h>
#include <stdint.h>

#include "../webasto_core/ble_session.h"

namespace ble {
namespace auth {

// K = PBKDF2-HMAC-SHA256(passphrase, kSalt, kPbkdf2Iter). Takes about 1-2 s on the ESP32; call
// once at BLE start. Returns false on an mbedtls error.
bool deriveKey(const char* passphrase, uint8_t out[kKeyLen]);

// HMAC-SHA256 and AES-128-GCM through mbedtls.
const Crypto& mbedCrypto();

// 16 random bytes from the hardware RNG.
void randomNonce(uint8_t out[kNonceLen]);

}  // namespace auth
}  // namespace ble
