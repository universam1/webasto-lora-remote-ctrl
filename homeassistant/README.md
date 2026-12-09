# Home Assistant dashboard "Standheizung"

`dashboard-standheizung.yaml` is a Lovelace dashboard for the receiver's MQTT discovery entities. It follows the PWA (`pwa/`) with German text in the PWA's terms: one state sentence, big Heizen and Aus buttons, error help text, grouped values, the climate session and history graphs.

Only core cards are used (`markdown`, `shortcut`, `tile`, `heading`, `history-graph`, `gauge`), in `sections` views. No custom cards and no card-mod are needed. The `shortcut` card needs Home Assistant 2026.5 or later.

## Views

- Übersicht: state sentence ("Heizt", "Aus", "Nachlauf", "Lüftet", "Zuheizer läuft", "Klima: Ziel erreicht", "Klima wartet", "Keine Verbindung" or the error title) with interior and target temperature, Heizen and Aus buttons, error box (only on an error), value tiles, and the groups Heizung and Fahrzeug under "Weitere Werte" (Fahrzeug hidden while no vehicle value arrives).
- Klima: session state, Klima starten and Klima aus, target (only while a session runs) and duration.
- Verlauf: history graphs over 2, 12 and 24 hours for temperatures, heating power, heater and session state, starter battery and fuel used per run.
- Fahrzeug: rpm and speed gauges and tiles for ignition, engine, engine coolant, fuel level, odometer and Zuheizer. A card is hidden while its entity is `unavailable`.
- Solar: charger state, house battery, PV power, yield today, battery current and charger error, with graphs for the last 24 hours. Shows "Kein Solar-Wert" when no Victron record has arrived in the last 5 minutes.

## Controls and confirmations

Every button that commands the heater asks for confirmation first:

| Button | Action | Effect |
|---|---|---|
| Heizen | `climate.set_hvac_mode` `heat` | 30 minute heater run, the burner starts |
| Aus | `climate.set_hvac_mode` `off` | stop, the heater runs on briefly |
| Klima starten | `switch.turn_on` climate automation | climate session with the current target and duration |
| Klima aus | `switch.turn_off` climate automation | ends the session |

Status abfragen (`button.press` on the query button) wakes a sleeping vehicle bus and publishes fresh values; it has no confirmation.

A new target temperature over MQTT starts a climate session at once. A tile feature cannot ask for confirmation, so the target control is shown only while a session already runs. A new duration applies at once to a running session; without a session it is kept for the next start.

The PWA presets (Komfort 21 °C / 4 h, Eco 16 °C / 8 h, Frostschutz 10 °C / 8 h) are left out. Each one needs the target and the duration set together, which a dashboard button can only do through a script.

## Entities

The entity IDs are the ones Home Assistant creates from the discovery device "Webasto ThermoTop C" (`lib/common/mqtt_discovery.h`). If yours differ, for example because the device or an entity was renamed, use search and replace on the prefix `webasto_thermotop_c_`.

| Entity | Used for |
|---|---|
| `climate.webasto_thermotop_c_webasto_heater` | Heizen/Aus, target temperature (attribute `temperature`) |
| `switch.webasto_thermotop_c_climate_automation` | climate session on/off |
| `number.webasto_thermotop_c_climate_duration` | session duration |
| `button.webasto_thermotop_c_query_status` | Status abfragen |
| `sensor.webasto_thermotop_c_heater_state` | state (off, heating, run_on, ventilating, error) |
| `sensor.webasto_thermotop_c_heater_error` | error code (`code_1` … `code_6`) and help text |
| `sensor.webasto_thermotop_c_interior_temperature`, `_outside_temperature`, `_coolant_temperature` | temperatures |
| `sensor.webasto_thermotop_c_board_voltage` (starter battery, the entity id keeps its old name), `_heating_power`, `_fuel_used`, `_fuel_rate` | heater values |
| `sensor.webasto_thermotop_c_last_command_source`, `_lora_rssi` | Letzter Befehl, Funk (diagnostic sensors, only with `MQTT_ENABLE_DIAGNOSTIC_SENSORS`) |
| `binary_sensor.webasto_thermotop_c_bus_awake` | Verbindung zur Heizung, "Bus schläft" |
| `sensor.webasto_thermotop_c_solar_house_battery`, `_solar_power`, `_solar_yield_today`, `_solar_charge_current`, `_solar_charger_state`, `_solar_charger_error` | Solar view: Victron charger values (BLE, only with a key set in the PWA) |
| `binary_sensor.webasto_thermotop_c_auxiliary_heater_engine_running` | "Zuheizer läuft" |
| `sensor.webasto_thermotop_c_engine_speed`, `_vehicle_speed`, `_engine_coolant_temperature`, `_fuel_level`, `_odometer`, `_gear_derived` | vehicle values (receiver CAN only) |
| `binary_sensor.webasto_thermotop_c_ignition`, `_engine_running`, `_clutch_pressed`, `_brake_pressed`, `_driver_door_open`, `_low_beam`, `_reverse_gear`, `_cabin_blower` | vehicle values (receiver CAN only) |

Values that are missing show "–". The MQTT state JSON carries `climate` (pause, sensor fault, low board battery, failed start) and `remaining`, but discovery publishes no entities for them, so the dashboard cannot show "Klima pausiert" or "Klima bis …" the way the PWA does. "Klima: Ziel erreicht" is derived from interior temperature ≥ target.

## Import

1. Settings → Dashboards → Add dashboard → New dashboard from scratch, name it "Standheizung".
2. Open it, choose Edit dashboard in the three-dot menu, then Raw configuration editor in the same menu.
3. Replace the content with `dashboard-standheizung.yaml` and save.

The link from the Fahrzeug heading to the Fahrzeug view assumes the URL path `dashboard-standheizung`. Change `navigation_path` if you pick another path.
