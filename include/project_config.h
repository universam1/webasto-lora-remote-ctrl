#pragma once

// Local secrets (not in git): WiFi, MQTT, OTA and the BLE passphrase. Included for every role,
// so the sender (no MQTT) also gets BLE_PASSPHRASE. MANDATORY: there are no defaults, the build
// stops when the file or the BLE passphrase is missing (in a git worktree: symlink the file from
// the main checkout).
#if !__has_include("credentials.h")
#error "include/credentials.h is missing. Copy 'credentials.h copy.template' to include/credentials.h and fill it in (in a git worktree: ln -s <main checkout>/include/credentials.h include/credentials.h)."
#endif
#include "credentials.h"

// LoRa key: mandatory, no default (the old built-in key was public in the repository).
#include "psk_hex.h"
#ifndef LORA_PSK_HEX
#error "include/credentials.h: LORA_PSK_HEX is not defined. Add '#define LORA_PSK_HEX \"<32 hex characters>\"' (openssl rand -hex 16), same value on sender and receiver."
#endif
static_assert(wh::validPskHex(LORA_PSK_HEX, sizeof(LORA_PSK_HEX) - 1), "include/credentials.h: LORA_PSK_HEX needs exactly 32 hex characters (0-9, a-f).");

#if defined(ENABLE_BLE) && ENABLE_BLE
#ifndef BLE_PASSPHRASE
#error "include/credentials.h: BLE_PASSPHRASE is not defined. Add '#define BLE_PASSPHRASE \"...\"' with at least 12 characters, see docs/ble-pwa.md."
#endif
static_assert(sizeof(BLE_PASSPHRASE) - 1 >= 12, "include/credentials.h: BLE_PASSPHRASE needs at least 12 characters.");
#endif

// -------------------------
// Board pinout (TTGO LoRa32 SX1276 OLED, https://makeradvisor.com/esp32-sx1276-lora-ssd1306-oled)
// -------------------------
// Sourced from ESPBoards TTGO LoRa32-OLED pinout table:
// - OLED (V1.0 only): RST=GPIO16, SDA=GPIO4, SCL=GPIO15
// - LoRa RST (V1.0 only): GPIO14
// Other LoRa SPI pins are consistent across revisions:
// - LoRa SPI: SCK=5, MOSI=27, MISO=19, CS=18, DIO0=26
// https://www.espboards.dev/esp32/ttgo-lora32/

// LoRa
#ifndef LORA_SCK
#define LORA_SCK 5
#endif
#ifndef LORA_MISO
#define LORA_MISO 19
#endif
#ifndef LORA_MOSI
#define LORA_MOSI 27
#endif
#ifndef LORA_CS
#define LORA_CS 18
#endif
#ifndef LORA_RST
#define LORA_RST 14
#endif
#ifndef LORA_DIO0
#define LORA_DIO0 26
#endif

// OLED (SSD1306 I2C)
#ifndef OLED_SDA
#define OLED_SDA 4
#endif
#ifndef OLED_SCL
#define OLED_SCL 15
#endif
#ifndef OLED_RST
#define OLED_RST 16
#endif

// Status LED (onboard red LED on the TTGO LoRa32 SX1276 OLED)
#ifndef STATUS_LED_PIN
#define STATUS_LED_PIN LED_BUILTIN
#endif

// Menu Button (GPIO0 on the TTGO LoRa32 SX1276 OLED)
#ifndef MENU_BUTTON_PIN
#define MENU_BUTTON_PIN GPIO_NUM_0
#endif

// OLED language: German by default; add -D UI_LANG_EN to build_flags for English texts and decimal
// points (lib/webasto_core/ui_text.h). The PWA follows the browser language instead.
// The receiver OLED is on only in the Active power state (power_task.cpp) and off in Sleep/Passive.

// A dominant level on CAN RX (another unit woke the bus) wakes the receiver from Sleep for a passive
// window. Assumes RX stays quiet while the bus sleeps; to confirm in the car.
#ifndef RX_SLEEP_CAN_WAKE
#define RX_SLEEP_CAN_WAKE 1
#endif

// Receiver in Sleep: the SX1276 scans with CAD (channel activity detection) once per sleep floor
// instead of listening continuously. The sender then prefixes every packet with a long preamble
// (lora::wakePreambleSyms). Both sides must be built with the same value. 0 = continuous RX.
#ifndef RX_LORA_CAD
#define RX_LORA_CAD 1
#endif
// Period of the receiver's tasks in Sleep, also the CAD scan period (power_task.cpp, lora_task.cpp).
#ifndef RX_SLEEP_FLOOR_MS
#define RX_SLEEP_FLOOR_MS 500
#endif

// -------------------------
// LoRa radio configuration
// -------------------------
#ifndef LORA_FREQUENCY_HZ
// Must be provided via build flag. Example: -D LORA_FREQUENCY_HZ=868E6
#error "LORA_FREQUENCY_HZ is not defined. Set it in platformio.ini build_flags."
#endif

#ifndef LORA_SYNC_WORD
#define LORA_SYNC_WORD 0x12
#endif

// LORA sets of bandwidth, spreading factor, and coding rate affect range and speed.
// Adjust these settings based on your environment and requirements.
//   ; LoRa params optimized for range:
//   ; SF11 = ~5-10 km range, ~1-2 kbps speed (recommended tradeoff)
//   ; BW125E3 = 125 kHz (standard, good sensitivity)
//   ; CR=7 = 4/7 coding rate (improved error correction for range)
//   ; For short-range high-speed: use SF7, CR5
//   ; For maximum range (extreme): use SF12, CR8
#ifdef LORA_RANGE_SHORT
#define LORA_BW 125E3
#define LORA_SF 7
#define LORA_CR 5
#endif
#ifdef LORA_RANGE_LONG
#define LORA_BW 125E3
#define LORA_SF 11
#define LORA_CR 7
#define LORA_TX_POWER_BOOST 1
#endif
// Maximum range experiment: SF12 / BW125 / CR4/5. About 2.5 dB more sensitivity than SF11 (-137 dBm),
// but airtime is 1.65 s for a status and 1.16 s for a command, so a status every 15 s is about 11 %
// duty cycle (the 10 % limit of the 433 MHz band is exceeded in bursts; the system transmits rarely).
// CR4/5 instead of 4/7 saves 20 % airtime. The low data rate flag is set by the library (symbol 32.8 ms).
#ifdef LORA_RANGE_MAX
#define LORA_BW 125E3
#define LORA_SF 12
#define LORA_CR 5
#endif
#ifdef LORA_RANGE_EXTREME
#define LORA_BW 125E3
#define LORA_SF 12
#define LORA_CR 8
#define LORA_TX_POWER_BOOST 1
#endif

#ifndef LORA_BW
#define LORA_BW 125E3
#endif

#ifndef LORA_SF
// Spreading Factor (SF):
// SF7  = ~500m range, 5.5 kbps speed (short-range high-speed)
// SF11 = ~5-10km range, 1.5 kbps speed (recommended balance) - DEFAULT
// SF12 = ~15-20km range, 0.3 kbps speed (extreme range, very slow)
#define LORA_SF 11
#endif

#ifndef LORA_CR
// Coding Rate (CR): 4/N where N=5..8 (higher = better error correction)
// CR=5 (4/5) = fast, less robust
// CR=7 (4/7) = balanced - DEFAULT
// CR=8 (4/8) = slow, most robust
#define LORA_CR 7
#endif

#ifndef LORA_TX_POWER_BOOST
// Kept for the older profiles: 1 = 20 dBm at the PA_BOOST pin. Ignored when LORA_TX_POWER_DBM is set.
#define LORA_TX_POWER_BOOST 0
#endif

#ifndef LORA_TX_POWER_DBM
// TX power in dBm at the PA_BOOST pin (the TTGO LoRa32 antenna is connected to PA_BOOST), 2..20.
// This value is the TX power after every reset (clamped to 2..20 dBm). The menu of both devices, the
// serial command "txpower <2..20>" and the PWA (BLE) change it at run time in the range 2..20 dBm; the
// choice is not stored in flash.
// Default 10 dBm: with a 0..2 dBi antenna that is 6.1..9.7 mW ERP, inside the legal limit of
// 10 mW ERP (= 12.15 dBm EIRP) in the 433.05..434.79 MHz band. Above 10 dBm (up to 20 dBm = 61..97 mW ERP)
// is over the legal standard and only for antenna tests.
// The old profile LORA_RANGE_LONG still asks for the boost (LORA_TX_POWER_BOOST = 1): 20 dBm.
#if LORA_TX_POWER_BOOST
#define LORA_TX_POWER_DBM 20
#else
#define LORA_TX_POWER_DBM 10
#endif
#endif

// TX power Auto (default after every reset on both devices, menu entry "Auto", serial "txpower auto",
// BLE OP_TX_POWER value 0): the sender starts every command at the level that worked last time (5 dBm at
// first) and raises it by 5 dB with each retry that got no ACK: 5, 10, 15, 20 dBm. The receiver answers at
// the level the sender put into its command packet (protocol v6), at least 5 dBm; without a sender within
// LORA_SENDER_ACTIVE_MS it uses LORA_TX_POWER_DBM. Any manual level switches Auto off.
// LORA_TX_POWER_AUTO_MAX is the highest level Auto may use (5..20, default 20). Above 10 dBm is over the
// 10 mW ERP limit of the 433 MHz band (see above); the owner accepts that knowingly for Auto, set
// -D LORA_TX_POWER_AUTO_MAX=10 to stay within it.
#ifndef LORA_TX_POWER_AUTO_MAX
#define LORA_TX_POWER_AUTO_MAX 20
#endif

// -------------------------
// W-BUS (Webasto) configuration
// -------------------------
// Addressing based on webasto_wbus.txt (Thermo Top V example):
// - Diagnosis/controller address = 0xF, Heater address = 0x4
// Header byte = (src<<4) | dst
#define WBUS_ADDR_CONTROLLER 0xF
#define WBUS_ADDR_HEATER 0x4

// UART pins (configurable for simulator vs receiver)
#ifndef WBUS_TX_PIN
#define WBUS_TX_PIN 17
#endif
#ifndef WBUS_RX_PIN
// GPIO25 is available on TTGO LoRa32 (GPIO16 is used by OLED_RST)
#define WBUS_RX_PIN 25
#endif
#ifndef WBUS_EN_PIN
#define WBUS_EN_PIN -1
#endif
#ifndef WBUS_SEND_BREAK
#define WBUS_SEND_BREAK 1
#endif

// -------------------------
// Application configuration
// -------------------------

// Default duration used by "start" if no prior "run <minutes>" command has been sent.
#ifndef DEFAULT_RUN_MINUTES
#define DEFAULT_RUN_MINUTES 30
#endif

// -------------------------
// Battery monitoring (TTGO LoRa32-OLED V1.0)
// -------------------------
// The board has no battery divider on GPIO35 (that pin is free): build an external one from
// the LiPo to GND, e.g. 2 x 220k, plus 100 nF from the pin to GND (source impedance, WiFi
// noise). ADC1 only (GPIO32..39): ADC2 is blocked while WiFi is on. Read with the
// eFuse-calibrated analogReadMilliVolts(); VBAT_CALIBRATION trims the divider tolerance.
#ifndef VBAT_ADC_PIN
#define VBAT_ADC_PIN 35
#endif
#ifndef VBAT_DIVIDER_RATIO
#define VBAT_DIVIDER_RATIO 2.0f
#endif
#ifndef VBAT_CALIBRATION
#define VBAT_CALIBRATION 1.0f
#endif
#ifndef VBAT_UPDATE_INTERVAL_MS
#define VBAT_UPDATE_INTERVAL_MS 1000
#endif

// -------------------------
// Low-power / latency tuning
// -------------------------
// With a sleeping receiver, the sender may need to retry a command until the receiver
// wakes up and responds with a status update that includes lastCmdSeq.

// Receiver: how long to keep LoRa in RX after waking (ms)
#ifndef RX_IDLE_LISTEN_WINDOW_MS
#define RX_IDLE_LISTEN_WINDOW_MS 3000
#endif

// Receiver: deep-sleep interval when heater is OFF/idle (ms)
#ifndef RX_IDLE_SLEEP_MS
#define RX_IDLE_SLEEP_MS 4000
#endif

// Receiver: extended wake period after heater turns OFF before returning to sleep (ms)
// This allows final status updates and ensures clean shutdown communication
#ifndef RX_OFF_EXTENDED_WAKE_MS
#define RX_OFF_EXTENDED_WAKE_MS 60000  // 1 minute
#endif

// Sender: how long to retry a command waiting for correlated status ACK (ms)
#ifndef SENDER_CMD_ACK_TIMEOUT_MS
#define SENDER_CMD_ACK_TIMEOUT_MS 15000  // Increased from 10s to give more time
#endif

// Sender: resend interval while waiting for ACK (ms)
#ifndef SENDER_CMD_RETRY_INTERVAL_MS
#define SENDER_CMD_RETRY_INTERVAL_MS 1300  // lower bound; the sender derives a longer one from airtime (lora_airtime.h)
#endif

// Receiver: W-BUS polling interval when heater is running (ms)
#ifndef RECEIVER_WBUS_POLL_INTERVAL_MS
#define RECEIVER_WBUS_POLL_INTERVAL_MS 5000  // W-BUS poll period (the build uses the kPollMs constant in heater_wbus.cpp)
#endif

// LoRa addressing (simple point-to-point)
#ifndef LORA_NODE_SENDER
#define LORA_NODE_SENDER 1
#endif
#ifndef LORA_NODE_RECEIVER
#define LORA_NODE_RECEIVER 2
#endif

// ============================================================================
// MQTT/HomeAssistant Configuration
// ============================================================================

// Feature flag - enable MQTT support
// This can be defined via build flags in platformio.ini, or uncomment here
// #define ENABLE_MQTT_CONTROL

#ifdef ENABLE_MQTT_CONTROL

// WiFi & MQTT credentials - Include from separate file (not in git)
// Copy "include/credentials.h copy.template" to include/credentials.h and fill in your credentials
#include "credentials.h"

// Two additional WPA2-PSK networks (for example a camper router and a phone hotspot).
// Define them in credentials.h; an empty SSID disables the slot. The manager scans and joins the
// strongest visible known network, so the order does not matter.
#ifndef WIFI_PSK1_SSID
#define WIFI_PSK1_SSID ""
#endif
#ifndef WIFI_PSK1_PASSWORD
#define WIFI_PSK1_PASSWORD ""
#endif
#ifndef WIFI_PSK2_SSID
#define WIFI_PSK2_SSID ""
#endif
#ifndef WIFI_PSK2_PASSWORD
#define WIFI_PSK2_PASSWORD ""
#endif

// WiFi connection parameters
#ifndef MQTT_WIFI_TIMEOUT_MS
#define MQTT_WIFI_TIMEOUT_MS 3000        // Max 3s to connect
#endif
#ifndef MQTT_WIFI_RETRY_INTERVAL_MS
#define MQTT_WIFI_RETRY_INTERVAL_MS 5000 // Retry every 5s if failed
#endif

// NOTE: MQTT broker credentials are now in credentials.h (not in git)

// MQTT topics
#ifndef MQTT_TOPIC_BASE
#define MQTT_TOPIC_BASE "webasto/receiver"
#endif
#ifndef MQTT_DISCOVERY_PREFIX
#define MQTT_DISCOVERY_PREFIX "homeassistant"
#endif

// Command validation
#ifndef MQTT_CMD_MAX_AGE_SEC
#define MQTT_CMD_MAX_AGE_SEC 3600  // Reject commands older than 1 hour
#endif

// Status publishing interval
#ifndef MQTT_STATUS_INTERVAL_MS
#define MQTT_STATUS_INTERVAL_MS 30000  // Publish status every 30s
#endif

// ============================================================================
// Phase 6: Additional Diagnostic Sensors
// ============================================================================

// Enable/disable diagnostic sensors (can be defined via build flags)
// #define MQTT_ENABLE_DIAGNOSTIC_SENSORS

#ifdef MQTT_ENABLE_DIAGNOSTIC_SENSORS
// Diagnostic sensor publishing interval (less frequent than status)
#ifndef MQTT_DIAGNOSTIC_INTERVAL_MS
#define MQTT_DIAGNOSTIC_INTERVAL_MS 60000  // Publish diagnostics every 60s
#endif
#endif

// ============================================================================
// Phase 7: OTA Updates
// ============================================================================

// Enable/disable OTA updates (can be defined via build flags)
// #define MQTT_ENABLE_OTA

#ifdef MQTT_ENABLE_OTA
// OTA check interval (check for updates every 6 hours)
#ifndef OTA_CHECK_INTERVAL_MS
#define OTA_CHECK_INTERVAL_MS 21600000  // 6 hours
#endif

// OTA topic for triggering updates
#ifndef OTA_UPDATE_TOPIC
#define OTA_UPDATE_TOPIC "webasto/receiver/ota/update"
#endif

// OTA status topic
#ifndef OTA_STATUS_TOPIC
#define OTA_STATUS_TOPIC "webasto/receiver/ota/status"
#endif
#endif // MQTT_ENABLE_OTA

#endif // ENABLE_MQTT_CONTROL

// ============================================================================
// Phase D: heater transport (CAN default), DS18B20, climate and LoRa send window
// ============================================================================

// Heater transport: CAN (TWAI) is the default. Define HEATER_TRANSPORT_WBUS=1 for W-BUS.
// (not defined here on purpose)

// Receiver CAN block on the left header: TX 32, Rs 33, RX 25 (adjacent), VBAT 35 just above.
#ifndef CAN_TX_PIN
#define CAN_TX_PIN 32
#endif
#ifndef CAN_RX_PIN
#define CAN_RX_PIN 25
#endif
#ifndef CAN_RS_PIN
#define CAN_RS_PIN -1  // -1: Rs not wired. HIGH = standby/listen-only, LOW = normal mode (receiver: 33)
#endif
#ifndef CAN_BITRATE
#define CAN_BITRATE 100000
#endif
#ifndef CAN_ALLOW_TX
#define CAN_ALLOW_TX 1  // 0 = listen-only build, setNormalMode(true) fails (CmdResult::NoBus)
#endif
#ifndef CAN_WAKE_POLL
#define CAN_WAKE_POLL 1
#endif
#ifndef CAN_WAKE_INTERVAL_MS
#define CAN_WAKE_INTERVAL_MS 60000
#endif
#ifndef DS18B20_PIN
#define DS18B20_PIN 13  // needs an output pin (GPIO34..39 are input only)
#endif
#ifndef CLIMATE_MIN_PAUSE_MS
#define CLIMATE_MIN_PAUSE_MS 120000
#endif
#ifndef LORA_SENDER_ACTIVE_MS
#define LORA_SENDER_ACTIVE_MS 1800000
#endif
#ifndef LORA_SENDER_KEEPALIVE_MS
#define LORA_SENDER_KEEPALIVE_MS 600000
#endif
#ifndef LORA_STATUS_INTERVAL_RUNNING_MS
#define LORA_STATUS_INTERVAL_RUNNING_MS 15000
#endif
#ifndef LORA_STATUS_INTERVAL_CLIMATE_MS
#define LORA_STATUS_INTERVAL_CLIMATE_MS 30000
#endif
#ifndef LORA_STATUS_INTERVAL_IDLE_MS
#define LORA_STATUS_INTERVAL_IDLE_MS 120000
#endif
#ifndef LORA_STATUS_MIN_GAP_MS
#define LORA_STATUS_MIN_GAP_MS 5000
#endif
