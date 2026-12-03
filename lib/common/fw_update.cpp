#include "fw_update.h"

#include <Arduino.h>
#include <WiFi.h>
#include <esp_crt_bundle.h>
#include <esp_heap_caps.h>
#include <esp_http_client.h>
#include <esp_https_ota.h>
#include <esp_ota_ops.h>
#include <string.h>
#include <strings.h>

#include <atomic>

#include "../webasto_core/heater_types.h"
#include "project_config.h"
#include "secrets.h"
#include "ui_text.h"
#include "update_logic.h"
#if defined(ENABLE_MQTT_CONTROL)
#include "net_task.h"
#endif

namespace fwu {
namespace {

#if defined(DEVICE_ROLE_SENDER)
constexpr const char* kRole = "sender";
#else
constexpr const char* kRole = "receiver";
#endif

constexpr uint32_t kStack = 12288;
constexpr uint32_t kJoinMs = 25000;
constexpr uint32_t kRestartDelayMs = 2000;

BusyCheck g_blocked = nullptr;
rt::CommandQueue<rt::CmdEvent, 8>* g_sink = nullptr;
std::atomic<bool> g_active{false};
std::atomic<uint8_t> g_stage{(uint8_t)Stage::Idle};
std::atomic<uint32_t> g_kb{0};
std::atomic<uint32_t> g_seq{0};
volatile uint8_t g_tag = 0;  // 0 = not a BLE request
volatile bool g_viaBle = false;

uint8_t resultFor(Stage s) {
  switch (s) {
    case Stage::Installed: return (uint8_t)wh::CmdResult::Ok;
    case Stage::UpToDate: return (uint8_t)wh::CmdResult::NotAdopted;
    case Stage::NoWifi: return (uint8_t)wh::CmdResult::Unsupported;
    case Stage::Busy: return (uint8_t)wh::CmdResult::Busy;
    case Stage::Timeout: return (uint8_t)wh::CmdResult::Timeout;
    default: return (uint8_t)wh::CmdResult::LowMemory;
  }
}

void finish(Stage s) {
  g_stage.store((uint8_t)s);
  if (g_viaBle && g_sink && g_tag) {
    rt::CmdEvent ev{};
    ev.src = rt::Source::Ble;
    ev.tag = g_tag;
    ev.stage = s == Stage::Installed ? 3 : 4;
    ev.result = resultFor(s);
    g_sink->push(ev);
  }
  g_seq.fetch_add(1);
  Serial.printf("[fwu] finished: %s\n", stageText(s));
}

// The release images carry random one-off keys and dummy WLAN values. A device may take one only when its own keys
// and WLAN are stored in NVS (provisioned), otherwise the update would lock it out. false = Unsupported.
bool provisioned() {
  if (!secrets::loraKeyStored() || !secrets::bleKeyStored()) return false;
  wsec::NetRecord r;
  if (!secrets::netStored(r)) return false;
#if defined(ENABLE_MQTT_CONTROL)
  const size_t first = 0;
#else
  const size_t first = 1;  // slot 0 is WPA2-Enterprise, the sender joins PSK networks only
#endif
  for (size_t i = first; i < wsec::kWifiSlots; ++i)
    if (r.wifi[i].ssid[0]) return true;
  return false;
}

enum class Join : uint8_t { Ok, NotSeen, Timeout };

#if defined(ENABLE_MQTT_CONTROL)
// The net task keeps the receiver associated; wait for it.
Join joinWifi() {
  const uint32_t t0 = millis();
  while (netTaskLinkState() == 0) {
    if ((uint32_t)(millis() - t0) > kJoinMs) return Join::Timeout;
    vTaskDelay(pdMS_TO_TICKS(250));
  }
  return Join::Ok;
}
void leaveWifi() {}
#else
// The sender has no WiFi manager: join the strongest known PSK network for the download. A weak AP is not in
// every scan (receiver log: "not seen" in one scan, -90 dBm in the next), so scan up to kScanTries times.
constexpr int kScanTries = 3;
Join joinWifi() {
  wsec::NetRecord r;
  if (!secrets::netStored(r)) return Join::NotSeen;
  WiFi.persistent(false);
  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(false);
  int best = -1, bestRssi = -1000;
  for (int t = 0; t < kScanTries && best < 0; ++t) {
    const int n = WiFi.scanNetworks(false, false);
    for (int i = 0; i < n; ++i) {
      for (size_t s = 1; s < wsec::kWifiSlots; ++s) {
        if (r.wifi[s].ssid[0] && WiFi.SSID(i) == r.wifi[s].ssid && WiFi.RSSI(i) > bestRssi) {
          best = (int)s;
          bestRssi = WiFi.RSSI(i);
        }
      }
    }
    Serial.printf("[fwu] scan %d: %d networks, %s\n", t + 1, n < 0 ? 0 : n,
                  best < 0 ? "no stored network seen" : r.wifi[best].ssid);
    WiFi.scanDelete();
  }
  if (best < 0) return Join::NotSeen;
  Serial.printf("[fwu] joining %s (%d dBm)\n", r.wifi[best].ssid, bestRssi);
  WiFi.begin(r.wifi[best].ssid, r.wifi[best].password);
  const uint32_t t0 = millis();
  while (WiFi.status() != WL_CONNECTED) {
    if ((uint32_t)(millis() - t0) > kJoinMs) {
      Serial.printf("[fwu] join timed out, status %d\n", (int)WiFi.status());
      return Join::Timeout;
    }
    vTaskDelay(pdMS_TO_TICKS(250));
  }
  return Join::Ok;
}
void leaveWifi() {
  WiFi.disconnect(false, false);  // no WIFI_OFF: a full deinit can time out ("wifi:timeout when WiFi un-init")
}
#endif

struct Loc {
  char value[256];
};

esp_err_t onHttpEvent(esp_http_client_event_t* e) {
  if (e->event_id == HTTP_EVENT_ON_HEADER && e->header_key && e->header_value && strcasecmp(e->header_key, "Location") == 0) {
    Loc* l = static_cast<Loc*>(e->user_data);
    strncpy(l->value, e->header_value, sizeof l->value - 1);
    l->value[sizeof l->value - 1] = 0;
  }
  return ESP_OK;
}

// GET /releases/latest answers with a redirect to /releases/tag/<tag>.
bool latestTag(char* tag, size_t cap) {
  char url[96];
  snprintf(url, sizeof url, "https://github.com/%s/releases/latest", FW_UPDATE_REPO);
  Loc loc;
  loc.value[0] = 0;
  esp_http_client_config_t cfg = {};
  cfg.url = url;
  cfg.method = HTTP_METHOD_HEAD;
  cfg.crt_bundle_attach = esp_crt_bundle_attach;
  cfg.disable_auto_redirect = true;
  cfg.timeout_ms = 15000;
  cfg.buffer_size = 2048;
  cfg.buffer_size_tx = 1024;
  cfg.event_handler = onHttpEvent;
  cfg.user_data = &loc;
  esp_http_client_handle_t c = esp_http_client_init(&cfg);
  if (!c) return false;
  const esp_err_t e = esp_http_client_perform(c);
  const int code = esp_http_client_get_status_code(c);
  esp_http_client_cleanup(c);
  Serial.printf("[fwu] latest: %s status %d\n", esp_err_to_name(e), code);
  // With disable_auto_redirect the client reports ESP_ERR_HTTP_MAX_REDIRECT for the 302, which is the answer here.
  if ((e != ESP_OK && e != ESP_ERR_HTTP_MAX_REDIRECT) || code < 300 || code > 399) return false;
  return wupd::tagFromLocation(loc.value, tag, cap);  // no release: Location is /releases, no tag
}

bool install(const char* url, bool& timedOut) {
  esp_http_client_config_t hc = {};
  hc.url = url;
  hc.crt_bundle_attach = esp_crt_bundle_attach;
  hc.timeout_ms = 20000;
  hc.buffer_size = 4096;     // the redirect to objects.githubusercontent.com carries a long signed URL
  hc.buffer_size_tx = 2048;
  esp_https_ota_config_t oc = {};
  oc.http_config = &hc;
  esp_https_ota_handle_t h = nullptr;
  esp_err_t e = esp_https_ota_begin(&oc, &h);
  if (e != ESP_OK) {
    Serial.printf("[fwu] ota begin: %s\n", esp_err_to_name(e));
    timedOut = e == ESP_ERR_TIMEOUT;
    return false;
  }
  while ((e = esp_https_ota_perform(h)) == ESP_ERR_HTTPS_OTA_IN_PROGRESS) {
    g_kb.store((uint32_t)esp_https_ota_get_image_len_read(h) / 1024u);
  }
  if (e != ESP_OK || !esp_https_ota_is_complete_data_received(h)) {
    Serial.printf("[fwu] ota perform: %s\n", esp_err_to_name(e));
    esp_https_ota_abort(h);
    return false;
  }
  e = esp_https_ota_finish(h);
  if (e != ESP_OK) Serial.printf("[fwu] ota finish: %s\n", esp_err_to_name(e));
  return e == ESP_OK;
}

void taskFn(void*) {
  Stage result = Stage::Failed;
  g_stage.store((uint8_t)Stage::Joining);
  Serial.printf("[fwu] start, role %s, version %s, heap %u largest %u\n", kRole, FW_VERSION,
                (unsigned)heap_caps_get_free_size(MALLOC_CAP_8BIT),
                (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_8BIT));
  const Join j = joinWifi();
  if (j != Join::Ok) {
    result = j == Join::NotSeen ? Stage::NoWifi : Stage::Timeout;
  } else {
    g_stage.store((uint8_t)Stage::Checking);
    char tag[24];
    if (!latestTag(tag, sizeof tag)) {
      result = Stage::Failed;
    } else if (!wupd::newer(tag, FW_VERSION)) {
      Serial.printf("[fwu] %s is not newer than %s\n", tag, FW_VERSION);
      result = Stage::UpToDate;
    } else {
      char url[160];
      if (!wupd::assetUrl(FW_UPDATE_REPO, tag, kRole, url, sizeof url)) {
        result = Stage::Failed;
      } else {
        g_stage.store((uint8_t)Stage::Downloading);
        Serial.printf("[fwu] installing %s\n", url);
        bool timedOut = false;
        result = install(url, timedOut) ? Stage::Installed : (timedOut ? Stage::Timeout : Stage::Failed);
      }
    }
  }
  leaveWifi();
  finish(result);
  if (result == Stage::Installed) {
    vTaskDelay(pdMS_TO_TICKS(kRestartDelayMs));  // the DONE result leaves over BLE first
    // The heater may have been started during the download. The new image boots at the next restart anyway.
    while (g_blocked && g_blocked()) vTaskDelay(pdMS_TO_TICKS(5000));
    esp_restart();
  }
  g_active.store(false);
  vTaskDelete(nullptr);
}

uint8_t start(bool viaBle, uint8_t tag) {
  bool expected = false;
  if (!g_active.compare_exchange_strong(expected, true)) return (uint8_t)wh::CmdResult::Busy;
  if ((g_blocked && g_blocked())) {
    g_active.store(false);
    return (uint8_t)wh::CmdResult::Busy;
  }
  if (!provisioned()) {
    g_active.store(false);
    return (uint8_t)wh::CmdResult::Unsupported;
  }
  g_viaBle = viaBle;
  g_tag = tag;
  g_kb.store(0);
  g_stage.store((uint8_t)Stage::Joining);
  if (xTaskCreatePinnedToCore(taskFn, "fwUpdate", kStack, nullptr, 1, nullptr, 0) != pdPASS) {
    g_active.store(false);
    return (uint8_t)wh::CmdResult::LowMemory;
  }
  return (uint8_t)wh::CmdResult::Ok;
}

}  // namespace

void begin(BusyCheck blocked, rt::CommandQueue<rt::CmdEvent, 8>* sink) {
  g_blocked = blocked;
  g_sink = sink;
}

uint8_t requestBle(uint8_t tag) { return start(true, tag); }
uint8_t requestMenu() { return start(false, 0); }
bool blocked() { return g_blocked && g_blocked(); }
bool active() { return g_active.load(); }
Stage stage() { return (Stage)g_stage.load(); }
uint32_t progressKb() { return g_kb.load(); }
uint32_t finishedSeq() { return g_seq.load(); }

const char* stageText(Stage s) {
  switch (s) {
    case Stage::Joining: return UI_TXT("WLAN...", "WLAN...");
    case Stage::Checking: return UI_TXT("Pruefe Version", "Checking");
    case Stage::Downloading: return UI_TXT("Lade...", "Loading...");
    case Stage::Installed: return UI_TXT("Neustart", "Restarting");
    case Stage::UpToDate: return UI_TXT("Schon aktuell", "Up to date");
    case Stage::NoWifi: return UI_TXT("Kein WLAN", "No WLAN");
    case Stage::Busy: return UI_TXT("Beschaeftigt", "Busy");
    case Stage::Timeout: return UI_TXT("Zeitueberschr.", "Timeout");
    case Stage::Failed: return UI_TXT("Fehlgeschlagen", "Failed");
    default: return "";
  }
}

void markValid() {
  static bool done = false;
  if (done) return;
  done = true;
  const esp_err_t e = esp_ota_mark_app_valid_cancel_rollback();
  if (e == ESP_OK) Serial.println("[fwu] image marked valid");
}

}  // namespace fwu
