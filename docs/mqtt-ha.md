# MQTT and Home Assistant

The firmware has no WiFi and no MQTT ([firmware.md](firmware.md), section Build without WiFi). The phone is the uplink: after a visit the Android app publishes the receiver's status to the broker (`MqttRelay`, setup and limits in [android/app/README.md](../android/app/README.md), section Forwarding).

## Relay by the app

- Topics, retained, QoS 1, below the topic base (default `webasto/receiver`): `state`, `mode/state`, `temperature/state` and `power/state`. The payloads are the ones described under "Topics published by the receiver" and "State JSON fields" below, built from the BLE Status. The app publishes only while it is connected to the receiver, so the data is as old as the last visit.
- The app publishes no discovery messages, no `availability` topic and no last will, and it does not subscribe: no MQTT command reaches the heater. Home Assistant entities exist only when their discovery messages are on the broker already (retained from the former WiFi firmware) or are written by hand. The dashboard is described in `homeassistant/README.md`.
- The connection is MQTT 3.1.1 over plain TCP or TLS with a host name check.

## Former firmware code (not built)

No environment builds the code the rest of this file describes; the sources stay in the tree behind `WEBASTO_NO_WIFI`, and `ENABLE_MQTT_CONTROL` excludes that flag. Built with `ENABLE_MQTT_CONTROL`, the receiver published its state to an MQTT broker and accepted commands from it. Home Assistant found the entities through MQTT discovery and showed `FW_VERSION` as the device software version. The sender has no MQTT. The code is `lib/common/mqtt_client.*`, `mqtt_codec.h`, `mqtt_discovery.h` and `net_task.*`; the host tests are in `test/test_mqtt_codec/`.

## Facts of the unbuilt code

### Build and setup

- MQTT is compiled in with `-D ENABLE_MQTT_CONTROL=1` (set by no environment). `-D MQTT_ENABLE_DIAGNOSTIC_SENSORS=1` adds the diagnostic topics and entities. `MQTT_ENABLE_OTA` is commented out.
- Broker and WiFi values come only from an NVS record (namespace `sec`, key `net`, read by `secrets::net()`), written by ProvSet types 3 and 4, which the current firmware refuses ([ble.md](ble.md), section Provisioning). A receiver that is not set up has no WiFi and no MQTT and logs `[secrets] WiFi and MQTT not set up`. The client id `MQTT_CLIENT_ID` is a build value (default `webasto_receiver` in `include/project_config.h`).
- The topic base is `MQTT_TOPIC_BASE` (default `webasto/receiver`) and the discovery prefix is `MQTT_DISCOVERY_PREFIX` (default `homeassistant`). All topics below are relative to the base.
- The connection is plain TCP, no TLS. The port is set in the setup; the port field of the app defaults to 1883.
- WiFi can join one WPA2-Enterprise (PEAP) network and two WPA2-PSK networks, strongest visible known network first. Connect timeouts, back-off and fast reconnect are in `docs/power.md`, section "WiFi connect and recovery".
- In light sleep the receiver may be unreachable for a while. Wake behavior and the passive publish window are in `docs/power.md`.

### Connection

- One task, `netTask` (core 0, priority 2, 50 ms loop), owns WiFi and the MQTT client. Other tasks reach it only through queues and a snapshot buffer.
- Client ID is `MQTT_CLIENT_ID`. User name and password are sent only when the user name from the setup is not empty.
- Last will: `availability` = `offline`, retained, QoS 1. After the connect and the discovery messages the receiver publishes `online` (retained). The discovery entities do not use this topic (see State publishing); it is for external monitoring.
- Keep-alive 60 s. Socket timeout 2 s, so one connect attempt can block the net task for up to about 2 s. Client buffer 1280 bytes.
- Reconnect back-off: 1 s, 2 s, 4 s, up to 30 s, reset after a successful connect.
- On every (re)connect the receiver subscribes to the command topics, republishes all discovery messages (retry every 5 s while one fails) and forces a state publish.
- A command that arrives while the 8-entry command queue is full is dropped and logged.
- There is no age check on commands.
- There is no OTA update. The receiver is flashed over USB.

### Topics published by the receiver

| Topic | Payload | Retained | When |
| --- | --- | --- | --- |
| `availability` | `online` or `offline` | yes | connect, last will |
| `state` | JSON state document, below | yes | see "State publishing" |
| `last_cmd/state` | `{"src":"mqtt","result":"ok","tag":3}` | no | result of an MQTT command |
| `mode/state` | `heat` when the phase is heating, else `off` | yes | with `state` |
| `temperature/state` | interior temperature, else heater coolant, `21.0` (degC, one decimal) | yes | with `state`, when known |
| `power/state` | heating power in W, integer | yes | with `state`, when known |
| `lora_rssi/state` | dBm, integer | yes | every 60 s, diagnostic build |
| `lora_snr/state` | dB, two decimals | yes | every 60 s, diagnostic build |
| `last_cmd_source/state` | `menu`, `lora`, `mqtt`, `ble`, `climate` or `none` | yes | every 60 s, diagnostic build |
| `wbus_health/state` and `bus_health/state` | `{"status":"healthy"}` or `{"status":"unhealthy","details":"transport"}` | yes | every 60 s, diagnostic build |

`bus_health/state` carries the same payload as `wbus_health/state`; only the second has a discovery entity. Both report the health of the active heater transport (CAN or W-BUS).

`last_cmd/state` is published only for commands that came from MQTT, once the command reached a final result. `tag` counts received commands (8 bit, wraps). `result` is one of `ok`, `ok_unconfirmed`, `not_adopted`, `unsupported`, `busy`, `no_bus`, `bus_off`, `timeout`, `pending`.

### State publishing

- `state` is published on change at most every 10 s, and at least every 60 s. It is also published at once after a reconnect, after a command result, after a duration was stored while the climate was off, and when the power task asks for it.
- Values that are unknown or stale are omitted from the JSON. A field whose source reports only in short windows while the car sleeps (the solar block and the board battery) must stay in the document for the full `expire_after` (13 h). A shorter freshness limit drops it from the retained document and the entity shows unknown. Home Assistant shows them as unknown through the `is defined` check in each value template.
- Freshness: outside temperature, starter battery, ignition, engine running and engine coolant are omitted when older than 10 min. Engine speed, vehicle speed, clutch, brake and the door, low beam and reverse signals are omitted when older than 5 s. The cabin blower needs the ignition seen within the last 120 s and on. Odometer and fuel level stay after the last value, also while parked.
- `state` is retained, so Home Assistant has the last document right after its own restart. The entities have no `availability_topic`, so they keep the last value while the receiver sleeps. Sensors and binary sensors carry `expire_after` 46800 s (13 h: the 12 h passive interval plus 1 h), so they turn unavailable when the receiver has not reported for that long. `update_status` does not expire.

### State JSON fields

| Field | Type and unit | Notes |
| --- | --- | --- |
| `phase` | `off`, `heating`, `run_on`, `ventilating`, `error` | omitted when unknown |
| `power_w` | integer, W | with the first heater status |
| `fuel_ml` | integer, mL | fuel used in the current or last run |
| `fuel_lph` | number, L/h, two decimals | |
| `coolant` | number, degC | heater coolant; in the W-BUS build the temperature from the status poll |
| `aux_heater` | boolean | Zuheizer run, the phase stays `heating`, see `docs/can/komfort.md` |
| `outside`, `interior` | number, degC | interior is the DS18B20 |
| `starter_battery` | number, V | starter battery voltage from the CAN (0x571), omitted when older than 10 min |
| `board_battery` | number, V | board battery voltage from the Victron charger, see [ble.md](ble.md) (Victron SmartSolar); in the W-BUS build the heater supply. Omitted when no record arrived within 13 h (`kSolarMqttMaxAgeMs`) |
| `solar_current` | number, A | board battery charge current, negative = discharge. All `solar_*` fields are omitted when no record arrived within 13 h (`kSolarMqttMaxAgeMs`, equal to `expire_after`), so they stay valid while the car sleeps |
| `solar_power_w` | integer, W | PV power |
| `solar_yield` | number, kWh | yield today |
| `solar_state` | `off`, `low_power`, `fault`, `bulk`, `absorption`, `float`, `storage`, `equalize`, `starting`, `external_control` | omitted for other values |
| `solar_error` | integer | Victron charger error code, 0 = none |
| `odometer` | integer, km | |
| `error` | `none`, `code_1` to `code_6` | heater error, codes in `docs/can/webasto.md` |
| `bus_awake` | boolean | |
| `ign`, `engine_running` | boolean | vehicle, CAN build |
| `engine_coolant` | number, degC | vehicle, CAN build |
| `rpm` | integer, rpm | vehicle, CAN build |
| `speed` | number, km/h, one decimal | vehicle, CAN build |
| `clutch`, `brake` | boolean | vehicle, CAN build |
| `fuel_l` | integer, L | fuel level, scale unconfirmed |
| `door_driver`, `low_beam`, `reverse`, `blower` | boolean | vehicle, CAN build |
| `gear` | `none`, `1`, `2`, `3`, `higher` | derived from rpm and speed |
| `climate` | `off`, `idle`, `starting`, `heater_running`, `pause`, `sensor_fault`, `low_board_battery`, `failed` | climate controller status |
| `climate_active` | boolean | |
| `target` | integer, degC | climate target, 10 to 24 |
| `duration` | integer, min | configured session duration, 10 to 480 |
| `remaining` | integer, min | remaining session time |
| `assumed` | boolean | phase extrapolated while the bus sleeps |

Vehicle values and `gear` exist only in the CAN build. The JSON is built into a 768 byte buffer.

### Commands accepted

Payloads are text, at most 63 characters. Text compares are case insensitive. A payload that does not match is ignored and logged.

| Topic | Payload | Effect |
| --- | --- | --- |
| `mode/set` | `off` | Stop |
| `mode/set` | `heat` | Heat for 30 min; over CAN the roof unit chooses the run time |
| `minutes/set` | number 10 to 480, rounded | Heat for that many minutes (W-BUS only; ignored over CAN) |
| `query` | any | Query: answered with result `ok` and a state publish. In the CAN build it also wakes a sleeping vehicle bus and publishes the fresh values. The W-BUS build does not poll the heater, see `docs/wbus.md` |
| `update` | `PRESS` | Starts the firmware update from GitHub ([ble.md](ble.md), section Firmware update). Any other payload, including an empty or retained one, does nothing. A refusal is written to `update/state` (`refused: busy`, `refused: device not provisioned`) |
| `climate/target/set` | number 10 to 24, rounded | Starts or updates a climate session with this target and the last duration |
| `climate/duration/set` | number 10 to 480, rounded | With a session active: updates it. Otherwise stored and shown as `duration` until the next start |
| `climate/enable/set` | `on` or `true` | Starts a climate session with the stored target and duration |
| `climate/enable/set` | `off` or `false` | Ends the climate session |

Target and duration default to the values of the system snapshot until one has been received over MQTT. Climate rules (pause, back-off, board battery lockout) are in the README.

### Discovery entities

Each entity is published retained to `<prefix>/<component>/<id>/config`. The device is "Webasto ThermoTop C" with identifiers `MQTT_CLIENT_ID`. Sensor unique IDs are `<MQTT_CLIENT_ID>_<key>`.

Climate entity "Webasto Heater" (unique ID `webasto_ttgo_receiver`): modes `off` and `heat` on `mode/set` and `mode/state`, target 10 to 24 degC in steps of 1 on `climate/target/set`, target state from `state.target`, current temperature from `temperature/state`.

Sensors, all reading the `state` JSON unless a topic is given:

| Key | Name | Field | Unit and class |
| --- | --- | --- | --- |
| `heater_state` | Heater state | `phase` | enum |
| `heating_power` | Heating power | `power_w` | W |
| `fuel_rate` | Fuel rate | `fuel_lph` | L/h |
| `solar_battery` | Board battery voltage | `board_battery` | V |
| `solar_current` | Solar charge current | `solar_current` | A |
| `solar_power` | Solar power | `solar_power_w` | W |
| `solar_yield` | Solar yield today | `solar_yield` | kWh, total increasing (resets daily) |
| `solar_state` | Solar charger state | `solar_state` | diagnostic |
| `solar_error` | Solar charger error | `solar_error` | diagnostic |
| `fuel_used` | Fuel used | `fuel_ml` | mL, total increasing |
| `coolant` | Coolant temperature | `coolant` | degC |
| `interior` | Interior temperature | `interior` | degC |
| `outside` | Outside temperature | `outside` | degC |
| `voltage` | Starter battery voltage | `starter_battery` | V |
| `odometer` | Odometer | `odometer` | km, total increasing |
| `engine_coolant` | Engine coolant temperature | `engine_coolant` | degC |
| `engine_rpm` | Engine speed | `rpm` | rpm |
| `vehicle_speed` | Vehicle speed | `speed` | km/h |
| `fuel_level` | Fuel level | `fuel_l` | L |
| `gear` | Gear (derived) | `gear` | enum |
| `error` | Heater error | `error` | diagnostic |
| `lora_rssi` | LoRa RSSI | `lora_rssi/state` | dBm, diagnostic build |
| `lora_snr` | LoRa SNR | `lora_snr/state` | dB, diagnostic build |
| `last_cmd_source` | Last Command Source | `last_cmd_source/state` | diagnostic build |
| `wbus_health` | Heater bus health | `wbus_health/state`, `status` | diagnostic build, attributes from the JSON |

Binary sensors: `ignition`, `engine_running`, `clutch`, `brake`, `door_driver`, `low_beam`, `reverse`, `blower`, `aux_heater` (from the state fields `ign`, `engine_running`, `clutch`, `brake`, `door_driver`, `low_beam`, `reverse`, `blower`, `aux_heater`) and `bus_awake` (diagnostic).

Controls: number `climate_duration` (10 to 480 min, step 10, command topic `climate/duration/set`), switch `climate_enable` (payloads `ON` and `OFF`, topic `climate/enable/set`, state from `climate_active`) button `query` (payload `PRESS`, topic `query`) and button `update` (payload `PRESS`, topic `update`, category config). The sensor `update_status` (diagnostic) shows the last text of `update/state`: the stage while a run is going, then its result.

The Home Assistant entity IDs, for example `climate.webasto_thermotop_c_webasto_heater`, are listed in `homeassistant/README.md` together with the dashboard.

Open items: see [ideas](ideas.md).
