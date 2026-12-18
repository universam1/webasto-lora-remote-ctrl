#pragma once
// Victron "Instant readout" advertisements of a SmartSolar MPPT (record type 0x01). Pure logic, host-testable:
// the AES block function is injected (mbedtls in src/receiver/victron_scan.cpp). Format: docs/ble.md.
//
// Manufacturer data as NimBLE delivers it (company id included):
//   [0..1] company id 0x02E1 LE   [2] 0x10 product advertisement   [3] second prefix byte (not checked)
//   [4..5] model id LE            [6] record type (0x01 solar charger)
//   [7..8] IV (16 bit counter LE) [9] first byte of the key          [10..] AES-128-CTR payload
// CTR: the counter block is the IV as two bytes LE, the other 14 bytes are zero. The payload is one block at
// most, so the keystream is AES-ECB of that block (no counter increment, no byte order question).
#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace wvic {

constexpr uint16_t kCompanyId = 0x02E1;
constexpr uint8_t kPrefix = 0x10;
constexpr uint8_t kRecordSolar = 0x01;
constexpr size_t kKeyLen = 16;
constexpr size_t kHeaderLen = 10;
constexpr size_t kMinPayload = 12;  // the 9 bit load current ends in bit 0 of byte 11
constexpr size_t kMaxPayload = 16;
constexpr size_t kMaxMfgLen = kHeaderLen + kMaxPayload;

struct Solar {
  uint8_t state = 0;       // Victron device state (3 bulk, 4 absorption, 5 float, ...)
  uint8_t error = 0;       // charger error, 0 = none
  uint16_t board_mV = 0;   // board battery voltage at the charger, always valid after a successful decode
  bool currentValid = false;
  int16_t current_dA = 0;  // battery current, 0.1 A, negative = discharge
  bool pvValid = false;
  uint16_t pv_W = 0;
  bool yieldValid = false;
  uint32_t yield_Wh = 0;   // yield today
  bool loadValid = false;  // false on chargers without a load output (raw 0x1FF)
  uint16_t load_dA = 0;    // load output current, 0.1 A
};

enum class Result : uint8_t { Ok, TooShort, NotVictron, WrongRecord, KeyMismatch, CryptoFail, Implausible };

// AES-128 single block encrypt. false on failure.
using AesEcbFn = bool (*)(const uint8_t key[kKeyLen], const uint8_t in[16], uint8_t out[16]);

// First manufacturer specific data field (AD type 0xFF) of a raw advertisement. Without allocation.
inline bool findMfg(const uint8_t* adv, size_t n, const uint8_t*& mfg, size_t& mfgLen) {
  size_t i = 0;
  while (adv && i + 1 < n) {
    const size_t len = adv[i];
    if (len == 0 || i + 1 + len > n) return false;
    if (adv[i + 1] == 0xFF && len >= 2) {
      mfg = adv + i + 2;
      mfgLen = len - 1;
      return true;
    }
    i += 1 + len;
  }
  return false;
}

// Cheap test for the scan callback (NimBLE host task): Victron solar record with this key's first byte.
inline bool candidate(const uint8_t* m, size_t n, uint8_t keyByte0) {
  return m && n >= kHeaderLen + kMinPayload && n <= kMaxMfgLen && (uint16_t)(m[0] | (m[1] << 8)) == kCompanyId &&
         m[2] == kPrefix && m[6] == kRecordSolar && m[9] == keyByte0;
}

inline Result decodeSolar(const uint8_t key[kKeyLen], const uint8_t* m, size_t n, AesEcbFn aes, Solar& out) {
  if (!key || !m || !aes || n < kHeaderLen) return Result::TooShort;
  if ((uint16_t)(m[0] | (m[1] << 8)) != kCompanyId || m[2] != kPrefix) return Result::NotVictron;
  if (m[6] != kRecordSolar) return Result::WrongRecord;
  if (m[9] != key[0]) return Result::KeyMismatch;
  const size_t ctLen = n - kHeaderLen;
  if (ctLen < kMinPayload || ctLen > kMaxPayload) return Result::TooShort;

  uint8_t block[16] = {0};
  block[0] = m[7];
  block[1] = m[8];
  uint8_t ks[16];
  if (!aes(key, block, ks)) return Result::CryptoFail;
  uint8_t p[kMaxPayload];
  for (size_t i = 0; i < ctLen; ++i) p[i] = (uint8_t)(m[kHeaderLen + i] ^ ks[i]);
  memset(ks, 0, sizeof ks);

  auto u16 = [&](size_t o) { return (uint16_t)(p[o] | (p[o + 1] << 8)); };
  const uint16_t vRaw = u16(2);  // 0.01 V, signed; 0x7FFF = not available
  if (vRaw < 50 || vRaw > 10000) return Result::Implausible;  // 0.5 V .. 100 V
  Solar s;
  s.state = p[0];
  s.error = p[1];
  s.board_mV = (uint16_t)(vRaw * 10u);
  const uint16_t iRaw = u16(4);  // 0.1 A, signed; 0x7FFF = not available
  if (iRaw != 0x7FFF) {
    s.currentValid = true;
    s.current_dA = (int16_t)iRaw;
  }
  const uint16_t yRaw = u16(6);  // 10 Wh; 0xFFFF = not available
  if (yRaw != 0xFFFF) {
    s.yieldValid = true;
    s.yield_Wh = (uint32_t)yRaw * 10u;
  }
  const uint16_t pvRaw = u16(8);  // 1 W; 0xFFFF = not available
  if (pvRaw != 0xFFFF) {
    s.pvValid = true;
    s.pv_W = pvRaw;
  }
  const uint16_t loadRaw = u16(10) & 0x1FF;  // 9 bit, 0.1 A; 0x1FF = not available
  if (loadRaw != 0x1FF) {
    s.loadValid = true;
    s.load_dA = loadRaw;
  }
  out = s;
  return Result::Ok;
}

}  // namespace wvic
