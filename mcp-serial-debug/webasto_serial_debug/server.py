"""MCP server for debugging the Webasto ESP32 boards over USB serial and BLE.

Serial: attach without resetting the board, background ring buffer, grep/since reads,
commands with wait-for-regex, reset with boot capture, health summary.
BLE: scan, auth test, read/decode info + status, commands with result stages, history download,
status watch. Every BLE call authenticates with the BLE passphrase (no BLE pairing).
"""

from __future__ import annotations

import asyncio
import json
import logging
import re
import sys
import time
from typing import Any

from mcp.server.fastmcp import FastMCP

from . import ble as B
from .serial_link import SerialManager, analyze, fmt_lines, select_lines

logging.basicConfig(level=logging.INFO, stream=sys.stderr)
logger = logging.getLogger("webasto-serial-debug")

serial_mgr = SerialManager()
ble_tool = B.BleTool()

mcp = FastMCP(
    "webasto-device-debug",
    instructions=(
        "Debug the Webasto ESP32 boards (receiver, sender, simulator). Serial: attach opens WITHOUT "
        "resetting the board; read_log/send_command/health work on a background buffer. Call detach_all "
        "before flashing with PlatformIO or opening a port elsewhere. BLE (no pairing; every call runs the "
        "app-level handshake with the passphrase from the passphrase parameter or env WEBASTO_BLE_PASSPHRASE): ble_scan, ble_auth, ble_read, "
        "ble_command (incl. history_get and console), ble_log (receiver log and console without USB), ble_watch. The CAN "
        "sniffer is handled by the webasto-can-capture server."
    ),
)


def _j(obj: Any) -> str:
    return json.dumps(obj, indent=1, ensure_ascii=False, default=str)


async def _run(fn, *args) -> str:
    try:
        res = await asyncio.to_thread(fn, *args)
        return res if isinstance(res, str) else _j(res)
    except Exception as e:
        logger.warning("tool error: %s", e)
        return f"Error: {e}"


def _held_note(link) -> str:
    extra = []
    if link.read_errors:
        extra.append(f"read errors so far: {link.read_errors}, reopens {link.reopens}")
    if link.port_lost:
        extra.append(f"PORT LOST, retrying ({link.last_error})")
    return ("; ".join(extra) + "\n") if extra else ""


# ---------------------------------------------------------------------- serial tools

@mcp.tool()
async def list_devices() -> str:
    """List the known boards (receiver, sender, simulator, cansniffer) with resolved port, USB path,
    presence, VID:PID and whether this server holds the port open, plus any other ttyUSB/ttyACM.
    Does not open any port. The CAN sniffer is only listed; use the webasto-can-capture server for it."""
    return await _run(serial_mgr.list_devices)


def _id_note(link, since_seq: int = 0) -> str:
    """One line on which board the boot log says this is (seen after `since_seq`), or the mismatch."""
    if link.identity is None or link.identity_seq <= since_seq:
        return ""
    if link.identity_warning:
        return f"!! {link.identity_warning}\n"
    i = link.identity
    return f"board: role={i['role']} ble={i['ble']} mac={i['mac']}{' fw=' + i['fw'] if i.get('fw') else ''} ({i['source']})\n"


def _wait_identity(link, since_seq: int, timeout_s: float) -> None:
    deadline = time.monotonic() + timeout_s
    while link.identity_seq <= since_seq and time.monotonic() < deadline:
        time.sleep(0.1)


@mcp.tool()
async def attach(device: str, reset: bool = False) -> str:
    """Open a board's serial port (115200) and start buffering its log (last 5000 lines, host timestamps).

    `device`: receiver | sender | simulator, or a /dev path. By default the board is NOT reset: DTR and
    RTS are released before open(), so EN/IO0 stay high. `reset=True` pulses EN after opening and the
    boot log lands in the buffer. Attaching an already attached device is a no-op (or just resets).
    The port is held exclusively until detach/detach_all, so flashing or `pio device monitor` fail
    meanwhile."""

    def work():
        start = 0
        existing = serial_mgr._find(device)
        if existing is not None:
            start = existing.seq
        link, new = serial_mgr.attach(device, reset)
        time.sleep(0.5 if not reset else 1.5)
        if reset:
            _wait_identity(link, start, 4.0)
        lines = link.snapshot()
        head = (f"{link.label}: {'attached' if new else 'already attached'} {link.path}"
                f"{' (reset)' if reset else ' (no reset)'}; {len(lines)} lines buffered\n")
        return head + _id_note(link) + _held_note(link) + fmt_lines(lines[-20:])

    return await _run(work)


@mcp.tool()
async def detach(device: str) -> str:
    """Release one board's serial port and stop its reader (the buffer is discarded).
    Detach before flashing it with PlatformIO (`pio run -t upload`) or opening a serial monitor."""
    return await _run(serial_mgr.detach, device)


@mcp.tool()
async def detach_all() -> str:
    """Release every serial port this server holds. Call this before flashing any board with PlatformIO
    or before another program needs the ports."""
    return await _run(lambda: "\n".join(serial_mgr.detach_all()))


@mcp.tool()
async def read_log(device: str, lines: int = 50, since_s: float | None = None, grep: str | None = None) -> str:
    """Return buffered log lines of an attached board (attaches without reset if needed).

    `lines`: at most this many of the newest matching lines (0 = all). `since_s`: only lines received
    in the last N seconds. `grep`: Python regex filter, e.g. `\\[(WiFi|MQTT)\\]` or `seq=4`.
    Each line is prefixed with its age, e.g. `[-  3.20s]`. Lines starting `[mcp]` are notes from this
    server (resets, reconnects)."""

    def work():
        link = serial_mgr.get(device)
        if grep:
            re.compile(grep)
        all_lines = link.snapshot()
        sel = select_lines(all_lines, lines, since_s, grep)
        head = f"{link.label} {link.path}: {len(sel)} of {len(all_lines)} buffered lines\n"
        return head + _held_note(link) + (fmt_lines(sel) or "(no matching lines)")

    return await _run(work)


@mcp.tool()
async def send_command(device: str, text: str, wait_for: str | None = None, timeout_s: float = 10) -> str:
    """Write one line (newline appended) to the board. With `wait_for` (regex), wait until a NEW line
    matches and return it together with all lines received in between; otherwise return the lines that
    arrived within ~1.5 s.

    Sender commands: start | stop | run <min> | climate <C> <min> | climateoff | query. Typical waits:
    `\\[JOB\\] done` (job finished, shows `ok`/failure), `\\[LORA\\] recv`."""

    def work():
        link = serial_mgr.get(device)
        rx = re.compile(wait_for) if wait_for else None
        start = link.seq
        link.write_line(text)
        if rx is None:
            time.sleep(1.5)
            got = [ln for ln in link.lines_after(start)]
            return f"sent {text!r} to {link.label}; {len(got)} lines since:\n" + (fmt_lines(got) or "(none)")
        hit = link.wait_for(rx, start, timeout_s)
        got = [ln for ln in link.lines_after(start) if hit is None or ln.seq <= hit.seq]
        if hit is None:
            return (f"sent {text!r} to {link.label}; TIMEOUT after {timeout_s:.0f} s, no line matched "
                    f"/{wait_for}/. {len(got)} lines received:\n" + (fmt_lines(got[-80:]) or "(none)"))
        return (f"sent {text!r} to {link.label}; matched: {hit.text}\n{len(got)} lines up to the match:\n"
                + fmt_lines(got[-80:]))

    return await _run(work)


@mcp.tool()
async def reset_device(device: str, wait_for: str | None = None, timeout_s: float = 15) -> str:
    """Reset the board (EN pulse via RTS, DTR low so it boots normally) and capture the boot log.
    Attaches if needed. Without `wait_for`, returns the first ~40 lines after the reset. With
    `wait_for` (regex, e.g. `WEBASTO LORA RECEIVER` or `\\[WiFi\\] Connected`), waits for it and
    returns everything up to the match."""

    def work():
        link = serial_mgr.get(device)
        start = link.seq
        link.reset()
        if wait_for:
            hit = link.wait_for(re.compile(wait_for), start, timeout_s)
            got = [ln for ln in link.lines_after(start) if hit is None or ln.seq <= hit.seq]
            status = f"matched: {hit.text}" if hit else f"TIMEOUT after {timeout_s:.0f} s waiting for /{wait_for}/"
            _wait_identity(link, start, 3.0)
            return f"{link.label} reset; {status}\n" + _id_note(link, start) + fmt_lines(got[-120:])
        deadline = time.monotonic() + timeout_s
        got = []
        while time.monotonic() < deadline:
            got = [ln for ln in link.lines_after(start) if not ln.text.startswith("[mcp]")]
            if len(got) >= 40:
                break
            time.sleep(0.2)
        if not got:
            return f"{link.label} reset; no output within {timeout_s:.0f} s (powered? right port?)"
        _wait_identity(link, start, max(0.0, min(4.0, deadline - time.monotonic())))
        note = _id_note(link, start) or "board: no identity line seen in the boot log (old firmware?)\n"
        return f"{link.label} reset; first {min(40, len(got))} boot lines:\n" + note + fmt_lines(got[:40])

    return await _run(work)


@mcp.tool()
async def health(device: str, window_s: float = 60) -> str:
    """Summarize an attached board's buffered log: boots/resets (`rst:` lines and boot banners) and crash
    lines (Guru Meditation, Backtrace, abort, brownout) within `window_s`, last WiFi and MQTT state,
    last `[rt] stack` watermark per task, failed tasks, recent error lines, plus serial read errors and
    reconnects of this server's reader."""

    def work():
        link = serial_mgr.get(device)
        rep = analyze(link.snapshot(), window_s)
        rep = {
            "device": link.label, "path": link.path,
            "attached_for_s": round(time.monotonic() - link.attached_at, 1),
            "serial": {"bytes_rx": link.bytes_rx, "read_errors": link.read_errors, "reopens": link.reopens,
                       "port_lost": link.port_lost, "last_error": link.last_error or None,
                       "resets_by_tool": link.resets_by_tool},
            "identity": link.identity, "identity_warning": link.identity_warning,
            **rep,
        }
        return _j(rep)

    return await _run(work)


# ---------------------------------------------------------------------- BLE tools

@mcp.tool()
async def ble_scan(timeout_s: float = 8) -> str:
    """Scan for Webasto BLE devices (name prefix `Webasto-` or the profile's service UUID). Returns address,
    name and RSSI. A device stops advertising while a phone/PWA is connected to it."""
    t = max(1.0, min(float(timeout_s), 30.0))
    return _j(await B.guarded(ble_tool.scan(t), t + 20))


@mcp.tool()
async def ble_auth(name_or_address: str, wrong_passphrase: bool = False, passphrase: str | None = None) -> str:
    """Run only the application-level handshake (HELLO, CHALLENGE, PROOF, OK; docs/ble-pwa.md) and
    report ok, connect and handshake time and the decoded info. There is no BLE pairing.
    `name_or_address`: receiver | sender, a BLE name (Webasto-RX-89CA), a unique part of it, or a MAC.
    Passphrase: parameter, else env WEBASTO_BLE_PASSPHRASE (never logged). wrong_passphrase=True uses a
    random wrong key, expects the server MAC check to fail, sends the unchecked proof and reports whether
    the device answers FAIL and drops the link."""
    return _j(await B.guarded(ble_tool.auth(name_or_address, passphrase, wrong_passphrase), 60))


@mcp.tool()
async def ble_read(name_or_address: str, passphrase: str | None = None) -> str:
    """Connect, authenticate, and decode the sealed info (role, transport, fw) and the first sealed status
    notification (phase, flags, error code + name, temperatures with "--" for unknown, voltage, odometer,
    climate session, LoRa rssi/snr/link age, last command id + result name), then disconnect."""
    return _j(await B.guarded(ble_tool.read(name_or_address, passphrase), 60))


@mcp.tool()
async def ble_command(name_or_address: str, op: str, target_c: int | None = None,
                      duration_min: int | None = None, timeout_s: float = 25,
                      dbm: int | None = None, max_age_min: int = 0, passphrase: str | None = None,
                      text: str | None = None) -> str:
    """Send a sealed GATT command to an authenticated board and follow it. `op`: heat | stop | climate_set |
    climate_off | query | tx_power | history_get | update | console, or 1..7, 51, 55. climate_set needs `target_c` and
    `duration_min`;
    tx_power needs `dbm` (2..20, standard 10, or 0 = Auto; above 10 dBm is over the legal limit, antenna
    tests only) and only changes the LoRa power of THAT board, nothing goes over the air. history_get
    (receiver only, `max_age_min` 0 = everything) also collects the history chunks and returns a summary
    (header: total records, tier sizes, ages and periods; record count; end marker; complete). Returns the
    stage sequence (queued -> sent -> acked -> done/failed with CmdResult names), the status notifications
    seen meanwhile and the last decoded status. heat/stop/climate_* really switch the heater. update makes the
    board join its stored WLAN and install the newest GitHub release (restarts on success; follow its serial
    log for the [fwu] lines); give it timeout_s up to 300. console (receiver only) runs the serial console command
    in `text` over BLE, so the board needs no USB cable: status | can | can wake | update | txpower <min|std|power|auto|2..20>
    (not sleep: a connected phone keeps the receiver awake). The returned `output` holds the log lines that came back;
    `can wake` sends a frame on the vehicle bus, `update` and `txpower` act as on the serial console."""
    t = max(2.0, min(float(timeout_s), 300.0))
    return _j(await B.guarded(ble_tool.command(name_or_address, op, target_c, duration_min, t, dbm, max_age_min,
                                               passphrase, text), t + 60))


@mcp.tool()
async def ble_log(name_or_address: str, seconds: float = 10, grep: str | None = None, text: str | None = None,
                  passphrase: str | None = None) -> str:
    """Receiver only (firmware 2.15+): read the device's log over BLE, the same lines as the serial log with the tags
    [can] [climate] [ctrl] [power] [heater] [status] [ble] [lora] [diag] [trip] [hist]. No USB cable needed. Subscribes
    for `seconds` (max 300), optional regex `grep` on each line. `text` runs one console command right after
    subscribing (status | can | can wake | update | txpower <v>). While subscribed the receiver stays awake, so a run
    cannot show Sleep behaviour. Lines go missing under load; `[log] dropped N` marks it."""
    s = max(1.0, min(float(seconds), 300.0))
    return _j(await B.guarded(ble_tool.log(name_or_address, s, grep, text, passphrase), s + 60))


@mcp.tool()
async def ble_watch(name_or_address: str, seconds: float = 10, passphrase: str | None = None) -> str:
    """Authenticate, subscribe to the sealed status notifications for `seconds` (max 120) and return the
    decoded sequence (the first status after subscribing plus every change; consecutive duplicates removed)."""
    s = max(1.0, min(float(seconds), 120.0))
    return _j(await B.guarded(ble_tool.watch(name_or_address, s, passphrase), s + 60))


async def serve() -> None:
    logger.info("Webasto device debug MCP server starting")
    try:
        await mcp.run_stdio_async()
    finally:
        serial_mgr.detach_all()
