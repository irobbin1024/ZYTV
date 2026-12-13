"""
ZYTV 图标：拟真的复古小电视（猫耳轮廓），关机状态 —— 黑色微凸玻璃屏 + 反光、
米白塑料机身带细颗粒质感、右侧旋钮和喇叭格栅、红色待机灯、木色小腿、落地阴影。

坐标用自适应图标的 108×108 单位；先在 16 倍大的画布上画，再高质量缩到各个密度。
用法：python3 tools/icon/zytv_icon.py <项目根目录>
"""
import math, os, sys, random
import numpy as np
import cairocffi as cairo
from PIL import Image, ImageFilter, ImageDraw, ImageFont

U = 16                       # 母版：1 单位 = 16 像素
M = 108 * U

def rr(ctx, x, y, w, h, r):
    ctx.new_sub_path()
    ctx.arc(x + w - r, y + r, r, -math.pi / 2, 0); ctx.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    ctx.arc(x + r, y + h - r, r, math.pi / 2, math.pi); ctx.arc(x + r, y + r, r, math.pi, 1.5 * math.pi)
    ctx.close_path()

BODY = (24, 37, 60, 42, 9)
# 耳朵：贝塞尔曲线画的圆润猫耳 —— 外侧微微鼓、耳尖是圆的、内侧弧线顺着机身顶边收进去，
# 整只耳朵略向外倾，看起来是从机身两个上角「长」出来的，而不是插上去的两个三角形。
# 每段是 (控制点1, 控制点2, 终点)；右耳由左耳镜像并反向绕行得到（和机身同向，重叠处不会被挖空）。
EAR_START = (27.6, 47.0)
EAR_SEGS = [
    ((26.4, 39.5), (27.0, 31.0), (29.6, 26.6)),   # 外侧边，向上微鼓
    ((30.6, 24.9), (32.6, 24.3), (34.2, 25.3)),   # 圆耳尖
    ((38.8, 28.2), (43.2, 32.4), (47.6, 37.6)),   # 内侧边，顺势落到机身顶上
    ((48.4, 38.6), (48.6, 41.0), (48.0, 44.0)),   # 埋进机身里收口
]

def ear_points(side, scale=1.0, center=None):
    """返回 (起点, 段列表)。side=-1 左耳，1 右耳；scale/center 用来生成内耳。"""
    start, segs = EAR_START, EAR_SEGS
    if center is not None:
        cx, cy = center
        f = lambda p: ((p[0] - cx) * scale + cx, (p[1] - cy) * scale + cy)
        start = f(start); segs = [tuple(f(p) for p in seg) for seg in segs]
    if side > 0:
        m = lambda p: (108 - p[0], p[1])
        pts = [start] + [seg[2] for seg in segs]
        rev = []
        for i in range(len(segs) - 1, -1, -1):
            c1, c2, _ = segs[i]
            rev.append((m(c2), m(c1), m(pts[i])))
        return m(pts[-1]), rev
    return start, segs

def ear_path(c, side, scale=1.0, center=None):
    start, segs = ear_points(side, scale, center)
    c.move_to(*start)
    for c1, c2, p in segs:
        c.curve_to(*c1, *c2, *p)
    c.close_path()

EAR_CENTER = (35.5, 34.5)
SCREEN = (29.5, 42.5, 38, 31, 7)
PANEL_X = 71

def silhouette(ctx):
    rr(ctx, *BODY)
    for side in (-1, 1):
        ear_path(ctx, side)

def surface():
    s = cairo.ImageSurface(cairo.FORMAT_ARGB32, M, M); c = cairo.Context(s); c.scale(U, U)
    c.set_line_join(cairo.LINE_JOIN_ROUND); c.set_line_cap(cairo.LINE_CAP_ROUND)
    return s, c

def to_img(s):
    a = np.frombuffer(s.get_data(), np.uint8).reshape(M, M, 4).copy()
    # cairo 是预乘 BGRA → 非预乘 RGBA
    rgb = a[..., :3].astype(np.float32); al = a[..., 3:4].astype(np.float32)
    rgb = np.where(al > 0, rgb * 255.0 / np.maximum(al, 1), 0)
    out = np.dstack([rgb[..., 2], rgb[..., 1], rgb[..., 0], al[..., 0]]).clip(0, 255).astype(np.uint8)
    return Image.fromarray(out, 'RGBA')

def layer(draw):
    s, c = surface(); draw(c); return to_img(s)

def master():
    img = Image.new('RGBA', (M, M), (0, 0, 0, 0))

    # 1) 落地阴影 + 机身投影
    def ground(c):
        c.save(); c.translate(54, 87); c.scale(30, 3.2); c.arc(0, 0, 1, 0, 2 * math.pi); c.restore()
        c.set_source_rgba(0.25, 0.05, 0.05, 0.55); c.fill()
    img.alpha_composite(layer(ground).filter(ImageFilter.GaussianBlur(2.2 * U)))
    def drop(c):
        c.translate(0, 2.2); silhouette(c); c.set_source_rgba(0.3, 0.06, 0.06, 0.45); c.fill()
    img.alpha_composite(layer(drop).filter(ImageFilter.GaussianBlur(1.8 * U)))

    # 2) 木色小腿（外八字）
    def legs(c):
        for sx in (-1, 1):
            cx = 54 + sx * 17
            c.move_to(cx - 3.2, 77); c.line_to(cx + 3.2, 77); c.line_to(cx + 2.2 + sx * 2.2, 86); c.line_to(cx - 1.2 + sx * 2.2, 86); c.close_path()
            g = cairo.LinearGradient(cx - 3, 0, cx + 3, 0)
            g.add_color_stop_rgb(0, 0.36, 0.22, 0.14); g.add_color_stop_rgb(0.45, 0.56, 0.37, 0.24); g.add_color_stop_rgb(1, 0.30, 0.18, 0.11)
            c.set_source(g); c.fill()
    img.alpha_composite(layer(legs))

    # 3) 机身：米白塑料，上亮下暗 + 左上受光
    def body(c):
        silhouette(c)
        c.set_line_width(2.4); c.set_line_join(cairo.LINE_JOIN_ROUND)
        g = cairo.LinearGradient(0, 22, 0, 79)
        g.add_color_stop_rgb(0, 1.00, 0.975, 0.94); g.add_color_stop_rgb(0.55, 0.97, 0.92, 0.85); g.add_color_stop_rgb(1, 0.86, 0.79, 0.70)
        c.set_source(g); c.fill_preserve(); c.stroke()
        silhouette(c); c.set_line_width(2.4)
        rg = cairo.RadialGradient(36, 34, 2, 36, 34, 52)
        rg.add_color_stop_rgba(0, 1, 1, 1, 0.55); rg.add_color_stop_rgba(1, 1, 1, 1, 0)
        c.set_source(rg); c.fill_preserve(); c.stroke()
    bimg = layer(body)
    # 细颗粒：塑料的磨砂质感
    rng = np.random.default_rng(3)
    n = rng.normal(0, 1, (M // 2, M // 2)).astype(np.float32)
    n = np.array(Image.fromarray(((n * 18) + 128).clip(0, 255).astype(np.uint8)).resize((M, M), Image.BILINEAR)).astype(np.float32) - 128
    b = np.array(bimg).astype(np.float32)
    b[..., :3] = (b[..., :3] + n[..., None] * 0.35).clip(0, 255)
    img.alpha_composite(Image.fromarray(b.astype(np.uint8), 'RGBA'))

    # 4) 机身边缘：沿整个外轮廓（含耳朵）取边 —— 顶部一圈亮边、底部一圈暗边，耳朵和机身之间没有接缝
    sil = np.array(layer(lambda c: (silhouette(c), c.set_source_rgb(1, 1, 1), c.set_line_width(2.4),
                                    c.fill_preserve(), c.stroke())))[..., 3].astype(np.float32) / 255
    sh = int(0.55 * U)
    below = np.zeros_like(sil); below[sh:] = sil[:-sh]        # 轮廓整体下移一点
    above = np.zeros_like(sil); above[:-sh] = sil[sh:]        # 轮廓整体上移一点
    top_edge = (sil * (1 - below)).clip(0, 1)
    bot_edge = (sil * (1 - above)).clip(0, 1)
    edge = np.zeros((M, M, 4), np.float32)
    hi = np.array(Image.fromarray((top_edge * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(0.25 * U))).astype(np.float32) / 255
    lo = np.array(Image.fromarray((bot_edge * 255).astype(np.uint8)).filter(ImageFilter.GaussianBlur(0.3 * U))).astype(np.float32) / 255
    edge[..., :3] = 255; edge[..., 3] = hi * 200 * sil
    img.alpha_composite(Image.fromarray(edge.astype(np.uint8), 'RGBA'))
    edge2 = np.zeros((M, M, 4), np.float32); edge2[..., 0] = 115; edge2[..., 1] = 84; edge2[..., 2] = 56
    edge2[..., 3] = lo * 130 * sil
    img.alpha_composite(Image.fromarray(edge2.astype(np.uint8), 'RGBA'))

    # 5) 耳朵的体积：耳朵外缘往后转的弧面稍暗，越往耳根越淡，到机身处完全消失
    def ear_shade(c):
        for side in (-1, 1):
            cx = EAR_CENTER[0] if side < 0 else 108 - EAR_CENTER[0]
            c.save(); ear_path(c, side); c.clip()
            c.push_group()
            g = cairo.RadialGradient(cx, EAR_CENTER[1] + 2, 4, cx, EAR_CENTER[1] + 2, 12)
            g.add_color_stop_rgba(0, 0, 0, 0, 0); g.add_color_stop_rgba(0.75, 0.45, 0.32, 0.22, 0.0); g.add_color_stop_rgba(1, 0.45, 0.32, 0.22, 0.16)
            c.set_source(g); c.paint()
            c.pop_group_to_source()
            fade = cairo.LinearGradient(0, 30, 0, 38)
            fade.add_color_stop_rgba(0, 0, 0, 0, 1); fade.add_color_stop_rgba(1, 0, 0, 0, 0)
            c.mask(fade); c.restore()
    img.alpha_composite(layer(ear_shade).filter(ImageFilter.GaussianBlur(0.3 * U)))

    # 6) 耳朵内侧：浅粉的凹面，耳尖处最深，往下渐渐融进米白机身（不画硬边）
    def inner_ears(c):
        for side in (-1, 1):
            cx = EAR_CENTER[0] if side < 0 else 108 - EAR_CENTER[0]
            c.save(); ear_path(c, side, 0.56, (EAR_CENTER[0], EAR_CENTER[1] + 1.2)) if side < 0 else ear_path(c, side, 0.56, (EAR_CENTER[0], EAR_CENTER[1] + 1.2))
            g = cairo.LinearGradient(cx, EAR_CENTER[1] - 8, cx, EAR_CENTER[1] + 7)
            g.add_color_stop_rgba(0, 0.86, 0.52, 0.48, 1); g.add_color_stop_rgba(0.55, 0.96, 0.72, 0.65, 0.95); g.add_color_stop_rgba(1, 0.99, 0.88, 0.80, 0.0)
            c.set_source(g); c.fill(); c.restore()
    img.alpha_composite(layer(inner_ears).filter(ImageFilter.GaussianBlur(0.2 * U)))

    # 7) 屏幕凹槽：深色边框 + 内阴影
    x, y, w, h, r = SCREEN
    def bezel(c):
        rr(c, x - 2.2, y - 2.2, w + 4.4, h + 4.4, r + 2)
        g = cairo.LinearGradient(0, y - 2, 0, y + h + 2)
        g.add_color_stop_rgb(0, 0.62, 0.55, 0.48); g.add_color_stop_rgb(1, 0.93, 0.88, 0.80)
        c.set_source(g); c.fill()
        rr(c, x - 1, y - 1, w + 2, h + 2, r + 1); c.set_source_rgb(0.13, 0.12, 0.12); c.fill()
    img.alpha_composite(layer(bezel))

    # 7) 关机的显像管：近黑的微凸玻璃，中间略亮、四角更暗
    def glass(c):
        rr(c, x, y, w, h, r)
        g = cairo.RadialGradient(x + w * 0.45, y + h * 0.42, 1, x + w * 0.5, y + h * 0.5, w * 0.72)
        g.add_color_stop_rgb(0, 0.20, 0.22, 0.24); g.add_color_stop_rgb(0.6, 0.11, 0.12, 0.13); g.add_color_stop_rgb(1, 0.04, 0.04, 0.05)
        c.set_source(g); c.fill()
    img.alpha_composite(layer(glass))
    def inner_shadow(c):
        rr(c, x, y, w, h, r); c.set_line_width(2.4); c.set_source_rgba(0, 0, 0, 0.85); c.stroke()
    sh = layer(inner_shadow).filter(ImageFilter.GaussianBlur(0.9 * U))
    mask = layer(lambda c: (rr(c, x, y, w, h, r), c.set_source_rgb(1, 1, 1), c.fill()))
    sh.putalpha(Image.fromarray(np.minimum(np.array(sh)[..., 3], np.array(mask)[..., 3])))
    img.alpha_composite(sh)

    # 8) 玻璃反光：左上一大片柔和的弧形高光 + 一道细的镜面反射 + 右下边缘的回光
    def glare(c):
        c.save(); rr(c, x, y, w, h, r); c.clip()
        c.move_to(x - 2, y + h * 0.62)
        c.curve_to(x + w * 0.18, y + h * 0.18, x + w * 0.55, y - 1, x + w + 2, y - 2)
        c.line_to(x - 2, y - 2); c.close_path()
        g = cairo.LinearGradient(x, y, x + w * 0.4, y + h * 0.5)
        g.add_color_stop_rgba(0, 1, 1, 1, 0.20); g.add_color_stop_rgba(1, 1, 1, 1, 0.03)
        c.set_source(g); c.fill(); c.restore()
    img.alpha_composite(layer(glare).filter(ImageFilter.GaussianBlur(0.35 * U)))
    def spec(c):
        c.save(); rr(c, x, y, w, h, r); c.clip()
        c.move_to(x + 3.2, y + h * 0.42); c.curve_to(x + 5, y + 6, x + 9, y + 3.4, x + 16, y + 2.8)
        c.set_line_width(1.1); c.set_source_rgba(1, 1, 1, 0.55); c.stroke()
        c.move_to(x + w - 4, y + h - 9); c.curve_to(x + w - 3, y + h - 5, x + w - 6, y + h - 3, x + w - 11, y + h - 2.6)
        c.set_line_width(0.7); c.set_source_rgba(1, 1, 1, 0.16); c.stroke()
        c.restore()
    img.alpha_composite(layer(spec).filter(ImageFilter.GaussianBlur(0.12 * U)))

    # 9) 右侧面板：两个金属旋钮 + 喇叭格栅
    def panel(c):
        for ky, ang in ((47.5, -0.9), (57, 0.5)):
            kx = PANEL_X + 4.5
            c.arc(kx, ky + 0.6, 3.6, 0, 2 * math.pi); c.set_source_rgba(0.35, 0.25, 0.18, 0.35); c.fill()
            c.arc(kx, ky, 3.6, 0, 2 * math.pi)
            g = cairo.RadialGradient(kx - 1.2, ky - 1.4, 0.3, kx, ky, 3.8)
            g.add_color_stop_rgb(0, 0.98, 0.97, 0.95); g.add_color_stop_rgb(0.55, 0.72, 0.70, 0.68); g.add_color_stop_rgb(1, 0.42, 0.40, 0.39)
            c.set_source(g); c.fill()
            c.arc(kx, ky, 2.3, 0, 2 * math.pi); c.set_source_rgba(0.25, 0.24, 0.23, 0.35); c.set_line_width(0.3); c.stroke()
            c.move_to(kx, ky); c.line_to(kx + math.cos(ang) * 2.6, ky + math.sin(ang) * 2.6)
            c.set_line_width(0.7); c.set_source_rgb(0.20, 0.19, 0.19); c.stroke()
        for i in range(4):
            gy = 63.5 + i * 2.1
            c.move_to(PANEL_X + 1.6, gy); c.line_to(PANEL_X + 7.6, gy)
            c.set_line_width(0.9); c.set_source_rgba(0.32, 0.25, 0.20, 0.75); c.stroke()
            c.move_to(PANEL_X + 1.6, gy + 0.55); c.line_to(PANEL_X + 7.6, gy + 0.55)
            c.set_line_width(0.4); c.set_source_rgba(1, 1, 1, 0.55); c.stroke()
    img.alpha_composite(layer(panel))

    # 10) 红色待机灯：关机但通着电
    def led_glow(c):
        c.arc(PANEL_X + 4.6, 74.2, 2.2, 0, 2 * math.pi); c.set_source_rgba(1, 0.15, 0.1, 0.55); c.fill()
    img.alpha_composite(layer(led_glow).filter(ImageFilter.GaussianBlur(0.9 * U)))
    def led(c):
        lx, ly = PANEL_X + 4.6, 74.2
        c.arc(lx, ly, 0.95, 0, 2 * math.pi)
        g = cairo.RadialGradient(lx - 0.3, ly - 0.3, 0.05, lx, ly, 1)
        g.add_color_stop_rgb(0, 1, 0.75, 0.7); g.add_color_stop_rgb(0.5, 0.95, 0.12, 0.10); g.add_color_stop_rgb(1, 0.55, 0.03, 0.03)
        c.set_source(g); c.fill()
    img.alpha_composite(layer(led))
    return img

def gradient_bg(size):
    s = cairo.ImageSurface(cairo.FORMAT_ARGB32, size, size); c = cairo.Context(s)
    g = cairo.LinearGradient(0, 0, size, size)
    g.add_color_stop_rgb(0, 1.0, 0.71, 0.30); g.add_color_stop_rgb(0.55, 1.0, 0.45, 0.24); g.add_color_stop_rgb(1, 0.93, 0.20, 0.43)
    c.set_source(g); c.paint()
    v = cairo.RadialGradient(size * 0.35, size * 0.3, 0, size * 0.5, size * 0.5, size * 0.75)
    v.add_color_stop_rgba(0, 1, 1, 1, 0.12); v.add_color_stop_rgba(1, 0, 0, 0, 0.12)
    c.set_source(v); c.paint()
    return to_img_sized(s, size)

def to_img_sized(s, size):
    a = np.frombuffer(s.get_data(), np.uint8).reshape(size, size, 4)
    return Image.fromarray(np.dstack([a[..., 2], a[..., 1], a[..., 0], a[..., 3]]).copy(), 'RGBA')

def scaled(master_img, scale, size):
    """把母版按 scale 绕中心缩放后，输出 size×size 的透明图"""
    big = master_img.resize((int(M * scale), int(M * scale)), Image.LANCZOS)
    canvas = Image.new('RGBA', (int(M * max(scale, 1)), int(M * max(scale, 1))), (0, 0, 0, 0))
    off = (canvas.width - big.width) // 2
    canvas.alpha_composite(big, (off, off))
    if scale > 1:
        cut = (canvas.width - M) // 2
        canvas = canvas.crop((cut, cut, cut + M, cut + M))
    else:
        c2 = Image.new('RGBA', (M, M), (0, 0, 0, 0)); o2 = (M - canvas.width) // 2; c2.alpha_composite(canvas, (o2, o2)); canvas = c2
    return canvas.resize((size, size), Image.LANCZOS)

def rounded_mask(size, radius_frac=0.22, margin_frac=0.04):
    big = size * 4
    m = Image.new('L', (big, big), 0)
    d = ImageDraw.Draw(m); mg = big * margin_frac
    d.rounded_rectangle((mg, mg, big - mg, big - mg), radius=big * radius_frac, fill=255)
    return m.resize((size, size), Image.LANCZOS)

FG_SCALE = 0.76   # 自适应前景：整台电视（含耳朵、阴影）落在 66dp 安全圆内
LEGACY_SCALE = 1.0

def legacy(mimg, size):
    bg = gradient_bg(size)
    bg.alpha_composite(scaled(mimg, LEGACY_SCALE, size))
    bg.putalpha(rounded_mask(size))
    return bg

def banner(mimg, w, h):
    s = cairo.ImageSurface(cairo.FORMAT_ARGB32, w, h); c = cairo.Context(s)
    g = cairo.LinearGradient(0, 0, w, h); g.add_color_stop_rgb(0, 0.08, 0.07, 0.08); g.add_color_stop_rgb(1, 0.02, 0.02, 0.03)
    c.set_source(g); c.paint()
    rg = cairo.RadialGradient(w * 0.24, h * 0.5, 0, w * 0.24, h * 0.5, w * 0.5)
    rg.add_color_stop_rgba(0, 1, 0.5, 0.25, 0.40); rg.add_color_stop_rgba(1, 1, 0.4, 0.3, 0)
    c.set_source(rg); c.paint()
    a = np.frombuffer(s.get_data(), np.uint8).reshape(h, w, 4)
    im = Image.fromarray(np.dstack([a[..., 2], a[..., 1], a[..., 0], a[..., 3]]).copy(), 'RGBA')
    t = int(h * 0.9)
    tv = scaled(mimg, 1.05, t)
    im.alpha_composite(tv, (int(w * 0.02), (h - t) // 2))
    d = ImageDraw.Draw(im)
    font = None
    for fp in ['/usr/share/fonts/truetype/google-fonts/Poppins-Bold.ttf', '/System/Library/Fonts/Supplemental/Arial Bold.ttf']:
        if os.path.exists(fp): font = ImageFont.truetype(fp, int(h * 0.31)); break
    font = font or ImageFont.load_default()
    tx = int(w * 0.50); ty = int(h * 0.52)
    d.text((tx, ty), "ZY", font=font, fill=(247, 247, 250, 255), anchor='lm')
    zw = d.textlength("ZY", font=font)
    # 「TV」用品牌渐变
    tw = int(d.textlength("TV", font=font)) + 4
    tm = Image.new('L', (w, h), 0); ImageDraw.Draw(tm).text((tx + zw, ty), "TV", font=font, fill=255, anchor='lm')
    grad = Image.new('RGBA', (w, h))
    gx = np.linspace(0, 1, w)[None, :, None]
    c0 = np.array([255, 158, 71]); c1 = np.array([242, 69, 115])
    x0 = (tx + zw) / w; x1 = (tx + zw + tw) / w
    tt = ((gx - x0) / max(x1 - x0, 1e-3)).clip(0, 1)
    rgb = (c0 * (1 - tt) + c1 * tt).repeat(h, axis=0)
    grad = Image.fromarray(np.dstack([rgb, np.full((h, w), 255)]).astype(np.uint8), 'RGBA')
    im.paste(grad, (0, 0), tm)
    return im

def main(root):
    mimg = master()
    R = os.path.join(root, 'app/src/main/res')
    for d, s in [('mdpi', 48), ('hdpi', 72), ('xhdpi', 96), ('xxhdpi', 144), ('xxxhdpi', 192)]:
        os.makedirs(f'{R}/mipmap-{d}', exist_ok=True)
        legacy(mimg, s).save(f'{R}/mipmap-{d}/ic_launcher.png')
        # 自适应图标前景：108dp × 密度
        fg = scaled(mimg, FG_SCALE, int(s * 108 / 48))
        fg.save(f'{R}/mipmap-{d}/ic_launcher_foreground.png')
    for d, (w, h) in [('mdpi', (160, 90)), ('hdpi', (240, 135)), ('xhdpi', (320, 180)), ('xxhdpi', (480, 270))]:
        os.makedirs(f'{R}/drawable-{d}', exist_ok=True)
        banner(mimg, w, h).save(f'{R}/drawable-{d}/app_banner.png')
    os.makedirs(os.path.join(root, 'docs'), exist_ok=True)
    legacy(mimg, 512).save(os.path.join(root, 'docs/icon-preview.png'))
    return mimg

if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
