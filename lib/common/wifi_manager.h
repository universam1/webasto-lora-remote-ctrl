#pragma once

#include <WiFi.h>
#include <esp_eap_client.h>

#include "wifi_select.h"

class WiFiManager {
public:
  enum State {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    CONNECTED,
    FAILED,
    RESETTING  // STA stopped between attempts, started again for the next one
  };

  // One known network. auth Peap: WPA2-Enterprise PEAP + MSCHAPv2 (user + password),
  // auth Psk: WPA2-Personal (password only, user ignored). Empty ssid = slot unused.
  struct Network {
    const char* ssid = "";
    wsel::Auth auth = wsel::Auth::Psk;
    const char* user = "";
    const char* password = "";
    const char* anonymousId = "";
  };

  WiFiManager();

  // Up to wsel::kMaxNetworks networks. The manager scans and joins the strongest visible one.
  void begin(const Network* nets, size_t count);

  // Legacy single PEAP network.
  void begin(const char* ssid, const char* username, const char* password,
             const char* anonymousId = "");

  // Non-blocking state machine (no delay/busy wait). Call from the net task only.
  void update();

  // false: no new scan or connect attempt, and the radio stays off while not connected. A running
  // attempt finishes and an existing connection is kept. On true the next attempt starts at once
  // (unless every network is in its failure back-off).
  void setSearchAllowed(bool allowed);

  // Check if WiFi is connected
  bool isConnected() const;

  // Get current state
  State getState() const { return state_; }

  // Get connection info
  IPAddress getLocalIP() const;
  const char* getSSID() const;
  // Slot of the connected network (0 = the first, the home network), -1 when not connected.
  int connectedSlot() const { return state_ == CONNECTED ? current_ : -1; }

  // Force disconnect
  void disconnect();

  // Get time since last successful connection
  uint32_t getTimeSinceLastConnect() const;

private:
  State state_;
  Network nets_[wsel::kMaxNetworks];
  size_t netCount_;
  int current_;  // index into nets_, -1 = none

  wsel::Retry retry_;  // per-network back-off after failed attempts

  uint32_t connectStartMs_;
  uint32_t lastAttemptMs_;
  uint32_t lastConnectedMs_;
  uint32_t nextAttemptMs_;  // DISCONNECTED/FAILED: earliest next scan or connect
  uint32_t scanStartMs_;
  uint32_t resetStartMs_;
  bool resetStopped_;  // RESETTING: esp_wifi_stop done, start not yet called
  bool modeSet_;
  bool waitLogged_;
  bool searchAllowed_;
  uint8_t emptyScans_;  // scans in a row that saw no known network

  // Fast reconnect: AP (BSSID + channel + network) that worked last. Kept in RAM, in RTC memory
  // (soft reset, sleep) and in NVS (power-on); see wifi_select.h for the layout and checks.
  wsel::ApCache cache_;
  wsel::ApCache scanAp_;   // strongest AP of the network picked by the last scan
  wsel::ApCache nvsCache_;  // what NVS holds now (avoids rewriting the same data)
  bool cacheValid_;
  bool fastAttempt_;        // current attempt uses cache_
  const char* cacheSource_;

  static constexpr uint32_t kScanTimeoutMs = 15000;
  static constexpr uint32_t kResetSettleMs = 500;    // STA off before the next attempt
  static constexpr uint32_t kResetStartWaitMs = 3000;

  // Written by the WiFi event task, read by the net task.
  static volatile uint8_t lastDisconnectReason_;
  static volatile uint32_t disconnectEvents_;
  uint32_t eventsAtStart_;

  void startScan();
  void handleScanResult();
  void connectTo(int idx, bool fast);
  void checkConnection();
  void fail(const char* why);
  void startReset();
  void handleReset();
  void loadCache();
  void storeCache();
  void dropCache();
  void scheduleNext(uint32_t delayMs);
  uint32_t failureWaitMs(uint32_t now) const;
  wsel::Known known(size_t i) const;

  // WiFi event handlers
  static void onWiFiEvent(WiFiEvent_t event, WiFiEventInfo_t info);
  static WiFiManager* instance_;
};
