# Ambient light

A third device: a dimmable interior light in the VW T5.2, on a Seeed XIAO ESP32-C3 (environment `light`). It shares the BLE profile, the authentication and the update over BLE with the receiver and sender ([ble.md](ble.md)). It has no LoRa, no WiFi and no display. Code: `src/light/main.cpp`, logic `lib/webasto_core/light_logic.h` (host test `test/test_light_logic`).

Status: builds and host tests pass. Not run on hardware. The Android app controls it (Einstellungen, Innenlicht), not tried with a phone and the hardware.

## Wiring

| Pin | Use |
|---|---|
| GPIO10 | Pulses (RMT) to the LED stage, inverted (high = off). Fit an external pull-up so the light stays off while the chip boots |
| GPIO4 | Optocoupler across the vehicle's interior light, low = light on, read as "door open" |
| GPIO3 | Button to ground |

From forum posts, not checked against a VW schematic: the body control module J519 switches the ground of the rear lamps, supplies a timed +12 V and switches them off after about 10 min.

## Behaviour

| State | Event | Result |
|---|---|---|
| Off | door opens | door light |
| Door light | door closes | off |
| Door light | door timeout | off until the door was closed and opened again |
| Off or door light | button or app | manual |
| Manual | door opens or closes | no change |
| Manual | manual timeout | off |
| Manual | off by button or app | off, also with the door open; the door acts again at the next opening |

Night window: between settings 11 and 12 (default 22:00 to 7:00, local time) the door light and a short press use settings 13 and 14. The level is chosen when the light switches on; a light that is already on keeps it. Double click, dimming and the app slider work as by day. Equal start and end switch the window off.

Clock: the app sets it every time the light page connects. It runs on through deep sleep and restarts, on the internal RC oscillator, and is lost when the supply is cut. Until the app connects again the day levels apply.

Button: a short press toggles, a double click gives 100 %, holding dims up when off and down when on. Five quick clicks open the setup window. A press longer than 15 s is ignored until the button is released, and a command from the app ends a running dim. Dimming stops at the lowest step. After a power-on an open door does not switch the light.

## Settings

Stored in NVS (namespace `light`). Changed over BLE.

| Key | Setting | Unit | Range | Default |
|---|---|---|---|---|
| 1 | Door brightness | 0.01 % | 1..10000 | 3000 |
| 2 | Camping brightness | 0.01 % | 1..10000 | 3000 |
| 3 | Door fade | ms | 0..5000 | 2000 |
| 4 | Camping fade | ms | 0..5000 | 2000 |
| 5 | Gamma | 0.1 | 10..50 | 28 |
| 6 | Door timeout | min | 1..120 | 10 |
| 7 | Manual timeout | min | 1..720 | 120 |
| 8 | Lowest pulse rate | Hz | 100..1000 | 300 |
| 9 | Awake time with the light off | s | 10..600 | 120 |
| 10 | Pulse width of the lowest level | 50 ns | 1..500 | 1 |
| 11 | Night from | minute of the day | 0..1439 | 1320 |
| 12 | Night until | minute of the day | 0..1439 | 420 |
| 13 | Door brightness at night | 0.01 % | 1..10000 | 1500 |
| 14 | Camping brightness at night | 0.01 % | 1..10000 | 1500 |

## Output

RMT drives the pin at all levels; there is no PWM. The level goes through the gamma curve to a duty. The pulse is the whole number of 50 ns ticks that fits the base period (1 / setting 8), and the period is shortened until the duty matches. The rate stays between the base rate and twice that, and the steps at the low end are not limited to multiples of the shortest pulse. A refill interrupt repeats the newest period, so a change lands between two pulses, up to about 100 ms late.

## BLE

Name `Webasto-LT-XXXX`, Info role 2. Command `0x40 [cmdId][sub]...`:

| Sub | Args | Action |
|---|---|---|
| 1 | `[level u16]` | set the level, 0 = off |
| 2 | none | toggle |
| 3 | none | 100 % |
| 4 | `[key u8][value u16]` | change a setting |
| 5 | `[local time u32]` | set the clock: seconds since 1970 in the phone's time zone |

Status (53 bytes, own layout): `[0]` version 1, `[1]` b0 on, b1 door open, b2 manual, b3 door blocked, b4 night, `[2..3]` level, `[4..31]` the settings as u16 in key order. Update over BLE: role byte 3, image `light.bin`.

## Setup

Five quick clicks on the button open the setup window for 2 minutes; the light blinks. Then set it up from the app, without a code ([ble.md](ble.md), setup without a code). The app sends the light the BLE key only. The button is the proof of access: anyone who can press it can set the light up anew.

## Power

Light off: after the awake time the chip goes into deep sleep. BLE is off then; the button or the door wakes it. A connected phone keeps it awake only as long as it sends commands. With the light on the chip stays awake at 80 MHz, without light sleep.

## Open

- Measure the sleep current of the whole build, including the board regulator and the LED stage.
- Measure the pulse width at the LED stage for 1, 2, 4 and 16 ticks, set setting 10 to the shortest one that passes, and choose the pulse rate.
- Light sleep with the light on.
