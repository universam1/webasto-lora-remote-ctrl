"""One-shot: send a short list of frames on one ID, once, then observe.

Usage: venv/bin/python scratch/can_inject.py ID HEX [HEX ...] [--gap-ms 20] [--observe-s 15] [--label L] [--dry-run]
Waits for the end of a segmented message from the box on that ID (frame starting C2) and sends right after it.
The device is in normal mode only during the burst and returns to listen-only, also on error.
Must be the first program to open the port after a sniffer RST.
"""
import sys, time, argparse
from webasto_can_capture import gvret
from webasto_can_capture.server import CanSniffer
from webasto_can_capture.analysis import Frame

ap = argparse.ArgumentParser()
ap.add_argument("id"); ap.add_argument("frames", nargs="+")
ap.add_argument("--gap-ms", type=int, default=20); ap.add_argument("--observe-s", type=float, default=15)
ap.add_argument("--label", default="inject"); ap.add_argument("--dry-run", action="store_true")
a = ap.parse_args()
cid = int(a.id, 16)
frs = [bytes.fromhex(h) for h in a.frames]
assert 1 <= len(frs) <= 8 and all(1 <= len(f) <= 8 for f in frs), "1..8 frames of 1..8 bytes"
for f in frs:
    print(f"{cid:03X}#{f.hex().upper()}")
if a.dry_run:
    sys.exit(0)

s = CanSniffer()
print(s.connect("/dev/ttyCANSNIFF", 100000))
try:
    t_end = time.time() + 5
    while time.time() < t_end and s.total_rx < 200:
        time.sleep(0.1)
    if s.total_rx < 200 or s.state.status is None:
        raise SystemExit(f"device not streaming (rx={s.total_rx}); nothing sent")
    print(s.start_capture(f"{a.label}_{int(time.time())}"))
    time.sleep(2)
    print(s.enable_tx(True))
    if not s.tx_session_enabled:
        raise SystemExit("TX not armed; nothing sent")
    print(s.mark_event(f"vor_{a.label}"))
    s._set_device_tx(True)
    try:
        deadline = time.time() + 3; trig = False
        while time.time() < deadline and not trig:
            with s._lock:
                recent = list(s.ring)[-50:]
            trig = any(e.frame.can_id == cid and e.frame.data[:1] == b"\xC2" and time.time() - e.host_time < 0.05 for e in recent)
            time.sleep(0.002)
        print("trigger:", trig)
        for f in frs:
            s._write(gvret.encode_tx_frame(cid, f))
            ts, _ = s.device_now_us()
            with s._lock:
                if s.capture:
                    s._write_capture_frame(Frame(ts, cid, False, "Tx", 0, f)); s.capture.tx += 1
            time.sleep(a.gap_ms / 1000)
        time.sleep(0.05)
    finally:
        s._set_device_tx(False)
    print(s.mark_event(f"nach_{a.label}"))
    time.sleep(a.observe_s)
    print(s.stats(5))
finally:
    try:
        s.enable_tx(False)
    except Exception as e:
        print("enable_tx(False) failed:", e)
    if s.capture:
        print(s.stop_capture())
    print(s.disconnect())
