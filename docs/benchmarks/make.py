# Benchmark charts for the README, drawn from measured values (vault notes, 2026-12-06..07). Output: <name>.html per chart.
import os, sys
OUT = sys.argv[1]
SURF, T1, T2, GRID = "#151518", "#f4f4f5", "#a1a1aa", "#2a2a2f" # the app's own colours
STOCK, AUTO, MAX = "#ff9f43", "#6bd6a0", "#f4f4f5"
FONT = "Inter, 'Segoe UI', system-ui, -apple-system, Arial, sans-serif"
W = 760

def page(name, h, body):
    svg = f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{h}" viewBox="0 0 {W} {h}" font-family="{FONT}">' \
          f'<defs><linearGradient id="g" x2="0" y2="1"><stop stop-color="#1d1d21"/><stop offset="1" stop-color="#0c0c0e"/></linearGradient><radialGradient id="a" cx=".15" cy="0" r=".7"><stop stop-color="#6bd6a0" stop-opacity=".13"/><stop offset="1" stop-color="#6bd6a0" stop-opacity="0"/></radialGradient></defs>' \
          f'<rect width="{W}" height="{h}" rx="20" fill="url(#g)"/><rect width="{W}" height="{h}" rx="20" fill="url(#a)"/><rect x=".5" y=".5" width="{W-1}" height="{h-1}" rx="19.5" fill="none" stroke="#fff" stroke-opacity=".1"/>{body}</svg>'
    open(f"{OUT}/{name}.html", "w", encoding="utf-8").write(f'<!doctype html><html><body style="margin:0;background:transparent">{svg}</body></html>')
    open(f"{OUT}/{name}.svg", "w", encoding="utf-8").write(svg)

def t(x, y, s, size=13, col=T2, anchor="start", weight=400):
    return f'<text x="{x}" y="{y}" font-size="{size}" fill="{col}" text-anchor="{anchor}" font-weight="{weight}">{s}</text>'

def legend(x, y, items):
    o, cx = "", x
    for lab, col in items:
        o += f'<circle cx="{cx+5}" cy="{y-4}" r="5" fill="{col}"/>' + t(cx + 16, y, lab, 13, T1)
        cx += 16 + len(lab) * 7.2 + 22
    return o

# 1. Warframe: two panels (temperature, hitches), range marks (min-max of the recorded runs)
rows = [("Stock max clocks", STOCK, (72, 73), (3, 4)), ("Thor Tuner Auto", AUTO, (60, 61), (4, 6)), ("Thor Tuner Max", MAX, (64, 66), (2, 3))]
def panel(x0, x1, y0, lo, hi, ticks, unit, idx, label_fmt):
    o = t(x0, y0 - 14, unit, 13, T2, weight=600)
    sc = lambda v: x0 + (v - lo) / (hi - lo) * (x1 - x0)
    for tk in ticks:
        o += f'<line x1="{sc(tk):.1f}" x2="{sc(tk):.1f}" y1="{y0}" y2="{y0+3*46}" stroke="{GRID}" stroke-width="1"/>' + t(sc(tk), y0 + 3 * 46 + 16, tk, 11, T2, "middle")
    for i, (name, col, *v) in enumerate(rows):
        a, b = v[idx]; y = y0 + 23 + i * 46
        o += f'<line x1="{sc(a):.1f}" x2="{sc(b):.1f}" y1="{y}" y2="{y}" stroke="{col}" stroke-width="6" stroke-linecap="round"/>'
        o += f'<circle cx="{sc(a):.1f}" cy="{y}" r="6" fill="{col}" stroke="{SURF}" stroke-width="2"/><circle cx="{sc(b):.1f}" cy="{y}" r="6" fill="{col}" stroke="{SURF}" stroke-width="2"/>'
        o += t(sc(b) + 12, y + 4, label_fmt(a, b), 12, T1)
    return o
b = t(24, 38, "Warframe (login scene): temperature and stutter by mode", 18, T1, weight=700)
b += t(24, 60, "Each mark spans the runs recorded for that mode. Lower is better on both.", 13)
b += legend(24, 88, [(r[0], r[1]) for r in rows])
for i, r in enumerate(rows): b += t(24, 150 + i * 46 + 4, r[0], 13, T1)
b += panel(170, 430, 127, 55, 80, [55, 60, 65, 70, 75, 80], "Temperature (°C)", 0, lambda a, c: f"{a}-{c} °C")
b += panel(500, 700, 127, 0, 8, [0, 2, 4, 6, 8], "Hitches per minute", 1, lambda a, c: f"{a}-{c}")
b += t(24, 318, "One AYN Thor, 2026-12-06, separate runs of the same scene. Run-to-run noise is up to 4 hitches/min.", 12)
b += t(24, 336, "Stock max clocks = AYN High mode (all clusters pinned at max). Hitch = a frame over 1.5x the target frame time.", 12)
page("warframe", 352, b)

# 2. Lid-closed drain: bars from zero
bars = [("Without sleep saver", STOCK, 300, "~300 mA", "2 s of 180 s asleep"), ("Sleep saver on", AUTO, 35, "35 mA", "3244 of 3256 s asleep")]
b = t(24, 38, "Battery drain with the lid closed, game left open", 18, T1, weight=700)
b += t(24, 60, "Average current draw. Lower is better.", 13)
x0, x1, hi = 200, 610, 300
sc = lambda v: x0 + v / hi * (x1 - x0)
for tk in [0, 100, 200, 300]:
    b += f'<line x1="{sc(tk):.1f}" x2="{sc(tk):.1f}" y1="84" y2="196" stroke="{GRID}"/>' + t(sc(tk), 212, f"{tk} mA", 11, T2, "middle")
for i, (n, col, v, lab, note) in enumerate(bars):
    y = 96 + i * 52
    b += t(24, y + 22, n, 14, T1, weight=600)
    b += f'<path d="M{x0},{y+4} h{sc(v)-x0-4:.1f} a4,4 0 0 1 4,4 v24 a4,4 0 0 1 -4,4 h-{sc(v)-x0-4:.1f} z" fill="{col}"/>'
    b += t(sc(v) + 10, y + 18, lab, 14, T1, weight=700) + t(sc(v) + 10, y + 33, note, 11)
b += t(24, 240, "One AYN Thor with Brawl Stars open. Without: 180 s run. Sleep saver: 54 min run, same game process still open afterwards.", 12)
b += t(24, 258, "Leaving Wi-Fi on during sleep measured 145 mA, which is why the sleep saver turns it off.", 12)
page("sleep", 274, b)

# 3. Background load: dumbbells per run + no-load baseline
runs = [("Run 1", 67, 12), ("Run 2", 31, 11)]
b = t(24, 38, "Stutter with heavy background load, game priority off vs on", 18, T1, weight=700)
b += t(24, 60, "Hitches per minute in the same game with 3 busy background processes. Lower is better.", 13)
b += legend(24, 88, [("Game priority off", STOCK), ("Game priority on", AUTO)])
x0, x1, hi = 110, 680, 70
sc = lambda v: x0 + v / hi * (x1 - x0)
for tk in range(0, 71, 10):
    b += f'<line x1="{sc(tk):.1f}" x2="{sc(tk):.1f}" y1="108" y2="208" stroke="{GRID}"/>' + t(sc(tk), 224, tk, 11, T2, "middle")
b += f'<line x1="{sc(12):.1f}" x2="{sc(12):.1f}" y1="104" y2="210" stroke="{T2}" stroke-dasharray="4 4"/>' + t(sc(12) + 6, 112, "no-load baseline: 12", 11, T2)
for i, (n, off, on) in enumerate(runs):
    y = 140 + i * 44
    b += t(24, y + 4, n, 14, T1, weight=600)
    b += f'<line x1="{sc(on):.1f}" x2="{sc(off):.1f}" y1="{y}" y2="{y}" stroke="#4a4a4a" stroke-width="3"/>'
    b += f'<circle cx="{sc(off):.1f}" cy="{y}" r="7" fill="{STOCK}" stroke="{SURF}" stroke-width="2"/>' + t(sc(off) + 12, y + 4, off, 13, T1, weight=700)
    b += f'<circle cx="{sc(on):.1f}" cy="{y}" r="7" fill="{AUTO}" stroke="{SURF}" stroke-width="2"/>' + t(sc(on) - 12, y + 4, on, 13, T1, "end", 700)
b += t(24, 252, "One AYN Thor. With an idle background both settings measured the same (within noise).", 12)
page("background", 268, b)
print("ok")
