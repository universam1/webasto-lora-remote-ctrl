from webasto_serial_debug import profile as P
import pytest

RECEIVER = bytes.fromhex(
    "01 40 00 00 00 00 00 00 00 00 00 80 00 80 00 80 00 80 00 00 ff ff ff ff 00 78 00 00 00 00 00 00 00 01"
)


def test_receiver_capture():
    s = P.decode_status(RECEIVER)
    assert s["phase"] == "unknown"
    assert s["flags"] == {"bus_awake": False, "climate_active": False, "interior_valid": False,
                          "transport_healthy": True, "ignition_on": False}
    assert s["error"]["code"] == 0 and s["error"]["name"] == "none" and not s["error"]["stale"]
    assert s["temp_c"] == {"interior": "--", "outside": "--", "heater_coolant": "--", "engine_coolant": "--"}
    assert s["starter_battery_v"] == "--" and s["board_battery_v"] == "--"
    assert s["odometer_km"] == "--"
    assert s["climate"] == {"status": "off", "target_c": 0, "duration_min": 120, "remaining_min": 0}
    assert s["link"]["rssi_dbm"] == 0 and s["link"]["age_s"] == 0
    assert s["last_cmd"] == {"id": 0, "result": "ok"}


def test_encode_matches_receiver_capture():
    assert P.encode_status(transport_healthy=True, duration_min=120, last_cmd_result=1) == RECEIVER


def test_sender_with_rssi_and_link_age():
    raw = P.encode_status(
        phase=2, bus_awake=True, climate_active=True, interior_valid=True, transport_healthy=True,
        ignition_on=False, error_code=0, climate_status=3, power_w=2500, fuel_ml=12, fuel_rate=310,
        interior_dc=185, outside_dc=-35, coolant_dc=620, starter_mv=12480, odometer_km=123456,
        target_c=21, duration_min=60, remaining_min=42, rssi=-25, snr=9, link_age_s=7, last_cmd_id=4,
        last_cmd_result=2,
    )
    assert len(raw) == 34
    assert raw[29] == 0xE7  # -25 as i8
    s = P.decode_status(raw)
    assert s["phase"] == "heating"
    assert s["flags"]["climate_active"] and s["flags"]["bus_awake"] and not s["flags"]["ignition_on"]
    assert s["climate"]["status"] == "heater_running"
    assert s["temp_c"]["interior"] == 18.5 and s["temp_c"]["outside"] == -3.5
    assert s["temp_c"]["heater_coolant"] == 62.0 and s["temp_c"]["engine_coolant"] == "--"
    assert s["starter_battery_v"] == 12.48 and s["odometer_km"] == 123456
    assert s["link"] == {"rssi_dbm": -25, "snr_db": 9, "age_s": 7, "age_saturated": False}
    assert s["last_cmd"] == {"id": 4, "result": "ok_unconfirmed"}


def test_error_bits_and_saturated_link():
    s = P.decode_status(P.encode_status(phase=5, error_code=6, err_bits=0x10 | 0x80, link_age_s=255))
    assert s["phase"] == "error"
    assert s["error"] == {"code": 6, "name": "overheat", "stored": True, "kl30_lost": False,
                          "assumed": False, "stale": True}
    assert s["link"]["age_saturated"]


def test_status_errors():
    with pytest.raises(ValueError, match="too short"):
        P.decode_status(RECEIVER[:20])
    with pytest.raises(ValueError, match="version"):
        P.decode_status(b"\x02" + RECEIVER[1:])


def test_info():
    i = P.decode_info(bytes([1, 1, 2]) + b"0.4.2-ble\0\0\0")
    assert i["role"] == "sender" and i["transport"] == "none" and i["fw"] == "0.4.2-ble"
    i = P.decode_info(bytes([1, 0, 0]) + b"abc")
    assert i["role"] == "receiver" and i["transport"] == "can" and i["fw"] == "abc"
    assert P.decode_info(bytes([1, 9, 9]))["role"] == "unknown(9)"


def test_command_encode():
    assert P.encode_command("heat", 7) == bytes([1, 7])
    assert P.encode_command("STOP", 8) == bytes([2, 8])
    assert P.encode_command("update", 9) == bytes([0x33, 9])
    assert P.encode_command(51, 9) == bytes([0x33, 9])
    assert P.encode_command("climate-set", 9, 21, 300) == bytes([3, 9, 21, 0x2C, 0x01])
    assert P.encode_command(4, 10) == bytes([4, 10])
    assert P.encode_command("5", 11) == bytes([5, 11])
    assert P.encode_command("tx_power", 12, dbm=20) == bytes([6, 12, 20])
    assert P.encode_command(6, 13, dbm=2) == bytes([6, 13, 2])
    assert P.encode_command("tx_power", 14, dbm=10) == bytes([6, 14, 10])
    assert P.encode_command("tx_power", 15, dbm=0) == bytes([6, 15, 0])  # Auto
    assert P.encode_command("tx_power", 16, auto=True) == bytes([6, 16, 0])
    with pytest.raises(ValueError):
        P.encode_command("tx_power", 1, dbm=10, auto=True)
    for bad in (None, 1, 21, 10.5, "10", True):
        with pytest.raises(ValueError):
            P.encode_command("tx_power", 1, dbm=bad)
    assert P.decode_status(P.encode_status(phase=1))["tx_dbm"] is None  # firmware without the byte
    assert P.decode_status(P.encode_status(phase=1, tx_dbm=14))["tx_dbm"] == 14
    for odd in (0, 1, 21, 255):  # outside 2..20 means unknown
        assert P.decode_status(P.encode_status(phase=1, tx_dbm=odd))["tx_dbm"] is None
    assert P.encode_command("console", 17, text="Can  Wake") == bytes([0x37, 17]) + b"can wake"
    assert P.encode_command(55, 18, text="txpower 20") == bytes([0x37, 18]) + b"txpower 20"
    for bad in (None, "", "can;wake", "a" * 32, "txpower -5"):
        with pytest.raises(ValueError):
            P.encode_command("console", 1, text=bad)
    with pytest.raises(ValueError):
        P.encode_command("climate_set", 1)
    with pytest.raises(ValueError):
        P.encode_command("boost", 1)
    with pytest.raises(ValueError):
        P.encode_command(9, 1)


def test_result_decode():
    r = P.decode_result(bytes([42, 3, 1, 0]))
    assert r["cmd_id"] == 42 and r["stage"] == "done" and r["result"] == "ok" and r["final"]
    r = P.decode_result(bytes([42, 4, 8, 3]))
    assert r["stage"] == "failed" and r["result"] == "timeout" and r["detail"] == 3 and r["final"]
    assert not P.decode_result(bytes([1, 1, 0, 0]))["final"]


def test_names():
    assert [P.phase_name(i) for i in range(6)] == ["unknown", "off", "heating", "run_on", "ventilating", "error"]
    assert P.result_name(6) == "no_bus" and P.result_name(7) == "bus_off" and P.result_name(99) == "unknown(99)"
    assert P.error_name(1) == "board_battery_low" and P.error_name(10) == "no_bus"


def test_status_vehicle_block():
    old = P.decode_status(P.encode_status(phase=1, tx_dbm=14))
    assert old["vehicle"] == {"rpm": None, "speed_kmh": None, "fuel_l": None,
                              "engine_running": None, "clutch_pressed": None, "brake_pressed": None}
    veh = P.encode_vehicle(rpm=1547, speed_dkmh=315, fuel_l=33, engine_running=True,
                           clutch_pressed=False, brake_pressed=True)
    raw = P.encode_status(phase=1, tx_dbm=14, vehicle=veh)
    assert len(raw) == P.STATUS_LEN_V3
    assert raw[40] == 0x35
    s = P.decode_status(raw)
    assert s["tx_dbm"] == 14
    assert s["vehicle"] == {"rpm": 1547, "speed_kmh": 31.5, "fuel_l": 33,
                            "engine_running": True, "clutch_pressed": False, "brake_pressed": True}
    assert len(bytes.fromhex(s["raw"].replace(" ", ""))) == P.STATUS_LEN_V3
    unk = P.decode_status(P.encode_status(phase=1, tx_dbm=14, vehicle=P.encode_vehicle()))
    assert set(unk["vehicle"].values()) == {None}


def test_status_fuel_used_is_not_overwritten_by_the_tank_level():
    # Regression: the vehicle block's tank level (byte 39, 0xFF unknown) once replaced the fuel used in ml.
    veh = P.encode_vehicle()
    raw = P.encode_status(phase=3, tx_dbm=10, fuel_ml=17, vehicle=veh)
    s = P.decode_status(raw)
    assert s["fuel_used_ml"] == 17
    assert s["vehicle"]["fuel_l"] is None


def test_status_vehicle_block_matches_golden_vectors():
    import json
    import pathlib
    vec = json.loads((pathlib.Path(__file__).resolve().parents[2] / "android" / "protocol" / "src" / "test" / "resources" / "vectors.json").read_text())
    s = P.decode_status(bytes.fromhex(vec["bleStatusV1"][1]["hex"]))
    e = vec["bleStatusV1"][1]["expect"]
    assert s["vehicle"]["rpm"] == e["rpm"]
    assert s["vehicle"]["speed_kmh"] == e["speed_dKmh"] / 10
    assert s["vehicle"]["fuel_l"] == e["fuelLevel_l"]
    assert s["vehicle"]["engine_running"] is e["engineRunning"]
    assert s["vehicle"]["brake_pressed"] is e["brakePressed"]


def test_status_body_block():
    veh = P.encode_vehicle(rpm=1800, speed_dkmh=250)
    old = P.decode_status(P.encode_status(phase=2, tx_dbm=10, vehicle=veh))  # 41 bytes, older firmware
    assert old["vehicle"]["rpm"] == 1800
    assert set(old["body"].values()) == {None} and old["aux_heater"] is False
    body = P.encode_body(driver_door_open=False, low_beam=True, reverse=False, cabin_blower=True,
                         aux_heater=True, gear=2)
    assert body == bytes([0x7A, 2])
    raw = P.encode_status(phase=2, tx_dbm=10, vehicle=veh, body=body)
    assert len(raw) == P.STATUS_LEN_V4
    s = P.decode_status(raw)
    assert s["phase"] == "heating" and s["aux_heater"] is True
    assert s["body"] == {"driver_door_open": False, "low_beam": True, "reverse": False,
                         "cabin_blower": True, "gear": "2"}
    assert len(bytes.fromhex(s["raw"].replace(" ", ""))) == P.STATUS_LEN_V4
    unk = P.decode_status(P.encode_status(phase=1, tx_dbm=10, vehicle=P.encode_vehicle(), body=P.encode_body()))
    assert set(unk["body"].values()) == {None} and unk["aux_heater"] is False
    assert P.decode_status(raw[:-2] + P.encode_body(gear=4))["body"]["gear"] == "higher"


def test_status_solar_block():
    veh, body = P.encode_vehicle(), P.encode_body()
    base = P.encode_status(phase=1, tx_dbm=10, vehicle=veh, body=body)
    assert len(base) == P.STATUS_LEN_V4
    assert P.decode_status(base)["solar"] is None  # 43 bytes: older firmware
    unknown = P.decode_status(P.encode_status(phase=1, tx_dbm=10, vehicle=veh, body=body, solar=P.encode_solar()))
    assert unknown["solar"] is None  # battery voltage 0 = no fresh Victron record
    solar = P.encode_solar(board_mv=13520, pv_w=87, yield_wh=412, current_da=-35, state=5, error=0)
    raw = P.encode_status(phase=1, tx_dbm=10, vehicle=veh, body=body, solar=solar)
    assert len(raw) == P.STATUS_LEN_V5
    s = P.decode_status(raw)
    assert s["solar"] == {"pv_w": 87, "yield_wh": 412, "current_a": -3.5, "state": 5, "error": 0}
    assert s["board_battery_v"] == 13.52 and s["starter_battery_v"] == "--"  # two batteries, two fields
    assert len(bytes.fromhex(s["raw"].replace(" ", ""))) == P.STATUS_LEN_V5
    part = P.decode_status(P.encode_status(phase=1, tx_dbm=10, vehicle=veh, body=body,
                                           solar=P.encode_solar(board_mv=12900)))
    assert part["solar"] == {"pv_w": None, "yield_wh": None, "current_a": None,
                             "state": None, "error": None}


def test_status_solar_block_matches_golden_vectors():
    import json
    import pathlib
    vec = json.loads((pathlib.Path(__file__).resolve().parents[2] / "android" / "protocol" / "src" / "test" / "resources" / "vectors.json").read_text())
    byname = {v["name"]: P.decode_status(bytes.fromhex(v["hex"])) for v in vec["bleStatusV1"]}
    assert byname["heating_climate"]["solar"] == {"pv_w": 87, "yield_wh": 412,
                                                  "current_a": -3.5, "state": 5, "error": 0}
    for n in ("off_idle", "unknown_error", "aux_heater_driving"):
        assert byname[n]["solar"] is None, n


def test_status_body_block_matches_golden_vectors():
    import json
    import pathlib
    vec = json.loads((pathlib.Path(__file__).resolve().parents[2] / "android" / "protocol" / "src" / "test" / "resources" / "vectors.json").read_text())
    for v in vec["bleStatusV1"]:
        s = P.decode_status(bytes.fromhex(v["hex"]))
        e = v["expect"]
        assert s["aux_heater"] is e["auxHeater"], v["name"]
        assert s["body"]["driver_door_open"] is e["driverDoorOpen"], v["name"]
        assert s["body"]["low_beam"] is e["lowBeam"], v["name"]
        assert s["body"]["reverse"] is e["reverseGear"], v["name"]
        assert s["body"]["cabin_blower"] is e["cabinBlowerOn"], v["name"]
        assert s["body"]["gear"] == (None if e["gear"] == 255 else P.GEAR_NAMES[e["gear"]]), v["name"]
