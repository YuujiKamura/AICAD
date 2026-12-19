"""路線図 DXF: 広域の路線図（Layout1）と箇所ごとの区画線数量図のレイアウトを書き、PDF にする。

kiseizu_grid.py から分けた（2026-12-19）。コマンドは kiseizu_grid.py route-dxf / layout-pdf のまま。
"""

from __future__ import annotations

import json
import math
import os
import re
from pathlib import Path

import numpy as np
from PIL import Image

import kiseizu_grid as _kg
from kiseizu_grid import chain_lines, format_sources, load_grid
from sheet_text import *  # noqa: F401,F403
from marking_sheet import *  # noqa: F401,F403


ROUTE_LAYERS = ["道路の端", "歩道の線", "道路の線_その他", "川の線", "建物", "道路中心線_OSM"]


def _seg_cross(p, q, r, s, eps=1e-9):
    """線分 pq と rs の交点（端の接触も含む）。無ければ None。"""
    d = (q[0] - p[0]) * (s[1] - r[1]) - (q[1] - p[1]) * (s[0] - r[0])
    if abs(d) < eps:
        return None
    t = ((r[0] - p[0]) * (s[1] - r[1]) - (r[1] - p[1]) * (s[0] - r[0])) / d
    u = ((r[0] - p[0]) * (q[1] - p[1]) - (r[1] - p[1]) * (q[0] - p[0])) / d
    if -1e-6 <= t <= 1 + 1e-6 and -1e-6 <= u <= 1 + 1e-6:
        return (p[0] + t * (q[0] - p[0]), p[1] + t * (q[1] - p[1]))
    return None


def _seg_dist(p, a, b) -> float:
    vx, vy = b[0] - a[0], b[1] - a[1]
    L2 = vx * vx + vy * vy
    t = 0.0 if L2 == 0 else max(0.0, min(1.0, ((p[0] - a[0]) * vx + (p[1] - a[1]) * vy) / L2))
    return math.dist(p, (a[0] + t * vx, a[1] + t * vy))


def center_to_edges(pts: list, edges: list, step: float = 5.0, maxd: float = 8.0, ang_tol: float = 5.0, win: int = 3) -> list:
    """道路中心線を、左右の道路の端（基盤地図）の真ん中へ寄せる。step m ごとに点を取り、道路の向きから
    ang_tol 度以内の端の線を左右で一番近いものを探し、両側あればその中点へ。片側しか無い所（交差点の口など）はそのまま。"""
    out = []
    for a, b in zip(pts, pts[1:]):
        L = math.dist(a, b)
        if L == 0:
            continue
        ux, uy = (b[0] - a[0]) / L, (b[1] - a[1]) / L
        nx, ny = -uy, ux
        n = max(1, int(L // step))
        for i in range(n + (1 if (a, b) == (pts[-2], pts[-1]) else 0)):
            px, py = a[0] + ux * L * i / n, a[1] + uy * L * i / n
            left = right = None
            for e in edges:
                for c, d in zip(e, e[1:]):
                    sl = math.dist(c, d)
                    if sl == 0:
                        continue
                    vx, vy = (d[0] - c[0]) / sl, (d[1] - c[1]) / sl
                    if abs(vx * ux + vy * uy) < math.cos(math.radians(ang_tol)):
                        continue
                    t = (px - c[0]) * vx + (py - c[1]) * vy
                    if not 0 <= t <= sl:
                        continue
                    qx, qy = c[0] + vx * t, c[1] + vy * t
                    off = (qx - px) * nx + (qy - py) * ny
                    if 0 < off <= maxd and (left is None or off < left):
                        left = off
                    if -maxd <= off < 0 and (right is None or off > right):
                        right = off
            m = (left + right) / 2 if left is not None and right is not None else None
            out.append((px, py, nx, ny, m))
    # ずらし量は前後 win 点の中央値でならす（交差点の角の線や片側だけの所に引っぱられない）
    res = []
    for i, (px, py, nx, ny, _) in enumerate(out):
        near = sorted(o[4] for o in out[max(0, i - win):i + win + 1] if o[4] is not None)
        m = near[len(near) // 2] if near else 0.0
        res.append((px + nx * m, py + ny * m))
    return res


def drop_edge_notches(edges: list, centre_lines: list, near: float = 1.5) -> tuple[list, int]:
    """道路の端の点のうち、路線の中心線から near m 以内に入り込んだもの（基盤地図の切りかけ）を外す。"""
    out, n = [], 0
    for e in edges:
        keep = [p for p in e if all(min(_seg_dist(p, a, b) for a, b in zip(c, c[1:])) >= near for c in centre_lines)]
        n += len(e) - len(keep)
        out.append(keep)
    return out, n


def line_meets(lines: list, tol: float = 0.05, merge: float = 1.0) -> list[tuple[float, float]]:
    """別々の折れ線どうしが出会う点（交差・T字・端どうし）。1つの折れ線の中の折れ点は数えない。
    merge m 以内の点は1つにまとめる。"""
    pts: list[tuple[float, float]] = []
    for i in range(len(lines)):
        for j in range(i + 1, len(lines)):
            A, B = lines[i], lines[j]
            for a0, a1 in zip(A, A[1:]):
                for b0, b1 in zip(B, B[1:]):
                    c = _seg_cross(a0, a1, b0, b1)
                    if c is None:   # 平行でも端どうしが重なっていれば出会い
                        for e in (a0, a1):
                            for f in (b0, b1):
                                if math.dist(e, f) <= tol:
                                    c = e
                    if c is not None and all(math.dist(c, k) > merge for k in pts):
                        pts.append(c)
    return pts


def snap_site(p, nodes: list, max_d: float) -> tuple[tuple[float, float], float | None]:
    """p に一番近い出会いの点が max_d 以内ならそこへ。無ければ p のまま（距離 None）。"""
    best = min(nodes, key=lambda n: math.dist(p, n), default=None)
    if best is None or math.dist(p, best) > max_d:
        return (p[0], p[1]), None
    return (best[0], best[1]), math.dist(p, best)


def parse_site(spec: str) -> tuple[str, float, float]:
    """"丸1:32.7684,130.77515" → ("丸1", lat, lon)"""
    name, ll = spec.rsplit(":", 1)
    lat, lon = (float(v) for v in ll.split(","))
    return name, lat, lon


def dim_image(img: Image.Image, dim: float) -> Image.Image:
    """写真を白へ寄せて薄くする（線が読めるように）。dim=1 でそのまま、0 で真っ白。"""
    a = np.asarray(img.convert("RGB"), dtype=np.float32)
    return Image.fromarray((255 - (255 - a) * dim).clip(0, 255).astype(np.uint8))


def image_ref(img, dxf_dir) -> str:
    """IMAGEDEF に書く画像の場所。DXF からの相対パス（フォルダごと動かせる）、別ドライブなら絶対パス。"""
    try:
        return os.path.relpath(img, dxf_dir).replace("\\", "/")
    except ValueError:                    # Windows で別ドライブ（例 C: と I:）
        return str(Path(img).resolve()).replace("\\", "/")


def write_route_dxf(d: Path, out: Path, sites: list, snap: float = 40.0, dim: float = 0.55,
                    title: str | None = None, text_h: float | None = None, sheet: dict | None = None,
                    areas: list | None = None, hires: list | None = None) -> list[dict]:
    """方眼（grid.json / grid.dxf / background.png）から路線図の DXF を書く。単位 m・原点は方眼の原点。
    sites: [(名前, 緯度, 経度)]。返り値は施工箇所ごとの {name, x, y, moved}（moved=交差点へ動かした m、None は動かさず）。"""
    import ezdxf
    g, fr = load_grid(d)
    src = ezdxf.readfile(d / "grid.dxf")
    hw, hh = g["half_w"], g["half_h"]
    th = text_h or max(2.0, round(min(hw, hh) / 40, 1))      # 800×500m で 6m
    doc = ezdxf.new("R2010", setup=True)
    doc.header["$INSUNITS"] = 6
    st = doc.styles.get("Standard")
    st.dxf.font = "msgothic.ttc"   # 日本語が豆腐にならないように
    st.set_xdata("ACAD", [(1000, "MS Gothic"), (1071, 32817)])   # CADWe'll 互換: Shift_JIS MS Gothic (DxfTablesBuilder 準拠)
    msp = doc.modelspace()
    cols = {"道路の端": 7, "歩道の線": 3, "道路の線_その他": 8, "川の線": 5, "建物": 30, "道路中心線_OSM": 6,
            "AERIAL_BG": 8, "SITE": 1, "FRAME": 7, "NOTE": 7}
    for n, c in cols.items():
        doc.layers.add(n, color=c)
    # 背景の写真（AERIAL_BG の IMAGE。作業フォルダ側 _cache に置き相対パスで参照して出力フォルダを汚さない）
    img_dir = d / "_cache"
    img_dir.mkdir(parents=True, exist_ok=True)
    bp = g.get("background_placement", {"x": -hw, "y": -hh, "w": 2 * hw, "h": 2 * hh})
    bg = Image.open(d / g.get("background", "background.png"))
    jpg = img_dir / (out.stem + "_航空写真薄背景.jpg")
    dim_image(bg, dim).save(jpg, quality=88)
    idef = doc.add_image_def(filename=image_ref(jpg, out.parent), size_in_pixel=bg.size)
    msp.add_image(idef, insert=(bp["x"], bp["y"]), size_in_units=(bp["w"], bp["h"]), dxfattribs={"layer": "AERIAL_BG"})
    # 交差点まわりの高解像度の写真（z21 など、別の方眼で取った背景）を上に重ねる
    for k, hd in enumerate(hires or []):
        hd = Path(hd)
        hg, hfr = load_grid(hd)
        hp = hg.get("background_placement", {"x": -hg["half_w"], "y": -hg["half_h"], "w": 2 * hg["half_w"], "h": 2 * hg["half_h"]})
        x0, y0 = fr.ll2m(*hfr.m2ll(hp["x"], hp["y"]))
        x1, y1 = fr.ll2m(*hfr.m2ll(hp["x"] + hp["w"], hp["y"] + hp["h"]))
        him = Image.open(hd / hg.get("background", "background.png"))
        hj = img_dir / f"{out.stem}_高解像度{k + 1}.jpg"
        dim_image(him, max(dim, 0.85)).save(hj, quality=90)
        hdef = doc.add_image_def(filename=image_ref(hj, out.parent), size_in_pixel=him.size)
        if "AERIAL_HI" not in doc.layers:
            doc.layers.add("AERIAL_HI", color=8)
        msp.add_image(hdef, insert=(x0, y0), size_in_units=(x1 - x0, y1 - y0), dxfattribs={"layer": "AERIAL_HI"})
    # 線（方眼は写さない）
    centre: list = []
    edges: list = []
    for e in src.modelspace().query("LWPOLYLINE"):
        if e.dxf.layer not in ROUTE_LAYERS:
            continue
        pts = [(p[0], p[1]) for p in e.get_points("xy")]
        att = {"layer": e.dxf.layer}
        if e.dxf.layer == "道路中心線_OSM":
            att["color"] = 6          # AICAD はレイヤ色を拾わないので図形に直接付ける
        elif e.dxf.layer == "川の線":
            att["color"] = 4          # 水路は水色（青い路線と分ける）
        if e.dxf.layer == "道路の端":
            edges.append(pts)         # 切りかけを外してから、路線が決まった後に書く
            continue
        msp.add_lwpolyline(pts, close=e.closed, dxfattribs=att)
        if e.dxf.layer == "道路中心線_OSM":
            centre.append(pts)
    nodes = line_meets(centre)
    doc.layers.add("ROUTE", color=5)
    doc.layers.add("SITE_LABEL", color=1)
    # 施工範囲（展開図の図形を、写真で読んだ位置に置く）
    doc.layers.add("AREA", color=1)
    placed, anchors = {}, {}
    for ar in areas or []:
        q = area_points(ar)
        msp.add_lwpolyline(q, close=True, dxfattribs={"layer": "AREA", "color": 1})
        # 塗りは付けない（AICAD は柄のハッチを黒の塗りで描き、下の区画線が見えなくなる。2026-12-19）
        cx = sum(p[0] for p in q) / len(q)
        cy = sum(p[1] for p in q) / len(q)
        placed[ar["name"]] = (cx, cy, polygon_area(q))
        anchors[ar["name"]] = tuple(ar["anchor"])
    # 施工箇所
    res, route_lines = [], []
    for name, lat, lon in sites:
        p0 = fr.ll2m(lat, lon)
        if name in placed:        # 施工範囲を置いた箇所は、その範囲の真ん中に丸
            x, y, _ = placed[name]
            moved = None
        else:
            (x, y), moved = snap_site(p0, nodes, snap)
        msp.add_circle((x, y), th * 2.2, dxfattribs={"layer": "SITE", "color": 1})
        res.append({"name": name, "x": round(x, 2), "y": round(y, 2), "lat": lat, "lon": lon,
                    "moved": None if moved is None else round(moved, 1),
                    "area": round(placed[name][2], 2) if name in placed else None})
    # 路線 = 施工箇所を通り、施工箇所を結ぶ向きにそろった中心線（交差する脇道は入れない。交差点で切れた way も拾う）
    def _hit(pts, r):
        q = anchors.get(r["name"], (r["x"], r["y"]))
        return min(_seg_dist(q, a, b) for a, b in zip(pts, pts[1:])) < (8.0 if r["name"] in anchors else 1.0)
    if len(res) >= 2:
        p0 = anchors.get(res[0]["name"], (res[0]["x"], res[0]["y"]))
        p1 = anchors.get(res[-1]["name"], (res[-1]["x"], res[-1]["y"]))
        main = math.atan2(p1[1] - p0[1], p1[0] - p0[0])
    route_raw = []
    for pts in centre:
        if not any(_hit(pts, r) for r in res):
            continue
        if len(res) >= 2:
            a, b = pts[0], pts[-1]
            if abs(math.cos(math.atan2(b[1] - a[1], b[0] - a[0]) - main)) < math.cos(math.radians(10)):
                continue
        route_raw.append(pts)
    edges, _dropped = drop_edge_notches(edges, route_raw)
    for e in edges:
        if len(e) >= 2:
            msp.add_lwpolyline(e, dxfattribs={"layer": "道路の端"})
    for pts in chain_lines(route_raw, tol=0.5):   # 交差点で切れた way を1本にしてから補正（つなぎ目に段差を作らない）
        msp.add_lwpolyline(center_to_edges(pts, edges), dxfattribs={"layer": "ROUTE", "color": 5})   # 青（範囲の赤枠と分ける）
    # 箇所名（白い背景つき）。全体の中心より東の箇所は円の左へ置き、図の端で切れないように
    mx = sum(r["x"] for r in res) / len(res) if res else 0.0
    lh = th * 1.6
    for idx, r in enumerate(res):
        w = text_width_drawn(r["name"], lh)
        pad = th * 0.40
        lx = r["x"] + th * 2.6 if r["x"] <= mx else r["x"] - th * 2.6 - w
        ly = r["y"] + th * 2.0
        add_label_block(
            msp, f"SITE_LABEL_{idx + 1}", lx + w / 2.0, ly + lh / 2.0,
            w, lh, pad, 0.0, "SITE_LABEL", r["name"], text_color=1,
        )
    if any(ar.get("marks") for ar in areas or []):
        doc.layers.add("MARK", color=3)
        doc.layers.add("MARK_LABEL", color=3)
        draw_marks(msp, areas)
    if areas:                                  # 延長・幅は区画線の有無にかかわらず描く（下地として汎用）
        doc.layers.add("DIM_LABEL", color=1)
        draw_area_dims(msp, areas)
    if any(ar.get("cuts") for ar in areas or []):
        doc.layers.add("CUT", color=6)
        doc.layers.add("CUT_LABEL", color=6)
        draw_cuts(msp, areas)
    if sheet is not None:
        add_route_layout(doc, g, res, sheet, areas=areas)
        add_mark_layouts(doc, g, areas or [], sheet)
        doc.saveas(out)
        return res
    # 枠・縮尺・方位・出典
    msp.add_lwpolyline([(-hw, -hh), (hw, -hh), (hw, hh), (-hw, hh)], close=True, dxfattribs={"layer": "FRAME"})
    L = 100.0 if hw >= 200 else 50.0 if hw >= 80 else 20.0
    x0, y0 = -hw + th * 2, -hh + th * 2
    for k in range(4):
        q = [(x0 + L / 4 * k, y0), (x0 + L / 4 * (k + 1), y0), (x0 + L / 4 * (k + 1), y0 + th * 0.6), (x0 + L / 4 * k, y0 + th * 0.6)]
        msp.add_lwpolyline(q, close=True, dxfattribs={"layer": "FRAME"})
        if k % 2 == 0:
            msp.add_hatch(color=7, dxfattribs={"layer": "FRAME"}).paths.add_polyline_path(q, is_closed=True)
    for v in (0, L / 2, L):
        msp.add_text(f"{v:g}m", height=th * 0.8, dxfattribs={"layer": "FRAME"}).set_placement(
            (x0 + v, y0 + th * 1.0), align=ezdxf.enums.TextEntityAlignment.BOTTOM_CENTER)
    nx, ny = hw - th * 4, hh - th * 7
    msp.add_lwpolyline([(nx - th, ny), (nx, ny + th * 4), (nx + th, ny), (nx, ny + th * 1.2)], close=True, dxfattribs={"layer": "FRAME"})
    msp.add_text("N", height=th * 1.4, dxfattribs={"layer": "FRAME"}).set_placement(
        (nx, ny + th * 4.6), align=ezdxf.enums.TextEntityAlignment.BOTTOM_CENTER)
    msp.add_text(title or g.get("name", ""), height=th * 1.8, dxfattribs={"layer": "NOTE"}).set_placement(
        (-hw + th * 2, hh - th * 3), align=ezdxf.enums.TextEntityAlignment.TOP_LEFT)
    notes = [f"{format_sources(g.get('sources', []))}  原点 {g['lat0']},{g['lon0']}  単位 m（東 +x・北 +y）"]
    for r in res:
        how = (f"施工範囲（A={r['area']}m2）を置いた" if r.get("area") else
               f"OSM の交差点へ {r['moved']}m 合わせた" if r["moved"] is not None else "依頼の座標のまま（近くに交差点なし）")
        notes.append(f"{r['name']}: 依頼の座標 {r['lat']},{r['lon']} → {how}")
    for k, t in enumerate(notes):
        msp.add_text(t, height=th * 0.8, dxfattribs={"layer": "NOTE"}).set_placement(
            (hw - th * 2, -hh + th * 2 + th * 1.3 * (len(notes) - 1 - k)), align=ezdxf.enums.TextEntityAlignment.BOTTOM_RIGHT)
    doc.saveas(out)
    return res


def _mark_header(code: str, item: str) -> str:
    import re
    w = re.search(r"(\d+)\s*(?:cm|ｃｍ|ｃm)", item)
    w_str = f"{w.group(1)}cm" if w else ""
    if "破線" in item:
        label = f"区画線 破線{w_str}".strip()
    elif "実線" in item:
        label = f"区画線 実線{w_str}".strip()
    elif "カラー" in item:
        label = f"路面カラー塗装 {w_str}".strip()
    elif "ゼブラ" in item:
        label = f"区画線 ゼブラ{w_str}".strip()
    else:
        return code
    return f"{label}\n({code})"


def _draw_overview_summary_table(lay, areas: list, F: dict, A) -> None:
    """広域図（Layout1）下部の注釈スペースを置き換え、全施工箇所をまとめた数量集計表を描く。"""
    from area_schema import summarize_areas
    area_map = {s["name"]: s["area_m2"] for s in summarize_areas(areas)}
    per_area: list[dict] = []
    all_codes: dict[str, str] = {}
    for ar in areas:
        rs = mark_quantities(ar)
        tots = {t["code"]: t for t in mark_totals(rs)}
        for code, t in tots.items():
            all_codes.setdefault(code, t["item"])
        per_area.append({
            "name": ar["name"],
            "area_m2": area_map.get(ar["name"], 0.0),
            "cut_m": cut_total(ar) if ar.get("cuts") else 0.0,
            "marks": {c: t["qty"] for c, t in tots.items()},
        })
    codes = sorted(all_codes)
    x0, x1, top = 22.0, 298.0, 50.0
    H = 2.8
    lh = H * 1.35
    px, py = 1.2, 1.1
    fixed_w = 24.0 + 26.0 + 28.0
    mw = (x1 - x0 - fixed_w) / max(1, len(codes)) if codes else 0.0
    cols = [("箇所", 24.0, False), ("舗装面積\n(m2)", 26.0, True), ("舗装版切断\n(m)", 28.0, True)]
    cols += [(_mark_header(c, all_codes[c]), mw, True) for c in codes]

    rows = [[c[0] for c in cols]]
    for pa in per_area:
        r = [pa["name"], f"{pa['area_m2']:.2f}", f"{pa['cut_m']:.2f}" if pa["cut_m"] else "-"]
        r += [f"{pa['marks'][c]:.2f}" if c in pa["marks"] else "-" for c in codes]
        rows.append(r)
    sum_row = [
        "合計",
        f"{sum(pa['area_m2'] for pa in per_area):.2f}",
        f"{sum(pa['cut_m'] for pa in per_area):.2f}" if any(pa["cut_m"] for pa in per_area) else "-",
    ] + [f"{sum(pa['marks'].get(c, 0.0) for pa in per_area):.2f}" for c in codes]
    rows.append(sum_row)

    lay.add_text(f"数量集計表（{len(areas)}か所）", height=3.0, dxfattribs=F).set_placement((x0, top + 1.5), align=A.BOTTOM_LEFT)
    xs = [x0]
    for w_ in cols[:-1]:
        xs.append(xs[-1] + w_[1])
    xs.append(x1)
    cells = [[str(v).split("\n") for v in r_] for r_ in rows]
    hs = [max(len(c) for c in r_) * lh - (lh - H) + 2 * py for r_ in cells]
    yy = top
    lay.add_line((x0, yy), (x1, yy), dxfattribs=F)
    for r_, rh_ in zip(cells, hs):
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


def add_route_layout(doc, g: dict, res: list, sh: dict, areas: list | None = None) -> None:
    """Layout1（A3 横 420×297mm）に、107 若葉6丁目の展開図と同じ割り付けで路線図を置く。
    左：広域の地図のビューポート（縮尺 sh["scale"]、既定 2500）と縮尺・方位・注記、右上：タイトル、右下：タイトル枠。
    右には施工箇所ごとの拡大ビューポート（detail_scale、既定 500）を縦に並べる（広域路線図の見せ方。2026-12-19 秋津町秋田）。
    sh: {title, subtitle, scale, detail_scale, captions: {箇所: 添え書き}, notes: [...], block: {工事名, 図面種類, 図面名, 作成日, 業者名, 図番}}"""
    import ezdxf
    A = ezdxf.enums.TextEntityAlignment
    lay = doc.layouts.get("Layout1")
    lay.page_setup(size=(420, 297), margins=(0, 0, 0, 0), units="mm")
    for n in ("FRAME", "VIEWPORTS"):
        if n not in doc.layers:
            doc.layers.add(n, color=7)
    F = {"layer": "FRAME"}

    def T(t, x, y, h, al=A.BOTTOM_LEFT):
        lay.add_text(str(t), height=h, dxfattribs=F).set_placement((x, y), align=al)

    def ln(x0, y0, x1, y1):
        lay.add_line((x0, y0), (x1, y1), dxfattribs=F)

    lay.add_lwpolyline([(15, 15), (405, 15), (405, 282), (15, 282)], close=True, dxfattribs=F)
    k = float(sh.get("scale", 2500)) / 1000.0           # 紙 1mm = k m
    vx0, vx1, vy0, vy1 = 20.0, 300.0, 72.0, 277.0
    xs = [r["x"] for r in res] or [0.0]
    ys = [r["y"] for r in res] or [0.0]
    cx, cy = sh.get("center", ((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2))
    wv = lay.add_viewport(center=((vx0 + vx1) / 2, (vy0 + vy1) / 2), size=(vx1 - vx0, vy1 - vy0),
                          view_center_point=(cx, cy), view_height=(vy1 - vy0) * k, dxfattribs={"layer": "VIEWPORTS"})
    wv.frozen_layers = ["AERIAL_HI", "DIM_LABEL", "MARK_LABEL", "CUT_LABEL"]   # 広域は写真の濃さをそろえる（高解像度は拡大だけ）
    ln(306, 15, 306, 282)
    # 縮尺バー（紙の上で実寸）・方位
    L = 100.0 if k >= 2 else 50.0 if k >= 1 else 20.0
    bx, by, bl = 24.0, 60.0, L / k
    for i in range(4):
        q = [(bx + bl / 4 * i, by), (bx + bl / 4 * (i + 1), by), (bx + bl / 4 * (i + 1), by + 1.5), (bx + bl / 4 * i, by + 1.5)]
        lay.add_lwpolyline(q, close=True, dxfattribs=F)
        if i % 2 == 0:
            lay.add_hatch(color=7, dxfattribs=F).paths.add_polyline_path(q, is_closed=True)
    for v in (0, L / 2, L):
        T(f"{v:g}m", bx + v / k, by + 2.6, 2.2, A.BOTTOM_CENTER)
    T(f"S=1/{sh.get('scale', 2500):g}", bx + bl + 4, by, 2.6)
    nx, ny = 290.0, 56.0
    lay.add_lwpolyline([(nx - 3, ny), (nx, ny + 11), (nx + 3, ny), (nx, ny + 3.5)], close=True, dxfattribs=F)
    T("N", nx, ny + 12.5, 3.5, A.BOTTOM_CENTER)
    if areas:
        if sh.get("credit"):
            T(sh["credit"], bx + bl + 28, by, 2.4)
        _draw_overview_summary_table(lay, areas, F, A)
    else:
        for i, t in enumerate(sh.get("notes", [])):
            T(t, 24, 48 - i * 6, 2.6)
    # 右：タイトル・表
    T(sh.get("title", g.get("name", "")), 312, 266, 5.0)
    if sh.get("subtitle"):
        T(sh["subtitle"], 312, 256, 2.8)
    # 右：施工箇所ごとの拡大（交差点の形・かかる区画線を見る窓）
    dk = float(sh.get("detail_scale", 500)) / 1000.0
    cap = sh.get("captions", {})
    n = max(1, len(res))
    top, bottom = 250.0, 80.0
    slot = (top - bottom) / n
    for i, r in enumerate(res):
        y1 = top - i * slot - 5.0
        y0 = top - (i + 1) * slot + 1.0
        vp = lay.add_viewport(center=(356, (y0 + y1) / 2), size=(88, y1 - y0), view_center_point=(r["x"], r["y"]),
                              view_height=(y1 - y0) * dk, dxfattribs={"layer": "VIEWPORTS"})
        vp.frozen_layers = ["ROUTE", "SITE_LABEL", "SITE", "DIM_LABEL", "MARK_LABEL", "CUT_LABEL"]   # 区画線・切断のラベルは箇所ごとの拡大図にだけ   # 拡大では路線の線・箇所名・丸で区画線や範囲の赤枠を隠さない
        lay.add_lwpolyline([(312, y0), (400, y0), (400, y1), (312, y1)], close=True, dxfattribs=F)
        T(f"{r['name']} 拡大 1/{sh.get('detail_scale', 500):g}" + (f"　{cap[r['name']]}" if r["name"] in cap else ""), 312, y1 + 1.2, 2.4)
    title_block(lay, sh.get("block", {}), f"1/{sh.get('scale', 2500):g}")


def layouts_to_pdf(dxf: Path, out: Path, names: list | None = None) -> list[str]:
    """DXF の紙のレイアウト（既定は Model 以外すべて、並び順）を1枚ずつ A3 横（紙の寸法どおり）のページにした PDF を書く。
    字・線は図形のまま（拡大してもつぶれない）。返り値は書いたレイアウト名。"""
    import ezdxf
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    from matplotlib.backends.backend_pdf import PdfPages
    from ezdxf.addons.drawing import Frontend, RenderContext
    from ezdxf.addons.drawing.config import BackgroundPolicy, ColorPolicy, Configuration
    from ezdxf.addons.drawing.matplotlib import MatplotlibBackend
    from ezdxf.addons.drawing.properties import layer_key

    class _VpRespectingRenderContext(RenderContext):
        def resolve_visible(self, entity, *, resolved_layer=None) -> bool:
            if entity.dxftype() == "INSERT":
                lp = self.layers.get(layer_key(entity.dxf.layer))
                if lp and not lp.is_visible:
                    return False
            return super().resolve_visible(entity, resolved_layer=resolved_layer)

    dxf = Path(dxf).resolve()
    out = Path(out).resolve()
    doc = ezdxf.readfile(dxf)
    for obj in doc.objects:
        if obj.dxftype() == "IMAGEDEF":
            fn = Path(obj.dxf.filename)
            if not fn.is_absolute() and (dxf.parent / fn).is_file():
                obj.dxf.filename = str(dxf.parent / fn)
    for st in doc.styles:
        st.dxf.font = "msgothic.ttc"
    names = names or [l.name for l in doc.layouts if l.name != "Model"]
    cfg = Configuration(background_policy=BackgroundPolicy.WHITE, color_policy=ColorPolicy.COLOR)
    out.parent.mkdir(parents=True, exist_ok=True)
    tmp = out.with_name(out.stem + ".tmp.pdf")
    with PdfPages(tmp) as pdf:
        for n in names:
            lay = doc.layouts.get(n)
            pw, ph = (lay.dxf.paper_width or 420), (lay.dxf.paper_height or 297)
            fig = plt.figure(figsize=(pw / 25.4, ph / 25.4))
            ax = fig.add_axes([0, 0, 1, 1]); ax.set_axis_off()
            Frontend(_VpRespectingRenderContext(doc), MatplotlibBackend(ax), config=cfg).draw_layout(lay, finalize=False)
            ax.set_xlim(0, pw); ax.set_ylim(0, ph); ax.set_aspect("equal")
            pdf.savefig(fig, dpi=300)
            plt.close(fig)
    tmp.replace(out)
    return names


def cmd_layout_pdf(a) -> None:
    names = layouts_to_pdf(Path(a.dxf), Path(a.out), a.layout or None)
    print(f"{len(names)} ページ（{'・'.join(names)}）→ {a.out}")


def cmd_validate_areas(a) -> None:
    from area_schema import load_areas, strip_marks, summarize_areas
    areas = load_areas(a.areas, require_marks=a.require_marks)
    for s in summarize_areas(areas):
        print(
            f"{s['name']}: A={s['area_m2']}m2, 頂点={s['vertices']}, "
            f"s=[{s['s_min']}, {s['s_max']}], t=[{s['t_min']}, {s['t_max']}], marks={s['marks_count']}"
        )
    if a.strip_marks:
        out_p = Path(a.strip_marks)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(json.dumps(strip_marks(areas), ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"汎用施工範囲のみ出力 → {out_p}")


def _ensure_grid(grid_dir: Path, name: str, lat: float, lon: float, half_w: float, half_h: float,
                 res: float, photo: str, use_google: bool, google_zoom: float,
                 rebuild: bool = False, refetch: bool = False) -> None:
    from types import SimpleNamespace
    grid_json = grid_dir / "grid.json"
    if rebuild or not grid_json.is_file():
        _kg.cmd_build(
            SimpleNamespace(
                name=name, lat=lat, lon=lon, half_w=half_w, half_h=half_h,
                res=res, photo=photo, out=str(grid_dir), cache=None,
            )
        )
    if use_google:
        g = json.loads(grid_json.read_text(encoding="utf-8"))
        if refetch or "google_4k" not in g:
            _kg.cmd_fetch_google(
                SimpleNamespace(
                    grid=str(grid_dir), zoom=google_zoom, width=3840, height=2160,
                    res=None, max_shift=5.0, wait=7.0, channel="chrome",
                    save_raw=False, no_backup=True,
                )
            )


def cmd_route_prep(a) -> None:
    """下地づくり一括実行: build → (fetch-google) → (hires) → route-dxf → (layout-pdf)。"""
    from area_schema import load_areas
    spec = json.loads(Path(a.spec).read_text(encoding="utf-8")) if a.spec else {}

    grid_dir = Path(a.grid or spec["grid"])
    out_dxf = Path(a.out or spec["out"])
    name = a.name or spec.get("name") or grid_dir.name
    lat = a.lat if a.lat is not None else spec.get("lat")
    lon = a.lon if a.lon is not None else spec.get("lon")
    half_w = a.half_w if a.half_w is not None else float(spec.get("half_w", 400.0))
    half_h = a.half_h if a.half_h is not None else float(spec.get("half_h", 250.0))
    res = a.res if a.res is not None else float(spec.get("res", 0.5))
    photo = a.photo or spec.get("photo", "seamlessphoto")
    use_google = bool(a.google or spec.get("google", False))
    google_zoom = float(a.google_zoom if a.google_zoom is not None else spec.get("google_zoom", 19.0))

    if not (grid_dir / "grid.json").is_file() or a.rebuild:
        if lat is None or lon is None:
            raise ValueError("新規方眼を作成するには --lat / --lon（または spec の lat / lon）が必要です")
    if lat is not None and lon is not None:
        _ensure_grid(
            grid_dir, name, float(lat), float(lon), half_w, half_h,
            res, photo, use_google, google_zoom, rebuild=a.rebuild, refetch=a.refetch,
        )

    hires_dirs: list[str] = []
    for h in spec.get("hires", []):
        if isinstance(h, str):
            hires_dirs.append(h)
        elif isinstance(h, dict):
            hd = Path(h["grid"])
            _ensure_grid(
                hd, h.get("name", hd.name), float(h["lat"]), float(h["lon"]),
                float(h.get("half_w", 120.0)), float(h.get("half_h", 75.0)),
                float(h.get("res", 0.25)), h.get("photo", "seamlessphoto"),
                bool(h.get("google", True)), float(h.get("google_zoom", 21.0)),
                rebuild=a.rebuild, refetch=a.refetch,
            )
            hires_dirs.append(str(hd))
    for hd_str in a.hires:
        if hd_str not in hires_dirs:
            hires_dirs.append(hd_str)

    areas_path = a.areas or spec.get("areas")
    sheet_path = a.sheet or spec.get("sheet")
    areas = load_areas(areas_path) if areas_path else None
    sheet = json.loads(Path(sheet_path).read_text(encoding="utf-8")) if sheet_path else None
    raw_sites = a.site or spec.get("sites", [])
    sites = [parse_site(s) if isinstance(s, str) else (s["name"], float(s["lat"]), float(s["lon"])) for s in raw_sites]

    out_dxf.parent.mkdir(parents=True, exist_ok=True)
    res_list = write_route_dxf(
        grid_dir, out_dxf, sites,
        snap=float(a.snap if a.snap is not None else spec.get("snap", 40.0)),
        dim=float(a.dim if a.dim is not None else spec.get("dim", 0.55)),
        title=a.title or spec.get("title"),
        sheet=sheet, areas=areas, hires=hires_dirs,
    )
    for r in res_list:
        print(f"{r['name']}: ({r['x']}, {r['y']}) " + (f"交差点へ {r['moved']}m" if r["moved"] is not None else "座標のまま"))
    print(f"DXF → {out_dxf}")

    pdf_out = a.pdf or spec.get("pdf")
    if pdf_out and sheet is not None:
        pdf_path = out_dxf.with_suffix(".pdf") if pdf_out is True else Path(pdf_out)
        names = layouts_to_pdf(out_dxf, pdf_path)
        print(f"PDF ({len(names)} ページ) → {pdf_path}")


def cmd_route_dxf(a) -> None:
    from area_schema import load_areas
    sites = [parse_site(s) for s in a.site]
    sheet = json.loads(Path(a.sheet).read_text(encoding="utf-8")) if a.sheet else None
    areas = load_areas(a.areas) if a.areas else None
    res = write_route_dxf(Path(a.grid), Path(a.out), sites, snap=a.snap, dim=a.dim, title=a.title, sheet=sheet, areas=areas,
                          hires=a.hires)
    for r in res:
        print(f"{r['name']}: ({r['x']}, {r['y']}) " + (f"交差点へ {r['moved']}m" if r["moved"] is not None else "座標のまま"))
    print(f"→ {a.out}")
