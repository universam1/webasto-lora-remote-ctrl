#pragma once
// Pure parts of the firmware update from GitHub releases (lib/common/fw_update.cpp, docs/ble-pwa.md). Host-testable.
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>

namespace wupd {

struct Ver {
  uint16_t major = 0, minor = 0, patch = 0;
};

// "v1.2.3", "1.2.3", "1.2.3-rc1" (suffix ignored). false for anything else. Components 0..65535.
inline bool parseVer(const char* s, Ver& out) {
  if (!s) return false;
  if (*s == 'v' || *s == 'V') ++s;
  uint32_t part[3] = {0, 0, 0};
  for (int i = 0; i < 3; ++i) {
    if (*s < '0' || *s > '9') return false;
    uint32_t v = 0;
    while (*s >= '0' && *s <= '9') {
      v = v * 10 + (uint32_t)(*s - '0');
      if (v > 65535) return false;
      ++s;
    }
    part[i] = v;
    if (i < 2) {
      if (*s != '.') return false;
      ++s;
    }
  }
  if (*s != 0 && *s != '-' && *s != '+') return false;
  out.major = (uint16_t)part[0];
  out.minor = (uint16_t)part[1];
  out.patch = (uint16_t)part[2];
  return true;
}

// true when candidate is strictly newer than current. An unparsable value is never newer.
inline bool newer(const char* candidate, const char* current) {
  Ver a, b;
  if (!parseVer(candidate, a) || !parseVer(current, b)) return false;
  if (a.major != b.major) return a.major > b.major;
  if (a.minor != b.minor) return a.minor > b.minor;
  return a.patch > b.patch;
}

// Tag name from the Location header of GET /releases/latest: ".../releases/tag/v1.2.3" (absolute or relative).
// Only [0-9A-Za-z._+-] are accepted, so the value is safe to put into a URL.
inline bool tagFromLocation(const char* loc, char* out, size_t cap) {
  if (!loc || !out || cap < 2) return false;
  static const char kKey[] = "/releases/tag/";
  const char* p = strstr(loc, kKey);
  if (!p) return false;
  p += sizeof(kKey) - 1;
  size_t n = 0;
  while (p[n] && p[n] != '?' && p[n] != '#' && p[n] != '/') ++n;
  if (n == 0 || n >= cap) return false;
  for (size_t i = 0; i < n; ++i) {
    const char c = p[i];
    const bool ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '.' ||
                    c == '_' || c == '+' || c == '-';
    if (!ok) return false;
  }
  memcpy(out, p, n);
  out[n] = 0;
  return true;
}

// https://github.com/<repo>/releases/download/<tag>/<role>.bin. false when it does not fit.
inline bool assetUrl(const char* repo, const char* tag, const char* role, char* out, size_t cap) {
  if (!repo || !tag || !role || !out) return false;
  const int n = snprintf(out, cap, "https://github.com/%s/releases/download/%s/%s.bin", repo, tag, role);
  return n > 0 && (size_t)n < cap;
}

}  // namespace wupd
