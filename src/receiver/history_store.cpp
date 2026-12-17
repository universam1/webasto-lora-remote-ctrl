// History store of the receiver: tier 1 in static RAM, buckets in the flash partition `history`.
// The History object is shared by ctrlTask (sampling) and bleTask (download): a mutex protects advance() / plan() /
// read(); every critical section is a few microseconds, except a bucket append (every 2 min, one flash write) and a
// sector erase (every 17 h, 30 to 50 ms with the flash cache off).
#include "history_store.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <esp_partition.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#ifndef WEBASTO_NO_WIFI
#include <esp_sntp.h>
#endif
#include <sys/time.h>
#include <time.h>

#include <atomic>

#include "heater_types.h"
#include "history_core.h"
#ifdef ENABLE_MQTT_CONTROL
#include "net_task.h"
#endif

namespace rx {
namespace {

using namespace wh::hist;

constexpr uint32_t kHeapLogPeriodMs = 60000;
constexpr uint32_t kUnhealthyMs = 30000;  // heater transport silent for longer: slots are invalid
constexpr uint32_t kNtpPollMs = 30000;
constexpr uint8_t kPartSubtype = 0x40;

class PartitionIo : public NorIo {
 public:
  bool open() {
    part_ = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, (esp_partition_subtype_t)kPartSubtype, "history");
    return part_ != nullptr;
  }
  uint32_t sectorCount() override { return part_ ? part_->size / kSectorBytes : 0; }
  bool read(uint32_t off, void* b, size_t l) override { return esp_partition_read(part_, off, b, l) == ESP_OK; }
  bool write(uint32_t off, const void* b, size_t l) override { return esp_partition_write(part_, off, b, l) == ESP_OK; }
  bool eraseSector(uint32_t s) override {
    return esp_partition_erase_range(part_, (size_t)s * kSectorBytes, kSectorBytes) == ESP_OK;
  }

 private:
  const esp_partition_t* part_ = nullptr;
};

constexpr uint32_t kTripSectors = 8;  // the last sectors of the partition belong to the trip log

History g_hist;
PartitionIo g_io;
WindowIo* g_histIo = nullptr;
WindowIo* g_tripIo = nullptr;
Record g_t1[kT1Slots];
SemaphoreHandle_t g_mutex = nullptr;
std::atomic<bool> g_on{false};  // written by historyBegin, read by bleTask
HeapGate g_gate(kHeapLowBytes, kHeapRecoverBytes);
uint32_t g_unhealthySince = 0;
bool g_unhealthy = false;
uint32_t g_lastLogMs = 0;
bool g_lowWarned = false;
#ifndef WEBASTO_NO_WIFI
bool g_sntpStarted = false;
#endif
bool g_ntpSynced = false;  // stays false without WiFi: the phone is the only time source
uint32_t g_lastNtpPoll = 0;

struct Lock {
  Lock() { xSemaphoreTake(g_mutex, portMAX_DELAY); }
  ~Lock() { xSemaphoreGive(g_mutex); }
};

class RingSource : public Source {
 public:
  bool allowed() override { return g_on.load() && !g_gate.refusing(); }
  Plan plan(uint32_t nowMs, uint32_t maxAgeMs) override {
    Lock l;
    return g_hist.plan(nowMs, maxAgeMs);
  }
  uint8_t read(const Plan& p, uint16_t from, Record* out, uint8_t max) override {
    Lock l;
    uint8_t n = 0;
    for (; n < max && (uint32_t)from + n < p.total(); n++) {
      if (!g_hist.read(p, (uint16_t)(from + n), out[n])) out[n] = makeInvalid();  // aged out or torn
    }
    return n;
  }
};
RingSource g_source;

#ifndef WEBASTO_NO_WIFI
uint8_t linkState() {
#ifdef ENABLE_MQTT_CONTROL
  return netTaskLinkState();
#else
  return 0;
#endif
}
#endif  // WEBASTO_NO_WIFI

}  // namespace

void historyBegin() {
#if defined(HISTORY_DISABLE) && HISTORY_DISABLE
  Serial.println("[hist] DISABLED by build flag HISTORY_DISABLE");
#else
  g_mutex = xSemaphoreCreateMutex();
  if (!g_mutex || !g_hist.init(g_t1, kT1Slots)) {
    Serial.println("[hist] DISABLED: init failed");
    return;
  }
  const uint32_t t0 = millis();
  static WindowIo histIo(&g_io, 0, 0), tripIo(&g_io, 0, 0);
  if (g_io.open() && g_io.sectorCount() > kTripSectors + 2) {
    const uint32_t n = g_io.sectorCount();
    histIo = WindowIo(&g_io, 0, n - kTripSectors);
    tripIo = WindowIo(&g_io, n - kTripSectors, kTripSectors);
    g_histIo = &histIo;
    g_tripIo = &tripIo;
  }
  g_hist.attach(g_histIo);
  g_on.store(true);
  if (g_hist.logReady()) {
    const FlashLog& l = g_hist.log();
    Serial.printf("[hist] flash log: %u sectors, %u records stored (index %u..%u), opened in %u ms\n",
                  (unsigned)l.sectors(), (unsigned)(l.head() - l.oldest()), (unsigned)l.oldest(), (unsigned)l.head(),
                  (unsigned)(millis() - t0));
  } else {
    Serial.println("[hist] no usable partition `history` (OTA from an old table?): tier 1 only, 1 h, lost at restart");
  }
#endif
}

void historyService(uint32_t nowMs, const wh::SystemSnapshot& s) {
  const size_t freeB = esp_get_free_heap_size();
  if (g_gate.update(freeB)) {
    Serial.printf("[hist] downloads %s: free heap %u\n",
                  g_gate.refusing() ? "REFUSED (low heap)" : "allowed again", (unsigned)freeB);
  }
  if ((uint32_t)(nowMs - g_lastLogMs) >= kHeapLogPeriodMs) {
    g_lastLogMs = nowMs;
    Serial.printf("[diag] heap free=%u min=%u largest=%u\n", (unsigned)freeB,
                  (unsigned)esp_get_minimum_free_heap_size(),
                  (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_8BIT));
    if (esp_get_minimum_free_heap_size() < kHeapAllocMarginBytes && !g_lowWarned) {
      g_lowWarned = true;
      Serial.printf("[diag] WARNING minimum free heap %u is under the margin %u\n",
                    (unsigned)esp_get_minimum_free_heap_size(), (unsigned)kHeapAllocMarginBytes);
    }
  }
  if (!g_on.load()) return;

#ifndef WEBASTO_NO_WIFI
  if (!g_sntpStarted && linkState() >= 1) {
    g_sntpStarted = true;
    configTime(0, 0, "pool.ntp.org", "time.cloudflare.com");
    Serial.println("[hist] SNTP started");
  }
#endif
  if ((uint32_t)(nowMs - g_lastNtpPoll) >= kNtpPollMs) {  // system clock: NTP or the phone, also rebases the pair
    g_lastNtpPoll = nowMs;
    const time_t now = time(nullptr);
    if ((uint32_t)now >= kMinEpoch) {
      Lock l;
      g_hist.setTime((uint32_t)now, nowMs);  // also rebases the clock pair, see History::setTime
    }
#ifndef WEBASTO_NO_WIFI
    if (g_sntpStarted && !g_ntpSynced && sntp_get_sync_status() == SNTP_SYNC_STATUS_COMPLETED) {
      g_ntpSynced = true;
      Serial.printf("[hist] time from NTP: %u\n", (unsigned)time(nullptr));
    }
#endif
  }

  const wh::HeaterSnapshot& h = s.heater;
  if (h.healthy) g_unhealthy = false;
  else if (!g_unhealthy) {
    g_unhealthy = true;
    g_unhealthySince = nowMs;
  }
  Sample smp;
  smp.valid = !(g_unhealthy && (uint32_t)(nowMs - g_unhealthySince) > kUnhealthyMs);
  smp.phase = (uint8_t)h.phase;
  smp.powerRaw = h.powerRaw;
  smp.fuelUsedMl = h.fuelUsedMl;
  smp.interior_dC = s.interiorValid ? s.interior_dC : wh::kUnknownDC;
  smp.outside_dC = h.outside_dC.seen ? h.outside_dC.v : wh::kUnknownDC;
  if (h.starter_mV.fresh(nowMs, wh::kStarterMaxAgeMs)) smp.starter_mV = h.starter_mV.v;
  uint16_t boardMv = 0;
  if (wh::boardVoltage_mV(s, boardMv)) smp.board_mV = boardMv;  // Victron record, W-BUS build: the heater supply
  if (s.solar.fresh(nowMs, wh::kSolarMaxAgeMs)) {
    const wvic::Solar& sol = s.solar.v;
    if (sol.pvValid) smp.pv_W = sol.pv_W;
    if (sol.yieldValid) smp.yield_Wh = sol.yield_Wh > 0xFFFEu ? 0xFFFEu : (uint16_t)sol.yield_Wh;
  }
  Lock l;
  g_hist.advance(nowMs, smp);
}

uint8_t historySetPhoneTime(uint32_t epochS) {
  if (!g_on.load() || !g_mutex) return (uint8_t)wh::CmdResult::Unsupported;
  if (epochS < kMinEpoch) return (uint8_t)wh::CmdResult::Unsupported;
  if (g_ntpSynced) return (uint8_t)wh::CmdResult::NotAdopted;  // NTP is the better source
  const struct timeval tv = {(time_t)epochS, 0};
  settimeofday(&tv, nullptr);  // the system clock is the one source for the history anchors and the trip log
  Lock l;
  return g_hist.setTime(epochS, millis()) ? (uint8_t)wh::CmdResult::Ok : (uint8_t)wh::CmdResult::Unsupported;
}

wh::hist::NorIo* tripFlashIo() { return g_tripIo; }

bool clockEpoch(uint32_t* epochS) {
  const time_t now = time(nullptr);
  if ((uint32_t)now < kMinEpoch) return false;
  *epochS = (uint32_t)now;
  return true;
}

wh::hist::Source* historySource() {
#if defined(HISTORY_DISABLE) && HISTORY_DISABLE
  return nullptr;
#else
  return &g_source;
#endif
}

}  // namespace rx
