#if defined(ENABLE_BLE) && ENABLE_BLE

#include "ble_server.h"

#include <Arduino.h>
#include <NimBLEDevice.h>
#include <psa/crypto.h>
#include <string.h>

#include "../webasto_core/heater_types.h"
#include "../webasto_core/wifi_ops.h"
#include "ble_crypto.h"
#include "../webasto_core/adv_burst.h"
#include "../webasto_core/conn_idle.h"
#include "../webasto_core/modem_sleep.h"
#include "../common/blelog.h"

#if defined(CONFIG_IDF_TARGET_ESP32) && defined(CONFIG_BTDM_CTRL_MODEM_SLEEP)
#include <esp_bt.h>
#define BLE_MODEM_SLEEP_BUILT 1
#else
#define BLE_MODEM_SLEEP_BUILT 0
#endif

// Arduino 4.0 frees the BLE controller memory in initArduino() unless this returns true; esp-nimble-cpp does not set it.
extern "C" bool bleInUse(void) { return true; }

namespace {

using namespace ble::auth;

constexpr uint16_t kMtu = 517;  // preferred; the client's request decides (the bulk transfer test asks for 247 and 512)
constexpr uint16_t kDataLen = 251;  // data length extension: largest LL payload, set at connect
constexpr uint8_t kBulkPerTick = 8;  // notifications per service() call
constexpr uint8_t kChrAuth = 7;

class ServerCb : public NimBLEServerCallbacks {
 public:
  explicit ServerCb(BleServer* s) : s_(s) {}

  void onConnect(NimBLEServer* server, NimBLEConnInfo& info) override {
    s_->onConnected(info.getConnHandle());
    const ble::ConnParams& p = ble::kConnNormal;
    server->updateConnParams(info.getConnHandle(), p.minInterval, p.maxInterval, p.latency, p.timeout);
    server->setDataLen(info.getConnHandle(), kDataLen);
    // NimBLE stops advertising on connect; keep it up for further clients.
    if (server->getConnectedCount() < CONFIG_BT_NIMBLE_MAX_CONNECTIONS) NimBLEDevice::getAdvertising()->start();
  }

  void onDisconnect(NimBLEServer*, NimBLEConnInfo& info, int) override {
    s_->onDisconnected(info.getConnHandle());
    NimBLEDevice::getAdvertising()->start();
  }

  void onConnParamsUpdate(NimBLEConnInfo& info) override {
    s_->onConnUpdate(info.getConnHandle(), info.getConnInterval(), info.getConnLatency(), info.getConnTimeout());
  }

 private:
  BleServer* s_;
};

class WriteCb : public NimBLECharacteristicCallbacks {
 public:
  WriteCb(BleServer* s, uint8_t chr) : s_(s), chr_(chr) {}
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& info) override {
    const NimBLEAttValue& v = c->getValue();
    s_->onWrite(chr_, info.getConnHandle(), v.data(), v.size());
  }

 private:
  BleServer* s_;
  uint8_t chr_;
};

// Data frames of the bulk transfer: copied to the sink right here, no limit of kInMax.
class BulkCb : public NimBLECharacteristicCallbacks {
 public:
  explicit BulkCb(BleServer* s) : s_(s) {}
  void onWrite(NimBLECharacteristic* c, NimBLEConnInfo& info) override {
    const NimBLEAttValue& v = c->getValue();
    s_->onBulkWrite(info.getConnHandle(), v.data(), v.size());
  }

 private:
  BleServer* s_;
};

class LogCb : public NimBLECharacteristicCallbacks {
 public:
  explicit LogCb(BleServer* s) : s_(s) {}
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo& info, uint16_t subValue) override {
    s_->onLogSubscribed(info.getConnHandle(), (subValue & 1) != 0);
  }

 private:
  BleServer* s_;
};

class StatusCb : public NimBLECharacteristicCallbacks {
 public:
  explicit StatusCb(BleServer* s) : s_(s) {}
  void onSubscribe(NimBLECharacteristic*, NimBLEConnInfo& info, uint16_t subValue) override {
    s_->onSubscribed(info.getConnHandle(), (subValue & 1) != 0);
  }

 private:
  BleServer* s_;
};

// Fields that trigger an immediate notification: flags (phase), err, climate status, target,
// last command id and result.
bool significantChange(const uint8_t* a, const uint8_t* b) {
  return a[ble::S_FLAGS] != b[ble::S_FLAGS] || a[ble::S_ERR] != b[ble::S_ERR] ||
         a[ble::S_CLIMATE] != b[ble::S_CLIMATE] || a[ble::S_TARGET_C] != b[ble::S_TARGET_C] ||
         a[ble::S_LAST_CMD_ID] != b[ble::S_LAST_CMD_ID] ||
         a[ble::S_LAST_CMD_RESULT] != b[ble::S_LAST_CMD_RESULT] ||
         ((a[ble::S_VEHICLE] ^ b[ble::S_VEHICLE]) & 0x11) != 0 ||  // engine started / stopped; rpm, speed, pedals are plain changes
         a[ble::S_BODY] != b[ble::S_BODY] ||  // door, lights, reverse, blower, Zuheizer; the gear is a plain change
         a[ble::S_SOLAR_ERROR] != b[ble::S_SOLAR_ERROR];  // charger error; voltage, power, yield, state are plain changes
}

bool notifyTo(NimBLECharacteristic* c, uint16_t handle, const uint8_t* d, size_t n) {
  return c->notify(d, n, handle);
}

}  // namespace

bool BleServer::begin(CommandQueue& cmdQueue, uint8_t role, uint8_t transport, const char* fw,
                      const char* deviceName, const uint8_t key[kKeyLen]) {
  queue_ = &cmdQueue;
  if (!key) return false;
  memcpy(key_, key, kKeyLen);

  info_[0] = ble::kInfoVersion;
  info_[1] = role;
  info_[2] = transport;
  size_t n = fw ? strnlen(fw, 16) : 0;
  if (n) memcpy(info_ + 3, fw, n);
  infoLen_ = 3 + n;
  name_ = deviceName;
  return startStack();
}

bool BleServer::start() { return running() || startStack(); }

void BleServer::stop() {
  if (!running()) return;
  NimBLEDevice::getAdvertising()->stop();
  for (uint16_t h : server_->getPeerDevices()) server_->disconnect(h);
  NimBLEDevice::deinit(true);  // deletes server, services and characteristics
  server_ = nullptr;
  chrAuth_ = chrStatus_ = chrResult_ = chrHistory_ = chrLog_ = chrBulk_ = nullptr;
  for (auto& s : slots_) s.handle.store(-1);  // disconnect callbacks may not run during deinit
  connCount_.store(0);
  modemSleep_ = false;  // the controller is gone; startStack() switches it off again
  syncSlots(millis());
  closeBulk();
  dl_.abort();
  histReq_ = 0;
  tripReq_ = 0;
  tripDl_.abort();
  histHandle_ = -1;
  logLen_ = 0;
  logSent_ = 0;
  if (logOn_ && logEn_) logEn_(false);
  logOn_ = false;
  ringHead_.store(ringTail_.load());
  provOpen_ = false;
  provEcdh_ = false;
  memset(provKey_, 0, sizeof provKey_);
}

bool BleServer::startStack() {
  const char* deviceName = name_;
  // Callbacks are created once: characteristics do not delete theirs, the server must not either.
  static ServerCb* serverCb = new ServerCb(this);
  static WriteCb* cmdCb = new WriteCb(this, ChrCommand);
  static WriteCb* authCb = new WriteCb(this, kChrAuth);
  static StatusCb* statusCb = new StatusCb(this);
  static LogCb* logCb = new LogCb(this);
  static BulkCb* bulkCb = new BulkCb(this);

  // mbedTLS 4 (IDF 6): the HMAC of the handshake runs through PSA and fails closed until it is initialised.
  if (psa_crypto_init() != PSA_SUCCESS) return false;
  if (!NimBLEDevice::init(deviceName)) return false;
  // ORIG modem sleep starts enabled with the controller; it stays off until service() allows it (modem_sleep.h).
  modemSleep_ = true;
  setModemSleep(false);
  lastLinkChange_.store(millis());
  NimBLEDevice::setMTU(kMtu);
  NimBLEDevice::setSecurityAuth(false, false, false);  // no pairing: see docs/ble.md
  NimBLEDevice::setSecurityIOCap(BLE_HS_IO_NO_INPUT_OUTPUT);

  server_ = NimBLEDevice::createServer();
  if (!server_) return false;
  server_->setCallbacks(serverCb, false);
  server_->advertiseOnDisconnect(false);  // ServerCb restarts advertising itself

  NimBLEService* svc = server_->createService(BLE_SERVICE_UUID);
  if (!svc) return false;

  NimBLECharacteristic* info = svc->createCharacteristic(BLE_CHR_INFO_UUID, NIMBLE_PROPERTY::READ);
  chrStatus_ = svc->createCharacteristic(BLE_CHR_STATUS_UUID, NIMBLE_PROPERTY::NOTIFY);
  NimBLECharacteristic* cmd = svc->createCharacteristic(BLE_CHR_COMMAND_UUID, NIMBLE_PROPERTY::WRITE);
  chrResult_ = svc->createCharacteristic(BLE_CHR_RESULT_UUID, NIMBLE_PROPERTY::NOTIFY);
  chrHistory_ = svc->createCharacteristic(BLE_CHR_HISTORY_UUID, NIMBLE_PROPERTY::NOTIFY);
  chrAuth_ = svc->createCharacteristic(BLE_CHR_AUTH_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::NOTIFY);
  chrLog_ = svc->createCharacteristic(BLE_CHR_LOG_UUID, NIMBLE_PROPERTY::NOTIFY);
  chrBulk_ = svc->createCharacteristic(BLE_CHR_BULK_UUID, NIMBLE_PROPERTY::WRITE_NR | NIMBLE_PROPERTY::NOTIFY);
  if (!info || !chrStatus_ || !cmd || !chrResult_ || !chrHistory_ || !chrAuth_ || !chrLog_ || !chrBulk_) return false;

  const uint8_t ver = ble::kInfoVersionAuth;
  info->setValue(&ver, 1);  // old clients read version 1 only and report "Firmware inkompatibel"

  cmd->setCallbacks(cmdCb);
  chrAuth_->setCallbacks(authCb);
  NimBLECharacteristic* status = chrStatus_;
  chrStatus_ = nullptr;  // running() only after a complete start
  status->setCallbacks(statusCb);
  chrLog_->setCallbacks(logCb);
  chrBulk_->setCallbacks(bulkCb);

  // server start() also starts the services (NimBLE 2.x)
  if (!server_->start()) return false;

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  NimBLEAdvertisementData ad;
  ad.setFlags(BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP);
  ad.setCompleteServices(NimBLEUUID(BLE_SERVICE_UUID));
  NimBLEAdvertisementData sr;
  sr.setName(deviceName);
  adv->setAdvertisementData(ad);
  adv->setScanResponseData(sr);
  const bool burst = info_[1] == ble::RoleReceiver;  // receiver only: burst until the first connection, see adv_burst.h
  idleEnabled_ = burst;  // receiver only: idle connection parameters, see conn_idle.h
  adv->setMinInterval(burst ? ble::kAdvFastMin : ble::kAdvSlowMin);
  adv->setMaxInterval(burst ? ble::kAdvFastMax : ble::kAdvSlowMax);
  if (burst) burst_.begin(millis());
  if (!adv->start()) return false;
  chrStatus_ = status;
  return true;
}

void BleServer::touch() { lastActivity_.store(millis()); }

// ---- host task ------------------------------------------------------------------------------

void BleServer::onConnected(uint16_t handle) {
  for (auto& s : slots_) {
    int32_t expect = -1;
    if (s.handle.compare_exchange_strong(expect, (int32_t)handle)) break;
  }
  connCount_.fetch_add(1);
  lastLinkChange_.store(millis());
  touch();
}

void BleServer::onDisconnected(uint16_t handle) {
  for (auto& s : slots_) {
    int32_t expect = (int32_t)handle;
    if (s.handle.compare_exchange_strong(expect, -1)) break;
  }
  uint8_t c = connCount_.load();
  if (c > 0) connCount_.store(c - 1);
  lastLinkChange_.store(millis());
}

// Host task: remember what the stack reports after a connection update; service() logs it and ConnIdle checks the interval.
void BleServer::onConnUpdate(uint16_t handle, uint16_t interval, uint16_t latency, uint16_t timeout) {
  updHandle_.store(handle);
  updIntervalLatency_.store((uint32_t)interval | ((uint32_t)latency << 16));
  updTimeout_.store(timeout);
  updNew_.store(true);
  for (auto& s : slots_) {
    if (s.handle.load() == (int32_t)handle) s.updInterval.store(interval);
  }
}

void BleServer::onWrite(uint8_t chr, uint16_t handle, const uint8_t* data, size_t len) {
  if (len == 0 || len > kInMax) return;
  InEvent ev;
  ev.type = EvWrite;
  ev.chr = chr;
  ev.len = (uint8_t)len;
  ev.handle = handle;
  memcpy(ev.data, data, len);
  pushIn(ev);
}

void BleServer::onSubscribed(uint16_t handle, bool on) {
  InEvent ev;
  ev.type = EvSub;
  ev.chr = ChrStatus;
  ev.len = on ? 1 : 0;
  ev.handle = handle;
  pushIn(ev);
}

void BleServer::onLogSubscribed(uint16_t handle, bool on) {
  InEvent ev;
  ev.type = EvSub;
  ev.chr = ChrLog;
  ev.len = on ? 1 : 0;
  ev.handle = handle;
  pushIn(ev);
}

void BleServer::onBulkWrite(uint16_t handle, const uint8_t* data, size_t len) {
  BulkSink* b = bulk_;
  if (b && (int32_t)handle == bulkHandle_.load()) b->onFrame(data, len);
}

void BleServer::pushIn(const InEvent& ev) {
  uint8_t t = ringTail_.load(std::memory_order_relaxed);
  uint8_t next = (uint8_t)((t + 1) % kRing);
  if (next == ringHead_.load(std::memory_order_acquire)) return;  // full: drop, the client times out
  ring_[t] = ev;
  ringTail_.store(next, std::memory_order_release);
}

bool BleServer::popIn(InEvent& ev) {
  uint8_t h = ringHead_.load(std::memory_order_relaxed);
  if (h == ringTail_.load(std::memory_order_acquire)) return false;
  ev = ring_[h];
  ringHead_.store((uint8_t)((h + 1) % kRing), std::memory_order_release);
  return true;
}

// ---- owner task -----------------------------------------------------------------------------

BleServer::ConnSlot* BleServer::slotFor(uint16_t handle) {
  for (auto& s : slots_) {
    if (s.seen == (int32_t)handle && s.handle.load() == (int32_t)handle) return &s;
  }
  return nullptr;
}

// Picks up connects and disconnects from the host task, and drops links that do not
// authenticate within kAuthTimeoutMs.
void BleServer::syncSlots(uint32_t now) {
  for (auto& s : slots_) {
    const int32_t h = s.handle.load();
    if (h != s.seen) {
      s.seen = h;
      s.sinceMs = now;
      s.state = AuthNone;
      s.statusSub = false;
      s.logSub = false;
      s.sendStatusNow = false;
      s.prov = false;
      s.hasKx = false;
      memset(s.kx, 0, sizeof s.kx);
      s.conn.begin(now);
      s.updInterval.store(0);
      s.sess.reset();
      if (h < 0 && histHandle_ >= 0 && !slotFor((uint16_t)histHandle_)) dl_.abort();
    }
    if (h >= 0 && s.state != AuthReady && (uint32_t)(now - s.sinceMs) >= kAuthTimeoutMs) drop(s);
  }
}

void BleServer::drop(ConnSlot& s) {
  if (s.seen >= 0 && server_) server_->disconnect((uint16_t)s.seen);
  s.state = AuthNone;
  s.sess.reset();
  s.sinceMs = millis();  // a disconnect that does not happen is retried after the timeout
}

bool BleServer::sealNotify(ConnSlot& s, NimBLECharacteristic* chr, uint8_t aad, const uint8_t* pt, size_t n) {
  if (!chr || s.state != AuthReady || n + kOverhead > wh::hist::kMaxChunk) return false;
  uint8_t f[wh::hist::kMaxChunk];
  const size_t len = s.sess.seal(mbedCrypto(), aad, pt, n, f);
  return notifyTo(chr, (uint16_t)s.seen, f, len);
}

void BleServer::handleAuth(ConnSlot& s, const uint8_t* d, size_t n) {
  if (s.state == AuthNone && provOpen_ && provEcdh_ && !s.hasKx && n == kKeyxLen && d[0] == MsgKeyx) {
    uint8_t msg[kKeyxLen];
    msg[0] = MsgKeyx;
    if (deriveEcdhKey(d + 1, msg + 1, s.kx)) {
      s.hasKx = true;
      notifyTo(chrAuth_, (uint16_t)s.seen, msg, sizeof msg);
      return;
    }
  }
  if (s.state == AuthNone && n == kHelloLen && d[0] == MsgHello) {
    uint8_t sn[kNonceLen];
    randomNonce(sn);
    uint8_t msg[kChallengeLen];
    s.prov = provOpen_ && (!provEcdh_ || s.hasKx);  // decided here: the client checks our MAC before it sends its proof
    s.key = !s.prov ? key_ : provEcdh_ ? s.kx : provKey_;
    s.sess.serverChallenge(mbedCrypto(), s.key, d + 1, sn, msg);
    s.state = AuthChallenged;
    notifyTo(chrAuth_, (uint16_t)s.seen, msg, sizeof(msg));
    return;
  }
  if (s.state == AuthChallenged && s.sess.serverVerify(mbedCrypto(), s.key, d, n)) {
    s.state = AuthReady;
    touch();
    // OK carries the sealed info: [OK][ctr][info][tag].
    uint8_t msg[1 + sizeof(info_) + kOverhead];
    msg[0] = MsgOk;
    const size_t len = s.sess.seal(mbedCrypto(), ChrInfo, info_, infoLen_, msg + 1);
    notifyTo(chrAuth_, (uint16_t)s.seen, msg, 1 + len);
    if (s.statusSub) s.sendStatusNow = true;
    return;
  }
  const uint8_t fail = MsgFail;
  notifyTo(chrAuth_, (uint16_t)s.seen, &fail, 1);
  drop(s);
}

void BleServer::handleCommand(ConnSlot& s, const uint8_t* d, size_t n) {
  uint8_t pt[kInMax];
  // The plaintext can hold a key (provisioning, Victron): wipe it on every return.
  struct Wipe {
    uint8_t* p;
    size_t n;
    ~Wipe() {
      volatile uint8_t* v = p;
      for (size_t i = 0; i < n; ++i) v[i] = 0;
    }
  } wipe{pt, sizeof pt};
  const int len = s.state == AuthReady ? s.sess.open(mbedCrypto(), ChrCommand, d, n, pt) : -1;
  if (len < 0) return;  // unauthenticated, forged or replayed: no answer
  touch();
  s.conn.activity(millis());
  rt::Command cmd;
  rt::CmdEvent ev{};
  ev.src = rt::Source::Ble;
  ev.stage = ble::STAGE_FAILED;
  if (len >= 2 && pt[1] != 0 && !wh::bleOpSupported(pt[0])) {  // WEBASTO_NO_WIFI: WLAN update, WiFi and MQTT edits
    ev.tag = pt[1];
    ev.result = (uint8_t)wh::CmdResult::Unsupported;
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] >= ble::OP_PROV_SET && pt[0] <= ble::OP_PROV_COMMIT) {
    ev.tag = pt[1];
    if (!s.prov || !provOpen_ || !provHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;  // not in a provisioning session
    } else {
      const uint8_t r = provHandler_(pt[0], pt + 2, (size_t)len - 2);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && (pt[0] == ble::OP_NET_SET || pt[0] == ble::OP_NET_COMMIT)) {
    ev.tag = pt[1];
    if (s.prov || !netHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;  // the setup window uses the PROV ops
    } else {
      const uint8_t r = netHandler_(pt[0], pt + 2, (size_t)len - 2);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_VICTRON_SET) {
    ev.tag = pt[1];
    if (s.prov || !victronHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else {
      const uint8_t r = victronHandler_(pt[0], pt + 2, (size_t)len - 2);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_CONSOLE) {
    ev.tag = pt[1];
    if (s.prov || !consoleHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else {
      const uint8_t r = consoleHandler_(pt[0], pt + 2, (size_t)len - 2);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_LIGHT) {
    ev.tag = pt[1];
    if (s.prov || !lightHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else {
      const uint8_t r = lightHandler_(pt[0], pt + 2, (size_t)len - 2);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
      if (r == (uint8_t)wh::CmdResult::Ok) s.sendStatusNow = true;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_BULK) {
    handleBulk(s, pt, (size_t)len);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_UPDATE) {
    ev.tag = pt[1];
    if (len != 2 || s.prov || !updateHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else {
      const uint8_t r = updateHandler_(pt[1]);
      if (r == (uint8_t)wh::CmdResult::Ok) {
        ev.stage = ble::STAGE_QUEUED;
        ev.result = (uint8_t)wh::CmdResult::Pending;
      } else {
        ev.result = r;
      }
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0 && pt[0] == ble::OP_TIME_SET) {
    ev.tag = pt[1];
    if (len != 6 || !timeHandler_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else {
      const uint32_t t = (uint32_t)pt[2] | ((uint32_t)pt[3] << 8) | ((uint32_t)pt[4] << 16) | ((uint32_t)pt[5] << 24);
      const uint8_t r = timeHandler_(t);
      ev.result = r;
      ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[0] == ble::OP_TRIPS_GET && pt[1] != 0) {
    ev.tag = pt[1];
    uint8_t id;
    if (!trips_ || !wh::trip::decodeTripsRequest(pt, (size_t)len, ble::OP_TRIPS_GET, id)) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;
    } else if (histReq_ == 0 && !dl_.active() && tripReq_ == 0 && !tripDl_.active()) {
      tripReq_ = id;
      histHandle_ = s.seen;
      return;
    } else {
      ev.result = (uint8_t)wh::CmdResult::Busy;
    }
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[0] == ble::OP_HISTORY_GET && pt[1] != 0) {
    ev.tag = pt[1];
    uint8_t id;
    uint16_t maxAge;
    if (!history_) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;  // sender: no history
    } else if (!wh::hist::decodeHistoryRequest(pt, (size_t)len, ble::OP_HISTORY_GET, id, maxAge)) {
      ev.result = (uint8_t)wh::CmdResult::Unsupported;  // wrong length
    } else if (histReq_ == 0 && !dl_.active() && tripReq_ == 0 && !tripDl_.active()) {
      histReq_ = (1UL << 24) | ((uint32_t)id << 16) | maxAge;
      histHandle_ = s.seen;
      return;
    } else {
      ev.result = (uint8_t)wh::CmdResult::Busy;  // a download is waiting or running
    }
    notifyResult(ev);
    return;
  }
  if (decodeBleCommand(pt, (size_t)len, cmd)) {
    if (queue_ && queue_->push(cmd)) return;
    ev.tag = cmd.tag;
    ev.result = (uint8_t)wh::CmdResult::Busy;
    notifyResult(ev);
    return;
  }
  if (len >= 2 && pt[1] != 0) {  // cmdId known: tell the phone the command was rejected
    ev.tag = pt[1];
    ev.result = (uint8_t)wh::CmdResult::Unsupported;
    notifyResult(ev);
  }
}

// OP_BULK: [0x38][cmdId][sub][args]. Sub 0 ABORT, sub 1 TEST [mode u8][total u32][window u16], sub 2 OTA START
// (wh::ota::kStartArgsLen bytes), sub 3 OTA FINISH.
void BleServer::handleBulk(ConnSlot& s, const uint8_t* pt, size_t len) {
  rt::CmdEvent ev{};
  ev.src = rt::Source::Ble;
  ev.tag = pt[1];
  ev.stage = ble::STAGE_FAILED;
  ev.result = (uint8_t)wh::CmdResult::Unsupported;
  const uint8_t sub = len >= 3 ? pt[2] : 0xFF;
  const int32_t owner = bulkHandle_.load();
  if (!bulk_ || s.prov || !chrBulk_) {
    // setup connection or no sink: Unsupported
  } else if (sub == ble::BULK_ABORT && len == 3) {
    if (owner >= 0 && owner != (int32_t)s.seen) {
      ev.result = (uint8_t)wh::CmdResult::Busy;  // another connection owns the transfer
    } else {
      closeBulk();
      ev.stage = ble::STAGE_DONE;
      ev.result = (uint8_t)wh::CmdResult::Ok;
    }
  } else if (sub == ble::BULK_TEST && len == 10) {
    const uint8_t mode = pt[3];
    const uint32_t total = wh::bulk::rd32(pt + 4);
    const uint16_t window = (uint16_t)(pt[8] | (pt[9] << 8));
    if (mode > ble::BULK_MODE_FLASH || total == 0 || window == 0) {
      // Unsupported
    } else if (owner >= 0) {
      ev.result = (uint8_t)wh::CmdResult::Busy;
    } else {
      const uint8_t r = bulk_->start(mode, total, window);
      if (r == (uint8_t)wh::CmdResult::Ok) bulkOpened(s, pt[1], ev);
      else ev.result = r;
    }
  } else if (sub == ble::BULK_OTA_START && len == 3 + wh::ota::kStartArgsLen) {
    wh::ota::Start p;
    if (wh::ota::parseStart(pt + 3, len - 3, wh::ota::ownRole(info_[1]), p) != (uint8_t)wh::CmdResult::Ok) {
      // Unsupported: wrong role, flags or sizes
    } else if (owner >= 0) {
      ev.result = (uint8_t)wh::CmdResult::Busy;
    } else {
      const uint8_t r = bulk_->startOta(p);
      if (r == (uint8_t)wh::CmdResult::Ok) bulkOpened(s, pt[1], ev);
      else ev.result = r;
    }
  } else if (sub == ble::BULK_OTA_FINISH && len == 3) {
    if (owner < 0) {
      // no transfer open: Unsupported
    } else if (owner != (int32_t)s.seen) {
      ev.result = (uint8_t)wh::CmdResult::Busy;
    } else {
      const uint8_t r = bulk_->finishOta();
      if (r == (uint8_t)wh::CmdResult::Ok) {
        bulkTag_ = pt[1];  // the result of the update now answers this command
        ev.stage = ble::STAGE_QUEUED;
        ev.result = (uint8_t)wh::CmdResult::Pending;
      } else {
        ev.result = r;
      }
    }
  }
  notifyResult(ev);
}

// The sink accepted a TEST or OTA START from this connection: it owns the transfer, serviceConn() speeds the link up.
void BleServer::bulkOpened(ConnSlot& s, uint8_t tag, rt::CmdEvent& ev) {
  bulkTag_ = tag;
  bulkPendLen_ = 0;
  bulkHandle_.store(s.seen);
  logBulkLink("");
  ev.stage = ble::STAGE_QUEUED;
  ev.result = (uint8_t)wh::CmdResult::Pending;
}

// One line with what the link has now (the parameter update asked at TEST start takes a few connection events).
// The stack gives no read-back of the data length, so txoctets is the value requested at connect.
void BleServer::logBulkLink(const char* what) {
  const int32_t h = bulkHandle_.load();
  if (!server_ || h < 0) return;
  const NimBLEConnInfo ci = server_->getPeerInfoByHandle((uint16_t)h);
  Serial.printf("[bulk] %smtu=%u interval=%u latency=%u timeout=%u txoctets=%u\n", what,
                (unsigned)server_->getPeerMTU((uint16_t)h), (unsigned)ci.getConnInterval(), (unsigned)ci.getConnLatency(),
                (unsigned)ci.getConnTimeout() * 10u, (unsigned)kDataLen);
}

// Ends the transfer. serviceConn() puts the connection back to the normal parameters (not to the idle ones).
void BleServer::closeBulk() {
  bulkHandle_.exchange(-1);
  bulkPendLen_ = 0;
  if (bulk_) bulk_->stop();
}

// Owner task: hands the sink's notifications to the client (plain, to the connection that opened the transfer) and
// turns the end of the transfer into the result. A link that dropped or lost authentication ends it silently.
void BleServer::serviceBulk() {
  const int32_t h = bulkHandle_.load();
  if (h < 0 || !bulk_) return;
  const ConnSlot* s = slotFor((uint16_t)h);
  if (!s || s->state != AuthReady || !chrBulk_) {
    closeBulk();
    return;
  }
  const bool forced = bulk_->endForced();
  if (forced) bulkPendLen_ = 0;
  for (uint8_t i = 0; i < kBulkPerTick && !forced; ++i) {
    if (bulkPendLen_ == 0) bulkPendLen_ = bulk_->nextNotification(bulkPend_, sizeof bulkPend_);
    if (bulkPendLen_ == 0) break;
    if (!notifyTo(chrBulk_, (uint16_t)h, bulkPend_, bulkPendLen_)) return;  // retry next tick
    if (bulkPend_[0] == ble::BULK_DONE) {
      bulk_->doneDelivered();
      if (bulk_->keepOpen()) {  // an update: the data is in, the transfer stays open for OtaFinish
        rt::CmdEvent d{};
        d.src = rt::Source::Ble;
        d.tag = bulkTag_;
        d.stage = ble::STAGE_DONE;
        d.result = (uint8_t)wh::CmdResult::Ok;
        notifyResult(d);
      }
    }
    bulkPendLen_ = 0;
  }
  uint8_t r;
  if (bulkPendLen_ == 0 && bulk_->takeEnd(r)) {
    logBulkLink("end ");
    rt::CmdEvent ev{};
    ev.src = rt::Source::Ble;
    ev.tag = bulkTag_;
    ev.stage = r == (uint8_t)wh::CmdResult::Ok ? ble::STAGE_DONE : ble::STAGE_FAILED;
    ev.result = r;
    closeBulk();
    notifyResult(ev);
  }
}

void BleServer::handleIn(const InEvent& ev, uint32_t now) {
  (void)now;
  ConnSlot* s = slotFor(ev.handle);
  if (!s) return;  // link already gone
  if (ev.type == EvSub && ev.chr == ChrLog) {
    s->logSub = ev.len != 0;
    return;
  }
  if (ev.type == EvSub) {
    s->statusSub = ev.len != 0;
    if (s->statusSub && s->state == AuthReady) s->sendStatusNow = true;
    return;
  }
  if (ev.chr == kChrAuth) handleAuth(*s, ev.data, ev.len);
  else if (ev.chr == ChrCommand) handleCommand(*s, ev.data, ev.len);
}

void BleServer::openProvisioning(const uint8_t kp[kKeyLen]) {
  memcpy(provKey_, kp, kKeyLen);
  provOpen_ = true;
}

void BleServer::openProvisioningEcdh() {
  provEcdh_ = true;
  provOpen_ = true;
}

void BleServer::closeProvisioning() {
  provOpen_ = false;
  provEcdh_ = false;
  memset(provKey_, 0, sizeof provKey_);
  for (auto& s : slots_) {
    if (!s.prov) continue;
    s.prov = false;
    if (s.seen >= 0) drop(s);
  }
}

void BleServer::notifyResult(const rt::CmdEvent& ev) {
  if (!chrResult_ || !connected()) return;
  uint8_t b[4];
  size_t n = encodeBleResult(ev, b);
  for (auto& s : slots_) {
    if (s.seen >= 0 && s.state == AuthReady) sealNotify(s, chrResult_, ChrResult, b, n);
  }
}

void BleServer::historyEvent(uint8_t id, uint8_t stage, uint8_t result) {
  rt::CmdEvent ev{};
  ev.src = rt::Source::Ble;
  ev.tag = id;
  ev.stage = stage;
  ev.result = result;
  notifyResult(ev);
}

// MTU of the requesting connection, minus the 3 byte ATT header and the seal overhead.
size_t BleServer::historyMtuPayload() const {
  size_t best = wh::hist::kMaxChunk - kOverhead;
  if (server_ && histHandle_ >= 0) {
    const size_t m = server_->getPeerMTU((uint16_t)histHandle_);
    if (m >= 23 && m - 3 - kOverhead < best) best = m - 3 - kOverhead;
  }
  return best < wh::hist::kHeaderLen ? wh::hist::kHeaderLen : best;
}

namespace {
}  // namespace

void BleServer::serviceHistory(uint32_t now) {
  if (trips_ && chrHistory_) {
    ConnSlot* ts = histHandle_ >= 0 ? slotFor((uint16_t)histHandle_) : nullptr;
    if (tripDl_.active() && (!ts || ts->state != AuthReady)) tripDl_.abort();
    if (!tripDl_.active() && tripReq_ != 0 && !dl_.active()) {
      const uint8_t id = tripReq_;
      tripReq_ = 0;
      if (ts && ts->state == AuthReady) {
        historyEvent(id, ble::STAGE_QUEUED, (uint8_t)wh::CmdResult::Pending);
        tripDl_.start(id, historyMtuPayload(), now);
      }
    }
    if (tripDl_.active()) {
      struct TCtx {
        BleServer* self;
        ConnSlot* slot;
      } tctx{this, ts};
      auto tsend = [](void* c, const uint8_t* d, size_t n) -> bool {
        TCtx* h = static_cast<TCtx*>(c);
        return h->self->sealNotify(*h->slot, h->self->chrHistory_, ChrHistory, d, n);
      };
      const uint8_t id = tripDl_.cmdId();
      const auto o = tripDl_.step(*trips_, now, tsend, &tctx);
      if (o == wh::trip::TripDownload::Finished) historyEvent(id, ble::STAGE_DONE, (uint8_t)wh::CmdResult::Ok);
      else if (o == wh::trip::TripDownload::Stalled) historyEvent(id, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Timeout);
      return;
    }
  }
  if (!history_ || !chrHistory_) return;
  using namespace wh::hist;
  ConnSlot* s = histHandle_ >= 0 ? slotFor((uint16_t)histHandle_) : nullptr;
  if (dl_.active() && (!s || s->state != AuthReady)) dl_.abort();
  if (!dl_.active()) {
    const uint32_t req = histReq_;
    if (!req) return;
    histReq_ = 0;
    const uint8_t id = (uint8_t)(req >> 16);
    const uint32_t maxAgeMs = (uint32_t)(req & 0xFFFF) * 60000UL;
    if (!s || s->state != AuthReady) return;
    if (!history_->allowed()) {
      historyEvent(id, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::LowMemory);
      return;
    }
    historyEvent(id, ble::STAGE_QUEUED, (uint8_t)wh::CmdResult::Pending);
    dl_.start(id, history_->plan(now, maxAgeMs), historyMtuPayload(), now);
    return;
  }
  const uint8_t id = dl_.cmdId();
  struct Ctx {
    BleServer* self;
    ConnSlot* slot;
  } ctx{this, s};
  // A chunk the stack cannot take is sealed again next tick with a new counter (gaps are fine).
  auto send = [](void* c, const uint8_t* d, size_t n) -> bool {
    Ctx* h = static_cast<Ctx*>(c);
    return h->self->sealNotify(*h->slot, h->self->chrHistory_, ChrHistory, d, n);
  };
  const Download::Outcome o = dl_.step(*history_, now, send, &ctx);
  if (o == Download::Finished) historyEvent(id, ble::STAGE_DONE, (uint8_t)wh::CmdResult::Ok);
  else if (o == Download::Stalled) historyEvent(id, ble::STAGE_FAILED, (uint8_t)wh::CmdResult::Timeout);
}

// Sends whole-line chunks to every subscribed, authenticated slot. A chunk a slot could not take stays in logBuf_
// and is retried next tick for the slots that missed it. The source is only asked for a new chunk when none waits.
void BleServer::serviceLog() {
  if (!logSrc_ || !chrLog_) return;
  bool want = false;
  for (const auto& s : slots_) want |= s.seen >= 0 && s.state == AuthReady && s.logSub;
  if (want != logOn_) {
    logOn_ = want;
    if (logEn_) logEn_(want);
    logLen_ = 0;
    logSent_ = 0;
  }
  if (!want) return;
  size_t payload = wh::hist::kMaxChunk - kOverhead;
  if (server_) {
    for (const auto& s : slots_) {
      if (s.seen < 0 || !s.logSub) continue;
      const size_t m = server_->getPeerMTU((uint16_t)s.seen);
      if (m >= 23 && m - 3 - kOverhead < payload) payload = m - 3 - kOverhead;
    }
  }
  if (payload > sizeof logBuf_) payload = sizeof logBuf_;
  for (int burst = 0; burst < 4; ++burst) {
    if (logLen_ == 0) {
      logLen_ = logSrc_(logBuf_, payload);
      logSent_ = 0;
      if (logLen_ == 0) return;
    }
    bool pending = false;
    for (uint8_t i = 0; i < kMaxConn; ++i) {
      ConnSlot& s = slots_[i];
      if (s.seen < 0 || s.state != AuthReady || !s.logSub || (logSent_ & (1u << i))) continue;
      if (sealNotify(s, chrLog_, ChrLog, logBuf_, logLen_)) logSent_ |= (uint8_t)(1u << i);
      else pending = true;
    }
    if (pending) return;
    logLen_ = 0;
  }
}

void BleServer::serviceStatus(uint32_t now) {
  if (!provider_) return;
  uint8_t cur[ble::kStatusLen];
  if (!provider_(cur)) return;

  const bool changed = !haveLast_ || memcmp(cur, last_, sizeof(cur)) != 0;
  const bool significant = !haveLast_ || significantChange(cur, last_);
  const uint32_t age = now - lastNotify_;

  bool listening = false;
  for (const auto& s : slots_) listening |= s.seen >= 0 && s.state == AuthReady && s.statusSub;
  if (!listening) {
    if (changed) {
      memcpy(last_, cur, sizeof(cur));
      haveLast_ = true;
    }
    return;
  }

  bool send = false;
  if (significant) send = true;
  else if (changed && age >= BLE_STATUS_MIN_INTERVAL_MS) send = true;
  else if (age >= BLE_STATUS_HEARTBEAT_MS) send = true;

  for (auto& s : slots_) {
    if (s.seen < 0 || s.state != AuthReady || !s.statusSub) continue;
    if (send || s.sendStatusNow) {
      sealNotify(s, chrStatus_, ChrStatus, cur, sizeof(cur));
      s.sendStatusNow = false;
    }
  }
  if (!send) return;
  memcpy(last_, cur, sizeof(cur));
  haveLast_ = true;
  lastNotify_ = now;
}

// Asks the central for one parameter set. Only rc 0 is Ok; EALREADY (an update still runs) is asked again next tick,
// ENOTCONN (link closing) is not asked again, any other code after a back-off (conn_idle.h).
ble::ConnResult BleServer::requestConn(uint16_t handle, ble::ConnMode mode) {
  const ble::ConnParams& p = ble::connParams(mode);
  ble_gap_upd_params u = {};
  u.itvl_min = p.minInterval;
  u.itvl_max = p.maxInterval;
  u.latency = p.latency;
  u.supervision_timeout = p.timeout;
  u.min_ce_len = BLE_GAP_INITIAL_CONN_MIN_CE_LEN;
  u.max_ce_len = BLE_GAP_INITIAL_CONN_MAX_CE_LEN;
  const int rc = ble_gap_update_params(handle, &u);
  if (rc == BLE_HS_EALREADY) return ble::ConnResult::Busy;
  if (rc == BLE_HS_ENOTCONN) return ble::ConnResult::Gone;
  if (!idleEnabled_) return rc == 0 ? ble::ConnResult::Ok : ble::ConnResult::Failed;  // sender: no log lines of its own
  if (rc != 0) {
    blelog::logf("[ble] conn params request failed rc=%d conn=%u\n", rc, (unsigned)handle);
    return ble::ConnResult::Failed;
  }
  if (mode == ble::ConnMode::Idle) {
    blelog::logf("[ble] conn params idle conn=%u\n", (unsigned)handle);
  } else if (mode == ble::ConnMode::Normal) {
    blelog::logf("[ble] conn params active conn=%u\n", (unsigned)handle);
  }
  return ble::ConnResult::Ok;
}

// Owner task: per link, the idle step-down, the bulk request and the way back, see conn_idle.h.
void BleServer::serviceConn(uint32_t now) {
  const int32_t owner = bulkHandle_.load();
  const bool dlBusy = histHandle_ >= 0 && (dl_.active() || tripDl_.active() || histReq_ != 0 || tripReq_ != 0);
  for (auto& s : slots_) {
    if (s.seen < 0 || !server_) continue;
    // The interval the stack reported last comes before the step, so an update that finished since the last tick
    // is not taken for the result of the request made now. Only a link that steps down can get stuck at the idle one.
    const uint16_t reported = s.updInterval.exchange(0);
    if (idleEnabled_) s.conn.updated(now, reported);
    const bool idleAllowed = idleEnabled_ && s.state == AuthReady;
    if (s.conn.step(now, idleAllowed, owner == s.seen, dlBusy && s.seen == histHandle_))
      s.conn.result(now, requestConn((uint16_t)s.seen, s.conn.mode()));
  }
}

void BleServer::logConnUpdate() {
  if (!updNew_.exchange(false) || !idleEnabled_) return;
  const uint32_t il = updIntervalLatency_.load();
  blelog::logf("[ble] conn update conn=%u interval=%u latency=%u timeout=%u\n", (unsigned)updHandle_.load(),
               (unsigned)(il & 0xFFFF), (unsigned)(il >> 16), (unsigned)updTimeout_.load() * 10u);
}

// Receiver, owner task: the short advertising burst again (ignition off), so a phone that has no link can wake the app.
void BleServer::restartBurst(uint32_t now) {
  if (!running() || connected()) return;
  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->stop();
  adv->setMinInterval(ble::kAdvFastMin);
  adv->setMaxInterval(ble::kAdvFastMax);
  burst_.begin(now);
  adv->start();
}

// Owner task. After disabling, a dormant controller stays asleep until its next scheduled event (IDF 6 has no public
// wake-up request any more); it does not sleep again after that.
void BleServer::setModemSleep(bool on) {
#if BLE_MODEM_SLEEP_BUILT
  if (on == modemSleep_) return;
  const esp_err_t e = on ? esp_bt_sleep_enable() : esp_bt_sleep_disable();
  if (e != ESP_OK) {
    blelog::logf("[ble] modem sleep %s: %s\n", on ? "on" : "off", esp_err_to_name(e));
    return;
  }
  modemSleep_ = on;
  if (modemSleepWanted_) blelog::logf("[ble] modem sleep %s\n", on ? "on" : "off");
#else
  (void)on;
#endif
}

void BleServer::service(uint32_t now) {
  if (!chrStatus_) return;
  setModemSleep(modemSleepWanted_ &&
                ble::modemSleepAllowed(now, burst_.fast(), bulkOpen(), lastLinkChange_.load()));
  syncSlots(now);
  InEvent ev;
  while (popIn(ev)) handleIn(ev, now);
  serviceHistory(now);
  serviceLog();
  serviceBulk();
  serviceConn(now);
  logConnUpdate();
  serviceStatus(now);
  if (burst_.tick(now, connected())) {
    NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
    adv->stop();
    adv->setMinInterval(ble::kAdvSlowMin);
    adv->setMaxInterval(ble::kAdvSlowMax);
    if (!server_ || server_->getConnectedCount() < CONFIG_BT_NIMBLE_MAX_CONNECTIONS) adv->start();
  }
}

#endif  // ENABLE_BLE
