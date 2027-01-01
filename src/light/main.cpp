// Ambient light in the van (docs/light.md): Seeed XIAO ESP32-C3, BLE while awake, deep sleep while off.
// One task: the Arduino loop owns the inputs, the RMT output and BleServer.
#include <Arduino.h>
#include <Preferences.h>
#include <driver/gpio.h>
#include <driver/rmt_encoder.h>
#include <driver/rmt_tx.h>
#include <esp_mac.h>
#include <esp_sleep.h>
#include <sys/time.h>

#include "ble_name.h"
#include "ble_server.h"
#include "bulk_task.h"
#include "fw_update.h"
#include "light_logic.h"
#include "project_config.h"
#include "prov_control.h"
#include "secrets.h"

namespace lt = wh::light;

namespace {

constexpr gpio_num_t kPwmPin = (gpio_num_t)LIGHT_PWM_PIN;
constexpr gpio_num_t kDoorPin = (gpio_num_t)LIGHT_DOOR_PIN;      // optocoupler, low = interior light on
constexpr gpio_num_t kButtonPin = (gpio_num_t)LIGHT_BUTTON_PIN;  // low = pressed
constexpr size_t kRmtMem = 48;  // symbols of one channel on the C3
constexpr uint32_t kTickMs = 10;
constexpr uint32_t kValidAfterMs = 20000;

BleServer g_ble;
rt::CommandQueue<rt::Command, 8> g_queue;  // heater commands: drained and ignored
lt::Controller g_light;
char g_name[ble::kNameLen];
rmt_channel_handle_t g_rmt;
// The period on the output, written by the loop and read by the RMT refill interrupt.
portMUX_TYPE g_mux = portMUX_INITIALIZER_UNLOCKED;
uint32_t g_sym[lt::kMaxSymbols];
size_t g_symN = 0;
uint32_t g_high = UINT32_MAX, g_period = 0;
RTC_DATA_ATTR bool g_doorBlocked = false;

void loadSettings() {
  Preferences p;
  if (!p.begin("light", true)) return;
  lt::Settings s;
  const size_t len = p.getBytesLength("cfg");  // shorter from an older firmware: the rest keeps its default
  if (len && len <= sizeof(s.v) && p.getBytes("cfg", s.v, len) == len && lt::valid(s)) g_light.settings = s;
  p.end();
}

bool storeSettings() {
  Preferences p;
  if (!p.begin("light", false)) return false;
  const bool ok = p.putBytes("cfg", g_light.settings.v, sizeof(g_light.settings.v)) == sizeof(g_light.settings.v);
  p.end();
  return ok;
}

void applyOutput() {
  const lt::Pulse p = lt::pulse(g_light.level(), g_light.settings);
  if (p.high == g_high && p.period == g_period) return;
  g_high = p.high;
  g_period = p.period;
  uint32_t w[lt::kMaxSymbols];
  const size_t n = lt::symbols(p, w);
  portENTER_CRITICAL(&g_mux);
  memcpy(g_sym, w, n * sizeof w[0]);
  g_symN = n;
  portEXIT_CRITICAL(&g_mux);
}

// RMT refill: whole periods of the newest values, without end. A change therefore lands between two periods.
size_t refill(const void*, size_t, size_t, size_t free, rmt_symbol_word_t* out, bool*, void*) {
  size_t used = 0;
  portENTER_CRITICAL_ISR(&g_mux);
  while (g_symN && used + g_symN <= free) {
    for (size_t i = 0; i < g_symN; ++i) out[used++].val = g_sym[i];
  }
  portEXIT_CRITICAL_ISR(&g_mux);
  return used;
}

// The LED stage is inverted: off keeps the pin high.
void setupOutput() {
  rmt_tx_channel_config_t c = {};
  c.gpio_num = kPwmPin;
  c.clk_src = RMT_CLK_SRC_DEFAULT;
  c.resolution_hz = lt::kTickHz;
  c.mem_block_symbols = kRmtMem;
  c.trans_queue_depth = 1;
  c.flags.invert_out = 1;
  ESP_ERROR_CHECK(rmt_new_tx_channel(&c, &g_rmt));
  rmt_simple_encoder_config_t e = {};
  e.callback = refill;
  e.min_chunk_size = lt::kMaxSymbols;
  rmt_encoder_handle_t encoder;
  ESP_ERROR_CHECK(rmt_new_simple_encoder(&e, &encoder));
  ESP_ERROR_CHECK(rmt_enable(g_rmt));
  applyOutput();
  static const uint8_t unused = 0;
  rmt_transmit_config_t t = {};
  ESP_ERROR_CHECK(rmt_transmit(g_rmt, encoder, &unused, sizeof unused, &t));
}

void stopOutput() {
  rmt_disable(g_rmt);
  rmt_del_channel(g_rmt);
  gpio_set_direction(kPwmPin, GPIO_MODE_OUTPUT);
  gpio_set_level(kPwmPin, 1);
}

bool provideStatus(uint8_t out[ble::kStatusLen]) {
  lt::buildStatus(g_light, out, ble::kStatusLen);
  return true;
}

// The system clock holds local time. It runs on through deep sleep and is lost with the supply.
void readClock() {
  const time_t t = time(nullptr);
  g_light.setClock((uint32_t)t >= lt::kMinClock ? (int32_t)((t % 86400) / 60) : -1);
}

uint8_t handleLight(uint8_t, const uint8_t* args, size_t n) {
  uint32_t localS = 0;
  if (lt::parseClock(args, n, localS)) {
    const struct timeval tv = {(time_t)localS, 0};
    settimeofday(&tv, nullptr);
    readClock();
    return (uint8_t)wh::CmdResult::Ok;
  }
  bool changed = false;
  if (!lt::command(g_light, millis(), args, n, changed)) return (uint8_t)wh::CmdResult::Unsupported;
  if (changed && !storeSettings()) return (uint8_t)wh::CmdResult::NotAdopted;
  return (uint8_t)wh::CmdResult::Ok;
}

bool doorRaw() { return gpio_get_level(kDoorPin) == 0; }
bool buttonRaw() { return gpio_get_level(kButtonPin) == 0; }

void deepSleep() {
  g_doorBlocked = g_light.doorBlocked();
  fwu::markValid();  // a planned sleep must not roll back a fresh image
  g_ble.stop();
  stopOutput();
  gpio_hold_en(kPwmPin);
  gpio_deep_sleep_hold_en();
  // A blocked open door wakes on closing, otherwise on opening.
  // A stuck button wakes on release, else it would wake the chip at once.
  uint64_t low = 0, high = 0;
  (buttonRaw() ? high : low) |= 1ULL << kButtonPin;
  (doorRaw() ? high : low) |= 1ULL << kDoorPin;
  if (high) esp_sleep_enable_gpio_wakeup_on_hp_periph_powerdown(high, ESP_GPIO_WAKEUP_GPIO_HIGH);
  if (low) esp_sleep_enable_gpio_wakeup_on_hp_periph_powerdown(low, ESP_GPIO_WAKEUP_GPIO_LOW);
  Serial.println("[light] deep sleep");
  Serial.flush();
  esp_deep_sleep_start();
}

}  // namespace

void setup() {
  setCpuFrequencyMhz(80);
  const bool woke = (esp_sleep_get_wakeup_causes() & (1u << ESP_SLEEP_WAKEUP_GPIO)) != 0;
  gpio_config_t in = {};
  in.pin_bit_mask = (1ULL << kDoorPin) | (1ULL << kButtonPin);
  in.mode = GPIO_MODE_INPUT;
  in.pull_up_en = GPIO_PULLUP_ENABLE;
  gpio_config(&in);
  const bool wokeByButton = woke && (esp_sleep_get_gpio_wakeup_status() & (1ULL << kButtonPin));

  loadSettings();
  setupOutput();
  gpio_hold_dis(kPwmPin);
  Serial.begin(115200);

  // After a power-on an open door does not switch the light; after a wake-up the stored flag decides.
  g_light.begin(millis(), woke ? g_doorBlocked && doorRaw() : doorRaw());
  readClock();
  // The press that woke the chip counts, even when it is already released.
  if (wokeByButton && !buttonRaw()) {
    const uint32_t now = millis();
    g_light.tick(now - 100, doorRaw(), true);
    g_light.tick(now - 50, doorRaw(), true);
    g_light.tick(now - 40, doorRaw(), false);
    g_light.tick(now, doorRaw(), false);
  }

  uint8_t mac[6] = {0};
  esp_read_mac(mac, ESP_MAC_BT);
  ble::makeBleName(g_name, sizeof g_name, ble::RoleLight, mac);
  uint8_t key[wsec::kBleKeyLen];
  secrets::bleKey(key);
  const bool ok = g_ble.begin(g_queue, ble::RoleLight, ble::TransportNone, FW_VERSION, g_name, key);
  memset(key, 0, sizeof key);
  if (!ok) Serial.println("[light] BLE begin failed");
  g_ble.setStatusProvider(provideStatus);
  g_ble.setProvHandler(prov::handle);
  g_ble.setLightHandler(handleLight);
  g_ble.setBulkSink(xfer::bulkSink());
}

void loop() {
  const uint32_t now = millis();
  readClock();
  g_light.tick(now, doorRaw(), buttonRaw());
  applyOutput();
  if (g_light.takePairRequest()) prov::requestButton();
  g_ble.service(now);
  prov::service(g_ble, now);
  rt::Command cmd;
  while (g_queue.pop(cmd)) {}
  if (now >= kValidAfterMs) fwu::markValid();

  uint32_t last = g_light.lastActivityMs();
  const uint32_t bleLast = g_ble.lastActivityMs();
  if ((int32_t)(bleLast - last) > 0) last = bleLast;
  if (!g_light.busy() && !g_ble.bulkOpen() && !prov::active() &&
      (int32_t)(now - last) >= (int32_t)lt::get(g_light.settings, lt::kAwakeS) * 1000)
    deepSleep();
  delay(kTickMs);
}
