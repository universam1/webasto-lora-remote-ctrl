#include "wifi_manager.h"
#include "project_config.h"

#ifdef ENABLE_MQTT_CONTROL

#include <Preferences.h>
#include <esp_attr.h>
#include <esp_wifi.h>

#include "task_utils.h"

// Survives soft resets (esp_restart, watchdog, panic) and deep sleep, not power-on. Garbage after
// power-on is rejected by wsel::apCacheValid (magic, version, CRC, SSID hash).
RTC_NOINIT_ATTR static wsel::ApCache g_rtcApCache;

static constexpr const char* kNvsNamespace = "wifi";
static constexpr const char* kNvsKey = "ap";

WiFiManager* WiFiManager::instance_ = nullptr;
volatile uint8_t WiFiManager::lastDisconnectReason_ = 0;
volatile uint32_t WiFiManager::disconnectEvents_ = 0;

static const char* authName(wsel::Auth a) { return a == wsel::Auth::Peap ? "PEAP" : "PSK"; }

WiFiManager::WiFiManager()
  : state_(DISCONNECTED),
    netCount_(0),
    current_(-1),
    connectStartMs_(0),
    lastAttemptMs_(0),
    lastConnectedMs_(0),
    nextAttemptMs_(0),
    scanStartMs_(0),
    resetStartMs_(0),
    resetStopped_(false),
    modeSet_(false),
    waitLogged_(false),
    searchAllowed_(true),
    emptyScans_(0),
    cache_(wsel::emptyApCache()),
    scanAp_(wsel::emptyApCache()),
    nvsCache_(wsel::emptyApCache()),
    cacheValid_(false),
    fastAttempt_(false),
    cacheSource_(""),
    eventsAtStart_(0) {
  instance_ = this;
}

wsel::Known WiFiManager::known(size_t i) const {
  wsel::Known k;
  k.ssid = nets_[i].ssid;
  k.auth = nets_[i].auth;
  return k;
}

void WiFiManager::begin(const Network* nets, size_t count) {
  netCount_ = 0;
  for (size_t i = 0; i < count && netCount_ < wsel::kMaxNetworks; ++i) {
    if (!nets[i].ssid || !nets[i].ssid[0]) continue;
    nets_[netCount_++] = nets[i];
  }

  // Register WiFi event handlers
  WiFi.onEvent(onWiFiEvent);

  Serial.println("[WiFi] Manager initialized");
  for (size_t i = 0; i < netCount_; ++i) {
    Serial.printf("[WiFi] Net %u: %s (%s%s%s)\n", (unsigned)i, nets_[i].ssid, authName(nets_[i].auth),
                  nets_[i].auth == wsel::Auth::Peap ? ", user " : "",
                  nets_[i].auth == wsel::Auth::Peap ? nets_[i].user : "");
  }
  if (netCount_ == 0) Serial.println("[WiFi] No network configured");
  loadCache();
}

void WiFiManager::begin(const char* ssid, const char* username, const char* password,
                        const char* anonymousId) {
  Network n;
  n.ssid = ssid;
  n.auth = wsel::Auth::Peap;
  n.user = username;
  n.password = password;
  n.anonymousId = anonymousId;
  begin(&n, 1);
}

// ---------------------------------------------------------------------------------------------
// AP cache (RAM + RTC + NVS)

void WiFiManager::loadCache() {
  wsel::Known k[wsel::kMaxNetworks];
  for (size_t i = 0; i < netCount_; ++i) k[i] = known(i);

  Preferences p;
  if (p.begin(kNvsNamespace, true)) {
    wsel::ApCache c;
    if (p.getBytesLength(kNvsKey) == sizeof c && p.getBytes(kNvsKey, &c, sizeof c) == sizeof c &&
        wsel::apCacheValid(c, k, netCount_)) {
      nvsCache_ = c;
    }
    p.end();
  }

  if (wsel::apCacheValid(g_rtcApCache, k, netCount_)) {
    cache_ = g_rtcApCache;
    cacheSource_ = "RTC";
  } else if (wsel::apCacheValid(nvsCache_, k, netCount_)) {
    cache_ = nvsCache_;
    cacheSource_ = "NVS";
  } else {
    return;
  }
  cacheValid_ = true;
  Serial.printf("[WiFi] Cached AP (%s): %s, channel %u, BSSID %02x:%02x:%02x:%02x:%02x:%02x\n", cacheSource_,
                nets_[cache_.net].ssid, (unsigned)cache_.channel, cache_.bssid[0], cache_.bssid[1],
                cache_.bssid[2], cache_.bssid[3], cache_.bssid[4], cache_.bssid[5]);
}

void WiFiManager::storeCache() {
  const uint8_t* bssid = WiFi.BSSID();
  const int32_t ch = WiFi.channel();
  if (!bssid || ch < 1 || ch > 14 || current_ < 0 || !wsel::validBssid(bssid)) return;
  cache_ = wsel::makeApCache((uint8_t)current_, nets_[current_].ssid, bssid, (uint8_t)ch);
  cacheValid_ = true;
  cacheSource_ = "RAM";
  g_rtcApCache = cache_;
  // NVS only when the AP changed (flash wear).
  if (wsel::sameAp(nvsCache_, cache_) && nvsCache_.magic == wsel::kApCacheMagic) return;
  Preferences p;
  if (p.begin(kNvsNamespace, false)) {
    if (p.putBytes(kNvsKey, &cache_, sizeof cache_) == sizeof cache_) {
      nvsCache_ = cache_;
      Serial.printf("[WiFi] Cached AP saved to NVS (channel %u)\n", (unsigned)cache_.channel);
    }
    p.end();
  }
}

// After a failed fast attempt: RAM and RTC copies are invalidated, so this boot scans. NVS is
// kept (no erase/rewrite cycle per glitch); it is overwritten only when the scan path connects to
// a different AP. A stale NVS entry costs one short failed attempt per power-on.
void WiFiManager::dropCache() {
  if (!cacheValid_) return;
  cacheValid_ = false;
  g_rtcApCache = wsel::emptyApCache();
  Serial.println("[WiFi] Cached AP dropped for this boot, next attempt scans");
}

// ---------------------------------------------------------------------------------------------
// State machine

void WiFiManager::scheduleNext(uint32_t delayMs) {
  nextAttemptMs_ = millis() + delayMs;
  waitLogged_ = false;
}

// Next attempt as soon as any known network is out of its failure back-off. Networks that were
// not seen count as free, so a different network gets its chance at once.
uint32_t WiFiManager::failureWaitMs(uint32_t now) const {
  uint8_t used = 0;
  for (size_t i = 0; i < netCount_; ++i) used |= (uint8_t)(1u << i);
  return retry_.waitMs(used, now);
}

void WiFiManager::setSearchAllowed(bool allowed) {
  if (allowed == searchAllowed_) return;
  searchAllowed_ = allowed;
  waitLogged_ = false;
  Serial.printf("[WiFi] Search %s\n", allowed ? "on" : "off (sleep, peek or vehicle on)");
  if (!allowed) return;
  emptyScans_ = 0;
  if (state_ == DISCONNECTED || state_ == FAILED || state_ == RESETTING) scheduleNext(failureWaitMs(millis()));
}

void WiFiManager::update() {
  const uint32_t now = millis();

  switch (state_) {
    case DISCONNECTED:
      if (netCount_ > 0 && searchAllowed_ && wsel::reached(now, nextAttemptMs_)) startScan();
      break;

    case FAILED:
      // STA started but idle: the radio keeps receiving at full current. Off unless the next
      // attempt is due now.
      if (netCount_ > 0 && searchAllowed_ && wsel::reached(now, nextAttemptMs_)) startScan();
      else startReset();
      break;

    case SCANNING:
      handleScanResult();
      break;

    case CONNECTING:
      checkConnection();
      break;

    case CONNECTED:
      if (WiFi.status() != WL_CONNECTED) {
        Serial.printf("[WiFi] Connection to %s lost (reason %u %s)\n", nets_[current_].ssid,
                      (unsigned)lastDisconnectReason_,
                      WiFi.disconnectReasonName((wifi_err_reason_t)lastDisconnectReason_));
        current_ = -1;
        startReset();
        scheduleNext(0);  // reconnect right after the reset (fast path first)
      }
      break;

    case RESETTING:
      handleReset();
      break;
  }
}

void WiFiManager::startScan() {
  lastAttemptMs_ = millis();
  if (!modeSet_) {
    // RAM storage for the driver config: otherwise every WiFi.begin() writes SSID and password
    // to NVS. Must be set before the first mode() call (wifiLowLevelInit reads it).
    WiFi.persistent(false);
    // Station mode once. A full WIFI_OFF deinitialises the driver ("wifi:timeout when WiFi
    // un-init"); between attempts only the STA is stopped and started (startReset()).
    WiFi.mode(WIFI_STA);
    WiFi.setAutoReconnect(false);  // the state machine reconnects itself
    modeSet_ = true;
    rt::logHeap("WiFi started (STA)");
  }
  const uint32_t now = millis();
  const uint8_t blocked = retry_.blockedMask(now);
  // Fast path: the AP that worked last, directly with BSSID and channel (no scan).
  if (cacheValid_ && !(blocked & (1u << cache_.net))) {
    Serial.printf("[WiFi] Fast reconnect to %s (channel %u, cache %s)\n", nets_[cache_.net].ssid,
                  (unsigned)cache_.channel, cacheSource_);
    connectTo(cache_.net, true);
    return;
  }
  WiFi.scanDelete();
  const int16_t r = WiFi.scanNetworks(true /*async*/, false /*hidden*/);
  if (r == WIFI_SCAN_FAILED) {
    fail("scan could not be started");
    return;
  }
  scanStartMs_ = millis();
  state_ = SCANNING;
}

void WiFiManager::handleScanResult() {
  const int16_t n = WiFi.scanComplete();
  if (n == WIFI_SCAN_RUNNING) {
    if (millis() - scanStartMs_ > kScanTimeoutMs) {
      WiFi.scanDelete();
      fail("scan timeout");
    }
    return;
  }
  if (n < 0) {
    fail("scan failed");
    return;
  }

  static constexpr int kMaxSeen = 32;
  wsel::Seen seen[kMaxSeen];
  String names[kMaxSeen];
  const int count = n < kMaxSeen ? n : kMaxSeen;
  for (int i = 0; i < count; ++i) {
    names[i] = WiFi.SSID(i);
    seen[i].ssid = names[i].c_str();
    seen[i].rssi = WiFi.RSSI(i);
  }
  wsel::Known k[wsel::kMaxNetworks];
  for (size_t i = 0; i < netCount_; ++i) k[i] = known(i);

  const uint32_t now = millis();
  const uint8_t blocked = retry_.blockedMask(now);
  const int pick = wsel::pickNetwork(k, netCount_, seen, count, blocked);

  // Strongest AP of the chosen network: connect to exactly that BSSID and channel.
  int bestAp = -1;
  uint8_t seenMask = 0;
  Serial.printf("[WiFi] Scan: %d networks", n);
  for (size_t j = 0; j < netCount_; ++j) {
    int32_t best = -128;
    int bestIdx = -1;
    for (int i = 0; i < count; ++i)
      if (names[i] == nets_[j].ssid && seen[i].rssi > best) {
        best = seen[i].rssi;
        bestIdx = i;
      }
    if (bestIdx >= 0) {
      seenMask |= (uint8_t)(1u << j);
      Serial.printf(", %s %d dBm ch %d", nets_[j].ssid, (int)best, (int)WiFi.channel(bestIdx));
      if (blocked & (1u << j)) Serial.print(" (back-off)");
    } else {
      Serial.printf(", %s not seen", nets_[j].ssid);
    }
    if ((int)j == pick) bestAp = bestIdx;
  }
  Serial.println();

  if (pick < 0) {
    WiFi.scanDelete();
    uint32_t wait;
    if (seenMask) {
      emptyScans_ = 0;
      wait = retry_.waitMs(seenMask, now);
      if (wait == 0) wait = 1000;
      Serial.printf("[WiFi] All visible networks in back-off, next attempt in %lu s\n",
                    (unsigned long)((wait + 999) / 1000));
    } else {
      if (emptyScans_ < 255) ++emptyScans_;
      wait = wsel::emptyScanWaitMs(emptyScans_);
      Serial.printf("[WiFi] No known network in range, rescan in %lu s\n", (unsigned long)(wait / 1000));
    }
    startReset();  // radio off until the next attempt
    scheduleNext(wait);
    return;
  }
  emptyScans_ = 0;

  uint8_t bssid[6] = {0};
  int32_t ch = 0;
  if (bestAp >= 0) {
    const uint8_t* b = WiFi.BSSID(bestAp);
    if (b) memcpy(bssid, b, 6);
    ch = WiFi.channel(bestAp);
  }
  WiFi.scanDelete();
  if (ch >= 1 && ch <= 14 && wsel::validBssid(bssid)) {
    scanAp_ = wsel::makeApCache((uint8_t)pick, nets_[pick].ssid, bssid, (uint8_t)ch);
  } else {
    scanAp_ = wsel::emptyApCache();
  }
  connectTo(pick, false);
}

void WiFiManager::connectTo(int idx, bool fast) {
  current_ = idx;
  fastAttempt_ = fast;
  const Network& n = nets_[idx];
  state_ = CONNECTING;
  connectStartMs_ = millis();
  lastAttemptMs_ = connectStartMs_;
  lastDisconnectReason_ = 0;
  eventsAtStart_ = disconnectEvents_;

  const wsel::ApCache& ap = fast ? cache_ : scanAp_;
  const bool haveAp = ap.magic == wsel::kApCacheMagic;
  const uint8_t* bssid = haveAp ? ap.bssid : nullptr;
  const int32_t channel = haveAp ? ap.channel : 0;

  if (haveAp) {
    Serial.printf("[WiFi] Connecting to %s (%s, channel %d, BSSID %02x:%02x:%02x:%02x:%02x:%02x)\n", n.ssid,
                  authName(n.auth), (int)channel, bssid[0], bssid[1], bssid[2], bssid[3], bssid[4], bssid[5]);
  } else {
    Serial.printf("[WiFi] Connecting to %s (%s)\n", n.ssid, authName(n.auth));
  }

  if (n.auth == wsel::Auth::Peap) {
    // Same calls as WiFi.begin(ssid, WPA2_AUTH_PEAP, ...), which in this core drops channel and
    // BSSID (it ends in WiFi.begin(ssid)). Done here so the fast path really skips the scan.
    const char* ident = (n.anonymousId && n.anonymousId[0]) ? n.anonymousId : n.user;
    esp_wifi_sta_wpa2_ent_set_identity((const uint8_t*)ident, strlen(ident));
    esp_wifi_sta_wpa2_ent_set_username((const uint8_t*)n.user, strlen(n.user));
    esp_wifi_sta_wpa2_ent_set_password((const uint8_t*)n.password, strlen(n.password));
    esp_wifi_sta_wpa2_ent_enable();
    WiFi.begin(n.ssid, nullptr, channel, bssid, true);
  } else {
    // An enabled enterprise client hides PSK APs from the connect scan ("AKM mismatch") and the
    // attempt ends with NO_AP_FOUND (201) although the AP is visible.
    esp_wifi_sta_wpa2_ent_disable();
    WiFi.begin(n.ssid, n.password, channel, bssid, true);
  }
}

void WiFiManager::checkConnection() {
  const uint32_t now = millis();

  if (WiFi.status() == WL_CONNECTED) {
    Serial.printf("[WiFi] Connected to %s in %lu ms (%s), IP %s, RSSI %d dBm, channel %d\n",
                  nets_[current_].ssid, (unsigned long)(now - connectStartMs_),
                  fastAttempt_ ? "fast path" : "after scan", WiFi.localIP().toString().c_str(), WiFi.RSSI(),
                  (int)WiFi.channel());
    state_ = CONNECTED;
    lastConnectedMs_ = now;
    retry_.ok((size_t)current_);
    storeCache();
    rt::logHeap(nets_[current_].auth == wsel::Auth::Peap ? "WiFi connected (PEAP)" : "WiFi connected (PSK)");
    return;
  }

  // Only a disconnect event of this attempt ends it early. WiFi.status() alone is not used for
  // that: it still holds the result of the previous attempt until the driver reports again.
  if (disconnectEvents_ != eventsAtStart_) {
    fail("connect failed");
    return;
  }
  if (now - connectStartMs_ > wsel::connectTimeoutMs(nets_[current_].auth)) {
    fail("connection timeout");
  }
}

void WiFiManager::fail(const char* why) {
  const uint32_t now = millis();
  if (current_ >= 0 && state_ == CONNECTING) {
    const uint8_t reason = lastDisconnectReason_;
    const Network& n = nets_[current_];
    // A failed fast attempt (AP gone, channel changed) is not counted: the scan path follows at
    // once. Only real attempts after a scan escalate the back-off.
    const uint32_t backoff = fastAttempt_ ? 0 : retry_.fail((size_t)current_, n.auth, now);
    Serial.printf("[WiFi] %s: %s after %lu ms (%s, status %d, reason %u %s), failure %u, back-off %lu s\n",
                  n.ssid, why, (unsigned long)(now - connectStartMs_), fastAttempt_ ? "fast path" : "after scan",
                  (int)WiFi.status(), (unsigned)reason,
                  reason ? WiFi.disconnectReasonName((wifi_err_reason_t)reason) : "no event",
                  (unsigned)retry_.failures[current_], (unsigned long)(backoff / 1000));
    if (fastAttempt_) dropCache();
    current_ = -1;
    startReset();
    scheduleNext(failureWaitMs(now));
    return;
  }
  Serial.printf("[WiFi] %s\n", why);
  current_ = -1;
  startReset();
  scheduleNext(MQTT_WIFI_RETRY_INTERVAL_MS);
}

// Stop the station (and with it the supplicant and the EAP state machine and the radio). It stays
// stopped until the next attempt is due and searching is allowed, then it is started again.
// esp_wifi_stop/start instead of WiFi.mode(WIFI_OFF): mode(OFF) also deinitialises the driver.
// The STA_STOP / STA_START events reset WiFi.status() to a clean WL_DISCONNECTED.
void WiFiManager::startReset() {
  esp_wifi_disconnect();
  esp_wifi_sta_wpa2_ent_disable();
  const esp_err_t err = esp_wifi_stop();
  if (err != ESP_OK) Serial.printf("[WiFi] esp_wifi_stop: %d\n", (int)err);
  resetStopped_ = true;
  resetStartMs_ = millis();
  state_ = RESETTING;
}

void WiFiManager::handleReset() {
  const uint32_t now = millis();
  if (resetStopped_) {
    if (now - resetStartMs_ < kResetSettleMs) return;
    if (!searchAllowed_ || !wsel::reached(now, nextAttemptMs_)) {
      if (!waitLogged_) {
        if (searchAllowed_)
          Serial.printf("[WiFi] Radio off, next attempt in %lu s\n",
                        (unsigned long)((nextAttemptMs_ - now + 999) / 1000));
        else
          Serial.println("[WiFi] Radio off until search is allowed");
        waitLogged_ = true;
      }
      return;
    }
    const esp_err_t err = esp_wifi_start();
    if (err != ESP_OK) {
      Serial.printf("[WiFi] esp_wifi_start: %d, retrying\n", (int)err);
      resetStartMs_ = now;  // try again after another settle time
      return;
    }
    resetStopped_ = false;
    resetStartMs_ = now;
    return;
  }
  if ((WiFi.getStatusBits() & STA_STARTED_BIT) || now - resetStartMs_ > kResetStartWaitMs) {
    state_ = FAILED;  // the attempt is due: update() starts it on the next pass
  }
}

bool WiFiManager::isConnected() const {
  return state_ == CONNECTED && WiFi.status() == WL_CONNECTED;
}

IPAddress WiFiManager::getLocalIP() const {
  return WiFi.localIP();
}

const char* WiFiManager::getSSID() const {
  return (state_ == CONNECTED && current_ >= 0) ? nets_[current_].ssid : "";
}

void WiFiManager::disconnect() {
  WiFi.disconnect(false);
  state_ = DISCONNECTED;
  current_ = -1;
  scheduleNext(MQTT_WIFI_RETRY_INTERVAL_MS);
  Serial.println("[WiFi] Manual disconnect");
}

uint32_t WiFiManager::getTimeSinceLastConnect() const {
  if (lastConnectedMs_ == 0) return 0xFFFFFFFF;
  return millis() - lastConnectedMs_;
}

void WiFiManager::onWiFiEvent(WiFiEvent_t event, WiFiEventInfo_t info) {
  if (!instance_) return;

  switch (event) {
    case ARDUINO_EVENT_WIFI_STA_GOT_IP:
      Serial.printf("[WiFi] Event: Got IP: %s\n", WiFi.localIP().toString().c_str());
      // Modem sleep that wakes for every listen_interval-th beacon (default 3, about 0.3 s) instead of
      // every DTIM beacon (MIN_MODEM, about 0.1 s). MQTT commands arrive up to that much later.
      esp_wifi_set_ps(WIFI_PS_MAX_MODEM);
      break;

    case ARDUINO_EVENT_WIFI_STA_DISCONNECTED:
      // ASSOC_LEAVE (8) is our own esp_wifi_disconnect(), not a result of the attempt.
      if (info.wifi_sta_disconnected.reason == WIFI_REASON_ASSOC_LEAVE) break;
      lastDisconnectReason_ = info.wifi_sta_disconnected.reason;
      disconnectEvents_ = disconnectEvents_ + 1;
      break;

    default:
      break;
  }
}

#endif // ENABLE_MQTT_CONTROL
