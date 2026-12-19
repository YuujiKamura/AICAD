"""測量図 DXF（AICAD で .tfv → .dxf 変換したもの等）から施工範囲ポリゴンを抽出し areas.json 雛形を生成する。"""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path

import ezdxf
from shapely.geometry import Polygon
from shapely.ops import unary_union


def _longest_edge_angle(coords: list[tuple[float, float]]) -> float:
    best_len = -1.0
    best_ang = 0.0
    n = len(coords)
    for i in range(n):
        x0, y0 = coords[i]
        x1, y1 = coords[(i + 1) % n]
        d = math.hypot(x1 - x0, y1 - y0)
        if d > best_len:
            best_len = d
            best_ang = math.degrees(math.atan2(y1 - y0, x1 - x0))
    return round(best_ang, 4)


def _to_st(pts: list[tuple[float, float]], origin: tuple[float, float], angle_deg: float) -> list[list[float]]:
    rad = math.radians(-angle_deg)
    c, s = math.cos(rad), math.sin(rad)
    ox, oy = origin
    out: list[list[float]] = []
    for x, y in pts:
        dx, dy = x - ox, y - oy
        out.append([round(dx * c - dy * s, 3), round(dx * s + dy * c, 3)])
    return out


def extract_areas_from_dxf(
    dxf_path: str | Path,
    *,
    unit_scale: float | None = None,
    merge_gap_m: float = 0.02,
    simplify_tol_m: float = 0.005,
    min_area_m2: float = 1.0,
    max_x_m: float | None = None,
    include_layers: set[str] | None = None,
    exclude_layers: set[str] | None = None,
) -> list[dict]:
    """閉じた LWPOLYLINE 群（三角分割された展開図等）を結合し、施工範囲リストを返す。"""
    doc = ezdxf.readfile(Path(dxf_path))
    excl = exclude_layers or {"C-TTL-FRAM", "FRAME"}
    raw_polys: list[tuple[str, list[tuple[float, float]]]] = []
    for e in doc.modelspace().query("LWPOLYLINE"):
        if not e.closed or e.dxf.layer in excl:
            continue
        pts = [(float(x), float(y)) for x, y in e.get_points("xy")]
        if len(pts) >= 3:
            raw_polys.append((e.dxf.layer, pts))
    if not raw_polys:
        return []

    if include_layers is None and any(layer == "AREA_BOUNDARY" for layer, _ in raw_polys):
        raw_polys = [(layer, pts) for layer, pts in raw_polys if layer == "AREA_BOUNDARY"]
    elif include_layers is not None:
        raw_polys = [(layer, pts) for layer, pts in raw_polys if layer in include_layers]
    if not raw_polys:
        return []

    if unit_scale is None:
        max_abs = max(max(abs(x), abs(y)) for _, pts in raw_polys for x, y in pts)
        unit_scale = 0.001 if max_abs > 500.0 else 1.0

    polys: list[Polygon] = []
    for _, pts in raw_polys:
        scaled = [(x * unit_scale, y * unit_scale) for x, y in pts]
        p = Polygon(scaled)
        if not p.is_valid:
            p = p.buffer(0)
        if p.area <= 0:
            continue
        if max_x_m is not None and p.bounds[2] > max_x_m:
            continue
        polys.append(p)
    if not polys:
        return []

    half_gap = merge_gap_m / 2.0
    merged = unary_union([p.buffer(half_gap, join_style=2) for p in polys] if half_gap > 0 else polys)
    geoms = list(merged.geoms) if hasattr(merged, "geoms") else [merged]

    out: list[dict] = []
    idx = 0
    for g in geoms:
        if half_gap > 0:
            g = g.buffer(-half_gap, join_style=2)
        if g.is_empty or g.area < min_area_m2:
            continue
        parts = list(g.geoms) if hasattr(g, "geoms") else [g]
        for part in parts:
            if part.area < min_area_m2:
                continue
            simp = part.simplify(simplify_tol_m, preserve_topology=True)
            coords = list(simp.exterior.coords)[:-1]
            if len(coords) < 3:
                continue
            idx += 1
            cx, cy = part.centroid.x, part.centroid.y
            ang = _longest_edge_angle(coords)
            out.append({
                "name": f"箇所{idx}",
                "anchor": [round(cx, 3), round(cy, 3)],
                "angle": ang,
                "pts": _to_st(coords, (cx, cy), ang),
                "area_m2": round(part.area, 2),
            })
    return out


def _poly_signed_area(pts: list[tuple[float, float]]) -> float:
    return sum(a[0] * b[1] - b[0] * a[1] for a, b in zip(pts, pts[1:] + pts[:1])) / 2.0


def _point_in_tri(p: tuple[float, float], a: tuple[float, float], b: tuple[float, float], c: tuple[float, float]) -> bool:
    def cross(o, u, v):
        return (u[0] - o[0]) * (v[1] - o[1]) - (u[1] - o[1]) * (v[0] - o[0])
    c1 = cross(a, b, p)
    c2 = cross(b, c, p)
    c3 = cross(c, a, p)
    return c1 >= -1e-9 and c2 >= -1e-9 and c3 >= -1e-9


def triangulate_polygon(pts: list[tuple[float, float]]) -> list[tuple[int, int, int]]:
    """単純多角形を耳切り法で三角形分割し、頂点インデックスの組を返す。"""
    n = len(pts)
    if n < 3:
        return []
    ccw = _poly_signed_area(pts) >= 0
    order = list(range(n)) if ccw else list(reversed(range(n)))
    tris: list[tuple[int, int, int]] = []
    guard = 0
    while len(order) > 3 and guard < n * n:
        guard += 1
        clipped = False
        m = len(order)
        for k in range(m):
            ia, ib, ic = order[(k - 1) % m], order[k], order[(k + 1) % m]
            a, b, c = pts[ia], pts[ib], pts[ic]
            if (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0]) <= 1e-12:
                continue
            if any(_point_in_tri(pts[idx], a, b, c) for idx in order if idx not in (ia, ib, ic)):
                continue
            tris.append((ia, ib, ic))
            order.pop(k)
            clipped = True
            break
        if not clipped:
            break
    if len(order) == 3:
        tris.append((order[0], order[1], order[2]))
    return tris


def _area_world_pts(area: dict) -> list[tuple[float, float]]:
    ox, oy = (float(area.get("anchor", [0.0, 0.0])[0]), float(area.get("anchor", [0.0, 0.0])[1]))
    rad = math.radians(float(area.get("angle", 0.0)))
    c, s = math.cos(rad), math.sin(rad)
    return [(round(ox + p[0] * c - p[1] * s, 3), round(oy + p[0] * s + p[1] * c, 3)) for p in area["pts"]]


def extract_centerlines_from_dxf(
    dxf_path: str | Path,
    *,
    unit_scale: float | None = None,
    layer: str = "CENTERLINE",
) -> list[list[list[float]]]:
    """DXF から中心線ポリラインを抽出する（m 単位）。"""
    doc = ezdxf.readfile(Path(dxf_path))
    raw: list[list[tuple[float, float]]] = []
    for e in doc.modelspace().query("LWPOLYLINE"):
        if e.dxf.layer == layer:
            pts = [(float(x), float(y)) for x, y in e.get_points("xy")]
            if len(pts) >= 2:
                raw.append(pts)
    if not raw:
        return []
    if unit_scale is None:
        max_abs = max(max(abs(x), abs(y)) for pts in raw for x, y in pts)
        unit_scale = 0.001 if max_abs > 500.0 else 1.0
    return [[[round(x * unit_scale, 3), round(y * unit_scale, 3)] for x, y in pts] for pts in raw]


def area_to_tenkai_spec(
    area: dict,
    *,
    name: str | None = None,
    centerlines: list[dict] | None = None,
    road: list | None = None,
    block: dict | None = None,
    min_edge: float = 5.0,
) -> dict:
    """areas.json の 1 施工範囲を tenkai.py 用の spec dict（points / target / blocks）へ変換する。"""
    wpts = _area_world_pts(area)
    names = [f"P{i + 1}" for i in range(len(wpts))]
    points = {nm: [x, y] for nm, (x, y) in zip(names, wpts)}
    tris = triangulate_polygon(wpts)
    blocks = [[names[i], names[j], names[k]] for i, j, k in tris]
    spec: dict = {
        "name": name or area.get("name", "展開図"),
        "points": points,
        "target": names,
        "blocks": blocks,
        "min_edge": min_edge,
    }
    if road:
        spec["road"] = road
    if centerlines:
        spec["centerlines"] = centerlines
    if block:
        spec["block"] = block
    return spec


def estimate_corner_fillet(corner: tuple[float, float], ua: tuple[float, float], ub: tuple[float, float], arc_pts: list[tuple[float, float]]) -> float:
    """marking_sheet.fit_fillet_r を呼び出し、隅切り点群から最適 R (m) を返す。"""
    from marking_sheet import fit_fillet_r
    return fit_fillet_r(corner, ua, ub, arc_pts)


def main() -> None:
    ap = argparse.ArgumentParser(description="DXF（.tfv 変換済み等）から施工範囲 areas.json 雛形を抽出する")
    ap.add_argument("dxf", help="入力 DXF パス")
    ap.add_argument("--out", help="出力 JSON パス（省略時は標準出力）")
    ap.add_argument("--tenkai-spec", help="tenkai.py 用 spec JSON 出力パス（先頭箇所または --index 指定箇所）")
    ap.add_argument("--index", type=int, default=0, help="--tenkai-spec 出力時の対象箇所インデックス（既定 0）")
    ap.add_argument("--name", help="--tenkai-spec 時の図面名")
    ap.add_argument("--centerline-layer", default="CENTERLINE", help="--tenkai-spec 時に抽出する中心線レイヤー名")
    ap.add_argument("--unit-scale", type=float, default=None, help="DXF 座標→m の倍率（省略時は自動判定: >500 は 0.001, それ以外は 1.0）")
    ap.add_argument("--layer", action="append", default=None, help="抽出対象レイヤー（複数可。省略時は AREA_BOUNDARY があればそれを優先）")
    ap.add_argument("--merge-gap", type=float, default=0.02, help="隣接ポリゴン結合許容 (m)")
    ap.add_argument("--min-area", type=float, default=1.0, help="最小面積 (m2)")
    ap.add_argument("--max-x", type=float, default=None, help="x 座標上限 (m)（凡例等除外用）")
    args = ap.parse_args()

    areas = extract_areas_from_dxf(
        args.dxf,
        unit_scale=args.unit_scale,
        merge_gap_m=args.merge_gap,
        min_area_m2=args.min_area,
        max_x_m=args.max_x,
        include_layers=set(args.layer) if args.layer else None,
    )
    if args.tenkai_spec:
        if not areas:
            raise SystemExit("抽出できる施工範囲がありません")
        ar = areas[args.index]
        cls_pts = extract_centerlines_from_dxf(args.dxf, unit_scale=args.unit_scale, layer=args.centerline_layer)
        cls = [{"name": "本線", "pts": pts, "pitch": 20, "max_w": 15} for pts in cls_pts]
        spec = area_to_tenkai_spec(ar, name=args.name or ar["name"], centerlines=cls or None)
        Path(args.tenkai_spec).write_text(json.dumps(spec, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"tenkai spec ({len(spec['target'])} 測点, {len(spec['blocks'])} 区画) → {args.tenkai_spec}")
        return
    txt = json.dumps(areas, ensure_ascii=False, indent=2)
    if args.out:
        Path(args.out).write_text(txt, encoding="utf-8")
        print(f"{len(areas)} 箇所を抽出 → {args.out}")
    else:
        print(txt)


if __name__ == "__main__":
    main()
