# Webasto device debug MCP server

MCP server (`webasto-device-debug`, package `webasto_serial_debug`) that lets Claude Code debug the
project's ESP32 boards over USB serial and BLE.

| Alias | Port | BLE name |
|---|---|---|
| `receiver` | `/dev/ttyWEBASTORECV` (USB path 1.4) | `Webasto-RX-89CA` |
| `sender` | `/dev/ttyWEBASTOSEND` (USB path 1.2), fallback `/dev/ttyUSB0` if that is a CP2102 no other alias uses | `Webasto-TX-89F2` |
| `simulator` | `/dev/ttyWEBASTOSIM` (USB path 1.1) | |
| `cansniffer` | `/dev/ttyCANSNIFF` | listed only, use the `webasto-can-capture` server |

The symlinks come from `../99-webasto-devices.rules`.

## Setup

```bash
cd mcp-serial-debug
uv venv venv
uv pip install --python venv/bin/python -e '.[dev]'
venv/bin/python -m pytest -q
```

`.mcp.json` in the repository root registers the server:

```json
"webasto-device-debug": {
  "command": "/home/sam/src/webasto-lora-remote-ctrl/mcp-serial-debug/venv/bin/python",
  "args": ["-m", "webasto_serial_debug"]
}
```

## Serial tools

| Tool | What it does |
|---|---|
| `list_devices()` | Aliases with resolved port, USB path, presence, VID:PID, and whether this server holds the port; other ttyUSB/ttyACM. Opens nothing. |
| `attach(device, reset=False)` | Opens the port without resetting the board and buffers the log (5000 lines, host timestamps). `reset=True` resets after opening. |
| `detach(device)` / `detach_all()` | Release the port(s). |
| `read_log(device, lines=50, since_s=None, grep=None)` | Newest buffered lines, optionally only the last N seconds and/or a regex filter. Each line shows its age. |
| `send_command(device, text, wait_for=None, timeout_s=10)` | Writes a line. With `wait_for` it waits for a new matching line and returns it with everything in between. |
| `reset_device(device, wait_for=None, timeout_s=15)` | EN pulse, returns the first ~40 boot lines or everything up to `wait_for`. |
| `health(device, window_s=60)` | Boots (`rst:`/banner), crash lines (Guru Meditation, Backtrace, abort, brownout), WiFi/MQTT state, last `[rt] stack` watermark per task, recent errors, serial read errors and reopens. |

`device` is an alias or a `/dev/...` path. `read_log`, `send_command`, `reset_device` and `health`
attach on demand (without reset).

Sender serial commands: `start | stop | run <min> | climate <C> <min> | climateoff | query`. Useful
waits: `\[JOB\] done`, `\[LORA\] recv`, `WEBASTO LORA RECEIVER`, `\[WiFi\] Connected`.

### No reset on attach

The CP2102 auto-reset circuit wires RTS to EN and DTR to IO0, and a plain open pulses both, which
resets the ESP32. This server sets `dtr=False` and `rts=False` on the pyserial object before
`open()`, so attaching does not touch the board. `reset_device` (and `attach(reset=True)`) pulses RTS
with DTR held low, so the board boots normally instead of entering download mode.

Ports are opened exclusively (flock + `TIOCEXCL`). If another program holds a port, `attach` fails
with "busy".

The reader thread survives transient USB errors such as "device reports readiness to read but
returned no data": it closes the port, waits 0.5 s (backing off to 5 s while the device is gone), and
reopens without a reset. `health` reports the error and reopen counts, and the log shows an
`[mcp] ... reopened` note.

Exception: a sender in deep sleep wakes up when its port is opened, even without a reset. GPIO0 is
its wake pin, and the DTR/RTS lines glitch on open (measured 2026-12-01).

### Board identity

All CP2102 report USB serial `0001`, so the aliases follow the USB port, not the board. Both
firmwares print `[id] role=receiver ble=Webasto-RX-89CA mac=30:ae:a4:37:89:c8 fw=...` at boot
(`lib/common/boot_id.h`). For older firmware the server falls back to the banner and the
`Bluetooth MAC` line. `reset_device` and `attach(reset=True)` print the board they saw. When it is
not the board of the alias, for example after cables were swapped, they print
`!! IDENTITY MISMATCH ...`, the log gets an `[mcp]` note, and `health` and `list_devices` carry the
warning. Check that line before flashing by alias.

### Detach before flashing

While attached, this server holds the port, so `pio run -t upload` and `pio device monitor` fail.
Call `detach_all()` (or `detach(device)`) first, then attach again after flashing.

## BLE tools

| Tool | What it does |
|---|---|
| `ble_scan(timeout_s=8)` | Webasto devices (name `Webasto-*` or service UUID) with address, name and RSSI. |
| `ble_auth(name_or_address, wrong_passphrase=False, passphrase=None)` | Runs only the handshake and reports ok, connect and handshake time and the info. `wrong_passphrase=True` uses a random wrong key and reports whether the device answers FAIL and drops the link. |
| `ble_read(name_or_address)` | Decodes the sealed info (role, transport, fw) and the first status notification (phase, flags, error, temperatures, voltage, odometer, climate session, LoRa link, last command). |
| `ble_command(name_or_address, op, target_c=None, duration_min=None, timeout_s=25, dbm=None, max_age_min=0)` | `heat`, `stop`, `climate_set`, `climate_off`, `query`, `tx_power`, `history_get` (or 1..7). Returns the result stages (queued, sent, acked, done/failed with CmdResult name), the status notifications seen and the last status; `history_get` also returns a summary of the downloaded history (header with total records and tiers, record count, end marker). |
| `ble_watch(name_or_address, seconds=10)` | Decoded status sequence from notifications, consecutive duplicates removed. |

`name_or_address` is `receiver`, `sender`, the full BLE name, a unique part of it (`RX`, `89F2`) or a
MAC. The decoders live in `webasto_serial_debug/profile.py` and mirror `lib/webasto_core/ble_profile.h`
and `pwa/parser.js`.

BLE calls run one at a time on the server's asyncio loop. Every step has its own timeout, every call
has an overall limit, and the connection is always closed at the end. A device that a phone or the
PWA is connected to stops advertising, so it will not show up in a scan.

### Authentication

There is no BLE pairing (`docs/ble-app-auth.md`). Every call connects, runs HELLO, CHALLENGE, PROOF
and OK on the Auth characteristic and then exchanges only sealed frames (AES-128-GCM, one counter
per direction, the characteristic number as AAD). `webasto_serial_debug/ble_auth.py` mirrors
`lib/webasto_core/ble_session.h` and `pwa/blecrypto.js`; it checks the server MAC before it sends the
proof and drops frames that are forged, replayed or moved to another characteristic.

- **Passphrase source, in this order:** the `passphrase` parameter, env `WEBASTO_BLE_PASSPHRASE`, the
  `BLE_PASSPHRASE` define in `../include/credentials.h` (the server parses only that line). It is
  never logged or returned. The key (PBKDF2, 20000 iterations) is derived once per server process.
- A device that gets a wrong proof answers FAIL and drops the link; a link that does not
  authenticate within 5 s is dropped too.

## Tests

`venv/bin/python -m pytest -q` runs without hardware:

- `test_profile.py`: status/info/result decoding, command encoding, names, including a real
  receiver status capture.
- `test_serial_pty.py`: a fake ESP32 on a pseudo-terminal: attach without reset, grep/since, send
  with wait_for, reset pulse, health counts, recovery after read errors. A guard fails any test that
  tries to open a non-pty port.
- `test_ble_logic.py`: the reference vector (K, MACs, SK, sealed command), seal/open with counters,
  replay, wrong characteristic and tampering, wrong server MAC, passphrase source, name/address
  matching, result-stage collection, the history summary, and handshake/read/command/watch/
  history flows against a fake device that runs the server end of the protocol.
- `test_stdio.py`: starts the server over stdio and lists its tools.
