# Radio configuration

LoRa link between sender and receiver: frequency, radio profile, TX power, airtime, encryption, key setup, and the sender console and range test. The packet layout is in [protocol.md](protocol.md). Pins are in [hw/README.md](hw/README.md). When the receiver sends statuses and how that affects battery is in [power.md](power.md). The BLE opcode and status bytes for TX power are in [ble.md](ble.md).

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

| Profile | Ping 12 bytes | Pong 16 bytes | Command 17 bytes | Status 31 bytes |
|---|---|---|---|---|
| SF7 CR4/5 | 41 ms | 51 ms | 51 ms | 72 ms |
| SF11 CR4/7 | 676 ms | 791 ms | 791 ms | 1135 ms |
| SF12 CR4/5 (active) | 1155 ms | 1319 ms | 1319 ms | 1810 ms |
| SF12 CR4/8 | 1450 ms | 1712 ms | 1712 ms | 2499 ms |

Values derived from the profile at run time:

| Profile | Command retry interval | Range test timeout | Range test interval |
|---|---|---|---|
| SF7 CR4/5 | 1300 ms (floor) | 1343 ms | 1843 ms |
| SF11 CR4/7 | 2476 ms | 2717 ms | 8696 ms |
| SF12 CR4/5 (active) | 3680 ms | 3724 ms | 14509 ms |
| SF12 CR4/8 | 4761 ms | 4413 ms | 18834 ms |

- Command retry interval = command airtime + status airtime + 250 ms receiver turnaround + 300 ms guard, at least 1300 ms, plus 0 to 25 % random jitter. The reply must fit between two retries, because the sender is deaf while it transmits. Job timeout and ACK mechanism are in [protocol.md](protocol.md).
- With `RX_LORA_CAD=1` (default) the tables above change for the sender's Command and Ping at SF12 CR4/5: command airtime 2007 ms instead of 1319 ms, command retry interval 4368 ms instead of 3680 ms, range test timeout 4413 ms and interval 20276 ms. The airtime of the receiver's Status and Pong is unchanged.
- Range test timeout = ping airtime + pong airtime + 250 ms + 1000 ms. The interval is the larger of 11 times the longest airtime (10 % duty cycle) and timeout + 500 ms.
- Duty cycle with the active profile: a status takes 1.81 s. A status every 15 s (heater running, interval in [power.md](power.md)) is about 12 %, which exceeds the 10 % limit while the heater runs. The firmware does not limit it. Climate mode (every 30 s) is about 6 % and idle (every 120 s) about 1.5 %.
- Transmission is asynchronous: `endPacket(true)` returns at once and TxDone arrives on DIO0. If TxDone does not arrive within 4000 ms the link re-arms receive. The longest packet of any profile (2.5 s) fits.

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
- App through BLE: opcode `OP_TX_POWER` (6), level in status byte 34, Auto flag in bit 7 of byte 41, see [ble.md](ble.md).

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

- AES-128-CTR (mbedTLS `mbedtls_aes_crypt_ctr`, `lib/common/encryption.cpp`) over the payload. The 8 byte header is plaintext. mbedTLS uses the ESP32 hardware AES engine (`CONFIG_MBEDTLS_HARDWARE_AES=y`, the IDF default, in both `sdkconfig.*`).
- Key: 16 byte pre-shared key. At boot `secrets::loraKey()` (`lib/common/secrets.cpp`) takes it from NVS (namespace `sec`, key `lora`). Without a valid record the device draws a random key with `esp_fill_random` at every boot, see [Setting the pre-shared key](#setting-the-pre-shared-key).
- Nonce: 16 bytes, implicit and not transmitted: the counter `epoch << 16 | seq` as 32 bit little endian (bytes 0 to 3), src (byte 4), dst (byte 5), 10 zero bytes. Counter blocks follow the mbedTLS CTR increment. The cipher always processes the full 32 byte payload span; only the real payload bytes go on air, so the packet size is the same as without encryption.
- Authentication: a 4 byte truncated AES-CMAC over header and ciphertext ends every packet ([protocol.md](protocol.md), MAC). The MAC key is AES-128-ECB of the 16 byte ASCII string `webasto-lora-mac` under the LoRa key, computed in `AES128CTR::setKey`, so the CTR key never keys the CMAC.
- Order on send (`proto::sealPacket`): set the epoch, encrypt, then MAC over header and ciphertext. On receive (`LoRaLink::recv`, `proto::openPacket`): length, magic, MAC (constant-time compare), then decrypt.
- A device with another key fails the MAC check and drops the packet with `[LORA] drop: MAC check failed, wrong key or altered (type=.. size=..)`. It shows no values from it.
- Sender and receiver use separate seq counters; src differs, so the two directions never share a nonce. The epoch changes at every boot, so nonces do not repeat across boots. A retransmission of a job reuses seq and epoch and therefore the keystream; only `txDbm` can differ between the copies.

### Replay check

- Epoch: a boot counter per transmitter in NVS (namespace `lora`, key `epoch`, `secrets::nextLoraEpoch`). `LoRaLink::begin` adds 1 at every boot, and `LoRaLink::send` adds 1 when seq wraps, so the counter `epoch << 16 | seq` only rises. Nothing resets it: neither the erase in the setup nor a new key, because it has its own namespace. The log prints `[LORA] Init OK, epoch N`. At 0xFFFF (65535 boots) the epoch stays.
- Receiver (`src/receiver/lora_task.cpp`, `wh::ReplayGuard` in `lib/webasto_core/replay_guard.h`): after the MAC and the node pair, and before any side effect, the counter must be above the high-water mark. The same counter again within the same boot is a retry of the running or last finished job (Repeat) and goes to the ACK tracker ([protocol.md](protocol.md), ACK and retry). A lower counter is dropped with `[lora] drop: replayed or old packet (counter E.S, have E.S), N dropped`.
- The receiver stores the mark in NVS (key `rxhw`) on every fresh command, not on pings. After a receiver reboot the stored mark itself counts as old, so a recorded last command cannot run again. The log prints `[lora] replay check from E.S` at start.
- A fresh counter is always a new command, even when its seq equals the last finished seq. Only a Repeat reaches `LoraAckTracker::onPacket`.
- Sender: the same check in RAM only, from 0 at every boot, for the receiver's statuses and pongs (`[LORA] drop: old receiver packet (counter E.S)`). A replayed status could only show old values.
- The setup clears `rxhw` only for a different key (`secrets::storeLoraKey` compares with the stored one) and with the erase (`eraseAll`, namespace `sec`). A setup with the same passphrase keeps the mark, so packets recorded before it stay old.
- Recovery: a sender whose whole flash was erased (esptool `erase_flash`, or a replacement board) starts again at epoch 1, and a receiver with a higher mark drops its packets. Set up the receiver with the erase, or both devices with a new passphrase: both clear the mark.
- Verified on the bench (2026-12-02, both boards FW 2.0.0): a query works in both directions (17 and 31 bytes). After a sender reset the receiver accepts epoch 2. A test build with the epoch forced to 1 got 5 drops `counter 1.1, have 2.1` and no reply. A test build with one flipped key bit got only `MAC check failed` drops.

### Setting the pre-shared key

The firmware has no compiled-in key. The key comes only from NVS and is written by the BLE setup from the app ([ble.md](ble.md), section Provisioning). The app derives it from the passphrase under Einstellungen, Zugang, so every device set up with the same passphrase gets the same key.

- Sender and receiver must hold the same key. Set up both with the same passphrase.
- A device that is not set up (fresh flash, or after ProvClear) uses a random key drawn at every boot. Its packets, and packets to it, fail the MAC check and are dropped. The log says `[secrets] LoRa key not set up (random until the setup)`, or `[secrets] LoRa key from NVS` with a setup.
- The former built-in key was public in the repository and must not be used.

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
| `prov` | opens the setup window like the menu item Einrichten and prints the code to the serial port, see [ble.md](ble.md), section Provisioning |

The receiver console has `txpower` (above), `sleep` (leaves Active at once, see [power.md](power.md), section Wake sources), `update`, `status`, `can` and `prov`.

| Command | Output |
| --- | --- |
| `status` | firmware version, power state, heap, BLE and LoRa state, heater phase and bus state, climate status with interior temperature, last command result |
| `can` | TWAI driver mode and state, TEC and REC, frames received and sent, ACK counters, Rs and CRX pin levels, last raw 0x5D3 and 0x3E5 with age |
| `can wake` | sends one neutral 0x5D3 (equal to the roof unit's value) on the vehicle bus; the log shows whether somebody ACKed it |

### Range test (ping-pong)

The range test measures the link without touching the heater and gives both directions in one run.

1. Set the same fixed TX power on both devices, see TX power. Auto does not change the level during a test, and pings and pongs go out at the level the radio holds.
2. Start it on the sender with the menu item "Ping-Pong" (long press) or `ping [n]`. The receiver has no menu entry for it.
3. The sender sends a ping (12 bytes). The receiver answers at once with a pong that carries the RSSI and SNR it measured for that ping. Uplink is the receiver hearing the sender (from the pong payload). Downlink is the sender hearing the receiver.
4. Timeout and interval come from the radio profile, see Airtime. The interval is start to start and is at least 11 times the longest airtime (10 % duty cycle).
5. Stop with the menu item again, with the "Aus" entry, or with `pingstop`. A heater command also ends a running test, and a test does not start while a command runs.

Counters: sent, ok, lost (no pong within the timeout), late (pong after the timeout, the ping stays counted as lost) and stray (pong that matches no ping). Loss in percent is lost divided by ok + lost. The round trip time runs from the end of the ping transmission to the pong and includes both airtimes.

- The OLED shows the sender's TX level, pings sent, answered and lost, the loss in percent, the last RSSI and SNR of both directions and the last round trip time. The result stays on the display for 20 s after the end.
- The serial log has one `[PING]` line per ping. At the end it prints sent, ok, lost, late, loss and the longest run of lost pings, then min, average and max of RSSI, SNR and round trip time for both directions.
- A ping does not open the receiver's sender window and never reaches the heater. Pings and pongs are encrypted like all packets.

### Link test tool

`pio run -e loratest -t upload` builds `src/loratest/main.cpp`, a standalone tool without protocol or encryption: SF7, BW125, CR4/5, sync word 0x12, 433 MHz. Serial keys: `t` transmit a test packet, `r` receive, `f` cycle through 433, 868, 866, 915 MHz and 869.5 MHz, `p` toggle TX power between 2 and 17 dBm. It starts at 2 dBm. `n` scans the 433.05 to 434.79 MHz band: 33 channel centres 50 kHz apart from 433.1125 MHz, 1.5 s of RSSI samples per channel, 4 rounds, and prints average, 95th percentile, maximum and the share of samples 6 dB above the quietest channel. Bench (2026-12-05, sender on the desk, receiver silent): every channel averaged -110 to -112 dBm with a 95th percentile of -108 to -110.5 dBm. 433.175 MHz lies within 1 dB of the quietest channel. Only 433.862 MHz showed bursts (maximum -88 dBm, 3 % of samples). `v` and `w` run a link sweep over the same channels with both boards on `loratest`: `v` on the receiving board waits up to 120 s for a start packet on 433.175 MHz, `w` on the transmitting board sends it. Both then step through the 33 channels on a shared schedule, 3 rounds of 600 ms slots, about 60 s. In each slot the transmitter sends 4 probe packets at the current TX power (`p`, 2 dBm at start). The receiver prints, per channel, the packets received of 12, the average and minimum RSSI and the average SNR. The result contains the TX and RX matching of both boards, as in the real link. The `loratest` environment uploads to the sender port. For the receiver use `pio run -e loratest -t upload --upload-port /dev/ttyWEBASTORECV`, and flash the receiver firmware back afterwards. Bench (2026-12-05, both boards on the desk, 2 dBm): every channel received 12 of 12 probes, with an average RSSI of -63.8 to -64.9 dBm and an SNR of 9.4 to 9.7 dB. The spread of 1.1 dB is within the 1 dB RSSI step, so antenna and matching show no slope across the band. 433.175 MHz stays.

## Disproved, do not retry

| Claim | Test | Result |
|---|---|---|
| The SX1276 is frequency agile, so 868 MHz or 915 MHz works on the TTGO boards | `LORA_FREQUENCY_HZ` 868E6 and 915E6 on both 433 MHz variant boards | No packet is received, RSSI is -157 dBm. The antenna and matching network are for 433 MHz |

Open items: see [ideas](ideas.md).
