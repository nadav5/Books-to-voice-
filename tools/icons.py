"""Draws every icon of the project from one place: launcher, PWA, car, notification.
Run from the repository root: python3 tools/icons.py && node tools/icons.js   (needs fonttools, brotli, playwright)"""
import os
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.pens.boundsPen import BoundsPen

RES = 'android/app/src/main/res/'
font = instantiateVariableFont(TTFont('fonts/Rubik-latin.woff2'), {'wght': 700})
gs, cmap, hmtx = font.getGlyphSet(), font.getBestCmap(), font['hmtx']

def text(s, cx, cy, h):
    """Path of s, centred on (cx, cy), with digits h units tall."""
    k = h / 700
    w = sum(hmtx[cmap[ord(c)]][0] for c in s) * k
    x, out = cx - w / 2, []
    for c in s:
        g = cmap[ord(c)]; p = SVGPathPen(gs, ntos=lambda v: ('%.2f' % v).rstrip('0').rstrip('.'))
        gs[g].draw(TransformPen(p, (k, 0, 0, -k, x, cy + h / 2)))
        out.append(p.getCommands()); x += hmtx[g][0] * k
    return ''.join(out)

def vector(name, paths, size=24, folder='drawable', dp=24, group=''):
    os.makedirs(RES + folder, exist_ok=True)
    body = '\n'.join(f'    <path android:fillColor="{c}" android:pathData="{d}"/>' for c, d in paths)
    if group: body = f'    <group {group}>\n{body}\n    </group>'
    open(f'{RES}{folder}/{name}.xml', 'w').write(
        f'<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="{dp}dp" android:height="{dp}dp" '
        f'android:viewportWidth="{size}" android:viewportHeight="{size}">\n{body}\n</vector>\n')

W = '#FFFFFFFF'
CCW = 'M12 5V1L7 6l5 5V7c3.31 0 6 2.69 6 6s-2.69 6-6 6-6-2.69-6-6H4c0 4.42 3.58 8 8 8s8-3.58 8-8-3.58-8-8-8z'
CW = 'M12 5V1l5 5-5 5V7c-3.31 0-6 2.69-6 6s2.69 6 6 6 6-2.69 6-6h2c0 4.42-3.58 8-8 8s-8-3.58-8-8 3.58-8 8-8z'
vector('ic_back15', [(W, CCW), (W, text('15', 12, 13.6, 4.7))])
vector('ic_fwd15', [(W, CW), (W, text('15', 12, 13.6, 4.7))])
vector('ic_play', [(W, 'M8 5v14l11-7z')])
vector('ic_pause', [(W, 'M6 5h4v14H6zM14 5h4v14h-4z')])
vector('ic_prev', [(W, 'M6 6h2v12H6zM9.5 12l8.5 6V6z')])
vector('ic_next', [(W, 'M16 6h2v12h-2zM6 18l8.5-6L6 6z')])
for n, s in {'075': '.75×', '09': '.9×', '1': '1×', '11': '1.1×', '125': '1.25×', '15': '1.5×', '175': '1.75×', '2': '2×'}.items():
    vector('ic_speed_' + n, [(W, text(s, 12, 12, {2: 12, 3: 10.5, 4: 8, 5: 6.3}[len(s)]))])
vector('ic_speed', [(W, 'M20.38 8.57l-1.23 1.85a8 8 0 0 1-.22 7.58H5.07A8 8 0 0 1 15.58 6.85l1.85-1.23A10 10 0 0 0 3.35 19a2 2 0 0 0 1.72 1h13.85a2 2 0 0 0 1.74-1 10 10 0 0 0-.27-10.44zm-9.79 6.84a2 2 0 0 0 2.83 0l5.66-8.49-8.49 5.66a2 2 0 0 0 0 2.83z')])
vector('ic_tab_now', [(W, 'M12 3a9 9 0 0 0-9 9v6a3 3 0 0 0 3 3h2v-8H5v-1a7 7 0 0 1 14 0v1h-3v8h2a3 3 0 0 0 3-3v-6a9 9 0 0 0-9-9z')])
vector('ic_tab_chapters', [(W, 'M4 6h16v2H4zM4 11h16v2H4zM4 16h10v2H4z')])
vector('ic_tab_places', [(W, 'M6 3h12a1 1 0 0 1 1 1v17l-7-4-7 4V4a1 1 0 0 1 1-1z')])
vector('ic_tab_books', [(W, 'M4 4h3v16H4zM8.5 4h3v16h-3zM13.2 5.1l2.9-.8 4 15.2-2.9.8z')])

# The mark: an open book with a voice rising out of it. Drawn on a 108 grid (Android's adaptive icon).
BOOK = 'M30 62C38 59.5 46.5 60.5 52.6 64.6V81C46 77.2 38 76.4 30 78.6zM78 62C70 59.5 61.5 60.5 55.4 64.6V81C62 77.2 70 76.4 78 78.6z'
def bar(x, top, bottom, w=5):
    r = w / 2
    return f'M{x-r} {top+r}a{r} {r} 0 0 1 {w} 0V{bottom-r}a{r} {r} 0 0 1 -{w} 0z'
BARS = ''.join(bar(x, t, b) for x, t, b in [(36, 44, 54), (45, 35, 56), (54, 27, 58), (63, 35, 56), (72, 44, 54)])
vector('ic_launcher_foreground', [('#FFFFF4F2', BOOK), ('#FFFF8F7A', BARS)], 108, dp=108)
vector('ic_launcher_mono', [(W, BOOK), (W, BARS)], 108, dp=108)
vector('ic_stat', [(W, BOOK), (W, BARS)], 108, group='android:pivotX="54" android:pivotY="54" android:scaleX="1.7" android:scaleY="1.7"')
os.makedirs(RES + 'mipmap-anydpi-v26', exist_ok=True)
open(RES + 'mipmap-anydpi-v26/ic_launcher.xml', 'w').write('''<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/icon_background"/>
    <foreground android:drawable="@drawable/ic_launcher_foreground"/>
    <monochrome android:drawable="@drawable/ic_launcher_mono"/>
</adaptive-icon>
''')
open(RES + 'values/icon.xml', 'w').write('<resources>\n    <color name="icon_background">#3D1D3C</color>\n</resources>\n')

def svg(view, radius):
    x, y, s = view
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="{x} {y} {s} {s}"><defs><linearGradient id="g" x1="0" y1="0" x2="0" y2="1">'
            f'<stop offset="0" stop-color="#5A2A4E"/><stop offset="1" stop-color="#23122B"/></linearGradient></defs>'
            f'<rect x="{x}" y="{y}" width="{s}" height="{s}" rx="{radius}" fill="url(#g)"/>'
            f'<path fill="#FFF4F2" d="{BOOK}"/><path fill="#FF8F7A" d="{BARS}"/></svg>')
os.makedirs('tools/out', exist_ok=True)
open('tools/out/icon.svg', 'w').write(svg((18, 18, 72), 16))
open('tools/out/maskable.svg', 'w').write(svg((0, 0, 108), 0))
