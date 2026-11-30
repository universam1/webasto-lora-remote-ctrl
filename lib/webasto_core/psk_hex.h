#pragma once
// LoRa pre-shared key from the 32 hex characters in include/credentials.h (LORA_PSK_HEX).
// No Arduino includes. The validity check is constexpr (C++11) so the build can stop on a bad value.
#include <stddef.h>
#include <stdint.h>

namespace wh {

constexpr bool isHexChar(char c) {
  return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
}

constexpr bool allHex(const char* s, size_t n) { return n == 0 ? true : (isHexChar(*s) && allHex(s + 1, n - 1)); }

constexpr bool validPskHex(const char* s, size_t len) { return len == 32 && allHex(s, len); }

// Parses 32 hex characters into 16 bytes. Returns false (out untouched) on a wrong length or
// a non-hex character. s must be NUL terminated.
inline bool parsePskHex(const char* s, uint8_t out[16]) {
  if (!s) return false;
  size_t n = 0;
  while (s[n]) n++;
  if (!validPskHex(s, n)) return false;
  for (int i = 0; i < 16; i++) {
    uint8_t b = 0;
    for (int k = 0; k < 2; k++) {
      const char c = s[i * 2 + k];
      const uint8_t v = c <= '9' ? (uint8_t)(c - '0') : (uint8_t)((c | 0x20) - 'a' + 10);
      b = (uint8_t)((b << 4) | v);
    }
    out[i] = b;
  }
  return true;
}

}  // namespace wh
