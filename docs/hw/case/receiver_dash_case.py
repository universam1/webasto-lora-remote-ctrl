"""Parametric dash case for the receiver (TTGO LoRa32 V1.0) in two VW T5.2 GP switch slots.

Run inside FreeCAD (exec(open(path).read())). All values in mm.
Front face at z = 0, z grows into the dash. x right, y down (seen from the cabin).
The layout is built with y up and mirrored about the XZ plane at the end of build().

Parts
- Housing:  front contour 66.5 x 28.7 (the 64 x 27.2 blank was too small) extruded back to z = WALL_END = 12,
            rounded front edge, 1 mm front skin. Long walls are as thick as the board clearance allows, short
            walls as thick as the clips allow. Snap clips stand free inside the short walls, rooted on the skin,
            reach to z = END and catch behind the dash frame at z = HOOK_Z (set by the dash, not by the depth).
            No ribs: the board rests with the OLED glass against the front skin.
- Blende:   lid inside the walls, flush with the wall ends, small cable opening, two screws.
- RefBoard: dummy of the TTGO board, only for fit checks.

Sources
- Flange 32 x 27.2 x 4, plug 30 x 25.2 per slot, hook level: measured from the Printables STL "T5.1 dashboard 19mm".
- Board 52 x 25.4 and feature positions: measured from docs/hw/TTGO-LoRa32V10.webp (52 mm = 663 px),
  rotated by 180 degrees so that USB sits on the left. The OLED then needs U8G2_R2 in lib/common/oled_ui.cpp.
- OLED module position (MOD_CX) corrected by +2 mm after a fit check on the real board.
"""
import FreeCAD as App
import Part
from FreeCAD import Vector as V

# --- outer contour (grown from the 64 x 27.2 blank) and dash facts ---
FL_W, FL_H, FLANGE_T = 66.5, 28.7, 4.0
OPEN_W = 62.0
SKIN = 1.0
FRONT_R, CORNER_R = 3.0, 3.0
WALL_END = 12.0
END = 13.5
HOOK_Z = 12.3

# --- board, rotated 180 deg: USB left, origin lower left corner ---
BW, BH, PCB_T = 52.0, 25.4, 1.6
CLR = 0.6
GAP, OLED_H = 0.1, 4.0
OLED_WIN_W, OLED_WIN_H = 27.0, 12.5
MOD_CX, MOD_CY, MOD_W, MOD_H = 31.8, 13.5, 30.4, 17.4
OLED_CX = MOD_CX
OLED_CY = MOD_CY + MOD_H / 2 - OLED_WIN_H / 2
BTN_X, BTN_EDGE = 4.5, 4.2
BTN_POS = ((BTN_X, BTN_EDGE), (BTN_X, BH - BTN_EDGE))
BTN_H = 2.5
USB_Y, USB_SLOT_W = 12.3, 10.5

# --- round button tabs ---
TAB_R, SLOT_W, PLUNGER_R, PLUNGER_GAP = 2.2, 0.6, 0.9, 0.4
BEAM_L, BEAM_W = 8.0, 1.4

# --- snap clips: free tongues rooted on the front skin, inside the short walls ---
CLIP_X, CLIP_T, CLIP_W = OPEN_W / 2 - 0.2, 0.8, 5.0
HOOK_OUT, CLIP_FLEX = 1.0, 1.0
CLIP_YS = (-8.8, 8.8)
CABLE_W, CABLE_H = 10.0, 5.0

# --- walls: as thick as the board and the clips allow ---
WALL_L = FL_H / 2 - BH / 2 - CLR
WALL_S = FL_W / 2 - CLIP_X - 0.4
INNER_R = CORNER_R - WALL_L
SKIN_R = FRONT_R - SKIN - 0.1

ZP = SKIN + GAP + OLED_H
PCB_BACK = ZP + PCB_T
LID_T = 1.2
LID_Z0 = WALL_END - LID_T
XB0 = -CLIP_X + CLIP_T + CLIP_FLEX
YB0 = -BH / 2
BOSS_R, SCREW_R = 2.0, 0.85
BOSS_X, BOSS_Y = XB0 + BW + CLR + BOSS_R, 8.0


def box(x0, x1, y0, y1, z0, z1):
    return Part.makeBox(x1 - x0, y1 - y0, z1 - z0, V(x0, y0, z0))


def rounded_box(hx, hy, r, z0, z1):
    b = box(-hx, hx, -hy, hy, z0, z1)
    return b.makeFillet(r, [e for e in b.Edges if abs(e.Vertexes[0].Z - e.Vertexes[-1].Z) > 1e-6])


def retention_clips():
    clips = []
    for sx in (-1, 1):
        xo = sx * CLIP_X
        xa, xb = sorted((xo, xo - sx * CLIP_T))
        for yc in CLIP_YS:
            y0 = yc - CLIP_W / 2
            clips.append(box(xa, xb, y0, y0 + CLIP_W, SKIN - 0.02, END))
            pts = [V(xo - sx * 0.2, 0, HOOK_Z), V(xo + sx * HOOK_OUT, 0, HOOK_Z), V(xo, 0, END), V(xo - sx * 0.2, 0, END)]
            f = Part.Face(Part.makePolygon(pts + [pts[0]]))
            clips.append(f.extrude(V(0, CLIP_W, 0)).translated(V(0, y0, 0)))
    return clips


def round_tab(body, bx, by):
    h = SKIN + 1.02
    hw = BEAM_W / 2
    tab = Part.makeCylinder(TAB_R, h, V(bx, by, -1)).fuse(box(bx, bx + BEAM_L, by - hw, by + hw, -1, SKIN + 0.02))
    out = Part.makeCylinder(TAB_R + SLOT_W, h, V(bx, by, -1)).fuse(
        box(bx, bx + BEAM_L, by - hw - SLOT_W, by + hw + SLOT_W, -1, SKIN + 0.02))
    body = body.cut(out.cut(tab))
    return body.fuse(Part.makeCylinder(PLUNGER_R, ZP - BTN_H - PLUNGER_GAP - SKIN + 0.02, V(bx, by, SKIN - 0.02)))


def build():
    cx, cy = XB0 + OLED_CX, YB0 + OLED_CY
    uy = YB0 + USB_Y
    iw, ih = FL_W / 2 - WALL_S, FL_H / 2 - WALL_L

    shell = box(-FL_W / 2, FL_W / 2, -FL_H / 2, FL_H / 2, 0, WALL_END)
    shell = shell.makeFillet(CORNER_R, [e for e in shell.Edges if abs(e.Vertexes[0].Z - e.Vertexes[-1].Z) > 1e-6])
    shell = shell.makeFillet(FRONT_R, [e for e in shell.Edges if all(abs(v.Z) < 1e-6 for v in e.Vertexes)])
    cavity = rounded_box(iw, ih, INNER_R, SKIN, END + 1)
    cavity = cavity.makeFillet(SKIN_R, [e for e in cavity.Edges if all(abs(v.Z - SKIN) < 1e-6 for v in e.Vertexes)])
    body = shell.cut(cavity)

    for sy in (BOSS_Y, -BOSS_Y):
        body = body.fuse(Part.makeCylinder(BOSS_R, LID_Z0 - SKIN + 0.02, V(BOSS_X, sy, SKIN - 0.02)))
        body = body.cut(Part.makeCylinder(SCREW_R, 6.0, V(BOSS_X, sy, LID_Z0 - 6.0)))

    body = body.cut(box(cx - OLED_WIN_W / 2, cx + OLED_WIN_W / 2, cy - OLED_WIN_H / 2, cy + OLED_WIN_H / 2, -1, SKIN + 0.01))
    for bx, by in BTN_POS:
        body = round_tab(body, XB0 + bx, YB0 + by)
    body = body.cut(box(-FL_W / 2 - 1, -iw + 0.05, uy - USB_SLOT_W / 2, uy + USB_SLOT_W / 2, SKIN, WALL_END + 1))

    for c in retention_clips():
        body = body.fuse(c)

    lx, ly = iw - 0.15, ih - 0.15
    blende = rounded_box(lx, ly, INNER_R - 0.15, LID_Z0, WALL_END)
    blende = blende.cut(box(-CABLE_W / 2, CABLE_W / 2, -CABLE_H / 2, CABLE_H / 2, LID_Z0 - 1, WALL_END + 1))
    for sx in (-1, 1):
        xa, xb = sorted((sx * (CLIP_X - CLIP_T - CLIP_FLEX), sx * (FL_W / 2)))
        for yc in CLIP_YS:
            blende = blende.cut(box(xa, xb, yc - CLIP_W / 2 - 0.3, yc + CLIP_W / 2 + 0.3, LID_Z0 - 1, WALL_END + 1))
    for sy in (BOSS_Y, -BOSS_Y):
        blende = blende.cut(Part.makeCylinder(1.2, LID_T + 2, V(BOSS_X, sy, LID_Z0 - 1)))
    for py in (YB0 + 3, YB0 + BH - 3):
        blende = blende.fuse(Part.makeCylinder(1.5, LID_Z0 - PCB_BACK - 0.1, V(XB0 + BW - 3, py, PCB_BACK + 0.1)))

    board = box(XB0, XB0 + BW, YB0, YB0 + BH, ZP, PCB_BACK)
    board = board.fuse(box(XB0 + MOD_CX - MOD_W / 2, XB0 + MOD_CX + MOD_W / 2,
                           YB0 + MOD_CY - MOD_H / 2, YB0 + MOD_CY + MOD_H / 2, SKIN + GAP, ZP))
    for bx, by in BTN_POS:
        board = board.fuse(box(XB0 + bx - 2, XB0 + bx + 2, YB0 + by - 2, YB0 + by + 2, ZP - BTN_H, ZP))
    board = board.fuse(box(XB0 - 0.5, XB0 + 6.5, uy - 3.75, uy + 3.75, ZP - 2.8, ZP))
    return tuple(sh.mirror(V(0, 0, 0), V(0, 1, 0)) for sh in (body, blende, board))


def make(doc_name="ReceiverDashCase"):
    try:
        App.closeDocument(doc_name)
    except Exception:
        pass
    doc = App.newDocument(doc_name)
    for name, shp in zip(("Housing", "Blende", "RefBoard"), build()):
        doc.addObject("Part::Feature", name).Shape = shp
    doc.recompute()
    return doc


make()
