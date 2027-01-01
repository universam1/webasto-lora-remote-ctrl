#pragma once
// BLE GATT profile shared by sender, receiver and the app (android/protocol/src/main/kotlin/webasto/protocol/Proto.kt mirrors these layouts).
// Pure constants and offsets, no includes beyond stdint, so native tests can include it.
// UUIDs are generated once, do not change them without changing android/protocol/src/main/kotlin/webasto/protocol/Proto.kt.
#include <stdint.h>

namespace ble {

// Service 7e5a0001-..., characteristics 0002..0006
#define BLE_SERVICE_UUID "7e5a0001-4b1d-4c5e-9a3f-2f6d0c1b8a10"
#define BLE_CHR_INFO_UUID "7e5a0002-4b1d-4c5e-9a3f-2f6d0c1b8a10"    // read: [kInfoVersionAuth] only; the info itself comes sealed in OK
#define BLE_CHR_STATUS_UUID "7e5a0003-4b1d-4c5e-9a3f-2f6d0c1b8a10"  // notify, sealed
#define BLE_CHR_COMMAND_UUID "7e5a0004-4b1d-4c5e-9a3f-2f6d0c1b8a10" // write with response, sealed
#define BLE_CHR_RESULT_UUID "7e5a0005-4b1d-4c5e-9a3f-2f6d0c1b8a10"  // notify, sealed
// History download (receiver only, see OP_HISTORY_GET and history_ble.h): notify, sealed.
// Design: a separate notify characteristic, so that chunks never mix with the 4-byte results. The app
// subscribes first, then writes OP_HISTORY_GET. The result characteristic carries only the usual stages:
// QUEUED when the download starts, DONE + Ok at the end, FAILED + Busy (a download is running),
// FAILED + Unsupported (sender: no history), FAILED + LowMemory (heap guard) or FAILED + Timeout (no
// chunk could be sent for 10 s). Chunks go to the requesting connection only, at most a few per 100 ms
// service tick, and a chunk the stack cannot take is retried on the next tick (never blocks the host task).
#define BLE_CHR_HISTORY_UUID "7e5a0006-4b1d-4c5e-9a3f-2f6d0c1b8a10"
// Handshake (docs/ble.md): write + notify, plain. There is no BLE pairing; every other
// characteristic carries frames sealed with the session key (lib/webasto_core/ble_session.h).
#define BLE_CHR_AUTH_UUID "7e5a0007-4b1d-4c5e-9a3f-2f6d0c1b8a10"
// Log (receiver): notify, sealed. UTF-8 text, whole lines ended by '\n', several lines per notification, a line
// longer than one notification is split. Nothing is sent or buffered until a client subscribes. A subscribed
// client keeps the receiver out of Sleep like any connected client. Sender: the characteristic exists, no data.
#define BLE_CHR_LOG_UUID "7e5a0008-4b1d-4c5e-9a3f-2f6d0c1b8a10"
// Bulk transfer (OP_BULK, docs/ble.md "Bulk transfer"): write without response (client to device data frames
// [offset u32 LE][payload]) and notify (device to client ACK / NAK / DONE), both plain. Used only on a connection
// that opened a transfer with OP_BULK TEST or OTA_START (both roles).
#define BLE_CHR_BULK_UUID "7e5a0009-4b1d-4c5e-9a3f-2f6d0c1b8a10"

constexpr uint8_t kStatusVersion = 1;
constexpr uint8_t kInfoVersion = 1;      // layout of the sealed info in OK
constexpr uint8_t kInfoVersionAuth = 2;  // plain Info value: profile v2 (handshake required)

// Info (read): [ver u8][role u8: 0 receiver, 1 sender, 2 light][transport u8: 0 can, 1 wbus, 2 none][fw: ASCII, up to 16 bytes]
enum Role : uint8_t { RoleReceiver = 0, RoleSender = 1, RoleLight = 2 };
enum Transport : uint8_t { TransportCan = 0, TransportWbus = 1, TransportNone = 2 };

// Status (53 bytes, little endian). Fields are only appended, the version stays 1: readers accept
// 34 bytes (no S_TX_DBM), 35 bytes (no vehicle block, 35..40), 41 bytes (no body block, 41..42) and
// 43 bytes (no solar block, 43..52), and treat missing fields as unknown.
// Sentinels: temperatures INT16_MIN, voltage 0, odometer 0xFFFFFFFF, rpm / speed 0xFFFF, fuel level 0xFF,
// gear 0xFF, solar PV power / yield 0xFFFF, solar current INT16_MIN, solar state / error 0xFF.
constexpr uint8_t kStatusLen = 53;
constexpr uint8_t kStatusLenMin = 34;      // first layout, without S_TX_DBM
constexpr uint8_t kStatusLenTx = 35;       // with S_TX_DBM, without the vehicle block
constexpr uint8_t kStatusLenVehicle = 41;  // with the vehicle block, without the body block
constexpr uint8_t kStatusLenBody = 43;     // with the body block, without the solar block
enum StatusOff : uint8_t {
  S_VER = 0,            // u8 = 1
  S_FLAGS = 1,          // b0-2 phase, b3 bus awake, b4 climate active, b5 interior valid, b6 transport healthy, b7 ignition on
  S_ERR = 2,            // b0-3 error code, b4 stored, b5 kl30 lost, b6 assumed, b7 stale
  S_CLIMATE = 3,        // wh::ClimateStatus
  S_POWER_W = 4,        // u16
  S_FUEL_ML = 6,        // u16
  S_FUEL_RATE_MLPH = 8, // u16
  S_INTERIOR_DC = 10,   // i16, 0.1 degC
  S_OUTSIDE_DC = 12,    // i16
  S_COOLANT_DC = 14,    // i16 (heater coolant)
  S_ENGINE_DC = 16,     // i16 (engine coolant, 0x35B)
  S_STARTER_MV = 18,    // u16 starter battery voltage (CAN 0x571), 0 unknown
  S_ODOMETER_KM = 20,   // u32
  S_TARGET_C = 24,      // u8
  S_DURATION_MIN = 25,  // u16 (configured)
  S_REMAINING_MIN = 27, // u16
  S_RSSI = 29,          // i8 (sender only, receiver 0)
  S_SNR = 30,           // i8
  S_LINK_AGE_S = 31,    // u8, age of the last LoRa status on the sender, 255 saturates; receiver 0
  S_LAST_CMD_ID = 32,   // u8
  S_LAST_CMD_RESULT = 33,  // wh::CmdResult
  S_TX_DBM = 34,        // u8: current LoRa TX power of THIS device in dBm (2..20); other values = unknown
  S_RPM = 35,           // u16 engine speed in rpm (0x35B), 0xFFFF unknown
  S_SPEED_DKMH = 37,    // u16 vehicle speed in 0.1 km/h (0x359), 0xFFFF unknown
  S_FUEL_L = 39,        // u8 fuel level in litres (0x621, unconfirmed scale), 0xFF unknown
  S_VEHICLE = 40,       // b0 engine running, b1 clutch pressed, b2 brake pressed,
                        // b4 engine running known, b5 pedals known
  S_BODY = 41,          // b0 driver door open, b1 low beam on, b2 reverse gear, b3 cabin blower on,
                        // b4 auxiliary heater (Zuheizer) run, b5 door / low beam / reverse known (0x470),
                        // b6 blower known (0x5E1 with ignition on); b4 also on the sender (from LoRa),
                        // b7 TX power Auto is on (S_TX_DBM is then the current level), both devices
  S_GEAR = 42,          // u8 derived gear: 0 none (standing, clutch pressed, no match), 1..3, 4 higher (4th/5th),
                        // 0xFF unknown
  // Board battery and solar block (receiver only; Victron SmartSolar MPPT record younger than kSolarMaxAgeMs, with the
  // W-BUS build the board voltage is the heater supply; all unknown otherwise)
  S_BOARD_MV = 43,      // u16 board battery voltage, 0 unknown
  S_SOLAR_PV_W = 45,    // u16 PV power, 0xFFFF unknown
  S_SOLAR_YIELD_WH = 47,// u16 yield today in Wh, 0xFFFF unknown
  S_SOLAR_CURRENT_DA = 49,  // i16 battery current in 0.1 A (negative = discharge), INT16_MIN unknown
  S_SOLAR_STATE = 51,   // u8 Victron device state, 0xFF unknown
  S_SOLAR_ERROR = 52,   // u8 charger error code, 0 none, 0xFF unknown
};
constexpr uint16_t kSolarPvUnknown = 0xFFFF;
constexpr uint16_t kSolarYieldUnknown = 0xFFFF;
constexpr int16_t kSolarCurrentUnknown = INT16_MIN;
constexpr uint8_t kSolarByteUnknown = 0xFF;
constexpr uint16_t kRpmUnknown = 0xFFFF;
constexpr uint16_t kSpeedUnknown = 0xFFFF;
constexpr uint8_t kFuelUnknown = 0xFF;
constexpr uint8_t kGearUnknownByte = 0xFF;

// Command (write): [op u8][cmdId u8][args...]
enum Op : uint8_t {
  OP_HEAT = 1,         // no args
  OP_STOP = 2,         // no args
  OP_CLIMATE_SET = 3,  // [targetC u8][durationMin u16 LE], also enables the session
  OP_CLIMATE_OFF = 4,  // no args
  OP_QUERY = 5,        // no args
  OP_TX_POWER = 6,     // [dbm u8 2..20, 0 = Auto] LoRa TX power of the device the app is connected to (local, not over the air)
  OP_HISTORY_GET = 7,  // [maxAgeMin u16 LE, 0 = everything] receiver only; the data arrives on BLE_CHR_HISTORY_UUID
  OP_TIME_SET = 8,     // [epoch u32 LE, seconds since 1970 UTC] receiver only: time for the history anchors
  OP_TRIPS_GET = 0x20, // [] receiver only: the trip list (lib/webasto_core/trip_ble.h) arrives on BLE_CHR_HISTORY_UUID
  // 0x21.. reserved: battery control
  // Provisioning of the secrets (docs/ble.md, "Provisioning"). Accepted only on a connection that
  // authenticated with the code key while the provisioning window is open.
  OP_PROV_SET = 0x30,     // [type u8][payload], see lib/webasto_core/prov.h
  OP_PROV_CLEAR = 0x31,   // no args: erase the stored secrets
  OP_PROV_COMMIT = 0x32,  // no args: write the pending values, close the window, restart
  // Firmware update from GitHub releases (lib/common/fw_update.cpp). Normal connection, no args. QUEUED = running,
  // then DONE + Ok (installed, restarts), or FAILED + NotAdopted (up to date), Unsupported (no WLAN stored), Busy,
  // Timeout (WLAN or download) or LowMemory (download or install failed).
  OP_UPDATE = 0x33,
  // WiFi and MQTT of a device that is set up, over a normal connection (no setup window, keys stay).
  // NET_SET [type u8][payload] with type 3 (WiFi slot) or 4 (MQTT) as in OP_PROV_SET, staged in RAM;
  // NET_COMMIT (no args) writes them and restarts after 1.5 s. Busy while the heater runs or a job is open.
  OP_NET_SET = 0x34,
  OP_NET_COMMIT = 0x35,
  // Receiver only, normal connection: [key 16 bytes] stores the Victron Instant readout key of the SmartSolar
  // MPPT (NVS "sec"/"vic"), no args clears it. Applied at once, no restart. Sender: Unsupported.
  OP_VICTRON_SET = 0x36,
  // Receiver only, normal connection: [ASCII command] from the allow list "status", "can", "can wake". The output
  // arrives on BLE_CHR_LOG_UUID. DONE + Ok = handed over, FAILED + Unsupported (not on the list or sender), Busy
  // (previous command still pending).
  OP_CONSOLE = 0x37,
  // Bulk transfer and over-the-air update, both roles. [sub u8][args], sub BULK_ABORT (no args), BULK_TEST
  // [mode u8][total u32 LE][window u16 LE], BULK_OTA_START [role u8][flags u8][wireSize u32 LE][imageSize u32 LE]
  // [sha256 32][window u16 LE] or BULK_OTA_FINISH (no args). QUEUED = ready for frames, DONE + Ok after all bytes,
  // FAILED + Busy / Unsupported / LowMemory / Timeout. Frames and ACK / NAK / DONE travel on BLE_CHR_BULK_UUID.
  OP_BULK = 0x38,
  // Light only: [sub u8][...], lib/webasto_core/light_logic.h. Normal connection.
  OP_LIGHT = 0x40,
};

enum BulkSub : uint8_t { BULK_ABORT = 0, BULK_TEST = 1, BULK_OTA_START = 2, BULK_OTA_FINISH = 3 };
enum BulkMode : uint8_t { BULK_MODE_SINK = 0, BULK_MODE_FLASH = 1 };
// First byte of a notification on BLE_CHR_BULK_UUID: ACK [1][offset u32][crc32 u32], NAK [2][expected u32],
// DONE [3][bytes u32][rxMs u32][flashMs u32], all little endian.
enum BulkNotif : uint8_t { BULK_ACK = 1, BULK_NAK = 2, BULK_DONE = 3 };

// Result (notify): [cmdId u8][stage u8][result u8][detail u8]
enum Stage : uint8_t { STAGE_QUEUED = 0, STAGE_SENT = 1, STAGE_ACKED = 2, STAGE_DONE = 3, STAGE_FAILED = 4 };

}  // namespace ble
