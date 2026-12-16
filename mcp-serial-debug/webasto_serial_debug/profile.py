"""Pure codec for the Webasto BLE GATT profile (lib/webasto_core/ble_profile.h).

No I/O here, so it can be unit tested without a radio. android/protocol/src/main/kotlin/webasto/protocol/Status.kt mirrors the same layouts.
"""

from __future__ import annotations

import re
import struct
from typing import Any

SERVICE_UUID = "7e5a0001-4b1d-4c5e-9a3f-2f6d0c1b8a10"
INFO_UUID = "7e5a0002-4b1d-4c5e-9a3f-2f6d0c1b8a10"
STATUS_UUID = "7e5a0003-4b1d-4c5e-9a3f-2f6d0c1b8a10"
COMMAND_UUID = "7e5a0004-4b1d-4c5e-9a3f-2f6d0c1b8a10"
RESULT_UUID = "7e5a0005-4b1d-4c5e-9a3f-2f6d0c1b8a10"
HISTORY_UUID = "7e5a0006-4b1d-4c5e-9a3f-2f6d0c1b8a10"  # notify, receiver only (history chunks, see ble.summarize_history)
LOG_UUID = "7e5a0008-4b1d-4c5e-9a3f-2f6d0c1b8a10"  # notify, receiver only (log lines, firmware 2.15+)
AUTH_UUID = "7e5a0007-4b1d-4c5e-9a3f-2f6d0c1b8a10"  # write + notify, plain: handshake (docs/ble.md)

STATUS_VERSION = 1
INFO_VERSION = 1
STATUS_LEN = 34      # minimum accepted length (firmware before the TX power byte)
STATUS_LEN_V2 = 35   # with the TX power byte (dBm) at index 34
STATUS_LEN_V3 = 41   # with the vehicle block at 35..40 (rpm, speed, fuel level, vehicle flags)
STATUS_LEN_V4 = 43   # with the body block at 41..42 (door, low beam, reverse, blower, Zuheizer; gear)
STATUS_LEN_V5 = 53   # with the solar block at 43..52 (Victron SmartSolar, receiver only)
SOLAR_PV_UNKNOWN = SOLAR_YIELD_UNKNOWN = 0xFFFF
SOLAR_STATE_UNKNOWN = SOLAR_ERROR_UNKNOWN = 0xFF
GEAR_UNKNOWN = 0xFF
GEAR_NAMES = {0: "none", 1: "1", 2: "2", 3: "3", 4: "higher"}  # derived from rpm / speed, 4 = 4th or 5th
RPM_UNKNOWN = SPEED_UNKNOWN = 0xFFFF
FUEL_UNKNOWN = 0xFF
TX_DBM_MIN, TX_DBM_MAX, TX_DBM_DEFAULT = 2, 20, 10  # 10 dBm is the legal standard, above is for antenna tests

INT16_MIN = -32768
ODO_UNKNOWN = 0xFFFFFFFF

ROLE = {0: "receiver", 1: "sender"}
TRANSPORT = {0: "can", 1: "wbus", 2: "none"}
# wh::HeaterPhase (lib/webasto_core/heater_types.h)
PHASE = {0: "unknown", 1: "off", 2: "heating", 3: "run_on", 4: "ventilating", 5: "error"}
# wh::ClimateStatus
CLIMATE = {
    0: "off", 1: "idle", 2: "starting", 3: "heater_running",
    4: "pause", 5: "sensor_fault", 6: "low_board_battery", 7: "failed",
}
# wh::CmdResult
CMD_RESULT = {
    0: "pending", 1: "ok", 2: "ok_unconfirmed", 3: "not_adopted", 4: "unsupported",
    5: "busy", 6: "no_bus", 7: "bus_off", 8: "timeout", 9: "low_memory",
}
# Heater error code (status byte 2, bits 0-3); 8.. are synthetic codes, see android/protocol/src/main/kotlin/webasto/protocol/Status.kt
ERROR = {
    0: "none", 1: "board_battery_low", 2: "low_fuel", 3: "heater_defective", 4: "crash_shutdown",
    5: "other", 6: "overheat", 8: "command_not_adopted", 9: "unsupported", 10: "no_bus",
}
STAGE = {0: "queued", 1: "sent", 2: "acked", 3: "done", 4: "failed"}
STAGE_DONE, STAGE_FAILED = 3, 4
FINAL_STAGES = (STAGE_DONE, STAGE_FAILED)

# update (0x33): firmware update from the newest GitHub release, no arguments (docs/ble.md, Firmware update).
OP = {"heat": 1, "stop": 2, "climate_set": 3, "climate_off": 4, "query": 5, "tx_power": 6, "history_get": 7,
      "update": 0x33, "console": 0x37}
OP_NAME = {v: k for k, v in OP.items()}


def name(table: dict[int, str], value: int) -> str:
    return table.get(value, f"unknown({value})")


def phase_name(v: int) -> str:
    return name(PHASE, v)


def error_name(v: int) -> str:
    return name(ERROR, v)


def result_name(v: int) -> str:
    return name(CMD_RESULT, v)


def stage_name(v: int) -> str:
    return name(STAGE, v)


def _temp(dc: int) -> str | float:
    return "--" if dc == INT16_MIN else round(dc / 10, 1)


def decode_status(data: bytes) -> dict[str, Any]:
    """Decode the status characteristic, 34, 35, 41, 43 or 53 bytes (layout ble::StatusOff)."""
    b = bytes(data)
    if len(b) < STATUS_LEN:
        raise ValueError(f"status too short: {len(b)} bytes (need {STATUS_LEN}): {b.hex(' ')}")
    if b[0] != STATUS_VERSION:
        raise ValueError(f"unsupported status version {b[0]} (expected {STATUS_VERSION})")
    f, e = b[1], b[2]
    power, fuel, rate = struct.unpack_from("<HHH", b, 4)
    interior, outside, coolant, engine = struct.unpack_from("<hhhh", b, 10)
    (volt,) = struct.unpack_from("<H", b, 18)
    (odo,) = struct.unpack_from("<I", b, 20)
    duration, remaining = struct.unpack_from("<HH", b, 25)
    rssi, snr = struct.unpack_from("<bb", b, 29)
    tx_dbm = b[34] if len(b) >= STATUS_LEN_V2 and TX_DBM_MIN <= b[34] <= TX_DBM_MAX else None
    vehicle: dict[str, Any] = {
        "rpm": None, "speed_kmh": None, "fuel_l": None,
        "engine_running": None, "clutch_pressed": None, "brake_pressed": None,
    }
    if len(b) >= STATUS_LEN_V3:
        rpm, speed = struct.unpack_from("<HH", b, 35)
        fuel_level, vf = b[39], b[40]  # not `fuel`: that is the fuel used in ml from bytes 6-7
        pedals = bool(vf & 0x20)
        vehicle = {
            "rpm": None if rpm == RPM_UNKNOWN else rpm,
            "speed_kmh": None if speed == SPEED_UNKNOWN else speed / 10,
            "fuel_l": None if fuel_level == FUEL_UNKNOWN else fuel_level,  # scale unconfirmed (one reference point)
            "engine_running": bool(vf & 0x01) if vf & 0x10 else None,
            "clutch_pressed": bool(vf & 0x02) if pedals else None,
            "brake_pressed": bool(vf & 0x04) if pedals else None,
        }
    # Body block (receiver, 43 bytes): each 0x470 signal confirmed in one test cycle only.
    body: dict[str, Any] = {"driver_door_open": None, "low_beam": None, "reverse": None,
                            "cabin_blower": None, "gear": None}
    aux_heater = False
    if len(b) >= STATUS_LEN_V4:
        bf, gear = b[41], b[42]
        known, blower = bool(bf & 0x20), bool(bf & 0x40)
        body = {
            "driver_door_open": bool(bf & 0x01) if known else None,
            "low_beam": bool(bf & 0x02) if known else None,
            "reverse": bool(bf & 0x04) if known else None,
            "cabin_blower": bool(bf & 0x08) if blower else None,
            "gear": None if gear == GEAR_UNKNOWN else GEAR_NAMES.get(gear, f"unknown({gear})"),
        }
        aux_heater = bool(bf & 0x10)
    # Board battery and solar block (receiver, 53 bytes): the board voltage comes from the Victron record (W-BUS
    # build: the heater supply); 0 = block absent or no fresh value. The solar dict holds the charger values.
    solar: dict[str, Any] | None = None
    board_mv = 0
    if len(b) >= STATUS_LEN_V5:
        batt, pv, yld, cur = struct.unpack_from("<HHHh", b, 43)
        state, err = b[51], b[52]
        board_mv = batt
        if batt != 0:
            solar = {
                "pv_w": None if pv == SOLAR_PV_UNKNOWN else pv,
                "yield_wh": None if yld == SOLAR_YIELD_UNKNOWN else yld,
                "current_a": None if cur == INT16_MIN else cur / 10,
                "state": None if state == SOLAR_STATE_UNKNOWN else state,
                "error": None if err == SOLAR_ERROR_UNKNOWN else err,
            }
    return {
        "version": b[0],
        "phase": phase_name(f & 0x07),
        "phase_code": f & 0x07,
        "aux_heater": aux_heater,  # Zuheizer run (phase stays heating), not started by us or the roof unit
        "flags": {
            "bus_awake": bool(f & 0x08),
            "climate_active": bool(f & 0x10),
            "interior_valid": bool(f & 0x20),
            "transport_healthy": bool(f & 0x40),
            "ignition_on": bool(f & 0x80),
        },
        "error": {
            "code": e & 0x0F,
            "name": error_name(e & 0x0F),
            "stored": bool(e & 0x10),
            "kl30_lost": bool(e & 0x20),
            "assumed": bool(e & 0x40),
            "stale": bool(e & 0x80),
        },
        "climate": {
            "status": name(CLIMATE, b[3]),
            "target_c": b[24],
            "duration_min": duration,
            "remaining_min": remaining,
        },
        "power_w": power,
        "fuel_used_ml": fuel,
        "fuel_rate_mlph": rate,
        "temp_c": {
            "interior": _temp(interior),
            "outside": _temp(outside),
            "heater_coolant": _temp(coolant),
            "engine_coolant": _temp(engine),
        },
        "starter_battery_v": "--" if volt == 0 else round(volt / 1000, 3),
        "board_battery_v": "--" if board_mv == 0 else round(board_mv / 1000, 3),
        "odometer_km": "--" if odo == ODO_UNKNOWN else odo,
        "link": {"rssi_dbm": rssi, "snr_db": snr, "age_s": b[31], "age_saturated": b[31] == 255},
        "last_cmd": {"id": b[32], "result": result_name(b[33])},
        "tx_dbm": tx_dbm,
        "vehicle": vehicle,
        "body": body,
        "solar": solar,
        "raw": b[:max(STATUS_LEN, min(len(b), STATUS_LEN_V5))].hex(" "),
    }


def encode_status(
    *, phase=0, bus_awake=False, climate_active=False, interior_valid=False, transport_healthy=False,
    ignition_on=False, error_code=0, err_bits=0, climate_status=0, power_w=0, fuel_ml=0,
    fuel_rate=0, interior_dc=INT16_MIN, outside_dc=INT16_MIN, coolant_dc=INT16_MIN,
    engine_dc=INT16_MIN, starter_mv=0, odometer_km=ODO_UNKNOWN, target_c=0, duration_min=0,
    remaining_min=0, rssi=0, snr=0, link_age_s=0, last_cmd_id=0, last_cmd_result=0, tx_dbm=None,
    vehicle: bytes | None = None, body: bytes | None = None, solar: bytes | None = None,
) -> bytes:
    """Build a status payload (inverse of decode_status). Used by tests and fakes."""
    flags = (phase & 7) | (bus_awake << 3) | (climate_active << 4) | (interior_valid << 5) \
        | (transport_healthy << 6) | (ignition_on << 7)
    out = struct.pack(
        "<BBBBHHHhhhhHIBHHbbBBB",
        STATUS_VERSION, flags, (error_code & 0x0F) | err_bits, climate_status, power_w, fuel_ml,
        fuel_rate, interior_dc, outside_dc, coolant_dc, engine_dc, starter_mv, odometer_km,
        target_c, duration_min, remaining_min, rssi, snr, link_age_s, last_cmd_id, last_cmd_result,
    )
    assert len(out) == STATUS_LEN
    if tx_dbm is not None:  # 35 byte status of the newer firmware
        out += bytes([tx_dbm & 0xFF])
    if vehicle is not None:  # 41 byte status: 6 raw bytes of the vehicle block, needs tx_dbm
        assert tx_dbm is not None and len(vehicle) == STATUS_LEN_V3 - STATUS_LEN_V2
        out += vehicle
    if body is not None:  # 43 byte status: 2 raw bytes of the body block, needs vehicle
        assert vehicle is not None and len(body) == STATUS_LEN_V4 - STATUS_LEN_V3
        out += body
    if solar is not None:  # 53 byte status: 10 raw bytes of the solar block, needs body
        assert body is not None and len(solar) == STATUS_LEN_V5 - STATUS_LEN_V4
        out += solar
    return out


def encode_vehicle(*, rpm=RPM_UNKNOWN, speed_dkmh=SPEED_UNKNOWN, fuel_l=FUEL_UNKNOWN,
                   engine_running=None, clutch_pressed=None, brake_pressed=None) -> bytes:
    """Vehicle block (status bytes 35..40) for encode_status(vehicle=...). None = unknown."""
    vf = 0
    if engine_running is not None:
        vf |= 0x10 | (0x01 if engine_running else 0)
    if clutch_pressed is not None or brake_pressed is not None:
        vf |= 0x20 | (0x02 if clutch_pressed else 0) | (0x04 if brake_pressed else 0)
    return struct.pack("<HHBB", rpm, speed_dkmh, fuel_l, vf)


def encode_body(*, driver_door_open=None, low_beam=None, reverse=None, cabin_blower=None,
                aux_heater=False, gear=GEAR_UNKNOWN) -> bytes:
    """Body block (status bytes 41..42) for encode_status(body=...). None = unknown.
    driver_door_open, low_beam and reverse share one known bit: all None or none."""
    bf = 0x10 if aux_heater else 0
    if driver_door_open is not None or low_beam is not None or reverse is not None:
        bf |= 0x20 | (0x01 if driver_door_open else 0) | (0x02 if low_beam else 0) | (0x04 if reverse else 0)
    if cabin_blower is not None:
        bf |= 0x40 | (0x08 if cabin_blower else 0)
    return bytes([bf, gear & 0xFF])


def encode_solar(*, board_mv=0, pv_w=SOLAR_PV_UNKNOWN, yield_wh=SOLAR_YIELD_UNKNOWN, current_da=INT16_MIN,
                 state=SOLAR_STATE_UNKNOWN, error=SOLAR_ERROR_UNKNOWN) -> bytes:
    """Solar block (status bytes 43..52) for encode_status(solar=...). Defaults = unknown."""
    return struct.pack("<HHHhBB", board_mv, pv_w, yield_wh, current_da, state, error)


def decode_info(data: bytes) -> dict[str, Any]:
    """[ver][role][transport][fw ascii, NUL terminated or to the end]"""
    b = bytes(data)
    if len(b) < 3:
        raise ValueError(f"info too short: {b.hex(' ')}")
    fw = b[3:].split(b"\0")[0].decode("ascii", errors="replace")
    return {
        "version": b[0],
        "role": name(ROLE, b[1]),
        "transport": name(TRANSPORT, b[2]),
        "fw": fw,
        "raw": b.hex(" "),
    }


def parse_op(op: str | int) -> int:
    if isinstance(op, int):
        code = op
    else:
        s = str(op).strip().lower().replace("-", "_").replace(" ", "_")
        if s.isdigit():
            code = int(s)
        elif s in OP:
            code = OP[s]
        else:
            raise ValueError(f"unknown op {op!r}; use one of {', '.join(OP)} or 1..7, 51, 55")
    if code not in OP_NAME:
        raise ValueError(f"unknown op code {code}; valid: {OP_NAME}")
    return code


CONSOLE_RE = re.compile(r"^[a-z0-9]+( [a-z0-9]+)*$")
CONSOLE_MAX = 31  # firmware kConsoleMax - 1


def encode_command(op: str | int, cmd_id: int, target_c: int | None = None,
                   duration_min: int | None = None, dbm: int | None = None,
                   max_age_min: int = 0, auto: bool = False, text: str | None = None) -> bytes:
    """[op][cmdId][args]; climate_set needs target_c (u8) and duration_min (u16 LE),
    tx_power needs dbm 2..20 (10 is the standard, above is for antenna tests);
    dbm=0 or auto=True selects Auto (adaptive power), allowed for tx_power only."""
    code = parse_op(op)
    if not 0 <= cmd_id <= 255:
        raise ValueError("cmd_id must be 0..255")
    out = bytes([code, cmd_id])
    if code == OP["climate_set"]:
        if target_c is None or duration_min is None:
            raise ValueError("climate_set needs target_c and duration_min")
        if not 0 <= int(target_c) <= 255 or not 0 <= int(duration_min) <= 0xFFFF:
            raise ValueError("target_c must be 0..255, duration_min 0..65535")
        out += struct.pack("<BH", int(target_c), int(duration_min))
    if code == OP["tx_power"]:
        if auto:
            if dbm not in (None, 0):
                raise ValueError("tx_power: auto=True excludes a dbm value other than 0")
            dbm = 0
        elif isinstance(dbm, bool) or not isinstance(dbm, int) or not (dbm == 0 or TX_DBM_MIN <= dbm <= TX_DBM_MAX):
            raise ValueError(f"tx_power needs an integer dbm {TX_DBM_MIN}..{TX_DBM_MAX} (standard {TX_DBM_DEFAULT}) or 0 for Auto")
        out += bytes([dbm])
    if code == OP["console"]:  # [ASCII line] as the serial console takes it: status | can | can wake | update | txpower <v>
        t = " ".join((text or "").lower().split())
        if not t or len(t) > CONSOLE_MAX or not CONSOLE_RE.match(t):
            raise ValueError("console needs `text`: status | can | can wake | update | txpower <min|std|power|auto|2..20>")
        out += t.encode("ascii")
    if code == OP["history_get"]:  # [maxAgeMin u16 LE], 0 = everything; the data goes to HISTORY_UUID
        if not 0 <= int(max_age_min) <= 0xFFFF:
            raise ValueError("max_age_min must be 0..65535")
        out += struct.pack("<H", int(max_age_min))
    return out


def decode_result(data: bytes) -> dict[str, Any]:
    """[cmdId][stage][result][detail]"""
    b = bytes(data)
    if len(b) < 4:
        raise ValueError(f"result too short: {b.hex(' ')}")
    return {
        "cmd_id": b[0],
        "stage": stage_name(b[1]),
        "stage_code": b[1],
        "result": result_name(b[2]),
        "result_code": b[2],
        "detail": b[3],
        "final": b[1] in FINAL_STAGES,
    }
