# Builds docs/logo-dark.svg and docs/logo-light.svg: the app's header mark (bolt in a gradient tile)
# Run from repo root: python docs/make_logo.py tuner-app/assets/InterVariable.woff2 docs   (needs: pip install fonttools brotli)
# plus "Thor Tuner" / "for the AYN Thor" as Inter outlines, so it renders the same without the font.
import sys
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen

font_path, out_dir = sys.argv[1], sys.argv[2]

def text_path(text, wght, opsz, size, x, baseline, tracking=0.0):
    f = instantiateVariableFont(TTFont(font_path), {"wght": wght, "opsz": opsz})
    upm = f["head"].unitsPerEm
    cmap, gs, hmtx = f.getBestCmap(), f.getGlyphSet(), f["hmtx"]
    s = size / upm
    pen = SVGPathPen(gs)
    cx = 0.0
    for ch in text:
        g = cmap[ord(ch)]
        gs[g].draw(TransformPen(pen, (s, 0, 0, -s, x + cx, baseline)))
        cx += hmtx[g][0] * s + tracking * size
    return pen.getCommands(), cx - tracking * size

H = 96
TILE = 80                       # app: 34px tile, 11px radius, 20px icon, 10px gap
R = round(11 / 34 * TILE)
ICON = 20 / 34 * TILE
GAP = 24
tx = TILE + GAP
title, tw = text_path("Thor Tuner", 750, 32, 46, tx, 50, -0.01)
sub, sw = text_path("for the AYN Thor", 500, 20, 22, tx + 1, 82)
W = round(tx + max(tw, sw) + 8)
k = ICON / 24
off = (TILE - ICON) / 2
y0 = (H - TILE) / 2
bolt = "M13 2.5L5.5 13.5h5.5L10 21.5l8.5-11.5h-6z"  # same path as the app's "bolt" icon

def svg(a, ad, ink, fg, dim, glow):
    return f'''<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" role="img" aria-label="Thor Tuner for the AYN Thor">
<defs>
<linearGradient id="g" x1="0.213" y1="0.09" x2="0.787" y2="0.91"><stop offset="0" stop-color="{a}"/><stop offset="1" stop-color="{ad}"/></linearGradient>
<filter id="s" x="-40%" y="-40%" width="180%" height="180%"><feDropShadow dx="0" dy="3" stdDeviation="6" flood-color="{glow[0]}" flood-opacity="{glow[1]}"/></filter>
</defs>
<rect x="0" y="{y0}" width="{TILE}" height="{TILE}" rx="{R}" fill="url(#g)" filter="url(#s)"/>
<path d="{bolt}" fill="{ink}" transform="translate({off:.2f} {y0 + off:.2f}) scale({k:.4f})"/>
<path d="{title}" fill="{fg}"/>
<path d="{sub}" fill="{dim}"/>
</svg>
'''

# dark = app's System theme colours; light = inverted tile so it stays visible on white
open(f"{out_dir}/logo-dark.svg", "w").write(svg("#ffffff", "#5a5a5a", "#000000", "#ffffff", "#9a9a9a", ("#ffffff", 0.18)))
open(f"{out_dir}/logo-light.svg", "w").write(svg("#3a3a3a", "#000000", "#ffffff", "#0a0a0a", "#5c5c5c", ("#000000", 0.25)))
print(W, H)
