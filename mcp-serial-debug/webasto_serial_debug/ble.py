"""BLE side: scan, auth test, read, command, watch for the Webasto GATT profile v2.

There is no BLE pairing. Every connection runs the application-level handshake on the Auth
characteristic (docs/ble.md, ble_auth.py); Info, Status, Result and History arrive as
sealed notifications and commands are written sealed. All functions run on the server's single
asyncio loop; BleTool serializes them with a lock and puts a hard timeout on every step.
"""

from __future__ import annotations

import asyncio
import hashlib
import itertools
import logging
import os
import re
import struct
import time
from typing import Any, Awaitable, Callable, Iterable

from . import ble_auth as A
from . import profile as P

logger = logging.getLogger("webasto-serial-debug")

NAME_PREFIX = "Webasto-"
CONSOLE_SETTLE_S = 1.5  # wait after the console result for the output lines
MAC_RE = re.compile(r"^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

# Board aliases from serial_link.ALIASES (kept here to avoid importing serial for BLE-only use).
BLE_ALIASES = {
    "receiver": ("Webasto-RX-89CA", "30:AE:A4:37:89:CA"),
    "rx": ("Webasto-RX-89CA", "30:AE:A4:37:89:CA"),
    "sender": ("Webasto-TX-89F2", "30:AE:A4:37:89:F2"),
    "tx": ("Webasto-TX-89F2", "30:AE:A4:37:89:F2"),
}


class BleError(RuntimeError):
    pass


# ---------------------------------------------------------------------- pure helpers

def is_webasto(name: str | None, service_uuids: Iterable[str] | None = None) -> bool:
    if name and name.startswith(NAME_PREFIX):
        return True
    return any(u.lower() == P.SERVICE_UUID for u in (service_uuids or ()))


def match_device(candidates: Iterable[tuple[str, str | None]], query: str) -> str | None:
    """Pick the address for `query` among (address, name) pairs.

    Accepts a MAC (case-insensitive), an exact name, a board alias (receiver/sender), or a
    unique case-insensitive substring of a name (e.g. "RX" or "89F2")."""
    q = query.strip()
    cands = [(a.upper(), n) for a, n in candidates]
    if MAC_RE.match(q):
        return q.upper()
    alias = BLE_ALIASES.get(q.lower())
    if alias:
        for a, n in cands:
            if n == alias[0] or a == alias[1]:
                return a
        q = alias[0]
    for a, n in cands:
        if n == q:
            return a
    sub = [a for a, n in cands if n and q.lower() in n.lower()]
    sub = list(dict.fromkeys(sub))
    if len(sub) == 1:
        return sub[0]
    if len(sub) > 1:
        raise BleError(f"{query!r} is ambiguous: {', '.join(sub)}")
    return None


async def collect_results(queue: "asyncio.Queue[bytes]", cmd_id: int, timeout_s: float,
                          clock: Callable[[], float] = time.monotonic) -> dict[str, Any]:
    """Read result notifications from `queue` until a final stage for `cmd_id` or timeout.
    Notifications for other command ids are kept under `other`."""
    start = clock()
    deadline = start + timeout_s
    stages, other = [], []
    final = None
    while True:
        left = deadline - clock()
        if left <= 0:
            break
        try:
            raw = await asyncio.wait_for(queue.get(), left)
        except asyncio.TimeoutError:
            break
        try:
            r = P.decode_result(raw)
        except ValueError as e:
            other.append({"error": str(e)})
            continue
        r["t_s"] = round(clock() - start, 2)
        if r["cmd_id"] != cmd_id:
            other.append(r)
            continue
        stages.append(r)
        if r["final"]:
            final = r
            break
    return {
        "cmd_id": cmd_id,
        "stages": stages,
        "sequence": " -> ".join(f"{s['stage']}({s['result']})" for s in stages) or "(none)",
        "final": final,
        "timed_out": final is None,
        "other_results": other,
    }


def dedup_consecutive(items: list[tuple[float, bytes]]) -> list[tuple[float, bytes]]:
    out, last = [], None
    for t, b in items:
        if b != last:
            out.append((t, b))
            last = b
    return out


def log_text(chunks: list[tuple[float, bytes]]) -> list[str]:
    """Whole lines from the log notifications (a long line arrives split over several chunks)."""
    return "".join(b.decode("utf-8", "replace") for _t, b in chunks).splitlines()


def decode_status_safe(b: bytes) -> dict[str, Any]:
    try:
        return P.decode_status(b)
    except ValueError as e:
        return {"error": str(e)}


def summarize_history(chunks: list[bytes]) -> dict[str, Any]:
    """Check and summarize the opened history chunks (layout lib/webasto_core/history_ble.h,
    reader android/protocol/src/main/kotlin/webasto/protocol/History.kt): header, data records (8 bytes each), end marker."""
    out: dict[str, Any] = {"chunks": len(chunks), "header": None, "records": 0, "valid_records": 0,
                           "end": None, "complete": False, "errors": []}
    seq = 0
    data_chunks = 0
    for c in chunks:
        if len(c) < 2:
            out["errors"].append(f"chunk too short: {c.hex()}")
            continue
        kind, sq = c[0], c[1]
        if sq != seq & 0xFF:
            out["errors"].append(f"sequence gap: got {sq}, expected {seq & 0xFF}")
        seq = sq + 1
        if kind == 0 and len(c) >= 19:
            total, n2, age1, age2 = struct.unpack_from("<HHII", c, 4)
            out["header"] = {"version": c[2], "cmd_id": c[3], "total_records": total, "tier2_records": n2,
                             "tier1_records": total - n2, "age_tier1_s": age1 // 1000, "age_tier2_s": age2 // 1000,
                             "period_tier1_s": c[16], "period_tier2_s": c[17], "record_len": c[18]}
        elif kind == 1:
            data_chunks += 1
            recs = c[2:]
            if len(recs) % 8:
                out["errors"].append(f"data chunk {sq}: {len(recs)} bytes is not a multiple of 8")
            for o in range(0, len(recs) - len(recs) % 8, 8):
                out["records"] += 1
                out["valid_records"] += bool(recs[o] & 0x08)
        elif kind == 2 and len(c) >= 7:
            n_chunks, n_recs = struct.unpack_from("<HH", c, 2)
            out["end"] = {"chunks": n_chunks, "records": n_recs, "status": "ok" if c[6] == 0 else f"aborted({c[6]})"}
        else:
            out["errors"].append(f"unknown chunk kind {kind} ({len(c)} bytes)")
    h, e = out["header"], out["end"]
    out["complete"] = bool(h and e and e["status"] == "ok" and e["records"] == out["records"] == h["total_records"]
                           and e["chunks"] == data_chunks + 1 and not out["errors"])
    return out


# ---------------------------------------------------------------------- authenticated link

class Link:
    """One connected and authenticated GATT link. Every notification is opened with the session
    (one rx counter for all characteristics, in arrival order) and routed to a queue; frames that
    do not open (forged, replayed, wrong characteristic) are counted in `rejected`."""

    def __init__(self, client, session: A.Session):
        self.client = client
        self.sess = session
        self.info: dict[str, Any] | None = None
        self.results: asyncio.Queue[bytes] = asyncio.Queue()
        self.history: list[bytes] = []
        self.log_chunks: list[tuple[float, bytes]] = []
        self.statuses: list[tuple[float, bytes]] = []
        self.rejected = 0
        self.t0 = time.monotonic()
        self.auth_ms: float | None = None

    def _sealed(self, chr_: int, sink: Callable[[bytes], None]) -> Callable[[Any, bytearray], None]:
        def cb(_c, data: bytearray) -> None:
            pt = self.sess.open(chr_, bytes(data))
            if pt is None:
                self.rejected += 1
            else:
                sink(pt)
        return cb

    async def subscribe(self, history: bool = False, log: bool = False) -> None:
        c = self.client
        await asyncio.wait_for(c.start_notify(P.RESULT_UUID, self._sealed(A.CHR_RESULT, self.results.put_nowait)), 10)
        if history:
            await asyncio.wait_for(c.start_notify(P.HISTORY_UUID, self._sealed(A.CHR_HISTORY, self.history.append)), 10)
        if log:
            await asyncio.wait_for(c.start_notify(P.LOG_UUID, self._sealed(
                A.CHR_LOG, lambda b: self.log_chunks.append((time.monotonic() - self.t0, b)))), 10)
        # Status last: the device then notifies the current status once.
        await asyncio.wait_for(c.start_notify(P.STATUS_UUID, self._sealed(
            A.CHR_STATUS, lambda b: self.statuses.append((time.monotonic() - self.t0, b)))), 10)

    async def write_command(self, payload: bytes) -> None:
        await asyncio.wait_for(self.client.write_gatt_char(P.COMMAND_UUID, self.sess.seal(A.CHR_COMMAND, payload),
                                                           response=True), 10)

    async def first_status(self, timeout_s: float = 6.0) -> bytes:
        end = time.monotonic() + timeout_s
        while not self.statuses:
            if time.monotonic() > end:
                raise BleError(f"no status notification within {timeout_s:.0f} s after subscribing")
            await asyncio.sleep(0.05)
        return self.statuses[0][1]


async def handshake(client, k: bytes, timeout_s: float = 5.0, *, wrong_probe: bool = False) -> dict[str, Any]:
    """Run HELLO / CHALLENGE / PROOF / OK on the Auth characteristic. Returns {ok, session, info,
    ms, ...}. The server MAC is checked before the proof is sent; with a mismatch the proof is not
    sent (wrong passphrase or fake device), unless `wrong_probe` asks to send the unchecked proof to
    see the device answer FAIL and drop the link (wrong-passphrase test only)."""
    sess = A.Session(k)
    inbox: asyncio.Queue[bytes] = asyncio.Queue()
    t0 = time.monotonic()
    await asyncio.wait_for(client.start_notify(P.AUTH_UUID, lambda _c, d: inbox.put_nowait(bytes(d))), 10)

    async def nxt(what: str) -> bytes:
        try:
            return await asyncio.wait_for(inbox.get(), timeout_s)
        except asyncio.TimeoutError:
            raise BleError(f"auth: no {what} within {timeout_s:.0f} s") from None

    await asyncio.wait_for(client.write_gatt_char(P.AUTH_UUID, sess.hello(), response=True), 10)
    ch = await nxt("CHALLENGE")
    proof = sess.proof(ch)
    if proof is None:
        res: dict[str, Any] = {"ok": False, "stage": "challenge",
                               "reason": "server MAC does not match: wrong passphrase or not a genuine device; "
                                         "no proof sent"}
        if not wrong_probe or len(ch) != A.CHALLENGE_LEN:
            return res
        await asyncio.wait_for(client.write_gatt_char(P.AUTH_UUID, sess.proof_unchecked(ch), response=True), 10)
        try:
            ans = await nxt("FAIL")
            res["device_answer"] = "FAIL" if ans[:1] == bytes([A.FAIL]) else ans[:1].hex()
        except BleError as e:
            res["device_answer"] = str(e)
        end = time.monotonic() + 3
        while client.is_connected and time.monotonic() < end:
            await asyncio.sleep(0.05)
        res["device_dropped_link"] = not client.is_connected
        res["drop_after_ms"] = round((time.monotonic() - t0) * 1000)
        return res
    await asyncio.wait_for(client.write_gatt_char(P.AUTH_UUID, proof, response=True), 10)
    ok = await nxt("OK")
    ms = round((time.monotonic() - t0) * 1000)
    if ok[:1] != bytes([A.OK]):
        return {"ok": False, "stage": "proof", "reason": f"device answered {ok[:1].hex()} (FAIL) to the proof", "ms": ms}
    info_pt = sess.open(A.CHR_INFO, ok[1:])
    if info_pt is None:
        return {"ok": False, "stage": "ok", "reason": "sealed info in OK did not open", "ms": ms}
    return {"ok": True, "session": sess, "info": P.decode_info(info_pt), "ms": ms}


# ---------------------------------------------------------------------- tool implementation

class BleTool:
    def __init__(self, passphrase_resolver: Callable[[str | None], tuple[str, str]] = A.resolve_passphrase):
        self.lock = asyncio.Lock()
        self._resolve_pp = passphrase_resolver
        self._keys: dict[str, bytes] = {}  # source + SHA-256 of the passphrase -> K (PBKDF2 once per process)
        self._cmd_ids = itertools.cycle(range(1, 256))
        self._seen: dict[str, tuple[str | None, Any]] = {}  # address -> (name, BLEDevice)

    def _key(self, passphrase: str | None) -> tuple[bytes, str]:
        pp, source = self._resolve_pp(passphrase)
        tag = source + ":" + hashlib.sha256(pp.encode()).hexdigest()
        k = self._keys.get(tag)
        if k is None:
            k = self._keys[tag] = A.derive_key(pp)
        return k, source

    async def _scan(self, timeout_s: float) -> dict[str, tuple[Any, Any]]:
        from bleak import BleakScanner

        found = await asyncio.wait_for(BleakScanner.discover(timeout=timeout_s, return_adv=True), timeout_s + 10)
        for addr, (dev, adv) in found.items():
            self._seen[addr.upper()] = (adv.local_name or dev.name, dev)
        return found

    async def _resolve(self, query: str, scan_s: float = 8.0) -> tuple[Any, str, str | None]:
        """(BLEDevice, address, name). Scans if the device was not seen recently."""
        from bleak import BleakScanner

        cands = [(a, n) for a, (n, _) in self._seen.items()]
        addr = match_device(cands, query)
        if addr is None:
            await self._scan(scan_s)
            cands = [(a, n) for a, (n, _) in self._seen.items()]
            addr = match_device(cands, query)
        if addr is None:
            raise BleError(f"no BLE device matching {query!r} found (scanned {scan_s:.0f} s); is it powered and "
                           "advertising? Another central (phone/app) connected to it stops its advertising.")
        name = self._seen.get(addr, (None, None))[0]
        dev = await asyncio.wait_for(BleakScanner.find_device_by_address(addr, timeout=scan_s), scan_s + 5)
        if dev is None:
            raise BleError(f"{addr} ({name}) not advertising right now (scanned {scan_s:.0f} s)")
        return dev, addr, name

    async def _connect(self, dev, timeout_s: float = 20.0):
        from bleak import BleakClient

        client = BleakClient(dev, timeout=timeout_s)
        await asyncio.wait_for(client.connect(), timeout_s + 5)
        return client

    @staticmethod
    async def _disconnect(client) -> None:
        if client is None:
            return
        try:
            await asyncio.wait_for(client.disconnect(), 8)
        except Exception as e:
            logger.info("disconnect failed: %s", e)

    async def _open_link(self, query: str, passphrase: str | None, history: bool = False, log: bool = False):
        """Resolve, connect, authenticate, subscribe. Returns (link, address, name); the caller
        disconnects link.client (also on error: the client is attached to the raised BleError)."""
        k, _source = self._key(passphrase)
        dev, addr, name = await self._resolve(query)
        client = await self._connect(dev)
        try:
            hs = await handshake(client, k)
            if not hs["ok"]:
                raise BleError(f"authentication failed at {hs['stage']}: {hs['reason']}")
            link = Link(client, hs["session"])
            link.info, link.auth_ms = hs["info"], hs["ms"]
            receiver = link.info.get("role") == "receiver"
            if log and not receiver:
                raise BleError("log and console exist on the receiver only")
            await link.subscribe(history=history and receiver, log=log)
            return link, addr, name
        except BaseException:
            await self._disconnect(client)
            raise

    # -- tools
    async def scan(self, timeout_s: float) -> dict[str, Any]:
        async with self.lock:
            found = await self._scan(timeout_s)
            out = []
            for addr, (dev, adv) in found.items():
                name = adv.local_name or dev.name
                if is_webasto(name, adv.service_uuids):
                    out.append({"address": addr.upper(), "name": name, "rssi": adv.rssi})
            out.sort(key=lambda d: -(d["rssi"] or -999))
            return {"advertising": out}

    async def auth(self, query: str, passphrase: str | None, wrong_passphrase: bool = False) -> dict[str, Any]:
        """Handshake only. wrong_passphrase: use a random wrong key, expect the server MAC check to
        fail, then send the unchecked proof and report whether the device answers FAIL and drops."""
        async with self.lock:
            if wrong_passphrase:
                k, source = A.derive_key("wrong-" + os.urandom(8).hex()), "random wrong passphrase"
            else:
                k, source = self._key(passphrase)
            dev, addr, name = await self._resolve(query)
            client = None
            try:
                t0 = time.monotonic()
                client = await self._connect(dev)
                connect_ms = round((time.monotonic() - t0) * 1000)
                hs = await handshake(client, k, wrong_probe=wrong_passphrase)
                hs.pop("session", None)
                return {"address": addr, "name": name, "passphrase_source": source, "connect_ms": connect_ms,
                        "handshake_ms": hs.pop("ms", None), **hs}
            finally:
                await self._disconnect(client)

    async def read(self, query: str, passphrase: str | None = None) -> dict[str, Any]:
        async with self.lock:
            link, addr, name = await self._open_link(query, passphrase)
            try:
                raw = await link.first_status()
                return {"address": addr, "name": name, "handshake_ms": link.auth_ms, "info": link.info,
                        "status_len": len(raw), "status": decode_status_safe(raw)}
            finally:
                await self._disconnect(link.client)

    async def command(self, query: str, op: str | int, target_c: int | None, duration_min: int | None,
                      timeout_s: float, dbm: int | None = None, max_age_min: int = 0,
                      passphrase: str | None = None, text: str | None = None) -> dict[str, Any]:
        async with self.lock:
            cmd_id = next(self._cmd_ids)
            payload = P.encode_command(op, cmd_id, target_c, duration_min, dbm, max_age_min=max_age_min, text=text)
            is_hist = payload[0] == P.OP["history_get"]
            is_console = payload[0] == P.OP["console"]
            link, addr, name = await self._open_link(query, passphrase, history=is_hist, log=is_console)
            try:
                await link.first_status()
                await link.write_command(payload)
                seq = await collect_results(link.results, cmd_id, timeout_s)
                if is_hist:
                    await asyncio.sleep(0.5)  # trailing chunks
                if is_console:
                    await asyncio.sleep(CONSOLE_SETTLE_S)  # the output comes through the log stream
                await asyncio.sleep(0.3)
                res = {
                    "address": addr, "name": name, "handshake_ms": link.auth_ms, "op": P.OP_NAME[payload[0]],
                    "payload": payload.hex(" "), **seq,
                    "status_notifications": [
                        {"t_s": round(t, 2), "phase": s.get("phase"), "error": s.get("error", {}).get("name")
                         if isinstance(s.get("error"), dict) else s.get("error"),
                         "climate": s.get("climate", {}).get("status") if isinstance(s.get("climate"), dict) else None,
                         "last_cmd": s.get("last_cmd")}
                        for t, s in ((t, decode_status_safe(b)) for t, b in dedup_consecutive(link.statuses))
                    ],
                    "final_status": decode_status_safe(link.statuses[-1][1]) if link.statuses else None,
                    "rejected_frames": link.rejected,
                }
                if is_hist:
                    res["history"] = summarize_history(link.history)
                if is_console:
                    res["output"] = log_text(link.log_chunks)
                return res
            finally:
                await self._disconnect(link.client)

    async def log(self, query: str, seconds: float, grep: str | None = None, text: str | None = None,
                  passphrase: str | None = None) -> dict[str, Any]:
        """Subscribe to the receiver's log stream for `seconds`. `text` is an optional console command sent right
        after subscribing (status | can | can wake | update | txpower <v>). A subscription keeps the receiver awake."""
        rx = re.compile(grep) if grep else None
        async with self.lock:
            link, addr, name = await self._open_link(query, passphrase, log=True)
            try:
                res: dict[str, Any] = {"address": addr, "name": name, "seconds": seconds}
                if text:
                    cmd_id = next(self._cmd_ids)
                    await link.first_status()
                    await link.write_command(P.encode_command("console", cmd_id, text=text))
                    seq = await collect_results(link.results, cmd_id, 10)
                    res["command"] = {"text": text, "sequence": seq["sequence"], "timed_out": seq["timed_out"]}
                await asyncio.sleep(seconds)
                lines = log_text(link.log_chunks)
                if rx:
                    lines = [l for l in lines if rx.search(l)]
                res.update({"handshake_ms": link.auth_ms, "lines": len(lines), "log": lines,
                            "dropped_markers": sum(1 for l in lines if l.startswith("[log] dropped")),
                            "rejected_frames": link.rejected})
                return res
            finally:
                await self._disconnect(link.client)

    async def watch(self, query: str, seconds: float, passphrase: str | None = None) -> dict[str, Any]:
        async with self.lock:
            link, addr, name = await self._open_link(query, passphrase)
            try:
                await link.first_status()
                await asyncio.sleep(seconds)
                uniq = dedup_consecutive(link.statuses)
                return {"address": addr, "name": name, "seconds": seconds, "handshake_ms": link.auth_ms,
                        "notifications": len(link.statuses), "distinct": len(uniq), "rejected_frames": link.rejected,
                        "sequence": [{"t_s": round(t, 2), **decode_status_safe(b)} for t, b in uniq]}
            finally:
                await self._disconnect(link.client)


async def guarded(coro: Awaitable[dict[str, Any]], timeout_s: float) -> dict[str, Any]:
    """Outer hard timeout for a whole BLE tool call."""
    try:
        return await asyncio.wait_for(coro, timeout_s)
    except asyncio.TimeoutError:
        return {"ok": False, "error": f"BLE operation exceeded {timeout_s:.0f} s and was cancelled"}
    except (BleError, A.AuthError) as e:
        return {"ok": False, "error": str(e)}
    except ImportError as e:
        return {"ok": False, "error": f"bleak/cryptography not installed: {e}"}
    except Exception as e:
        logger.warning("BLE error: %s", e, exc_info=True)
        return {"ok": False, "error": f"{type(e).__name__}: {e}"}
