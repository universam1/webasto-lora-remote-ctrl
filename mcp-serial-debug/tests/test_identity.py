from webasto_serial_debug.serial_link import identity_from_line, identity_mismatch

OLD_SENDER = [
    "\x1b[0;32mI (448) cpu_start: App version:      bde4f93-dirty\x1b[0m",
    "  WEBASTO LORA SENDER",
    "  Device ID: SENDER",
    "\x1b[0;32mI (1705) BTDM_INIT: Bluetooth MAC: 30:ae:a4:37:89:f2\x1b[0m",
]
OLD_RECEIVER = [
    "  WEBASTO LORA RECEIVER (Phase D)",
    "\x1b[0;32mI (2243) BTDM_INIT: Bluetooth MAC: 30:ae:a4:37:89:ca\x1b[0m",
]


def feed(lines):
    partial, ident = {}, None
    for ln in lines:
        ident = identity_from_line(ln, partial) or ident
    return ident


def test_id_line():
    i = identity_from_line("[id] role=receiver ble=Webasto-RX-89CA mac=30:AE:A4:37:89:C8 fw=d5f3c94", {})
    assert i == {"role": "receiver", "ble": "Webasto-RX-89CA", "mac": "30:ae:a4:37:89:c8", "fw": "d5f3c94",
                 "source": "[id] line"}
    assert identity_mismatch("receiver", i) is None


def test_old_firmware_banner_and_bt_mac():
    s = feed(OLD_SENDER)
    assert s["role"] == "sender" and s["ble"] == "Webasto-TX-89F2" and s["mac"] == "30:ae:a4:37:89:f0"
    r = feed(OLD_RECEIVER)
    assert r["ble"] == "Webasto-RX-89CA" and r["mac"] == "30:ae:a4:37:89:c8"
    assert identity_mismatch("sender", s) is None
    assert identity_mismatch("receiver", r) is None


def test_swapped_cables_warn():
    # 2026-12-01: the sender board sat on the receiver port after the shunt cable was moved
    w = identity_mismatch("receiver", feed(OLD_SENDER))
    assert w and "IDENTITY MISMATCH" in w and "role=sender" in w
    assert identity_mismatch("sender", feed(OLD_RECEIVER))


def test_bt_mac_without_banner_is_ignored():
    assert feed(["BTDM_INIT: Bluetooth MAC: 30:ae:a4:37:89:f2"]) is None


def test_unknown_alias_never_warns():
    assert identity_mismatch("simulator", feed(OLD_SENDER)) is None
