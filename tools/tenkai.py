"""舗装の展開図（道路区域展開図・求積計算表）を測点の座標から作る（2026-12-19、107 若葉6丁目・108 長嶺南6丁目の作り方を道具にした）。

入力（JSON）:
  name        図の名前（例 "若葉6丁目(107)"）
  points      測点名 → [x, y]（m、平面）。tfv_to_areas.py や測量図から
  target      施工範囲（黄色範囲）を囲む測点名の並び。座標求積と塗り（旧名 boundary も読む）
  road        道路区域の外形（測点名 or [x,y]）。無ければ target。外形線・辺の延長・幅員はこれで測る
  blocks      求積の区画ごとの測点名の並び。四角形は「延長方向の辺 → 横断の辺 → 延長方向の辺 → 横断の辺」の順
              （p0→p1 と p2→p3 が延長、p1→p2 と p3→p0 が幅員）。三角形は p0→p1 を底辺とする
  centerlines [{"name": "本線", "pts": [測点名 or [x,y], ...], "pitch": 20, "extra": [{"name": "二重断面B-B", "s": 43.6}], "max_w": 15}]
              max_w（m）を超える幅員は書かない（支線の断面が本線に沿って抜けた等）
  block       表題欄（工事名・図面名・作成日・業者名）
  min_edge    この長さ（m）以上の境界の辺に延長を書く（既定 5）

出力: モデル空間に範囲・塗り・中心線・測点・幅員・辺の延長・区画番号・測点名、A3 横のレイアウトに拡大ビューポート・求積計算表・表題欄。
"""

from __future__ import annotations

import json
import math
import sys
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path


def _r2(v: float) -> float:
    return float(Decimal(str(round(v, 6))).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))

from sheet_text import rect_corners, text_width_drawn, title_block, wrap_text

VIEW = (20.0, 296.0, 20.0, 278.0)      # 紙の上の図の欄（mm）: x0, x1, y0, y1
TABLE_X = (301.5, 403.5)
TEXT_H = 2.5                            # 紙の上の字の高さ（mm）
SCALES = (50, 100, 150, 200, 250, 300, 500, 1000, 2500)
CIRCLED = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳"
LAYERS = {"TARGET_FILL": 2, "AREA_BOUNDARY": 1, "CENTERLINE": 5, "STATIONS": 7, "DIM_LENGTH": 7,
          "DIM_WIDTH": 6, "BLOCK_DIV": 4, "SURVEY_PTS": 8, "CALC_TABLE": 7, "FRAME": 7, "VIEWPORTS": 8}


# ---- 幾何（純関数） ----

def resolve(pts, points: dict) -> list[tuple[float, float]]:
    """測点名か [x, y] の並びを座標にする。知らない測点名は KeyError。"""
    out = []
    for p in pts:
        if isinstance(p, str):
            if p not in points:
                raise KeyError(f"測点 {p} が points に無い")
            p = points[p]
        out.append((float(p[0]), float(p[1])))
    return out


def shoelace(q) -> float:
    """座標求積（多角形の面積、m2）。"""
    return abs(sum(a[0] * b[1] - b[0] * a[1] for a, b in zip(q, q[1:] + q[:1]))) / 2.0


def polyline_length(q) -> float:
    return sum(math.dist(a, b) for a, b in zip(q, q[1:]))


def point_at(q, s: float) -> tuple[float, float, float, float]:
    """折れ線の始点から s（m）の点と、その所の進む向きの単位ベクトル。端を越えたら端の向きで延ばす。"""
    if len(q) < 2:
        raise ValueError("中心線は2点以上")
    acc = 0.0
    for i, (a, b) in enumerate(zip(q, q[1:])):
        L = math.dist(a, b)
        if L == 0:
            continue
        if s <= acc + L or i == len(q) - 2:
            t = (s - acc) / L
            ux, uy = (b[0] - a[0]) / L, (b[1] - a[1]) / L
            return a[0] + ux * L * t, a[1] + uy * L * t, ux, uy
        acc += L
    raise ValueError("中心線の長さが 0")


def station_list(total: float, pitch: float = 20.0, extra=(), start_label: str = "起点", end_label: str = "終点") -> list[tuple[str, float]]:
    """測点（名前, 起点からの距離）。起点 No.0・pitch ごとの No.k・終点・追加の断面（名前 (No.k+r m)）。距離順。"""
    if pitch <= 0:
        raise ValueError("pitch は正")
    out = [(f"{start_label} No.0", 0.0)]
    k = 1
    while k * pitch < total - 1e-6:
        out.append((f"No.{k} ({k * pitch:g}m)", k * pitch))
        k += 1
    out.append((f"{end_label} ({total:.2f}m)", total))
    for e in extra:
        s = float(e["s"])
        if not 0 <= s <= total:
            raise ValueError(f"追加の断面 {e['name']} の位置 {s} が中心線の外")
        n, r = divmod(s, pitch)
        out.append((f"{e['name']} (No.{int(n)}+{r:.1f}m)", s))
    return sorted(out, key=lambda x: x[1])


def section_width(poly, x: float, y: float, ux: float, uy: float):
    """(x, y) を通り向き (ux, uy) に直角な線が範囲の多角形を切る、中心をはさむ一番近い2点と幅員。切らなければ None。"""
    nx, ny = -uy, ux
    hits = []
    for a, b in zip(poly, poly[1:] + poly[:1]):
        ex, ey = b[0] - a[0], b[1] - a[1]
        den = nx * ey - ny * ex
        if abs(den) < 1e-12:
            continue
        wx, wy = a[0] - x, a[1] - y
        u = (wx * ey - wy * ex) / den          # 直角の線の上の位置
        v = (wx * ny - wy * nx) / den          # 辺の上の位置 0..1
        if -1e-9 <= v <= 1 + 1e-9:
            hits.append(u)
    neg = [u for u in hits if u < -1e-9]
    pos = [u for u in hits if u > 1e-9]
    if not neg or not pos:
        return None
    u0, u1 = max(neg), min(pos)
    return (x + nx * u0, y + ny * u0), (x + nx * u1, y + ny * u1), u1 - u0


def station_width(poly, q, s: float, total: float, max_w: float = 15.0):
    """測点 s の幅員。起点・終点は範囲の辺の上に乗りやすいので 1 cm 内側で測る。
    max_w（m）を超える幅は、断面が別の道路に沿って抜けたもの（支線の起点が本線の中など）として None。"""
    se = min(max(s, 0.01), max(total - 0.01, 0.0))
    x, y, ux, uy = point_at(q, se)
    sec = section_width(poly, x, y, ux, uy)
    if sec is None or sec[2] > max_w:
        return None
    return sec


def block_row(i: int, names: list[str], points: dict) -> dict:
    """求積の1区画の行。四角形: L＝延長方向の2辺の平均、W＝両端の幅員（延長方向に直角、最小-最大）。三角形: L＝底辺、h＝2A/L。"""
    q = resolve(names, points)
    A = shoelace(q)
    d = [math.dist(a, b) for a, b in zip(q, q[1:] + q[:1])]
    if len(q) == 4:
        # 延長方向 u＝延長の2辺の向きの平均。L＝2辺を u に投影した長さの平均、W＝両端の幅を u に直角に測る（幅員の定義）
        ux, uy = (q[1][0] - q[0][0]) + (q[2][0] - q[3][0]), (q[1][1] - q[0][1]) + (q[2][1] - q[3][1])
        n = math.hypot(ux, uy) or 1.0
        ux, uy = ux / n, uy / n
        along = [p[0] * ux + p[1] * uy for p in q]
        cross = [-p[0] * uy + p[1] * ux for p in q]
        L = (abs(along[1] - along[0]) + abs(along[2] - along[3])) / 2
        w0, w1 = sorted((abs(cross[1] - cross[2]), abs(cross[0] - cross[3])))
        dims = f"L={L:.1f}m / W={w0:.1f}-{w1:.1f}m" if round(w0, 1) != round(w1, 1) else f"L={L:.1f}m / W={w0:.1f}m"
    elif len(q) == 3:
        L = d[0]
        dims = f"L={L:.1f}m / 三角形 h={2 * A / L:.1f}m" if L > 0 else "三角形"
    else:
        L = None
        dims = f"{len(q)}角形"
    no = CIRCLED[i] if i < len(CIRCLED) else str(i + 1)
    return {"no": no, "names": "-".join(names), "L": L, "dims": dims, "area": _r2(A)}


def target_of(spec: dict) -> list:
    t = spec.get("target", spec.get("boundary"))
    if not t:
        raise KeyError("target（施工範囲の測点名）が無い")
    return t


def calc_table(spec: dict) -> dict:
    """求積計算表の行と合計。区画の合計と範囲の座標求積が 0.05 m2 より違えば warn に書く（区画の取り忘れ・重なり）。"""
    pts = spec["points"]
    rows = [block_row(i, b, pts) for i, b in enumerate(spec.get("blocks", []))]
    whole = _r2(shoelace(resolve(target_of(spec), pts)))
    blocks_sum = _r2(sum(r["area"] for r in rows))
    warn = None
    if rows and abs(blocks_sum - whole) > 0.05:
        warn = f"区画の合計 {blocks_sum:.2f} m2 と範囲の座標求積 {whole:.2f} m2 が違う"
    return {"rows": rows, "area": whole, "blocks_sum": blocks_sum, "warn": warn}


def choose_scale(q, view=VIEW, margin: float = 3.0) -> int:
    xs, ys = [p[0] for p in q], [p[1] for p in q]
    need = max((max(xs) - min(xs) + margin) / (view[1] - view[0]), (max(ys) - min(ys) + margin) / (view[3] - view[2])) * 1000
    return next((s for s in SCALES if s >= need), SCALES[-1])


def readable(ang: float) -> float:
    """字が逆さにならない角度（-90 < ang <= 90）。"""
    ang = (ang + 180) % 360 - 180
    if ang > 90:
        ang -= 180
    elif ang <= -90:
        ang += 180
    return ang


def label_box(t: str, x: float, y: float, h: float, ang: float, al: str):
    """字の外形（四隅）。al: L＝(x, y) から字の進む向きへ、R＝(x, y) で終わる、C＝(x, y) が中心。"""
    w = text_width_drawn(t, h)
    ca, sa = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    off = {"L": w / 2, "R": -w / 2, "C": 0.0}[al]
    return rect_corners(x + ca * off, y + sa * off, w + h * 0.3, h * 1.3, ang)


def place_labels(msp, wants, closed, open_, A_, tries: int = 6) -> list[str]:
    """字を、押し出す向き (dx, dy) へ th×1.0 ずつ逃がしながら、先に置いた字と線（道路区域・施工範囲・中心線）に重ならない所へ置く。
    どこにも置けなかった字（重なったまま置いた字）を返す。"""
    from shapely.geometry import LineString, Polygon
    obst = [LineString(list(q) + [q[0]]) for q in closed if len(q) >= 3] + [LineString(q) for q in open_ if len(q) >= 2]
    placed = []
    bad = []
    for t, x, y, dx, dy, h, layer, ang, al in wants:
        best = None
        for k in range(tries):
            px, py = x + dx * h * k, y + dy * h * k
            box = Polygon(label_box(t, px, py, h, ang, al))
            if not any(box.intersects(o) for o in placed) and not any(box.intersects(o) for o in obst):
                best = (px, py, box)
                break
        if best is None:
            bad.append(t)
            best = (x, y, Polygon(label_box(t, x, y, h, ang, al)))
        px, py, box = best
        placed.append(box)
        align = {"L": A_.MIDDLE_LEFT, "R": A_.MIDDLE_RIGHT, "C": A_.MIDDLE_CENTER}[al]
        msp.add_text(t, height=h, rotation=ang, dxfattribs={"layer": layer}).set_placement((px, py), align=align)
        if (px, py) != (x, y):                                    # 逃がしたら元の所へ引出線
            msp.add_line((x - dx * h * 0.3, y - dy * h * 0.3), (px - dx * h * 0.5, py - dy * h * 0.5), dxfattribs={"layer": layer})
    return bad


# ---- DXF ----

def write_tenkai_dxf(spec: dict, out: Path) -> dict:
    import ezdxf
    A_ = ezdxf.enums.TextEntityAlignment
    pts = spec["points"]
    target = resolve(target_of(spec), pts)
    poly = resolve(spec["road"], pts) if spec.get("road") else target
    scale = int(spec.get("scale") or choose_scale(poly + target + [p for c in spec.get("centerlines", []) for p in resolve(c["pts"], pts)]))
    th = TEXT_H * scale / 1000
    doc = ezdxf.new("R2010", setup=True)
    doc.header["$INSUNITS"] = 6
    doc.styles.get("Standard").dxf.font = "msgothic.ttc"
    for n, c in LAYERS.items():
        doc.layers.add(n, color=c)
    msp = doc.modelspace()

    def text(t, x, y, h, layer, rot=0.0, al=A_.MIDDLE_CENTER):
        msp.add_text(str(t), height=h, rotation=rot, dxfattribs={"layer": layer}).set_placement((x, y), align=al)

    # 道路区域の外形と施工範囲の塗り
    msp.add_lwpolyline(poly, close=True, dxfattribs={"layer": "AREA_BOUNDARY"})
    msp.add_lwpolyline(target, close=True, dxfattribs={"layer": "TARGET_FILL"})
    h_ = msp.add_hatch(color=2, dxfattribs={"layer": "TARGET_FILL"})
    h_.paths.add_polyline_path(target, is_closed=True)
    h_.transparency = 0.6
    # 区画
    tbl = calc_table(spec)
    for b, r in zip(spec.get("blocks", []), tbl["rows"]):
        q = resolve(b, pts)
        msp.add_lwpolyline(q, close=True, dxfattribs={"layer": "BLOCK_DIV"})
        cx, cy = sum(p[0] for p in q) / len(q), sum(p[1] for p in q) / len(q)
        text(r["no"], cx, cy, th * 1.4, "BLOCK_DIV")
    # 測点
    used = {n for b in [target_of(spec), spec.get("road") or [], *spec.get("blocks", [])] for n in b if isinstance(n, str)}
    for n in sorted(used):
        x, y = pts[n]
        msp.add_circle((x, y), th * 0.25, dxfattribs={"layer": "SURVEY_PTS"})
        text(n, x + th * 0.4, y + th * 0.4, th * 0.8, "SURVEY_PTS", al=A_.BOTTOM_LEFT)
    wants = []     # 置き場所を後で決める字（重ならない所へ逃がす）
    cls = [resolve(c["pts"], pts) for c in spec.get("centerlines", [])]
    # 境界の辺の延長
    cxp, cyp = sum(p[0] for p in poly) / len(poly), sum(p[1] for p in poly) / len(poly)
    for a, b in zip(poly, poly[1:] + poly[:1]):
        L = math.dist(a, b)
        if L < float(spec.get("min_edge", 5.0)):
            continue
        mx, my = (a[0] + b[0]) / 2, (a[1] + b[1]) / 2
        nx, ny = -(b[1] - a[1]) / L, (b[0] - a[0]) / L
        if (mx - cxp) * nx + (my - cyp) * ny < 0:          # 外向きに
            nx, ny = -nx, -ny
        ang = readable(math.degrees(math.atan2(b[1] - a[1], b[0] - a[0])))
        wants.append((f"{L:.2f}m", mx + nx * th * 1.2, my + ny * th * 1.2, nx, ny, th, "DIM_LENGTH", ang, "C"))
    # 中心線・測点・幅員
    stations_out = []
    for ci, c in enumerate(spec.get("centerlines", [])):
        q = resolve(c["pts"], pts)
        msp.add_lwpolyline(q, dxfattribs={"layer": "CENTERLINE", "linetype": "CENTER"})
        total = polyline_length(q)
        pre = "" if ci == 0 else c.get("name", f"支線{ci}")
        sts = station_list(total, float(c.get("pitch", 20)), c.get("extra", []),
                           start_label=f"{pre}起点", end_label=f"{pre}終点")
        for label, s in sts:
            x, y, ux, uy = point_at(q, s)
            nx, ny = -uy, ux
            msp.add_circle((x, y), th * 0.3, dxfattribs={"layer": "STATIONS"})
            sec = station_width(poly, q, s, total, float(c.get("max_w", 15.0)))
            ang = readable(math.degrees(math.atan2(ny, nx)))
            ca, sa = math.cos(math.radians(ang)), math.sin(math.radians(ang))
            if sec:
                pa, pb, w = sec
                msp.add_line(pa, pb, dxfattribs={"layer": "DIM_WIDTH"})
                # 測点名は -n 側の辺の外、幅員は +n 側の辺の外。どちらも断面の線の延長上に、道路の外へ向けて書く（線と重ねない）
                du_a = (pa[0] - x) * nx + (pa[1] - y) * ny
                minus, plus = (pa, pb) if du_a < 0 else (pb, pa)
            else:
                tick = th * 1.5
                minus, plus = (x - nx * tick, y - ny * tick), (x + nx * tick, y + ny * tick)
                msp.add_line(minus, plus, dxfattribs={"layer": "STATIONS"})
            gap = th * 0.6
            out_plus = A_.MIDDLE_LEFT if ca * nx + sa * ny > 0 else A_.MIDDLE_RIGHT     # 字の進む向きが +n なら左寄せ
            out_minus = A_.MIDDLE_RIGHT if out_plus == A_.MIDDLE_LEFT else A_.MIDDLE_LEFT
            msp.add_line(minus, (minus[0] - nx * gap * 0.8, minus[1] - ny * gap * 0.8), dxfattribs={"layer": "STATIONS"})
            wants.append((label, minus[0] - nx * gap, minus[1] - ny * gap, -nx, -ny, th, "STATIONS", ang,
                          "L" if out_minus == A_.MIDDLE_LEFT else "R"))
            if sec:
                wants.append((f"W={sec[2]:.2f}", plus[0] + nx * gap, plus[1] + ny * gap, nx, ny, th, "DIM_WIDTH", ang,
                              "L" if out_plus == A_.MIDDLE_LEFT else "R"))
            stations_out.append({"label": label, "s": _r2(s), "w": _r2(sec[2]) if sec else None})

    collisions = place_labels(msp, wants, [poly, target], cls, A_)

    # A3 横のレイアウト
    lay = doc.layouts.get("Layout1")
    lay.page_setup(size=(420, 297), margins=(0, 0, 0, 0), units="mm")
    F = {"layer": "FRAME"}
    lay.add_lwpolyline([(15, 15), (405, 15), (405, 282), (15, 282)], close=True, dxfattribs=F)
    lay.add_line((300, 15), (300, 282), dxfattribs=F)
    xs, ys = [p[0] for p in poly + target], [p[1] for p in poly + target]
    vx0, vx1, vy0, vy1 = VIEW
    vp = lay.add_viewport(center=((vx0 + vx1) / 2, (vy0 + vy1) / 2), size=(vx1 - vx0, vy1 - vy0),
                          view_center_point=((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2),
                          view_height=(vy1 - vy0) * scale / 1000, dxfattribs={"layer": "VIEWPORTS"})
    vp.frozen_layers = ["CALC_TABLE"]
    H = TEXT_H

    def T(t, x, y, h=H, al=A_.BOTTOM_LEFT):
        lay.add_text(str(t), height=h, dxfattribs={"layer": "CALC_TABLE"}).set_placement((x, y), align=al)

    T(f"{spec.get('name', '')} 求積計算表", 312, 268, 5.0)
    x0, x1 = TABLE_X
    cols = [("番号", 9.0, False), ("構成測点", 33.0, False), ("延長・幅員", 40.0, False), ("面積(m2)", 20.0, True)]
    body = [[c[0] for c in cols]] + [[r["no"], r["names"], r["dims"], f"{r['area']:.2f}"] for r in tbl["rows"]]
    body.append(["計", "施工範囲 座標求積", "", f"{tbl['area']:.2f}"])
    lh, px, py = H * 1.35, 1.0, 1.5
    xsb = [x0]
    for c in cols[:-1]:
        xsb.append(xsb[-1] + c[1])
    xsb.append(x1)
    yy = 258.0
    top = yy
    lay.add_line((x0, yy), (x1, yy), dxfattribs=F)
    wrapped = []
    for r in body:
        cells = [wrap_text(str(v), H, xsb[j + 1] - xsb[j] - 2 * px) for j, v in enumerate(r)]
        wrapped += [str(v) for v, ls in zip(r, cells) if len(ls) > 1]
        rh = max(len(c) for c in cells) * lh - (lh - H) + 2 * py
        for j, ls in enumerate(cells):
            for k, l_ in enumerate(ls):
                ty = yy - py - H - k * lh
                if cols[j][2]:
                    T(l_, xsb[j + 1] - px, ty, al=A_.BOTTOM_RIGHT)
                else:
                    T(l_, xsb[j] + px, ty)
        yy -= rh
        lay.add_line((x0, yy), (x1, yy), dxfattribs=F)
    for xx in xsb:
        lay.add_line((xx, top), (xx, yy), dxfattribs=F)
    if tbl["warn"]:
        T("※ " + tbl["warn"], x0 + px, yy - 6)
    # 縮尺バー・方位
    L = 2.0 if scale <= 50 else 5.0 if scale <= 200 else 10.0
    bx, by, bl = 24.0, 24.0, L / (scale / 1000)
    for i in range(4):
        qq = [(bx + bl / 4 * i, by), (bx + bl / 4 * (i + 1), by), (bx + bl / 4 * (i + 1), by + 1.5), (bx + bl / 4 * i, by + 1.5)]
        lay.add_lwpolyline(qq, close=True, dxfattribs=F)
        if i % 2 == 0:
            lay.add_hatch(color=7, dxfattribs=F).paths.add_polyline_path(qq, is_closed=True)
    for v in (0, L / 2, L):
        lay.add_text(f"{v:g}m", height=H, dxfattribs=F).set_placement((bx + v / (scale / 1000), by + 2.8), align=A_.BOTTOM_CENTER)
    lay.add_text(f"S=1/{scale}", height=H, dxfattribs=F).set_placement((bx + bl + 4, by))
    nx_, ny_ = 290.0, 24.0
    lay.add_lwpolyline([(nx_ - 3, ny_), (nx_, ny_ + 11), (nx_ + 3, ny_), (nx_, ny_ + 3.5)], close=True, dxfattribs=F)
    lay.add_text("N", height=H, dxfattribs=F).set_placement((nx_, ny_ + 12.5), align=A_.BOTTOM_CENTER)
    b = dict(spec.get("block", {}))
    b.setdefault("図面種類", "舗装展開図")
    b.setdefault("図面名", spec.get("name", ""))
    b.setdefault("図番", "1")
    title_block(lay, b, f"1/{scale}", h=H)
    out = Path(out)
    out.parent.mkdir(parents=True, exist_ok=True)
    doc.saveas(out)
    return {"scale": scale, "table": tbl, "stations": stations_out, "wrapped": wrapped, "collisions": collisions}


def main(argv=None) -> int:
    import argparse
    ap = argparse.ArgumentParser(description="測点の座標から舗装展開図（範囲・測点・幅員・求積計算表）の DXF を作る")
    ap.add_argument("spec", help="展開図の JSON（points・target・road・blocks・centerlines・block）")
    ap.add_argument("out", help="出力 DXF")
    ap.add_argument("--pdf", help="Layout1 を A3 横の PDF にも書く")
    a = ap.parse_args(argv)
    spec = json.loads(Path(a.spec).read_text(encoding="utf-8"))
    res = write_tenkai_dxf(spec, Path(a.out))
    t = res["table"]
    for r in t["rows"]:
        print(f"{r['no']} {r['names']}  {r['dims']}  {r['area']:.2f} m2")
    print(f"範囲 {t['area']:.2f} m2（区画の合計 {t['blocks_sum']:.2f}）  S=1/{res['scale']}")
    for s in res["stations"]:
        print(f"  {s['label']}  W={s['w']}")
    if t["warn"]:
        print("注意:", t["warn"])
    if res["collisions"]:
        print("重なったまま置いた字（PDF を見て、spec の min_edge・max_w・scale か測点の追加で直す）:", "、".join(res["collisions"]))
    if a.pdf:
        from route_dxf import layouts_to_pdf
        layouts_to_pdf(Path(a.out), Path(a.pdf), ["Layout1"])
        print("PDF:", a.pdf)
    return 1 if t["warn"] else 0


if __name__ == "__main__":
    sys.exit(main())
