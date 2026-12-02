# Radio configuration

LoRa link between sender and receiver: frequency, radio profile, TX power, airtime, encryption, key setup, and the sender console and range test. The packet layout is in [protocol.md](protocol.md). Pins are in [hw/README.md](hw/README.md). When the receiver sends statuses and how that affects battery is in [power.md](power.md). The BLE opcode and status bytes for TX power are in [ble-pwa.md](ble-pwa.md).

## Current facts

### Frequency plan

- `LORA_FREQUENCY_HZ` is set in `platformio.ini` and has no default: the build stops without it. The value is 433175000 (433.175 MHz). Sender and receiver must use the same value, profile and sync word.
- 433.175 MHz is LoRaWAN EU433 channel 1. With BW125 the signal occupies 433.1125 to 433.2375 MHz, fully inside the short range device band 433.05 to 434.79 MHz. 433.000 MHz would be half outside it.
- The band assignment for Germany allows 10 mW ERP and a 10 % duty cycle (Bundesnetzagentur Vfg. 91/2025).
- Sync word 0x12 (`LORA_SYNC_WORD`), explicit header, radio CRC on, preamble 8 symbols (library default) for the receiver's Status and Pong. With `RX_LORA_CAD` the sender's Command and Ping use 29 symbols at SF12, so a receiver that only scans in Sleep catches them, and the receiver's preamble register holds 29 as well because a shorter register does not lock on a longer preamble ([power.md](power.md), section LoRa scan in Sleep).
- The boards are 433 MHz variants. Use 433 MHz only, see the table at the end.

### Radio profile

The active profile is `-D LORA_RANGE_MAX=1` in `platformio.ini`: SF12, BW125, CR4/5. It has about 2.5 dB more sensitivity than SF11. The low data rate flag is set automatically at SF11 and SF12 (symbol time at SF12: 32.8 ms).

`include/project_config.h` defines the profiles. Exactly one flag selects one; without a flag the profile is SF11 BW125 CR4/7.

| Flag | SF | BW | CR | Raw bit rate | Note |
|---|---|---|---|---|---|
| `LORA_RANGE_SHORT` | 7 | 125 kHz | 4/5 | 5469 bit/s | |
| none, or `LORA_RANGE_LONG` | 11 | 125 kHz | 4/7 | 384 bit/s | LONG also asks for `LORA_TX_POWER_BOOST` |
| `LORA_RANGE_MAX` (active) | 12 | 125 kHz | 4/5 | 293 bit/s | |
| `LORA_RANGE_EXTREME` | 12 | 125 kHz | 4/8 | 183 bit/s | also asks for `LORA_TX_POWER_BOOST` |

`LORA_TX_POWER_BOOST` only selects 20 dBm as the reset level when `LORA_TX_POWER_DBM` is undefined. `platformio.ini` defines it as 10, so the boost flag has no effect in this build.

### Airtime

Time on air from the Semtech SX1276 formula (`lib/webasto_core/lora_airtime.h`, tested in `test/test_lora_airtime`): preamble 8, explicit header, CRC on. Packet sizes are in [protocol.md](protocol.md).

| Profile | Ping 8 bytes | Pong 12 bytes | Command 13 bytes | Status 27 bytes |
|---|---|---|---|---|
| SF7 CR4/5 | 36 ms | 41 ms | 46 ms | 67 ms |
| SF11 CR4/7 | 561 ms | 676 ms | 676 ms | 1020 ms |
| SF12 CR4/5 (active) | 991 ms | 1155 ms | 1155 ms | 1647 ms |
| SF12 CR4/8 | 1188 ms | 1450 ms | 1450 ms | 2236 ms |

Values derived from the profile at run time:

| Profile | Command retry interval | Range test timeout | Range test interval |
|---|---|---|---|
| SF7 CR4/5 | 1300 ms (floor) | 1328 ms | 1828 ms |
| SF11 CR4/7 | 2246 ms | 2487 ms | 7435 ms |
| SF12 CR4/5 (active) | 3352 ms | 3397 ms | 12706 ms |
| SF12 CR4/8 | 4237 ms | 3888 ms | 15950 ms |

- Command retry interval = command airtime + status airtime + 250 ms receiver turnaround + 300 ms guard, at least 1300 ms, plus 0 to 25 % random jitter. The reply must fit between two retries, because the sender is deaf while it transmits. Job timeout and ACK mechanism are in [protocol.md](protocol.md).
- With `RX_LORA_CAD=1` (default) the tables above change for the sender's Command and Ping at SF12 CR4/5: command airtime 1843 ms instead of 1155 ms, command retry interval 4040 ms instead of 3352 ms, range test timeout 4085 ms and interval 18473 ms. The airtime of the receiver's Status and Pong is unchanged.
- Range test timeout = ping airtime + pong airtime + 250 ms + 1000 ms. The interval is the larger of 11 times the longest airtime (10 % duty cycle) and timeout + 500 ms.
- Duty cycle with the active profile: a status takes 1.65 s. A status every 15 s (heater running, interval in [power.md](power.md)) is about 11 %, which exceeds the 10 % limit while the heater runs. The firmware does not limit it. Climate mode (every 30 s) is about 5.5 % and idle (every 120 s) about 1.4 %.
- Transmission is asynchronous: `endPacket(true)` returns at once and TxDone arrives on DIO0. If TxDone does not arrive within 4000 ms the link re-arms receive. The longest packet of any profile (2.2 s) fits.

### TX power

- The antenna is wired to the SX1276 PA_BOOST pin, so the range is 2 to 20 dBm (`LoRa.setTxPower(dbm, PA_OUTPUT_PA_BOOST_PIN)`, `lib/webasto_core/tx_power.h`). Values outside it are clamped.
- 20 dBm uses the SX1276 +20 dBm mode (PaDac 0x87). The level is not stored in flash.
- The log prints `[LORA] TX power N dBm (PaConfig=0x.. PaDac=0x..)`. Expected register values with arduino-LoRa 0.8, tested natively in `test/test_tx_power`:

| TX power | Power | PaConfig | PaDac |
|---|---|---|---|
| 2 dBm | 1.6 mW | 0x80 | 0x84 |
| 5 dBm | 3.2 mW | 0x83 | 0x84 |
| 10 dBm | 10 mW | 0x88 | 0x84 |
| 15 dBm | 31.6 mW | 0x8D | 0x84 |
| 17 dBm | 50 mW | 0x8F | 0x84 |
| 18 dBm | 63 mW | 0x8D | 0x87 |
| 19 dBm | 79 mW | 0x8E | 0x87 |
| 20 dBm | 100 mW | 0x8F | 0x87 |

- Legal limit: 10 mW ERP, which is 12.15 dBm EIRP. 10 dBm gives 6.1 to 9.7 mW ERP with a 0 to 2 dBi antenna. 20 dBm gives 61 to 97 mW ERP, six to ten times the limit. Levels above 10 dBm are for antenna tests, and the menu shows them with a trailing "!".
- `LORA_TX_POWER_DBM` (10 in `platformio.ini`) is the level the radio holds after reset until Auto sets one (see "TX power Auto"), and the receiver's fallback level when it has no sender to follow.
- Current draw per level is in [power.md](power.md).

Setting the level, on both devices:

- Menu entry "TX-Leistung" (English "TX power"): steps Auto, 2, 5, 10, 20 dBm, then Auto again. A value set by another way, for example 13 dBm, moves to the next higher step.
- Serial console: `txpower <2..20>`, `txpower min` (2 dBm), `txpower std` (10 dBm), `txpower power` (20 dBm), `txpower auto`.
- PWA through BLE: opcode `OP_TX_POWER` (6), level in status byte 34, Auto flag in bit 7 of byte 41, see [ble-pwa.md](ble-pwa.md).

A device changes only its own power, nothing goes over the air. For a symmetric test set both. Any fixed level switches Auto off on that device.

### TX power Auto

Auto is on after every reset on both devices. The ceiling is `LORA_TX_POWER_AUTO_MAX` (5 to 20 dBm, default 20). Above 10 dBm exceeds the legal limit; `-D LORA_TX_POWER_AUTO_MAX=10` keeps Auto inside it. The logic is in `lib/webasto_core/tx_auto.h`, tested in `test/test_tx_auto`.

Sender:

- A job starts at the remembered start level, 5 dBm after reset.
- Each retransmission without an ACK raises the level by 5 dB: 5, 10, 15, 20 dBm, never above the ceiling. The step is taken only if nothing valid from the receiver (status or pong) arrived since the previous transmission. If the receiver was heard, the level stays, because the link works and the receiver is only slow.
- A job that was ACKed after retries makes the level that got through the next start level.
- After 5 jobs in a row that were ACKed on the first transmission the start level drops by 5 dB, not below 5 dBm.
- A job that timed out sets the start level to the ceiling.
- The sender writes its current level into `txDbm` of every command ([protocol.md](protocol.md)).

Receiver:

- It answers statuses at the level in the last valid command, at least 5 dBm.
- It uses the base level instead when no sender packet has arrived since boot, when the sender window of 30 min (`LORA_SENDER_ACTIVE_MS`, see [power.md](power.md)) has expired, or when the level is 0 (unknown).
- The level changes right before a status goes out. Pongs go out at the level the radio holds.

Log lines: `[LORA] auto: TX 5->10 dBm (retry 2)`, `[LORA] auto: job ok at 10 dBm`, `[LORA] follow: sender 15 dBm`, `[LORA] auto: TX follows the sender`.

### Encryption

- AES-128-CTR (mbedTLS `mbedtls_aes_crypt_ctr`, `lib/common/encryption.cpp`) over the payload. The 6 byte header is plaintext. mbedTLS uses the ESP32 hardware AES engine (`CONFIG_MBEDTLS_HARDWARE_AES=y`, the IDF default, in both `sdkconfig.*`).
- Key: 16 byte pre-shared key. At boot `secrets::loraKey()` (`lib/common/secrets.cpp`) takes it from NVS (namespace `sec`, key `lora`) when a valid record is stored, otherwise from `LORA_PSK_HEX`. Nothing writes the NVS record yet ([ideas.md](ideas.md), section Secrets in NVS).
- Nonce: 16 bytes, implicit and not transmitted: seq as 32 bit little endian (bytes 0 to 3, the upper two are 0), src (byte 4), dst (byte 5), 10 zero bytes. Counter blocks follow the mbedTLS CTR increment. The cipher always processes the full 32 byte payload span; only the real payload bytes go on air, so the packet size is the same as without encryption.
- Order on send: encrypt, then CRC over the ciphertext. On receive: length, magic, CRC, then decrypt.
- CRC-16 detects bit errors only. It is unkeyed, so it gives no integrity against an attacker. There is no signature or authentication and no replay check: a command that is recorded and replayed is executed when its seq differs from the receiver's pending and last finished seq.
- Two devices with different keys exchange packets that pass the magic and CRC checks and decrypt to random bytes, so a wrong key produces no clear error.
- Sender and receiver use separate seq counters; src differs, so the two directions never share a nonce. The counters restart at 1 after every boot. A retransmission of a job reuses seq and therefore the keystream.

### Setting the pre-shared key

Generate a key and put it into `include/credentials.h` (gitignored) on the build machine:

```
openssl rand -hex 16
```

```cpp
#define LORA_PSK_HEX "00112233445566778899aabbccddeeff"  // your own value, 32 hex characters
```

- Sender and receiver must use the same key. Flash both after a change.
- The build stops when `LORA_PSK_HEX` is missing or is not exactly 32 hex characters (0 to 9, a to f), via `static_assert` in `include/project_config.h`. At boot an invalid value logs "LORA_PSK_HEX invalid" and leaves the key all zero. The log says `[secrets] LoRa key from NVS` or `from the build`.
- The former built-in key was public in the repository and must not be used.
- `include/credentials.h` also holds the BLE passphrase, see [ble-pwa.md](ble-pwa.md).

### Sender console

Serial monitor at 115200 baud on the sender:

| Command | Effect |
|---|---|
| `start` | start the heater for the last `run` value, default `DEFAULT_RUN_MINUTES` (30) |
| `run <min>` | start for 1 to 480 min and remember the value |
| `stop` | stop the heater |
| `climate <C> <min>` | enable climate control, target 10 to 24 degC, duration 10 to 480 min |
| `climateoff` | disable climate control |
| `query` | request a status |
| `ping [n]` | start the range test with n pings (1 to 100000), no n runs until `pingstop` |
| `pingstop` | stop the range test |
| `sleep` | deep sleep at once instead of after `SENDER_DEEP_SLEEP_MS` (bench); refused while a command or the range test runs. The button wakes it; opening the serial port also wakes it ([power.md](power.md), section Sender) |
| `txpower ...` | see TX power |

The receiver console has `txpower` (above) and `sleep`, which leaves Active at once, see [power.md](power.md), section Wake sources.

### Range test (ping-pong)

The range test measures the link without touching the heater and gives both directions in one run.

1. Set the same fixed TX power on both devices, see TX power. Auto does not change the level during a test, and pings and pongs go out at the level the radio holds.
2. Start it on the sender with the menu item "Ping-Pong" (long press) or `ping [n]`. The receiver has no menu entry for it.
3. The sender sends a ping (8 bytes). The receiver answers at once with a pong that carries the RSSI and SNR it measured for that ping. Uplink is the receiver hearing the sender (from the pong payload). Downlink is the sender hearing the receiver.
4. Timeout and interval come from the radio profile, see Airtime. The interval is start to start and is at least 11 times the longest airtime (10 % duty cycle).
5. Stop with the menu item again, with the "Aus" entry, or with `pingstop`. A heater command also ends a running test, and a test does not start while a command runs.

Counters: sent, ok, lost (no pong within the timeout), late (pong after the timeout, the ping stays counted as lost) and stray (pong that matches no ping). Loss in percent is lost divided by ok + lost. The round trip time runs from the end of the ping transmission to the pong and includes both airtimes.

- The OLED shows the sender's TX level, pings sent, answered and lost, the loss in percent, the last RSSI and SNR of both directions and the last round trip time. The result stays on the display for 20 s after the end.
- The serial log has one `[PING]` line per ping. At the end it prints sent, ok, lost, late, loss and the longest run of lost pings, then min, average and max of RSSI, SNR and round trip time for both directions.
- A ping does not open the receiver's sender window and never reaches the heater. Pings and pongs are encrypted like all packets.

### Link test tool

`pio run -e loratest -t upload` builds `src/loratest/main.cpp`, a standalone tool without protocol or encryption: SF7, BW125, CR4/5, sync word 0x12, 433 MHz. Serial keys: `t` transmit a test packet, `r` receive, `f` cycle through 433, 868, 866, 915 MHz and 869.5 MHz, `p` toggle TX power between 2 and 17 dBm. It starts at 2 dBm.

## Disproved, do not retry

| Claim | Test | Result |
|---|---|---|
| The SX1276 is frequency agile, so 868 MHz or 915 MHz works on the TTGO boards | `LORA_FREQUENCY_HZ` 868E6 and 915E6 on both 433 MHz variant boards | No packet is received, RSSI is -157 dBm. The antenna and matching network are for 433 MHz |

Open items: see [ideas](ideas.md).
