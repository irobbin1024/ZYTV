import cairocffi as cairo, math, random

# ---- 108×108 viewport geometry (adaptive-icon units) ----
BODY = (27, 37, 54, 42, 10)           # x, y, w, h, corner radius  -> 27..81, 37..79
EAR_L = [(29, 46), (32, 21), (49, 38)]
EAR_R = [(108 - x, y) for x, y in reversed(EAR_L)]   # 反向绕行：和身体同向，非零环绕规则下重叠处才不会被挖空
SCREEN = (34, 45, 40, 27, 5)          # inner screen
LEGS = [(38, 78, 8, 6), (62, 78, 8, 6)]
WHISK = [((22, 55), (14, 52)), ((22, 60), (13, 61)), ((86, 55), (94, 52)), ((86, 60), (95, 61))]
COLS, ROWS = 14, 10
GRAYS = ['#34343E', '#6C6C78', '#A9A9B3', '#E9E9EF']
random.seed(7)
CELLS = [[random.choice([0, 0, 1, 1, 2, 2, 3]) for _ in range(COLS)] for _ in range(ROWS)]
BODY_COLOR = '#FFF7EE'

def hexrgb(h): return tuple(int(h[i:i+2], 16) / 255 for i in (1, 3, 5))

def rr(ctx, x, y, w, h, r):
    ctx.new_sub_path(); ctx.arc(x+w-r, y+r, r, -math.pi/2, 0); ctx.arc(x+w-r, y+h-r, r, 0, math.pi/2)
    ctx.arc(x+r, y+h-r, r, math.pi/2, math.pi); ctx.arc(x+r, y+r, r, math.pi, 1.5*math.pi); ctx.close_path()

def bg(ctx, size):
    g = cairo.LinearGradient(0, 0, size, size)
    g.add_color_stop_rgb(0, 1.0, 0.71, 0.30); g.add_color_stop_rgb(0.55, 1.0, 0.45, 0.24); g.add_color_stop_rgb(1, 0.93, 0.20, 0.43)
    ctx.set_source(g); ctx.rectangle(0, 0, size, size); ctx.fill()

def glyph(ctx, s, ox, oy):
    ctx.save(); ctx.translate(ox, oy); ctx.scale(s, s)
    ctx.set_line_join(cairo.LINE_JOIN_ROUND); ctx.set_line_cap(cairo.LINE_CAP_ROUND)
    def body_path():
        x, y, w, h, r = BODY; rr(ctx, x, y, w, h, r)
        for ear in (EAR_L, EAR_R):
            ctx.move_to(*ear[0]); [ctx.line_to(*p) for p in ear[1:]]; ctx.close_path()
        for lx, ly, lw, lh in LEGS: rr(ctx, lx, ly, lw, lh, 2.5)
    # shadow
    ctx.save(); ctx.translate(0, 1.8); body_path(); ctx.set_source_rgba(0.35, 0.05, 0.1, 0.25); ctx.fill(); ctx.restore()
    body_path(); ctx.set_source_rgb(*hexrgb(BODY_COLOR)); ctx.fill_preserve(); ctx.set_line_width(3); ctx.stroke()
    # inner ears
    for ear in (EAR_L, EAR_R):
        cx = sum(p[0] for p in ear) / 3; cy = sum(p[1] for p in ear) / 3 + 1
        ctx.move_to(*ear[0]); 
        pts = [((x - cx) * 0.45 + cx, (y - cy) * 0.45 + cy) for x, y in ear]
        ctx.move_to(*pts[0]); [ctx.line_to(*p) for p in pts[1:]]; ctx.close_path()
        ctx.set_source_rgb(1.0, 0.62, 0.55); ctx.fill()
    # whiskers
    ctx.set_line_width(2.2); ctx.set_source_rgb(*hexrgb(BODY_COLOR))
    for a, b in WHISK: ctx.move_to(*a); ctx.line_to(*b); ctx.stroke()
    # screen with static
    x, y, w, h, r = SCREEN
    ctx.save(); rr(ctx, x, y, w, h, r); ctx.clip()
    cw, ch = w / COLS, h / ROWS
    for j in range(ROWS):
        for i in range(COLS):
            ctx.set_source_rgb(*hexrgb(GRAYS[CELLS[j][i]])); ctx.rectangle(x + i*cw, y + j*ch, cw + 0.05, ch + 0.05); ctx.fill()
    # scanline gloss
    gl = cairo.LinearGradient(0, y, 0, y + h); gl.add_color_stop_rgba(0, 1, 1, 1, 0.22); gl.add_color_stop_rgba(0.45, 1, 1, 1, 0.0)
    ctx.set_source(gl); ctx.rectangle(x, y, w, h); ctx.fill()
    ctx.restore()
    ctx.restore()

K = 1.12   # legacy/banner: glyph a bit larger than the adaptive safe zone
def legacy(size, path):
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, size, size); ctx = cairo.Context(surf)
    m = size * 0.04; rr(ctx, m, m, size - 2*m, size - 2*m, size * 0.22); ctx.clip(); bg(ctx, size)
    s = size / 108 * K; glyph(ctx, s, size/2 - 54*s, size/2 - 54*s + size*0.01)
    surf.write_to_png(path)

def banner(w, h, path):
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, w, h); ctx = cairo.Context(surf)
    g = cairo.LinearGradient(0, 0, w, h); g.add_color_stop_rgb(0, 0.07, 0.06, 0.08); g.add_color_stop_rgb(1, 0.02, 0.02, 0.03)
    ctx.set_source(g); ctx.rectangle(0, 0, w, h); ctx.fill()
    rg = cairo.RadialGradient(w*0.22, h*0.5, 0, w*0.22, h*0.5, w*0.55)
    rg.add_color_stop_rgba(0, 1, 0.5, 0.25, 0.35); rg.add_color_stop_rgba(1, 1, 0.4, 0.3, 0)
    ctx.set_source(rg); ctx.rectangle(0, 0, w, h); ctx.fill()
    t = h * 0.6; x0 = w * 0.08; y0 = (h - t) / 2
    ctx.save(); rr(ctx, x0, y0, t, t, t*0.22); ctx.clip(); ctx.translate(x0, y0); bg(ctx, t)
    s = t / 108 * K; glyph(ctx, s, t/2 - 54*s, t/2 - 54*s + t*0.01); ctx.restore()
    ctx.select_font_face("Poppins", cairo.FONT_SLANT_NORMAL, cairo.FONT_WEIGHT_BOLD); ctx.set_font_size(h * 0.30)
    tx = x0 + t + w*0.06; ext = ctx.text_extents("ZY"); ty = h/2 + ctx.text_extents("ZYTV")[3]/2 - 1
    ctx.move_to(tx, ty); ctx.set_source_rgb(0.97, 0.97, 0.98); ctx.show_text("ZY")
    g2 = cairo.LinearGradient(tx+ext[4], 0, tx+ext[4]+h*0.45, 0); g2.add_color_stop_rgb(0, 1, 0.62, 0.28); g2.add_color_stop_rgb(1, 0.95, 0.27, 0.45)
    ctx.move_to(tx+ext[4], ty); ctx.set_source(g2); ctx.show_text("TV")
    surf.write_to_png(path)

# ---- Android vector drawable (same geometry) ----
def f(v): return ('%.2f' % v).rstrip('0').rstrip('.')
def rr_path(x, y, w, h, r):
    return (f"M{f(x+r)},{f(y)} H{f(x+w-r)} A{f(r)},{f(r)} 0 0 1 {f(x+w)},{f(y+r)} V{f(y+h-r)} "
            f"A{f(r)},{f(r)} 0 0 1 {f(x+w-r)},{f(y+h)} H{f(x+r)} A{f(r)},{f(r)} 0 0 1 {f(x)},{f(y+h-r)} "
            f"V{f(y+r)} A{f(r)},{f(r)} 0 0 1 {f(x+r)},{f(y)} Z")
def tri(pts): return "M" + " L".join(f"{f(x)},{f(y)}" for x, y in pts) + " Z"
def vector_xml():
    body = rr_path(*BODY) + " " + tri(EAR_L) + " " + tri(EAR_R) + " " + " ".join(rr_path(*l, 2.5) for l in LEGS)
    shadow = body  # drawn translated
    inner = []
    for ear in (EAR_L, EAR_R):
        cx = sum(p[0] for p in ear) / 3; cy = sum(p[1] for p in ear) / 3 + 1
        inner.append(tri([((x - cx)*0.45 + cx, (y - cy)*0.45 + cy) for x, y in ear]))
    whisk = " ".join(f"M{f(a[0])},{f(a[1])} L{f(b[0])},{f(b[1])}" for a, b in WHISK)
    x, y, w, h, r = SCREEN; cw, ch = w/COLS, h/ROWS
    layers = []
    for lvl, col in enumerate(GRAYS):
        d = " ".join(f"M{f(x+i*cw)},{f(y+j*ch)} h{f(cw+0.05)} v{f(ch+0.05)} h{f(-cw-0.05)} Z"
                     for j in range(ROWS) for i in range(COLS) if CELLS[j][i] == lvl)
        if d: layers.append(f'            <path android:fillColor="#FF{col[1:]}" android:pathData="{d}" />')
    return f'''<?xml version="1.0" encoding="utf-8"?>
<!--
  ZYTV 图标前景：猫头轮廓的小电视（两只耳朵 + 胡须 + 小短腿），屏幕里是「沙沙沙」的雪花马赛克。
  由 tools/icon/cat_tv_icon.py 生成，改造型请改脚本后重新生成，不要手改这里。
  整体缩到 0.8 倍：耳朵尖也落在自适应图标 66dp 的安全圆内，圆形遮罩不会裁到。
-->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <group
        android:pivotX="54"
        android:pivotY="54"
        android:scaleX="0.8"
        android:scaleY="0.8"
        android:translateY="1">
        <group android:translateY="1.8">
            <path android:fillColor="#405A0D1A" android:pathData="{shadow}" />
        </group>
        <path
            android:fillColor="#FF{BODY_COLOR[1:]}"
            android:strokeColor="#FF{BODY_COLOR[1:]}"
            android:strokeWidth="3"
            android:strokeLineJoin="round"
            android:pathData="{body}" />
        <path android:fillColor="#FFFF9E8C" android:pathData="{' '.join(inner)}" />
        <path
            android:strokeColor="#FF{BODY_COLOR[1:]}"
            android:strokeWidth="2.2"
            android:strokeLineCap="round"
            android:pathData="{whisk}" />
        <group>
            <clip-path android:pathData="{rr_path(*SCREEN)}" />
{chr(10).join(layers)}
            <path android:fillColor="#26FFFFFF" android:pathData="M{f(x)},{f(y)} h{f(w)} v{f(h*0.42)} h{f(-w)} Z" />
        </group>
    </group>
</vector>
'''

if __name__ == '__main__':
    import sys, os
    out = sys.argv[1] if len(sys.argv) > 1 else '.'
    R = os.path.join(out, 'app/src/main/res')
    for d, s in [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192)]:
        os.makedirs(f'{R}/mipmap-{d}', exist_ok=True); legacy(s, f'{R}/mipmap-{d}/ic_launcher.png')
    for d, (w, h) in [('mdpi', (160, 90)), ('hdpi', (240, 135)), ('xhdpi', (320, 180)), ('xxhdpi', (480, 270))]:
        os.makedirs(f'{R}/drawable-{d}', exist_ok=True); banner(w, h, f'{R}/drawable-{d}/app_banner.png')
    os.makedirs(f'{R}/drawable', exist_ok=True)
    open(f'{R}/drawable/ic_launcher_foreground.xml', 'w').write(vector_xml())
    os.makedirs(os.path.join(out, 'docs'), exist_ok=True); legacy(512, os.path.join(out, 'docs/icon-preview.png'))
