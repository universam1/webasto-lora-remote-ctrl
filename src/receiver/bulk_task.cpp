#include "bulk_task.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <esp_ota_ops.h>
#include <esp_timer.h>

#include <atomic>

#include "blelog.h"
#include "bulk_rx.h"
#include "fw_update.h"
#include "heater_types.h"
#include "task_stacks.h"
#include "transfer_guard.h"

namespace rx {
namespace {

using wh::CmdResult;
namespace bulk = wh::bulk;

constexpr size_t kSector = 4096;       // flash writes go out in whole sectors
constexpr size_t kHeapReserve = 24576;  // internal heap that must stay free after the buffers are taken
constexpr uint8_t kOutSlots = 8;       // notifications waiting for bleTask
constexpr uint8_t kFramesPerPass = 16;

struct Out {
  uint8_t n;
  uint8_t d[bulk::kNotifMax];
};

// All shared state is either atomic or owned by one side: the host task (onFrame) only pushes into the ring, the
// bulk task owns rx_ and the flash, bleTask only pops notifications and takes the end. start() and stop() run in
// bleTask and touch the task-owned state only while alive_ is false.
class Engine : public BleServer::BulkSink {
 public:
  uint8_t start(uint8_t mode, uint32_t total, uint16_t window) override {
    for (int i = 0; i < 20 && alive_.load() && abort_.load(); ++i) vTaskDelay(pdMS_TO_TICKS(5));  // an aborted task is leaving
    if (alive_.load() || !xfer::bulkClaim()) return (uint8_t)CmdResult::Busy;
    const uint8_t r = startClaimed(mode, total, window);
    if (r != (uint8_t)CmdResult::Ok) xfer::bulkRelease();
    return r;
  }

  uint8_t startClaimed(uint8_t mode, uint32_t total, uint16_t window) {
    if (fwu::blocked() || fwu::active()) return (uint8_t)CmdResult::Busy;  // heater runs, update or setup in progress
    const esp_partition_t* part = nullptr;
    if (mode == ble::BULK_MODE_FLASH) {
      part = esp_ota_get_next_update_partition(nullptr);
      if (!part || total > part->size) return (uint8_t)CmdResult::Unsupported;
    }
    const size_t ringCap = bulk::ringBytes(window);
    ringBuf_ = (uint8_t*)heap_caps_malloc(ringCap, MALLOC_CAP_8BIT);
    if (mode == ble::BULK_MODE_FLASH) sector_ = (uint8_t*)heap_caps_malloc(kSector, MALLOC_CAP_8BIT);
    if (!ringBuf_ || (mode == ble::BULK_MODE_FLASH && !sector_) ||
        heap_caps_get_free_size(MALLOC_CAP_8BIT) < kHeapReserve) {
      release();
      return (uint8_t)CmdResult::LowMemory;
    }
    otaOpen_ = false;
    if (mode == ble::BULK_MODE_FLASH) {
      if (esp_ota_begin(part, OTA_WITH_SEQUENTIAL_WRITES, &ota_) != ESP_OK) {
        release();
        return (uint8_t)CmdResult::LowMemory;
      }
      otaOpen_ = true;
    }
    mode_ = mode;
    sectorFill_ = 0;
    flashUs_ = 0;
    ring_.init(ringBuf_, ringCap);
    rx_.begin(total, window, millis());
    outHead_.store(0);
    outTail_.store(0);
    end_.store(-1);
    forced_.store(false);
    delivered_.store(false);
    abort_.store(false);
    alive_.store(true);
    open_.store(true);
    if (xTaskCreatePinnedToCore(entry, "bulkTask", rt::kStackBulk, this, 2, &task_, 1) != pdPASS) {
      open_.store(false);
      alive_.store(false);
      release();
      return (uint8_t)CmdResult::LowMemory;
    }
    blelog::logf("[bulk] start mode=%u total=%u window=%u ring=%u heap=%u\n", (unsigned)mode, (unsigned)total,
                 (unsigned)window, (unsigned)ringCap, (unsigned)heap_caps_get_free_size(MALLOC_CAP_8BIT));
    return (uint8_t)CmdResult::Ok;
  }

  void stop() override {
    if (!alive_.load()) return;
    abort_.store(true);  // the task polls it every 5 ms
  }

  void onFrame(const uint8_t* d, size_t n) override {
    inCb_.store(true);
    if (open_.load() && n > 4 && n <= bulk::kMaxFrame && ring_.push(d, n) && task_) xTaskNotifyGive(task_);
    inCb_.store(false);
  }

  size_t nextNotification(uint8_t* out, size_t max) override {
    const uint8_t h = outHead_.load(std::memory_order_relaxed);
    if (h == outTail_.load(std::memory_order_acquire)) return 0;
    const Out& o = out_[h % kOutSlots];
    const size_t n = o.n <= max ? o.n : 0;
    memcpy(out, o.d, n);
    outHead_.store((uint8_t)(h + 1), std::memory_order_release);
    return n;
  }

  bool endForced() const override { return forced_.load(); }
  void doneDelivered() override { delivered_.store(true); }

  bool takeEnd(uint8_t& result) override {
    const int r = end_.load();
    if (r < 0) return false;
    if (outHead_.load() != outTail_.load()) {
      if (!forced_.load()) return false;
      outHead_.store(outTail_.load());  // failed transfer: the client gets the result, not the leftover ACKs
    }
    end_.store(-1);
    result = (uint8_t)r;
    return true;
  }

 private:
  static void entry(void* self) { static_cast<Engine*>(self)->run(); }

  void release() {
    if (ringBuf_) heap_caps_free(ringBuf_);
    if (sector_) heap_caps_free(sector_);
    ringBuf_ = sector_ = nullptr;
    if (otaOpen_) esp_ota_abort(ota_);
    otaOpen_ = false;
  }

  // Moves what rx_ has due into the outbox for bleTask. A full outbox keeps the rest inside rx_.
  void fillOut(uint32_t now) {
    for (;;) {
      const uint8_t t = outTail_.load(std::memory_order_relaxed);
      if ((uint8_t)(t - outHead_.load(std::memory_order_acquire)) >= kOutSlots) return;
      Out& o = out_[t % kOutSlots];
      const size_t n = rx_.nextNotification(o.d, now);
      if (n == 0) return;
      o.n = (uint8_t)n;
      outTail_.store((uint8_t)(t + 1), std::memory_order_release);
    }
  }

  // Returns 0 or the CmdResult to end with.
  uint8_t flashWrite(const uint8_t* d, size_t n) {
    const int64_t t0 = esp_timer_get_time();
    const esp_err_t e = esp_ota_write(ota_, d, n);
    flashUs_ += (uint32_t)(esp_timer_get_time() - t0);
    if (e == ESP_OK) return 0;
    blelog::logf("[bulk] flash write failed: %s at %u\n", esp_err_to_name(e), (unsigned)rx_.expected());
    return e == ESP_ERR_OTA_VALIDATE_FAILED ? (uint8_t)CmdResult::Unsupported : (uint8_t)CmdResult::LowMemory;
  }

  uint8_t flashAppend(const uint8_t* p, size_t n) {
    while (n) {
      size_t k = kSector - sectorFill_;
      if (k > n) k = n;
      memcpy(sector_ + sectorFill_, p, k);
      sectorFill_ += k;
      p += k;
      n -= k;
      if (sectorFill_ == kSector) {
        const uint8_t r = flashWrite(sector_, kSector);
        sectorFill_ = 0;
        if (r) return r;
      }
    }
    return 0;
  }

  void run() {
    uint8_t frame[bulk::kMaxFrame];
    int result = -1;  // CmdResult to report, -1 = none (aborted)
    bool finalized = false;
    while (!abort_.load()) {
      uint32_t now = millis();
      // Same condition as the refusal at Test; a flash transfer must not outlive the start of the heater.
      if (mode_ == ble::BULK_MODE_FLASH && !rx_.complete() && fwu::blocked()) {
        blelog::logf("[bulk] heater or setup became active, transfer aborted\n");
        result = (int)CmdResult::Busy;
        break;
      }
      size_t n = 0;
      bool any = false;
      for (uint8_t i = 0; i < kFramesPerPass && ring_.pop(frame, bulk::kMaxFrame, n); ++i) {
        any = true;
        if (n == 0) continue;
        const uint8_t* p;
        size_t pn;
        if (rx_.onFrame(frame, n, now, p, pn) == bulk::Rx::Frame::Accepted && mode_ == ble::BULK_MODE_FLASH) {
          const uint8_t r = flashAppend(p, pn);
          if (r) {
            result = r;
            break;
          }
        }
        if (rx_.complete()) break;
      }
      if (result >= 0) break;
      if (rx_.complete() && !finalized) {
        if (mode_ == ble::BULK_MODE_FLASH && sectorFill_) {
          const uint8_t r = flashWrite(sector_, sectorFill_);
          sectorFill_ = 0;
          if (r) {
            result = r;
            break;
          }
        }
        rx_.finalize((flashUs_ + 500) / 1000);
        finalized = true;
      }
      fillOut(now);
      if (delivered_.load() && !rx_.delivered()) rx_.markDelivered();  // bleTask sent DONE
      if (rx_.delivered()) {
        result = (int)CmdResult::Ok;
        break;
      }
      if (rx_.timedOut(now)) {
        if (rx_.complete()) blelog::logf("[bulk] DONE was not delivered within %u ms\n", (unsigned)bulk::kDoneTimeoutMs);
        result = (int)CmdResult::Timeout;
        break;
      }
      if (!any) ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(5));
    }
    const bool aborted = abort_.load();
    open_.store(false);
    while (inCb_.load()) vTaskDelay(1);  // a frame may still be inside the host callback
    blelog::logf("[bulk] end result=%d bytes=%u rxMs=%u flashMs=%u drops=%u%s\n", result, (unsigned)rx_.expected(),
                 (unsigned)rx_.rxMs(), (unsigned)((flashUs_ + 500) / 1000), (unsigned)ring_.dropped(),
                 aborted ? " (aborted)" : "");
    release();
    if (!aborted && result >= 0) {
      forced_.store(result != (int)CmdResult::Ok);
      end_.store(result);
    }
    task_ = nullptr;
    xfer::bulkRelease();
    alive_.store(false);
    vTaskDelete(nullptr);
  }

  std::atomic<bool> alive_{false};  // the task exists
  std::atomic<bool> open_{false};   // frames are taken into the ring
  std::atomic<bool> inCb_{false};   // the host task is inside onFrame()
  std::atomic<bool> abort_{false};
  std::atomic<int> end_{-1};        // CmdResult of a transfer that ended by itself
  std::atomic<bool> forced_{false};     // ended with a failure: notifications not yet sent are dropped
  std::atomic<bool> delivered_{false};  // bleTask notified DONE
  std::atomic<uint8_t> outHead_{0};
  std::atomic<uint8_t> outTail_{0};
  Out out_[kOutSlots];
  TaskHandle_t task_ = nullptr;
  bulk::Rx rx_;
  bulk::Ring ring_;
  uint8_t* ringBuf_ = nullptr;
  uint8_t* sector_ = nullptr;
  size_t sectorFill_ = 0;
  uint32_t flashUs_ = 0;
  uint8_t mode_ = 0;
  esp_ota_handle_t ota_ = 0;
  bool otaOpen_ = false;
};

Engine g_engine;

}  // namespace

BleServer::BulkSink* bulkSink() { return &g_engine; }

}  // namespace rx

#endif  // ENABLE_BLE
