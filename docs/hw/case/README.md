# Receiver dash case (VW T5.2 GP)

3D-printable case for the receiver board (TTGO LoRa32 SX1276 OLED V1.0). It replaces two empty horizontal
switch slots in the VW T5.2 GP dashboard: left 2×1 block, lower row (see `../T5_dashboard.webp`).
USB faces the outer (left) corner.

The source of truth is `receiver_dash_case.py`. The `.FCStd` and the STLs are generated from it and hold no parameters.

## Files

| File | What it is |
| --- | --- |
| `receiver_dash_case.py` | Parametric FreeCAD Part script. Builds `Housing`, `Blende`, `RefBoard` in document `ReceiverDashCase`. |
| `receiver_dash_case.FCStd` | Saved FreeCAD document of the last build (plain shapes, no history). |
| `receiver_housing.stl` | Print file, housing. |
| `receiver_blende.stl` | Print file, back cover (Blende). |

## Rebuild and export

In FreeCAD (Python console or via the FreeCAD MCP `execute_code`):

```python
exec(open("docs/hw/case/receiver_dash_case.py").read())  # path relative to the repo root

import FreeCAD as App, MeshPart
out = "docs/hw/case"
doc = App.getDocument("ReceiverDashCase")
doc.saveAs(out + "/receiver_dash_case.FCStd")
for n in ("Housing", "Blende"):
    MeshPart.meshFromShape(Shape=doc.getObject(n).Shape, LinearDeflection=0.02,
                           AngularDeflection=0.1).write(f"{out}/receiver_{n.lower()}.stl")
```

Use `MeshPart` with a fine deflection. The default mesh export makes the round flex tabs visibly polygonal.

## Verify after every change

```python
h, b, r = (doc.getObject(n).Shape for n in ("Housing", "Blende", "RefBoard"))
for s in (h, b, r):
    print(s.isValid(), len(s.Solids))                     # expect True, 1
print(h.common(r).Volume, h.common(b).Volume, b.common(r).Volume)   # expect 0.0 each
```

`isValid()` is true for a part in several solids, so check `len(Solids) == 1`. Overlap volumes above 0 mean a collision (lid blocking the clips, board touching a corner fillet).

Screenshots: the front face is at z = 0, so use the Bottom view for the front and Top for the back.

## Coordinate system

- Front face (cabin side) at z = 0, z grows into the dash.
- Seen from the cabin: x to the right, y down. The layout code is written with y up and `build()` mirrors
  all three shapes about the XZ plane at the end.
- Board origin `XB0, YB0` = lower left board corner in the (unmirrored) layout frame.

## Geometry and where the numbers come from

| Area | Parameters | Source / reason |
| --- | --- | --- |
| Outer contour | `FL_W, FL_H = 64 × 27.2`, `CORNER_R = 3` | Two Printables blanks "VW Transporter T5.2 GP dashboard button" (Simon Jolmers, GPL v2): 32 × 27.2 each. |
| Dash opening | `OPEN_W, OPEN_H = 62 × 25.2` | Plug size of the blank (30 × 25.2 per slot). The web between the two dash slots has to be removed. |
| Front rounding | `FRONT_R = 2` | Rounded (not chamfered) front edge like the original VW / Busschmiede blind cover. |
| Front skin | `SKIN = 1.0` | User requirement: only 1 mm in front of OLED and buttons. |
| Side walls | `WALL = 0.8`, `WALL_END = 10` | Outer contour extruded straight back. The walls end at `WALL_END`, flush with the Blende. |
| Snap clips | `CLIP_X, CLIP_T, CLIP_W`, `CLIP_YS = ±8.8`, `HOOK_Z = 12.3`, `END = 13.5`, `HOOK_OUT = 1.0` | Free tongues rooted on the inside of the front skin, independent of the side walls and longer than them. They latch behind the dash frame. Hook level taken from the blank STL (latch at about z 12.2 to 12.7). |
| Board | `BW, BH = 52 × 25.4`, `PCB_T = 1.6`, `GAP = 0.3`, `OLED_H = 4` | Measured from `../TTGO-LoRa32V10.webp` (52 mm ≈ 663 px). |
| Board orientation | none | Rotated 180° against the photo so USB is on the left. The firmware display rotation `U8G2_R0` already matches. |
| OLED window | `OLED_WIN_W, OLED_WIN_H = 27 × 12.5`, `MOD_*` | Top edge flush with the top of the OLED glass. The lower part of the glass is not active area and stays hidden. `OLED_CY` is derived from the module, so the window follows when `MOD_*` changes. |
| Buttons (RST/PRG) | `BTN_X = 4.5`, `BTN_EDGE = 4.2`, `TAB_R = 2.2`, `SLOT_W = 0.5`, `BRIDGE_DEG = 40`, `PLUNGER_R = 0.9` | Round C-shaped flex tabs in the front skin with a plunger. Placed symmetric about the board centre line. |
| USB | `USB_Y`, `USB_SLOT_W` | Slot through the left wall at the corner. |
| Blende | `LID_T = 1.2`, `CABLE_W, CABLE_H = 10 × 5`, `CLIP_FLEX = 1.0` | Inside the walls, flush with `WALL_END`. Small cable opening, no solid block behind the board (the space is for cables). Notches at the clips give them room to flex. Two M2-ish screws into `BOSS_*`, two standoffs press the board onto the front ribs. |

## Unverified values

- The dash frame thickness is not measured. `HOOK_Z`, `END` and `WALL_END` are estimates. With a known thickness `t`: `HOOK_Z ≈ FLANGE_T + t`, `END ≈ HOOK_Z + 1.2`.
- The walls are 64 mm wide over the full depth and the dash opening is 62 mm. This geometry risk is not checked against a print.
- Button and USB positions come from a product photo, not from the real board.

Open items: see [ideas](../../ideas.md).

## Printing

- Housing front face down, no supports. Blende flat.
- PETG or ASA. PLA clips and tabs creep or break in a hot dashboard.
