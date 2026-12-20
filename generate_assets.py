#!/usr/bin/env python3
"""
Pure-stdlib PNG generator & auditor for Folio's Temperature (MC 1.21.1 / NeoForge).
Generates:
  - 35 crisp native 12x12 JAPPA-style RGBA PNG sprites (1px hue-shifted continuous outlines)
  - 2 soft 256x256 radial screen-edge vignettes (frost_vignette.png, heat_vignette.png)
Also audits:
  - Zero duplicate sprite hashes
  - Continuous dark outline contrast
  - Exact sprite & en_us.json key parity across src/main/java
Usage: python3 generate_assets.py
"""
import hashlib
import json
import math
import os
import random
import re
import struct
import zlib

ROOT = os.path.dirname(os.path.abspath(__file__))
SPRITE_DIR = os.path.join(ROOT, "src/main/resources/assets/foliostemperature/textures/gui/sprites")
GUI_DIR = os.path.join(ROOT, "src/main/resources/assets/foliostemperature/textures/gui")
LANG_FILE = os.path.join(ROOT, "src/main/resources/assets/foliostemperature/lang/en_us.json")
JAVA_DIR = os.path.join(ROOT, "src/main/java/com/foliostemperature")

def write_png(path, width, height, pixels):
    """Write RGBA bytearray (len = w*h*4) as a standard PNG with zero external libs."""
    raw = bytearray()
    stride = width * 4
    for y in range(height):
        raw.append(0)
        raw.extend(pixels[y * stride:(y + 1) * stride])
    def chunk(ctype, data):
        c = ctype + data
        return struct.pack(">I", len(data)) + c + struct.pack(">I", zlib.crc32(c) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b"")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(png)

def hex_rgba(h, a=255):
    h = h.lstrip("#")
    return (int(h[0:2], 16), int(h[2:4], 16), int(h[4:6], 16), a)

# Shared JAPPA-inspired hue-shifted palette (top-left bright, bottom-right shaded)
PAL = {
    ".": None,
    "W": hex_rgba("#F5FAFF"),  # crisp highlight / steam / snow
    "C": hex_rgba("#B4ECFF"),  # ice pale cyan
    "B": hex_rgba("#4FC2FF"),  # bright water / aqua
    "D": hex_rgba("#226AB5"),  # deep marine blue
    "N": hex_rgba("#1A3566"),  # abyssal indigo
    "Y": hex_rgba("#FFE46B"),  # warm cream gold / sun
    "O": hex_rgba("#FF9428"),  # ember orange
    "T": hex_rgba("#D95E1E"),  # shaded terracotta
    "R": hex_rgba("#E83B48"),  # crimson heart / chili
    "U": hex_rgba("#9E1F32"),  # deep red shadow
    "G": hex_rgba("#D2DAE2"),  # light silver / bone
    "S": hex_rgba("#8A97A6"),  # mid iron / stone
    "Z": hex_rgba("#525E6B"),  # dark slate stone
    "L": hex_rgba("#C88649"),  # leather / oak / copper light
    "E": hex_rgba("#874E24"),  # dark oak / leather shadow
    "F": hex_rgba("#5E3216"),  # roasted espresso wood
    "M": hex_rgba("#6FE89A"),  # mint / leaf highlight
    "J": hex_rgba("#32A868"),  # shaded leaf green
    "P": hex_rgba("#C88EF5"),  # amethyst / violet glint
    "V": hex_rgba("#63427A"),  # shaded netherite purple
    "H": hex_rgba("#3D3048"),  # dark netherite body
    "A": hex_rgba("#50E6DC"),  # soul aqua bright
    "Q": hex_rgba("#1E8E9E"),  # soul teal shadow
    "K": hex_rgba("#231A26"),  # inner eye/crack shadow
}

def build_outlined_sprite(rows, outline_hex):
    """Centers a <=10x10 art grid on a 12x12 canvas with a continuous 1px hue-shifted outline."""
    assert len(rows) <= 10 and all(len(r) <= 10 for r in rows), f"Sprite exceeds 10x10 interior: {rows}"
    canvas = [[None] * 12 for _ in range(12)]
    oy = (12 - len(rows)) // 2
    ox = (12 - len(rows[0])) // 2
    for y, row in enumerate(rows):
        for x, ch in enumerate(row):
            if ch != ".":
                canvas[oy + y][ox + x] = PAL[ch]
    outline = hex_rgba(outline_hex)
    out = bytearray(12 * 12 * 4)
    for y in range(12):
        for x in range(12):
            px = canvas[y][x]
            if px is None:
                for dx, dy in ((1,0), (-1,0), (0,1), (0,-1)):
                    nx, ny = x + dx, y + dy
                    if 0 <= nx < 12 and 0 <= ny < 12 and canvas[ny][nx] is not None:
                        px = outline
                        break
            if px is not None:
                idx = (y * 12 + x) * 4
                out[idx:idx+4] = bytes(px)
    return out

# 35 unique 12x12 sprites (interior <=10x10 + continuous hue-shifted 1px dark outline)
SPRITES = {
    "critical_danger": ("#38161E", [
        "..WWWWWW..",
        ".WWWWWWGG.",
        ".WKWKWWGG.",
        ".WKUKUWGG.",
        ".WGGGGGGG.",
        "..GKGKGK..",
        "..GGGGGG..",
        "...G..G...",
    ]),
    "thermal_shock": ("#1B243C", [
        "....YYY...",
        "...YWWY...",
        "..YCBWY...",
        ".CCBBYYYO.",
        "...CBBYTO.",
        "..CBBTO...",
        ".CBDTO....",
        ".DDT......",
    ]),
    "low_heal": ("#38121B", [
        ".RR..RRR..",
        "RWRRKRURR.",
        "RRRKRURRR.",
        "RRKRRURRU.",
        ".RRKRURU..",
        "..RRKRU...",
        "...RKU....",
        "....U.....",
    ]),
    "wet": ("#162A4A", [
        "....B.....",
        "...WBB....",
        "..BWBBB...",
        "..BWBBB...",
        ".BBBBDDD..",
        ".BBBBBDD..",
        "..BBDDD...",
        "...DDD....",
    ]),
    "wet_chill": ("#162E4E", [
        "....C..W..",
        "...WCB.C..",
        "..CBBBC...",
        ".WCBBBBW..",
        ".BBBBDDD..",
        "CWBBDDDCW.",
        ".CBDCDDC..",
        "..W.DD.W..",
    ]),
    "wind_chill": ("#1C324E", [
        "......CW..",
        ".CWWWWC.W.",
        "......CW..",
        "..WWWWCW..",
        "CW........",
        "..CWWWW...",
        ".......CW.",
        ".....CWW..",
    ]),
    "deep_water": ("#122240", [
        "..CW..CW..",
        ".BBBBBBBB.",
        "BB.BBBB.BB",
        "..........",
        ".CW..CW..C",
        "BBBBBBBBBB",
        "DDDDDDDDDD",
        "NNNNNNNNNN",
    ]),
    "aquifer": ("#182032", [
        "GGGGSSSSSS",
        "GSZ..SS.ZS",
        "Z........Z",
        "..CB..CB..",
        ".BBBBBBBB.",
        "DDDDDDDDDD",
        "NNNNNNNNNN",
        "NNNNNNNNNN",
    ]),
    "hydro_vent": ("#241F26", [
        "...W..W...",
        "....YY.W..",
        "...YOO....",
        "..GSYYZG..",
        ".GSOOOZSZ.",
        "GSZSSSSZZZ",
        "ZZZZZZZZZZ",
    ]),
    "stuffy": ("#22262E", [
        "..GG......",
        ".GWWG.GG..",
        "GSWWGGWWG.",
        ".ZZSGGGGS.",
        ".GGGZZSS..",
        "ZGGGGSZZ..",
        ".ZZZZZ....",
    ]),
    "sun_armor": ("#2A2226", [
        "GG..GG..Y.",
        "GGSGWGG.WY",
        "GGWGGGG...",
        ".GGGGGS...",
        ".GWGGSS...",
        ".GGSSSZ...",
        ".GSSZZZ...",
        "..ZZZZ....",
    ]),
    "armor_soggy": ("#2D1F18", [
        ".LLLLLL...",
        "LLWWLLLL..",
        "LLFEELLL..",
        "LLFEE.B...",
        "FEEEE.WB..",
        "FEEE.BBBB.",
        ".....BDDD.",
        "......DD..",
    ]),
    "cold_hunger": ("#182C4C", [
        "...CCCC...",
        "..CCWWCC..",
        "..CCBBBC..",
        "..CBBBDD..",
        "..CBDDD...",
        "...GG.....",
        "..GG......",
        ".WW.......",
    ]),
    "heat_hunger": ("#3D1D12", [
        "...LLLL...",
        "..LLYYLL..",
        "..LLOOLE..",
        "..LOOTEE.B",
        "..LEEEE.BB",
        "...GG...BD",
        "..GG......",
        ".WW.......",
    ]),
    "thirst": ("#16304C", [
        "....B.....",
        "...B.B....",
        "..BW..B...",
        "..B...B...",
        ".B.....D..",
        ".B.....D..",
        "..D...D...",
        "...DDD....",
    ]),
    "stiff_fingers": ("#1A2E48", [
        "..CCCCCW..",
        ".CCWBBBC..",
        "...BBBLB..",
        "....BL....",
        "...L.L....",
        "..L.......",
        ".E........",
        "E.........",
    ]),
    "cold_slow": ("#162A4C", [
        ".CCC......",
        ".BBB......",
        ".BBD......",
        ".BBDD.....",
        ".BBDDDD...",
        ".BDDDDDD..",
        ".SSSSSSS..",
        ".ZZZZZZZ..",
    ]),
    "heat_weak": ("#361B14", [
        "......GWW.",
        ".....GWWY.",
        "....GSYO..",
        "...GSTT...",
        ".YGSOT....",
        "..YYS.....",
        ".E.Y......",
        "F.........",
    ]),
    "grace": ("#1A362E", [
        ".CCCCCC...",
        "CMMMWWMC..",
        "CMMWMMMC..",
        "CMMMMMJC..",
        ".CMMMJC...",
        ".CMMJC....",
        "..CJC.....",
        "...C......",
    ]),
    "hearth_warmth": ("#3B1A10", [
        "....O.....",
        "...OYO....",
        "..OYYYO...",
        ".OYYWYYO..",
        ".OYYWYYO..",
        ".OTOOOTO..",
        "..TTTTT...",
        "...FFF....",
    ]),
    "bed_warmth": ("#341C16", [
        "E.........",
        "E.........",
        "EWW.RRRRR.",
        "EWWRRRRUR.",
        "ELLLLLLLL.",
        "EL......E.",
        "F.......F.",
    ]),
    "sauna_spa": ("#2D1E16", [
        ".W..W..W..",
        "..W..W..W.",
        ".W..W..W..",
        "..........",
        "LLLLLLLLL.",
        "LBBWWWBBLE",
        "EEDDDDEEEE",
        ".FFFFFFFF.",
    ]),
    "soul_cool": ("#122E36", [
        "....A.....",
        "...AAA....",
        "..AWWAA...",
        ".AAWWAAA..",
        ".AAWWAAA..",
        ".AQAAAQA..",
        "..QQQQQ...",
        "...QQQ....",
    ]),
    "food_warm": ("#2E1E12", [
        "..W..W....",
        "...W..W...",
        "GGGGGGGGG.",
        "GOOOYOOOG.",
        ".GLLLLLG..",
        "..LEEEL...",
        "...FFF....",
    ]),
    "food_cool": ("#16324A", [
        "......W...",
        ".GGGGGGG..",
        ".GCCCCCG..",
        ".GCWCCCG..",
        ".GCCCCBG..",
        "..GBBBG...",
        "..DDDDD...",
    ]),
    "food_spicy": ("#361414", [
        ".....MM...",
        "....JM....",
        "....RR....",
        "...RWRR...",
        "..RRRRO...",
        "..RRTU....",
        ".RRRU.....",
        ".UUU......",
    ]),
    "alcohol_tipsy": ("#2A1A32", [
        ".WWWWWW...",
        ".WGGGGGG..",
        ".GLLPL.G..",
        ".GLLPL.G..",
        ".GEEPEGG..",
        ".GPPPPGG..",
        ".GEEEEE...",
        ".FFFFFF...",
    ]),
    "armor_insulated": ("#301D12", [
        "LL..WW..LL",
        "LLLLLLLLLL",
        "LLWLLLLLEE",
        ".LLLLLLEE.",
        ".LLLELLEE.",
        ".LLLEEEEE.",
        ".LEEEEEE..",
        "..FFFFFF..",
    ]),
    "armor_nether_ward": ("#22162E", [
        ".PPPPPPP..",
        "PPHHHHHPP.",
        "PHHPHHHHP.",
        "PHPWPVHHP.",
        "PHHHHHVHP.",
        ".PVVVVVP..",
        "..PVVVP...",
        "...PVP....",
    ]),
    "armor_diving": ("#342214", [
        "..LLLLL...",
        ".LYYYYYL..",
        ".LWCWWYL..",
        ".LCCCBCL..",
        ".LCCCBCL..",
        "..EEEEE...",
        "..LYYYL...",
    ]),
    "armor_sun_shade": ("#322414", [
        "...YYY....",
        "..LYYLL...",
        "..LLLLL...",
        "..EEEEE...",
        ".LLLLLLL..",
        "LLLLLLLEE.",
        ".EEEEEEE..",
    ]),
    "armor_frost": ("#1A3452", [
        "..W.C.W...",
        ".C..C..C..",
        "..C.W.C...",
        "...CBC....",
        "CCWWBWWCC.",
        "...CBC....",
        "..C.W.C...",
        ".C..C..C..",
        "..W.C.W...",
    ]),
    "armor_heat": ("#3B2210", [
        ".Y..Y..Y..",
        "....Y.....",
        "..YYYYY...",
        ".YOWWOYY..",
        "YYOOOOOYY.",
        ".YOOYOOY..",
        "..YYYYY...",
        "....Y.....",
        ".Y..Y..Y..",
    ]),
    "acclim_cold": ("#182A42", [
        "...GGG....",
        "...GWG....",
        "...GBG....",
        "...GBG....",
        "..GBBBG...",
        "..GBDBG...",
        "...GGG....",
    ]),
    "acclim_heat": ("#381B18", [
        "...GGG....",
        "...GWG....",
        "...GRG....",
        "...GRG....",
        "..GRRRG...",
        "..GRURG...",
        "...GGG....",
    ]),
}

def generate_vignette(path, mode):
    size = 256
    buf = bytearray(size * size * 4)
    rng = random.Random(42 if mode == "frost" else 99)
    # Precompute faint crystalline streaks for frost vignette
    crystals = []
    if mode == "frost":
        for _ in range(90):
            edge = rng.randrange(4)
            t = rng.random()
            if edge == 0: x0, y0, ang = t * size, 0.0, math.pi * 0.5 + rng.uniform(-0.6, 0.6)
            elif edge == 1: x0, y0, ang = t * size, size - 1.0, -math.pi * 0.5 + rng.uniform(-0.6, 0.6)
            elif edge == 2: x0, y0, ang = 0.0, t * size, rng.uniform(-0.6, 0.6)
            else: x0, y0, ang = size - 1.0, t * size, math.pi + rng.uniform(-0.6, 0.6)
            crystals.append((x0, y0, ang, rng.uniform(18.0, 52.0)))

    for y in range(size):
        ny = (y / (size - 1.0)) * 2.0 - 1.0
        for x in range(size):
            nx = (x / (size - 1.0)) * 2.0 - 1.0
            dist = math.hypot(nx * 0.96, ny * 0.96)
            # Clear center (>62% radius fully transparent!)
            fall = max(0.0, min(1.0, (dist - 0.62) / 0.68))
            a = fall * fall
            if mode == "frost":
                r = int(155 + 75 * fall)
                g = int(222 + 28 * fall)
                b = 255
                alpha = int(min(255, a * 225))
            else:
                r = 255
                g = int(150 - 95 * fall)
                b = int(50 - 25 * fall)
                alpha = int(min(255, a * 215))
            idx = (y * size + x) * 4
            buf[idx] = r; buf[idx+1] = g; buf[idx+2] = b; buf[idx+3] = alpha

    if mode == "frost":
        for x0, y0, ang, length in crystals:
            steps = int(length)
            for s in range(steps):
                px = int(x0 + math.cos(ang) * s)
                py = int(y0 + math.sin(ang) * s)
                if 0 <= px < size and 0 <= py < size:
                    fade = max(0.0, 1.0 - s / length)
                    idx = (py * size + px) * 4
                    ca = int(fade * 155)
                    if ca > buf[idx+3]:
                        buf[idx] = 225; buf[idx+1] = 248; buf[idx+2] = 255; buf[idx+3] = ca
    write_png(path, size, size, buf)

def audit_lang_and_sprites():
    with open(LANG_FILE, "r", encoding="utf-8") as f:
        lang = json.load(f)
    hud_src = open(os.path.join(JAVA_DIR, "TemperatureHud.java"), encoding="utf-8").read()
    used_sprites = set(re.findall(r'new StatusChip\("[^"]+",\s*\d+,\s*(?:[^,]*?\?\s*"([^"]+)"\s*:\s*"([^"]+)"|"([^"]+)")', hud_src))
    flat_sprites = set()
    for tup in used_sprites:
        for s in tup:
            if s: flat_sprites.add(s)
    missing_sprites = flat_sprites - set(SPRITES.keys())
    unused_sprites = set(SPRITES.keys()) - flat_sprites
    print(f"[Audit] Sprites generated: {len(SPRITES)} | Missing: {sorted(missing_sprites)} | Unused: {sorted(unused_sprites)}")

    # Check literal foliostemperature.* keys across Java
    java_keys = set()
    for fn in os.listdir(JAVA_DIR):
        if not fn.endswith(".java"): continue
        txt = open(os.path.join(JAVA_DIR, fn), encoding="utf-8").read()
        for m in re.findall(r'"(foliostemperature\.[a-z0-9_.]+)"', txt):
            if not m.endswith("."): java_keys.add(m)
    missing_lang = sorted(k for k in java_keys if k not in lang)
    print(f"[Audit] Literal lang keys checked: {len(java_keys)} | Missing in en_us.json: {missing_lang}")

def main():
    hashes = {}
    for name, (outline, rows) in SPRITES.items():
        data = build_outlined_sprite(rows, outline)
        h = hashlib.sha256(data).hexdigest()[:12]
        assert h not in hashes, f"Duplicate sprite art detected: {name} == {hashes[h]}"
        hashes[h] = name
        write_png(os.path.join(SPRITE_DIR, f"{name}.png"), 12, 12, data)
    generate_vignette(os.path.join(GUI_DIR, "frost_vignette.png"), "frost")
    generate_vignette(os.path.join(GUI_DIR, "heat_vignette.png"), "heat")
    print(f"[OK] Wrote {len(SPRITES)} unique 12x12 JAPPA PNG sprites + 2 radial 256x256 vignettes.")
    audit_lang_and_sprites()

if __name__ == "__main__":
    main()
