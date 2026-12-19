"""区画線数量図: 施工範囲ごとの区画線の数量（展開図の寸法から）・内訳表・図の中のラベル。

kiseizu_grid.py から分けた（2026-12-19）。決まりごと（丸め・ラベル・呼び名）は
construction-skills の kumamoto-koji-shorui-goui「区画線」の項。
"""

from __future__ import annotations

import json
import math
import re
from pathlib import Path

import numpy as np
from PIL import Image

from sheet_text import *  # noqa: F401,F403
from sheet_text import text_width, title_block, text_width_drawn, fit_text, wrap_text, white_box_rot, rect_corners, layout_text_collisions, add_label_block


def area_points(area: dict) -> list[tuple[float, float]]:
    """道路に沿った座標（s = 道路の向きに進む m、t = 左（向きから見て）へ m）の頂点を方眼の xy に直す。
    area: {anchor: [x, y], angle: 道路の向き（度、東 0・北 90）, pts: [[s, t], ...]}"""
    a = math.radians(area.get("angle", 0.0))
    ax, ay = area["anchor"]
    ca, sa = math.cos(a), math.sin(a)
    return [(ax + s_ * ca - t * sa, ay + s_ * sa + t * ca) for s_, t in area["pts"]]


def polygon_area(pts) -> float:
    return abs(sum(x0 * y1 - x1 * y0 for (x0, y0), (x1, y1) in zip(pts, pts[1:] + pts[:1]))) / 2


MARK_TABLE_WRAPPED: dict = {}   # 区画線の表で欄に収まらず折り返した字（項目名の長い行は許す）。レイアウト名 → 字のリスト

MARK_ROUND = {"外側線": 0.1, "中央線": 0.1}   # 線種ごとの計上の丸め（m）。区間ごとに 10cm 単位で四捨五入（2026-12-19 ユーザー）


MARK_SEG_LABEL = ("外側線", "中央線")   # 図のラベルに区間ごとの延長 L= を書く線種（2026-12-19 ユーザー「中央線もだな」）


def round_half_up(v: float, step: float) -> float:
    """step 単位の四捨五入（6.05 → 6.1）。float の偶数丸め・2進誤差を避けて Decimal で丸める。"""
    from decimal import Decimal, ROUND_HALF_UP
    q = Decimal(str(step))
    return float((Decimal(str(round(v, 6))) / q).quantize(Decimal(1), rounding=ROUND_HALF_UP) * q)


def mark_quantities(area: dict) -> list[dict]:
    """施工範囲（area["pts"]、道路沿いの s,t）にかかる区画線（area["marks"]）を1本ずつ数える。
    線は幅の半分でも範囲にかかれば打ち直す（範囲を w/2 広げて切る）。
    - edge [i, j]：範囲の頂点 i〜j の辺の長さ（展開図の寸法。外側線が範囲の縁を通る所）
    - pts だけ：範囲の中の長さ（実線。端は展開図の寸法で決めた s で書く）
    - dashes（[[s0,s1],...] と t）：範囲にかかる本数 × unit（破線は1本 L=1.0 で数える。2026-12-19 ユーザー）
    - length：範囲にかかれば1か所その長さ（T字・停止線・囲み）
    返り値 [{kind, code, item, qty, count, unit, note, geoms: [[(s,t),...]]（範囲の中の部分）}]、qty 0 は外す。"""
    from shapely import segmentize
    from shapely.geometry import LineString, Point, Polygon
    from shapely.ops import nearest_points
    poly = Polygon(area["pts"])
    rows = []
    for m in area.get("marks", []):
        clip = poly.buffer(m.get("w", 0.15) / 2, join_style=2)
        geoms, count = [], 0
        if "edge" in m:
            # 展開図の辺そのもの（外側線・角の外側線）：長さは展開図の寸法どおり。航空写真から m を拾わない（2026-12-19 ユーザー）
            i0, i1 = m["edge"]
            ep = [tuple(area["pts"][k_ % len(area["pts"])]) for k_ in range(i0, i1 + 1)]
            geoms = [ep]
            qty = round(LineString(ep).length, 2)
            count = 1
        elif "dashes" in m:
            for a, b in m["dashes"]:
                ls = LineString([(a, m["t"]), (b, m["t"])])
                if ls.intersects(clip):
                    count += 1
                    geoms.append([(a, m["t"]), (b, m["t"])])
            qty = count * m.get("unit", 1.0)
        else:
            pts = list(m["pts"]) + ([m["pts"][0]] if m.get("closed") else [])
            ls = LineString(pts)
            inter = ls.intersection(clip)
            if "length" in m:
                count = 1 if ls.intersects(clip) else 0
                qty = m["length"] * count
                if count:
                    geoms.append([tuple(p) for p in pts])
            else:
                parts = getattr(inter, "geoms", [inter])
                geoms = []
                for g_ in parts:
                    if g_.geom_type != "LineString" or g_.length < 1e-9:
                        continue
                    # 広げた分は長さに入れない：範囲の外の点は範囲の縁へ寄せてから測る
                    cs = [c if poly.covers(Point(c)) else nearest_points(poly, Point(c))[0].coords[0]
                          for c in segmentize(g_, 0.25).coords]
                    cs = [c for k_, c in enumerate(cs) if k_ == 0 or math.dist(c, cs[k_ - 1]) > 1e-9]
                    if len(cs) >= 2:
                        geoms.append(cs)
                qty = round(sum(LineString(g).length for g in geoms), 2)
                count = len(geoms)
        if m.get("draw") and qty > 1e-9:
            # 図は実際の白線の位置（写真でなぞった線）を範囲で切って描く。数量は上の展開図の寸法のまま
            dr = clip_line(m["draw"], poly, m.get("w", 0.15))
            if dr:
                geoms = dr
        step = MARK_ROUND.get(mark_type(m))
        if step and qty > 1e-9:
            qty = round_half_up(qty, step)
        if qty > 1e-9:
            rows.append({"kind": m.get("kind", ""), "type": mark_type(m), "code": m.get("code", ""), "item": m.get("item", ""), "qty": round(qty, 2),
                         "count": count, "unit": "m", "note": m.get("note", ""), "geoms": geoms,
                         "color": m.get("color", 3), "dash": "dashes" in m})
    return rows


def fillet_line(corner, ua, ub, r: float, la: float = 30.0, lb: float = 30.0, step_deg: float = 7.5) -> list:
    """2本の線（corner から ua 向き・ub 向きに伸びる。ua・ub は単位ベクトルで直交に近い）に接する半径 r の円弧で
    角を丸めた折れ線：ua 側の遠い端 → 接点 → 円弧 → 接点 → ub 側の遠い端。交差点の外側線の隅切り（R）を描く。"""
    cx, cy = corner
    (ax, ay), (bx, by) = ua, ub
    cos_t = max(-1.0, min(1.0, ax * bx + ay * by))
    half = math.acos(cos_t) / 2
    d = r / math.tan(half)                                   # 角から接点まで
    ta, tb = (cx + ax * d, cy + ay * d), (cx + bx * d, cy + by * d)
    bis = (ax + bx, ay + by)
    nb = math.hypot(*bis)
    k = r / math.sin(half) / nb
    o = (cx + bis[0] * k, cy + bis[1] * k)                   # 円の中心（二等分線の上）
    a0 = math.atan2(ta[1] - o[1], ta[0] - o[0])
    a1 = math.atan2(tb[1] - o[1], tb[0] - o[0])
    da = (a1 - a0 + math.pi) % (2 * math.pi) - math.pi        # 短い方を回る
    n = max(2, int(abs(math.degrees(da)) / step_deg) + 1)
    arc = [(o[0] + r * math.cos(a0 + da * i / n), o[1] + r * math.sin(a0 + da * i / n)) for i in range(n + 1)]
    return [(cx + ax * la, cy + ay * la)] + arc + [(cx + bx * lb, cy + by * lb)]


def fit_fillet_r(corner, ua, ub, pts, rmin: float = 0.3, rmax: float = 15.0) -> float:
    """写真でなぞった隅切りの点に、いちばん合う円弧の半径（中心が二等分線の上を動く 1 変数の当てはめ）。"""
    cx, cy = corner
    bis = (ua[0] + ub[0], ua[1] + ub[1])
    nb = math.hypot(*bis)
    half = math.acos(max(-1.0, min(1.0, ua[0] * ub[0] + ua[1] * ub[1]))) / 2

    def err(r):
        k = r / math.sin(half) / nb
        o = (cx + bis[0] * k, cy + bis[1] * k)
        return sum((math.dist(o, q) - r) ** 2 for q in pts)
    lo, hi = rmin, rmax
    for _ in range(80):                                      # 黄金分割で 1 変数の最小
        m1, m2 = lo + (hi - lo) * 0.382, lo + (hi - lo) * 0.618
        if err(m1) < err(m2):
            hi = m2
        else:
            lo = m1
    return round((lo + hi) / 2, 2)


def clip_line(pts, poly, w: float = 0.15) -> list:
    """線を、幅の半分だけ広げた範囲で切り、範囲の外へはみ出た端は範囲の縁へ寄せる。返り値は [[(s,t),...]]。"""
    from shapely import segmentize
    from shapely.geometry import LineString, Point
    from shapely.ops import nearest_points
    inter = LineString(pts).intersection(poly.buffer(w / 2, join_style=2))
    out = []
    for g_ in getattr(inter, "geoms", [inter]):
        if g_.geom_type != "LineString" or g_.length < 1e-9:
            continue
        cs = [c if poly.covers(Point(c)) else nearest_points(poly, Point(c))[0].coords[0] for c in segmentize(g_, 0.25).coords]
        cs = [c for k_, c in enumerate(cs) if k_ == 0 or math.dist(c, cs[k_ - 1]) > 1e-9]
        if len(cs) >= 2:
            out.append(cs)
    return out


def mark_type(m: dict) -> str:
    """線種（内訳のまとめ方。2026-12-19 ユーザー「内訳は線種ごとにしろ」）。type が無ければ kind の「(」「 」より前。"""
    if m.get("type"):
        return m["type"]
    k = m.get("kind", "")
    for sep in ("(", "（", " "):
        k = k.split(sep)[0]
    return k


def mark_by_type(rows: list[dict]) -> list[dict]:
    """線種ごとの内訳。並びは単価番号順、同じ番号の中は出てきた順（2026-12-19 ユーザー「単価番号順にソート」）。
    図の番号ラベル（draw_marks）も同じ並びで振る。破線は本数、ほかは長さ。"""
    out: dict = {}
    for r in rows:
        t = out.setdefault(r["type"], {"type": r["type"], "code": r["code"], "item": r["item"], "qty": 0.0, "count": 0, "dash": r["dash"]})
        t["qty"] = round(t["qty"] + r["qty"], 2)
        t["count"] += r["count"]
    return sorted(out.values(), key=lambda t: str(t["code"]))


def mark_spec(item: str) -> str:
    """図面の線種に添える規格：「区画線 溶融式 実線15cm」→「実線 W=15cm」、「路面カラー 高耐久性溶融式 30cm幅 …」→「カラー W=30cm」。"""
    import re
    w = re.search(r"(\d+)\s*(?:cm|ｃｍ|ｃm)", item)
    kind = next((k for k in ("破線", "実線", "ゼブラ", "矢印") if k in item), "カラー" if "カラー" in item else "")
    if kind == "カラー":                 # 線種（路面カラー標示）に色の種類は出ているので規格は幅だけ
        return f"W={w.group(1)}cm" if w else ""
    return f"{kind} W={w.group(1)}cm" if w else kind


def mark_totals(rows: list[dict]) -> list[dict]:
    """項目（code）ごとの合計。並びは code 順。count は本数・か所の合計。"""
    tot: dict = {}
    for r in rows:
        t = tot.setdefault(r["code"], {"code": r["code"], "item": r["item"], "qty": 0.0, "count": 0, "unit": r["unit"]})
        t["qty"] = round(t["qty"] + r["qty"], 2)
        t["count"] += r["count"]
    return [tot[k] for k in sorted(tot)]


MARK_TEXT_H = 3.2   # 箇所ごとのレイアウトの字の高さ（見出し以外はすべてこれ。2026-12-19 ユーザー「統一しろ内部の文字サイズを」）


MARK_VIEW = (20.0, 300.0, 72.0, 277.0)   # 箇所ごとのレイアウトのビューポート（紙の mm）


def mark_scale(area: dict) -> int:
    """範囲が余白 3m つきでビューポートに収まる一番大きい縮尺（1/50・1/100・1/150…）。"""
    q = area_points(area)
    xs, ys = [p[0] for p in q], [p[1] for p in q]
    vx0, vx1, vy0, vy1 = MARK_VIEW
    need = max((max(xs) - min(xs) + 3) / (vx1 - vx0), (max(ys) - min(ys) + 3) / (vy1 - vy0)) * 1000
    return next(s for s in (50, 100, 150, 200, 250, 300, 500, 1000, 2500) if s >= need)


def st_to_xy(area: dict, pts) -> list[tuple[float, float]]:
    return area_points(dict(area, pts=[list(p) for p in pts]))


def add_mark_layouts(doc, g: dict, areas: list, sh: dict) -> None:
    """施工範囲ごとに A3 横のレイアウト（名前 = 箇所名）を足し、範囲の拡大と区画線の計上表を置く（2026-12-19 秋津町秋田 43）。
    左：範囲の拡大ビューポート（範囲が収まる 1/100・1/150・1/200…）、右：計上表（内訳 → 項目ごとの合計）、右下：タイトル枠。"""
    import ezdxf
    A = ezdxf.enums.TextEntityAlignment
    F = {"layer": "FRAME"}
    H = MARK_TEXT_H
    for k, ar in enumerate(areas):
        has_marks = bool(ar.get("marks"))       # 区画線が無い範囲も、拡大・延長と幅・面積・表題の下地レイアウトを出す
        rows = mark_quantities(ar) if has_marks else []
        lay = doc.layouts.new(ar["name"])
        lay.page_setup(size=(420, 297), margins=(0, 0, 0, 0), units="mm")

        def T(t, x, y, h, al=A.BOTTOM_LEFT):
            lay.add_text(str(t), height=h, dxfattribs=F).set_placement((x, y), align=al)

        lay.add_lwpolyline([(15, 15), (405, 15), (405, 282), (15, 282)], close=True, dxfattribs=F)
        lay.add_line((300, 15), (300, 282), dxfattribs=F)       # 写真の右端＝仕切り（表の欄を広く取る）
        q = area_points(ar)
        xs, ys = [p[0] for p in q], [p[1] for p in q]
        vx0, vx1, vy0, vy1 = MARK_VIEW
        scale = mark_scale(ar)
        vp = lay.add_viewport(center=((vx0 + vx1) / 2, (vy0 + vy1) / 2), size=(vx1 - vx0, vy1 - vy0),
                              view_center_point=((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2),
                              view_height=(vy1 - vy0) * scale / 1000, dxfattribs={"layer": "VIEWPORTS"})
        vp.frozen_layers = ["ROUTE", "SITE_LABEL", "SITE", "道路中心線_OSM"]   # OSM の中心線は実際の中央線からずれて紛らわしい
        # 縮尺バー・方位
        L = 2.0 if scale <= 50 else 5.0 if scale <= 200 else 10.0
        bx, by, bl = 24.0, 54.0, L / (scale / 1000)
        for i in range(4):
            qq = [(bx + bl / 4 * i, by), (bx + bl / 4 * (i + 1), by), (bx + bl / 4 * (i + 1), by + 1.5), (bx + bl / 4 * i, by + 1.5)]
            lay.add_lwpolyline(qq, close=True, dxfattribs=F)
            if i % 2 == 0:
                lay.add_hatch(color=7, dxfattribs=F).paths.add_polyline_path(qq, is_closed=True)
        for v in (0, L / 2, L):
            T(f"{v:g}m", bx + v / (scale / 1000), by + 2.8, H, A.BOTTOM_CENTER)
        T(f"S=1/{scale}", bx + bl + 4, by, H)
        nx, ny = 290.0, 40.0
        lay.add_lwpolyline([(nx - 3, ny), (nx, ny + 11), (nx + 3, ny), (nx, ny + 3.5)], close=True, dxfattribs=F)
        T("N", nx, ny + 12.5, H, A.BOTTOM_CENTER)
        if sh.get("credit"):                 # 写真の出典は消さない（注記は書かない。2026-12-19 ユーザー「余計な注釈はかかなくていい」）
            T(sh["credit"], 24, 44, H)
        for i, t in enumerate(sh.get("mark_notes", [])):
            T(t, 24, 50 - i * 6.0, H)
        # 右：タイトル・計上表
        T(f"{ar['name']} {'区画線数量' if has_marks else '施工範囲'}", 312, 268, 6.0)
        if ar.get("caption"):
            for j, ln_ in enumerate(wrap_text(ar["caption"], H, 86)[:2]):
                T(ln_, 312, 259 - j * H * 1.4, H)
        # 表：線種ごと（図の番号・線種・規格・数量・計上項目）と計上項目ごと。罫線で対応が読めるように（2026-12-19 ユーザー「計上の対応がわからないから表形式にしろ」）
        lh = H * 1.35
        x0, x1 = 301.5, 403.5
        px, py = 1.0, 1.5          # 欄の中の余白（左右・上下 mm）。罫線に字を付けない
        wrapped = []

        def table(top, cols, rows_):
            xs = [x0]
            for w_ in cols[:-1]:
                xs.append(xs[-1] + w_[1])
            xs.append(x1)
            cells_ = [[wrap_text(str(v), H, xs[j_ + 1] - xs[j_] - 2 * px) for j_, v in enumerate(r_)] for r_ in rows_]
            wrapped.extend(str(v) for r_, c_ in zip(rows_, cells_) for v, ls in zip(r_, c_) if len(ls) > 1)
            hs = [max(len(c) for c in r_) * lh - (lh - H) + 2 * py for r_ in cells_]
            yy = top
            lay.add_line((x0, yy), (x1, yy), dxfattribs=F)
            for r_, rh_ in zip(cells_, hs):
                for j_, ls in enumerate(r_):
                    for k_, l_ in enumerate(ls):
                        ty_ = yy - py - H - k_ * lh
                        if cols[j_][2]:
                            lay.add_text(l_, height=H, dxfattribs=F).set_placement((xs[j_ + 1] - px, ty_), align=A.BOTTOM_RIGHT)
                        else:
                            lay.add_text(l_, height=H, dxfattribs=F).set_placement((xs[j_] + px, ty_))
                yy -= rh_
                lay.add_line((x0, yy), (x1, yy), dxfattribs=F)
            for xx in xs:
                lay.add_line((xx, top), (xx, yy), dxfattribs=F)
            return yy

        if not has_marks:
            dims = {t.split("=")[0]: t.split("=")[1] for t, _, _ in area_dims(ar)}
            cols0 = [("項目", 40.0, False), ("数量", 62.0, True)]
            body0 = [[c[0] for c in cols0], ["面積(m2)", f"{polygon_area(area_points(ar)):.2f}"],
                     ["延長 L(m)", dims.get("L", "")], ["幅 W(m)", dims.get("W", "")]]
            table(252.0, cols0, body0)
            b = dict(sh.get("block", {}))
            b.update({"図面種類": "施工範囲図", "図面名": f"{b.get('図面名', '')} {ar['name']}".strip(), "図番": str(k + 2)})
            title_block(lay, b, f"1/{scale}", h=H)
            continue
        # 欄の幅（mm）：字の実幅（全角 ≒1.31h・半角 ≒0.66h）から決めた
        cols = [("No.", 8.6, False), ("線種", 31.7, False), ("規格", 25.7, False), ("数量(m)", 17.0, True), ("単価番号", 19.0, True)]
        body = [[c[0] for c in cols]]
        for i, r in enumerate(mark_by_type(rows)):
            body.append([str(i + 1), r["type"] + (f"{r['count']}本" if r["dash"] else ""), mark_spec(r["item"]),
                         f"{r['qty']:.2f}", r["code"]])
        y = table(252.0, cols, body) - 6
        cols2 = [("単価番号", 19.0, False), ("項目", 66.0, False), ("数量(m)", 17.0, True)]
        body2 = [[c[0] for c in cols2]] + [[t["code"], t["item"], f"{t['qty']:.2f}"] for t in mark_totals(rows)]
        y2 = table(y, cols2, body2) - 6
        if ar.get("cuts"):
            def _cut_lens(a_: dict) -> list[float]:
                p_ = a_["pts"]
                ls_ = []
                for c_ in a_.get("cuts") or []:
                    if "length" in c_:
                        ls_.append(float(c_["length"]))
                    elif "edge" in c_:
                        i0_, i1_ = c_["edge"]
                        ls_.append(round(math.dist(p_[i0_ % len(p_)], p_[i1_ % len(p_)]), 2))
                    elif "pts" in c_:
                        cp_ = c_["pts"]
                        ls_.append(round(sum(math.dist(u, v) for u, v in zip(cp_, cp_[1:])), 2))
                return ls_

            cols3 = [("舗装版切断", 26.0, False), ("内訳", 59.0, False), ("延長(m)", 17.0, True)]
            body3 = [[c[0] for c in cols3]]
            lens_here = _cut_lens(ar)
            body3.append([ar["name"], "+".join(f"{v:g}" for v in lens_here), f"{cut_total(ar):.2f}"])
            cut_areas = [a_ for a_ in areas if a_.get("cuts")]
            if len(cut_areas) > 1:
                tot_all = sum(cut_total(a_) for a_ in cut_areas)
                body3.append(["全箇所計", "+".join(f"{cut_total(a_):g}" for a_ in cut_areas), f"{tot_all:.2f}"])
            table(y2, cols3, body3)
        MARK_TABLE_WRAPPED[ar["name"]] = [w for w in wrapped if w not in {t["item"] for t in mark_totals(rows)}]
        b = dict(sh.get("block", {}))
        b.update({"図面種類": "区画線数量図", "図面名": f"{b.get('図面名', '')} {ar['name']}".strip(), "図番": str(k + 2)})
        title_block(lay, b, f"1/{scale}", h=H)


def area_dims(area: dict) -> list[tuple[str, tuple[float, float], float]]:
    """展開図の延長 L と幅 W のラベル（文字, 置く所 (s,t), 道路の向きからの回転 度）。
    L は範囲の s の長さ、W は西の端（s が最小の辺）の t の幅。延長は北の辺の外（交差点の中心を避けて西寄り）、幅は西の辺の外。"""
    pts = area["pts"]
    ss = [p[0] for p in pts]
    s0, s1 = min(ss), max(ss)
    west = [p[1] for p in pts if abs(p[0] - s0) < 1e-6]
    t0, t1 = min(west), max(west)
    top = max(p[1] for p in pts if abs(p[0] - s0) < 1e-6)
    return [(f"L={s1 - s0:.2f}", (s0 + (s1 - s0) * 0.3, top + 0.35), 0.0),
            (f"W={t1 - t0:.2f}", (s0 - 0.35, (t0 + t1) / 2), 90.0)]


def area_dim_boxes(ar: dict, th: float) -> list:
    """展開図の延長・幅ラベルの [(字, 中心x, 中心y, 角度, 白い箱の四隅)]。区画線のラベルがこれを避けるのにも使う。"""
    out = []
    for txt, (s_, t_), rot in area_dims(ar):
        ang = ar.get("angle", 0.0) + rot
        w = text_width_drawn(txt, th)
        a = math.radians(ang)
        ux, uy, vx, vy = math.cos(a), math.sin(a), -math.sin(a), math.cos(a)
        cx, cy = st_to_xy(ar, [(s_, t_)])[0]
        pad = th * 0.40
        hw, hh = w / 2 + pad, th * 0.7 + pad
        out.append((txt, cx, cy, ang, [(cx + ux * i * hw + vx * j * hh, cy + uy * i * hw + vy * j * hh) for i, j in ((-1, -1), (1, -1), (1, 1), (-1, 1))]))
    return out


def draw_area_dims(msp, areas: list, paper_h: float = MARK_TEXT_H) -> None:
    """範囲ごとに展開図の延長・幅を、道路の向きに合わせた白い背景つきの文字で描く（2026-12-19 ユーザー「展開図に描かれている幅と延長位はラベルとして描こう」）。"""
    import ezdxf
    doc = msp.doc
    if "DASHED" not in doc.linetypes:
        try:
            doc.linetypes.add("DASHED", pattern=[0.6, 0.4, -0.2], description="Dashed __ __ __")
        except Exception:
            pass
    idx = 0
    for ar in areas or []:                    # 区画線の有無にかかわらず（下地として汎用、2026-12-19）
        th = paper_h * mark_scale(ar) / 1000
        for txt, cx, cy, ang, _q in area_dim_boxes(ar, th):
            idx += 1
            w = text_width_drawn(txt, th)
            pad = th * 0.40
            add_label_block(
                msp, f"DIM_LABEL_{idx}", cx, cy, w, th, pad, ang,
                "DIM_LABEL", txt, text_color=1,
            )


def cut_total(area: dict) -> float:
    """施工範囲の舗装版切断延長合計 (m) を返す。"""
    pts = area["pts"]
    total = 0.0
    for c in area.get("cuts") or []:
        if "length" in c:
            total += float(c["length"])
        elif "edge" in c:
            i0, i1 = c["edge"]
            p0, p1 = pts[i0 % len(pts)], pts[i1 % len(pts)]
            total += math.dist(p0, p1)
        elif "pts" in c:
            cpts = c["pts"]
            total += sum(math.dist(a, b) for a, b in zip(cpts, cpts[1:]))
    return round(total, 2)


def _existing_label_boxes(msp) -> list:
    """msp 上に既に配置された *_LABEL ブロックの四隅ポリゴンを返す。"""
    from shapely.geometry import Polygon
    doc = msp.doc
    boxes = []
    for ins in msp.query("INSERT"):
        if not ins.dxf.layer.endswith("_LABEL"):
            continue
        blk = doc.blocks.get(ins.dxf.name)
        if blk is None:
            continue
        ix, iy = ins.dxf.insert.x, ins.dxf.insert.y
        rad = math.radians(ins.dxf.rotation)
        ca, sa = math.cos(rad), math.sin(rad)
        for pl in blk.query("LWPOLYLINE"):
            if pl.closed:
                pts = [(ix + p[0] * ca - p[1] * sa, iy + p[0] * sa + p[1] * ca) for p in pl.get_points("xy")]
                if len(pts) >= 3:
                    boxes.append(Polygon(pts))
    return boxes


def draw_cuts(msp, areas: list, paper_h: float = MARK_TEXT_H) -> None:
    """舗装版切断位置（CUT: マゼンタ破線）と切断延長ラベル（CUT_LABEL）を重なり回避で描く。"""
    from shapely.geometry import LineString, Polygon
    doc = msp.doc
    ltype = "DASHED" if "DASHED" in doc.linetypes else "Continuous"
    obst = _existing_label_boxes(msp)
    # 施工範囲・区画線の線分も少し避ける
    for ar in areas or []:
        if not ar.get("cuts"):
            continue
        ap = area_points(ar)
        if len(ap) >= 2:
            obst.append(LineString(ap + [ap[0]]).buffer(0.05))
        for m in ar.get("marks") or []:
            if "pts" in m:
                obst.append(LineString(st_to_xy(ar, m["pts"])).buffer(0.05))

    idx = 0
    for ar in areas or []:
        cuts = ar.get("cuts") or []
        if not cuts:
            continue
        pts = ar["pts"]
        ap = area_points(ar)
        cen = (sum(p[0] for p in ap) / len(ap), sum(p[1] for p in ap) / len(ap))
        th = paper_h * mark_scale(ar) / 1000
        pad = th * 0.40
        cut_xys = []
        for c in cuts:
            if "edge" in c:
                i0, i1 = c["edge"]
                st_pts = [tuple(pts[i0 % len(pts)]), tuple(pts[i1 % len(pts)])]
            else:
                st_pts = [tuple(p) for p in c["pts"]]
            xy = st_to_xy(ar, st_pts)
            msp.add_lwpolyline(xy, dxfattribs={"layer": "CUT", "color": 6, "linetype": ltype})
            cut_xys.append((c, xy))
            obst.append(LineString(xy).buffer(th * 0.25))

        for c, xy in cut_xys:
            p0, p1 = xy[0], xy[-1]
            length = float(c["length"]) if "length" in c else math.dist(p0, p1)
            idx += 1
            lab = c.get("label") or f"舗装版切断 L={length:.2f}"
            tw = text_width_drawn(lab, th)
            ang = math.degrees(math.atan2(p1[1] - p0[1], p1[0] - p0[0]))
            if ang > 90 or ang <= -90:
                ang += 180
            rad = math.radians(ang)
            nx0, ny0 = -math.sin(rad), math.cos(rad)

            best = None
            lead_pts = None
            done_flag = False
            for k in (1, 2, 3, 4, 5):
                if done_flag:
                    break
                for side in (1, -1):
                    if done_flag:
                        break
                    for f in (0.5, 1 / 3, 2 / 3, 0.2, 0.8):
                        mx = p0[0] + (p1[0] - p0[0]) * f
                        my = p0[1] + (p1[1] - p0[1]) * f
                        # 外側向きを優先 (side=1 で中心から遠ざかる方向)
                        dot_out = (mx + nx0 - cen[0]) ** 2 + (my + ny0 - cen[1]) ** 2 - ((mx - nx0 - cen[0]) ** 2 + (my - ny0 - cen[1]) ** 2)
                        sgn = (1 if dot_out >= 0 else -1) * side
                        dist = th * (1.2 + 0.9 * k)
                        cx = mx + sgn * nx0 * dist
                        cy = my + sgn * ny0 * dist
                        box = Polygon(rect_corners(cx, cy, tw + 2 * pad, th + 2 * pad, ang))
                        cand = (cx, cy, box, (mx, my), k)
                        if best is None:
                            best = cand
                        if not any(box.intersects(o) for o in obst):
                            best = cand
                            done_flag = True
                            break

            cx, cy, box, anchor_pt, k_used = best
            obst.append(box)
            if k_used >= 2:
                lead_pts = [anchor_pt, (cx, cy)]
            add_label_block(
                msp, f"CUT_LABEL_{idx}", cx, cy,
                tw, th, pad, ang, "CUT_LABEL", lab, text_color=6, lead_pts=lead_pts,
            )


def straight_run(xy: list) -> tuple:
    """折れ線のうち、向きのそろった（2°以内）いちばん長いひと続きの区間。返り値 (始点, 終点)。
    外側線は直線＋隅切りの円弧なので、ラベルは直線の部分に沿わせる。"""
    best, bl = (xy[0], xy[-1]), -1.0
    i = 0
    while i < len(xy) - 1:
        a0 = math.atan2(xy[i + 1][1] - xy[i][1], xy[i + 1][0] - xy[i][0])
        j = i + 1
        while j < len(xy) - 1:
            a1 = math.atan2(xy[j + 1][1] - xy[j][1], xy[j + 1][0] - xy[j][0])
            if abs(math.remainder(a1 - a0, 2 * math.pi)) > math.radians(2):
                break
            j += 1
        L = math.dist(xy[i], xy[j])
        if L > bl:
            best, bl = (xy[i], xy[j]), L
        i = j
    return best


def along_label(p0, p1, away, w: float, h: float, gap: float) -> tuple:
    """線分 p0-p1 に沿うラベルの中心と角度（度、読める向き -90〜90）。中心は線分の中点から away（範囲の中心）と反対側へ
    h/2 + gap 離す（字の箱が線に重ならない）。"""
    ang = math.degrees(math.atan2(p1[1] - p0[1], p1[0] - p0[0]))
    if ang > 90:
        ang -= 180
    elif ang <= -90:
        ang += 180
    mx, my = (p0[0] + p1[0]) / 2, (p0[1] + p1[1]) / 2
    nx, ny = -math.sin(math.radians(ang)), math.cos(math.radians(ang))
    if (away[0] - mx) * nx + (away[1] - my) * ny > 0:
        nx, ny = -nx, -ny
    d = h / 2 + gap
    return (mx + nx * d, my + ny * d), ang


def draw_marks(msp, areas: list, paper_h: float = 4.0) -> None:
    """範囲にかかる区画線（数えた部分）を MARK レイヤに太線で描き、「番号 線種（外側線は L=延長）」のラベルを添える。
    ラベルは線と同じ角度（読める向き）、白い箱に黒字。置き場所は線の中ほど → 端寄り × 外側 → 内側 × 1段 → 2段 の候補から、
    範囲の線・区画線・寸法ラベル・先に置いたラベルに当たらない最初のもの（2026-12-19 ユーザー「線種も書いたほうが良い」
    「延長と同じ角度にして外形線と重ならないように」）。字の高さはその箇所のレイアウトの縮尺で紙の上 paper_h mm。"""
    import ezdxf
    from shapely.geometry import LineString, Polygon
    for ar in areas or []:
        sc = mark_scale(ar)
        th = paper_h * sc / 1000
        rows = mark_quantities(ar)
        num = {t["type"]: i + 1 for i, t in enumerate(mark_by_type(rows))}
        q_ = area_points(ar)
        cen = (sum(p[0] for p in q_) / len(q_), sum(p[1] for p in q_) / len(q_))
        from shapely.geometry import box as _box
        xs_, ys_ = [p_[0] for p_ in q_], [p_[1] for p_ in q_]
        vx0, vx1, vy0, vy1 = MARK_VIEW
        hw_, hh_ = (vx1 - vx0) * sc / 2000 - th, (vy1 - vy0) * sc / 2000 - th
        vcx, vcy = (min(xs_) + max(xs_)) / 2, (min(ys_) + max(ys_)) / 2
        view = _box(vcx - hw_, vcy - hh_, vcx + hw_, vcy + hh_)        # レイアウトで見える範囲（ラベルはこの中に）
        road = []                                                          # 路線の外形線（基盤地図の道路の端・歩道の線）
        for e in msp.query("LWPOLYLINE"):
            if e.dxf.layer in ("道路の端", "歩道の線"):
                ls_ = LineString([tuple(v[:2]) for v in e.get_points("xy")]) if len(e) >= 2 else None
                if ls_ is not None and ls_.intersects(view):
                    road.append(ls_.intersection(view.buffer(th * 4)))
        obst = [LineString(q_ + [q_[0]])]
        obst += [Polygon(q) for *_, q in area_dim_boxes(ar, MARK_TEXT_H * sc / 1000)] if ar.get("marks") else []
        for r in rows:
            for gm in r["geoms"]:
                xy = st_to_xy(ar, gm)
                msp.add_lwpolyline(xy, dxfattribs={"layer": "MARK", "color": r["color"]})
                if len(xy) >= 2:
                    obst.append(LineString(xy).buffer(0.08))
        done = set()
        for r in rows:
            n = num[r["type"]]
            if r["dash"]:          # 破線は1本ずつでなく、範囲の中の並び（端の破線〜端の破線）に1つ
                grp: dict = {}
                for g in r["geoms"]:
                    grp.setdefault(round(sum(p_[1] for p_ in g) / len(g), 1), []).extend(g)
                pts = sorted(max(grp.values(), key=len))     # 本数のいちばん多い列（同じ t の破線）
                runs = [(st_to_xy(ar, [pts[0]])[0], st_to_xy(ar, [pts[-1]])[0])]
            else:
                xy = st_to_xy(ar, max(r["geoms"], key=lambda g: LineString(g).length))
                runs = [straight_run(xy)]
            lab = f"{n} {r['type']}"
            if r["type"].startswith(MARK_SEG_LABEL):
                lab += " L=" + (f"{r['qty']:.1f}" if MARK_ROUND.get(r["type"]) == 0.1 else f"{r['qty']:.2f}")
            elif (n, r["type"]) in done:     # 同じ線種の2本目からは番号だけ書かない（外側線は区間ごとに延長が違うので毎回）
                continue
            done.add((n, r["type"]))
            tw = text_width_drawn(lab, th)
            pad = th * 0.40
            best = None
            for p0, p1 in runs:
                for f in (0.5, 1 / 3, 2 / 3, 0.2, 0.8):
                    for side in (1, -1):
                        for k in (1, 2, 3, 4):
                            m = (p0[0] + (p1[0] - p0[0]) * f, p0[1] + (p1[1] - p0[1]) * f)
                            far = (2 * m[0] - cen[0], 2 * m[1] - cen[1]) if side < 0 else cen   # 内側は中心の向き
                            dx_, dy_ = (p1[0] - p0[0]) * 1e-3, (p1[1] - p0[1]) * 1e-3     # m を中点とする短い線分（向きだけ渡す）
                            (cx, cy), ang = along_label((m[0] - dx_, m[1] - dy_), (m[0] + dx_, m[1] + dy_), far, tw, th, pad + th * 0.45 * k)
                            box = Polygon(rect_corners(cx, cy, tw + 2 * pad, th + 2 * pad, ang))
                            cand = (cx, cy, ang, box)
                            best = best or cand
                            if view.contains(box) and not any(box.intersects(o) for o in obst + road):
                                best = cand
                                break
                        else:
                            continue
                        break
                    else:
                        continue
                    break
            placed = view.contains(best[3]) and not any(best[3].intersects(o) for o in obst + road)
            lead = None
            if not placed:      # 線の脇に置けない：路線の外形線の外へ旗揚げ（2026-12-19 ユーザー「外形線にかさなるようなら外に旗揚げしろ」）
                p0, p1 = runs[0]
                L_ = math.dist(p0, p1) or 1.0
                ux, uy = (p1[0] - p0[0]) / L_, (p1[1] - p0[1]) / L_
                done_flag = False
                # 1回目：道路の端の線をまたいで外へ。2回目（交差点の中の記号など、近くに道路の端が無い）：またがずに両側へ引き出す
                for need_cross, f, sgn in [(c_, f_, g_) for c_ in (True, False) for f_ in (0.5, 1 / 3, 2 / 3, 0.2, 0.8) for g_ in (1, -1)]:
                    if done_flag:
                        break
                    if need_cross and sgn < 0:
                        continue
                    m = (p0[0] + (p1[0] - p0[0]) * f, p0[1] + (p1[1] - p0[1]) * f)
                    nx_, ny_ = -uy, ux
                    if (cen[0] - m[0]) * nx_ + (cen[1] - m[1]) * ny_ > 0:
                        nx_, ny_ = -nx_, -ny_                     # 範囲の中心と反対（道路の外）へ
                    nx_, ny_ = nx_ * sgn, ny_ * sgn
                    ang = math.degrees(math.atan2(uy, ux))
                    ang = ang - 180 if ang > 90 else ang + 180 if ang <= -90 else ang
                    for k in range(2, 60):
                        d = th * 0.5 * k
                        cx, cy = m[0] + nx_ * d, m[1] + ny_ * d
                        box = Polygon(rect_corners(cx, cy, tw + 2 * pad, th + 2 * pad, ang))
                        ld = LineString([m, (cx - nx_ * (th / 2 + pad), cy - ny_ * (th / 2 + pad))])
                        if not view.contains(box):
                            break
                        crossed = any(ld.intersects(rl) for rl in road)
                        if (crossed or not need_cross) and not any(box.intersects(o) for o in obst + road):
                            best, lead, done_flag = (cx, cy, ang, box), ld, True
                            break
            cx, cy, ang, box = best
            obst.append(box)
            if lead is not None:
                obst.append(lead.buffer(th * 0.1))
            lead_pts = list(lead.coords) if lead is not None else None
            add_label_block(
                msp, f"MARK_LABEL_{len(obst)}", cx, cy, tw, th, pad, ang,
                "MARK_LABEL", lab, text_color=7, text_true_color=0x000000, lead_pts=lead_pts,
            )
