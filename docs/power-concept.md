# Power saving concept for the receiver (draft, not implemented)

Status 2026-11-29: analysis only. Nothing was measured; all current figures are estimates from
datasheets. Open questions at the end must be answered before building.

## Where we stand

- **The receiver never sleeps.** `src/receiver/main.cpp` says so explicitly (Phase D removed
  deep sleep), and `platformio.ini` builds with `-D DISABLE_SLEEP=1`. The constants
  `RX_IDLE_SLEEP_MS`, `RX_IDLE_LISTEN_WINDOW_MS` and `RX_OFF_EXTENDED_WAKE_MS` in
  `include/project_config.h` are left over from the old deep-sleep design and are unused.
- **Always on:** WiFi + MQTT (state every 10–60 s, `lib/common/net_task.cpp`), BLE advertising
  every 500 ms, OLED, seven tasks (2–100 ms), the TWAI driver, LoRa in continuous receive.
  Estimated load 60–120 mA at 5 V, roughly 1 Ah per day on the 12 V side.
- **CAN is already woken rarely.** `CanMonitor::wantWake` sends a wake frame only while the
  heater is heating or running on, the bus has been silent for 2 s and the roof unit sent
  within the last 40 min, then at most every `CAN_WAKE_INTERVAL_MS` (60 s). In idle the
  receiver sends nothing on the bus. A wake without a mode change keeps the bus awake for only
  about 5 s (measured, see `can-t5-webasto.md`, "Bus behaviour").
- **LoRa status sending** (`lib/webasto_core/send_policy.h`): only inside the 30 min window
  after the last sender packet; every 30 s in climate mode, 15 s while heating, 120 s idle.

## Can the LoRa chip wake the ESP32?

Yes. DIO0 is wired to GPIO26 on the TTGO LoRa32 (`LORA_DIO0`), an RTC-capable pin, so it can
wake the ESP32 from light sleep and deep sleep when a packet has been received (RxDone). The
SX1276 must stay in continuous receive for that.

- SX1276 continuous RX is about 11 mA at 3.3 V. That becomes the dominant consumer; the ESP32
  itself is about 0.8 mA in light sleep and 0.01 mA in deep sleep.
- **Light sleep is preferred over deep sleep:**
  - RAM stays: the 24 h history, the climate session and the LoRa ACK tracker survive. RTC RAM
    is only 8 KB.
  - No reboot (0.5–1 s) and no LoRa re-init: `LoRa.begin()` resets the chip through the RST
    pin, which would lose a packet that just arrived.
  - The extra 0.8 mA is irrelevant next to the 11 mA of the radio.
- **Later option:** duty-cycled receive (channel activity detection) with a long preamble
  from the sender. It would cut the radio to below 1 mA at the price of about 1 s more latency.
  Decide after measuring.

## Proposed states

1. **Sleep (default).** Light sleep; WiFi, BLE, OLED and the TWAI driver are off; LoRa in
   continuous RX. Wake sources: DIO0 (LoRa packet), the button (GPIO0), a timer.
2. **Passive wake (about 2× per day).**
   1. Connect WiFi first. If that fails, go back to sleep immediately **without waking the CAN
      bus** (there is nobody to report to), with a back-off before the next try.
   2. If WiFi works: wake the bus once, listen for about 6 s, publish over MQTT, go to sleep.
3. **Active.** A LoRa command, the button or an MQTT command switches everything on as today.
   After about 10 min without activity (and after run + run-on) fall back to sleep.

**Climate mode.** The DS18B20 is on the receiver, so the controller needs the CAN bus only to
start the heater. A timer wakes the ESP32 only to measure; the interval follows the distance to
the target (for example 10 min when far above, 2 min when close). Wake the bus only to start. While the
heater runs, wake it after the start, shortly before the expected end and after the stop,
instead of every 60 s. The LoRa status interval in climate mode can be longer when the sender
is not active.

**Free data.** If another unit wakes the bus (door, ignition), the CAN RX pin (GPIO25, RTC
capable) can wake the ESP32, which then reads voltage, outside temperature, odometer and fuel
without waking the bus itself. To test: does the RX pin stay quiet while the bus sleeps?

## Open questions (to answer before building)

1. MQTT / Home Assistant control: with WiFi off in sleep, a command waits for the next wake-up
   (up to 12 h, and `MQTT_CMD_MAX_AGE_SEC` discards commands after 1 h). Is "refresh passively,
   control through the sender and the PWA" enough, or must WiFi stay connected during sleep
   (light sleep with DTIM, about 2–5 mA more, commands within 1–2 s)?
2. BLE / PWA at the receiver: BLE is off in sleep; the phone would have to wake the receiver
   first (button, or through the sender). Continuous low-power advertising in sleep probably
   needs a 32 kHz crystal; not checked whether this TTGO has one. Is "wake first" acceptable?
3. Power source: starter or board battery, target in Ah per day, and can the current be
   measured at the 12 V input (now and later in sleep)?
4. Passive wake times: fixed (about every 12 h) or event driven (for example once after
   ignition off)?
5. Hardware: the CAN transceiver Rs pin is not wired. On a GPIO it could put the transceiver
   into standby. This needs a solder joint. Wanted?

## Suggested order

1. **Measure** the current at the 12 V input: as is, with the OLED off, idle.
2. **Quick wins without a redesign:** OLED off after 60 s, CPU at 80 MHz, BLE advertising
   interval 1 s, relaxed MQTT cadence. Low risk.
3. **Light-sleep prototype:** sleep with the LoRa wake source first, then the passive windows,
   then the climate logic.

Measurements and results go into this file.
