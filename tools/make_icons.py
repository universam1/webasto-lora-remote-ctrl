#!/usr/bin/env python3
"""Render the PWA icons from pwa/icons/logo.svg (needs rsvg-convert, from librsvg).

Usage: python3 tools/make_icons.py [outdir]

Writes icon-192.png, icon-512.png, icon-maskable-512.png and favicon.svg.
The maskable icon is the same artwork scaled into the central safe zone
(80 % circle) on a full-bleed background; favicon.svg has rounded corners.
"""
import os
import re
import subprocess
import sys

here = os.path.dirname(os.path.abspath(__file__))
out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(here, '..', 'pwa', 'icons')
src = os.path.join(here, '..', 'pwa', 'icons', 'logo.svg')
os.makedirs(out, exist_ok=True)

svg = open(src, encoding='utf-8').read()
if '<g id="art">' not in svg:
    sys.exit('logo.svg must contain <g id="art"> around the artwork')

# Farthest artwork point from the centre is ~242 px (van corners) of 512; the maskable safe circle
# has radius 205 px, so scale by 0.8 -> ~194 px.
MASK_SCALE = 0.8
maskable = svg.replace('<g id="art">', '<g id="art" transform="translate(256 256) scale(%s) translate(-256 -256)">' % MASK_SCALE)

favicon = svg.replace('<rect id="bg" width="512" height="512"', '<rect id="bg" width="512" height="512" rx="112"')


def render(text, name, size):
    subprocess.run(['rsvg-convert', '-w', str(size), '-h', str(size), '-o', os.path.join(out, name)],
                   input=text.encode('utf-8'), check=True)


render(svg, 'icon-192.png', 192)
render(svg, 'icon-512.png', 512)
render(maskable, 'icon-maskable-512.png', 512)
with open(os.path.join(out, 'favicon.svg'), 'w', encoding='utf-8') as f:
    f.write(favicon)
