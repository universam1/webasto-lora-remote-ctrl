#include "bulk_task.h"

#if defined(ENABLE_BLE) && ENABLE_BLE

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <esp_ota_ops.h>
#include <esp_system.h>
#include <esp_timer.h>
#include <miniz.h>
#include <psa/crypto.h>

#include <atomic>

#include "blelog.h"
#include "bulk_rx.h"
#include "fw_update.h"
#include "heater_types.h"
#include "ota_xfer.h"
#include "task_stacks.h"
#include "transfer_guard.h"

namespace xfer {
namespace {

using wh::CmdResult;
namespace bulk = wh::bulk;
namespace ota = wh::ota;

constexpr size_t kSector = ota::kSector;  // flash writes go out in whole sectors
constexpr size_t kHeapReserve = 24576;    // internal heap that must stay free after the buffers are taken
constexpr uint8_t kOutSlots = 8;          // notifications waiting for bleTask
constexpr uint8_t kFramesPerPass = 16;
constexpr uint8_t kModeUpdate = 2;        // internal mode next to ble::BULK_MODE_SINK and BULK_MODE_FLASH

struct Out {
  uint8_t n;
  uint8_t d[bulk::kNotifMax];
};

// esp_ota_write with the time spent inside it.
struct FlashWriter {
  esp_ota_handle_t h = 0;
  uint32_t us = 0;
  esp_err_t err = ESP_OK;
  bool write(const uint8_t* d, size_t n) {
    const int64_t t0 = esp_timer_get_time();
    err = esp_ota_write(h, d, n);
    us += (uint32_t)(esp_timer_get_time() - t0);
    return err == ESP_OK;
  }
};

// Running SHA-256 through PSA (psa_crypto_init runs in BleServer::startStack).
struct PsaHash {
  psa_hash_operation_t op = PSA_HASH_OPERATION_INIT;
  bool open = false;
  bool failed = false;
  bool begin() {
    op = PSA_HASH_OPERATION_INIT;
    failed = false;
    open = psa_hash_setup(&op, PSA_ALG_SHA_256) == PSA_SUCCESS;
    return open;
  }
  void update(const uint8_t* p, size_t n) {
    if (!failed && psa_hash_update(&op, p, n) != PSA_SUCCESS) failed = true;
  }
  bool finish(uint8_t out[ota::kShaLen]) {
    size_t n = 0;
    const bool ok = !failed && psa_hash_finish(&op, out, ota::kShaLen, &n) == PSA_SUCCESS && n == ota::kShaLen;
    open = false;
    return ok;
  }
  void abort() {
    if (open) psa_hash_abort(&op);
    open = false;
  }
};

// ROM tinfl_decompress (ESP32 mask ROM, no malloc variant): the state struct (about 11 KB) and the 32 KB dictionary
// belong to the caller. The dictionary is the circular output buffer of ota::Inflater.
struct TinflStep {
  tinfl_decompressor* d = nullptr;
  ota::Step step(const uint8_t* in, size_t* inLen, uint8_t* dict, uint8_t* out, size_t* outLen) {
    const tinfl_status s = tinfl_decompress(d, in, inLen, dict, out, outLen,
                                            TINFL_FLAG_PARSE_ZLIB_HEADER | TINFL_FLAG_HAS_MORE_INPUT);
    switch (s) {
      case TINFL_STATUS_DONE: return ota::Step::Done;
      case TINFL_STATUS_NEEDS_MORE_INPUT: return ota::Step::NeedInput;
      case TINFL_STATUS_HAS_MORE_OUTPUT: return ota::Step::MoreOutput;
      default: return ota::Step::Error;
    }
  }
};

using Pipe = ota::ImagePipe<PsaHash, FlashWriter>;
using Inflate = ota::Inflater<TinflStep, Pipe>;

// All shared state is either atomic or owned by one side: the host task (onFrame) only pushes into the ring, the
// bulk task owns rx_ and the flash, bleTask only pops notifications and takes the end. start() and stop() run in
// bleTask and touch the task-owned state only while alive_ is false.
class Engine : public BleServer::BulkSink {
 public:
  uint8_t start(uint8_t mode, uint32_t total, uint16_t window) override { return open(mode, total, window, nullptr); }

  uint8_t startOta(const ota::Start& p) override { return open(kModeUpdate, p.wireSize, p.window, &p); }

  uint8_t open(uint8_t mode, uint32_t total, uint16_t window, const ota::Start* p) {
    for (int i = 0; i < 20 && alive_.load() && abort_.load(); ++i) vTaskDelay(pdMS_TO_TICKS(5));  // an aborted task is leaving
    if (alive_.load() || !xfer::bulkClaim()) return (uint8_t)CmdResult::Busy;
    const uint8_t r = openClaimed(mode, total, window, p);
    if (r != (uint8_t)CmdResult::Ok) xfer::bulkRelease();
    return r;
  }

  uint8_t openClaimed(uint8_t mode, uint32_t total, uint16_t window, const ota::Start* p) {
    if (fwu::blocked() || fwu::busy()) return (uint8_t)CmdResult::Busy;  // heater runs, update (also while it restarts) or setup in progress
    const bool update = mode == kModeUpdate;
    const bool flash = update || mode == ble::BULK_MODE_FLASH;
    const bool zlib = update && p->zlib();
    part_ = nullptr;
    if (flash) {
      part_ = esp_ota_get_next_update_partition(nullptr);
      if (!part_ || (update ? p->imageSize : total) > part_->size) return (uint8_t)CmdResult::Unsupported;
    }
    const size_t ringCap = bulk::ringBytes(window);
    const size_t stack = update ? rt::kStackBulkOta : rt::kStackBulk;
    if (zlib) {  // the big blocks first, they need contiguous memory
      dict_ = (uint8_t*)heap_caps_malloc(ota::kDictSize, MALLOC_CAP_8BIT);
      tinfl_ = (tinfl_decompressor*)heap_caps_malloc(sizeof(tinfl_decompressor), MALLOC_CAP_8BIT);
    }
    ringBuf_ = (uint8_t*)heap_caps_malloc(ringCap, MALLOC_CAP_8BIT);
    if (flash) sector_ = (uint8_t*)heap_caps_malloc(kSector, MALLOC_CAP_8BIT);
    const size_t freeHeap = heap_caps_get_free_size(MALLOC_CAP_8BIT);
    const size_t maxBlock = heap_caps_get_largest_free_block(MALLOC_CAP_8BIT);
    if (!ringBuf_ || (flash && !sector_) || (zlib && (!dict_ || !tinfl_)) ||
        freeHeap < kHeapReserve + (update ? stack : 0)) {
      blelog::logf("[bulk] no memory: ring=%d sector=%d dict=%d tinfl=%d free=%u block=%u\n", ringBuf_ != nullptr,
                   sector_ != nullptr, dict_ != nullptr, tinfl_ != nullptr, (unsigned)freeHeap, (unsigned)maxBlock);
      release();
      return (uint8_t)CmdResult::LowMemory;
    }
    otaOpen_ = false;
    flashW_ = FlashWriter();
    if (flash) {
      if (esp_ota_begin(part_, OTA_WITH_SEQUENTIAL_WRITES, &flashW_.h) != ESP_OK) {
        release();
        return (uint8_t)CmdResult::LowMemory;
      }
      otaOpen_ = true;
    }
    if (update) {
      otaP_ = *p;
      if (psa_crypto_init() != PSA_SUCCESS || !hash_.begin()) {
        release();
        return (uint8_t)CmdResult::LowMemory;
      }
      pipe_.begin(&hash_, &flashW_, sector_, p->imageSize);
      if (zlib) {
        tinfl_init(tinfl_);
        step_.d = tinfl_;
        infl_.begin(&step_, &pipe_, dict_);
      }
      phase_.begin();
    }
    mode_ = mode;
    sectorFill_ = 0;
    ring_.init(ringBuf_, ringCap);
    rx_.begin(total, window, millis());
    outHead_.store(0);
    outTail_.store(0);
    end_.store(-1);
    forced_.store(false);
    delivered_.store(false);
    finishReq_.store(false);
    otaMode_.store(update);
    abort_.store(false);
    alive_.store(true);
    open_.store(true);
    if (xTaskCreatePinnedToCore(entry, "bulkTask", (uint32_t)stack, this, 2, &task_, 1) != pdPASS) {
      open_.store(false);
      alive_.store(false);
      release();
      return (uint8_t)CmdResult::LowMemory;
    }
    blelog::logf("[bulk] start mode=%u total=%u window=%u ring=%u heap=%u block=%u\n", (unsigned)mode, (unsigned)total,
                 (unsigned)window, (unsigned)ringCap, (unsigned)freeHeap, (unsigned)maxBlock);
    if (update)
      blelog::logf("[ota] start role=%u zlib=%d wire=%u image=%u\n", (unsigned)p->role, (int)zlib, (unsigned)p->wireSize,
                   (unsigned)p->imageSize);
    return (uint8_t)CmdResult::Ok;
  }

  void stop() override {
    if (!alive_.load()) return;
    abort_.store(true);  // the task polls it every 5 ms; a committed update ignores it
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
  bool keepOpen() const override { return otaMode_.load(); }

  // Accepted once the DONE notification went out; the task then verifies, commits and restarts.
  uint8_t finishOta() override {
    if (!otaMode_.load()) return (uint8_t)CmdResult::Unsupported;
    if (!alive_.load() || !delivered_.load() || finishReq_.exchange(true)) return (uint8_t)CmdResult::Busy;
    return (uint8_t)CmdResult::Ok;
  }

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

  void freeBuffers() {
    if (ringBuf_) heap_caps_free(ringBuf_);
    if (sector_) heap_caps_free(sector_);
    if (dict_) heap_caps_free(dict_);
    if (tinfl_) heap_caps_free(tinfl_);
    ringBuf_ = sector_ = dict_ = nullptr;
    tinfl_ = nullptr;
  }

  void release() {
    freeBuffers();
    hash_.abort();
    if (otaOpen_) esp_ota_abort(flashW_.h);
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
  uint8_t flashFailed() {
    blelog::logf("[bulk] flash write failed: %s at %u\n", esp_err_to_name(flashW_.err), (unsigned)rx_.expected());
    return flashW_.err == ESP_ERR_OTA_VALIDATE_FAILED ? (uint8_t)CmdResult::Unsupported : (uint8_t)CmdResult::LowMemory;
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
        sectorFill_ = 0;
        if (!flashW_.write(sector_, kSector)) return flashFailed();
      }
    }
    return 0;
  }

  // Update: an error of the pipe or the inflate step ends the transfer.
  uint8_t updateFailed(ota::Err e) {
    if (e == ota::Err::None) return hash_.failed ? (uint8_t)CmdResult::LowMemory : 0;
    if (e == ota::Err::Flash) return flashFailed();
    blelog::logf("[ota] %s at wire byte %u, image byte %u\n", ota::errText(e), (unsigned)rx_.expected(),
                 (unsigned)pipe_.written());
    return (uint8_t)CmdResult::Unsupported;
  }

  uint8_t updateConsume(const uint8_t* p, size_t n) {
    return updateFailed(otaP_.zlib() ? infl_.feed(p, n) : pipe_.push(p, n));
  }

  // All wire bytes are in: the stream must have ended, the last sector goes out, the digest is taken.
  uint8_t updateDataEnd() {
    ota::Err e = otaP_.zlib() ? infl_.finish() : ota::Err::None;
    if (e == ota::Err::None) e = pipe_.finish();
    const uint8_t r = updateFailed(e);
    if (r) return r;
    if (!hash_.finish(digest_)) return (uint8_t)CmdResult::LowMemory;
    return 0;
  }

  // OtaFinish: hash, image validation, boot partition. Returns 0 or the CmdResult to end with; the running slot is
  // untouched on a failure.
  uint8_t updateCommit() {
    if (memcmp(digest_, otaP_.sha, ota::kShaLen) != 0) {
      blelog::logf("[ota] hash mismatch\n");
      return (uint8_t)CmdResult::Unsupported;
    }
    esp_err_t e = esp_ota_end(flashW_.h);
    otaOpen_ = false;  // the handle is gone, success or not
    if (e != ESP_OK) {
      blelog::logf("[ota] image validation failed: %s\n", esp_err_to_name(e));
      return e == ESP_ERR_OTA_VALIDATE_FAILED ? (uint8_t)CmdResult::Unsupported : (uint8_t)CmdResult::LowMemory;
    }
    esp_app_desc_t running = {}, image = {};
    const esp_partition_t* self = esp_ota_get_running_partition();
    if (!self || esp_ota_get_partition_description(self, &running) != ESP_OK ||
        esp_ota_get_partition_description(part_, &image) != ESP_OK || !ota::sameBuild(running.project_name, image.project_name)) {
      blelog::logf("[ota] role mismatch: running=%.32s image=%.32s\n", running.project_name, image.project_name);
      return (uint8_t)CmdResult::Unsupported;
    }
    // A closed link, an abort or the heater starting while the image was verified ends the update here.
    if (abort_.load()) {
      blelog::logf("[ota] aborted before the boot partition was set\n");
      return (uint8_t)CmdResult::Busy;
    }
    if (fwu::blocked()) {
      blelog::logf("[ota] heater or setup became active, boot partition not set\n");
      return (uint8_t)CmdResult::Busy;
    }
    e = esp_ota_set_boot_partition(part_);
    if (e != ESP_OK) {
      blelog::logf("[ota] set boot partition failed: %s\n", esp_err_to_name(e));
      return (uint8_t)CmdResult::LowMemory;
    }
    return 0;
  }

  // The update is installed: the result leaves over BLE, then the device restarts (not while the heater runs).
  void restartSoon() {
    blelog::logf("[ota] installed, restart in %u ms\n", (unsigned)ota::kRestartDelayMs);
    end_.store((int)CmdResult::Ok);
    vTaskDelay(pdMS_TO_TICKS(ota::kRestartDelayMs));
    while (fwu::blocked()) vTaskDelay(pdMS_TO_TICKS(1000));
    esp_restart();
  }

  // The update data is complete and delivered: the receive buffers are not needed any more while OtaFinish is awaited.
  void enterAwaitFinish(uint32_t now) {
    open_.store(false);
    while (inCb_.load()) vTaskDelay(1);  // a frame may still be inside the host callback
    freeBuffers();
    phase_.dataDone(now);
  }

  void run() {
    uint8_t frame[bulk::kMaxFrame];
    int result = -1;  // CmdResult to report, -1 = none (aborted)
    bool finalized = false;
    bool awaiting = false;
    const bool update = mode_ == kModeUpdate;
    while (!abort_.load()) {
      uint32_t now = millis();
      // Same condition as the refusal at start; a flash transfer must not outlive the start of the heater.
      if (((mode_ == ble::BULK_MODE_FLASH && !rx_.complete()) || update) && fwu::blocked()) {
        blelog::logf("[bulk] heater or setup became active, transfer aborted\n");
        result = (int)CmdResult::Busy;
        break;
      }
      size_t n = 0;
      bool any = false;
      if (!awaiting) {
        for (uint8_t i = 0; i < kFramesPerPass && ring_.pop(frame, bulk::kMaxFrame, n); ++i) {
          any = true;
          if (n == 0) continue;
          const uint8_t* p;
          size_t pn;
          if (rx_.onFrame(frame, n, now, p, pn) == bulk::Rx::Frame::Accepted && mode_ != ble::BULK_MODE_SINK) {
            const uint8_t r = update ? updateConsume(p, pn) : flashAppend(p, pn);
            if (r) {
              result = r;
              break;
            }
          }
          if (rx_.complete()) break;
        }
        if (result >= 0) break;
        if (rx_.complete() && !finalized) {
          uint8_t r = 0;
          if (update) {
            r = updateDataEnd();
          } else if (mode_ == ble::BULK_MODE_FLASH && sectorFill_) {
            const size_t k = sectorFill_;
            sectorFill_ = 0;
            if (!flashW_.write(sector_, k)) r = flashFailed();
          }
          if (r) {
            result = r;
            break;
          }
          rx_.finalize((flashW_.us + 500) / 1000);
          finalized = true;
        }
      }
      fillOut(now);
      if (delivered_.load() && !rx_.delivered()) rx_.markDelivered();  // bleTask sent DONE
      if (rx_.delivered()) {
        if (!update) {
          result = (int)CmdResult::Ok;
          break;
        }
        if (!awaiting) {
          awaiting = true;
          enterAwaitFinish(now);
        }
      }
      if (awaiting) {
        if (finishReq_.load() && phase_.takeFinish()) {
          const uint8_t r = updateCommit();
          if (r) {
            result = r;
            break;
          }
          restartSoon();  // does not return
        }
        if (phase_.finishTimedOut(now)) {
          blelog::logf("[ota] OtaFinish did not arrive within %u ms\n", (unsigned)ota::kFinishTimeoutMs);
          result = (int)CmdResult::Timeout;
          break;
        }
      } else if (rx_.timedOut(now)) {
        if (rx_.complete()) blelog::logf("[bulk] DONE was not delivered within %u ms\n", (unsigned)bulk::kDoneTimeoutMs);
        result = (int)CmdResult::Timeout;
        break;
      }
      if (!any) ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(5));
    }
    const bool aborted = abort_.load();
    open_.store(false);
    while (inCb_.load()) vTaskDelay(1);  // a frame may still be inside the host callback
    blelog::logf("[bulk] end result=%d bytes=%u rxMs=%u flashMs=%u drops=%u stackFree=%u%s\n", result,
                 (unsigned)rx_.expected(), (unsigned)rx_.rxMs(), (unsigned)((flashW_.us + 500) / 1000),
                 (unsigned)ring_.dropped(), (unsigned)uxTaskGetStackHighWaterMark(nullptr), aborted ? " (aborted)" : "");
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
  std::atomic<bool> otaMode_{false};    // the open transfer is an update
  std::atomic<bool> finishReq_{false};  // OtaFinish accepted
  std::atomic<uint8_t> outHead_{0};
  std::atomic<uint8_t> outTail_{0};
  Out out_[kOutSlots];
  TaskHandle_t task_ = nullptr;
  bulk::Rx rx_;
  bulk::Ring ring_;
  uint8_t* ringBuf_ = nullptr;
  uint8_t* sector_ = nullptr;
  uint8_t* dict_ = nullptr;
  tinfl_decompressor* tinfl_ = nullptr;
  size_t sectorFill_ = 0;
  uint8_t mode_ = 0;
  const esp_partition_t* part_ = nullptr;
  bool otaOpen_ = false;
  FlashWriter flashW_;
  PsaHash hash_;
  TinflStep step_;
  Pipe pipe_;
  Inflate infl_;
  ota::Start otaP_;
  ota::Phase phase_;
  uint8_t digest_[ota::kShaLen] = {0};
};

Engine g_engine;

}  // namespace

BleServer::BulkSink* bulkSink() { return &g_engine; }

}  // namespace xfer

#endif  // ENABLE_BLE
