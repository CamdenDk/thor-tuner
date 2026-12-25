# Benchmark pictures for the README, in the app's look, from measured values (2026-12-06 and 07, one AYN Thor).
# python docs/benchmarks/make.py <work folder>   Needs Chrome and Pillow. Give a changed picture a new name: browsers keep the old one.
import math, os, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
from PIL import Image
HERE = os.path.dirname(os.path.abspath(__file__)).replace("\\", "/"); TMP = os.path.abspath(sys.argv[1]).replace("\\", "/")
CHROME = os.environ.get("CHROME", "C:/Program Files/Google/Chrome/Application/chrome.exe")
FONT = "file:///" + HERE.replace("docs/benchmarks", "tuner-app/assets/InterVariable.woff2").replace(" ", "%20")
OFF, ON, MAX = "#ffa94d", "#6bd6a0", "#f4f4f5" # stock / off, Thor Tuner, Thor Tuner Max
CSS = """@font-face{font-family:Inter;src:url(%s);font-weight:100 900}*{box-sizing:border-box;margin:0}
body{font-family:Inter;color:#f4f4f5;letter-spacing:-.01em;-webkit-font-smoothing:antialiased}
.stage{position:relative;width:1000px;border-radius:26px;padding:28px;background:radial-gradient(60%% 90%% at 12%% 0,rgba(107,214,160,.13),transparent 70%%),radial-gradient(60%% 80%% at 92%% 0,rgba(255,255,255,.07),transparent 70%%),linear-gradient(180deg,#17171a,#0a0a0c);box-shadow:inset 0 1px 0 rgba(255,255,255,.14),inset 0 0 0 1px rgba(255,255,255,.06)}
.top{display:flex;align-items:center;gap:16px;margin-bottom:22px}.ic{width:54px;height:54px;border-radius:16px;display:grid;place-items:center;background:linear-gradient(180deg,#36363c,#18181b);box-shadow:inset 0 1px 0 rgba(255,255,255,.22),0 8px 16px -6px #000}.ic svg{width:27px}
h1{font-size:25px;font-weight:750;letter-spacing:-.03em}.top p{font-size:14.5px;color:#a1a1aa;margin-top:4px}.big{margin-left:auto;text-align:right;font-size:38px;line-height:1;font-weight:760;letter-spacing:-.04em;color:#6bd6a0;text-shadow:0 0 26px rgba(107,214,160,.5)}.big small{display:block;margin-top:6px;font-size:13.5px;letter-spacing:-.01em;font-weight:600;color:#f4f4f5;text-shadow:none}
.row{display:grid;gap:16px}.card{position:relative;border-radius:22px;padding:20px 22px;background:linear-gradient(180deg,#232327,#111113);box-shadow:inset 0 1px 0 rgba(255,255,255,.14),inset 0 0 0 1px rgba(255,255,255,.04),0 14px 24px -12px #000}.card.on{background:radial-gradient(100%% 90%% at 0 0,rgba(107,214,160,.17),transparent 70%%),linear-gradient(180deg,#232327,#111113)}
h2{display:flex;align-items:center;gap:10px;font-size:16.5px;font-weight:680}h2:before{content:"";width:5px;height:17px;border-radius:3px;background:var(--c);box-shadow:0 0 12px var(--c)}h2 em{margin-left:auto;font-style:normal;font-size:12.5px;font-weight:600;color:#a1a1aa}
.ring{position:relative;width:204px;margin:12px auto 0}.ring svg{display:block}.ring div{position:absolute;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center}.ring b{font-size:40px;font-weight:760;letter-spacing:-.045em;color:var(--c);text-shadow:0 0 24px var(--g)}.ring span{font-size:13px;color:#a1a1aa;margin-top:2px}
.kv{display:flex;justify-content:space-between;align-items:baseline;padding-top:13px;border-top:1px solid rgba(255,255,255,.08);font-size:14px;color:#a1a1aa}.kv b{font-size:20px;font-weight:740;color:#f4f4f5}
.line{display:grid;grid-template-columns:150px 1fr 118px;gap:18px;align-items:center;padding:15px 0 0}.line>span{font-size:15px;font-weight:600}.line>span small{display:block;font-size:12.5px;font-weight:450;color:#a1a1aa;margin-top:3px}.line>b{font-size:29px;font-weight:760;letter-spacing:-.04em;color:var(--c);text-shadow:0 0 22px var(--g);text-align:right}.line>b small{font-size:14px;font-weight:600;color:#a1a1aa;letter-spacing:0;text-shadow:none}
.well{position:relative;height:26px;border-radius:13px;background:#060607;box-shadow:inset 0 2px 5px #000,inset 0 -1px 0 rgba(255,255,255,.08)}.well i{position:absolute;left:4px;top:4px;bottom:4px;border-radius:9px;background:linear-gradient(180deg,color-mix(in srgb,var(--c) 80%%,#fff),var(--c));box-shadow:0 0 18px var(--g)}.well u{position:absolute;top:-6px;bottom:-6px;width:2px;border-radius:1px;background:#f4f4f5;opacity:.75}
.foot{margin-top:18px;font-size:13px;line-height:1.5;color:#8e8e97}
""" % FONT
ico = lambda d: f'<svg viewBox="0 0 24 24" fill="none" stroke="#fff" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">{d}</svg>'
var = lambda c: f"--c:{c};--g:{c}77"
def head(i, t, s, big, sub): return f'<div class="top"><div class="ic">{ico(i)}</div><div><h1>{t}</h1><p>{s}</p></div><div class="big">{big}<small>{sub}</small></div></div>'
def ring(frac, c): # the app's gauge: 270 degrees, open at the bottom
    r, L = 86, 2 * math.pi * 86
    a = lambda w, col, f, o=1: f'<circle cx="102" cy="102" r="{r}" fill="none" stroke="{col}" stroke-width="{w}" stroke-linecap="round" stroke-opacity="{o}" stroke-dasharray="{L*.75*f:.1f} {L:.1f}" transform="rotate(135 102 102)"/>'
    return f'<svg width="204" height="184" viewBox="0 0 204 184">{a(13, "#2a2a2f", 1)}{a(22, c, frac, .14)}{a(13, c, frac)}</svg>'
def temp(name, note, lo, hi, hitch, c, on): # ring = middle of the recorded range on the 85 C limit's scale
    return f'<div class="card {"on" if on else ""}" style="{var(c)}"><h2>{name}<em>{note}</em></h2><div class="ring">{ring((lo+hi)/2/85, c)}<div><b>{lo}-{hi}°</b><span>limit 85°</span></div></div><div class="kv">Hitches a minute<b>{hitch}</b></div></div>'
def bar(name, note, v, top, val, unit, c, mark=None):
    u = f'<u style="left:calc(4px + (100% - 8px)*{mark/top:.4f})"></u>' if mark else ""
    return f'<div class="line" style="{var(c)}"><span>{name}<small>{note}</small></span><div class="well"><i style="width:calc((100% - 8px)*{v/top:.4f})"></i>{u}</div><b>{val}<small> {unit}</small></b></div>'
G3 = 'style="grid-template-columns:repeat(3,1fr)"'; G2 = 'style="grid-template-columns:1fr 1fr"'
PICS = {
"temperature": head('<path d="M14 14.8V5a2 2 0 0 0-4 0v9.8a4 4 0 1 0 4 0z"/>', "Cooler in games", "Warframe, login scene. Lower is better.", "12 °C", "cooler on Auto")
  + f'<div class="row" {G3}>' + temp("Stock", "max clocks", 72, 73, "3-4", OFF, 0) + temp("Thor Tuner", "Auto", 60, 61, "4-6", ON, 1) + temp("Thor Tuner", "Max", 64, 66, "2-3", MAX, 0)
  + '</div><p class="foot">Lowest and highest of separate runs, 6 December 2026. Hitches vary by up to 4 a minute between runs. Stock = AYN High mode. Hitch = a frame over 1.5x the target frame time.</p>',
"lid-closed": head('<path d="M20.5 14.5A8.5 8.5 0 1 1 9.5 3.5a7 7 0 0 0 11 11z"/>', "Real sleep", "Average draw with the lid closed and a game left open. Lower is better.", "8x", "less drain")
  + f'<div class="card on" style="{var(ON)};padding-bottom:24px"><h2>Battery draw</h2>' + bar("No sleep saver", "asleep 2 of 180 s", 300, 300, "~300", "mA", OFF) + bar("Sleep saver", "asleep 3244 of 3256 s", 35, 300, "35", "mA", ON)
  + '</div><p class="foot">Brawl Stars open. No sleep saver: 180 s run. With it: 54 min run, with the same game still open afterwards.</p>',
"background-load": head('<path d="M12 3l9 5-9 5-9-5 9-5zM3 13l9 5 9-5"/>', "Smooth with busy apps", "Hitches a minute with 3 busy background processes. Lower is better.", "3-5x", "fewer hitches")
  + f'<div class="row" {G2}>' + "".join(f'<div class="card on" style="{var(ON)};padding-bottom:24px"><h2>Run {n}</h2>' + bar("Off", "game priority", a, 70, a, "", OFF, 12).replace('class="line" style="', 'class="line" style="grid-template-columns:92px 1fr 48px;gap:14px;') + bar("On", "game priority", b, 70, b, "", ON, 12).replace('class="line" style="', 'class="line" style="grid-template-columns:92px 1fr 48px;gap:14px;') + "</div>" for n, a, b in ((1, 67, 12), (2, 31, 11)))
  + '</div><p class="foot">White line: 12 a minute, the same game with nothing in the background. With an idle background, both settings measured the same.</p>'}
def draw(kv):
    n, h = kv; f = f"{TMP}/{n}.html"; open(f, "w", encoding="utf8").write(f'<!doctype html><meta charset=utf8><style>{CSS}</style><body><div class="stage">{h}</div>')
    subprocess.run([CHROME, "--headless=new", "--disable-gpu", "--allow-file-access-from-files", f"--user-data-dir={TMP}/c_{n}", "--force-device-scale-factor=2", "--hide-scrollbars", "--default-background-color=00000000", "--window-size=1000,800", "--virtual-time-budget=3000", f"--screenshot={TMP}/{n}.png", "file:///" + f], capture_output=True)
    m = Image.open(f"{TMP}/{n}.png").convert("RGBA"); m = m.crop(m.getbbox()); m.save(f"{HERE}/{n}.png", optimize=True); return n, m.size
with ThreadPoolExecutor(3) as ex: print(*ex.map(draw, PICS.items()))
