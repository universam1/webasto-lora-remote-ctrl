#pragma once
// Transport neutral heater interface. The implementation owns its hardware in its own task;
// every other task talks to it only through submit(), snapshot() and popEvent().
#include <stdint.h>

#include "heater_types.h"

namespace heater {

enum class Source : uint8_t { Menu, Lora, Mqtt, Ble, Climate, SerialPort };

struct HeaterRequest {
  wh::CmdKind kind = wh::CmdKind::Stop;
  Source src = Source::Menu;
  uint8_t tag = 0;       // caller's correlation id (e.g. BLE cmdId)
  uint16_t loraSeq = 0;  // LoRa command sequence number, 0 if none
  uint16_t minutes = 0;  // W-BUS only: run time, 0 = 30. Ignored over CAN.
};

// Pushed to the event queue when a request finishes.
struct HeaterEvent {
  HeaterRequest req;
  wh::CmdResult result = wh::CmdResult::Pending;
};

// Diagnostic event of the transport task. The task never prints (small stack); ctrlTask pops the
// events with popLog() and prints them. v[] depends on the code, see printLogEvent().
enum class LogCode : uint8_t {
  Install = 1,  // v0 = normal mode, v1 = 0 install failed, 1 start failed, 2 ok, v2 = esp_err_t
  Tx,           // v0 = id | dlc << 16 | queued << 24, v1 = data 0..3, v2 = data 4..7
  TxResult,     // v0 = alert (1 = TX_SUCCESS, 2 = TX_FAILED, 3 = ARB_LOST)
  Request,      // v0 = kind | source << 8 | result << 16 | queued << 24 (0: own poll wake), v1 = txOk, v2 = txFailed
  Status,       // before leaving normal mode: v0 = state, v1 = tec | rec << 16, v2 = msgs_to_tx | failed << 16
  Bus,          // v0 = awake, v1 = id of the frame that ended the silence
  Alert,        // v0 = 1 error-passive, 2 bus-off, 3 recovered, 4 rx queue full
  Park,         // v0 = 1 driver parked (bus silent), 0 installed again; v1 = 1 woken by a dominant RX level
};

struct LogEvent {
  uint32_t ms = 0;
  LogCode code = LogCode::Install;
  uint32_t v[3] = {0, 0, 0};
};

// Live counters of the CAN driver for the serial "can" command (copy, approximate).
struct CanDiag {
  bool installed = false, normal = false, suspended = false, parked = false;
  uint8_t twaiState = 0xFF;  // 0 stopped, 1 running, 2 bus-off, 3 recovering, 0xFF no driver
  uint16_t tec = 0, rec = 0;
  uint32_t msgsToTx = 0, rxMissed = 0, rxQueued = 0;
  uint32_t rxFrames = 0, txQueued = 0, txOk = 0, txFailed = 0, arbLost = 0, busErrors = 0, errPass = 0;
  uint32_t busOff = 0, queueFull = 0;
  uint32_t lastRxMs = 0, lastTxMs = 0, uptimeMs = 0;
  uint8_t last5D3[2] = {0, 0}, last3E5[8] = {0, 0, 0, 0, 0, 0, 0, 0};
  uint32_t last5D3Ms = 0, last3E5Ms = 0;
  bool seen5D3 = false, seen3E5 = false;
  uint8_t rsLevel = 0xFF, rxLevel = 0xFF;  // 0xFF: not read
};

class IHeater {
 public:
  // Call EARLY in setup(): TX pin recessive, driver installed listen-only, task started.
  virtual bool begin() = 0;
  // Never blocks. false = busy (one request in flight, none queued).
  virtual bool submit(const HeaterRequest&) = 0;
  virtual bool busy() const = 0;
  // Thread safe copy.
  virtual wh::HeaterSnapshot snapshot() const = 0;
  // Non blocking, from the event queue (capacity 4). Single consumer.
  virtual bool popEvent(HeaterEvent&) = 0;
  virtual const char* transport() const = 0;  // "can" / "wbus"
  virtual bool supportsVentilation() const = 0;
  virtual bool supportsRunMinutes() const = 0;
  // Light sleep: release the transport driver (TWAI holds a power-management lock) while no request
  // runs. A submitted request resumes it. Any task; default: not supported.
  virtual void setSuspended(bool) {}
  // Diagnostics, single consumer (ctrlTask). Default: nothing (W-BUS build).
  virtual bool popLog(LogEvent&) { return false; }
  virtual bool diag(CanDiag&) const { return false; }
  virtual ~IHeater() {}
};

// HeaterCan or HeaterWBus singleton depending on HEATER_TRANSPORT_WBUS.
IHeater& instance();

}  // namespace heater
