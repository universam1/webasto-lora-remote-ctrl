# Receiver dash case (VW T5.2 GP)

3D-printable case for the receiver board (TTGO LoRa32 SX1276 OLED V1.0). It replaces two empty horizontal
switch slots in the VW T5.2 GP dashboard: left 2×1 block, lower row (see `../T5_dashboard.webp`).
USB faces the outer (left) corner.

The source of truth is `receiver_dash_case.py`. The `.FCStd` and `.3mf` files are generated from it and hold no parameters.

## Files

| File | What it is |
| --- | --- |
| `receiver_dash_case.py` | Parametric FreeCAD Part script. Builds `Housing`, `Blende`, `RefBoard` in document `ReceiverDashCase`. |
| `receiver_dash_case.FCStd` | Saved FreeCAD document of the last build (plain shapes, no history). |
| `receiver_housing.3mf` | Print file, housing. Front face down on the bed, centred. |
| `receiver_blende.3mf` | Print file, back cover (Blende). Turned over, flat face down, standoffs up, centred. |

## Rebuild and export

In FreeCAD (Python console or via the FreeCAD MCP `execute_code`):

```python
exec(open("docs/hw/case/receiver_dash_case.py").read())  # path relative to the repo root

import FreeCAD as App, MeshPart
from FreeCAD import Vector as V
out = "docs/hw/case"
doc = App.getDocument("ReceiverDashCase")

def on_bed(shape, flip):                 # print position: centred in x/y, z min = 0
    s = shape.copy()
    if flip:
        s.rotate(V(0, 0, 0), V(1, 0, 0), 180)
    bb = s.BoundBox
    s.translate(V(-(bb.XMin + bb.XMax) / 2, -(bb.YMin + bb.YMax) / 2, -bb.ZMin))
    return s

doc.saveAs(out + "/receiver_dash_case.FCStd")
for n, flip in (("Housing", False), ("Blende", True)):
    MeshPart.meshFromShape(Shape=on_bed(doc.getObject(n).Shape, flip), LinearDeflection=0.02,
                           AngularDeflection=0.1).write(f"{out}/receiver_{n.lower()}.3mf")
```

Use `MeshPart` with a fine deflection. The default mesh export makes the round flex tabs visibly polygonal.

Print files are 3MF only: the housing as modelled, the Blende rotated 180° about x, both centred in x/y with z min = 0. 3MF stores the unit (mm) and the mesh as one closed solid.

Build and check in the FreeCAD GUI (MCP `execute_code`) so the model can be looked at. A headless `freecadcmd` run leaves the `.FCStd` without GUI view data and a `*.FCBak` backup next to it that must not be committed.

## Verify after every change

```python
h, b, r = (doc.getObject(n).Shape for n in ("Housing", "Blende", "RefBoard"))
for s in (h, b, r):
    print(s.isValid(), len(s.Solids))                     # expect True, 1
print(h.common(r).Volume, h.common(b).Volume, b.common(r).Volume)   # expect 0.0 each

import Part
from FreeCAD import Vector as V
c = 0.45   # air around the board; this proves the board can be inserted
probe = Part.makeBox(BW + 2*c, BH + 2*c, WALL_END - ZP, V(XB0 - c, YB0 - c, ZP)).mirror(V(0, 0, 0), V(0, 1, 0))
print(h.common(probe).Volume)                                       # expect 0.0
```

`BW, BH, XB0, YB0, ZP, WALL_END` come from the script namespace (use `ns = {}; exec(..., ns)` and read them from `ns`).

`isValid()` is true for a part in several solids, so check `len(Solids) == 1`. Overlap volumes above 0 mean a collision (board touching a corner arc, lid touching a boss). The probe is a box, so with `c = CLR` its square corner clips the arc by about 0.05 mm³ although the board itself clears it.

Screenshots: the front face is at z = 0, so use the Bottom view for the front and Top for the back.

## Coordinate system

- Front face (cabin side) at z = 0, z grows into the dash.
- Seen from the cabin: x to the right, y down. The layout code is written with y up and `build()` mirrors
  all three shapes about the XZ plane at the end.
- Board origin `XB0, YB0` = lower left board corner in the (unmirrored) layout frame.

## Geometry and where the numbers come from

| Area | Parameters | Source / reason |
| --- | --- | --- |
| Outer contour | `FL_W, FL_H = 66 × 28.2`, `CORNER_R = 6` | Two Printables blanks "VW Transporter T5.2 GP dashboard button" (Simon Jolmers, GPL v2) are 64 × 27.2 together. The case adds 2 mm length, 1 mm width and 2 mm depth (`WALL_END` 12) over the blanks. A print at 66.5 × 28.7 was 0.5 mm too long and too wide, so it is now 66 × 28.2. The corner radius is doubled against the first print because the dash corners are rounder. |
| Front rounding | `FRONT_R = 3` (same as `CORNER_R`) | Rounded (not chamfered) front edge like the original VW / Busschmiede blind cover. |
| Front skin | `SKIN = 1.0` | Only 1 mm in front of OLED and buttons. |
| Walls | `WALL = (FL_H − BH)/2 − CLR = 0.925`, `INNER_R = CORNER_R − WALL = 5.075`, `WALL_END = 12` | One wall thickness all around. The inner plan radius is the outer radius offset inwards, so the wall stays 0.925 mm in the corners (measured 0.93 mm at 70° and 90°). The print at 66.5 × 28.7 was 0.5 mm too large, so the 0.5 mm was split between wall and air (`CLR` 0.6 → 0.475, wall 1.05 → 0.925, per side). The walls end at `WALL_END`, flush with the Blende. The inner front edge follows the outer one (`SKIN_R = FRONT_R - SKIN - 0.1`). |
| Board | `BW, BH = 52 × 25.4`, `PCB_T = 1.6`, `GAP = 0.1`, `OLED_H = 4`, `CLR = 0.475` | Measured from `../TTGO-LoRa32V10.webp` (52 mm ≈ 663 px). No ribs: the back of the PCB has solder joints, so the OLED glass sits against the front skin and carries the board. `CLR` is the air to the long walls. The board sits at `XB0 = −(FL_W/2 − CORNER_R)`, where the inner corner arc starts, so its corners clear the arc by exactly `CLR`. That leaves about 5 mm between the board end and the USB wall, where the plug goes. |
| Board orientation | none | Rotated 180° against the photo so USB is on the left. The firmware display rotation `U8G2_R0` already matches. |
| OLED window | `OLED_WIN_W, OLED_WIN_H = 27 × 12.5`, `MOD_*`, `MOD_CX = 31.8` | Top edge flush with the top of the OLED glass. The lower part of the glass is not active area and stays hidden. `OLED_CY` is derived from the module, so the window follows when `MOD_*` changes. `MOD_CX` puts the window 2 mm further from the buttons. |
| Buttons (RST/PRG) | `BTN_X = 4.5`, `BTN_EDGE = 4.2`, `TAB_R = 2.2`, `SLOT_W = 0.6`, `BEAM_L = 8`, `BEAM_W = 1.4`, `PLUNGER_R = TAB_R`, `PLUNGER_GAP = 0.4` | Round keyhole flex tabs in the front skin: the disc with the plunger hangs on a straight cantilever arm (length `BEAM_L`, pointing towards the OLED window, fixed at its far end). The arm is 1.0 mm thick, so it bends out of the plane and its stress runs along the print layers. Stiffness falls with the cube of `BEAM_L`: lengthen it for softer tabs. Placed symmetric about the board centre line. The plunger is a full-face pad as wide as the disc, so it cannot slip off the button cap. It ends 0.4 mm above the button cap, so the tab does not hold the button down. |
| USB | `USB_Y`, `USB_SLOT_W` | Slot through the left wall at the corner. |
| Blende | `LID_T = 1.2`, `CABLE_W, CABLE_H = 10 × 5` | Inside the walls, flush with `WALL_END`. Small cable opening, no solid block behind the board (the space is for cables). Two M2-ish screws into `BOSS_*` (`BOSS_X` follows the board end), two standoffs hold the board against the front skin. |

## Unverified values

- The case has no clips and no hold in the dash. How it is fixed in the opening is not part of this model.
- Tab stiffness is an estimate, not a measurement: a simple cantilever, `k = 3·E·I/L³` with a 1.4 × 1.0 mm cross section, `L = 8` and PETG (E ≈ 1.2 GPa), gives about 0.8 N per mm of travel.
- The checks so far are numbers (valid solids, no overlaps, the board insertion probe, extent 66.0 × 28.2 × 12.0 mm) and front and back screenshots. No cross-section of the tabs was inspected and this version is not printed.
- Button and USB positions come from a product photo, not from the real board.

Open items: see [ideas](../../ideas.md).

## Printing

- Housing front face down, no supports. Blende flat.
- PETG or ASA. PLA tabs creep or break in a hot dashboard.
