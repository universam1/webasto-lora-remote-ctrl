#define MBEDTLS_DECLARE_PRIVATE_IDENTIFIERS
#include "victron_scan.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <mbedtls/private/aes.h>

#include <atomic>
#include <string.h>

#include "command_queue.h"
#include "secrets.h"

namespace rx {
namespace {

// Scan duty cycle. Not measured against WiFi and the GATT server yet: lower the window if connects get slow.
constexpr uint16_t kScanIntervalMs = 100;
constexpr uint16_t kScanWindowMs = 50;
constexpr uint32_t kRetryMs = 5000;
constexpr uint32_t kLogMs = 60000;

struct RawAdv {
  uint8_t n;
  uint8_t d[wvic::kMaxMfgLen];
};

rt::CommandQueue<RawAdv, 4>& rawQueue() {
  static rt::CommandQueue<RawAdv, 4> q;  // created by victronBegin() in setup()
  return q;
}

std::atomic<int16_t> g_keyByte0{-1};  // first key byte for the scan filter, -1 = no key
std::atomic<uint32_t> g_queued{0};
std::atomic<uint32_t> g_foreignKey{0};  // Victron records with another key byte
std::atomic<uint32_t> g_dropped{0};

uint8_t g_key[wvic::kKeyLen];  // bleTask only
bool g_keySet = false;
bool g_scanning = false;
uint32_t g_retryAt = 0;
bool g_retryWait = false;
uint32_t g_logAt = 0;
uint32_t g_ok = 0;
uint32_t g_bad = 0;

bool aesEcb(const uint8_t key[16], const uint8_t in[16], uint8_t out[16]) {
  mbedtls_aes_context c;
  mbedtls_aes_init(&c);
  const bool ok = mbedtls_aes_setkey_enc(&c, key, 128) == 0 && mbedtls_aes_crypt_ecb(&c, MBEDTLS_AES_ENCRYPT, in, out) == 0;
  mbedtls_aes_free(&c);
  return ok;
}

class ScanCb : public NimBLEScanCallbacks {
  void onResult(const NimBLEAdvertisedDevice* dev) override {
    const int kb = g_keyByte0.load();
    if (kb < 0) return;
    const std::vector<uint8_t>& pl = dev->getPayload();
    const uint8_t* m = nullptr;
    size_t ml = 0;
    if (!wvic::findMfg(pl.data(), pl.size(), m, ml)) return;
    if (!wvic::candidate(m, ml, (uint8_t)kb)) {
      if (ml >= wvic::kHeaderLen && (uint16_t)(m[0] | (m[1] << 8)) == wvic::kCompanyId && m[2] == wvic::kPrefix &&
          m[6] == wvic::kRecordSolar)
        g_foreignKey.fetch_add(1);
      return;
    }
    RawAdv r;
    r.n = (uint8_t)ml;
    memcpy(r.d, m, ml);
    if (rawQueue().push(r)) g_queued.fetch_add(1);
    else g_dropped.fetch_add(1);
  }
};

ScanCb g_cb;

void publishInvalid() {
  VictronFix f;
  f.valid = false;
  ctx().victron.write(f);
}

void startScan(uint32_t now) {
  NimBLEScan* sc = NimBLEDevice::getScan();
  sc->setScanCallbacks(&g_cb, true);  // duplicates wanted: every advertisement carries new values
  sc->setActiveScan(false);
  sc->setInterval(kScanIntervalMs);
  sc->setWindow(kScanWindowMs);
  sc->setMaxResults(0);
  g_scanning = sc->start(0, false, true);
  if (g_scanning) Serial.println("[victron] scan started");
  else {
    Serial.println("[victron] scan start failed");
    g_retryAt = now;
    g_retryWait = true;
  }
}

void stopScan() {
  if (g_scanning) {
    NimBLEScan* sc = NimBLEDevice::getScan();
    sc->stop();
    sc->clearResults();
    Serial.println("[victron] scan stopped");
  }
  g_scanning = false;
}

}  // namespace

void victronBegin() {
  rawQueue();
  uint8_t k[wvic::kKeyLen];
  if (secrets::victronKey(k)) {
    memcpy(g_key, k, sizeof g_key);
    g_keySet = true;
    g_keyByte0.store(k[0]);
    ctx().victronKeySet.store(true);
    Serial.println("[victron] key from NVS");
  } else {
    Serial.println("[victron] no key (set in the app)");
  }
  memset(k, 0, sizeof k);
}

void victronStop() { stopScan(); }

void victronService(uint32_t now, bool bleRunning, bool phoneConnected) {
  RawAdv r;
  while (rawQueue().pop(r)) {
    wvic::Solar s;
    if (g_keySet && wvic::decodeSolar(g_key, r.d, r.n, aesEcb, s) == wvic::Result::Ok) {
      VictronFix f;
      f.solar = s;
      f.atMs = now;
      f.valid = true;
      ctx().victron.write(f);
      g_ok++;
    } else {
      g_bad++;
    }
  }

  (void)phoneConnected;  // the scan runs next to a connected phone, so the app sees live solar values
  const bool want = bleRunning && g_keySet;
  if (!bleRunning) g_scanning = false;  // the stack is gone, victronStop() ran before
  if (g_retryWait && (uint32_t)(now - g_retryAt) >= kRetryMs) g_retryWait = false;
  if (want && !g_scanning && !g_retryWait) startScan(now);
  else if (!want && g_scanning) stopScan();

  if (g_scanning && (uint32_t)(now - g_logAt) >= kLogMs) {
    g_logAt = now;
    Serial.printf("[victron] records ok=%u bad=%u other_key=%u dropped=%u\n", (unsigned)g_ok, (unsigned)g_bad,
                  (unsigned)g_foreignKey.load(), (unsigned)g_dropped.load());
  }
}

uint8_t victronHandle(uint8_t op, const uint8_t* args, size_t n) {
  constexpr uint8_t kOk = (uint8_t)wh::CmdResult::Ok;
  constexpr uint8_t kBad = (uint8_t)wh::CmdResult::Unsupported;
  constexpr uint8_t kFailed = (uint8_t)wh::CmdResult::NotAdopted;  // NVS write failed
  if (op != ble::OP_VICTRON_SET) return kBad;
  if (n == 0) {
    if (!secrets::clearVictronKey()) return kFailed;
    g_keyByte0.store(-1);
    g_keySet = false;
    ctx().victronKeySet.store(false);
    memset(g_key, 0, sizeof g_key);
    publishInvalid();
    Serial.println("[victron] key cleared");
    return kOk;
  }
  if (n != wvic::kKeyLen) return kBad;
  uint8_t any = 0;
  for (size_t i = 0; i < n; ++i) any |= args[i];
  if (!any) return kBad;  // an all-zero key is what a failed write looks like
  if (!secrets::storeVictronKey(args)) return kFailed;
  memcpy(g_key, args, sizeof g_key);
  g_keySet = true;
  g_keyByte0.store(g_key[0]);
  ctx().victronKeySet.store(true);
  publishInvalid();  // a record of the previous key must not stay
  Serial.println("[victron] key stored");
  return kOk;
}

}  // namespace rx

#endif  // ENABLE_BLE
