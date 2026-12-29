#!/usr/bin/env python3
"""16x16 HUD icons. Shapes are laid out by hand; shading and outlines follow fixed rules:
top-left light, coloured 1px outline, Endesga 32 ramps, alpha only 0 or 255.
UPPERCASE = material (auto shaded), lowercase = that material's highlight,
'*' = white glint, '-' = darkest ink, '.' = empty."""
import os
from PIL import Image

# material: (highlight, base, shadow, outline) -- all from Endesga 32
RAMPS = {
    'F': ('fee761', 'feae34', 'f77622', '3e2731'),  # flame
    'O': ('feae34', 'f77622', 'be4a2f', '3e2731'),  # orange
    'R': ('f6757a', 'e43b44', 'a22633', '3e2731'),  # red
    'W': ('2ce8f5', '0099db', '124e89', '262b44'),  # water
    'I': ('ffffff', '2ce8f5', '0099db', '124e89'),  # ice
    'S': ('ffffff', 'c0cbdc', '8b9bb4', '3a4466'),  # snow, steam
    'M': ('c0cbdc', '8b9bb4', '5a6988', '262b44'),  # metal
    'D': ('8b9bb4', '5a6988', '3a4466', '181425'),  # dark stone
    'L': ('e4a672', 'b86f50', '733e39', '3e2731'),  # leather
    'T': ('b86f50', '733e39', '3e2731', '181425'),  # wood
    'B': ('ffffff', 'ead4aa', 'c28569', '733e39'),  # bone, cream
    'G': ('fee761', 'feae34', 'f77622', '733e39'),  # gold
    'N': ('63c74d', '3e8948', '265c42', '193c3e'),  # green
    'P': ('b55088', '68386c', '3a4466', '181425'),  # purple
    'K': ('e8b796', 'e4a672', 'c28569', '733e39'),  # skin
}
INK = '181425'

ICONS = {
'hearth_warmth': """
......R
.....RR
.....RRR..R
..R.RROR.RR
..RRROORRRR
.RROOOFOORR
.ROOFFFFOORR
.ROOFfffFORR
..OFFfffFFR
..LOOFFFOOL
.LLLLLLLLLLLL
.TTT......TTT""",
'wet': """
......W
......W
.....WW
.....WWW
....WWWWW
...WWWWWWW
..WWwWWWWWW
..WwwWWWWWW
..WwWWWWWWW
..WWWWWWWWW
...WWWWWWW
.....WWWW""",
'wet_chill': """
....W......I
....W.....III
...WWW.....I
..WWWWW
.WWwWWWW
.WwWWWWW
.WWWWWWW
..WWWWW...I
...WWW...III
..........I""",
'thirst': """
..MMMMMMMMMM
..M........M
..M........M
..MM......MM
...MWWWWWWM
...MWwWWWWM
...MWWWWWWM
...MMWWWWMM
....MWWWWM
....MMMMMM
....MMMMMM""",
'aquifer': """
......I
.....WW
....WwWW
....WWWW
.....WW
.
..II......II
.WWWW....WWWW
DDWWWWWWWWWWDD
DDDDWWWWWWDDDD
DDDDDDDDDDDDDD""",
'deep_water': """
.....MMM
.....M.M
.....MMM
......M
..MMMMMMMMM
......M
......M
M.....M.....M
MM....M....MM
.M....M....M
..MM..M..MM
...MMMMMMM
......M""",
'heat_hunger': """
.......OOOOO
......OOoOOOO
.....OOooOOOOO
.....OOOOOOOOO
W....OOOOOOOOO
WW...OOOOOOOO
......OOOOOO
.....BBOOO
....BB......W
..BBB......WW
.BBBB
..BB""",
'cold_hunger': """
.......SSSSS
......SSsSSSS
.....SSssSSSSS
.....SSSSSSSSS
.I...SSSSSSSSS
III..SSSSSSSS
.I....SSSSSS
.....BBSSS..I
....BB.....III
..BBB.......I
.BBBB
..BB""",

'food_warm': """
....S....S
...S....S
...SS...SS
....S....S
.
.GGGGGGGGGGGG
.GGRRGGGRRGGG
.LLLLLLLLLLLL
..LLLLLLLLLL
..LLLLLLLLLL
...LLLLLLLL
....TTTTTT""",
'food_cool': """
.........RR
........RR
.SSSSSSRRSSSS
.SSSSSSRRSSSS
..IIIIIRIIII
..IiIIIIIIII
..IiIIIIIIII
..IIIIIIIIII
...IIIIIIII
...IIIIIIII
...SSSSSSSS""",
'food_spicy': """
..........NN
.........NN
........NN
......NNNNN
.....RRRNNN
....RrRRRN
...RrRRRR
...RRRRRR
..RRRRRR
.RRRRRR
.RRRR
RR""",
'alcohol_tipsy': """
...SSS.SS
.SSSSSSSSSS
.SSSSSSSSSS
..SGSSGGGSMMM
..GGgGGgGGM.M
..GGgGGgGGM.M
..GGgGGgGGM.M
..GGgGGgGGMMM
..GGgGGgGG
..GGGGGGGG
..SSSSSSSS""",
'grace': """
.GGGGGGGGGGGG
.GNNNNNNNNNNG
.GNNNNBBNNNNG
.GNNNNBBNNNNG
.GNNBBBBBBNNG
.GNNBBBBBBNNG
..GNNNBBNNNG
..GNNNBBNNNG
...GNNNNNNG
....GNNNNG
.....GNNG
......GG""",
'low_heal': """
..RRR....DDD
.RRRRR..DDDDD
RRrrRRR.DDDDDD
RRrRRRRDDDDDDD
RRRRRRRDDDDDDD
RRRRRRDDDDDDDD
.RRRRRRDDDDDD
..RRRRDDDDDD
...RRRDDDDD
....RRRDDD
.....RRDD
......RD""",
'critical_danger': """
....BBBBBB
..BBBbBBBBBB
.BBbbBBBBBBBB
.BBBBBBBBBBBB
.B---BBBB---B
.B-RR-BB-RR-B
.B-RR-BB-RR-B
.BBBBB--BBBBB
..BBB----BBB
...BBBBBBBB
...B-B-B-BB
....BBBBBB""",
'stiff_fingers': """
.....II..
..II.II.II
..II.II.II.II
..II.II.II.II
..II.II.II.II
..IIIIIIIIIII
II.IIIIIIIIII
IIIIIIIIIIIII
.IIIIIIIIIII
..IIIIIIIII
...MMMMMMMM
...MMMMMMMM""",
'cold_slow': """
..SSSSSSS
..SISSSIS
..LIIIIIL
..LlLLLLL
..LlLLTLL
..LLLLLTL
..LLLLTLL
..LLLLLTLLLL
..LLLLLLLLLLL
..LLLLLLLLLLLL
.IDDDDDDDDDDDD
III..I...I""",
'heat_weak': """
...........MM
..........MMM
.........MMM
........MMM
..LL...MMM...F
..LLL.MMM...FFF
...LLLMM.....F
....LLL
...TTLLL.F
..TTT.LL.FF
.TTT...L
RR""",
'hydro_vent': """
...S.....I
..SS..I..S
......SS
....S.SS..S
.......SS
...S..SS..I
......SSS
.....FFFFF
.....DOFOD
....DDDODDD
...DDDDODDDD
..DDDDDDDDDDD
.DDDDDDDDDDDDD""",
'sauna_spa': """
..S....S....S
...S....S....S
...S....S....S
..S....S....S
.
.MMMMMMMMMMMM
.LLTLLTLLTLLT
.LLTLLTLLTLLT
.MMMMMMMMMMMM
..LTLLTLLTLL
..MMMMMMMMMM""",
'soul_cool': """
......I
.....II
.....III..I
..I.IIWI.II
..IIIWWIIII
.IIWWWIWWII
.IWWIIIIWWII
.IWWIiiiIWII
..WIIiiiIII
..LWWIIIWWL
.LLLLLLLLLLLL
.TTT......TTT""",
'stuffy': """
...OOOOOO
.OOOoOOOOOO
OOooOOOOOOOO
OOOOOOOOOOOO
O--OOOOOO--O
OOOOOOOOOOOO.W
RROOOOOOOORRWW
RROOO--OOORRWW
OOOO----OOOO
.OOO----OOO
..OOOOOOOO
...OOOOOO""",

'thermal_shock': """
.......FFFFF
......FFFFF
.....FFfFF
....FFfFF
...FFFFFFFF
..FFFFFFFF
..IIIIIIII
......IIII
.....IIII
....III
...III
...I""",
'wind_chill': """
.......SSS
......S...S
..........S
.SSSSSSSSS
.
SSSSSSSSSSSS
............S
...IIIIIIISS
.
.SSSSSSSS
.........S
......SSS""",
'acclim_cold': """
......I
....I.I.I
.....III
.I....I....I
..I...I...I
.IIIIiSiIIII
..I..SSS..I
.IIIIiSiIIII
..I...I...I
.I....I....I
.....III
....I.I.I
......I""",
'acclim_heat': """
......O
.O....O....O
..O...O...O
...O.....O
.....FFF
....FffFF
OOO.FfFFF.OOO
....FFFFF
.....FFF
...O.....O
..O...O...O
.O....O....O
......O""",
'sun_armor': """
......F
.F....F....F
..F..FFF..F
....FfffF
...RRRRRRR
..MMMMRMMMM
.MMmMMRMMMMM
.MMMMMRMMMMM
.MM.MMMMM.MM
....MMMMM
...MMM.MMM
...MMM.MMM""",
'bed_warmth': """
.
.TT
.TT
.TT
.TTSSSRRRRRRR
.TTSSSRRRRRRRT
.TTSSSRRRRRRRT
.TTBBBRRRRRRRT
.LLLLLLLLLLLLL
.TT.........TT
.TT.........TT""",
'armor_diving': """
....OOOOOO
..OOOoOOOOOO
.OOooOOOOOOOO
.OOMMMMMMMMOO
.OOMWiWWWWMOO
.OOMiWWWWWMOO
.OOMWWWWWWMOO
.OOMMMMMMMMOO
.OOOOOOOOOOOO
..OOOOOOOOOO
OOOOOOOOOOOOOO
OGOOGOOOOGOOGO""",
'armor_frost': """
..SS......SS
.SSSSS..SSSSS
SSSSSSSSSSSSSS
SSSSSSSSSSSSSS
LLSSSSSSSSSSLL
LL.LLLSSLLL.LL
LL.LLLSSLLL.LL
BB.LLLSSLLL.BB
...LLLSSLLL
...LLLSSLLL
...SSSSSSSS""",
'armor_insulated': """
..LLL....LLL
.LLLLBBBBLLLL
LLlLLLBBLLLLLL
LlLLLLBBLLLLLL
LL.LLLBBLLL.LL
LL.LLLBBLLL.LL
BB.TTLBBLTT.BB
...LLLBBLLL
...LLLBBLLL
...BBBBBBBB""",
'armor_heat': """
.....GGGG
...GGGgGGGG
..GGggGGGGGG
..GGGGGGGGGG
.RRRRRRRRRRRR
.GGGGGGGGGGGG
.RRGGGGGGGGRR
.RR........RR
.RR........RR
..RR......RR
...R......R""",
'armor_sun_shade': """
.
.
.....GGGG
....GgGGGG
...GgGGGGGG
...GGGGGGGG
...RRRRRRRR
GGGRRRRRRRRGGG
GGGGGGGGGGGGGG
..GGGGGGGGGG""",
'armor_nether_ward': """
.PPPPPPPPPPPP
.PppPPPPPPPPP
.PpPPPOPPPPPP
.PPPPOOPPPPPP
.PPPOOFOPOPPP
.PPOOFFOOOPPP
.PPOFFFFOOPPP
..POFFFFOPPP
..PPOFFOPPP
...PPOOPPP
....PPPPP
......PP""",
'armor_soggy': """
..LLL....LLL
.LLLLL..LLLLL
LLlLLLLLLLLLLL
LlLLLLLLLLLLLL
LL.LLLLLLLL.LL
...LLLLLLLL
...LWLLLWLL
...WWWLWWWL
...WWWWWWWW
...WWWWWWWW
.
.WW...WW...WW
.WW...WW...WW""",
}

def rgb(h):
    return tuple(int(h[i:i + 2], 16) for i in (0, 2, 4)) + (255,)

def build(art):
    rows = art.strip('\n').split('\n')
    assert len(rows) <= 14 and max(map(len, rows)) <= 15, (len(rows), max(map(len, rows)))
    w, h = max(map(len, rows)), len(rows)
    ox, oy = max(0, (16 - w) // 2), (16 - h) // 2
    g = [['.'] * 16 for _ in range(16)]
    for y, r in enumerate(rows):
        for x, c in enumerate(r):
            g[oy + y][ox + x] = c

    def at(x, y):
        return g[y][x] if 0 <= x < 16 and 0 <= y < 16 else '.'

    img = [[None] * 16 for _ in range(16)]
    for y in range(16):
        for x in range(16):
            c = g[y][x]
            if c == '.':
                continue
            if c == '*':
                img[y][x] = 'ffffff'
            elif c == '-':
                img[y][x] = INK
            else:
                m = c.upper()
                if c.islower():
                    tone = 0
                else:
                    lit = at(x - 1, y).upper() != m or at(x, y - 1).upper() != m
                    dark = at(x + 1, y).upper() != m or at(x, y + 1).upper() != m
                    tone = 0 if lit and not dark else 2 if dark and not lit else 1
                img[y][x] = RAMPS[m][tone]
    out = Image.new('RGBA', (16, 16))
    for y in range(16):
        for x in range(16):
            if img[y][x]:
                out.putpixel((x, y), rgb(img[y][x]))
                continue
            # 4-neighbour outline: 1px wide, no doubled stair steps
            near = [at(x + dx, y + dy) for dx, dy in ((0, -1), (-1, 0), (1, 0), (0, 1))]
            mats = [c.upper() for c in near if c.upper() in RAMPS]
            if mats:
                deepest = near[0] != '.' and near[1] != '.'
                out.putpixel((x, y), rgb(INK if deepest else RAMPS[mats[0]][3]))
    return out

if __name__ == '__main__':
    root = os.path.dirname(os.path.abspath(__file__))
    dest = os.path.join(root, 'src/main/resources/assets/foliostemperature/textures/gui/sprites')
    used = set()
    for name, art in ICONS.items():
        im = build(art)
        im.save(os.path.join(dest, name + '.png'))
        used |= {c for _, c in im.getcolors(256) if c[3]}
    assert len(used) <= 32, len(used)
    print(len(ICONS), 'icons,', len(used), 'colours')
