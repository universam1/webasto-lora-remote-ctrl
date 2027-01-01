#pragma once
// BLE GATT server (esp-nimble-cpp on the IDF NimBLE host) shared by sender and receiver.
// The body is compiled only with -D ENABLE_BLE=1; otherwise this header declares nothing.
//
// SECURITY: no BLE pairing. A client authenticates on the Auth characteristic with a key derived
// from the passphrase in the app, stored in NVS by the setup; all other traffic is sealed per connection (docs/ble.md).
//
// THREADING (read this):
//  * NimBLE callbacks (onConnect, onWrite, ...) run in the NimBLE host task. They never block,
//    never call notify() and never do crypto: they claim / free a connection slot (atomics) and
//    copy incoming frames into a lock-free single-producer/single-consumer ring.
//  * service(now) and notifyResult() are the ONLY places that call notify() / setValue() and the
//    only ones that touch the sessions. The coordinator must call them from one single task
//    (service() about every 100 ms). They never block. Do not call them from any other context.
//  * The getters are safe from any task.
#if defined(ENABLE_BLE) && ENABLE_BLE

#include <stddef.h>
#include <stdint.h>

#include <atomic>

#include "../webasto_core/adv_burst.h"
#include "../webasto_core/ble_profile.h"
#include "../webasto_core/ble_session.h"
#include "../webasto_core/bulk_rx.h"
#include "../webasto_core/conn_idle.h"
#include "../webasto_core/ota_xfer.h"
#include "../rt/command_queue.h"
#include "../rt/commands.h"
#include "../webasto_core/history_download.h"
#include "../webasto_core/trip_ble.h"
#include "ble_cmd.h"

#ifndef BLE_STATUS_MIN_INTERVAL_MS
#define BLE_STATUS_MIN_INTERVAL_MS 1000u  // plain value changes
#endif
#ifndef BLE_STATUS_HEARTBEAT_MS
#define BLE_STATUS_HEARTBEAT_MS 5000u  // while subscribed, even when unchanged
#endif

class NimBLEServer;
class NimBLECharacteristic;

class BleServer {
 public:
  // Bulk transfer (OP_BULK, docs/ble.md). The role installs one sink; without it OP_BULK is answered Unsupported.
  // Threads as in the header comment: onFrame() runs in the NimBLE host task and only copies; everything
  // else runs in the owner task and must not block.
  class BulkSink {
   public:
    virtual ~BulkSink() {}
    // TEST accepted? Returns a wh::CmdResult value, Ok = ready for frames.
    virtual uint8_t start(uint8_t mode, uint32_t total, uint16_t window) = 0;
    // ABORT, link lost or stack stop: end the transfer without a result. Idempotent.
    virtual void stop() = 0;
    // Host task. A data frame [offset u32][payload] of the connection that opened the transfer.
    virtual void onFrame(const uint8_t* d, size_t n) = 0;
    // Next ACK / NAK / DONE for the client (ble::BulkNotif first byte), its length, 0 when none.
    virtual size_t nextNotification(uint8_t* out, size_t max) = 0;
    // True once when the transfer ended by itself and all notifications were handed out; result is a wh::CmdResult
    // value (Ok after DONE, Timeout, LowMemory ...).
    virtual bool takeEnd(uint8_t& result) = 0;
    // True while the end is a failure: undelivered notifications are dropped and takeEnd() does not wait for them.
    virtual bool endForced() const = 0;
    // The DONE notification went out.
    virtual void doneDelivered() = 0;
    // OtaStart (sub 2), arguments already checked (role, flags, sizes). Returns a wh::CmdResult value, Ok = ready.
    virtual uint8_t startOta(const wh::ota::Start&) { return (uint8_t)wh::CmdResult::Unsupported; }
    // OtaFinish (sub 3): Ok when the update waits for it (the work runs in the sink's task, the result arrives
    // through takeEnd()), Busy while data is still coming, Unsupported when no update is open.
    virtual uint8_t finishOta() { return (uint8_t)wh::CmdResult::Unsupported; }
    // True while the transfer stays open after a takeEnd() with Ok (an update waiting for OtaFinish).
    virtual bool keepOpen() const { return false; }
  };
  void setBulkSink(BulkSink* s) { bulk_ = s; }
  // True while a transfer is open: the owner task should call service() every few ms instead of every 100 ms.
  bool bulkOpen() const { return bulkHandle_.load() >= 0; }

  using CommandQueue = rt::CommandQueue<rt::Command, 8>;
  using StatusProvider = bool (*)(uint8_t out[ble::kStatusLen]);

  // role: ble::Role, transport: ble::Transport, fw: ASCII (max 16 bytes used),
  // deviceName: "Webasto-RX" / "Webasto-TX", key: K from NVS (secrets::bleKey), random when not set up. `cmdQueue` must outlive the server. Call once from
  // setup() or the BLE owner task.
  bool begin(CommandQueue& cmdQueue, uint8_t role, uint8_t transport, const char* fw,
             const char* deviceName, const uint8_t key[ble::auth::kKeyLen]);

  // Light sleep (no 32 kHz crystal): BLE must be fully off. stop() drops all links and deinits the
  // stack; start() brings it back with the key from begin(). Owner task only.
  void stop();
  bool start();
  bool running() const { return chrStatus_ != nullptr; }

  void setStatusProvider(StatusProvider p) { provider_ = p; }
  // Receiver only: source of OP_HISTORY_GET. Without it (sender) the op is answered with Unsupported.
  void setHistorySource(wh::hist::Source* s) { history_ = s; }
  // Receiver only: source of OP_TRIPS_GET (the trip list). Without it the op is answered with Unsupported.
  void setTripSource(wh::trip::TripSource* s) { trips_ = s; }
  // Provisioning (lib/webasto_core/prov.h). The handler runs in the owner task for OP_PROV_SET / CLEAR / COMMIT
  // from a connection that authenticated with the code key, and returns a wh::CmdResult value (1 = Ok).
  using ProvHandler = uint8_t (*)(uint8_t op, const uint8_t* args, size_t n);
  void setProvHandler(ProvHandler h) { provHandler_ = h; }
  // Owner task. While open, every new handshake uses kp (the key from the code) instead of K, and only those
  // connections may use the provisioning ops. closeProvisioning() drops them.
  // OP_UPDATE: runs in the owner task and returns a wh::CmdResult value, Ok = started (QUEUED goes out here, the
  // end result is pushed by the updater into the result queue).
  using UpdateHandler = uint8_t (*)(uint8_t tag);
  void setUpdateHandler(UpdateHandler h) { updateHandler_ = h; }
  // OP_NET_SET / OP_NET_COMMIT from a normal (K) connection: same signature as ProvHandler.
  void setNetHandler(ProvHandler h) { netHandler_ = h; }
  // Receiver only: OP_VICTRON_SET from a normal connection, same signature. Without it the op is Unsupported.
  void setVictronHandler(ProvHandler h) { victronHandler_ = h; }
  // Receiver only: OP_CONSOLE, same signature (op, ASCII command). Without it the op is Unsupported.
  void setConsoleHandler(ProvHandler h) { consoleHandler_ = h; }
  // Light only: OP_LIGHT, same signature.
  void setLightHandler(ProvHandler h) { lightHandler_ = h; }
  // Receiver only: log source. src() copies up to max bytes of whole lines into out and returns the count;
  // enable(true/false) is called when the first client subscribes / the last one leaves. Owner task.
  using LogSource = size_t (*)(uint8_t* out, size_t max);
  using LogEnable = void (*)(bool on);
  void setLogSource(LogSource src, LogEnable enable) {
    logSrc_ = src;
    logEn_ = enable;
  }
  // Receiver only: OP_TIME_SET [epoch u32]. Returns a wh::CmdResult. Without it the op is answered Unsupported.
  using TimeHandler = uint8_t (*)(uint32_t epochS);
  void setTimeHandler(TimeHandler h) { timeHandler_ = h; }
  void openProvisioning(const uint8_t kp[ble::auth::kKeyLen]);
  // Light (no display): the setup window without a code. A connection first exchanges P-256 keys (MsgKeyx), its
  // handshake then uses the derived key.
  void openProvisioningEcdh();
  void closeProvisioning();
  bool provisioning() const { return provOpen_; }

  // Owner task, about every 100 ms. Non blocking. now = millis().
  void service(uint32_t now);
  // Owner task (same one as service()). Seals and notifies the result to every authenticated link.
  void notifyResult(const rt::CmdEvent& ev);
  // Receiver, owner task: start the short advertising burst (adv_burst.h) again. Does nothing while a client is
  // connected or the stack is off.
  void restartBurst(uint32_t now);
  // Receiver, owner task: let service() switch the BT controller's modem sleep on whenever modem_sleep.h allows it.
  // Off by default (sender): the controller then never sleeps. No effect without CONFIG_BTDM_CTRL_MODEM_SLEEP.
  void enableModemSleep(bool on) { modemSleepWanted_ = on; }

  bool connected() const { return connCount_.load() > 0; }
  // millis() of the last connect, authentication or command. 0 if never.
  uint32_t lastActivityMs() const { return lastActivity_.load(); }

  // Internal, used by the NimBLE callbacks (public only because the callback classes are
  // private to the .cpp). Host task only.
  void onConnected(uint16_t handle);
  void onDisconnected(uint16_t handle);
  void onWrite(uint8_t chr, uint16_t handle, const uint8_t* data, size_t len);
  void onSubscribed(uint16_t handle, bool on);
  void onBulkWrite(uint16_t handle, const uint8_t* data, size_t len);
  void onLogSubscribed(uint16_t handle, bool on);
  void onConnUpdate(uint16_t handle, uint16_t interval, uint16_t latency, uint16_t timeout);
  void touch();

 private:
  static constexpr uint8_t kMaxConn = 3;
  static constexpr uint8_t kRing = 8;
  static constexpr uint8_t kInMax = 244;  // largest incoming frame: a sealed command of 224 bytes (provisioning), 20 bytes overhead

  enum Ev : uint8_t { EvWrite = 1, EvSub = 2 };
  struct InEvent {
    uint8_t type;
    uint8_t chr;  // ble::auth::Chr, or 7 for Auth
    uint8_t len;
    uint16_t handle;
    uint8_t data[kInMax];
  };

  enum AuthState : uint8_t { AuthNone = 0, AuthChallenged, AuthReady };
  struct ConnSlot {
    std::atomic<int32_t> handle{-1};  // host task claims / frees
    // Owner-task state; reset when `handle` differs from `seen`.
    int32_t seen = -1;
    uint32_t sinceMs = 0;
    AuthState state = AuthNone;
    bool statusSub = false;
    bool logSub = false;
    bool sendStatusNow = false;
    bool prov = false;  // handshake ran with the code key or the exchanged key
    bool hasKx = false;
    uint8_t kx[ble::auth::kKeyLen];
    const uint8_t* key = nullptr;  // key of this handshake
    ble::ConnIdle conn;  // connection parameter set of this link
    std::atomic<uint16_t> updInterval{0};  // last interval the stack reported (host task writes, owner task takes), 0 = none
    ble::auth::Session sess;
  };

  bool startStack();
  void pushIn(const InEvent& ev);
  bool popIn(InEvent& ev);
  ConnSlot* slotFor(uint16_t handle);
  void syncSlots(uint32_t now);
  void handleIn(const InEvent& ev, uint32_t now);
  void handleAuth(ConnSlot& s, const uint8_t* d, size_t n);
  void handleCommand(ConnSlot& s, const uint8_t* d, size_t n);
  bool sealNotify(ConnSlot& s, NimBLECharacteristic* chr, uint8_t aad, const uint8_t* pt, size_t n);
  void drop(ConnSlot& s);
  void serviceStatus(uint32_t now);
  void handleBulk(ConnSlot& s, const uint8_t* pt, size_t len);
  void bulkOpened(ConnSlot& s, uint8_t tag, rt::CmdEvent& ev);
  void serviceBulk();
  void serviceConn(uint32_t now);
  ble::ConnResult requestConn(uint16_t handle, ble::ConnMode mode);
  void logConnUpdate();
  void closeBulk();
  void logBulkLink(const char* what);

  NimBLEServer* server_ = nullptr;
  NimBLECharacteristic* chrAuth_ = nullptr;
  NimBLECharacteristic* chrStatus_ = nullptr;
  NimBLECharacteristic* chrResult_ = nullptr;
  NimBLECharacteristic* chrHistory_ = nullptr;
  NimBLECharacteristic* chrLog_ = nullptr;
  NimBLECharacteristic* chrBulk_ = nullptr;
  CommandQueue* queue_ = nullptr;
  StatusProvider provider_ = nullptr;
  uint8_t key_[ble::auth::kKeyLen] = {0};
  uint8_t provKey_[ble::auth::kKeyLen] = {0};
  bool provOpen_ = false;
  bool provEcdh_ = false;
  ProvHandler provHandler_ = nullptr;
  UpdateHandler updateHandler_ = nullptr;
  ProvHandler netHandler_ = nullptr;
  ProvHandler victronHandler_ = nullptr;
  ProvHandler consoleHandler_ = nullptr;
  ProvHandler lightHandler_ = nullptr;
  LogSource logSrc_ = nullptr;
  LogEnable logEn_ = nullptr;
  uint8_t logBuf_[224];   // chunk waiting for a retry
  size_t logLen_ = 0;
  uint8_t logSent_ = 0;   // bit per slot that already got logBuf_
  bool logOn_ = false;
  void serviceLog();
  TimeHandler timeHandler_ = nullptr;
  uint8_t info_[3 + 16] = {0};
  const char* name_ = nullptr;  // caller's buffer, must outlive the server
  size_t infoLen_ = 0;

  ble::AdvBurst burst_;  // owner task
  bool idleEnabled_ = false;  // receiver: idle connection parameters (conn_idle.h)
  bool modemSleepWanted_ = false;  // owner task, enableModemSleep()
  bool modemSleep_ = false;        // owner task: controller modem sleep currently on
  std::atomic<uint32_t> lastLinkChange_{0};  // millis() of the last connect, disconnect or stack start
  void setModemSleep(bool on);
  // Last connection update the stack reported (host task writes, service() logs): interval | latency << 16, timeout.
  std::atomic<uint32_t> updIntervalLatency_{0};
  std::atomic<uint16_t> updTimeout_{0};
  std::atomic<uint16_t> updHandle_{0};
  std::atomic<bool> updNew_{false};
  std::atomic<uint8_t> connCount_{0};
  std::atomic<uint32_t> lastActivity_{0};
  ConnSlot slots_[kMaxConn];

  // SPSC ring: producer = NimBLE host task, consumer = service().
  InEvent ring_[kRing];
  std::atomic<uint8_t> ringHead_{0};  // written by consumer
  std::atomic<uint8_t> ringTail_{0};  // written by producer

  // Bulk transfer. bulkHandle_: connection that opened it (-1 none), written by the owner task, read by the host task.
  BulkSink* bulk_ = nullptr;
  std::atomic<int32_t> bulkHandle_{-1};
  uint8_t bulkTag_ = 0;       // cmdId of the TEST, OtaStart, or after OtaFinish its cmdId
  uint8_t bulkPend_[wh::bulk::kNotifMax];    // notification the stack could not take, retried next tick
  size_t bulkPendLen_ = 0;

  // History download, owner task only. histReq_: 0 = none, else bit 24 set | cmdId << 16 | maxAgeMin.
  wh::hist::Source* history_ = nullptr;
  uint32_t histReq_ = 0;
  int32_t histHandle_ = -1;  // connection that asked
  wh::hist::Download dl_;
  wh::trip::TripSource* trips_ = nullptr;
  uint8_t tripReq_ = 0;       // cmdId of a waiting OP_TRIPS_GET, 0 = none
  wh::trip::TripDownload tripDl_;
  void serviceHistory(uint32_t now);
  void historyEvent(uint8_t id, uint8_t stage, uint8_t result);
  size_t historyMtuPayload() const;

  // Owner-task state only.
  uint8_t last_[ble::kStatusLen] = {0};
  bool haveLast_ = false;
  uint32_t lastNotify_ = 0;
};

#endif  // ENABLE_BLE
