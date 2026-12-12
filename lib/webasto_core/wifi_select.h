#pragma once
// Pure selection logic for the WiFi manager (host-testable, no Arduino includes).
//
// The firmware knows up to kMaxNetworks networks (index 0 is the WPA2-Enterprise/PEAP network,
// the others are WPA2-PSK). After a scan, pickNetwork() returns the index of the known network
// with the strongest signal that is visible, skipping networks that failed recently.

#include <stddef.h>
#include <stdint.h>
#include <string.h>

namespace wsel {

constexpr size_t kMaxNetworks = 3;

enum class Auth : uint8_t { Peap, Psk };

struct Known {
  const char* ssid = nullptr;  // nullptr or "" = slot unused
  Auth auth = Auth::Psk;
};

struct Seen {
  const char* ssid = nullptr;
  int32_t rssi = -127;
};

inline bool used(const Known& k) { return k.ssid && k.ssid[0]; }

// failedMask: bit i set = network i failed in the current round and is skipped.
// Returns the index of the chosen known network, or -1 if none is visible.
inline int pickNetwork(const Known* known, size_t nKnown, const Seen* seen, size_t nSeen,
                       uint8_t failedMask = 0) {
  int best = -1;
  int32_t bestRssi = -128;
  for (size_t i = 0; i < nKnown && i < kMaxNetworks; ++i) {
    if (!used(known[i]) || (failedMask & (1u << i))) continue;
    for (size_t j = 0; j < nSeen; ++j) {
      if (!seen[j].ssid || strcmp(seen[j].ssid, known[i].ssid) != 0) continue;
      if (seen[j].rssi > bestRssi) {
        bestRssi = seen[j].rssi;
        best = (int)i;
      }
    }
  }
  return best;
}

// Connect timeout per auth type: PEAP needs the EAP handshake on top of association.
inline uint32_t connectTimeoutMs(Auth a) { return a == Auth::Peap ? 20000u : 12000u; }

// ---------------------------------------------------------------------------------------------
// Back-off after failed attempts. Enterprise APs / RADIUS servers may block a client MAC after
// many failed EAP attempts, so a PEAP network that keeps failing is tried less and less often.
// Index = number of consecutive failures - 1 (the last entry repeats).
constexpr uint32_t kPeapBackoffMs[] = {10000u, 30000u, 60000u, 120000u, 300000u};
constexpr uint32_t kPskBackoffMs[] = {5000u, 15000u, 30000u, 60000u};

inline uint32_t backoffMs(Auth a, uint8_t failures) {
  if (failures == 0) return 0;
  const uint32_t* t = a == Auth::Peap ? kPeapBackoffMs : kPskBackoffMs;
  const size_t n = a == Auth::Peap ? sizeof kPeapBackoffMs / sizeof kPeapBackoffMs[0]
                                   : sizeof kPskBackoffMs / sizeof kPskBackoffMs[0];
  return t[(failures - 1u) < n ? (failures - 1u) : n - 1];
}

// Wait after a scan that saw no known network. Index = number of such scans in a row - 1 (the last
// entry repeats). The radio is off while waiting.
constexpr uint32_t kEmptyScanWaitMs[] = {15000u, 60000u, 300000u, 600000u};

inline uint32_t emptyScanWaitMs(uint8_t emptyScans) {
  constexpr size_t n = sizeof kEmptyScanWaitMs / sizeof kEmptyScanWaitMs[0];
  const size_t i = emptyScans == 0 ? 0 : emptyScans - 1u;
  return kEmptyScanWaitMs[i < n ? i : n - 1];
}

// True when 'now' is at or after 'deadline' (wrap safe).
inline bool reached(uint32_t now, uint32_t deadline) { return (int32_t)(now - deadline) >= 0; }

// Per network: consecutive failures and the earliest time of the next attempt.
struct Retry {
  uint8_t failures[kMaxNetworks] = {};
  uint32_t notBefore[kMaxNetworks] = {};

  // Returns the back-off that was applied.
  uint32_t fail(size_t i, Auth a, uint32_t now) {
    if (i >= kMaxNetworks) return 0;
    if (failures[i] < 255) ++failures[i];
    const uint32_t b = backoffMs(a, failures[i]);
    notBefore[i] = now + b;
    return b;
  }
  void ok(size_t i) {
    if (i >= kMaxNetworks) return;
    failures[i] = 0;
    notBefore[i] = 0;
  }
  // Bit i set = network i is still in its back-off (only networks with failures count).
  uint8_t blockedMask(uint32_t now) const {
    uint8_t m = 0;
    for (size_t i = 0; i < kMaxNetworks; ++i)
      if (failures[i] && !reached(now, notBefore[i])) m |= (uint8_t)(1u << i);
    return m;
  }
  // Milliseconds until the first network in usedMask leaves its back-off (0 = one is free now).
  uint32_t waitMs(uint8_t usedMask, uint32_t now) const {
    uint32_t best = UINT32_MAX;
    for (size_t i = 0; i < kMaxNetworks; ++i) {
      if (!(usedMask & (1u << i))) continue;
      if (!failures[i] || reached(now, notBefore[i])) return 0;
      const uint32_t w = notBefore[i] - now;
      if (w < best) best = w;
    }
    return best == UINT32_MAX ? 0 : best;
  }
};

// ---------------------------------------------------------------------------------------------
// Cached access point for the fast reconnect (kept in RTC memory and NVS). Fixed layout; never
// trusted without magic, version, CRC and a match with the configured SSID.
constexpr uint32_t kApCacheMagic = 0x57494649u;  // "WIFI"
constexpr uint8_t kApCacheVersion = 1;

struct ApCache {
  uint32_t magic;
  uint8_t version;
  uint8_t net;      // index into the configured networks
  uint8_t channel;  // 1..14
  uint8_t reserved;
  uint8_t bssid[6];
  uint8_t pad[2];
  uint32_t ssidHash;
  uint32_t crc;  // CRC-32 over all bytes before this field
};
static_assert(sizeof(ApCache) == 24, "ApCache layout");

inline uint32_t crc32(const void* data, size_t len, uint32_t crc = 0) {
  const uint8_t* p = static_cast<const uint8_t*>(data);
  crc = ~crc;
  for (size_t i = 0; i < len; ++i) {
    crc ^= p[i];
    for (int k = 0; k < 8; ++k) crc = (crc >> 1) ^ (0xEDB88320u & (0u - (crc & 1u)));
  }
  return ~crc;
}

inline uint32_t ssidHash(const char* ssid) { return ssid ? crc32(ssid, strlen(ssid)) : 0; }

inline uint32_t apCacheCrc(const ApCache& c) { return crc32(&c, offsetof(ApCache, crc)); }

inline bool validBssid(const uint8_t* b) {
  bool zero = true;
  for (int i = 0; i < 6; ++i) zero = zero && b[i] == 0;
  return !zero && !(b[0] & 0x01);  // not 00:00:.., not multicast/broadcast
}

inline ApCache makeApCache(uint8_t net, const char* ssid, const uint8_t* bssid, uint8_t channel) {
  ApCache c;
  memset(&c, 0, sizeof c);
  c.magic = kApCacheMagic;
  c.version = kApCacheVersion;
  c.net = net;
  c.channel = channel;
  memcpy(c.bssid, bssid, 6);
  c.ssidHash = ssidHash(ssid);
  c.crc = apCacheCrc(c);
  return c;
}

// Valid when intact and still matching a configured network.
inline bool apCacheValid(const ApCache& c, const Known* known, size_t nKnown) {
  if (c.magic != kApCacheMagic || c.version != kApCacheVersion) return false;
  if (c.crc != apCacheCrc(c)) return false;
  if (c.net >= nKnown || c.net >= kMaxNetworks || !used(known[c.net])) return false;
  if (c.channel < 1 || c.channel > 14) return false;
  if (!validBssid(c.bssid)) return false;
  return c.ssidHash == ssidHash(known[c.net].ssid);
}

inline bool sameAp(const ApCache& a, const ApCache& b) {
  return a.net == b.net && a.channel == b.channel && memcmp(a.bssid, b.bssid, 6) == 0 &&
         a.ssidHash == b.ssidHash;
}

// Invalidated entry (fails apCacheValid).
inline ApCache emptyApCache() {
  ApCache c;
  memset(&c, 0, sizeof c);
  return c;
}

}  // namespace wsel
