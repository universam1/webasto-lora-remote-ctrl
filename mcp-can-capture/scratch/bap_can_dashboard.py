"""Time-limited test: show decoded Komfort-CAN values in the MFA+ audio page, one per second.

Reuses the audio page: keeps function 0x0F = 00 so the audio menu stays available, and writes a
type 09 text line once per second that cycles through the decoded signals. The cluster still drops
the open page at each box 3C4F01 (about every 10 s); open it again to keep reading.

Decoders match lib/webasto_core/can_frames.cpp (scales confirmed in docs/can/komfort.md).
Values nobody can read off the bus show "--". Line is two MFA+ rows of 9 and 10 chars.

Must be the first program to open the port after a sniffer RST. Device returns to listen-only.
Usage: venv/bin/python scratch/bap_can_dashboard.py [--duration-s 30] [--dwell-s 1] [--dry-run]
"""
import argparse, sys, time
from webasto_can_capture import gvret
from webasto_can_capture.server import CanSniffer
from webasto_can_capture.analysis import Frame

ID = 0x66C
OPSTATE_ON = bytes.fromhex("4C4F00")
BOX_OFF = bytes.fromhex("3C4F01")
PERIOD_S = 0.5
MAX_FRAMES = 1000


def text_frames(text: str) -> list[bytes]:
    """Type 09 line in the box layout: 4C 55, 09, text, 00, spaces to 25 bytes, 00 00; 4 frames."""
    t = text.encode("ascii")[:20]
    body = bytes([0x09]) + t + b"\x00"
    body = body + b" " * (23 - len(body)) + b"\x00\x00"
    payload = bytes([0x4C, 0x55]) + body
    assert len(payload) == 27
    out = [bytes([0x80, 0x18]) + payload[:6]]
    for i in range(3):
        out.append(bytes([0xC0 | i]) + payload[6 + 7 * i:13 + 7 * i])
    return out


def two_rows(row1: str, row2: str) -> str:
    return f"{row1[:9]:<9} {row2[:10]}"


def latest(ring):
    """Newest payload per CAN ID of interest, as bytes."""
    want = {0x3E5, 0x571, 0x575, 0x35B, 0x527, 0x359, 0x621, 0x65D, 0x470, 0x5E1}
    got = {}
    for e in reversed(ring):
        i = e.frame.can_id
        if i in want and i not in got:
            got[i] = bytes(e.frame.data)
            if len(got) == len(want):
                break
    return got


def panels(ring):
    """Build the list of (label-line) screens from decoded signals; skip any that cannot be read."""
    g = latest(ring)
    out = []

    def d(i, n):
        v = g.get(i)
        return v if v and len(v) >= n else None

    v = d(0x575, 1)
    if v is not None:
        on = bool(v[0] & 0x02); run = on and (v[0] & 0x80) == 0
        out.append(two_rows("Zuendung", "an" if on else "aus") if not run else two_rows("Motor", "laeuft"))
    v = d(0x571, 1)
    if v is not None:
        out.append(two_rows("Bordnetz", f"{v[0] * 0.05 + 5:.1f}V"))
    v = d(0x35B, 4)
    if v is not None:
        out.append(two_rows("Kuehlmit", f"{0.75 * v[3] - 48:.0f}C"))
    v = d(0x527, 6)
    if v is not None:
        out.append(two_rows("Aussen", f"{v[5] / 2 - 50:.1f}C"))
    v = d(0x35B, 3)
    if v is not None:
        out.append(two_rows("Drehzahl", f"{(v[1] | (v[2] << 8)) // 4}"))
    v = d(0x359, 3)
    if v is not None and v[2] != 0xFF:
        out.append(two_rows("Tempo", f"{(v[1] | (v[2] << 8)) / 200:.0f}km/h"))
    v = d(0x621, 4)
    if v is not None:
        out.append(two_rows("Tank", f"{v[3] & 0x7F}L"))
    v = d(0x65D, 4)
    if v is not None:
        km = ((v[3] & 0x0F) << 16) | (v[2] << 8) | v[1]
        out.append(two_rows("KM-Stand", f"{km}"))
    v = d(0x470, 3)
    if v is not None:
        out.append(two_rows("Fahrertu", "offen" if v[1] & 0x01 else "zu"))
        out.append(two_rows("Licht", "an" if v[2] else "aus"))
        out.append(two_rows("Rueckw.", "ein" if v[0] & 0x20 else "aus"))
    v = d(0x5E1, 1)
    if v is not None:
        out.append(two_rows("Geblaese", "an" if (v[0] & 0x80) == 0 else "aus"))
    v = d(0x3E5, 8)
    if v is not None:
        if v[7] & 0x01:
            st = "Lueften"
        elif v[1] & 0x02 or v[1] & 0x04 or v[4] != 0:
            st = "Heizen"
        elif v[1] & 0x08:
            st = "Nachlauf"
        else:
            st = "aus"
        out.append(two_rows("Heizung", st))
    return out or [two_rows("CAN", "--")]


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--duration-s", type=float, default=30)
    ap.add_argument("--dwell-s", type=float, default=1.0)
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    assert 1 <= a.duration_s <= 120

    if a.dry_run:
        from webasto_can_capture.analysis import Frame as F

        class E:
            def __init__(self, i, d):
                self.frame = F(0, i, False, "Rx", 0, bytes.fromhex(d)); self.host_time = 0

        ring = [E(0x575, "87000000"), E(0x571, "A00F0804"), E(0x35B, "00000052"),
                E(0x527, "000000000 06D00".replace(" ", "")), E(0x359, "00401F00"),
                E(0x621, "00000021"), E(0x65D, "00345612"), E(0x470, "C0010100"),
                E(0x5E1, "00000000000000"), E(0x3E5, "0009000000520001")]
        for p in panels(ring):
            print(repr(p), len(p))
        return

    s = CanSniffer()
    sent = 0

    def tx(f: bytes) -> None:
        nonlocal sent
        if sent >= MAX_FRAMES:
            raise RuntimeError("frame cap reached")
        s._write(gvret.encode_tx_frame(ID, f)); sent += 1
        ts, _ = s.device_now_us()
        with s._lock:
            if s.capture:
                s._write_capture_frame(Frame(ts, ID, False, "Tx", 0, f)); s.capture.tx += 1

    print(s.connect("/dev/ttyCANSNIFF", 100000))
    try:
        t_end = time.time() + 5
        while time.time() < t_end and s.total_rx < 200:
            time.sleep(0.1)
        if s.total_rx < 200 or s.state.status is None:
            raise SystemExit(f"device not streaming (rx={s.total_rx}); nothing sent")
        print(s.start_capture(f"bap_can_dashboard_{int(time.time())}"))
        time.sleep(2)
        print(s.enable_tx(True))
        if not s.tx_session_enabled:
            raise SystemExit("TX not armed; nothing sent")
        err0 = s.state.status.bus_errors
        print(s.mark_event("dash_start"))
        s._set_device_tx(True)
        reason = "duration reached"
        try:
            with s._lock:
                ring = list(s.ring)[-4000:]
            scr = panels(ring); idx = 0
            tx(OPSTATE_ON)
            for f in text_frames(scr[0]):
                time.sleep(0.02); tx(f)
            print("screen:", scr[0])
            t0 = time.time(); next_hold = t0 + PERIOD_S; next_scr = t0 + a.dwell_s
            last_box = t0; rx_mark = s.total_rx; rx_check = t0
            while time.time() - t0 < a.duration_s:
                now = time.time()
                with s._lock:
                    recent = list(s.ring)[-60:]
                hit = [e for e in recent if e.host_time > last_box and e.frame.can_id == ID and bytes(e.frame.data) == BOX_OFF]
                if hit:
                    last_box = max(e.host_time for e in hit)
                    time.sleep(0.005); tx(OPSTATE_ON); next_hold = time.time() + PERIOD_S
                elif now >= next_hold:
                    tx(OPSTATE_ON); next_hold = now + PERIOD_S
                if now >= next_scr:
                    with s._lock:
                        ring = list(s.ring)[-4000:]
                    scr = panels(ring); idx = (idx + 1) % len(scr)
                    line = scr[idx]
                    for f in text_frames(line):
                        tx(f); time.sleep(0.01)
                    print("screen:", line)
                    next_scr = now + a.dwell_s
                st = s.state.status
                if st is not None and st.bus_errors > err0:
                    reason = f"bus_errors rose {err0} -> {st.bus_errors}"; break
                if now - rx_check >= 2:
                    if s.total_rx == rx_mark:
                        reason = "no frames for 2 s"; break
                    rx_mark, rx_check = s.total_rx, now
                time.sleep(0.003)
        finally:
            s._set_device_tx(False)
        print(s.mark_event("dash_end"))
        print(f"stopped: {reason}; frames sent: {sent}")
        time.sleep(5)
        print(s.stats(5))
    finally:
        try:
            s.enable_tx(False)
        except Exception as e:
            print("enable_tx(False) failed:", e)
        if s.capture:
            print(s.stop_capture())
        print(s.disconnect())


if __name__ == "__main__":
    main()
