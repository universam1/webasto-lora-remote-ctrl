"""Counts wake hits per beacon window from the EVT lines of a presence_test.py log.

Run: python3 poc/windows.py /tmp/scan-test.log [phone-minus-mac-offset-seconds]

A window is one beacon ON..OFF span. A hit is the first onDeviceAppeared / scanMatch whose Mac-time lies inside
the window (plus 1 s before it). Events outside every window (the system holds the presence about 10 s after the
last sighting) are listed as late. The phase headings of the log split the windows into phases.
"""
import re
import statistics
import sys

path = sys.argv[1]
offset = float(sys.argv[2]) if len(sys.argv) > 2 else -0.58  # phone minus Mac, measured with adb

beacon, phone, marks = [], [], []
for line in open(path):
    m = re.match(r"EVT beacon (ON|OFF)\s+mac=([\d.]+)", line)
    if m:
        beacon.append((float(m[2]), m[1]))
        continue
    m = re.match(r"EVT phone .*?(onDeviceAppeared|scanMatch|onDeviceDisappeared|scanLost).*phone=([\d.]+)", line)
    if m:
        phone.append((float(m[2]) - offset, m[1]))
        continue
    m = re.match(r"== (.*?) \(\d+ cycles\)", line)
    if m:
        marks.append((len(beacon), m[1]))

wins = []
for i, (t, k) in enumerate(beacon):
    if k == "ON":
        end = next((t2 for t2, k2 in beacon[i + 1:] if k2 == "OFF"), t + 30)
        wins.append((i, t, end))

APPEAR = ("onDeviceAppeared", "scanMatch")
phase_of = lambda idx: next((name for n, name in reversed(marks) if n <= idx), "?")
by_phase = {}
for idx, t, end in wins:
    hit = next((pt for pt, k in phone if k in APPEAR and t - 1 <= pt <= end), None)
    by_phase.setdefault(phase_of(idx), []).append(None if hit is None else hit - t)

for name, lats in by_phase.items():
    got = [x for x in lats if x is not None]
    # the first window of a phase follows a phase change or port reset and is shown but not counted
    body = lats[1:]
    got_b = [x for x in body if x is not None]
    print(f"{name}: windows={len(lats)} counted={len(body)} hits={len(got_b)} miss={len(body) - len(got_b)}"
          + (f" latency min={min(got_b):.1f} median={statistics.median(got_b):.1f} max={max(got_b):.1f} s" if got_b else ""))
    print("   per window:", " ".join("-" if x is None else f"{x:.1f}" for x in lats))
