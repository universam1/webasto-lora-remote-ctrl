"""Time-limited test: keep the MFA+ audio menu visible by answering the box's fct 0x0F = 01.

Sends the text line once at the start, then 66C#4C4F00 every 500 ms and right after every box
frame 66C#3C4F01, for at most DURATION_S. Stays in normal mode for the run and returns to
listen-only in a finally block. Aborts early if bus_errors rise or frames stop arriving.
Must be the first program to open the port after a sniffer RST.
Usage: venv/bin/python scratch/bap_audio_hold.py [--duration-s 30] [--dry-run]
"""
import argparse, sys, time
from webasto_can_capture import gvret
from webasto_can_capture.server import CanSniffer
from webasto_can_capture.analysis import Frame

ap = argparse.ArgumentParser()
ap.add_argument("--duration-s", type=float, default=30)
ap.add_argument("--dry-run", action="store_true")
ap.add_argument("--counter", action="store_true", help="renew the text line every second with an elapsed-time counter")
ap.add_argument("--ruler", action="store_true", help="show a 20-char ruler line 1234567890ABCDEFGHIJ, renewed every second")
ap.add_argument("--temps", action="store_true", help="renew the text line every second with coolant (0x35B d3) and outside (0x527 d5) temperature")
a = ap.parse_args()
assert 1 <= a.duration_s <= 30, "duration capped at 30 s"

ID = 0x66C
OPSTATE_ON = bytes.fromhex("4C4F00")
BOX_OFF = bytes.fromhex("3C4F01")
TEXT = [bytes.fromhex(h) for h in ("80184C5509484549", "C05A554E47002020", "C120202020202020", "C220202020200000")]
PERIOD_S = 0.5


def temps_text(ring) -> str:
    """Latest 0x35B d3 (0.75*x-48 degC) and 0x527 d5 (x/2-50 degC), as in lib/webasto_core/can_frames.cpp."""
    cool = outs = None
    for e in reversed(ring):
        d = bytes(e.frame.data)
        if cool is None and e.frame.can_id == 0x35B and len(d) >= 4:
            cool = 0.75 * d[3] - 48
        if outs is None and e.frame.can_id == 0x527 and len(d) >= 6:
            outs = d[5] / 2 - 50
        if cool is not None and outs is not None:
            break
    c = f"{cool:.0f}C" if cool is not None else "--"
    o = f"{outs:.1f}C" if outs is not None else "--"
    # MFA+ shows 9 characters per line and wraps; character 10 was not visible in the ruler test,
    # so position 10 is a space and line 2 starts at character 11.
    l1 = f"Kuehl {c}"[:9]
    l2 = f"Auss {o}"[:10]
    return f"{l1:<9} {l2}"


def text_frames(text: str) -> list[bytes]:
    """Type 09 line in the box's layout: 4C 55, 09, text, 00, spaces to 25 bytes, 00 00; 4 frames."""
    t = text.encode("ascii")
    assert 1 <= len(t) <= 20
    body = bytes([0x09]) + t + b"\x00"
    body = body + b" " * (23 - len(body)) + b"\x00\x00"
    payload = bytes([0x4C, 0x55]) + body
    assert len(payload) == 27
    out = [bytes([0x80, 0x18]) + payload[:6]]
    for i in range(3):
        out.append(bytes([0xC0 | i]) + payload[6 + 7 * i:13 + 7 * i])
    return out


assert text_frames("HEIZUNG") == TEXT, "text layout differs from the tested HEIZUNG frames"
MAX_FRAMES = 200

if a.counter:
    print("counter line, first two:", [" ".join(f.hex().upper() for f in text_frames(f"HEIZUNG  0:{n:02d}")) for n in (0, 1)])
print("text:", " ".join(f.hex().upper() for f in TEXT), "| hold:", OPSTATE_ON.hex().upper(),
      f"every {PERIOD_S}s and after each box {BOX_OFF.hex().upper()}, {a.duration_s}s")
if a.dry_run:
    sys.exit(0)

s = CanSniffer()
sent = 0


def tx(f: bytes) -> None:
    global sent
    if sent >= MAX_FRAMES:
        raise RuntimeError("frame cap reached")
    s._write(gvret.encode_tx_frame(ID, f))
    sent += 1
    ts, _ = s.device_now_us()
    with s._lock:
        if s.capture:
            s._write_capture_frame(Frame(ts, ID, False, "Tx", 0, f))
            s.capture.tx += 1


print(s.connect("/dev/ttyCANSNIFF", 100000))
try:
    t_end = time.time() + 5
    while time.time() < t_end and s.total_rx < 200:
        time.sleep(0.1)
    if s.total_rx < 200 or s.state.status is None:
        raise SystemExit(f"device not streaming (rx={s.total_rx}); nothing sent")
    print(s.start_capture(f"bap_audio_hold_{int(time.time())}"))
    time.sleep(2)
    print(s.enable_tx(True))
    if not s.tx_session_enabled:
        raise SystemExit("TX not armed; nothing sent")
    err0 = s.state.status.bus_errors
    print(s.mark_event("hold_start"))
    s._set_device_tx(True)
    reason = "duration reached"
    try:
        tx(OPSTATE_ON)
        for f in TEXT:
            time.sleep(0.02)
            tx(f)
        t0 = time.time(); next_t = t0 + PERIOD_S; next_txt = t0 + 1.0; n = 0
        last_seen = t0; rx_mark = s.total_rx; rx_check = t0
        while time.time() - t0 < a.duration_s:
            now = time.time()
            with s._lock:
                recent = list(s.ring)[-60:]
            hit = [e for e in recent if e.host_time > last_seen and e.frame.can_id == ID and bytes(e.frame.data) == BOX_OFF]
            if hit:
                last_seen = max(e.host_time for e in hit)
                time.sleep(0.005)
                tx(OPSTATE_ON)
                next_t = time.time() + PERIOD_S
            elif now >= next_t:
                tx(OPSTATE_ON)
                next_t = now + PERIOD_S
            if (a.counter or a.temps or a.ruler) and time.time() >= next_txt:
                n += 1
                if a.ruler:
                    line = "1234567890ABCDEFGHIJ" if n % 2 else "1234567890abcdefghij"
                elif a.temps:
                    with s._lock:
                        ring = list(s.ring)[-3000:]
                    line = temps_text(ring)
                    if n == 1 or n % 10 == 0:
                        print("line:", line)
                else:
                    line = f"HEIZUNG  {n // 60}:{n % 60:02d}"
                for f in text_frames(line):
                    tx(f)
                    time.sleep(0.01)
                next_txt += 1.0
            st = s.state.status
            if st is not None and st.bus_errors > err0:
                reason = f"bus_errors rose {err0} -> {st.bus_errors}"
                break
            if now - rx_check >= 2:
                if s.total_rx == rx_mark:
                    reason = "no frames received for 2 s"
                    break
                rx_mark, rx_check = s.total_rx, now
            time.sleep(0.003)
    finally:
        s._set_device_tx(False)
    print(s.mark_event("hold_end"))
    print(f"stopped: {reason}; frames sent: {sent}")
    time.sleep(10)
    print(s.stats(5))
finally:
    try:
        s.enable_tx(False)
    except Exception as e:
        print("enable_tx(False) failed:", e)
    if s.capture:
        print(s.stop_capture())
    print(s.disconnect())
