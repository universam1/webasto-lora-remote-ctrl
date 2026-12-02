# Receiver dash case (VW T5.2 GP)

3D-printable case for the receiver board (TTGO LoRa32 SX1276 OLED V1.0). It replaces two empty horizontal
switch slots in the VW T5.2 GP dashboard: left 2×1 block, lower row (see `../T5_dashboard.webp`).
USB faces the outer (left) corner.

This file is written for a human or an AI agent who wants to change the case later. The source of truth is
`receiver_dash_case.py`. The `.FCStd` and the STLs are generated from it and hold no parameters.

## Files

| File | What it is |
| --- | --- |
| `receiver_dash_case.py` | Parametric FreeCAD Part script. Builds `Housing`, `Blende`, `RefBoard` in document `ReceiverDashCase`. |
| `receiver_dash_case.FCStd` | Saved FreeCAD document of the last build (plain shapes, no history). |
| `receiver_housing.3mf`, `.stl` | Print file, housing. Front face down on the bed, centred. |
| `receiver_blende.3mf`, `.stl` | Print file, back cover (Blende). Turned over, flat face down, standoffs up, centred. |

## Rebuild and export

In FreeCAD (Python console or via the FreeCAD MCP `execute_code`):

```python
exec(open("/Users/sam/src/gh/webasto-lora-remote-ctrl/docs/hw/case/receiver_dash_case.py").read())

import FreeCAD as App, MeshPart
out = "/Users/sam/src/gh/webasto-lora-remote-ctrl/docs/hw/case"
doc = App.getDocument("ReceiverDashCase")
doc.saveAs(out + "/receiver_dash_case.FCStd")
for n in ("Housing", "Blende"):
    MeshPart.meshFromShape(Shape=doc.getObject(n).Shape, LinearDeflection=0.02,
                           AngularDeflection=0.1).write(f"{out}/receiver_{n.lower()}.stl")
```

Print files are placed on the bed (housing as modelled, Blende rotated 180° about x, both centred in x/y with
z min = 0) and written as `.3mf` and `.stl` from the same mesh. 3MF is the better choice for slicers: it stores units
(mm) explicitly, shares vertices (about 5x smaller than the binary STL here) and checks the mesh as one closed
solid. STL stays as a fallback for tools that do not read 3MF. Both come from one mesh, so the geometry is identical.

Use `MeshPart` with a fine deflection. The default mesh export makes the round flex tabs visibly polygonal.

Without the GUI (what was used for the last rebuild), run the same code as a script with
`/Applications/FreeCAD.app/Contents/Resources/bin/freecadcmd script.py`. Keep that driver script outside the
repo. Two side effects: the saved `.FCStd` has no GUI view data or preview image (it is smaller, but opens fine),
and `saveAs` leaves a `*.FCBak` backup next to it that must not be committed. To get a normal `.FCStd`, run the
rebuild and `saveAs` in the FreeCAD GUI instead. The `execute_code_headless` tool of the FreeCAD MCP needs
`freecadcmd` on the MCP server's path and failed here with "freecadcmd not found".

## Verify after every change

```python
h, b, r = (doc.getObject(n).Shape for n in ("Housing", "Blende", "RefBoard"))
for s in (h, b, r):
    print(s.isValid(), len(s.Solids))                     # expect True, 1
print(h.common(r).Volume, h.common(b).Volume, b.common(r).Volume)   # expect 0.0 each

import Part
from FreeCAD import Vector as V
c = 0.5   # air around the board; this proves the board can be inserted
probe = Part.makeBox(BW + 2*c, BH + 2*c, END - ZP, V(XB0 - c, YB0 - c, ZP)).mirror(V(0, 0, 0), V(0, 1, 0))
print(h.common(probe).Volume)                                       # expect 0.0
```

`BW, BH, XB0, YB0, ZP, END` come from the script namespace (use `ns = {}; exec(..., ns)` and read them from `ns`).

`isValid()` alone is not enough. A part that falls apart into several solids is still "valid", so always check
`len(Solids) == 1`. Overlap volumes > 0 have caught real errors (lid blocking the clips, board touching a corner fillet).

Screenshots: the front face is at z = 0, so use the **Bottom** view to see the front and **Top** for the back.
FreeCAD's "Front" view only shows a thin side.

## Coordinate system

- Front face (cabin side) at z = 0, z grows into the dash.
- Seen from the cabin: x to the right, **y down**. The layout code is written with y up and `build()` mirrors
  all three shapes about the XZ plane at the end. Forgetting this once put the OLED window and buttons upside down.
- Board origin `XB0, YB0` = lower left board corner in the (unmirrored) layout frame.

## Geometry and where the numbers come from

| Area | Parameters | Source / reason |
| --- | --- | --- |
| Outer contour | `FL_W, FL_H = 66.5 × 28.7`, `CORNER_R = 3` | Two Printables blanks "VW Transporter T5.2 GP dashboard button" (Simon Jolmers, GPL v2) are 64 × 27.2 together. The first print came out too small, so +2.5 mm length, +1.5 mm width and +2 mm depth (`WALL_END` 10 → 12). |
| Dash opening | `OPEN_W = 62` | Plug size of the blank (30 per slot). The web between the two dash slots has to be removed. Only the clip position depends on it. |
| Front rounding | `FRONT_R = 3` (same as `CORNER_R`) | Rounded (not chamfered) front edge like the original VW / Busschmiede blind cover. |
| Front skin | `SKIN = 1.0` | User requirement: only 1 mm in front of OLED and buttons. |
| Side walls | `WALL_L = (FL_H − BH)/2 − CLR = 1.05`, `WALL_S = FL_W/2 − CLIP_X − 0.4 = 2.05`, `WALL_END = 12` | Outer contour extruded straight back. Long walls are as thick as the board clearance `CLR = 0.6` allows, short walls as thick as the clips allow (0.4 mm gap to the clip). The walls end at `WALL_END`, flush with the Blende. The inner edges follow the outer radii with constant wall thickness (`INNER_R = CORNER_R - WALL_L`, `SKIN_R = FRONT_R - SKIN - 0.1`); measured 1.0 mm in the front/wall corner. |
| Snap clips | `CLIP_X, CLIP_T, CLIP_W`, `CLIP_YS = ±8.8`, `HOOK_Z = 12.3`, `END = 13.5`, `HOOK_OUT = 1.0` | Free tongues rooted on the inside of the front skin, **independent of the side walls** and longer than them. They latch behind the dash frame. Hook level taken from the blank STL (latch at about z 12.2–12.7). |
| Board | `BW, BH = 52 × 25.4`, `PCB_T = 1.6`, `GAP = 0.1`, `OLED_H = 4`, `CLR = 0.6` | Measured from `../TTGO-LoRa32V10.webp` (52 mm ≈ 663 px). There are no ribs any more (solder joints): the OLED glass sits against the front skin and carries the board. `CLR` is the air around the board in y; in x the board is 1.0 mm from the clips. |
| Board orientation | — | Rotated 180° against the photo so USB is on the left. **Display rotation in firmware (`U8G2_R0`) is already correct, do not change it.** |
| OLED window | `OLED_WIN_W, OLED_WIN_H = 27 × 12.5`, `MOD_*` | Top edge flush with the top of the OLED glass. The lower part of the glass is not active area and stays hidden. `OLED_CY` is derived from the module, so the window follows when `MOD_*` changes. `MOD_CX = 31.8` (was 29.8): window moved 2 mm away from the buttons after the first print. |
| Buttons (RST/PRG) | `BTN_X = 4.5`, `BTN_EDGE = 4.2`, `TAB_R = 2.2`, `SLOT_W = 0.6`, `BEAM_L = 8`, `BEAM_W = 1.4`, `PLUNGER_R = 0.9`, `PLUNGER_GAP = 0.4` | Round keyhole flex tabs in the front skin: the disc with the plunger hangs on a straight cantilever arm (length `BEAM_L`, pointing towards the OLED window, fixed at its far end). The arm is 1.0 mm thick, so it bends out of the plane and its stress runs along the print layers. Placed symmetric about the board centre line. The plunger ends 0.4 mm above the button cap, so the tab does not hold the button down. |
| USB | `USB_Y`, `USB_SLOT_W` | Slot through the left wall at the corner. |
| Blende | `LID_T = 1.2`, `CABLE_W, CABLE_H = 10 × 5`, `CLIP_FLEX = 1.0` | Inside the walls, flush with `WALL_END`. Small cable opening. Notches at the clips give them room to flex. Two M2-ish screws into `BOSS_*` (`BOSS_X` follows the board end), two standoffs hold the board against the front skin. |

## Design decisions (from the user, keep them)

- No solid block behind the board: the space is for cables.
- Flex tabs small and round, not large rectangular ones. The arm length sets the stiffness (about 1/L³): lengthen `BEAM_L` for softer, shorten for stiffer.
- Front edge rounded like the T5.2 original, not chamfered.
- Side walls follow the outer contour; the Blende sits flush with their ends.
- Clips stand free of the side walls, are longer than the walls and latch into the dash frame.
- Back closed by a Blende with only a small cable opening.
- No ribs for the board: there are solder joints on the back of the PCB where the ribs stood. The OLED glass rests on the
  front skin instead.
- Walls as strong as possible: long walls are limited by the board clearance, short walls by the clips. Do not thin
  them again to gain room unless the board changes.
- The display window sits 2 mm further from the buttons (`MOD_CX = 31.8`).
- The button tabs hang on a long straight arm (keyhole shape) so that they are soft. Stiffness falls with the cube
  of `BEAM_L`.

## Open points / estimates

- **Dash frame thickness is not measured.** `HOOK_Z`, `END` and `WALL_END` are estimates. If the real thickness
  `t` is known: `HOOK_Z ≈ FLANGE_T + t`, `END ≈ HOOK_Z + 1.2`.
- The walls are 66.5 mm wide over the full depth, the dash opening is about 62 mm. Check that the walls sit in front
  of / around the opening as intended before a full print.
- The housing is now 12 mm deep, but `HOOK_Z = 12.3` and `END = 13.5` stayed where they were, because the hook level
  is set by the dash frame and not by the housing. The clips reach only 1.5 mm past the wall ends. If the clips latch
  too late or too early on the real dash, move `HOOK_Z` and `END`.
- Fit check in the script: the board outline grown by 0.5 mm, swept from `ZP` to `END`, has 0 overlap with the Housing.
- **Tab stiffness is a rough estimate, not a measurement.** A simple cantilever, `k = 3·E·I/L³` with 1.4 × 1.0 mm
  cross section, `L = 8` and PETG (E ≈ 1.2 GPa), gives about 0.8 N per mm of travel. Printed parts differ a lot.
  Adjust `BEAM_L` and `BEAM_W` after the first print.
- Verified only by numbers (valid solids, no overlaps, board insertion probe, wall thickness 0.99–1.06 mm in the
  front/wall corner and the long wall) and by front and back screenshots. No cross-section of the tabs or clips was
  looked at, and nothing has been printed in this version.
- Button and USB positions come from a product photo. Check them against the real board.
- Test print suggestion: print only up to z ≈ 14 mm first to check clips and fit.

## Printing

- Housing front face down, no supports. Blende flat.
- PETG or ASA. PLA clips and tabs creep or break in a hot dashboard.
