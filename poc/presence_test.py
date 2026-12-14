"""Measures the CompanionDeviceManager wake latency against the ESP32 beacon (poc/esp32).

The beacon advertises 30 s and is silent 30 s. For each cycle the script kills the app between the two
phases and measures the time from "advertising ON" (serial, Mac clock) to onDeviceAppeared (logcat, phone
clock minus the measured offset). Phases change the phone state and restore it at the end.

Run: uvx --from pyserial python -I poc/presence_test.py   (phone on adb, beacon on the serial port)
"""
import argparse
import re
import statistics
import subprocess
import threading
import time

import serial

PKG = "dev.poc.presence"
APPEAR, DISAPPEAR = "onDeviceAppeared", "onDeviceDisappeared"
ARGS = None
PORT = "/dev/cu.usbserial-0001"
BUCKETS = {"10": "active", "20": "working_set", "30": "frequent", "40": "rare", "45": "restricted"}

events = []  # (mac epoch, "ON" | "OFF")
logs = []  # (phone epoch, pid, text)


def adb(*args):
    r = subprocess.run(["adb", "shell", *args], capture_output=True, text=True, timeout=30)
    return (r.stdout + r.stderr).strip()


def serial_reader():
    s = serial.Serial(PORT, 115200, timeout=1)  # opening resets the board: the cycle starts at boot
    while True:
        line = s.readline().decode(errors="replace")
        if "advertising ON" in line:
            events.append((time.time(), "ON"))
            print(f"EVT beacon ON  mac={time.time():.2f}", flush=True)
        elif "advertising OFF" in line:
            events.append((time.time(), "OFF"))
            print(f"EVT beacon OFF mac={time.time():.2f}", flush=True)


def logcat_reader():
    p = subprocess.Popen(["adb", "logcat", "-v", "epoch", "-s", "POC:I"], stdout=subprocess.PIPE, text=True)
    for line in p.stdout:
        m = re.match(r"\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+I POC\s*:\s*(.*)", line)
        if m:
            logs.append((float(m[1]), int(m[2]), m[3]))
            if ("onDevice" in m[3] and "Event" not in m[3]) or "onCreate" in m[3] or "scanMatch" in m[3] or "scanLost" in m[3]:
                print(f"EVT phone {m[3][:60]} phone={float(m[1]):.2f}", flush=True)


def clock_offset():
    a = time.time()
    phone = float(adb("date", "+%s.%N"))
    b = time.time()
    return phone - (a + b) / 2  # phone minus Mac, seconds


def wait_event(kind, after, timeout):
    end = time.time() + timeout
    while time.time() < end:
        for t, k in events:
            if k == kind and t > after:
                return t
        time.sleep(0.2)
    return None


def find_log(text, lo, hi, offset):
    for t, pid, msg in logs:
        if text in msg and lo <= t - offset <= hi:
            return t - offset, pid
    return None, None


def wait_log(text, lo, hi, offset, timeout):
    end = time.time() + timeout
    while time.time() < end:
        t, pid = find_log(text, lo, hi, offset)
        if t is not None:
            return t, pid
        time.sleep(0.5)
    return None, None


def kill_app():
    # force-stop also cancels PendingIntents and puts the app in the stopped state; am kill only ends the process
    if ARGS.kill == "kill9":
        pid = adb("pidof", PKG).split()
        if pid:
            adb("run-as", PKG, "kill", "-9", pid[0])  # signal kill: no crash handler, no bad-process mark
    elif ARGS.kill == "crash":
        adb("am", "crash", PKG)  # ends the process for sure; am kill only ends cached processes
    else:
        adb("am", "force-stop" if ARGS.kill == "force-stop" else "kill", PKG)


def screen(mode):
    adb("input", "keyevent", "KEYCODE_WAKEUP" if mode == "on" else "KEYCODE_SLEEP")


def run_phase(name, cycles, mode, doze=False, bucket=None):
    print(f"\n== {name} ({cycles} cycles)", flush=True)
    undo = []
    if bucket:
        orig = BUCKETS.get(adb("am", "get-standby-bucket", PKG).split()[-1], "active")
        print("bucket was", orig, "->", bucket, flush=True)
        adb("am", "set-standby-bucket", PKG, bucket)
        undo.append(lambda: adb("am", "set-standby-bucket", PKG, orig))
    if doze:
        print(adb("dumpsys", "battery", "unplug"), flush=True)
        undo.append(lambda: adb("dumpsys", "battery", "reset"))
        screen("off")
        time.sleep(2)
        print(adb("dumpsys", "deviceidle", "force-idle"), flush=True)
        print("deep:", adb("dumpsys", "deviceidle", "get", "deep"), flush=True)
        undo.append(lambda: adb("dumpsys", "deviceidle", "unforce"))
    results = []
    last_pid = None
    try:
        on_t = wait_event("ON", time.time(), 70)
        for i in range(cycles):
            if on_t is None:
                print("no ON event from the beacon", flush=True)
                break
            offset = clock_offset()
            app_t, pid = wait_log(APPEAR, on_t - 1, on_t + 45, offset, 45)
            lat = None if app_t is None else app_t - on_t
            cold = pid is not None and last_pid is not None and pid != last_pid
            last_pid = pid or last_pid
            off_t = wait_event("OFF", on_t, 45)
            dis_t, _ = wait_log(DISAPPEAR, app_t or on_t, (off_t or on_t) + 40, offset, 40) if off_t else (None, None)
            dis = None if dis_t is None else dis_t - off_t
            held = None if (dis_t is None or app_t is None) else dis_t - app_t
            results.append((lat, dis, cold))
            print(f"cycle {i + 1}: appeared {'MISS' if lat is None else f'{lat:5.1f} s'}"
                  f"  disappeared {'MISS' if dis is None else f'{dis:5.1f} s after OFF'}"
                  f"  held {'?' if held is None else f'{held:5.1f} s'}  new process {cold}", flush=True)
            kill_app()
            screen(mode)
            on_t = wait_event("ON", time.time(), 45)
    finally:
        for fn in reversed(undo):
            fn()
    lats = [r[0] for r in results if r[0] is not None]
    miss = sum(1 for r in results if r[0] is None)
    if lats:
        print(f"-> {name}: n={len(lats)} miss={miss} min={min(lats):.1f} median={statistics.median(lats):.1f}"
              f" max={max(lats):.1f} s", flush=True)
    else:
        print(f"-> {name}: no wake in {len(results)} cycles", flush=True)
    return results


def main():
    global PKG, APPEAR, DISAPPEAR, ARGS
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--variant", choices=["cdm", "scan"], default="cdm")
    ap.add_argument("--kill", choices=["force-stop", "am-kill", "crash", "kill9"], default=None,
                    help="default: force-stop for cdm, am-kill for scan (force-stop may drop the scan registration)")
    ap.add_argument("--scan-mode", choices=["low_power", "balanced", "low_latency", "first", "firstlost", "firstlost_aggr", "firstlost_lp", "all"],
                    default="low_power")
    ARGS = ap.parse_args()
    ARGS.kill = ARGS.kill or ("am-kill" if ARGS.variant == "scan" else "force-stop")
    if ARGS.variant == "scan":
        PKG, APPEAR, DISAPPEAR = "dev.poc.scan2", "scanMatch", "scanLost"
    threading.Thread(target=serial_reader, daemon=True).start()
    threading.Thread(target=logcat_reader, daemon=True).start()
    if ARGS.variant == "scan":
        adb("am", "start", "-n", "dev.poc.scan2/dev.poc.scan.MainActivity", "--es", "scan", ARGS.scan_mode)
        time.sleep(3)
        adb("input", "keyevent", "KEYCODE_HOME")
        print("scan armed once:", ARGS.scan_mode, "| kill:", ARGS.kill, "| PKG", PKG, flush=True)
    print("build:", adb("getprop", "ro.build.display.id"), "| android", adb("getprop", "ro.build.version.release"))
    print("bucket:", adb("am", "get-standby-bucket", PKG), "| battery:", adb("dumpsys", "battery").replace("\n", " ")[:160])
    stay = adb("settings", "get", "global", "stay_on_while_plugged_in")
    try:
        adb("settings", "put", "global", "stay_on_while_plugged_in", "7")
        run_phase("screen on, charging", 3, "on")
        adb("settings", "put", "global", "stay_on_while_plugged_in", stay if stay.isdigit() else "0")
        run_phase("screen off, charging", 6, "off")
        run_phase("screen off, unplugged, deep Doze", 6, "off", doze=True)
        run_phase("screen off, bucket restricted", 4, "off", bucket="restricted")
    finally:
        adb("settings", "put", "global", "stay_on_while_plugged_in", stay if stay.isdigit() else "0")
        adb("dumpsys", "deviceidle", "unforce")
        adb("dumpsys", "battery", "reset")
        screen("on")
        print("\nphone state restored", flush=True)


main()
