#pragma once

#include <Arduino.h>

#include <LoRa.h>

#include "project_config.h"
#include "protocol.h"
#include "../webasto_core/lora_airtime.h"
#include "../webasto_core/tx_power.h"

namespace lora {
// Preamble of the sender's packets (Command, Ping). Long when the receiver scans with CAD in Sleep
// (RX_LORA_CAD), else the library default of 8 symbols. The receiver's own packets keep 8.
#if RX_LORA_CAD
constexpr uint16_t kCommandPreambleSyms =
    (uint16_t)wakePreambleSyms(RX_SLEEP_FLOOR_MS, LORA_SF, (uint32_t)LORA_BW);
#else
constexpr uint16_t kCommandPreambleSyms = 8;
#endif
}  // namespace lora

class LoRaLink {
 public:
  bool begin();
  void enableInterrupt();  // Enable interrupt-based reception
  void enablePolling();    // Enable polling-based reception (fallback for broken DIO0)
  void poll();             // Manual poll for packets (call in loop if using polling mode)

  // Starts an asynchronous transmission and returns immediately (airtime 0.7..1.0 s runs in the radio).
  // Returns false if the radio is still transmitting (check txBusy()), not configured, or on a write error.
  // Without interrupt mode (polling fallback) the transmission is synchronous.
  // send() sets h.epoch (this boot's counter from NVS) and seals the packet (encrypt, then MAC).
  bool send(const proto::Packet& pkt);
  uint16_t epoch() const { return epoch_; }
  // True from send() until service() has seen TxDone and put the radio back into receive mode.
  bool txBusy() const { return txInFlight; }
  // Call from the main loop / LoRa task. Re-arms LoRa.receive() after TxDone (or after a TX timeout).
  // send() and recv() call it too, so a missing call delays only the re-arm, never blocks.
  void service();
  // Firmware update: the DIO0 interrupt reads the radio over SPI, which asserts while the OTA writes flash.
  // pauseIrq() detaches it for the download; resumeIrq() attaches it again and asks service() to clear the IRQ
  // flags and re-arm RX (a packet that arrived meanwhile is dropped, the sender retries). Any task.
  static void pauseIrq();
  static void resumeIrq();
  void sleep();  // SX1276 sleep mode (about 0.2 uA), before deep sleep of the host
  bool recv(proto::Packet& pkt, int& rssi, float& snr);

  // recv() returns only packets with the right magic and a valid MAC, decrypted. The replay check
  // (lib/webasto_core/replay_guard.h) is the caller's: it knows which packets have side effects.
  // Receiver in Sleep, and outside Sleep once the sender is quiet (RX_LORA_CAD_ACTIVE_MS): scan with CAD (channel
  // activity detection) at most once per RX_SLEEP_FLOOR_MS instead of listening continuously, radio in sleep mode in between (docs/power.md). Only the task that owns the
  // SPI bus may call these. setCad(false) returns to continuous RX. While a scan hit holds the radio in
  // RX (rxHold()), send() and setTxPowerDbm() return false so they do not abort the wake packet.
  void setCad(bool on);
  void cadService();  // call once per pass, after service(); a scan blocks for a few symbols
  bool rxHold() const { return cadState == CadState::Hold; }
  struct CadStats {
    uint32_t scans = 0, hits = 0, falseHits = 0, timeouts = 0;
  };
  const CadStats& cadStats() const { return cadStat; }

  // Sets the TX power (2..20 dBm at the PA_BOOST pin; 20 dBm = PaDac 0x87 mode) at run time and puts the
  // radio back into continuous RX. Only the task that owns the SPI bus may call it. Returns false (nothing
  // changed) while a transmission is in flight or when the radio is not configured: try again next pass.
  bool setTxPowerDbm(int dbm);
  int txPowerDbm() const { return currentDbm; }
  
  bool hasPacket() const { return packetAvailable; }  // Check if packet ready without polling

 private:
  bool configured = false;
  uint16_t epoch_ = 0;
  uint16_t lastTxSeq_ = 0;
  bool interruptMode = false;  // Track if interrupt mode is enabled
  bool pollingMode = false;    // Track if polling mode is enabled
  // After every reset: LORA_TX_POWER_DBM clamped to 2..20.
  int currentDbm = wh::dbmFromBuildFlag(LORA_TX_POWER_DBM);
  void logTxPower();           // "[LORA] TX power N dBm (PaConfig=.. PaDac=..)"

  enum class CadState : uint8_t { Off, Idle, Hold };
  bool cadWanted = false;
  CadState cadState = CadState::Off;
  uint32_t holdStartMs = 0;
  uint32_t lastScanMs = 0;  // start of the last CAD scan
  bool scanned_ = false;
  uint32_t holdIsrCount = 0;
  CadStats cadStat;
  bool cadScanOnce();   // true: a LoRa preamble was detected, the radio is in continuous RX
  void wakeRadio();     // CAD mode: sleep -> standby before a transmission
  void restoreRx();     // continuous RX, or radio sleep in CAD mode
  
  // ISR packet buffer - stores complete packet read in ISR
  static volatile bool packetAvailable;       // Set by ISR when packet arrives
  static uint8_t isrPacketBuffer[256];        // Buffer to store raw packet bytes
  static volatile int isrPacketSize;          // Size of packet in buffer
  static volatile int isrPacketRssi;          // RSSI captured in ISR
  static volatile float isrPacketSnr;         // SNR captured in ISR
  static volatile uint32_t isrCallCount;      // Debug counter for ISR calls
  static volatile bool txDoneFlag;            // Set by the TxDone callback (ISR)
  static bool txInFlight;                     // Async TX started and not yet re-armed (task context only)
  static uint32_t txStartMs;                  // For the lost-IRQ timeout
  static volatile bool irqPaused;             // pauseIrq() .. resumeIrq()
  static volatile bool rearmWanted;           // set by resumeIrq(), handled in service()
  
  static void onReceiveISR(int packetSize);   // ISR callback - reads packet immediately
  static void onTxDoneISR();                  // ISR callback - only sets txDoneFlag
};
