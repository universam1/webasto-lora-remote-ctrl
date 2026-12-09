#pragma once
// Home Assistant MQTT discovery: topic names and the entity table. Builds the payloads with
// ArduinoJson and hands each one to an emit callback, so it does not depend on PubSubClient
// and can be size-checked on the host. Needs MQTT_TOPIC_BASE, MQTT_DISCOVERY_PREFIX and
// MQTT_CLIENT_ID and FW_VERSION (project_config.h) to be defined before inclusion.
#include <ArduinoJson.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// ---- topics (string literals, concatenated at compile time) ----------------------------
#define MQTT_T_AVAILABILITY MQTT_TOPIC_BASE "/availability"
#define MQTT_T_STATE MQTT_TOPIC_BASE "/state"
#define MQTT_T_LAST_CMD MQTT_TOPIC_BASE "/last_cmd/state"
#define MQTT_T_MODE_SET MQTT_TOPIC_BASE "/mode/set"
#define MQTT_T_MODE_STATE MQTT_TOPIC_BASE "/mode/state"
#define MQTT_T_MINUTES_SET MQTT_TOPIC_BASE "/minutes/set"
#define MQTT_T_QUERY MQTT_TOPIC_BASE "/query"
#define MQTT_T_UPDATE MQTT_TOPIC_BASE "/update"        // payload PRESS: install the newest GitHub release (deliberate, never automatic)
#define MQTT_T_UPDATE_STATE MQTT_TOPIC_BASE "/update/state"  // text of the last update run
#define MQTT_T_TEMP_STATE MQTT_TOPIC_BASE "/temperature/state"
#define MQTT_T_VOLTAGE_STATE MQTT_TOPIC_BASE "/voltage/state"
#define MQTT_T_POWER_STATE MQTT_TOPIC_BASE "/power/state"
#define MQTT_T_TARGET_SET MQTT_TOPIC_BASE "/climate/target/set"
#define MQTT_T_DURATION_SET MQTT_TOPIC_BASE "/climate/duration/set"
#define MQTT_T_ENABLE_SET MQTT_TOPIC_BASE "/climate/enable/set"
#define MQTT_T_LORA_RSSI MQTT_TOPIC_BASE "/lora_rssi/state"
#define MQTT_T_LORA_SNR MQTT_TOPIC_BASE "/lora_snr/state"
#define MQTT_T_LAST_CMD_SOURCE MQTT_TOPIC_BASE "/last_cmd_source/state"
#define MQTT_T_WBUS_HEALTH MQTT_TOPIC_BASE "/wbus_health/state"
// Trip logger. trips/event: one finished trip per message (not retained), resent every 60 s until the consumer
// answers on trips/ack with the id of the newest trip it stored. trip/last: the newest finished trip, retained.
#define MQTT_T_TRIPS_EVENT MQTT_TOPIC_BASE "/trips/event"
#define MQTT_T_TRIPS_ACK MQTT_TOPIC_BASE "/trips/ack"
#define MQTT_T_TRIP_LAST MQTT_TOPIC_BASE "/trip/last"
#define MQTT_T_TRIP_PENDING MQTT_TOPIC_BASE "/trip/pending"
#define MQTT_T_BUS_HEALTH_ALIAS MQTT_TOPIC_BASE "/bus_health/state"

namespace mqttd {

// Called once per entity with the discovery topic and the serialized JSON.
typedef bool (*EmitFn)(void* ctx, const char* topic, const char* payload);

// JSON value template for a field of the state document; missing field -> unknown.
#define MQTT_VT(field) "{{ value_json." field " if value_json." field " is defined else none }}"

struct SensorDef {
  const char* key;          // unique_id = <MQTT_CLIENT_ID>_<key>
  const char* name;
  const char* stateTopic;
  const char* deviceClass;  // nullable
  const char* unit;         // nullable
  const char* stateClass;   // nullable
  const char* valueTemplate;  // nullable
  const char* entityCategory;  // nullable ("diagnostic")
  const char* icon;         // nullable
  const char* options;      // nullable, comma separated, for device_class enum
  bool attributesFromState; // json_attributes_topic = stateTopic
  bool diagnosticGroup;     // only with MQTT_ENABLE_DIAGNOSTIC_SENSORS
};

// clang-format off
static const SensorDef kSensors[] = {
  {"heater_state",  "Heater state",   MQTT_T_STATE, "enum",        nullptr, nullptr,          MQTT_VT("phase"),     nullptr,      "mdi:fire", "off,heating,run_on,ventilating,error", false, false},
  {"heating_power", "Heating power",  MQTT_T_STATE, "power",       "W",     "measurement",    MQTT_VT("power_w"),   nullptr,      nullptr, nullptr, false, false},
  {"fuel_rate",     "Fuel rate",      MQTT_T_STATE, "volume_flow_rate", "L/h", "measurement", MQTT_VT("fuel_lph"),  nullptr,      "mdi:gas-station", nullptr, false, false},
  {"fuel_used",     "Fuel used",      MQTT_T_STATE, "volume",      "mL",    "total_increasing", MQTT_VT("fuel_ml"), nullptr,      nullptr, nullptr, false, false},
  {"coolant",       "Coolant temperature", MQTT_T_STATE, "temperature", "\xC2\xB0""C", "measurement", MQTT_VT("coolant"),  nullptr, nullptr, nullptr, false, false},
  {"interior",      "Interior temperature", MQTT_T_STATE, "temperature", "\xC2\xB0""C", "measurement", MQTT_VT("interior"), nullptr, nullptr, nullptr, false, false},
  {"outside",       "Outside temperature",  MQTT_T_STATE, "temperature", "\xC2\xB0""C", "measurement", MQTT_VT("outside"),  nullptr, nullptr, nullptr, false, false},
  {"voltage",       "Board voltage",  MQTT_T_STATE, "voltage",     "V",     "measurement",    MQTT_VT("voltage"),   nullptr,      nullptr, nullptr, false, false},
  {"battery",       "Receiver battery", MQTT_T_STATE, "voltage",   "V",     "measurement",    MQTT_VT("battery"),   "diagnostic", "mdi:battery", nullptr, false, false},
  // Victron SmartSolar MPPT (BLE advertisement, only with a key set in the PWA; the entities stay unknown without)
  {"solar_battery", "Solar house battery", MQTT_T_STATE, "voltage", "V", "measurement", MQTT_VT("solar_batt"), nullptr, "mdi:car-battery", nullptr, false, false},
  {"solar_current", "Solar charge current", MQTT_T_STATE, "current", "A", "measurement", MQTT_VT("solar_current"), nullptr, nullptr, nullptr, false, false},
  {"solar_power",   "Solar power",    MQTT_T_STATE, "power",       "W",     "measurement",    MQTT_VT("solar_power_w"), nullptr,  "mdi:solar-power", nullptr, false, false},
  {"solar_yield",   "Solar yield today", MQTT_T_STATE, "energy",   "kWh",   "total_increasing",       MQTT_VT("solar_yield"), nullptr,    nullptr, nullptr, false, false},
  {"solar_state",   "Solar charger state", MQTT_T_STATE, nullptr,  nullptr, nullptr,          MQTT_VT("solar_state"), "diagnostic", "mdi:solar-panel", nullptr, false, false},
  {"solar_error",   "Solar charger error", MQTT_T_STATE, nullptr,  nullptr, nullptr,          MQTT_VT("solar_error"), "diagnostic", "mdi:alert-circle-outline", nullptr, false, false},
  {"odometer",      "Odometer",       MQTT_T_STATE, "distance",    "km",    "total_increasing", MQTT_VT("odometer"), nullptr,     nullptr, nullptr, false, false},
  {"engine_coolant", "Engine coolant temperature", MQTT_T_STATE, "temperature", "\xC2\xB0""C", "measurement", MQTT_VT("engine_coolant"), nullptr, nullptr, nullptr, false, false},
  {"engine_rpm",    "Engine speed",   MQTT_T_STATE, nullptr,       "rpm",   "measurement",    MQTT_VT("rpm"),       nullptr,      "mdi:engine", nullptr, false, false},
  {"vehicle_speed", "Vehicle speed",  MQTT_T_STATE, "speed",       "km/h",  "measurement",    MQTT_VT("speed"),     nullptr,      nullptr, nullptr, false, false},
  // 0x621 d3 = litres, one reference point so far (unconfirmed scale)
  {"fuel_level",    "Fuel level",     MQTT_T_STATE, "volume_storage", "L",  "measurement",    MQTT_VT("fuel_l"),    nullptr,      "mdi:gas-station", nullptr, false, false},
  // rpm / speed: 1-3 measured once, "higher" = 4th or 5th (not driven yet), "none" = standing, clutch or no match
  {"gear",          "Gear (derived)", MQTT_T_STATE, "enum",        nullptr, nullptr,          MQTT_VT("gear"),      nullptr,      "mdi:car-shift-pattern", "none,1,2,3,higher", false, false},
  {"error",         "Heater error",   MQTT_T_STATE, nullptr,       nullptr, nullptr,          MQTT_VT("error"),     "diagnostic", "mdi:alert-circle-outline", nullptr, false, false},
  // Trip logger (state topic trip/last, JSON of the newest finished trip; the same JSON is the attribute set)
  {"trip_distance", "Last trip distance", MQTT_T_TRIP_LAST, "distance", "km", nullptr, MQTT_VT("km"), nullptr, "mdi:map-marker-distance", nullptr, true, false},
  {"trip_start",    "Last trip departure", MQTT_T_TRIP_LAST, "timestamp", nullptr, nullptr,
   "{{ (value_json.start | int) | timestamp_custom('%Y-%m-%dT%H:%M:%S+00:00', false) if value_json.dated else none }}", nullptr, "mdi:car-arrow-right", nullptr, false, false},
  {"trip_end",      "Last trip arrival", MQTT_T_TRIP_LAST, "timestamp", nullptr, nullptr,
   "{{ (value_json.end | int) | timestamp_custom('%Y-%m-%dT%H:%M:%S+00:00', false) if value_json.dated else none }}", nullptr, "mdi:car-arrow-left", nullptr, false, false},
  {"trip_start_km", "Last trip odometer at departure", MQTT_T_TRIP_LAST, "distance", "km", nullptr, MQTT_VT("start_km"), nullptr, nullptr, nullptr, false, false},
  {"trip_end_km",   "Last trip odometer at arrival", MQTT_T_TRIP_LAST, "distance", "km", nullptr, MQTT_VT("end_km"), nullptr, nullptr, nullptr, false, false},
  {"trips_pending", "Trips not yet stored", MQTT_T_TRIP_PENDING, nullptr, nullptr, "measurement", nullptr, "diagnostic", "mdi:cloud-upload-outline", nullptr, false, false},
  // Existing diagnostic sensors: unique ids and state topics unchanged.
  {"lora_rssi",       "LoRa RSSI",           MQTT_T_LORA_RSSI,       "signal_strength", "dBm", nullptr, nullptr, "diagnostic", nullptr, nullptr, false, true},
  {"lora_snr",        "LoRa SNR",            MQTT_T_LORA_SNR,        nullptr,           "dB",  nullptr, nullptr, "diagnostic", nullptr, nullptr, false, true},
  {"last_cmd_source", "Last Command Source", MQTT_T_LAST_CMD_SOURCE, nullptr, nullptr, nullptr, nullptr, "diagnostic", "mdi:source-branch", nullptr, false, true},
  {"wbus_health",     "Heater bus health",   MQTT_T_WBUS_HEALTH,     nullptr, nullptr, nullptr, "{{ value_json.status }}", "diagnostic", "mdi:heart-pulse", nullptr, true, true},
};
// clang-format on

inline void addDevice(JsonDocument& doc) {
  JsonObject device = doc["device"].to<JsonObject>();
  device["identifiers"].add(MQTT_CLIENT_ID);
  device["name"] = "Webasto ThermoTop C";
  device["manufacturer"] = "Custom";
  device["model"] = "TTGO LoRa32 + CAN";
  device["sw_version"] = FW_VERSION;
}

// Common part of every entity: device block, unique id. No availability_topic: the receiver reports only
// every 12 h in Passive, so entities keep the last retained value and expire via expire_after instead. Serializes and emits.
// objectId: discovery topic segment, uniqueId: unique_id.
inline bool emitEntity(EmitFn emit, void* ctx, const char* component, const char* objectId,
                       const char* uniqueId, JsonDocument& doc) {
  doc["unique_id"] = uniqueId;
  addDevice(doc);

  char topic[128];
  snprintf(topic, sizeof topic, "%s/%s/%s/config", MQTT_DISCOVERY_PREFIX, component, objectId);
  const size_t n = measureJson(doc);
  char* buf = (char*)malloc(n + 1);
  if (!buf) return false;
  serializeJson(doc, buf, n + 1);
  const bool ok = emit(ctx, topic, buf);
  free(buf);
  return ok;
}

// Sensors and binary sensors turn unavailable when no state arrived for this long: the passive interval
// (12 h, RX_PASSIVE_INTERVAL_MS) plus one hour of reserve.
#define MQTT_EXPIRE_AFTER_S 46800

inline bool emitKeyed(EmitFn emit, void* ctx, const char* component, const char* key,
                      JsonDocument& doc) {
  if ((!strcmp(component, "sensor") || !strcmp(component, "binary_sensor")) && strcmp(key, "update_status"))
    doc["expire_after"] = MQTT_EXPIRE_AFTER_S;
  char id[64];
  snprintf(id, sizeof id, "%s_%s", MQTT_CLIENT_ID, key);
  return emitEntity(emit, ctx, component, id, id, doc);
}

// The one helper for sensor entities.
inline bool publishSensorDiscovery(EmitFn emit, void* ctx, const SensorDef& s) {
  JsonDocument doc;
  doc["name"] = s.name;
  doc["state_topic"] = s.stateTopic;
  if (s.deviceClass) doc["device_class"] = s.deviceClass;
  if (s.unit) doc["unit_of_measurement"] = s.unit;
  if (s.stateClass) doc["state_class"] = s.stateClass;
  if (s.valueTemplate) doc["value_template"] = s.valueTemplate;
  if (s.attributesFromState) doc["json_attributes_topic"] = s.stateTopic;
  if (s.entityCategory) doc["entity_category"] = s.entityCategory;
  if (s.icon) doc["icon"] = s.icon;
  if (s.options) {
    JsonArray arr = doc["options"].to<JsonArray>();
    const char* p = s.options;
    while (*p) {
      const char* e = strchr(p, ',');
      const size_t len = e ? (size_t)(e - p) : strlen(p);
      char tmp[24];
      snprintf(tmp, sizeof tmp, "%.*s", (int)len, p);
      arr.add(tmp);  // copied into the document
      p += len;
      if (*p == ',') p++;
    }
  }
  return emitKeyed(emit, ctx, "sensor", s.key, doc);
}

inline bool publishClimateDiscovery(EmitFn emit, void* ctx) {
  JsonDocument doc;
  JsonObject origin = doc["origin"].to<JsonObject>();
  origin["name"] = "Webasto LoRa Controller";
  origin["sw"] = FW_VERSION;
  origin["url"] = "https://github.com/universam1/webasto-lora-remote-ctrl";
  doc["name"] = "Webasto Heater";
  doc["modes"].add("off");
  doc["modes"].add("heat");
  doc["mode_command_topic"] = MQTT_T_MODE_SET;
  doc["mode_state_topic"] = MQTT_T_MODE_STATE;
  doc["temperature_command_topic"] = MQTT_T_TARGET_SET;
  doc["temperature_state_topic"] = MQTT_T_STATE;
  doc["temperature_state_template"] = MQTT_VT("target");
  doc["current_temperature_topic"] = MQTT_T_TEMP_STATE;
  doc["min_temp"] = 10;
  doc["max_temp"] = 24;
  doc["temp_step"] = 1;
  doc["temperature_unit"] = "C";
  // Existing unique id and discovery topic stay unchanged.
  return emitEntity(emit, ctx, "climate", MQTT_CLIENT_ID, "webasto_ttgo_receiver", doc);
}

// Binary sensor on a boolean field of the state document; omitted (stale) field -> unknown.
inline bool publishBinaryDiscovery(EmitFn emit, void* ctx, const char* key, const char* name,
                                   const char* field, const char* icon) {
  JsonDocument doc;
  char tpl[128];
  snprintf(tpl, sizeof tpl, "{{ (('ON' if value_json.%s else 'OFF') if value_json.%s is defined else none) }}",
           field, field);
  doc["name"] = name;
  doc["state_topic"] = MQTT_T_STATE;
  doc["value_template"] = tpl;  // copied into the document
  if (icon) doc["icon"] = icon;
  return emitKeyed(emit, ctx, "binary_sensor", key, doc);
}

inline bool publishControlDiscovery(EmitFn emit, void* ctx) {
  bool ok = true;
  ok &= publishBinaryDiscovery(emit, ctx, "ignition", "Ignition", "ign", "mdi:key");
  ok &= publishBinaryDiscovery(emit, ctx, "engine_running", "Engine running", "engine_running", "mdi:engine");
  ok &= publishBinaryDiscovery(emit, ctx, "clutch", "Clutch pressed", "clutch", "mdi:car-clutch");
  ok &= publishBinaryDiscovery(emit, ctx, "brake", "Brake pressed", "brake", "mdi:car-brake-alert");
  // 0x470 / 0x5E1, each confirmed in one test cycle only
  ok &= publishBinaryDiscovery(emit, ctx, "door_driver", "Driver door open", "door_driver", "mdi:car-door");
  ok &= publishBinaryDiscovery(emit, ctx, "low_beam", "Low beam", "low_beam", "mdi:car-light-dimmed");
  ok &= publishBinaryDiscovery(emit, ctx, "reverse", "Reverse gear", "reverse", "mdi:car-back");
  ok &= publishBinaryDiscovery(emit, ctx, "blower", "Cabin blower", "blower", "mdi:fan");
  ok &= publishBinaryDiscovery(emit, ctx, "aux_heater", "Auxiliary heater (engine running)", "aux_heater", "mdi:fire-circle");
  {
    JsonDocument doc;
    doc["name"] = "Bus awake";
    doc["state_topic"] = MQTT_T_STATE;
    doc["value_template"] = "{{ 'ON' if value_json.bus_awake else 'OFF' }}";
    doc["entity_category"] = "diagnostic";
    ok &= emitKeyed(emit, ctx, "binary_sensor", "bus_awake", doc);
  }
  {
    JsonDocument doc;
    doc["name"] = "Climate duration";
    doc["command_topic"] = MQTT_T_DURATION_SET;
    doc["state_topic"] = MQTT_T_STATE;
    doc["value_template"] = MQTT_VT("duration");
    doc["min"] = 10;
    doc["max"] = 480;
    doc["step"] = 10;
    doc["unit_of_measurement"] = "min";
    doc["icon"] = "mdi:timer-outline";
    ok &= emitKeyed(emit, ctx, "number", "climate_duration", doc);
  }
  {
    JsonDocument doc;
    doc["name"] = "Climate automation";
    doc["command_topic"] = MQTT_T_ENABLE_SET;
    doc["state_topic"] = MQTT_T_STATE;
    doc["value_template"] = "{{ 'ON' if value_json.climate_active else 'OFF' }}";
    doc["payload_on"] = "ON";
    doc["payload_off"] = "OFF";
    doc["icon"] = "mdi:thermostat-auto";
    ok &= emitKeyed(emit, ctx, "switch", "climate_enable", doc);
  }
  {
    JsonDocument doc;
    doc["name"] = "Query status";
    doc["command_topic"] = MQTT_T_QUERY;
    doc["payload_press"] = "PRESS";
    doc["icon"] = "mdi:refresh";
    ok &= emitKeyed(emit, ctx, "button", "query", doc);
  }
  {
    JsonDocument doc;
    doc["name"] = "Update firmware";
    doc["command_topic"] = MQTT_T_UPDATE;
    doc["payload_press"] = "PRESS";
    doc["icon"] = "mdi:cloud-download-outline";
    doc["entity_category"] = "config";
    ok &= emitKeyed(emit, ctx, "button", "update", doc);
  }
  {
    JsonDocument doc;
    doc["name"] = "Update status";
    doc["state_topic"] = MQTT_T_UPDATE_STATE;
    doc["icon"] = "mdi:information-outline";
    doc["entity_category"] = "diagnostic";
    ok &= emitKeyed(emit, ctx, "sensor", "update_status", doc);
  }
  return ok;
}

// All entities. Stops at the first emit failure.
inline bool publishAllDiscovery(EmitFn emit, void* ctx, bool withDiagnosticSensors) {
  if (!publishClimateDiscovery(emit, ctx)) return false;
  for (const SensorDef& s : kSensors) {
    if (s.diagnosticGroup && !withDiagnosticSensors) continue;
    if (!publishSensorDiscovery(emit, ctx, s)) return false;
  }
  return publishControlDiscovery(emit, ctx);
}

}  // namespace mqttd
