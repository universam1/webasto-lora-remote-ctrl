"""PlatformIO post-build check: fail when firmware.bin does not fit the app partition.

The size line PlatformIO prints ("Flash: 99.6 %") counts only the program sections. The flashed
image (.bin) is larger (image header, segment headers, padding, checksum). On 2026-11-27 the
receiver image was 1 040 bytes larger than the 1 310 720-byte slot of default.csv while the
build reported 99.6 %, and the board was stuck in a SW_RESET boot loop. This script compares the
real .bin size with the smallest app partition of the selected partition table.
"""
import csv
import os

Import("env")  # noqa: F821  (provided by PlatformIO/SCons)


def _parse_size(text):
    text = text.strip().upper()
    if not text:
        return None
    mult = 1
    if text.endswith("K"):
        mult, text = 1024, text[:-1]
    elif text.endswith("M"):
        mult, text = 1024 * 1024, text[:-1]
    return int(text, 0) * mult


def _app_slot_size(table_path):
    sizes = []
    with open(table_path, newline="") as fh:
        for row in csv.reader(fh):
            if not row or row[0].strip().startswith("#") or len(row) < 5:
                continue
            if row[1].strip() == "app":
                size = _parse_size(row[4])
                if size:
                    sizes.append(size)
    return min(sizes) if sizes else None


def _check(target, source, env):
    bin_path = str(target[0])
    table = env.subst("$PARTITIONS_TABLE_CSV")
    if not table or not os.path.isfile(table):
        print(f"[size-check] partition table not found ({table!r}), check skipped")
        return
    slot = _app_slot_size(table)
    if not slot:
        print(f"[size-check] no app partition in {table}, check skipped")
        return
    image = os.path.getsize(bin_path)
    free = slot - image
    pct = 100.0 * image / slot
    name = os.path.basename(table)
    print(f"[size-check] image {image} bytes, app slot {slot} bytes ({name}): "
          f"{pct:.1f} %, {free} bytes free")
    if image > slot:
        print(f"[size-check] ERROR: image is {-free} bytes too large for the app slot. "
              "Flashing it gives a boot loop. Pick a larger partition table or shrink the image.")
        env.Exit(1)


env.AddPostAction("$BUILD_DIR/${PROGNAME}.bin", _check)  # noqa: F821
