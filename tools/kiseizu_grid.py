#!/usr/bin/env python3
"""規制図の「メートル方眼」づくりと、AICAD での島・誘導員の配置。

現場の点（橋の端など）を原点 (0,0) にし、東を +x・北を +y、単位をメートルにした
平らな方眼に、航空写真・道路の線・配置した島と誘導員をそろえる。

  build     地理院の航空写真（位置の基準）＋基盤地図情報の線（道路の端・歩道・川・建物）
            ＋OSM の道路中心線＋10m 方眼 → grid.dxf / background.png / grid.json
  add-image もっと細かい画像（Google マップの航空写真の画面など）を、地図の倍率から位置の
            見当をつけ、地理院の写真と画素で突き合わせて背景に重ねる
  import-px 既存の図の写真ピクセル座標（z18 の世界ピクセル基準）をメートルの配置表に直す
  islands   現場の基準（交差点の中心・北側や東側など各方向の道路の向き・停止線・車線幅、site.json）から、
            「交差点のどちら側の、停止線から何 m、中央線から何 m」で決めた島と誘導員の配置表を作る
  push      配置表（plan.json）を AICAD（CP 127.0.0.1:9876）に送って画面に出す
  pull      AICAD で直した結果を配置表に読み戻す
  pptx      配置表を背景の上に描いた A3 横の pptx を出す（島は点を動かせる多角形）
  preview   背景に線・方眼・配置表を重ねた PNG（目で位置を確かめる用）
  route-dxf 方眼から広域の路線図 DXF（基盤地図・OSM の線＋薄い航空写真 IMAGE＋施工箇所の丸）

配置表 plan.json（すべてメートル）:
  {"islands": [{"name": "大きい島", "pts": [[x, y], ...]}],
   "guards":  [{"name": "北", "x": 1.2, "y": -3.4, "k": "B"}]}

座標の決まり: Web メルカトル（地理院・Google と同じ）の z18 世界ピクセルを、原点の緯度の
1ピクセルの長さ（m）で割り戻す。数百 m の範囲なら誤差は 1cm 未満。
"""
from __future__ import annotations

import argparse
import datetime
import io
import json
import math
import re
import socket
import sys
import time
import urllib.parse
import urllib.request
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

UA = {"User-Agent": "kiseizu-grid/1.0"}
Z = 18                                   # 位置の基準にする地理院タイルのズーム
EARTH_C = 156543.03392804097             # z0 の赤道での 1px の長さ（m）
OVERPASS = ["https://overpass-api.de/api/interpreter",
            "https://overpass.private.coffee/api/interpreter",
            "https://lz4.overpass-api.de/api/interpreter"]
# Google マップの画面（1568x778 前後）で地図に重なる操作部品。割合で持つ。
GOOGLE_UI = [(0.00, 0.00, 0.245, 0.275),  # 左上の検索・候補の枠（1304 幅では「職場・自宅・この地域」の札が x 312px まで。2026-12-07 中之瀬橋）
             (0.165, 0.00, 0.82, 0.06),   # 上の絞り込みボタン（1304 幅では x 1060px まで）
             (0.95, 0.00, 1.00, 0.06),    # 右上のアカウント
             (0.93, 0.80, 1.00, 1.00),    # 右下のズーム・方位
             (0.00, 0.91, 0.07, 1.00),    # 左下のレイヤ（1568 幅で x 57〜104px）
             (0.00, 0.955, 1.00, 1.00),   # 下の帯（著作権表示・縮尺）
             (0.00, 0.00, 0.03, 1.00)]    # 左端の縦の帯（マップに相談・保存済み・最近の場所。2026-12 の画面）


# ---------------------------------------------------------------- 座標
def world_px(lat: float, lon: float, z: int = Z) -> tuple[float, float]:
    n = 2 ** z * 256
    return (lon + 180) / 360 * n, (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2 * n


def latlon(wx: float, wy: float, z: int = Z) -> tuple[float, float]:
    n = 2 ** z * 256
    return math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * wy / n)))), wx / n * 360 - 180


class Frame:
    """原点（緯度経度）を中心にしたメートル方眼。"""

    def __init__(self, lat0: float, lon0: float):
        self.lat0, self.lon0 = lat0, lon0
        self.wx0, self.wy0 = world_px(lat0, lon0)
        self.mpp = EARTH_C * math.cos(math.radians(lat0)) / 2 ** Z   # z18 の 1px の長さ（m）

    def w2m(self, wx, wy):
        return (wx - self.wx0) * self.mpp, -(wy - self.wy0) * self.mpp

    def m2w(self, x, y):
        return self.wx0 + x / self.mpp, self.wy0 - y / self.mpp

    def ll2m(self, lat, lon):
        return self.w2m(*world_px(lat, lon))

    def m2ll(self, x, y):
        return latlon(*self.m2w(x, y))


def load_grid(d: Path) -> tuple[dict, Frame]:
    g = json.loads((d / "grid.json").read_text(encoding="utf-8"))
    return g, Frame(g["lat0"], g["lon0"])


# ---------------------------------------------------------------- 取得
def http(url: str, data: bytes | None = None, timeout: int = 60) -> bytes:
    return urllib.request.urlopen(urllib.request.Request(url, data=data, headers=UA), timeout=timeout).read()


def tile_cached(cache: Path, kind: str, z: int, x: int, y: int, ext: str) -> bytes | None:
    f = cache / kind / str(z) / str(x) / f"{y}.{ext}"
    if f.exists():
        return f.read_bytes()
    try:
        b = http(f"https://cyberjapandata.gsi.go.jp/xyz/{kind}/{z}/{x}/{y}.{ext}")
    except Exception as e:                      # 海や範囲外は 404
        print(f"  タイルなし {kind}/{z}/{x}/{y}: {e}", file=sys.stderr)
        return None
    f.parent.mkdir(parents=True, exist_ok=True)
    f.write_bytes(b)
    return b


def gsi_mosaic(cache: Path, kind: str, wx0: int, wy0: int, w: int, h: int, ext: str) -> Image.Image:
    """z18 世界ピクセルの左上 (wx0, wy0) から w×h の範囲をタイルでつなぐ。"""
    im = Image.new("RGB", (w, h), "white")
    for tx in range(wx0 // 256, (wx0 + w) // 256 + 1):
        for ty in range(wy0 // 256, (wy0 + h) // 256 + 1):
            b = tile_cached(cache, kind, Z, tx, ty, ext)
            if b:
                im.paste(Image.open(io.BytesIO(b)).convert("RGB"), (tx * 256 - wx0, ty * 256 - wy0))
    return im


def fgd_features(cache: Path, wx0: int, wy0: int, w: int, h: int) -> list[dict]:
    """基盤地図情報（地理院 experimental_fgd、z18）の線。タイルをまたぐ線は切れたまま使う。"""
    out = []
    for tx in range(wx0 // 256, (wx0 + w) // 256 + 1):
        for ty in range(wy0 // 256, (wy0 + h) // 256 + 1):
            b = tile_cached(cache, "experimental_fgd", Z, tx, ty, "geojson")
            if b:
                out += json.loads(b)["features"]
    return out


def osm_roads(cache: Path, s: float, w: float, n: float, e: float) -> list[dict]:
    f = cache / f"osm_{s:.5f}_{w:.5f}_{n:.5f}_{e:.5f}.json"
    if f.exists():
        return json.loads(f.read_text(encoding="utf-8"))["elements"]
    q = f'[out:json][timeout:60];way["highway"]({s},{w},{n},{e});out tags geom;'
    for i in range(9):
        try:
            d = json.loads(http(OVERPASS[i % 3], urllib.parse.urlencode({"data": q}).encode(), 90))
            f.parent.mkdir(parents=True, exist_ok=True)
            f.write_text(json.dumps(d, ensure_ascii=False), encoding="utf-8")
            return d["elements"]
        except Exception as ex:
            print(f"  Overpass 失敗（{OVERPASS[i % 3]}）: {ex}", file=sys.stderr)
            time.sleep(15)
    print("  OSM の道路中心線は取れなかった（無しで続ける）", file=sys.stderr)
    return []


# ---------------------------------------------------------------- build
LAYERS = {  # レイヤ名: (DXF の色番号, 説明)
    "道路の端": (7, "基盤地図情報 道路縁"),
    "歩道の線": (3, "基盤地図情報 道路構成線（歩道）"),
    "道路の線_その他": (8, "基盤地図情報 道路構成線（歩道以外）"),
    "川の線": (5, "基盤地図情報 水涯線"),
    "建物": (30, "基盤地図情報 建築物の外周線"),
    "道路中心線_OSM": (1, "OpenStreetMap の道路（車道の中心の目安）"),
    "方眼": (9, "10m 方眼"),
}


def clip_polyline(pts, hw: float, hh: float, margin: float = 5.0) -> list[list[tuple[float, float]]]:
    """線を範囲（±hw × ±hh、縁に margin の余り）で切る。範囲の外へ数 km 伸びる川や道路が
    図面に残ると、AICAD の全体表示がそれに合わせて縮み、現場が点のようになる。
    範囲を出て戻る線は、範囲内の部分ごとに分けて返す。"""
    from shapely.geometry import LineString, box
    if len(pts) < 2:
        return []
    cut = LineString(pts).intersection(box(-hw - margin, -hh - margin, hw + margin, hh + margin))
    lines = getattr(cut, "geoms", [cut])
    return [[(x, y) for x, y, *_ in g.coords] for g in lines
            if g.geom_type == "LineString" and not g.is_empty and len(g.coords) >= 2]


def clip_dxf(path: Path, hw: float, hh: float) -> int:
    """出来ている grid.dxf の線を範囲で切り直す（背景画像には触らない）。切った線の数を返す。"""
    import ezdxf
    doc = ezdxf.readfile(path)
    msp = doc.modelspace()
    n = 0
    for e in list(msp.query("LWPOLYLINE")):
        pts = [(x, y) for x, y, *_ in e.get_points()]
        runs = clip_polyline(pts, hw, hh)
        if len(runs) == 1 and runs[0] == pts:
            continue
        lay = e.dxf.layer
        msp.delete_entity(e)
        for run in runs:
            msp.add_lwpolyline(run, dxfattribs={"layer": lay})
        n += 1
    doc.saveas(path)
    return n


def fgd_layer(p: dict) -> str | None:
    c, t = p.get("class"), p.get("type", "")
    if c == "RdEdg":
        return "道路の端"
    if c == "RdCompt":
        return "歩道の線" if "歩道" in t else "道路の線_その他"
    if c == "WL":
        return "川の線"
    if c in ("BldL", "BldA"):
        return "建物"
    return None


def cmd_build(a) -> None:
    import ezdxf
    out = Path(a.out); out.mkdir(parents=True, exist_ok=True)
    cache = Path(a.cache) if a.cache else out / "_cache"
    fr = Frame(a.lat, a.lon)
    hw, hh, res = a.half_w, a.half_h, a.res
    # 背景の範囲（z18 世界ピクセル）
    wl, wt = fr.m2w(-hw, hh)
    wr, wb = fr.m2w(hw, -hh)
    wx0, wy0 = int(math.floor(wl)), int(math.floor(wt))
    pw, ph = int(math.ceil(wr)) - wx0, int(math.ceil(wb)) - wy0
    print(f"範囲 東西 {2*hw:.0f}m × 南北 {2*hh:.0f}m、地理院 z18 {pw}×{ph}px（1px={fr.mpp:.3f}m）")

    photo = gsi_mosaic(cache, a.photo, wx0, wy0, pw, ph, "jpg")
    photo.save(out / "gsi_z18.jpg", quality=95)
    # 背景はメートル方眼に合わせて res m/px に引き伸ばす（左上 = (-hw, hh)）
    W, H = int(round(2 * hw / res)), int(round(2 * hh / res))
    sx, sy = fr.mpp / res, fr.mpp / res
    ox, oy = (wl - wx0) * sx, (wt - wy0) * sy
    bg = photo.resize((int(pw * sx), int(ph * sy)), Image.BICUBIC).crop((int(ox), int(oy), int(ox) + W, int(oy) + H))
    bg.save(out / "background.png")

    doc = ezdxf.new("R2010")
    doc.header["$INSUNITS"] = 6            # メートル
    doc.header["$MEASUREMENT"] = 1
    for name, (col, _) in LAYERS.items():
        doc.layers.add(name, color=col)
    msp = doc.modelspace()

    def add_clipped(pts, lay):
        for run in clip_polyline(pts, hw, hh):
            msp.add_lwpolyline(run, dxfattribs={"layer": lay})
            counts[lay] = counts.get(lay, 0) + 1

    counts: dict[str, int] = {}
    for f in fgd_features(cache, wx0, wy0, pw, ph):
        lay = fgd_layer(f["properties"])
        g = f["geometry"]
        if not lay or g["type"] not in ("LineString", "MultiLineString", "Polygon"):
            continue
        parts = [g["coordinates"]] if g["type"] == "LineString" else g["coordinates"]
        for line in parts:
            pts = [fr.ll2m(la, lo) for lo, la, *_ in line]
            add_clipped(pts, lay)

    s_, w_ = fr.m2ll(-hw, -hh); n_, e_ = fr.m2ll(hw, hh)
    for el in osm_roads(cache, s_, w_, n_, e_):
        t = el.get("tags", {})
        if t.get("highway") in ("footway", "path", "steps", "cycleway", "track", "service", "pedestrian"):
            continue
        pts = [fr.ll2m(p["lat"], p["lon"]) for p in el.get("geometry", [])]
        add_clipped(pts, "道路中心線_OSM")

    step = 10
    for v in range(-int(hw // step) * step, int(hw) + 1, step):
        msp.add_line((v, -hh), (v, hh), dxfattribs={"layer": "方眼"})
        if v % 50 == 0:
            msp.add_text(f"{v}m", dxfattribs={"layer": "方眼", "height": 1.5}).set_placement((v + 0.5, -hh + 0.5))
    for v in range(-int(hh // step) * step, int(hh) + 1, step):
        msp.add_line((-hw, v), (hw, v), dxfattribs={"layer": "方眼"})
        if v % 50 == 0:
            msp.add_text(f"{v}m", dxfattribs={"layer": "方眼", "height": 1.5}).set_placement((-hw + 0.5, v + 0.5))
    msp.add_circle((0, 0), 0.5, dxfattribs={"layer": "方眼", "color": 1})
    doc.saveas(out / "grid.dxf")

    grid = {"name": a.name, "lat0": a.lat, "lon0": a.lon, "half_w": hw, "half_h": hh, "res": res,
            "z18_mpp": fr.mpp, "background": "background.png",
            "background_placement": {"x": -hw, "y": -hh, "w": 2 * hw, "h": 2 * hh},
            "sources": ["地理院タイル（" + a.photo + "）", "基盤地図情報（地理院 experimental_fgd）", "OpenStreetMap"],
            "images": []}
    (out / "grid.json").write_text(json.dumps(grid, ensure_ascii=False, indent=1), encoding="utf-8")
    print("線の本数:", ", ".join(f"{k} {v}" for k, v in counts.items()) or "なし")
    print(f"→ {out / 'grid.dxf'} / background.png（{W}×{H}px、1px={res}m）/ grid.json")


# ---------------------------------------------------------------- add-image
def parse_masks(spec: list[str], w: int, h: int) -> list[tuple[int, int, int, int]]:
    out = []
    for s in spec or []:
        if s == "google":
            out += [(int(x0 * w), int(y0 * h), int(x1 * w), int(y1 * h)) for x0, y0, x1, y1 in GOOGLE_UI]
        else:
            out.append(tuple(int(float(v)) for v in s.split(",")))
    return out


ECC_MOTIONS = ("translation", "euclidean")


class _SkipEcc(Exception):
    pass


def align_ecc(ref, img, mask, motion: str = "translation"):
    """img(W·x) ≈ ref(x) となる 2×3 の W と一致度を返す（cv2.findTransformECC）。
    translation: 平行移動だけ。Google マップも地理院の写真も北が真上の Web メルカトルなので、既定はこれ
    （回転を許すと一致度の弱い所で 1〜2° 回り、橋の向きが狂った。2026-12-06 間島橋）。
    euclidean: 回転＋平行移動（向きの分からない写真用）。"""
    import cv2
    if motion not in ECC_MOTIONS:
        raise ValueError(f"motion は {ECC_MOTIONS} のどれか: {motion}")
    mode = cv2.MOTION_TRANSLATION if motion == "translation" else cv2.MOTION_EUCLIDEAN
    return cv2.findTransformECC(ref, img, np.eye(2, 3, dtype=np.float32), mode,
                                (cv2.TERM_CRITERIA_EPS | cv2.TERM_CRITERIA_COUNT, 500, 1e-7), mask, 5)


def shift_world(M, dx_m: float, dy_m: float, mpp: float):
    """画像 px → 世界 px の 2×3 変換 M を、方眼で東へ dx_m・北へ dy_m（m）ずらした変換を返す。
    世界 px は y が下向きなので、北へずらすと ty は減る。"""
    M = np.array(M, dtype=float).copy()
    M[0, 2] += dx_m / mpp
    M[1, 2] -= dy_m / mpp
    return M


def cmd_add_image(a) -> None:
    import cv2
    d = Path(a.grid)
    g, fr = load_grid(d)
    src = Image.open(a.image).convert("RGB")
    W0, H0 = src.size
    valid = np.full((H0, W0), 255, np.uint8)
    for x0, y0, x1, y1 in parse_masks(a.mask, W0, H0):
        valid[max(0, y0):y1, max(0, x0):x1] = 0
    # 見当：画像の中心 = (lat, lon)、画像 1px = z18 の 1/s px
    s = 2 ** (a.zoom - Z) * a.dpr
    cwx, cwy = world_px(a.lat, a.lon)
    # 画像 px → z18 世界 px の相似変換 [a -b tx; b a ty]
    M = np.array([[1 / s, 0, cwx - W0 / 2 / s], [0, 1 / s, cwy - H0 / 2 / s]])

    # 地理院の写真の z18 画素と突き合わせて見当を直す（ECC、回転＋平行移動）。
    # 画像を z18 の大きさに縮めた small と、地理院の写真を見当の位置で同じ枠に写した ref を比べる。
    gsi = np.asarray(Image.open(d / "gsi_z18.jpg").convert("L"))
    gx0, gy0 = (math.floor(v) for v in fr.m2w(-g["half_w"], g["half_h"]))
    sw, sh = max(8, round(W0 / s)), max(8, round(H0 / s))
    small = cv2.resize(np.asarray(src.convert("L")), (sw, sh), interpolation=cv2.INTER_AREA)
    smask = cv2.erode(cv2.resize(valid, (sw, sh), interpolation=cv2.INTER_NEAREST), np.ones((3, 3), np.uint8))
    Ms = M @ np.diag([s, s, 1.0])                         # small px → 世界 px
    Tg = Ms.copy(); Tg[0, 2] -= gx0; Tg[1, 2] -= gy0       # small px → 地理院の写真 px
    ref = cv2.warpAffine(gsi, Tg.astype(np.float32), (sw, sh), flags=cv2.INTER_LINEAR | cv2.WARP_INVERSE_MAP)
    shift_m = None

    def prep(im):
        im = cv2.GaussianBlur(im.astype(np.float32), (0, 0), 1.0)
        return cv2.normalize(im, None, 0, 1, cv2.NORM_MINMAX)
    try:
        if a.motion == "none":
            raise _SkipEcc
        # small(W·x) ≈ ref(x) となる W。ref の x は世界 Ms(x)、small の y=W·x は世界 Ms(W⁻¹·y)。
        cc, W = align_ecc(prep(ref), prep(small), smask, a.motion)
        Winv = np.vstack([cv2.invertAffineTransform(W), [0, 0, 1]])
        newM = Ms @ Winv @ np.diag([1 / s, 1 / s, 1.0])
        c_old = M @ [W0 / 2, H0 / 2, 1]; c_new = newM @ [W0 / 2, H0 / 2, 1]
        shift_m = math.hypot(*(c_new - c_old)) * fr.mpp
        rot = math.degrees(math.atan2(W[1, 0], W[0, 0]))
        print(f"突き合わせ: 一致度 {cc:.3f}、見当からのずれ {shift_m:.2f}m、回転 {rot:.2f}°")
        if cc < a.min_cc or shift_m > a.search or abs(rot) > 3:
            print("  一致が弱い・ずれが大きいので、見当のまま使う", file=sys.stderr)
        else:
            M = newM
    except cv2.error as e:
        print(f"  突き合わせ失敗（見当のまま使う）: {e}", file=sys.stderr)
    except _SkipEcc:
        print("突き合わせしない（--motion none、見当のまま）")
    if a.shift:
        M = shift_world(M, a.shift[0], a.shift[1], fr.mpp)
        print(f"手で与えたずれ: 東へ {a.shift[0]:+.2f}m・北へ {a.shift[1]:+.2f}m")

    # 背景（res m/px、左上 = (-hw, hh)）の上に貼る。背景 px → 世界 px → 画像 px の逆写像。
    bg = Image.open(d / g["background"]).convert("RGB")
    res, hw, hh = g["res"], g["half_w"], g["half_h"]
    wl, wt = fr.m2w(-hw, hh)
    k = res / fr.mpp                                       # 背景 1px = 世界 k px
    B = np.array([[k, 0, wl], [0, k, wt], [0, 0, 1]])      # 背景 px → 世界 px
    Mi = np.linalg.inv(np.vstack([M, [0, 0, 1]]))          # 世界 px → 画像 px
    T = (Mi @ B)[:2].astype(np.float32)                     # 背景 px → 画像 px
    Wb, Hb = bg.size
    warped = cv2.warpAffine(np.asarray(src), T, (Wb, Hb), flags=cv2.INTER_CUBIC | cv2.WARP_INVERSE_MAP,
                            borderMode=cv2.BORDER_CONSTANT)
    wmask = cv2.warpAffine(valid, T, (Wb, Hb), flags=cv2.INTER_NEAREST | cv2.WARP_INVERSE_MAP, borderValue=0)
    wmask = cv2.erode(wmask, np.ones((5, 5), np.uint8))
    base = np.asarray(bg).copy()
    base[wmask > 0] = warped[wmask > 0]
    Image.fromarray(base).save(d / g["background"])
    px = M @ np.array([[0, W0, W0, 0], [0, 0, H0, H0], [1, 1, 1, 1]])
    corners = [fr.w2m(px[0, i], px[1, i]) for i in range(4)]
    g.setdefault("images", []).append({"file": str(Path(a.image)), "source": a.source, "lat": a.lat, "lon": a.lon, "zoom": a.zoom,
                        "img_px_per_m": 1 / (math.sqrt(abs(np.linalg.det(M[:, :2]))) * fr.mpp),
                        "ecc_shift_m": shift_m, "motion": a.motion, "shift_m": list(a.shift) if a.shift else None, "corners_m": [[round(x, 2), round(y, 2)] for x, y in corners]})
    if a.source and a.source not in g.setdefault("sources", []):
        g["sources"].append(a.source)
    (d / "grid.json").write_text(json.dumps(g, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"→ 背景に重ねた（画像 1m = {g['images'][-1]['img_px_per_m']:.1f}px）: "
          + " ".join(f"({x:.0f},{y:.0f})" for x, y in corners))


def gsi_background(g: dict, fr: "Frame", d: Path) -> Image.Image:
    """build と同じ作り方で、地理院の写真（gsi_z18.jpg）だけの背景を作る"""
    hw, hh, res = g["half_w"], g["half_h"], g["res"]
    wl, wt = fr.m2w(-hw, hh)
    wx0, wy0 = int(math.floor(wl)), int(math.floor(wt))
    photo = Image.open(d / "gsi_z18.jpg").convert("RGB")
    pw, ph = photo.size
    W, H = int(round(2 * hw / res)), int(round(2 * hh / res))
    s = fr.mpp / res
    ox, oy = (wl - wx0) * s, (wt - wy0) * s
    return photo.resize((int(pw * s), int(ph * s)), Image.BICUBIC).crop((int(ox), int(oy), int(ox) + W, int(oy) + H))


def image_to_bg(entry: dict, size: tuple[int, int], g: dict, shift_m=(0.0, 0.0)) -> np.ndarray:
    """grid.json の images の1件の corners_m（画像の四隅の m 座標）から、画像 px → 背景 px の写像（2×3）。
    重ね位置は add-image の時に決めた値をそのまま使う（突き合わせをやり直さない＝線形が写真から外れない）"""
    import cv2
    W0, H0 = size
    hw, hh, res = g["half_w"], g["half_h"], g["res"]
    c = entry["corners_m"]
    src = np.float32([[0, 0], [W0, 0], [W0, H0]])
    dst = np.float32([[(x + shift_m[0] + hw) / res, (hh - y - shift_m[1]) / res] for x, y in c[:3]])
    return cv2.getAffineTransform(src, dst)


def parse_layer(spec: str) -> dict:
    """--layer の書き方: 番号[,feather=m][,shift=東m:北m][,inpaint=x0:y0:x1:y1[+…]][,mask=google|x0:y0:x1:y1]"""
    parts = spec.split(",")
    lay = {"index": int(parts[0]), "feather_m": 0.0, "shift_m": [0.0, 0.0], "inpaint": [], "masks": []}
    for p in parts[1:]:
        k, _, v = p.partition("=")
        if k == "feather":
            lay["feather_m"] = float(v)
        elif k == "shift":
            lay["shift_m"] = [float(t) for t in v.split(":")]
        elif k == "inpaint":
            lay["inpaint"] += [[int(float(t)) for t in b.split(":")] for b in v.split("+")]
        elif k == "mask":
            lay["masks"] += ["google" if b == "google" else ",".join(b.split(":")) for b in v.split("+")]
        else:
            raise ValueError(f"--layer の「{k}」は分からない（feather / shift / inpaint / mask）")
    return lay


def compose_background(g: dict, fr: "Frame", d: Path, layers: list[dict]) -> tuple[Image.Image, list[str]]:
    """地理院の写真の上に、選んだ画像だけを下から順に貼り直す。add-image を何度もやり直すと
    背景に古い重ね方が残って継ぎ目だらけになるので、使う画像だけで作り直す。
      inpaint: 画像の中の写り込み（マウスのカーソルなど）を周りの色で埋める（画像 px の箱）
      feather_m: 縁を m だけぼかして下の層となじませる（同じ Google の写真どうしの継ぎ目を消す）"""
    import cv2
    base = np.asarray(gsi_background(g, fr, d)).astype(np.float32)
    Hb, Wb = base.shape[:2]
    log = []
    for lay in layers:
        e = g["images"][lay["index"]]
        src = np.asarray(Image.open(e["file"]).convert("RGB"))
        H0, W0 = src.shape[:2]
        if lay["inpaint"]:
            m = np.zeros((H0, W0), np.uint8)
            for x0, y0, x1, y1 in lay["inpaint"]:
                m[max(0, y0):y1, max(0, x0):x1] = 255
            src = cv2.inpaint(src, m, 5, cv2.INPAINT_TELEA)
        valid = np.full((H0, W0), 255, np.uint8)
        for x0, y0, x1, y1 in parse_masks(lay["masks"], W0, H0):
            valid[max(0, y0):y1, max(0, x0):x1] = 0
        T = image_to_bg(e, (W0, H0), g, lay.get("shift_m", (0.0, 0.0)))
        warped = cv2.warpAffine(src, T, (Wb, Hb), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT)
        wmask = cv2.warpAffine(valid, T, (Wb, Hb), flags=cv2.INTER_NEAREST, borderValue=0)
        wmask = cv2.erode(wmask, np.ones((5, 5), np.uint8))
        if lay["feather_m"] > 0:
            dist = cv2.distanceTransform((wmask > 0).astype(np.uint8), cv2.DIST_L2, 5) * g["res"]
            alpha = np.clip(dist / lay["feather_m"], 0, 1)
        else:
            alpha = (wmask > 0).astype(np.float32)
        base = base * (1 - alpha[..., None]) + warped.astype(np.float32) * alpha[..., None]
        log.append(f"{lay['index']}: {Path(e['file']).name}（1m={e['img_px_per_m']:.2f}px、"
                   f"feather {lay['feather_m']}m、inpaint {len(lay['inpaint'])}、mask {lay['masks']}）")
    return Image.fromarray(np.clip(base, 0, 255).astype(np.uint8)), log


def layer_offset_m(g: dict, d: Path, a_idx: int, b_idx: int, a_shift=(0.0, 0.0)) -> tuple[float, float, float]:
    """2枚の画像を背景の方眼に写した時の、重なる所でのずれ（東 m, 北 m, 一致度）。位相相関。
    a_shift は画像 a に与えるずらし（直した後に測り直す時）"""
    import cv2
    ims = []
    for i, sh in ((a_idx, a_shift), (b_idx, (0.0, 0.0))):
        e = g["images"][i]
        src = np.asarray(Image.open(e["file"]).convert("L"))
        H0, W0 = src.shape
        valid = np.full((H0, W0), 255, np.uint8)
        for x0, y0, x1, y1 in parse_masks(["google"], W0, H0):
            valid[max(0, y0):y1, max(0, x0):x1] = 0
        T = image_to_bg(e, (W0, H0), g, sh)
        Wb, Hb = int(round(2 * g["half_w"] / g["res"])), int(round(2 * g["half_h"] / g["res"]))
        ims.append((cv2.warpAffine(src, T, (Wb, Hb), flags=cv2.INTER_AREA).astype(np.float32),
                    cv2.warpAffine(valid, T, (Wb, Hb), flags=cv2.INTER_NEAREST, borderValue=0)))
    both = (ims[0][1] > 0) & (ims[1][1] > 0)
    ys, xs = np.where(both)
    y0, y1, x0, x1 = ys.min(), ys.max(), xs.min(), xs.max()
    win = cv2.createHanningWindow((int(x1 - x0), int(y1 - y0)), cv2.CV_32F)
    (dx, dy), resp = cv2.phaseCorrelate(ims[0][0][y0:y1, x0:x1], ims[1][0][y0:y1, x0:x1], win)
    return dx * g["res"], -dy * g["res"], resp


def cmd_rebuild_bg(a) -> None:
    d = Path(a.grid)
    g, fr = load_grid(d)
    if a.offset:
        i, j = a.offset
        dx, dy, r = layer_offset_m(g, d, i, j, a.offset_shift or (0.0, 0.0))
        print(f"画像 {i} に対する {j} のずれ: 東へ {dx:+.2f}m・北へ {dy:+.2f}m（一致度 {r:.2f}）")
        return
    layers = [parse_layer(s) for s in a.layer or []]
    bg, log = compose_background(g, fr, d, layers)
    if (d / g["background"]).exists() and not a.no_backup:
        old = d / (Path(g["background"]).stem + "_作り直し前.png")
        (d / g["background"]).replace(old)
        print(f"前の背景 → {old.name}")
    bg.save(d / g["background"])
    g["background_layers"] = layers
    (d / "grid.json").write_text(json.dumps(g, ensure_ascii=False, indent=1), encoding="utf-8")
    print("背景を作り直した（地理院の写真の上に）:\n  " + "\n  ".join(log or ["（画像なし）"]))


# ---------------------------------------------------------------- fetch-google
def parse_google_maps_url(url: str, fallback_lat: float, fallback_lon: float,
                          fallback_zoom: float, viewport_h: int) -> tuple[float, float, float]:
    """Google マップの最終 URL（@lat,lon,20z または @lat,lon,271m）から (lat, lon, mpp) を返す。"""
    m_z = re.search(r"@([-\d.]+),([-\d.]+),([\d.]+)z", url)
    if m_z:
        lat, lon, z = float(m_z.group(1)), float(m_z.group(2)), float(m_z.group(3))
        return lat, lon, 156543.03392 * math.cos(math.radians(lat)) / (2 ** z)
    m_m = re.search(r"@([-\d.]+),([-\d.]+),([\d.]+)m", url)
    if m_m:
        lat, lon, h_m = float(m_m.group(1)), float(m_m.group(2)), float(m_m.group(3))
        return lat, lon, h_m / float(viewport_h)
    return fallback_lat, fallback_lon, 156543.03392 * math.cos(math.radians(fallback_lat)) / (2 ** fallback_zoom)


def align_image_to_fgd(img_rgb: np.ndarray, x_left: float, x_right: float,
                       y_bottom: float, y_top: float,
                       polylines: list[list[tuple[float, float]]],
                       max_shift_m: float = 5.0, grid_res: float = 0.25) -> tuple[float, float, float]:
    """衛星写真の勾配エッジと基盤地図情報（道路縁・歩道）の折れ線の重なりが最大になる
    平行移動 (dx_m, dy_m, score) を返す。東が +dx、北が +dy。"""
    import cv2
    if not polylines or max_shift_m <= 0:
        return 0.0, 0.0, 0.0
    H, W = img_rgb.shape[:2]
    # 評価範囲は画像範囲と折れ線範囲の重なり（最大 ±120m × ±90m）
    all_x = [p[0] for pl in polylines for p in pl]
    all_y = [p[1] for pl in polylines for p in pl]
    rx0 = max(x_left + max_shift_m, min(all_x), -120.0)
    rx1 = min(x_right - max_shift_m, max(all_x), 120.0)
    ry0 = max(y_bottom + max_shift_m, min(all_y), -90.0)
    ry1 = min(y_top - max_shift_m, max(all_y), 90.0)
    if rx1 - rx0 < 20.0 or ry1 - ry0 < 20.0:
        return 0.0, 0.0, 0.0
    GW = int(round((rx1 - rx0) / grid_res))
    GH = int(round((ry1 - ry0) / grid_res))
    xs = np.linspace(rx0, rx1, GW)
    ys = np.linspace(ry1, ry0, GH)
    cols = np.clip(((xs - x_left) / (x_right - x_left) * (W - 1)).astype(int), 0, W - 1)
    rows = np.clip(((y_top - ys) / (y_top - y_bottom) * (H - 1)).astype(int), 0, H - 1)
    sub_rgb = img_rgb[np.ix_(rows, cols)]
    gray = cv2.cvtColor(sub_rgb, cv2.COLOR_RGB2GRAY)
    edge_mag = np.hypot(cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3),
                        cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3))
    edge_mag = cv2.GaussianBlur(edge_mag, (5, 5), 1.0)

    vec_mask = np.zeros((GH, GW), dtype=np.float32)
    for pl in polylines:
        if len(pl) < 2:
            continue
        ip = np.array([[int(round((x - rx0) / grid_res)), int(round((ry1 - y) / grid_res))]
                       for x, y in pl], dtype=np.int32)
        cv2.polylines(vec_mask, [ip], False, 1.0, thickness=2)

    max_sh = int(round(max_shift_m / grid_res))
    best_score, best_dx, best_dy = -1.0, 0.0, 0.0
    for sy in range(-max_sh, max_sh + 1):
        y0_m, y1_m = max(0, sy), min(GH, GH + sy)
        y0_e, y1_e = y0_m - sy, y1_m - sy
        for sx in range(-max_sh, max_sh + 1):
            x0_m, x1_m = max(0, sx), min(GW, GW + sx)
            sc = float(np.sum(vec_mask[y0_m:y1_m, x0_m:x1_m] * edge_mag[y0_e:y1_e, x0_m - sx:x1_m - sx]))
            if sc > best_score:
                best_score, best_dx, best_dy = sc, sx * grid_res, -sy * grid_res
    return round(best_dx, 3), round(best_dy, 3), best_score


def resample_to_grid(img_rgb: np.ndarray, x_left: float, x_right: float,
                     y_bottom: float, y_top: float, dx_m: float, dy_m: float,
                     hw: float, hh: float, res: float) -> Image.Image:
    """シフト補正済みの衛星画像を方眼範囲 [-hw..hw, -hh..hh]・解像度 res (m/px) にリサンプリングする。"""
    import cv2
    H, W = img_rgb.shape[:2]
    out_w = int(round(2 * hw / res))
    out_h = int(round(2 * hh / res))
    xs = np.linspace(-hw, hw, out_w, dtype=np.float32)
    ys = np.linspace(hh, -hh, out_h, dtype=np.float32)
    map_x = ((xs - (x_left + dx_m)) / (x_right - x_left) * (W - 1))
    map_y = (((y_top + dy_m) - ys) / (y_top - y_bottom) * (H - 1))
    mx, my = np.meshgrid(map_x, map_y)
    warped = cv2.remap(img_rgb, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=(220, 220, 220))
    return Image.fromarray(warped)


def cmd_fetch_google(a) -> None:
    """ヘッドレス Chrome で Google マップの仮想 4K 1発スクショを撮り、基盤地図情報（道路縁・歩道）で
    エッジ自動補正して方眼の background.png を高解像度に置き換える（API キー不要・課金ゼロ）。"""
    import ezdxf
    from playwright.sync_api import sync_playwright

    d = Path(a.grid)
    g, fr = load_grid(d)
    lat0, lon0 = g["lat0"], g["lon0"]
    hw, hh = g["half_w"], g["half_h"]
    W_VP, H_VP = a.width, a.height
    url = f"https://www.google.com/maps/@{lat0:.6f},{lon0:.6f},{a.zoom}z/data=!3m1!1e3?hl=ja"
    raw_path = d / "google_4k_raw.png"

    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel=a.channel, headless=True)
        ctx = browser.new_context(viewport={"width": W_VP, "height": H_VP}, device_scale_factor=1, locale="ja-JP")
        page = ctx.new_page()
        page.goto(url, wait_until="domcontentloaded", timeout=60000)
        page.wait_for_timeout(int(a.wait * 1000))
        final_url = page.url
        canvas_box = page.evaluate("""() => {
            const c = document.querySelector('canvas');
            if (!c) return null;
            const r = c.getBoundingClientRect();
            return {x: r.x, y: r.y, w: r.width, h: r.height};
        }""")
        buf = page.screenshot(full_page=False)
        browser.close()

    if a.save_raw:
        raw_path.write_bytes(buf)
    img_rgb = np.asarray(Image.open(io.BytesIO(buf)).convert("RGB"))
    lat_c, lon_c, mpp = parse_google_maps_url(final_url, lat0, lon0, a.zoom, H_VP)

    cx_m, cy_m = fr.ll2m(lat_c, lon_c)
    cx_px = (canvas_box["x"] + canvas_box["w"] / 2.0) if canvas_box else W_VP / 2.0
    cy_px = (canvas_box["y"] + canvas_box["h"] / 2.0) if canvas_box else H_VP / 2.0
    x_left = cx_m - cx_px * mpp
    x_right = cx_m + (W_VP - cx_px) * mpp
    y_top = cy_m + cy_px * mpp
    y_bottom = cy_m - (H_VP - cy_px) * mpp

    polylines = []
    dxf_path = d / "grid.dxf"
    if dxf_path.exists() and a.max_shift > 0:
        doc = ezdxf.readfile(dxf_path)
        for e in doc.modelspace().query("LWPOLYLINE"):
            if e.dxf.layer in ("道路の端", "歩道の線"):
                pts = [(x, y) for x, y, *_ in e.get_points()]
                if len(pts) >= 2:
                    polylines.append(pts)

    dx_m, dy_m, score = align_image_to_fgd(img_rgb, x_left, x_right, y_bottom, y_top,
                                           polylines, max_shift_m=a.max_shift)
    out_res = a.res if a.res else round(mpp, 4)
    bg = resample_to_grid(img_rgb, x_left, x_right, y_bottom, y_top, dx_m, dy_m, hw, hh, out_res)

    bg_path = d / g["background"]
    if bg_path.exists() and not a.no_backup:
        old = d / (bg_path.stem + "_4k置換前.png")
        bg_path.replace(old)
        print(f"前の背景 → {old.name}")
    bg.save(bg_path)

    credit = f"©{datetime.date.today().year} Google"
    sources = [s for s in g.get("sources", []) if not s.startswith("地理院タイル")]
    if credit not in sources:
        sources.append(credit)
    g["res"] = out_res
    g["sources"] = sources
    g["google_4k"] = {
        "zoom": a.zoom, "viewport": [W_VP, H_VP], "mpp": round(mpp, 5),
        "dx_m": dx_m, "dy_m": dy_m, "url": final_url,
    }
    (d / "grid.json").write_text(json.dumps(g, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"→ 4K Google 背景へ置換完了: {bg.size[0]}×{bg.size[1]}px ({out_res*100:.1f}cm/px), "
          f"自動補正 dx={dx_m:+.2f}m, dy={dy_m:+.2f}m")


# ---------------------------------------------------------------- import-px
def cmd_import_px(a) -> None:
    _, fr = load_grid(Path(a.grid))
    src = json.loads(Path(a.src).read_text(encoding="utf-8"))
    ox, oy = a.origin
    def m(p):
        x, y = fr.w2m(ox + p[0], oy + p[1]); return [round(x, 3), round(y, 3)]
    plan = {"islands": [{"name": i["name"], "pts": [m(p) for p in i["px"]]} for i in src.get("islands", [])],
            "guards": [dict(name=gd["name"], k=gd.get("k", "B"), **dict(zip("xy", m(gd["px"])))) for gd in src.get("guards", [])],
            "note": f"写真 px（左上 = z18 世界 px {ox},{oy}）から変換"}
    Path(a.out).write_text(json.dumps(plan, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"→ {a.out}: 島 {len(plan['islands'])}、誘導員 {len(plan['guards'])}")


# ---------------------------------------------------------------- AICAD
def cp(cmd: str, port: int = 9876, timeout: float = 30) -> str:
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
        s.sendall((cmd + "\n").encode("utf-8"))
        s.shutdown(socket.SHUT_WR)
        buf = b""
        while chunk := s.recv(65536):
            buf += chunk
    return buf.decode("utf-8", "replace").strip()


ISLAND_LAYER, GUARD_LAYER, LINE_LAYER, AGENT = "島", "誘導員", "基準線", "kiseizu-grid"


SIGN_LAYER = "看板"


def cmd_push(a) -> None:
    d = Path(a.grid).resolve()
    g, _ = load_grid(d)
    plan = json.loads(Path(a.plan).read_text(encoding="utf-8"))
    bp = g["background_placement"]
    cmds = [f"open {(d / 'grid.dxf').as_posix()}",
            f"background set {bp['x']} {bp['y']} {bp['w']} {bp['h']} {a.opacity} | {(d / g['background']).as_posix()}",
            f"clear {ISLAND_LAYER}", f"clear {GUARD_LAYER}"]
    for i in plan.get("islands", []):
        pts = " ".join(f"{x:.3f},{y:.3f}" for x, y in i["pts"])
        cmds.append(f'part {ISLAND_LAYER} island agent={AGENT} color={ISLAND_ACI[0]} w={ISLAND_ACI[1]} pts="{pts}"')
    for gd in plan.get("guards", []):
        rr = f" r={gd['r']:.3f}" if "r" in gd else ""
        cmds.append(f"part {GUARD_LAYER} guard agent={AGENT} x={gd['x']:.3f} y={gd['y']:.3f} k={gd.get('k', 'B')}{rr}")
    cmds.append(f"clear {LINE_LAYER}")
    for ln in plan.get("lines", []):
        aci, w = LINE_ACI[line_style(ln["name"])[2]]
        for (x1, y1), (x2, y2) in zip(ln["pts"], ln["pts"][1:]):
            cmds.append(f"part {LINE_LAYER} line agent={AGENT} color={aci} w={w} x1={x1:.3f} y1={y1:.3f} x2={x2:.3f} y2={y2:.3f}")
    for q in plan.get("points", []):
        aci = next((c for key, c in POINT_ACI.items() if key in q["name"]), 7)
        cmds.append(f"part {LINE_LAYER} circle agent={AGENT} color={aci} w=6 r=0.6 x={q['pt'][0]:.3f} y={q['pt'][1]:.3f}")
    if "center" in plan:
        cx, cy = plan["center"]
        for dx, dy in ((1, 0), (0, 1)):
            cmds.append(f"part {LINE_LAYER} line agent={AGENT} color=7 w=6 x1={cx - dx:.3f} y1={cy - dy:.3f} x2={cx + dx:.3f} y2={cy + dy:.3f}")
    # 看板も送る（2026-12-07 大六橋の Codex 記録「push が看板を送らない」）。丸と番号
    nums = sign_numbers(plan.get("signs", []))
    cmds.append(f"clear {SIGN_LAYER}")
    for sg in plan.get("signs", []):
        cmds.append(f"part {SIGN_LAYER} circle agent={AGENT} color=7 w=6 r=1.2 x={sg['x']:.3f} y={sg['y']:.3f}")
        cmds.append(f"part {SIGN_LAYER} text agent={AGENT} color=7 h=1.6 x={sg['x'] - 0.6:.3f} y={sg['y'] - 0.8:.3f} t={nums[sg['kind']][1]}")
    cmds.append("fit")
    if a.view:
        cmds.append("view " + a.view)
    if a.capture:
        cmds.append(f"capture {Path(a.capture).resolve().as_posix()}")
    bad = 0
    for c in cmds:
        if c.startswith("view"):
            time.sleep(1.5)                 # fit が画面に効いてから寄せる（先に送ると fit に上書きされる）
        r = cp(c)
        ok = r.startswith("ok") or r.startswith("scale") or c.startswith("clear")
        bad += not ok
        print(("  " if ok else "× ") + c[:90] + ("" if ok else f"\n    → {r}"))
        if c.startswith("open"):
            time.sleep(1.5)                 # 図面の読み込みを待つ
    print("AICAD に送った" + ("" if not bad else f"（失敗 {bad} 件）"))


def cmd_pull(a) -> None:
    import ezdxf
    tmp = Path(a.out).with_suffix(".aicad.dxf").resolve()
    r = cp(f"save {tmp.as_posix()}")
    if not r.startswith("ok"):
        sys.exit(f"AICAD から保存できない: {r}")
    msp = ezdxf.readfile(tmp, encoding="cp932").modelspace()   # AICAD は MS932 で書く
    old = json.loads(Path(a.plan).read_text(encoding="utf-8")) if a.plan else {}
    names_i = [i["name"] for i in old.get("islands", [])]
    names_g = [gd["name"] for gd in old.get("guards", [])]
    islands = [{"name": names_i[n] if n < len(names_i) else f"島{n + 1}",
                "pts": [[round(x, 3), round(y, 3)] for x, y, *_ in e.get_points()]}
               for n, e in enumerate(msp.query(f'LWPOLYLINE[layer=="{ISLAND_LAYER}"]'))]
    letters = [(t.dxf.insert.x, t.dxf.insert.y, t.dxf.text) for t in msp.query(f'TEXT[layer=="{GUARD_LAYER}"]')]
    guards = []
    for n, c in enumerate(msp.query(f'CIRCLE[layer=="{GUARD_LAYER}"]')):
        x, y = c.dxf.center.x, c.dxf.center.y
        k = min(letters, key=lambda t: math.hypot(t[0] - x, t[1] - y))[2] if letters else "B"
        guards.append({"name": names_g[n] if n < len(names_g) else f"誘導員{n + 1}", "x": round(x, 3), "y": round(y, 3), "k": k})
    Path(a.out).write_text(json.dumps({"islands": islands, "guards": guards}, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"→ {a.out}: 島 {len(islands)}、誘導員 {len(guards)}（AICAD の保存: {tmp}）")


# ---------------------------------------------------------------- pptx
# 看板の種類 → 部品の画像（規制位置図の看板トレイと同じ素材）
SIGN_FILES = {"工事予告": "koujiyokoku.png", "法令掲示板": "houreikeijiban.png", "件名板": "kenmeiban.png",
              "停止位置": "teishi.png", "御協力お願い": "御協力お願い致します.png", "徐行": "徐行して下さい.png",
              "50m先工事中": "工事中 50m.png", "100m先工事中": "工事中 100m.png", "片側交互通行": "katakou.png",
              "車線減少": "車線減少.png", "左折工事中": "左折工事中.png", "右折工事中": "右折工事中.png"}
# 規制図DB（沈目舞原 2024・上古閑大和 2025 など）の看板記号。図には番号、凡例に番号・絵・枚数
SIGN_NO = {"工事予告": ("Y", "Y"), "法令掲示板": ("H", "H"), "件名板": ("K", "K"), "停止位置": ("①", "1"),
           "御協力お願い": ("②", "2"), "徐行": ("③", "3"), "50m先工事中": ("④", "4"), "片側交互通行": ("⑤", "5"),
           "100m先工事中": ("⑥", "6"), "左折工事中": ("⑦", "7"), "右折工事中": ("⑧", "8"), "車線減少": ("⑨", "9")}
TRAY_SAFETY = [("koneLED.png", "コーン\n(LED付)"), ("yajibanLeft.png", "LED\n矢印板"), ("バルーンライト.png", "バルーン\nライト"),
               ("回転灯.png", "回転灯"), ("誘導員.png", "誘導員")]
DEVICE_FILES = {"コーン": "koneLED.png", "LED矢印板": "yajibanLeft.png", "回転灯": "回転灯.png", "バルーンライト": "バルーンライト.png",
                "規制車": "kiseisyaLeft.png"}
DEVICE_MM = {"コーン": (3.2, 4.2), "LED矢印板": (8, 7), "回転灯": (4, 6), "バルーンライト": (5, 8), "規制車": (14, 9)}   # 地図に置く大きさ（幅, 高さ mm）
# 電光板を積んだ規制車。暗い現場に置く（2026-12-07 中之瀬橋、ユーザー「電光板つんだ規制車を２台配備した方が良い。暗い場所が多い」）。
# 凡例には、図に置いた時か device_counts で数を指定した時だけ出す
TRAY_KISEISHA = ("kiseisyaLeft.png", "規制車" + chr(10) + "(電光板)")
SAFETY_KIND = {v: k for k, v in DEVICE_FILES.items()}
TRAY_SIGNS = [("工事予告", "工事予告"), ("法令掲示板", "法令\n掲示板"), ("件名板", "件名板"), ("停止位置", "停止位置"),
              ("御協力お願い", "御協力\nお願い"), ("徐行", "徐行"), ("50m先工事中", "50m先\n工事中"),
              ("片側交互通行", "片側\n交互通行"), ("100m先工事中", "100m先\n工事中"), ("左折工事中", "左折\n工事中"),
              ("右折工事中", "右折\n工事中"), ("車線減少", "車線減少")]


CIRCLED = "①②③④⑤⑥⑦⑧⑨⑩⑪⑫⑬⑭⑮⑯⑰⑱⑲⑳"


def sign_numbers(signs: list) -> dict:
    """看板の種類 → (凡例の記号, 円の中の字)。Y・H・K は英字のまま。番号の看板は図に置いた順（誘導員から外へ）に ①② と振り直す。
    一枚も無ければ規制図DBの番号（SIGN_NO）"""
    # 誘導員から近い順（その種類の from_guard の一番大きい所で比べる。横の道の片側交互通行は誘導員のすぐ脇に
    # 1枚だけ置くので、一番小さい所で比べると本線の並び（①停止位置②御協力③片側④50m先）が崩れる）。from_guard が無ければ置いた順。停止位置を外した側の
    # セットが先に並んでも、停止位置は①になる（2026-12-07 大六橋の Codex 記録「停止位置が④になった」）
    order, near = [], {}
    for i, sg in enumerate(signs):
        k = sg["kind"]
        if SIGN_NO[k][1].isalpha():
            continue
        if k not in order:
            order.append(k)
        if "from_guard" in sg:
            near[k] = max(near.get(k, -math.inf), sg["from_guard"])
    first = {k: i for i, k in enumerate(order)}
    order.sort(key=lambda k: (near.get(k, math.inf), first[k]))
    if not order:
        return dict(SIGN_NO)
    out = {k: v for k, v in SIGN_NO.items() if v[1].isalpha()}
    for i, k in enumerate(order):
        out[k] = (CIRCLED[i], str(i + 1))
    return out


def free_spot(x: float, y: float, d: float, prefer, occupied: list, step: float = 0.5,
              max_shift: float = 15.0) -> tuple[float, float]:
    """丸（直径 d mm、中心 x, y）を、occupied の箱（x0, y0, x1, y1 mm）に重ならない一番近い所へ。
    prefer（向き）があればまずその向きへ、だめなら周り 16 方向を近い順に。どこも空かなければ元の所。
    2026-12-07 間島橋：東の誘導員が Y の丸の下に隠れた。"""
    r = d / 2 + 0.3

    def hits(cx, cy):
        return any(cx + r > a and cx - r < c and cy + r > b and cy - r < e for a, b, c, e in occupied)
    if not hits(x, y):
        return x, y
    dirs = []
    L = math.hypot(*prefer) if prefer else 0.0
    ring = [(math.cos(math.radians(a)), math.sin(math.radians(a))) for a in range(0, 360, 22)]
    if L > 1e-9:
        u = (prefer[0] / L, prefer[1] / L)
        # 向きがある時は路線から離れる側（半分の向き）だけ。路線の上へは寄せない
        dirs = [u] + sorted((v for v in ring if v[0] * u[0] + v[1] * u[1] >= -1e-9),
                            key=lambda v: -(v[0] * u[0] + v[1] * u[1]))
    else:
        dirs = ring
    k = step
    while k <= max_shift:
        for ux, uy in dirs:
            if not hits(x + ux * k, y + uy * k):
                return x + ux * k, y + uy * k
        k += step
    return x, y


def _fit(path: Path, w_mm: float, h_mm: float):
    """画像を w×h mm の枠に縦横比を保って収める大きさ（mm）"""
    im = Image.open(path); r = im.width / im.height
    return (w_mm, w_mm / r) if w_mm / r <= h_mm else (h_mm * r, h_mm)



def format_sources(sources: list[str], year: int | None = None) -> str:
    """背景の出典表記を整形する。Google マップ由来の表記は ©YYYY Google に統一する。"""
    y = year or datetime.date.today().year
    out = []
    for s in sources:
        item = f"©{y} Google" if s.strip() in ("Google マップ", "Googleマップ", "Google") else s
        if item not in out:
            out.append(item)
    return "背景：" + "、".join(out)


def set_slide_background(sl, prs, crop, L: float, T: float, mw: float, mh: float) -> None:
    """航空写真をスライドの背景（p:bg の画像塗り）として敷く。図形として置くと Google スライドで
    島や看板の上をクリックしても写真が選ばれ、島の頂点が編集できない（2026-12-08、ユーザー「Googleスライドに
    したときに編集できないのってなんなんだこれ」）。背景はクリックで選ばれない。
    背景はスライド全体に引き伸ばされるので、白い紙（スライドと同じ縦横比）の L,T 位置に写真を貼った1枚を作る。"""
    from lxml import etree
    from pptx.oxml.ns import qn
    SW, SH = prs.slide_width / 36000, prs.slide_height / 36000          # mm
    ppm = crop.size[0] / mw                                              # 写真の px / mm を保つ
    page = Image.new("RGB", (round(SW * ppm), round(SH * ppm)), "white")
    page.paste(crop.convert("RGB").resize((round(mw * ppm), round(mh * ppm))), (round(L * ppm), round(T * ppm)))
    buf = io.BytesIO(); page.save(buf, "JPEG", quality=90); buf.seek(0)
    _, rid = sl.part.get_or_add_image_part(buf)
    csld = sl._element.find(qn("p:cSld"))
    for old in csld.findall(qn("p:bg")):
        csld.remove(old)
    bg = etree.SubElement(csld, qn("p:bg")); csld.remove(bg); csld.insert(0, bg)
    bgpr = etree.SubElement(bg, qn("p:bgPr"))
    bf = etree.SubElement(bgpr, qn("a:blipFill"), {"dpi": "0", "rotWithShape": "1"})
    etree.SubElement(bf, qn("a:blip"), {qn("r:embed"): rid})
    etree.SubElement(etree.SubElement(bf, qn("a:stretch")), qn("a:fillRect"))
    etree.SubElement(bgpr, qn("a:effectLst"))


def draw_polygon(sl, q, name: str, kind: str, editable: bool = False):
    """島（kind="島"、黄の塗り＋赤枠）か施工範囲（kind="範囲"、青）を多角形で描く。q はスライド上の EMU の点列。
    editable のときは Google スライドで「頂点を編集」して角を動かせる形にする：
    パスの終わりに閉じる命令（a:close）があると、Google スライドは頂点を表示しても動かせない
    （2026-12-08 に close あり／なし・正規化座標・塗りなし・始点重複＋close を並べて試し、close の有無だけで決まると確かめた。
    ユーザー「取り込んだ多角形の頂点を動かせないの時点でおかしいと思わないのか？」）。
    close を使わず始点へ線で戻すので、始点の角だけ点が2つ重なる（片方だけ動かすと角が割れて見える）。
    辺の中点をつなぎ目にする案は、隣の角を動かすと辺がつなぎ目で折れるので採らなかった。
    pull-slides は、始点の2つが離れていたら動いた方を採る"""
    from pptx.dml.color import RGBColor
    from pptx.oxml.ns import qn
    from pptx.util import Pt
    path = list(q) + [q[0]] if editable else list(q)
    fb = sl.shapes.build_freeform(*path[0], scale=1.0)
    fb.add_line_segments(path[1:], close=not editable)
    shp = fb.convert_to_shape(); shp.name = f"{kind}_{name}"
    fill, line, alpha, width = (((0xFF, 0xC0, 0x00), (0xE0, 0x00, 0x00), "45000", 2) if kind == "島" else
                                ((0x00, 0x78, 0xFF), (0x00, 0x3C, 0xFF), "60000", 1))
    shp.fill.solid(); shp.fill.fore_color.rgb = RGBColor(*fill)
    clr = shp.fill._xPr.find(qn("a:solidFill"))[0]; clr.append(clr.makeelement(qn("a:alpha"), {"val": alpha}))
    shp.line.color.rgb = RGBColor(*line); shp.line.width = Pt(width)
    return shp

def polygon_points(sh) -> list:
    """図形の多角形（custGeom の moveTo/lnTo）の点を、スライド上の mm で返す。Google スライドが書き出した pptx も読む。
    終点が始点と重なれば1つにする（重なっていなければそのまま返す。どちらを採るかは pull-slides が決める）"""
    from pptx.oxml.ns import qn
    g = sh._element.spPr.find(qn("a:custGeom"))
    xfrm = sh._element.spPr.find(qn("a:xfrm"))
    if g is None or xfrm is None:
        return []
    off, ext = xfrm.find(qn("a:off")), xfrm.find(qn("a:ext"))
    ox, oy, cx, cy = int(off.get("x")), int(off.get("y")), int(ext.get("cx")), int(ext.get("cy"))
    pts = []
    for path in g.find(qn("a:pathLst")):
        w = int(path.get("w") or cx) or 1; h = int(path.get("h") or cy) or 1
        for el in path:
            if el.tag in (qn("a:moveTo"), qn("a:lnTo")):
                pt = el.find(qn("a:pt"))
                pts.append(((ox + int(pt.get("x")) * cx / w) / 36000, (oy + int(pt.get("y")) * cy / h) / 36000))
    if len(pts) > 1 and math.dist(pts[0], pts[-1]) < 0.05:
        pts.pop()
    return pts

def add_map_page(prs, grid_dir: Path, plan: dict, title: str, window=None, margin: float = 20,
                 parts: Path | None = None, sign_mm: float = 14, guard_mm: float = 10,
                 frame=(10.0, 14.0, 400.0, 205.0), tray: bool = False, sign_min: float = 0.0,
                 sign_style: str = "number", marker_mm: float = 5.0, devices: bool = False,
                 labels: list | None = None, link: str | None = None, notes: list | None = None,
                 sign_skip: list | None = None, editable: bool = False, plan_ref: str | None = None) -> dict:
    """1ページ：背景の写真（方眼の m で切り出し）＋島・誘導員・看板。看板は足元（画像の下の真ん中）が点。"""
    from pptx.dml.color import RGBColor
    from pptx.enum.text import PP_ALIGN
    from pptx.oxml.ns import qn
    from pptx.util import Emu, Mm, Pt
    g, _ = load_grid(grid_dir)
    res, hw, hh = g["res"], g["half_w"], g["half_h"]
    pts = ([p for i in plan.get("islands", []) for p in i["pts"]] + [[gd["x"], gd["y"]] for gd in plan.get("guards", [])]
           + [[sg["x"], sg["y"]] for sg in plan.get("signs", [])])
    if window:
        x0, y0, x1, y1 = window
    else:
        xs, ys = [p[0] for p in pts], [p[1] for p in pts]
        x0, x1, y0, y1 = min(xs) - margin, max(xs) + margin, min(ys) - margin, max(ys) + margin
    FL, FT, fw, fh = frame
    if (x1 - x0) / (y1 - y0) > fw / fh:
        c, hgt = (y0 + y1) / 2, (x1 - x0) * fh / fw; y0, y1 = c - hgt / 2, c + hgt / 2
    else:
        c, wid = (x0 + x1) / 2, (y1 - y0) * fw / fh; x0, x1 = c - wid / 2, c + wid / 2
    x0, x1 = max(x0, -hw), min(x1, hw); y0, y1 = max(y0, -hh), min(y1, hh)
    bg = Image.open(grid_dir / g["background"])
    crop = bg.crop((int((x0 + hw) / res), int((hh - y1) / res), int((x1 + hw) / res), int((hh - y0) / res)))
    scale = min(fw / (x1 - x0), fh / (y1 - y0))           # mm / m
    mw, mh = (x1 - x0) * scale, (y1 - y0) * scale
    L, T = FL + (fw - mw) / 2, FT

    def P(x, y):                                           # m → スライド上の EMU
        return Emu(int(Mm(L + (x - x0) * scale))), Emu(int(Mm(T + (y1 - y) * scale)))

    def text(x, y, w, h, t, pt, bold=False, color=None, align=None, name=None):
        # 左右の余白0、高さは行数 × 行送り 1.2 ＋ 上下の余白（PowerPoint の既定 1.27mm×2）まで広げる（はみ出し検査と同じ式）
        h = max(h, len(t.split(chr(10))) * pt * 0.3528 * 1.2 + 2.54 + 0.1)
        tb = sl.shapes.add_textbox(Mm(x), Mm(y), Mm(w), Mm(h)); tf = tb.text_frame; tf.word_wrap = False
        tf.margin_left = tf.margin_right = 0
        for k, line in enumerate(t.split("\n")):
            para = tf.paragraphs[0] if k == 0 else tf.add_paragraph()
            r = para.add_run(); r.text = line; r.font.size = Pt(pt); r.font.bold = bold
            if color: r.font.color.rgb = color
            if align: para.alignment = align
        if name: tb.name = name
        return tb

    sl = prs.slides.add_slide(prs.slide_layouts[6])
    text(10, 0.5, 400, 13, title, 26, True, name="タイトル")
    if link:
        lk = text(330, 2, 78, 10, "Googleマップ ↗", 16, True, RGBColor(0x1A, 0x55, 0xC8), name="リンク_Googleマップ")
        lk.text_frame.paragraphs[0].runs[0].hyperlink.address = link
    set_slide_background(sl, prs, crop, L, T, mw, mh)
    from shapely.geometry import Polygon, box as sbox
    win = sbox(x0, y0, x1, y1)

    def inside(cx, cy, w=0.0, h=0.0, foot=False):   # 地図の枠に収まるか（mm）。foot: 画像の下の真ん中が点
        lx, ty = Emu(cx).mm - w / 2, Emu(cy).mm - (h if foot else h / 2)
        return L <= lx and lx + w <= L + mw and T <= ty and ty + h <= T + mh

    # 施工範囲（依頼資料の寸法の帯など）は島の上に青で重ね、島が覆えているかを図で見せる
    # （2026-12-07 中之瀬橋、ユーザー「施工範囲を覆ってないだろがアホか」）。plan の "areas": [{"name", "pts"}]
    edit_names = []
    for key, kind in (("islands", "島"), ("areas", "範囲")):
        for o in plan.get(key, []):
            full = Polygon(o["pts"]).buffer(0)
            if editable and full.within(win):      # 枠に収まる形だけ直せる形に（切った形を書き戻すと元が壊れる）
                edit_names.append(draw_polygon(sl, [P(x, y) for x, y in o["pts"]], o["name"], kind, editable=True).name)
                continue
            poly = full.intersection(win)          # 枠の外へ出る所は切る
            if poly.is_empty or poly.geom_type != "Polygon":
                continue
            draw_polygon(sl, [P(x, y) for x, y in list(poly.exterior.coords)[:-1]], o["name"], kind)
    if editable and plan_ref:   # 図の m と紙の mm の対応と、直せる形の名前。pull-slides が使う
        sl.notes_slide.notes_text_frame.text = json.dumps({"kiseizu": {"plan": plan_ref, "x0": x0, "y1": y1, "L": L, "T": T,
                                                                       "scale": scale, "edit": edit_names}}, ensure_ascii=False)
    gimg = parts / "誘導員.png" if parts else None
    occupied = []                                          # 丸番号を重ねない箱（mm）：誘導員の絵・置いた丸
    for gd in plan.get("guards", []):
        cx, cy = P(gd["x"], gd["y"])
        # 足元（画像の下の真ん中）を誘導員の点に置く。点は島の中なので、立っている所が規制の中に入る
        if gimg and gimg.exists():
            w, h = _fit(gimg, guard_mm, guard_mm)
            if not inside(cx, cy, w, h, foot=True):
                continue
            pg = sl.shapes.add_picture(str(gimg), cx - Mm(w / 2), cy - Mm(h), Mm(w), Mm(h))
            occupied.append((Emu(cx).mm - w / 2, Emu(cy).mm - h, Emu(cx).mm + w / 2, Emu(cy).mm))
        else:
            if not inside(cx, cy, guard_mm / 2, guard_mm / 2):
                continue
            pg = sl.shapes.add_shape(9, cx - Mm(guard_mm / 4), cy - Mm(guard_mm / 4), Mm(guard_mm / 2), Mm(guard_mm / 2))
        pg.name = f"誘導員_{gd['name']}"
    if devices and parts:
        # 保安施設：足元（画像の下の真ん中）が点。コーンは小さく、矢印板・回転灯は頭に
        for dv in plan.get("devices", []):
            f = parts / DEVICE_FILES[dv["kind"]]
            if not f.exists():
                continue
            cx, cy = P(dv["x"], dv["y"])
            w, h = _fit(f, *DEVICE_MM[dv["kind"]])
            if not inside(cx, cy, w, h, foot=True):
                continue
            pd = sl.shapes.add_picture(str(f), cx - Mm(w / 2), cy - Mm(h), Mm(w), Mm(h))
            pd.name = f"保安_{dv['kind']}"
            if dv.get("flip"):
                pd._element.spPr.find(qn("a:xfrm")).set("flipH", "1")
    for lb in labels or []:
        # 目印のラベル（白地）。点 (x, y) を箱の真ん中に。地図の外の点は枠の内側へ寄せる
        cx, cy = P(lb["x"], lb["y"])
        lines_ = lb["text"].split("\n"); size = lb.get("pt", 16)
        w = max(len(t_) for t_ in lines_) * size * 0.3528 * 1.05 + 3; h = len(lines_) * size * 0.3528 * 1.25 + 2
        bx_ = min(max(Emu(cx).mm - w / 2, L + 1), L + mw - w - 1); by_ = min(max(Emu(cy).mm - h / 2, T + 1), T + mh - h - 1)
        t_ = text(bx_, by_, w, h, lb["text"], size, True, name=f"目印_{lines_[0]}")
        t_.fill.solid(); t_.fill.fore_color.rgb = RGBColor(0xFF, 0xFF, 0xFF)
        tf_ = t_.text_frame; tf_.margin_left = tf_.margin_right = Mm(1.5); tf_.margin_top = tf_.margin_bottom = Mm(0.5)
    for nt in notes or []:
        # 説明の箱（mm で置く）。白地
        t_ = text(nt["x"], nt["y"], nt["w"], nt["h"], nt["text"], nt.get("pt", 13), name=nt.get("name", "説明"))
        t_.fill.solid(); t_.fill.fore_color.rgb = RGBColor(0xFF, 0xFF, 0xFF)
        tf_ = t_.text_frame; tf_.margin_left = tf_.margin_right = Mm(2); tf_.margin_top = tf_.margin_bottom = Mm(1)
    nums = sign_numbers(plan.get("signs", []))
    for sg in plan.get("signs", []):
        if sg.get("from_guard", 0) < sign_min or sg["kind"] in (sign_skip or []):
            continue                                       # 広い図には予告（誘導員から遠い看板）だけ
        cx, cy = P(sg["x"], sg["y"])
        if sign_style == "number":
            # 規制図DBの書き方：路肩に〇囲み番号、絵と枚数は下の凡例。円は路線に重ならないよう外へ寄せる
            d = marker_mm
            ox, oy = sg.get("out", [0.0, 0.0])
            k = d / 2 + 0.3 if sg.get("anchor", "外") == "外" else 0.0
            mx_, my_ = Emu(cx).mm + ox * k, Emu(cy).mm - oy * k      # 図の y は下向き
            mx_, my_ = free_spot(mx_, my_, d, (ox, -oy), occupied)    # 誘導員・ほかの丸に重ねない
            if not (L <= mx_ - d / 2 and mx_ + d / 2 <= L + mw and T <= my_ - d / 2 and my_ + d / 2 <= T + mh):
                continue
            from pptx.enum.shapes import MSO_SHAPE
            occupied.append((mx_ - d / 2, my_ - d / 2, mx_ + d / 2, my_ + d / 2))
            o = sl.shapes.add_shape(MSO_SHAPE.OVAL, Mm(mx_ - d / 2), Mm(my_ - d / 2), Mm(d), Mm(d))
            o.fill.solid(); o.fill.fore_color.rgb = RGBColor(0xFF, 0xFF, 0xFF)
            o.line.color.rgb = RGBColor(0x00, 0x00, 0x00); o.line.width = Pt(1)
            tf = o.text_frame; tf.margin_left = tf.margin_right = tf.margin_top = tf.margin_bottom = 0
            para = tf.paragraphs[0]; para.alignment = PP_ALIGN.CENTER
            r = para.add_run(); r.text = nums[sg["kind"]][1]; r.font.size = Pt(max(12.0, d * 1.9)); r.font.bold = True
            r.font.color.rgb = RGBColor(0, 0, 0)
            from pptx.enum.text import MSO_ANCHOR
            tf.vertical_anchor = MSO_ANCHOR.MIDDLE
            o.name = f"看板番号_{sg['side']}_{sg['kind']}"
            continue
        f = parts / SIGN_FILES[sg["kind"]] if parts else None
        w, h = _fit(f, sign_mm, sign_mm) if f and f.exists() else (3, 3)
        if not inside(cx, cy, w, h, foot=True):
            continue                                       # このページの地図の外
        if f and f.exists():
            ps = sl.shapes.add_picture(str(f), cx - Mm(w / 2), cy - Mm(h), Mm(w), Mm(h))   # 足元 = 点
        else:
            ps = sl.shapes.add_shape(1, cx - Mm(1.5), cy - Mm(3), Mm(3), Mm(3))
        ps.name = f"看板_{sg['side']}_{sg['kind']}"
    # 縮尺と方位
    bar = 10 if (x1 - x0) < 150 else 50
    bx, by = L + mw - bar * scale - 8, T + mh - 8
    ln = sl.shapes.add_connector(1, Mm(bx), Mm(by), Mm(bx + bar * scale), Mm(by)); ln.line.width = Pt(4)
    ln.line.color.rgb = RGBColor(0xFF, 0xFF, 0xFF); ln.name = "縮尺_線"
    text(bx, by - 10, bar * scale, 9, f"{bar}m", 16, True, RGBColor(0xFF, 0xFF, 0xFF), name="縮尺_文字")
    text(L + mw - 22, T + 2, 20, 10, "N↑", 24, True, RGBColor(0xFF, 0xFF, 0xFF), name="方位_N")
    text(L + 1, T + mh - 6, mw - 2, 5, format_sources(g["sources"]), 9, color=RGBColor(0xFF, 0xFF, 0xFF), name="背景_出典")
    if tray and parts:
        from pptx.enum.shapes import MSO_SHAPE
        def box(x, y, w, h, name):
            b = sl.shapes.add_shape(MSO_SHAPE.RECTANGLE, Mm(x), Mm(y), Mm(w), Mm(h)); b.name = name
            b.fill.solid(); b.fill.fore_color.rgb = RGBColor(0xFF, 0xFF, 0xFF); b.line.color.rgb = RGBColor(0x33, 0x33, 0x33)
        box(10, 228, 116, 62, "枠_保安施設"); text(12, 228, 110, 9, "保安施設・誘導員", 18, True, name="見出し_保安施設")
        tray_items = list(TRAY_SAFETY)
        if (any(dv["kind"] == "規制車" for dv in plan.get("devices", []))
                or plan.get("device_counts", {}).get("規制車")):
            tray_items.insert(4, TRAY_KISEISHA)
        step = 22 if len(tray_items) <= 5 else 18.5          # 6つなら枠（幅116mm）に収まるよう詰める
        for k, (f, lb) in enumerate(tray_items):
            cx = 21 + k * step
            if (parts / f).exists():
                w, h = _fit(parts / f, 16, 22); sl.shapes.add_picture(str(parts / f), Mm(cx - w / 2), Mm(250 - h / 2), Mm(w), Mm(h)).name = f"部品_{lb.replace(chr(10), '')}"
            text(cx - step / 2, 263, step, 16, lb, 13 if step >= 22 else 11, align=PP_ALIGN.CENTER)
            kind = SAFETY_KIND.get(f)
            n = (sum(1 for dv in plan.get("devices", []) if dv["kind"] == kind) if kind
                 else len(plan.get("guards", [])) if f == "誘導員.png" else 0)
            # 図には描かず数だけ指定された保安施設（site.json の device_counts）。島は枠だけのまま凡例に数を出す
            # （2026-12-07 ユーザー「コーン２０、矢印６、バルーン４、回転灯２、だな、間島橋も同じで」）
            if kind and kind in plan.get("device_counts", {}):
                n = plan["device_counts"][kind]
            unit = {"コーン": "個", "誘導員": "名"}.get(kind or ("誘導員" if f == "誘導員.png" else ""), "台")
            text(cx - step / 2, 281, step, 7, f"{n}{unit}" if n else "－", 12, True, align=PP_ALIGN.CENTER, name=f"保安枚数_{lb.replace(chr(10), '')}")
        box(128, 228, 284, 62, "枠_看板"); text(130, 228, 20, 9, "看板", 18, True, name="見出し_看板")
        counts = {}
        for sg in plan.get("signs", []):
            counts[sg["kind"]] = counts.get(sg["kind"], 0) + 1
        # 凡例は図に置いた看板だけ（DB の番号のまま）。一枚も置いていなければ全種類を見本で
        shown = [(kind, lb) for kind, lb in TRAY_SIGNS if counts.get(kind)] or TRAY_SIGNS
        shown.sort(key=lambda kl: (not nums[kl[0]][1].isalpha(), int(nums[kl[0]][1]) if nums[kl[0]][1].isdigit() else 0))
        for k, (kind, lb) in enumerate(shown):
            cx = 141 + k * 25.4
            text(cx - 12.7, 238.5, 25.4, 7, nums[kind][0], 14, True, align=PP_ALIGN.CENTER, name=f"凡例番号_{kind}")
            f = parts / SIGN_FILES[kind]
            if f.exists():
                w, h = _fit(f, 16, 16); sl.shapes.add_picture(str(f), Mm(cx - w / 2), Mm(255 - h / 2), Mm(w), Mm(h)).name = f"看板_{kind}"
            text(cx - 12.7, 263.5, 25.4, 16, lb, 12, align=PP_ALIGN.CENTER)
            n = counts.get(kind)
            text(cx - 12.7, 281.5, 25.4, 7, f"{n}枚" if n else "－", 12, True, align=PP_ALIGN.CENTER, name=f"凡例枚数_{kind}")
    return {"x0": x0, "y0": y0, "x1": x1, "y1": y1, "scale": scale}



def cmd_bg_to_slide(a) -> None:
    """できている pptx の「背景_航空写真」の画像を、スライドの背景に移す（手で足した図形はそのまま）。
    Google スライドで島の頂点を編集できるようにするため（set_slide_background 参照）"""
    from pptx import Presentation
    prs = Presentation(a.pptx); n = 0
    for sl in prs.slides:
        for sh in list(sl.shapes):
            if sh.shape_type == 13 and sh.name.startswith("背景_航空写真"):
                im = Image.open(io.BytesIO(sh.image.blob))
                set_slide_background(sl, prs, im, sh.left / 36000, sh.top / 36000, sh.width / 36000, sh.height / 36000)
                sh._element.getparent().remove(sh._element); n += 1
    prs.save(a.out or a.pptx); print(f"背景に移した写真 {n} 枚 → {a.out or a.pptx}")


def cmd_pull_slides(a) -> None:
    """Google スライドで直した編集用 pptx（ダウンロードしたもの）の島・範囲の多角形の頂点を読み、配置表（plan）の島・範囲の点に書き戻す。
    同じ島が複数ページにある時は、元から一番動いたページを採る"""
    from pptx import Presentation
    spec_path = Path(a.spec); base = spec_path.parent
    found = {}                                           # (plan, 種別, 名前) → [(動いた量, pts, ページ)]
    for n, sl in enumerate(Presentation(a.pptx).slides, 1):
        try:
            meta = json.loads(sl.notes_slide.notes_text_frame.text)["kiseizu"]
        except Exception:
            continue
        groups = {}
        edit = meta.get("edit", [])
        named = [(sh.name, sh) for sh in sl.shapes if sh.name in edit]     # 直せる形として出したものだけ（切った形は読まない）
        if not named and edit:
            # Google スライドで直して保存し直すと図形の名前が「Google Shape;165;p2」に変わる（2026-12-08 中之瀬橋で実際に起きた）。
            # 多角形（custGeom）は描いた順のまま残るので、数が edit と同じ時だけ順番で対応させる
            from pptx.oxml.ns import qn
            polys = [sh for sh in sl.shapes if sh._element.find(qn("p:spPr")) is not None
                     and sh._element.find(qn("p:spPr")).find(qn("a:custGeom")) is not None]
            if len(polys) == len(edit):
                named = list(zip(edit, polys))
            else:
                print(f"  {n}ページ: 直せる形 {len(edit)} 個に対し多角形が {len(polys)} 個。名前が無いので読まない", file=sys.stderr)
        for name, sh in named:
            kind, nm = name.split("_", 1)
            pts = [[round(meta["x0"] + (cx - meta["L"]) / meta["scale"], 3), round(meta["y1"] - (cy - meta["T"]) / meta["scale"], 3)]
                   for cx, cy in polygon_points(sh)]
            if len(pts) >= 3:
                groups[(kind, nm)] = pts
        plan = json.loads((base / meta["plan"]).read_text(encoding="utf-8"))
        for (kind, nm), pts in groups.items():
            key = "islands" if kind == "島" else "areas"
            orig = next((o["pts"] for o in plan.get(key, []) if o["name"] == nm), None)
            if orig is None:
                continue
            if len(pts) == len(orig) + 1:    # 始点の角の2つの点の片方だけ動かした：動いた方を採る
                ref = min(orig, key=lambda o: math.dist(o, pts[0]) + math.dist(o, pts[-1]))
                pts = pts[:-1] if math.dist(pts[0], ref) >= math.dist(pts[-1], ref) else pts[-1:] + pts[1:-1]
            if len(pts) == len(orig):    # Google が書き出し直すと始点が変わることがあるので、元の並びに一番合う回し方にそろえる
                pts = min((pts[r:] + pts[:r] for r in range(len(pts))),
                          key=lambda c: sum(math.dist(p, q) for p, q in zip(c, orig)))
            moved = max(math.dist(p, q) for p, q in zip(pts, orig)) if len(pts) == len(orig) else float("inf")
            found.setdefault((meta["plan"], key, nm), []).append((moved, pts, n))
    for (pf, key, nm), cands in found.items():
        moved, pts, n = max(cands, key=lambda c: c[0])
        if moved < 0.01:
            continue
        others = [c for c in cands if c[2] != n and c[0] >= 0.01]
        p = base / pf; plan = json.loads(p.read_text(encoding="utf-8"))
        for o in plan[key]:
            if o["name"] == nm:
                o["pts"] = pts
        p.write_text(json.dumps(plan, ensure_ascii=False, indent=1), encoding="utf-8")
        warn = f"（ほかのページ {[c[2] for c in others]} でも動いていたが採らなかった）" if others else ""
        print(f"{pf} {key} {nm}: {n}ページ目の形を採った、最大 {moved:.2f}m 動いた{warn}")

def cmd_sheet(a) -> None:
    """ページの並びを書いた JSON（正本）から、規制図の pptx を作る。パスは JSON のある場所から見た相対"""
    from pptx import Presentation
    from pptx.util import Mm
    spec_path = Path(a.spec); base = spec_path.parent
    spec = json.loads(spec_path.read_text(encoding="utf-8"))
    prs = Presentation(); prs.slide_width, prs.slide_height = Mm(420), Mm(297)
    parts = base / spec["parts"] if spec.get("parts") else None
    # 直せる形にするのは直す時に使う拡大ページだけ（2026-12-08）。拡大ページが無い plan は全ページ
    zoomed = {pg["plan"] for pg in spec["pages"] if "拡大" in pg["title"]}
    for pg in spec["pages"]:
        plan = json.loads((base / pg["plan"]).read_text(encoding="utf-8"))
        edit_here = getattr(a, "editable", False) and ("拡大" in pg["title"] or pg["plan"] not in zoomed)
        r = add_map_page(prs, base / pg["grid"], plan, pg["title"], pg.get("window"), pg.get("margin", 20), parts,
                         pg.get("sign_mm", 14), pg.get("guard_mm", 10), tray=spec.get("tray", True),
                         sign_min=pg.get("sign_min", 0.0), sign_style=pg.get("sign_style", "number"),
                         marker_mm=pg.get("marker_mm", 5.0), devices=pg.get("devices", False),
                         labels=pg.get("labels"), link=pg.get("link", spec.get("link")), notes=pg.get("notes"),
                         sign_skip=pg.get("sign_skip"), editable=edit_here, plan_ref=pg["plan"])
        print(f"  {pg['title']}: x {r['x0']:.0f}〜{r['x1']:.0f}m・y {r['y0']:.0f}〜{r['y1']:.0f}m、1m = {r['scale']:.2f}mm")
    out = base / spec["out"]
    if getattr(a, "editable", False):
        out = out.with_name(out.stem + "_編集用.pptx")
    prs.save(out); print(f"→ {out}")


def cmd_pptx(a) -> None:
    from pptx import Presentation
    from pptx.util import Mm
    prs = Presentation(); prs.slide_width, prs.slide_height = Mm(420), Mm(297)
    plan = json.loads(Path(a.plan).read_text(encoding="utf-8"))
    g, _ = load_grid(Path(a.grid))
    r = add_map_page(prs, Path(a.grid), plan, a.title or f"{g['name']}　島と誘導員", a.window, a.margin,
                     Path(a.parts) if a.parts else None, guard_mm=a.guard_mm, frame=(10.0, 30.0, 400.0, 250.0))
    prs.save(a.out)
    print(f"→ {a.out}（範囲 x {r['x0']:.0f}〜{r['x1']:.0f}m・y {r['y0']:.0f}〜{r['y1']:.0f}m、1m = {r['scale']:.2f}mm）")


# ---------------------------------------------------------------- 寸法で決める島
# 島や誘導員の位置は、点の座標ではなく「交差点のどちら側の、停止線から何 m、中央線から何 m」で決まる。
# 現場の基準（site.json）:
#   center: 交差点の中心 [x, y]（方眼の m）
#   sides:  交差点の北側・東側など、方向ごとに
#     dir    外へ向かう向き（度、東 = 0、反時計回り）
#     road_offset 道路中心線が交差点の中心から流入側へずれている量（m）。道路中心線は右折レーンの真ん中を通り、
#            中央線（向きの境目）は右折レーンの半幅だけ出ていく側へ寄る。（offset を書くと中央線のずれとして読む）
#     stop   中心から停止線までの距離（m、道路の向きに沿って）
#     in     流入側の車線幅（中央線側から順に、m）。流入側 = 交差点へ入ってくる車の側
#     out    流出側の車線幅（中央線側から順に、m）
#     in_names 流入側の車線の名前（"右折" "直進" など、in と同じ並び）。島の lanes に名前で書ける
#   roads:  交差点をまたいで1本につながる道路中心線 {"南北": ["北側", "南側"]}
#   crossings: 交差点の中の中央線 {"南北": ["北側", "南側"]}。各側の「区分線と停止線の交点」
#           （停止位置を中心線から出ていく側へ shift ずらした点）を結ぶ。ねじれた✕の十字になる
#   lines:  基準線 {"名前": [点, 点]}。点は [x, y] か {"side", "s", "t"}（例: 横断歩道の内側の端）
#   links:  交差点をまたいでつながる線 {"名前": [["北側", "中央線"], ["南側", "車線境1"]]}
#           （右折レーンのある交差点では、中央線は互い違いにつながる）
#   lines:  ほかの基準線（ジョイントなど） {"名前": [[x, y], [x, y]]}
# 交差点の各側の中の位置:
#   s（道路の向きに沿った距離）: ["中心", d] か ["停止線", d]。d は外へ向かって +
#   t（横の位置）: 中央線から流入側へ +、流出側へ − の m。または名前 / [名前, d]:
#     "中央線" 0、"道路中心線" 右折レーンの真ん中、"車道端" 流入側の車道の端、"外側の車道端" 流出側の車道の端、
#     "車線境1" 流入側の1本目と2本目の車線の境（"外側の車線境1" は流出側）
# 左側通行なので、外へ向かう向き u に対し、流入側は右手 n = (u_y, −u_x)。


class Polyline:
    """道路中心線の折れ線。始点からの距離（m）で点と向きを引く。両端の外は端の線を延ばす。"""

    def __init__(self, pts):
        self.p = [tuple(map(float, q)) for q in pts]
        if len(self.p) < 2:
            raise ValueError("中心線は2点以上")
        self.acc = [0.0]
        for a, b in zip(self.p, self.p[1:]):
            self.acc.append(self.acc[-1] + math.dist(a, b))
        self.length = self.acc[-1]

    def _seg(self, a: float, ahead: int) -> int:
        # a のある区間。ちょうど折れ点の上なら、ahead（+1 = 終点へ、−1 = 始点へ）の側の区間
        for i in range(len(self.p) - 1):
            lo, hi = self.acc[i], self.acc[i + 1]
            if lo < a < hi or (a == lo and ahead > 0) or (a == hi and ahead < 0):
                return i
        return 0 if a <= 0 else len(self.p) - 2

    def point(self, a: float, ahead: int = 1) -> tuple[float, float]:
        i = self._seg(a, ahead)
        (x0, y0), (x1, y1) = self.p[i], self.p[i + 1]
        f = (a - self.acc[i]) / (self.acc[i + 1] - self.acc[i])
        return (x0 + f * (x1 - x0), y0 + f * (y1 - y0))

    def tangent(self, a: float, ahead: int = 1) -> tuple[float, float]:
        i = self._seg(a, ahead)
        (x0, y0), (x1, y1) = self.p[i], self.p[i + 1]
        L = math.hypot(x1 - x0, y1 - y0)
        return ((x1 - x0) / L, (y1 - y0) / L)

    def project(self, q) -> float:
        """点 q にいちばん近い線上の位置（始点からの距離）。"""
        best = (math.inf, 0.0)
        for i, (a, b) in enumerate(zip(self.p, self.p[1:])):
            dx, dy = b[0] - a[0], b[1] - a[1]
            L2 = dx * dx + dy * dy
            f = max(0.0, min(1.0, ((q[0] - a[0]) * dx + (q[1] - a[1]) * dy) / L2))
            d = math.dist(q, (a[0] + f * dx, a[1] + f * dy))
            best = min(best, (d, self.acc[i] + f * math.sqrt(L2)))
        return best[1]

    def crossing(self, other: "Polyline") -> tuple[float, float]:
        """2本の折れ線の交わる点。"""
        for a, b in zip(self.p, self.p[1:]):
            for c, d in zip(other.p, other.p[1:]):
                den = (b[0] - a[0]) * (d[1] - c[1]) - (b[1] - a[1]) * (d[0] - c[0])
                if abs(den) < 1e-12:
                    continue
                t = ((c[0] - a[0]) * (d[1] - c[1]) - (c[1] - a[1]) * (d[0] - c[0])) / den
                u = ((c[0] - a[0]) * (b[1] - a[1]) - (c[1] - a[1]) * (b[0] - a[0])) / den
                if -1e-9 <= t <= 1 + 1e-9 and -1e-9 <= u <= 1 + 1e-9:
                    return (a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1]))
        raise ValueError("2本の中心線が交わらない")


class Side:
    def __init__(self, name: str, center, spec: dict, road: "Polyline | None" = None):
        self.name, self.spec = name, spec
        self.c = tuple(center)
        self.road = road
        if road is not None:
            # 道路中心線（折れ線）に沿う。toward: "始点" か "終点"（交差点から外へ向かう側）
            self.sign = 1 if spec.get("toward", "終点") == "終点" else -1
            self.c_arc = road.project(self.c)
            self.u = self._u(0.0)
        else:
            r = math.radians(spec["dir"])
            self.u = (math.cos(r), math.sin(r))
        self.n = (self.u[1], -self.u[0])
        self.stop = spec["stop"]
        self.w_in = list(spec.get("in", []))
        self.w_out = list(spec.get("out", []))
        self.edges = None          # set_edges で縁の線を渡すと、車道端は固定幅でなく縁の線までの距離になる
        self.in_names = list(spec.get("in_names", []))   # 流入側の車線の名前（中央線側から。"右折" "直進" など）
        # 道路中心線は右折レーンの真ん中を通る。向きの境目の線（中央線）は、右折レーンの半幅だけ
        # 出ていく側へ寄る（北側なら西、南側なら東）。右折レーンが無ければ両者は同じ線。
        self.half_turn = self.w_in[0] / 2 if self.in_names[:1] == ["右折"] else 0.0
        if road is not None:
            # 中央線は道路中心線から出ていく側へ shift（m）。既定は右折レーンの半幅
            self.half_turn = spec.get("shift", self.half_turn)
            self.road_offset = 0.0
            self.offset = -self.half_turn
            if self.in_names[:1] == ["右折"]:
                # 右折レーンは道路中心線を真ん中に挟む: 中央線が出ていく側へ shift ずれるなら、
                # 右折と直進の境は流入側へ shift ずれる（右折レーンの幅 = 2×shift）
                self.w_in = [2 * self.half_turn] + list(self.w_in[1:])
        elif "road_offset" in spec:
            self.road_offset = spec["road_offset"]
            self.offset = self.road_offset - self.half_turn
        else:
            self.offset = spec.get("offset", 0.0)
            self.road_offset = self.offset + self.half_turn

    def s_of(self, ref) -> float:
        if isinstance(ref, (int, float)):
            return float(ref)
        name, d = (ref, 0.0) if isinstance(ref, str) else (ref[0], ref[1])
        base = {"中心": 0.0, "停止線": self.stop}
        if name not in base:
            raise ValueError(f"交差点{self.name}に s の基準「{name}」は無い（中心 / 停止線）")
        return base[name] + d

    def set_edges(self, lines, min_d: float = 0.8, max_d: float = 8.0) -> None:
        """車道端を、道路中心線から直角に伸ばした線が縁の線（歩道の線・道路の端）に最初に当たる所にする。
        min_d より近い線（中心線の上の線）と max_d より遠い所（脇道の口などで縁が無い）は見ない。
        当たらない所は in / out の固定幅を使う。"""
        self.edges = [(a, b) for ln in lines for a, b in zip(ln, ln[1:])]
        self.edge_min, self.edge_max = min_d, max_d
        self.__dict__.pop("_edge_prof", None)

    EDGE_JUMP = 1.5   # 縁までの距離の中央値からこれ以上外れる所は、脇道の口・駐車場で奥の線に当たったとみなす

    def edge_d(self, S: float, side: int) -> float | None:
        """位置 S で、道路中心線から side（+1 流入側・−1 流出側）の縁の線までの距離。
        1m 刻みで測った距離のうち、中央値から EDGE_JUMP より外れる所（縁が切れて奥の線に当たった）と
        当たらない所は、前後の測れた所から直線でつなぐ。1か所も測れなければ None。"""
        if not self.edges or self.road is None:
            return None
        cache = self.__dict__.setdefault("_edge_prof", {})
        if side not in cache:
            ss = [float(i) for i in range(-5, 121)]
            raw = [(q, self._edge_ray(q, side)) for q in ss]
            got = sorted(d for _, d in raw if d is not None)
            if not got:
                cache[side] = []
            else:
                med = got[len(got) // 2]
                cache[side] = [(q, d) for q, d in raw if d is not None and abs(d - med) <= self.EDGE_JUMP]
        prof = cache[side]
        if not prof:
            return None
        if S <= prof[0][0]:
            return prof[0][1]
        if S >= prof[-1][0]:
            return prof[-1][1]
        for (q0, d0), (q1, d1) in zip(prof, prof[1:]):
            if q0 <= S <= q1:
                return d0 + (d1 - d0) * (S - q0) / (q1 - q0)
        return prof[-1][1]

    def _edge_ray(self, S: float, side: int) -> float | None:
        px, py = self.road.point(self.c_arc + self.sign * S, self.sign)
        ux, uy = self._u(S)
        nx, ny = side * uy, -side * ux
        best = None
        for (ax, ay), (bx, by) in self.edges:
            ex, ey = bx - ax, by - ay
            den = nx * ey - ny * ex
            if abs(den) < 1e-12:
                continue
            t = ((ax - px) * ey - (ay - py) * ex) / den      # 光線の長さ
            u = ((ax - px) * ny - (ay - py) * nx) / den      # 縁の線の上の位置 0〜1
            if -1e-9 <= u <= 1 + 1e-9 and self.edge_min <= t <= self.edge_max and (best is None or t < best):
                best = t
        return best

    def t_of(self, ref, S: float | None = None) -> float:
        if isinstance(ref, (int, float)):
            return float(ref)
        name, d = (ref, 0.0) if isinstance(ref, str) else (ref[0], ref[1])
        e = None
        if name in ("車道端", "外側の車道端") and S is not None:
            e = self.edge_d(S, 1 if name == "車道端" else -1)
        if name == "中央線":
            base = 0.0
        elif name == "道路中心線":
            base = self.half_turn
        elif name == "車道端":
            base = e - self.offset if e is not None else sum(self.w_in)
        elif name == "外側の車道端":
            base = -e - self.offset if e is not None else -sum(self.w_out)
        elif name.startswith("外側の車線境"):
            k = int(name.removeprefix("外側の車線境"))
            if not 1 <= k < len(self.w_out):
                raise ValueError(f"交差点{self.name}の流出側は {len(self.w_out)} 車線: {name} は無い")
            base = -sum(self.w_out[:k])
        elif name.startswith("車線境"):
            k = int(name.removeprefix("車線境"))
            if not 1 <= k < len(self.w_in):
                raise ValueError(f"交差点{self.name}の流入側は {len(self.w_in)} 車線: {name} は無い")
            base = sum(self.w_in[:k])
        else:
            raise ValueError(f"t の基準「{name}」は無い")
        return base + d

    def _u(self, S: float) -> tuple[float, float]:
        tx, ty = self.road.tangent(self.c_arc + self.sign * S, self.sign)
        return (self.sign * tx, self.sign * ty)

    def at(self, s, t) -> tuple[float, float]:
        S = self.s_of(s)
        T = self.t_of(t, S) + self.offset
        if self.road is not None:
            px, py = self.road.point(self.c_arc + self.sign * S, self.sign)
            ux, uy = self._u(S)
            return (px + T * uy, py - T * ux)
        return (self.c[0] + S * self.u[0] + T * self.n[0], self.c[1] + S * self.u[1] + T * self.n[1])

    def lane_no(self, lane) -> int:
        if isinstance(lane, str):
            if lane not in self.in_names:
                raise ValueError(f"交差点{self.name}の流入側に「{lane}」の車線は無い（{'・'.join(self.in_names) or '名前なし'}）")
            return self.in_names.index(lane) + 1
        return lane

    def lane_range(self, lanes) -> tuple[float, float]:
        """流入側の車線（番号 1 = 中央線側、または "直進" などの名前）の並びから、横の範囲 (t0, t1)。"""
        lanes = sorted(self.lane_no(x) for x in lanes)
        if lanes[0] < 1 or lanes[-1] > len(self.w_in):
            raise ValueError(f"交差点{self.name}の流入側は {len(self.w_in)} 車線: {lanes} は無い")
        return sum(self.w_in[:lanes[0] - 1]), sum(self.w_in[:lanes[-1]])


def site_point(site: dict, sides: dict, p: dict, lines: dict | None = None) -> tuple[float, float]:
    """点の決め方 → 方眼の座標。{"side", "s", "t"} か
    {"on": 基準線, "f": 始点からの割合 0〜1 か "m": 始点からの m, "d": 横 m（進む向きの右 +）} か
    {"cross": [基準線A, 基準線B], "d": [A の横 m, B の横 m]}（2本の線を横へずらして延ばした交点）か
    {"xy": [x, y], "what": "電柱"}（航空写真・ストリートビューで読んだ物の位置。予告看板を縛る電柱など）。"""
    if "xy" in p:
        return (float(p["xy"][0]), float(p["xy"][1]))
    if "cross" in p:
        lines = lines if lines is not None else site.get("lines", {})
        ends = []
        for nm, d in zip(p["cross"], p.get("d", [0.0, 0.0])):
            if nm not in lines:
                raise ValueError(f"基準線「{nm}」は無い（{'・'.join(lines)}）")
            (x0, y0), (x1, y1) = lines[nm][0], lines[nm][-1]
            L = math.hypot(x1 - x0, y1 - y0)
            ux, uy = (x1 - x0) / L, (y1 - y0) / L
            ends.append(((x0 + d * uy, y0 - d * ux), (ux, uy)))
        (a, u), (b, v) = ends
        den = u[0] * v[1] - u[1] * v[0]
        if abs(den) < 1e-9:
            raise ValueError(f"「{p['cross'][0]}」と「{p['cross'][1]}」は平行で交わらない")
        t = ((b[0] - a[0]) * v[1] - (b[1] - a[1]) * v[0]) / den
        return (a[0] + t * u[0], a[1] + t * u[1])
    if "on" in p:
        lines = lines if lines is not None else site.get("lines", {})
        if p["on"] not in lines:
            raise ValueError(f"基準線「{p['on']}」は無い（{'・'.join(lines)}）")
        (x0, y0), (x1, y1) = lines[p["on"]]
        L = math.hypot(x1 - x0, y1 - y0)
        f, d = (p["m"] / L if "m" in p else p.get("f", 0.0)), p.get("d", 0.0)
        ux, uy = (x1 - x0) / L, (y1 - y0) / L
        return (x0 + f * (x1 - x0) + d * uy, y0 + f * (y1 - y0) - d * ux)
    return sides[p["side"]].at(p["s"], p["t"])


def guard_at_end(pts, end: int, r_max: float = 1.2, margin: float = 0.1) -> tuple[tuple[float, float], float]:
    """島 pts の頂点 end から島の中へ進み、縁まで r_max+margin 取れる最初の点と、その半径を返す。
    取れなければ、縁からいちばん離れられる点と、そこで収まる半径（縁との間に margin）。
    進む向きは、頂点 end から「島の中でいちばん縁から離れた点」へ。"""
    from shapely.geometry import Point, Polygon
    poly = Polygon(pts)
    if not poly.is_valid or poly.area <= 0:
        raise ValueError("島の形が正しくない（辺が交差している・面積が無い）")
    tip = pts[end % len(pts)]
    # 島の中でいちばん縁から離れた点（極点）をざっと探す
    minx, miny, maxx, maxy = poly.bounds
    step = max(maxx - minx, maxy - miny) / 80
    best, best_d = None, -1.0
    y = miny
    while y <= maxy:
        x = minx
        while x <= maxx:
            p = Point(x, y)
            if poly.contains(p):
                d = poly.exterior.distance(p)
                if d > best_d:
                    best, best_d = (x, y), d
            x += step
        y += step
    want = r_max + margin
    # 進む向き: 端の角を二等分する向き（島の中へ）。細長い島でも端から離れない。
    # 二等分線が島の外へ出たら、島の中でいちばん縁から離れた点へ向かう
    k = end % len(pts)
    prev, nxt = pts[k - 1], pts[(k + 1) % len(pts)]
    u1 = (prev[0] - tip[0], prev[1] - tip[1]); u2 = (nxt[0] - tip[0], nxt[1] - tip[1])
    n1, n2 = math.hypot(*u1), math.hypot(*u2)
    bis = (u1[0] / n1 + u2[0] / n2, u1[1] / n1 + u2[1] / n2)
    targets = []
    if math.hypot(*bis) > 1e-9:
        bl = math.hypot(*bis); reach = max(maxx - minx, maxy - miny)
        targets.append((tip[0] + bis[0] / bl * reach, tip[1] + bis[1] / bl * reach))
    targets.append(best)
    for tgt in targets:
        L = math.dist(tip, tgt)
        n = max(2, int(L / 0.05))
        for i in range(1, n + 1):
            q = (tip[0] + (tgt[0] - tip[0]) * i / n, tip[1] + (tgt[1] - tip[1]) * i / n)
            if not poly.contains(Point(q)):
                if i > 1:
                    break       # 島の外へ出た
                continue
            if poly.exterior.distance(Point(q)) >= want:
                return q, r_max
    return best, max(0.05, best_d - margin)


def chain_lines(lines: list, tol: float = 0.05) -> list:
    """端と端が tol m 以内で接する折れ線をつないで、長い折れ線の並びにする（地図の線は角ごとに切れている）。"""
    work = [list(map(tuple, l)) for l in lines if len(l) >= 2]
    out = []
    while work:
        cur = work.pop()
        grown = True
        while grown:
            grown = False
            for i, l in enumerate(work):
                if math.dist(cur[-1], l[0]) <= tol: cur += l[1:]
                elif math.dist(cur[-1], l[-1]) <= tol: cur += l[::-1][1:]
                elif math.dist(cur[0], l[-1]) <= tol: cur = l[:-1] + cur
                elif math.dist(cur[0], l[0]) <= tol: cur = l[::-1][:-1] + cur
                else: continue
                work.pop(i); grown = True; break
        out.append([q for k, q in enumerate(cur) if k == 0 or math.dist(q, cur[k - 1]) > 1e-9])
    return out


def drop_close(pts: list, tol: float = 0.3) -> list:
    """隣り合ってほぼ同じ所にある点を1つにする（なぞった線の端と、決めた点が重なる時）。最初と最後も見る。"""
    out = []
    for q in pts:
        if not out or math.dist(q, out[-1]) > tol:
            out.append(q)
    while len(out) > 3 and math.dist(out[0], out[-1]) <= tol:
        out.pop()
    return out


def follow_line(lines: list, a, b, d: float) -> list:
    """lines（折れ線の並び）のうち点 a・b の両方にいちばん近い1本を、a に近い所から b に近い所までなぞり、
    a のある側へ d m ずらした点の並び。歩車道境界（縁石）に沿って島を囲う時に使う。"""
    best = None
    for pl in chain_lines(lines):
        if len(pl) < 2:
            continue
        P = Polyline(pl)
        pa, pb = P.project(a), P.project(b)
        cost = math.dist(a, P.point(pa)) + math.dist(b, P.point(pb))
        if best is None or cost < best[0]:
            best = (cost, P, pa, pb)
    if best is None:
        raise ValueError("なぞる線が無い")
    _, P, pa, pb = best
    step = 1 if pb >= pa else -1
    ss = [pa] + [x for x in (P.acc if step > 0 else P.acc[::-1]) if (pa < x < pb if step > 0 else pb < x < pa)] + [pb]
    # a のある側（左右）を決める
    tx, ty = P.tangent(pa, step); px, py = P.point(pa, step)
    side = 1 if (tx * (a[1] - py) - ty * (a[0] - px)) > 0 else -1     # +1 = 進む向きの左
    out = []
    for x in ss:
        (qx, qy), (ux, uy) = P.point(x, step), P.tangent(x, step)
        if step < 0:
            ux, uy = -ux, -uy
        out.append((qx - side * d * uy, qy + side * d * ux))
    return out


def _meet(A, a_from: float, B, b_to: float, s_lo: float = -60.0, s_hi: float = 200.0, step: float = 0.5):
    """2本の線 A(s)・B(s) の交わる点 → (点, A の s, B の s)。いくつか交われば a_from・b_to に近い方"""
    def samples(C):
        n = int((s_hi - s_lo) / step)
        return [(s_lo + i * step, C(s_lo + i * step)) for i in range(n + 1)]
    SA, SB = samples(A), samples(B)
    meet = None
    for (sa0, p0), (sa1, p1) in zip(SA, SA[1:]):
        for (sb0, q0), (sb1, q1) in zip(SB, SB[1:]):
            ux, uy, vx, vy = p1[0] - p0[0], p1[1] - p0[1], q1[0] - q0[0], q1[1] - q0[1]
            den = ux * vy - uy * vx
            if abs(den) < 1e-12:
                continue
            t = ((q0[0] - p0[0]) * vy - (q0[1] - p0[1]) * vx) / den
            u = ((q0[0] - p0[0]) * uy - (q0[1] - p0[1]) * ux) / den
            if 0 <= t <= 1 and 0 <= u <= 1:
                cand = (abs(sa0 - a_from) + abs(sb0 - b_to), (p0[0] + t * ux, p0[1] + t * uy), sa0 + t * step, sb0 + u * step)
                meet = cand if meet is None or cand[0] < meet[0] else meet
    if meet is None:
        raise ValueError("2本の車道の線が交わらない（角が無い）")
    return meet[1], meet[2], meet[3]


def arc_fillet_path(A, a_from: float, B, b_to: float, r: float, seg_deg: float = 5.0) -> list:
    """2本の車道の線 A(s)・B(s)（道路中心線からのシフト）を、半径 r の円弧でつなぐ。
    A を a_from から接点へ → 円弧 → B を接点から b_to へ、の点の並び。角の近くの A・B は直線とみなす"""
    if r <= 0:
        raise ValueError("R は正の m で")
    M, sAm, sBm = _meet(A, a_from, B, b_to)
    def away(C, sm, s_end):
        k = 1.0 if s_end >= sm else -1.0
        (x0, y0), (x1, y1) = C(sm), C(sm + k)
        L = math.hypot(x1 - x0, y1 - y0)
        return k, ((x1 - x0) / L, (y1 - y0) / L)
    kA, uA = away(A, sAm, a_from)
    kB, uB = away(B, sBm, b_to)
    cos_t = max(-1.0, min(1.0, uA[0] * uB[0] + uA[1] * uB[1]))
    th = math.acos(cos_t)
    if th < math.radians(1) or th > math.radians(179):
        raise ValueError("2本の線がほぼ平行で円弧を入れられない")
    T = r / math.tan(th / 2)
    if T > abs(a_from - sAm) or T > abs(b_to - sBm):
        raise ValueError(f"R {r}m が大きすぎて直線に収まらない（接点まで {T:.1f}m）")
    sA1, sB1 = sAm + kA * T, sBm + kB * T
    PA, PB = A(sA1), B(sB1)
    bx, by = uA[0] + uB[0], uA[1] + uB[1]
    bl = math.hypot(bx, by)
    h = r / math.sin(th / 2)
    O = (M[0] + bx / bl * h, M[1] + by / bl * h)
    a0, a1 = math.atan2(PA[1] - O[1], PA[0] - O[0]), math.atan2(PB[1] - O[1], PB[0] - O[0])
    da = (a1 - a0 + math.pi) % (2 * math.pi) - math.pi          # 短い方の向き（角は 180 度未満）
    n_arc = max(2, int(abs(math.degrees(da)) / seg_deg))
    arc = [(O[0] + r * math.cos(a0 + da * i / n_arc), O[1] + r * math.sin(a0 + da * i / n_arc)) for i in range(1, n_arc)]
    n = max(1, int(abs(sA1 - a_from) / 2.0))
    out = [A(a_from + (sA1 - a_from) * i / n) for i in range(n + 1)]
    out += arc
    n = max(1, int(abs(b_to - sB1) / 2.0))
    out += [B(sB1 + (b_to - sB1) * i / n) for i in range(n + 1)]
    return out


def fillet_path(A, a_from: float, B, b_to: float, curb_lines: list, angle: float = 10.0,
                s_lo: float = -60.0, s_hi: float = 200.0, step: float = 0.5) -> list:
    """2本の車道の線 A(s)・B(s)（道路中心線からのシフトなど）を、角の R だけ縁石の線（OSM）でつなぐ。
    A を a_from から角へ → 縁石の R（向きが A・B に揃うまで）→ B を角から b_to へ、の点の並び。
    直線部は A・B の線（OSM の縁石は歩道へずれることがあるので使わない）、R の形だけ縁石から取る。"""
    def samples(C):
        n = int((s_hi - s_lo) / step)
        return [(s_lo + i * step, C(s_lo + i * step)) for i in range(n + 1)]
    SA, SB = samples(A), samples(B)
    meet = None
    for (sa0, p0), (sa1, p1) in zip(SA, SA[1:]):
        for (sb0, q0), (sb1, q1) in zip(SB, SB[1:]):
            ux, uy, vx, vy = p1[0] - p0[0], p1[1] - p0[1], q1[0] - q0[0], q1[1] - q0[1]
            den = ux * vy - uy * vx
            if abs(den) < 1e-12:
                continue
            t = ((q0[0] - p0[0]) * vy - (q0[1] - p0[1]) * vx) / den
            u = ((q0[0] - p0[0]) * uy - (q0[1] - p0[1]) * ux) / den
            if 0 <= t <= 1 and 0 <= u <= 1:
                cand = (abs(sa0 - a_from) + abs(sb0 - b_to), (p0[0] + t * ux, p0[1] + t * uy), sa0 + t * step, sb0 + u * step)
                meet = cand if meet is None or cand[0] < meet[0] else meet
    if meet is None:
        raise ValueError("2本の車道の線が交わらない（角が無い）")
    _, M, sAm, sBm = meet
    def unit(C, s0):
        (x0, y0), (x1, y1) = C(s0), C(s0 + 1.0)
        L = math.hypot(x1 - x0, y1 - y0)
        return ((x1 - x0) / L, (y1 - y0) / L)
    dA, dB = unit(A, sAm), unit(B, sBm)
    best = None
    for pl in chain_lines(curb_lines):
        if len(pl) < 2:
            continue
        P = Polyline(pl); c = P.project(M)
        dd = math.dist(M, P.point(c))
        if best is None or dd < best[0]:
            best = (dd, P, c)
    if best is None:
        raise ValueError("R を取る縁石の線が無い")
    _, P, c = best
    sn = math.sin(math.radians(angle))
    def walk(direction):
        # c から direction へ頂点ごとに進み、線の向きが A か B に揃った所で止まる
        vs = [x for x in P.acc if (x > c if direction > 0 else x < c)]
        vs = vs if direction > 0 else vs[::-1]
        for v in vs:
            if (direction > 0 and v >= P.acc[-1]) or (direction < 0 and v <= 0):
                return v, None
            tx, ty = P.tangent(v, direction)
            for nm, (ax, ay) in (("A", dA), ("B", dB)):
                if abs(tx * ay - ty * ax) < sn:
                    return v, nm
        return (P.acc[-1] if direction > 0 else 0.0), None
    (e1, n1), (e2, n2) = walk(+1), walk(-1)
    if {n1, n2} != {"A", "B"}:
        raise ValueError("縁石の R の両端が車道の線の向きに揃わない")
    eA, eB = (e1, e2) if n1 == "A" else (e2, e1)
    def nearest_s(C, q, s_end):
        lo, hi = sorted((s_end, (sAm if C is A else sBm)))
        n = max(1, int((hi - lo) / 0.1))
        return min((lo + (hi - lo) * i / n for i in range(n + 1)), key=lambda s: math.dist(C(s), q))
    s1 = nearest_s(A, P.point(eA), a_from)
    s2 = nearest_s(B, P.point(eB), b_to)
    out = []
    n = max(1, int(abs(s1 - a_from) / 2.0))
    out += [A(a_from + (s1 - a_from) * i / n) for i in range(n + 1)]
    lo, hi = sorted((eA, eB))
    arc = [P.point(x) for x in P.acc if lo < x < hi]
    out += arc if eA < eB else arc[::-1]
    n = max(1, int(abs(b_to - s2) / 2.0))
    out += [B(s2 + (b_to - s2) * i / n) for i in range(n + 1)]
    return out


def side_road_hits(line_at, s_from: float, s_to: float, roads: list, min_angle: float = 30.0, step: float = 0.5) -> list:
    """看板を並べる線（s → 点）を s_from〜s_to で歩き、横から交わる道（OSM の道路中心線）の s を返す。
    並ぶ道（自分の道路の中心線など、交わる角が min_angle 度未満）は数えない"""
    hits = []
    n = max(1, int((s_to - s_from) / step))
    pts = [line_at(s_from + (s_to - s_from) * i / n) for i in range(n + 1)]
    for i in range(n):
        (ax, ay), (bx, by) = pts[i], pts[i + 1]
        ux, uy = bx - ax, by - ay
        for rd in roads:
            for (cx, cy), (dx, dy) in zip(rd, rd[1:]):
                vx, vy = dx - cx, dy - cy
                den = ux * vy - uy * vx
                lu, lv = math.hypot(ux, uy), math.hypot(vx, vy)
                if lu == 0 or lv == 0 or abs(den) / (lu * lv) < math.sin(math.radians(min_angle)):
                    continue
                t = ((cx - ax) * vy - (cy - ay) * vx) / den
                u = ((cx - ax) * uy - (cy - ay) * ux) / den
                if 0 <= t < 1 and 0 <= u <= 1:
                    hits.append(s_from + (s_to - s_from) * (i + t) / n)
    return sorted(hits)


def road_sides(sides: dict, road: str) -> tuple:
    """道路 road の両側（始点へ向かう側, 終点へ向かう側）"""
    a = [sd for sd in sides.values() if sd.road is not None and sd.spec.get("road") == road and sd.sign < 0]
    b = [sd for sd in sides.values() if sd.road is not None and sd.spec.get("road") == road and sd.sign > 0]
    if not a or not b:
        raise ValueError(f"道路「{road}」の両側（toward 始点・終点）が sides に無い")
    return a[0], b[0]


def _x_ref(S0, S1, x: float):
    """道路に沿った位置 x（交差点の中心から終点の向きへ +、m）→ (その側, ["中心", 距離])"""
    return (S1, ["中心", round(x, 3)]) if x >= 0 else (S0, ["中心", round(-x, 3)])


def _lane_refs(sd, S0, dirsign: int, m: float):
    """向き dirsign（+1 = 始点→終点）の車が走る車線の、車道端と中央線の t。
    始点側では中心へ向かう車＝始点→終点、終点側では中心へ向かう車＝終点→始点（流入側）"""
    inflow = (sd is S0) == (dirsign > 0)
    return (["車道端", -m], ["中央線", m]) if inflow else (["外側の車道端", m], ["中央線", -m])


def closure_points(spec: dict, sides: dict, center, ref_lines: dict) -> tuple[list[dict], dict, dict]:
    """片側交互の工事の島を寸法から作る（2026-12-07 間島橋の2回目＝反対車線を同じ決め方で作るため）。
      {"kind": "closure", "road": "南北", "dir": "始点→終点"（閉じる車線の車の向き）, "work": 基準線（ジョイント）,
       "head": 施工箇所から車が来る側へ m（機械・車両の置き場を含む）, "tail": 施工箇所から先へ m,
       "taper": 頭と尻の斜め m, "margin": 中央線・車道端から m,
       "lane": 閉じる車線の車の向き（省くと dir と同じ）}
    尻が交差点の中で終わる時は、向こう側の停止線まで延ばす（閉じる車線は交差点の向こう側まで通す）。
    形（頭・尻の位置）は dir で決まり、どちらの車線に置くかは lane で決まる。反対車線の回は lane だけを
    逆にする＝島の範囲は1回目のまま車線だけ反対（規制替えでコーン・看板を動かす手間を最小に。
    2026-12-07 間島橋、ユーザー「なぜ大きな島を単純反転しないんだ？規制替えの手間を考えてないのか？」）。
    返り値: 点の決め方の並び、端の名前→点の番号（頭・尻・上流の角・下流の角）、寸法の控え"""
    S0, S1 = road_sides(sides, spec["road"])
    rd = S0.road
    dirsign = 1 if spec.get("dir", "始点→終点") == "始点→終点" else -1
    lane = 1 if spec.get("lane", spec.get("dir", "始点→終点")) == "始点→終点" else -1
    c_arc = S0.c_arc
    if spec["work"] not in ref_lines:
        raise ValueError(f"{spec['name']}: 施工箇所の線「{spec['work']}」が lines に無い")
    xs = [rd.project(q) - c_arc for q in ref_lines[spec["work"]]]
    w_up, w_dn = (min(xs), max(xs)) if dirsign > 0 else (max(xs), min(xs))
    head, tail, taper, m = spec.get("head", 25.0), spec.get("tail", 2.0), spec.get("taper", 5.0), spec.get("margin", 0.3)
    tip = w_up - dirsign * head
    hd = tip + dirsign * taper
    tail_c = w_dn + dirsign * tail
    lo, hi = -S0.stop, S1.stop
    snapped = False
    if lo < tail_c < hi:                                   # 交差点の中で終わらせない
        tail_c = hi if dirsign > 0 else lo
        snapped = True
    tail_e = tail_c + dirsign * taper
    head_moved = False
    if lo < hd < hi:                                       # 頭の斜めも交差点の中に置かない（停止線の外から絞る）
        hd = lo if dirsign > 0 else hi
        tip = hd - dirsign * taper
        head_moved = True

    def P(x, which):
        sd, sref = _x_ref(S0, S1, x)
        e, c = _lane_refs(sd, S0, lane, m)
        return {"side": sd.name, "s": sref, "t": e if which == "e" else c}
    pts = [P(tip, "e"), P(hd, "c")]
    crosses = (tip < 0) != (tail_c < 0) or tail_c == 0
    if crosses:
        up, dn = (S0, S1) if dirsign > 0 else (S1, S0)
        pts += [{"side": up.name, "s": ["中心", 0], "t": _lane_refs(up, S0, lane, m)[1]},
                {"side": dn.name, "s": ["中心", 0], "t": _lane_refs(dn, S0, lane, m)[1]}]
    pts += [P(tail_c, "c"), P(tail_e, "e"), P(tail_c, "e")]
    # 頭＝閉じる車線の車が来る端。lane が dir と逆（反対車線の回）なら形の尻の側が頭
    ends = {"頭": 0, "尻": len(pts) - 2} if lane == dirsign else {"頭": len(pts) - 2, "尻": 0}
    if crosses:
        if abs(abs(tail_c) - (hi if dirsign > 0 else -lo)) > 1e-6:      # 尻が停止線より先 → 下流の停止線の角
            pts.append({"side": dn.name, "s": ["停止線", 0], "t": _lane_refs(dn, S0, lane, m)[0]})
        ends["下流の角"] = len(pts) - 1
        pts.append({"side": up.name, "s": ["停止線", 0], "t": _lane_refs(up, S0, lane, m)[0]})
        ends["上流の角"] = len(pts) - 1
    info = {"施工箇所": [round(min(xs), 2), round(max(xs), 2)], "範囲": sorted([round(tip, 2), round(tail_e, 2)]),
            "閉じる車線": "始点→終点" if lane > 0 else "終点→始点",
            "尻を停止線まで延ばした": snapped, "頭を停止線の外まで延ばした": head_moved}
    return pts, ends, info


def stop_points(spec: dict, sides: dict, closures: dict) -> tuple[list[dict], dict, dict]:
    """片側交互の停止の島（反対向きの車を止める小さい島）を、工事の島の尻から gap m 先に作る。
      {"kind": "stop", "for": 工事の島, "gap": 25, "length": 18, "inner": [5, 13.5], "margin": 0.5}
    反対向きの車の車線（流入側）を、外側の車道端 −margin から道路中心線まで覆い、両端を斜めにする。"""
    c = closures.get(spec["for"])
    if c is None:
        raise ValueError(f"{spec['name']}: 工事の島「{spec['for']}」が先に要る（closure）")
    S0, S1 = road_sides(sides, c["road"])
    dirsign = -c["lane"]                                    # 止める車の向き（開いている車線の車）
    gap, L, (i0, i1), m = spec.get("gap", 25.0), spec.get("length", 18.0), spec.get("inner", [5.0, 13.5]), spec.get("margin", 0.5)
    lo_, hi_ = c["range"]                                 # 止める車は工事の島の手前の端の gap m 手前で止まる
    x0 = hi_ + gap if dirsign < 0 else lo_ - gap          # 島の奥（工事の島に近い方）
    sd, _ = _x_ref(S0, S1, x0)
    e, _c = _lane_refs(sd, S0, dirsign, m)

    def at(k, t):
        x = x0 - dirsign * k
        _sd, sref = _x_ref(S0, S1, x)
        return {"side": _sd.name, "s": sref, "t": t}
    pts = [at(0, e), at(i0, "道路中心線"), at(i1, "道路中心線"), at(L, e)]
    return pts, {"奥": 0, "頭": 3}, {"奥": round(x0, 2), "頭": round(x0 - dirsign * L, 2)}


def site_plan(site: dict, layers: dict | None = None) -> dict:
    """layers: grid.dxf のレイヤ名 → 折れ線の並び（島の {"follow": レイヤ} で使う）"""
    layers = layers or {}
    """site.json から配置表（plan.json と同じ形＋基準線）を作る。"""
    roads = {k: Polyline(v["pts"]) for k, v in site.get("roads", {}).items() if isinstance(v, dict)}
    center = site.get("center")
    if center is None:
        rl = list(roads.values())
        if len(rl) < 2:
            raise ValueError("center か、交わる2本の道路中心線（roads）が要る")
        center = rl[0].crossing(rl[1])
    shift = site.get("shift")
    sides = {}
    for k, v in site["sides"].items():
        if "road" in v:
            if v["road"] not in roads:
                raise ValueError(f"交差点{k}の道路中心線「{v['road']}」が roads に無い")
            sides[k] = Side(k, center, ({"shift": shift} if shift is not None else {}) | v, roads[v["road"]])
            el = v.get("edge_layers", site.get("edge_layers"))
            if el:
                # 車道端は固定幅でなく、方眼の縁の線（歩道の線・道路の端）まで
                sides[k].set_edges([ln for nm in el for ln in layers.get(nm, [])], *site.get("edge_range", [0.8, 8.0]))
        else:
            sides[k] = Side(k, center, v)
    # 交差点をまたいでつながる線: 例えば北側の中央線は、右折レーンの分だけずれて南側の「右折と直進の境」へ
    # つながる（中央線は曲がるのではなく互い違い）。両側の停止線の位置どうしを結ぶ。
    # lines の点は座標か、点の決め方（{"side", "s", "t"} など。横断歩道の端を停止線からの距離で持つ）
    ref_lines = {k: [tuple(site_point(site, sides, q, {})) if isinstance(q, dict) else tuple(q) for q in v]
                 for k, v in site.get("lines", {}).items()}
    for k, rd in roads.items():
        ref_lines[f"{k}_道路中心線"] = rd.p
    # 交差点の中の中央線: 中心から各中心線に沿って停止位置まで出し（停止位置）、直角に出ていく側へ
    # shift ずらした点（上下線の区分線と停止線の交わる点）を、向かい合う側どうしで結ぶ。
    # 中央線は北側で西、南側で東…と寄るので、交差点の中はねじれた✕のような十字になる。
    points = []
    for k, sd in sides.items():
        points.append({"name": f"{k}_停止位置", "pt": sd.at("停止線", "道路中心線")})
        points.append({"name": f"{k}_区分線と停止線の交点", "pt": sd.at("停止線", "中央線")})
        if sd.half_turn and len(sd.w_in) > 1:
            points.append({"name": f"{k}_右折直進境と停止線の交点", "pt": sd.at("停止線", "車線境1")})
    for k, (a, b) in site.get("crossings", {}).items():
        ref_lines[f"交差点内の中央線_{k}"] = [sides[a].at("停止線", "中央線"), sides[b].at("停止線", "中央線")]
    for k, (a, b) in site.get("links", {}).items():
        ref_lines[k] = [sides[a[0]].at("停止線", a[1]), sides[b[0]].at("停止線", b[1])]
    islands = []
    closures, ends_of, info_of = {}, {}, {}
    for isl in site.get("islands", []):
        if isl.get("kind") in ("closure", "stop"):
            if isl["kind"] == "closure":
                spec_pts, ends, info = closure_points(isl, sides, center, ref_lines)
                S0, _ = road_sides(sides, isl["road"])
                lane = 1 if isl.get("lane", isl.get("dir", "始点→終点")) == "始点→終点" else -1
                closures[isl["name"]] = {"road": isl["road"], "lane": lane, "range": info["範囲"]}
            else:
                spec_pts, ends, info = stop_points(isl, sides, closures)
            ends_of[isl["name"]], info_of[isl["name"]] = ends, info
            raw = [site_point(site, sides, p, ref_lines) for p in spec_pts]
            pts, idx = [], []                                # 重なった点は1つに（端の番号も付け替える）
            for q in raw:
                if pts and math.dist(pts[-1], q) < 0.05:
                    idx.append(len(pts) - 1); continue
                idx.append(len(pts)); pts.append(q)
            ends = {k: idx[v] for k, v in ends.items()}
            ends_of[isl["name"]] = ends
            islands.append({"name": isl["name"], "pts": [[round(x, 3), round(y, 3)] for x, y in pts]})
            continue
        if isl.get("kind", "lane") == "lane":
            # 停止線の側（near）を車線の幅いっぱいにし、車が来る側（far）へ伸ばす台形
            sd = sides[isl["side"]]
            n0, n1 = isl["near"] if "near" in isl else sd.lane_range(isl["lanes"])
            f0, f1 = isl.get("far", [n0, n1])
            s0, s1 = isl["from"], isl["to"]
            if sd.s_of(s1) <= sd.s_of(s0):
                raise ValueError(f"{isl['name']}: to は from より外（車が来る側）に")
            pts = [sd.at(s0, n0), sd.at(s0, n1), sd.at(s1, f1), sd.at(s1, f0)]
        else:
            pts = []
            for p in isl["pts"]:
                if "corner" in p:
                    # 直線は {"side","t"} の車道の線（道路中心線からのシフト）、角は半径 r の円弧（OSM は使わない）
                    sa, sb = sides[p["a"]["side"]], sides[p["b"]["side"]]
                    ta, tb = p["a"]["t"], p["b"]["t"]
                    pts += arc_fillet_path(lambda q, sd=sa, t=ta: sd.at(q, t), sa.s_of(p["a"]["from"]),
                                           lambda q, sd=sb, t=tb: sd.at(q, t), sb.s_of(p["b"]["to"]), p["corner"])
                    continue
                if "fillet" in p:
                    # 直線は {"side","t"} の車道の線（道路中心線からのシフト）、角の R だけ縁石の線（OSM）から
                    if p["fillet"] not in layers:
                        raise ValueError(f"{isl['name']}: R を取る線のレイヤ「{p['fillet']}」が無い")
                    sa, sb = sides[p["a"]["side"]], sides[p["b"]["side"]]
                    ta, tb = p["a"]["t"], p["b"]["t"]
                    pts += fillet_path(lambda q, sd=sa, t=ta: sd.at(q, t), sa.s_of(p["a"]["from"]),
                                       lambda q, sd=sb, t=tb: sd.at(q, t), sb.s_of(p["b"]["to"]),
                                       layers[p["fillet"]], p.get("angle", 10.0))
                    continue
                if "follow" in p:
                    # 歩車道境界などの線を from から to までなぞる（d m 車道側＝from のある側へ）
                    if p["follow"] not in layers:
                        raise ValueError(f"{isl['name']}: なぞる線のレイヤ「{p['follow']}」が無い")
                    a = site_point(site, sides, p["from"], ref_lines); b = site_point(site, sides, p["to"], ref_lines)
                    pts += follow_line(layers[p["follow"]], a, b, p.get("d", 0.5))
                else:
                    pts.append(site_point(site, sides, p, ref_lines))
            pts = drop_close(pts)
        islands.append({"name": isl["name"], "pts": [[round(x, 3), round(y, 3)] for x, y in pts]})
    guards = []
    by_name = {i["name"]: i["pts"] for i in islands}
    for gd in site.get("guards", []):
        if "island" in gd:
            # 規制端部: 島の頂点 end（車が来る側の端）から島の中へ進み、半径 r が島に収まる最初の位置
            if gd["island"] not in by_name:
                raise ValueError(f"誘導員「{gd['name']}」の島「{gd['island']}」は無い")
            end = gd.get("end", 0)
            if isinstance(end, str):                         # 寸法から作った島は端を名前で（頭・尻・上流の角…）
                ends = ends_of.get(gd["island"], {})
                if end not in ends:
                    raise ValueError(f"誘導員「{gd['name']}」: 島「{gd['island']}」に端「{end}」は無い（{'・'.join(ends)}）")
                end = ends[end]
            (x, y), r = guard_at_end(by_name[gd["island"]], end, gd.get("r", 1.2))
            guards.append({"name": gd["name"], "x": round(x, 3), "y": round(y, 3), "r": round(r, 3), "k": gd.get("k", "B")})
            continue
        x, y = site_point(site, sides, gd, ref_lines)
        guards.append({"name": gd["name"], "x": round(x, 3), "y": round(y, 3), "k": gd.get("k", "B")})
    lines = []
    for k, sd in sides.items():
        far = sd.stop + 15
        ss = [sd.stop] + ([sorted(sd.sign * (a - sd.c_arc) for a in sd.road.acc
                                  if sd.stop < sd.sign * (a - sd.c_arc) < far)] if sd.road else [[]])[0] + [far]
        if sd.edges:
            ss = sorted(set(ss) | {sd.stop + i for i in range(1, int(far - sd.stop))})   # 縁に沿わせる（1m 刻み）
        along = lambda t: [sd.at(S, t) for S in ss]   # 折れ点でも中心線に沿って折れる
        lines.append({"name": f"{k}_中央線", "pts": along(0)})
        lines.append({"name": f"{k}_車道端", "pts": along("車道端")})
        lines.append({"name": f"{k}_外側の車道端", "pts": along("外側の車道端")})
        if sd.half_turn and sd.road is None:
            lines.append({"name": f"{k}_道路中心線", "pts": along("道路中心線")})
        lines.append({"name": f"{k}_停止線", "pts": [sd.at(sd.stop, 0), sd.at(sd.stop, "車道端")]})
        for i in range(1, len(sd.w_in)):
            nm = (f"{sd.in_names[i - 1]}と{sd.in_names[i]}の境" if len(sd.in_names) == len(sd.w_in) else f"車線境{i}")
            lines.append({"name": f"{k}_{nm}", "pts": along(f"車線境{i}")})
    for k, pts in ref_lines.items():
        lines.append({"name": k, "pts": pts})
    for ln in lines:
        ln["pts"] = [[round(x, 3), round(y, 3)] for x, y in ln["pts"]]
    for k, sd in sides.items():   # 停止位置（中心線の上）から区分線と停止線の交点へずらす線
        lines.append({"name": f"{k}_停止位置のずらし", "pts": [[round(v, 3) for v in sd.at("停止線", "道路中心線")],
                                                              [round(v, 3) for v in sd.at("停止線", "中央線")]]})
    # 看板: 流入する車の左の路肩（車道端の外）に、誘導員（停止位置）から外へ順に並べる。
    #   sign_sets: [{"side", "guard": 誘導員の名前 | "start": s, "kinds": [近い順], "gap": m, "t": t, "at": {種類: 誘導員からの m}}]
    #   at に書いた種類は「誘導員から何 m」（50m先・100m先）。前の看板から gap m より近ければ gap だけ離す
    signs = []
    gpos = {gd["name"]: (gd["x"], gd["y"]) for gd in guards}
    side_roads = layers.get("脇道_OSM") or layers.get("道路中心線_OSM") or []
    for st in site.get("sign_sets", []):
        if "at" in st:
            # 1枚だけ点で置く（脇道の上など、方向の路肩以外）。{"on": 基準線, "m", "d"} なら out は線から点へ向く向き
            if len(st["kinds"]) != 1 or st["kinds"][0] not in SIGN_FILES:
                raise ValueError(f"点で置く看板は種類1つ（{st['kinds']}）")
            x, y = site_point(site, sides, st["at"], ref_lines)
            out = [0.0, 0.0]
            if "on" in st["at"]:
                cx_, cy_ = site_point(site, sides, {k: v for k, v in st["at"].items() if k != "d"}, ref_lines)
                ln_ = math.hypot(x - cx_, y - cy_)
                if ln_ > 0:
                    out = [round((x - cx_) / ln_, 4), round((y - cy_) / ln_, 4)]
            signs.append({"kind": st["kinds"][0], "side": st.get("side", ""), "x": round(x, 3), "y": round(y, 3),
                          "from_guard": st.get("from_guard", 0.0), "out": out, "anchor": st.get("anchor", "外")})
            continue
        sd = sides[st["side"]]
        if "guard" in st:
            if st["guard"] not in gpos:
                raise ValueError(f"看板の起点の誘導員「{st['guard']}」が無い")
            if sd.road is None:
                raise ValueError("誘導員を起点にする看板は、道路中心線が折れ線の時だけ")
            S0 = sd.sign * (sd.road.project(gpos[st["guard"]]) - sd.c_arc) + st.get("after", 2.0)
        else:
            S0 = sd.s_of(st["start"])
        gap, at, t = st.get("gap", 8.0), st.get("at", {"50m先工事中": 50, "100m先工事中": 100}), st.get("t", ["車道端", 1.0])
        # 脇道の口には置かない：横から交わる道の ± clear m に入ったら、その外（遠い側）へずらす
        blocked = []
        if st.get("avoid_side_roads", True) and side_roads:
            clear = st.get("side_road_clear", 9.0)
            blocked = [(h - clear, h + clear) for h in side_road_hits(lambda q: sd.at(q, t), S0 - clear, S0 + 300, side_roads)]
        S = None
        for kind in st["kinds"]:
            if kind not in SIGN_FILES:
                raise ValueError(f"看板の種類「{kind}」は無い（{'・'.join(SIGN_FILES)}）")
            want = S0 + at[kind] if kind in at else (S0 if S is None else S + gap)
            S = want if S is None else max(want, S + gap)
            moved = True
            while moved:
                moved = False
                for a_, b_ in blocked:
                    if a_ < S < b_:
                        S, moved = b_, True
            x, y = sd.at(S, t)
            cx_, cy_ = sd.at(S, "中央線"); ln_ = math.hypot(x - cx_, y - cy_) or 1.0
            signs.append({"kind": kind, "side": st["side"], "x": round(x, 3), "y": round(y, 3), "from_guard": round(S - S0, 1),
                          "out": [round((x - cx_) / ln_, 4), round((y - cy_) / ln_, 4)],   # 路線から外へ向く向き
                          "anchor": st.get("anchor", {}).get(kind, "外") if isinstance(st.get("anchor"), dict) else st.get("anchor", "外")})
    devices = place_devices(site.get("devices", []), {i["name"]: i["pts"] for i in islands},
                            {gd["name"]: (gd["x"], gd["y"]) for gd in guards})
    return {"islands": islands, "guards": guards, "lines": lines, "signs": signs, "devices": devices,
            "device_counts": dict(site.get("device_counts", {})),
            "island_info": info_of,
            "points": [{"name": q["name"], "pt": [round(q["pt"][0], 3), round(q["pt"][1], 3)]} for q in points],
            "center": [round(center[0], 3), round(center[1], 3)]}


DEVICE_KINDS = ("コーン", "LED矢印板", "回転灯", "バルーンライト")


def along_ring(pts, gap: float) -> list[tuple[float, float]]:
    """多角形の周りを頂点0から gap m ごとに歩いた点（閉じた周。最後の点が頂点0に近すぎれば落とす）。"""
    ring = [tuple(map(float, q)) for q in pts] + [tuple(map(float, pts[0]))]
    out, carry = [], 0.0
    for a, b in zip(ring, ring[1:]):
        L = math.dist(a, b)
        d = carry
        while d < L - 1e-9:
            f = d / L
            out.append((a[0] + f * (b[0] - a[0]), a[1] + f * (b[1] - a[1])))
            d += gap
        carry = d - L
    if len(out) > 1 and math.dist(out[-1], ring[0]) < gap * 0.5:
        out.pop()
    return out


def place_devices(specs: list, islands: dict, guards: dict) -> list[dict]:
    """保安施設の置き場所。specs の1つずつ:
      {"kind": "コーン", "island": 島, "gap": m}                   島の周りに gap m ごと
      {"kind": "LED矢印板" | "回転灯", "island": 島, "end": 頂点, "in": m, "flip": bool}
                                                                   島の頂点（車が来る頭）から島の重心へ in m 入った所
      {"kind": "バルーンライト" など, "guard": 誘導員, "dx": m, "dy": m}  誘導員の横"""
    out = []
    for sp in specs:
        k = sp["kind"]
        if k not in DEVICE_KINDS:
            raise ValueError(f"保安施設「{k}」は無い（{'・'.join(DEVICE_KINDS)}）")
        if "guard" in sp:
            if sp["guard"] not in guards:
                raise ValueError(f"{k}: 誘導員「{sp['guard']}」は無い")
            gx, gy = guards[sp["guard"]]
            out.append({"kind": k, "x": round(gx + sp.get("dx", 0.0), 3), "y": round(gy + sp.get("dy", 0.0), 3)})
            continue
        if sp.get("island") not in islands:
            raise ValueError(f"{k}: 島「{sp.get('island')}」は無い")
        pts = islands[sp["island"]]
        if k == "コーン":
            out += [{"kind": k, "x": round(x, 3), "y": round(y, 3)} for x, y in along_ring(pts, sp.get("gap", 3.0))]
            continue
        vx, vy = pts[sp.get("end", 0)]
        cx, cy = sum(q[0] for q in pts) / len(pts), sum(q[1] for q in pts) / len(pts)
        L = math.hypot(cx - vx, cy - vy) or 1.0
        d = min(sp.get("in", 1.5), L)
        out.append({"kind": k, "x": round(vx + (cx - vx) * d / L, 3), "y": round(vy + (cy - vy) * d / L, 3),
                    "flip": bool(sp.get("flip", False))})
    return out


def island_gaps(islands: list) -> list[tuple[str, str, float]]:
    """島どうしのいちばん近い所の距離（m）。斜めの先っちょ同士の間は一般車（トレーラーを含む）が
    自分の車線へ戻ってから次の島に掛かる距離なので、作るたびに出して確かめる。"""
    from shapely.geometry import Polygon
    polys = [(i["name"], Polygon(i["pts"]).buffer(0)) for i in islands if len(i["pts"]) >= 3]
    return [(na, nb, round(pa.distance(pb), 1)) for k, (na, pa) in enumerate(polys) for nb, pb in polys[k + 1:]]


def site_layers(d: Path, site: dict) -> dict:
    """site.json のある方眼の grid.dxf の折れ線（レイヤ名 → 線の並び）。脇道は広い方眼の OSM から"""
    import ezdxf
    layers = {}
    dxf = d / "grid.dxf"
    if dxf.exists():
        for e in ezdxf.readfile(dxf).modelspace().query("LWPOLYLINE"):
            layers.setdefault(e.dxf.layer, []).append([(x, y) for x, y, *_ in e.get_points()])
    if site.get("side_road_dxf"):
        # 看板が詳細の方眼の外まで並ぶ時は、広い方眼の OSM 道路中心線で脇道を探す（同じ原点の方眼）
        for e in ezdxf.readfile(d / site["side_road_dxf"]).modelspace().query("LWPOLYLINE"):
            if e.dxf.layer == "道路中心線_OSM":
                layers.setdefault("脇道_OSM", []).append([(x, y) for x, y, *_ in e.get_points()])
    return layers


def opposite_site(site: dict) -> dict:
    """片側交互の反対車線の回（1回目 → 2回目）。寸法で書いた工事の島（closure）は範囲をそのままに、
    閉じる車線（lane）だけを反対にする＝左右に単純反転（規制替えの手間が最小。ユーザー「なぜ大きな島を
    単純反転しないんだ？規制替えの手間を考えてないのか？」）。それに合わせて次を入れ替える
    （2026-12-07 間島橋、ユーザー「反対車線の絵も」「汎用化されていない」）:
      ・工事の島の頭の誘導員 ⇔ 停止の島の誘導員（名前は残し、立つ所を入れ替える。看板の並びは名前で付いてくる）
      ・停止の島は、止める車（開いている車線の車）の来る側の、工事の島の端から gap m 手前へ移る。名前の _北 ⇔ _南
      ・横の道（堤防など）: 工事の島の角に立つ誘導員 ⇔ 横の道の上に立つ誘導員（名前は残す）。
        角は同じ名前（島の形が同じなので、反対の車線の同じ端の角）、道の上の側は 東側 ⇔ 西側。
        横の道の看板の並びも、側を残して中身を入れ替える
    寸法で書いていない島（points など）はそのまま写す（向きが変わらないので、手で直す）。"""
    import copy
    t = copy.deepcopy(site)
    closures = [i for i in t.get("islands", []) if i.get("kind") == "closure"]
    if not closures:
        raise ValueError("寸法で書いた工事の島（kind: closure）が無い。反対車線は closure から作る")
    road_of = {k: v.get("road") for k, v in t["sides"].items()}
    swap_suffix = {}
    for c in closures:
        c["lane"] = "終点→始点" if c.get("lane", c.get("dir", "始点→終点")) == "始点→終点" else "始点→終点"
        main = [k for k, r in road_of.items() if r == c["road"]]
        cross = [k for k, r in road_of.items() if r != c["road"]]
        if len(main) == 2:
            a, b = (k.removesuffix("側") for k in main)
            swap_suffix.update({f"_{a}": f"_{b}", f"_{b}": f"_{a}"})
        stops = [i for i in t["islands"] if i.get("kind") == "stop" and i.get("for") == c["name"]]
        rename = {}
        for st in stops:
            for x, y in swap_suffix.items():
                if st["name"].endswith(x):
                    rename[st["name"]] = st["name"][: -len(x)] + y
                    st["name"] = rename[st["name"]]
                    break
        for g in t.get("guards", []):
            if g.get("island") in rename:
                g["island"] = rename[g["island"]]

        def placement(g):
            return {k: v for k, v in g.items() if k not in ("name", "note")}

        def swap(g1, g2):
            p1, p2 = placement(g1), placement(g2)
            for g, p, other in ((g1, p2, g2), (g2, p1, g1)):
                nm = g["name"]; g.clear()
                g.update({"name": nm} | p | {"note": f"反対車線（opposite）: 1回目の「{other['name']}」の立つ所"})
        gs = t.get("guards", [])
        head = [g for g in gs if g.get("island") == c["name"] and g.get("end") == "頭"]
        stopg = [g for g in gs if g.get("island") in {s["name"] for s in stops}]
        if head and stopg:
            swap(head[0], stopg[0])
        corner = [g for g in gs if g.get("island") == c["name"] and g.get("end") in ("上流の角", "下流の角")]
        road_g = [g for g in gs if g.get("side") in cross and "island" not in g]
        cross_names = {}
        if corner and road_g:
            swap(corner[0], road_g[0])
            cross_names = {corner[0]["name"]: road_g[0]["name"], road_g[0]["name"]: corner[0]["name"]}
        else:
            # 横の道の誘導員が全員その道の口の脇に立つ時（入ってくる車を観る人。規制内に立たない。2026-12-07
            # ユーザー「誘導員も入ってくる車を観るために立たせる。だから規制内に立つわけではない」）:
            # 立つ所は閉じる車線に関係ないので、誘導員も横の道の看板もそのまま
            continue
        for g in gs:
            if g.get("side") in cross and "island" not in g and len(cross) == 2:
                g["side"] = cross[1] if g["side"] == cross[0] else cross[0]
        sets = [st for st in t.get("sign_sets", []) if st.get("side") in cross]
        if len(sets) == 2 and sets[0]["side"] != sets[1]["side"]:
            a_, b_ = ({k: v for k, v in x.items() if k != "side"} for x in sets)
            for x, body in ((sets[0], b_), (sets[1], a_)):
                sd = x["side"]; x.clear(); x.update({"side": sd} | body)
                if x.get("guard") in cross_names:            # 立つ所を入れ替えた誘導員の名前へ付け替える
                    x["guard"] = cross_names[x["guard"]]
    # 反対車線の回だけ立つ所を変える誘導員: 1回目の site の guards に "opposite_at": {立つ所} を書く
    # （2026-12-07 間島橋：2回目の東の堤防の人は、角（工事の島の中）だと作業の邪魔なので脇に）
    orig = {g["name"]: g for g in site.get("guards", [])}
    for g in t.get("guards", []):
        o = orig.get(g["name"], {})
        if "opposite_at" in o:
            back = {k: v for k, v in o.items() if k not in ("name", "note", "opposite_at")}
            g.clear(); g.update({"name": o["name"]} | o["opposite_at"] | {"opposite_at": back})
        else:
            g.pop("opposite_at", None)
    t["name"] = t.get("name", "") + "（反対車線）"
    t["opposite_note"] = "kiseizu_grid.py opposite で1回目から作った。工事の島の向きを逆にし、誘導員・停止の島・横の道の看板を入れ替えた"
    return t


def cmd_opposite(a) -> None:
    site = json.loads(Path(a.site).read_text(encoding="utf-8"))
    t = opposite_site(site)
    Path(a.out).write_text(json.dumps(t, ensure_ascii=False, indent=1), encoding="utf-8")
    plan = site_plan(t, site_layers(Path(a.site).parent, t))
    print(f"→ {a.out}（反対車線）: 島 {len(plan['islands'])}、誘導員 {len(plan['guards'])}")
    for k, v in plan.get("island_info", {}).items():
        print(f"  {k}: {v}")
    for na, nb, d in island_gaps(plan["islands"]):
        print(f"  島の間 {na} ↔ {nb}: {d}m" + ("（20m 未満: トレーラーが車線へ戻りきれない）" if d < 20 else ""))


def share_signs(plans: list[dict]) -> None:
    """規制替えで看板を置き直さない: 停止位置以外の看板は、回ごとの同じ側・同じ種類のうち
    交差点から遠い方の位置に全部の回をそろえる（2026-12-07 ユーザー「わざわざ置き直したりはしないから、
    停止位置以外は規制替え後を考慮して最初から遠い位置に置いたりする」）"""
    far = {}
    for p in plans:
        cx, cy = p.get("center", [0.0, 0.0])          # 原点ではなく交差点の中心から測る（原点が橋の側にずれていると逆転する）
        for sg in p["signs"]:
            if sg["kind"] == "停止位置":
                continue
            k = (sg["side"], sg["kind"])
            dist = math.hypot(sg["x"] - cx, sg["y"] - cy)
            if k not in far or dist > far[k][0]:
                far[k] = (dist, sg)
    far = {k: v[1] for k, v in far.items()}
    for p in plans:
        p["signs"] = [dict(far[(sg["side"], sg["kind"])]) if (sg["side"], sg["kind"]) in far else sg for sg in p["signs"]]


def cmd_share_signs(a) -> None:
    plans = [json.loads(Path(f).read_text(encoding="utf-8")) for f in a.plans]
    share_signs(plans)
    for f, p in zip(a.plans, plans):
        Path(f).write_text(json.dumps(p, ensure_ascii=False, indent=1), encoding="utf-8")
    print("停止位置以外の看板を遠い方にそろえた: " + "・".join(a.plans))


def cmd_islands(a) -> None:
    site = json.loads(Path(a.site).read_text(encoding="utf-8"))
    plan = site_plan(site, site_layers(Path(a.site).parent, site))
    Path(a.out).write_text(json.dumps(plan, ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"→ {a.out}: 島 {len(plan['islands'])}、誘導員 {len(plan['guards'])}、基準線 {len(plan['lines'])}")
    for na, nb, d in island_gaps(plan["islands"]):
        print(f"  島の間 {na} ↔ {nb}: {d}m" + ("（20m 未満: トレーラーが車線へ戻りきれない）" if d < 20 else ""))


# ---------------------------------------------------------------- preview
PREVIEW_COLORS = {"道路の端": (255, 255, 255), "歩道の線": (0, 255, 0), "道路の線_その他": (160, 160, 160),
                  "川の線": (0, 160, 255), "建物": (255, 140, 0), "道路中心線_OSM": (255, 0, 255), "方眼": (255, 255, 0)}


# 基準線の見え方（名前で決める）: (色, 太さ px, 凡例の名前)。AICAD へは LINE_ACI の色番号・線幅番号で送る
LINE_STYLES = [
    ("通り道", (255, 120, 200), 6, "一般車の通り道の端"),
    ("導流線", (255, 40, 40), 6, "直進の導流線（右折と直進の境 → 向かいの中央線）"),
    ("交差点内の中央線", (255, 40, 40), 6, "交差点の中の中央線（4点を結ぶ）"),
    ("の境", (60, 120, 255), 5, "右折と直進の境（車線の境）"),
    ("道路中心線", (255, 0, 255), 5, "道路中心線（折れ線）"),
    ("停止位置のずらし", (255, 255, 255), 4, "停止位置 → 出ていく側へずらす"),
    ("中央線", (255, 170, 0), 5, "中央線（中心線をずらした線）"),
    ("停止線", (0, 255, 120), 5, "停止線"),
    ("ジョイント", (190, 190, 190), 4, "ジョイント"),
    ("横断歩道", (255, 255, 255), 5, "横断歩道の端"),
    ("", (0, 220, 255), 4, "車道端"),
]
# 凡例の名前 → (AICAD の色番号 ACI, SXF 線幅番号)。線幅番号 6 = 0.7mm = 画面 3px、7 = 1.0mm = 4px
LINE_ACI = {"交差点の中の中央線（4点を結ぶ）": (1, 7), "直進の導流線（右折と直進の境 → 向かいの中央線）": (1, 7), "道路中心線（折れ線）": (6, 6), "停止位置 → 出ていく側へずらす": (7, 6),
            "中央線（中心線をずらした線）": (30, 6), "一般車の通り道の端": (221, 7), "右折と直進の境（車線の境）": (5, 6), "停止線": (3, 6), "ジョイント": (8, 6), "車道端": (4, 6), "横断歩道の端": (7, 7)}
ISLAND_ACI, POINT_ACI = (2, 7), {"区分線と停止線の交点": 1, "右折直進境と停止線の交点": 5, "停止位置": 7}
POINT_STYLES = [("区分線と停止線の交点", (255, 40, 40), "中央線と停止線の交点"), ("右折直進境と停止線の交点", (60, 120, 255), "右折と直進の境と停止線の交点"), ("停止位置", (255, 255, 255), "停止位置（中心線の上）")]


def line_style(name: str) -> tuple[tuple[int, int, int], int, str]:
    for key, col, w, label in LINE_STYLES:
        if key == "中央線" and not name.endswith("中央線"):
            continue
        if key in name:
            return col, w, label
    return LINE_STYLES[-1][1:]


def cmd_preview(a) -> None:
    import ezdxf
    d = Path(a.grid)
    g, _ = load_grid(d)
    res, hw, hh = g["res"], g["half_w"], g["half_h"]
    im = Image.open(d / g["background"]).convert("RGB")
    x0, y0, x1, y1 = a.window or (-hw, -hh, hw, hh)
    im = im.crop((int((x0 + hw) / res), int((hh - y1) / res), int((x1 + hw) / res), int((hh - y0) / res)))
    k = a.scale                                   # 出す絵の 1m の px
    im = im.resize((int((x1 - x0) * k), int((y1 - y0) * k)), Image.LANCZOS)
    if a.dim < 1:                                 # 写真を暗くして線を見やすく
        im = Image.eval(im, lambda v: int(v * a.dim))
    dr = ImageDraw.Draw(im)
    P = lambda x, y: ((x - x0) * k, (y1 - y) * k)
    try:
        font = ImageFont.truetype("C:/Windows/Fonts/meiryo.ttc", max(14, int(k * 1.1)))
    except OSError:
        font = ImageFont.load_default()

    def line(pts, col, w):                        # 黒い縁取りつきの線
        q = [P(x, y) for x, y in pts]
        dr.line(q, fill=(0, 0, 0), width=w + 4, joint="curve")
        dr.line(q, fill=col, width=w, joint="curve")

    def ring(x, y, col, r):                       # 中が透ける太い輪（下の塗装の線が見える）
        X, Y = P(x, y)
        dr.ellipse((X - r - 2, Y - r - 2, X + r + 2, Y + r + 2), outline=(0, 0, 0), width=8)
        dr.ellipse((X - r, Y - r, X + r, Y + r), outline=col, width=4)

    layers = set(a.layers.split(",")) if a.layers else set(PREVIEW_COLORS)
    for e in ezdxf.readfile(d / "grid.dxf").modelspace():
        lay = e.dxf.layer
        if lay not in layers:
            continue
        c = PREVIEW_COLORS.get(lay, (255, 255, 255))
        if e.dxftype() == "LWPOLYLINE":
            dr.line([P(x, y) for x, y, *_ in e.get_points()], fill=c, width=1 if lay == "方眼" else 3)
        elif e.dxftype() == "LINE":
            dr.line([P(e.dxf.start.x, e.dxf.start.y), P(e.dxf.end.x, e.dxf.end.y)], fill=c, width=1)
    used = {}
    if a.plan:
        plan = json.loads(Path(a.plan).read_text(encoding="utf-8"))
        for ln in sorted(plan.get("lines", []), key=lambda l: -LINE_STYLES.index(next(
                (s for s in LINE_STYLES if line_style(l["name"])[2] == s[3]), LINE_STYLES[-1]))):
            col, w, label = line_style(ln["name"])
            line(ln["pts"], col, w); used[label] = col
        if not a.no_islands:
            for i in plan.get("islands", []):
                line(i["pts"] + i["pts"][:1], (255, 255, 0), 5); used["島"] = (255, 255, 0)
            for gd in plan.get("guards", []):
                ring(gd["x"], gd["y"], (60, 120, 255), gd.get("r", 0.9) * k); used["誘導員"] = (60, 120, 255)
        for q in plan.get("points", []):
            col, label = next(((c, l) for key, c, l in POINT_STYLES if key in q["name"]), ((255, 255, 255), q["name"]))
            ring(*q["pt"], col, 0.6 * k); used[label] = col
        if "center" in plan:
            X, Y = P(*plan["center"])
            for dx, dy in ((1, 0), (0, 1)):
                dr.line((X - 14 * dx, Y - 14 * dy, X + 14 * dx, Y + 14 * dy), fill=(0, 0, 0), width=7)
                dr.line((X - 14 * dx, Y - 14 * dy, X + 14 * dx, Y + 14 * dy), fill=(255, 255, 255), width=3)
            used["交差点の中心"] = (255, 255, 255)
    if used:                                      # 凡例
        lh = font.size + 8
        bw = max(dr.textlength(t, font=font) for t in used) + 60
        dr.rectangle((8, 8, 8 + bw, 16 + lh * len(used)), fill=(0, 0, 0))
        for n, (t, col) in enumerate(used.items()):
            y = 14 + n * lh
            dr.line((16, y + lh / 2 - 2, 52, y + lh / 2 - 2), fill=col, width=5)
            dr.text((60, y), t, fill=(255, 255, 255), font=font)
    if a.max:
        im.thumbnail((a.max, a.max))
    im.save(a.out)
    print(f"→ {a.out} {im.size}")


# ---------------------------------------------------------------- main
# ---------------------------------------------------------------- 路線図 DXF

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


def text_width(t: str, h: float) -> float:
    """MS ゴシックの文字の幅の見当（全角 = 高さ、半角 = 高さの 0.55）。"""
    return sum(h if ord(c) > 255 else h * 0.55 for c in t)


def white_box(msp, x: float, y: float, w: float, h: float, pad: float, layer: str) -> None:
    """文字の背面の白い矩形（AICAD は 0xFFFFFF の SOLID ハッチを線より上・文字より下に描く）＋枠。"""
    q = [(x - pad, y - pad), (x + w + pad, y - pad), (x + w + pad, y + h + pad), (x - pad, y + h + pad)]
    ht = msp.add_hatch(color=7, dxfattribs={"layer": layer})
    ht.rgb = (255, 255, 255)
    ht.paths.add_polyline_path(q, is_closed=True)
    msp.add_lwpolyline(q, close=True, dxfattribs={"layer": layer})


def area_points(area: dict) -> list[tuple[float, float]]:
    """道路に沿った座標（s = 道路の向きに進む m、t = 左（向きから見て）へ m）の頂点を方眼の xy に直す。
    area: {anchor: [x, y], angle: 道路の向き（度、東 0・北 90）, pts: [[s, t], ...]}"""
    a = math.radians(area.get("angle", 0.0))
    ax, ay = area["anchor"]
    ca, sa = math.cos(a), math.sin(a)
    return [(ax + s_ * ca - t * sa, ay + s_ * sa + t * ca) for s_, t in area["pts"]]


def polygon_area(pts) -> float:
    return abs(sum(x0 * y1 - x1 * y0 for (x0, y0), (x1, y1) in zip(pts, pts[1:] + pts[:1]))) / 2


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
    doc.styles.get("Standard").dxf.font = "msgothic.ttc"   # 日本語が豆腐にならないように
    msp = doc.modelspace()
    cols = {"道路の端": 7, "歩道の線": 3, "道路の線_その他": 8, "川の線": 5, "建物": 30, "道路中心線_OSM": 6,
            "AERIAL_BG": 8, "SITE": 1, "FRAME": 7, "NOTE": 7}
    for n, c in cols.items():
        doc.layers.add(n, color=c)
    # 背景の写真（107 若葉6丁目と同じ：AERIAL_BG の IMAGE、写真は DXF と同じフォルダに置き相対名で参照）
    bp = g.get("background_placement", {"x": -hw, "y": -hh, "w": 2 * hw, "h": 2 * hh})
    bg = Image.open(d / g.get("background", "background.png"))
    jpg = out.with_name(out.stem + "_航空写真薄背景.jpg")
    dim_image(bg, dim).save(jpg, quality=88)
    idef = doc.add_image_def(filename=jpg.name, size_in_pixel=bg.size)
    msp.add_image(idef, insert=(bp["x"], bp["y"]), size_in_units=(bp["w"], bp["h"]), dxfattribs={"layer": "AERIAL_BG"})
    # 交差点まわりの高解像度の写真（z21 など、別の方眼で取った背景）を上に重ねる
    for k, hd in enumerate(hires or []):
        hd = Path(hd)
        hg, hfr = load_grid(hd)
        hp = hg.get("background_placement", {"x": -hg["half_w"], "y": -hg["half_h"], "w": 2 * hg["half_w"], "h": 2 * hg["half_h"]})
        x0, y0 = fr.ll2m(*hfr.m2ll(hp["x"], hp["y"]))
        x1, y1 = fr.ll2m(*hfr.m2ll(hp["x"] + hp["w"], hp["y"] + hp["h"]))
        him = Image.open(hd / hg.get("background", "background.png"))
        hj = out.with_name(f"{out.stem}_高解像度{k + 1}.jpg")
        dim_image(him, max(dim, 0.85)).save(hj, quality=90)
        hdef = doc.add_image_def(filename=hj.name, size_in_pixel=him.size)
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
        msp.add_lwpolyline(q, close=True, dxfattribs={"layer": "AREA", "color": 1, "lineweight": 50})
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
        msp.add_circle((x, y), th * 2.2, dxfattribs={"layer": "SITE", "color": 1, "lineweight": 50})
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
        msp.add_lwpolyline(center_to_edges(pts, edges), dxfattribs={"layer": "ROUTE", "color": 5, "lineweight": 70})   # 青（範囲の赤枠と分ける）
    # 箇所名（白い背景つき）。全体の中心より東の箇所は円の左へ置き、図の端で切れないように
    mx = sum(r["x"] for r in res) / len(res) if res else 0.0
    lh = th * 1.6
    for r in res:
        w = text_width(r["name"], lh)
        lx = r["x"] + th * 2.6 if r["x"] <= mx else r["x"] - th * 2.6 - w
        ly = r["y"] + th * 2.0
        white_box(msp, lx, ly, w, lh, th * 0.3, "SITE_LABEL")
        msp.add_text(r["name"], height=lh, dxfattribs={"layer": "SITE_LABEL", "color": 1}).set_placement(
            (lx, ly), align=ezdxf.enums.TextEntityAlignment.BOTTOM_LEFT)
    if any(ar.get("marks") for ar in areas or []):
        doc.layers.add("MARK", color=3)
        doc.layers.add("MARK_LABEL", color=3)
        draw_marks(msp, areas)
        doc.layers.add("DIM_LABEL", color=1)
        draw_area_dims(msp, areas)
    if sheet is not None:
        add_route_layout(doc, g, res, sheet)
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


def add_route_layout(doc, g: dict, res: list, sh: dict) -> None:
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
    wv.frozen_layers = ["AERIAL_HI", "DIM_LABEL", "MARK_LABEL"]   # 広域は写真の濃さをそろえる（高解像度は拡大だけ）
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
        vp.frozen_layers = ["ROUTE", "SITE_LABEL", "SITE", "DIM_LABEL", "MARK_LABEL"]   # 区画線のラベルは箇所ごとの数量図にだけ   # 拡大では路線の線・箇所名・丸で区画線や範囲の赤枠を隠さない
        lay.add_lwpolyline([(312, y0), (400, y0), (400, y1), (312, y1)], close=True, dxfattribs=F)
        T(f"{r['name']} 拡大 1/{sh.get('detail_scale', 500):g}" + (f"　{cap[r['name']]}" if r["name"] in cap else ""), 312, y1 + 1.2, 2.4)
    title_block(lay, sh.get("block", {}), f"1/{sh.get('scale', 2500):g}")


def title_block(lay, b: dict, scale: str, h: float | None = None) -> None:
    """右下のタイトル枠（107 若葉6丁目と同じ線）。b: {工事名, 図面種類, 図面名, 作成日, 業者名, 図番}"""
    import ezdxf
    F = {"layer": "FRAME"}

    def T(t, x, y, hh, maxw=67.0):
        fit_text(lay, t, x, y, h or hh, maxw)

    def ln(x0, y0, x1, y1):
        lay.add_line((x0, y0), (x1, y1), dxfattribs=F)

    if h:
        # 字をそろえた版：見出しの欄を 337 まで広げ、値は欄の中で折り返す（字の幅は詰めない。2026-12-19 pdf-layout-boundary-check）
        for yy in (25, 35, 45, 55, 65, 78):          # 工事名は2行になるので 13mm
            ln(315, yy, 405, yy)
        ln(315, 15, 315, 78); ln(337, 15, 337, 78); ln(362, 25, 362, 35); ln(381, 25, 381, 35)
        cells = [("工事名", b.get("工事名", ""), 65, 404, 13), ("図面種類", b.get("図面種類", "路線図"), 55, 404),
                 ("図面名", b.get("図面名", ""), 45, 404), ("作成日", b.get("作成日", ""), 35, 404),
                 ("縮尺", scale, 25, 361), ("業者名", b.get("業者名", "有限会社 三雄建設"), 15, 404)]
        for c_ in cells:
            lab, val, y0, xr, ch = (*c_, 10)[:5]
            for x_, t_, w_ in ((316.2, lab, 20), (338.2, val, xr - 338.2)):
                ls = wrap_text(str(t_), h, w_)
                lh = h * 1.35
                top = y0 + ch / 2 + (len(ls) * lh - (lh - h)) / 2
                for k_, l_ in enumerate(ls):
                    lay.add_text(l_, height=h, dxfattribs=F).set_placement((x_, top - h - k_ * lh))
        for x_, t_ in ((363.2, "図番"), (382.2, b.get("図番", "1"))):
            lay.add_text(t_, height=h, dxfattribs=F).set_placement((x_, 30 - h / 2))
        return
    for yy in (25, 35, 45, 55, 65, 75):
        ln(315, yy, 405, yy)
    ln(315, 15, 315, 75); ln(333, 15, 333, 75); ln(360, 25, 360, 35); ln(378, 25, 378, 35)
    for lab, y in (("工事名", 70), ("図面種類", 60), ("図面名", 50), ("作成日", 40), ("縮尺", 30), ("業者名", 20)):
        T(lab, 317, y - 2, 2.4)
    T("図番", 362, 28, 2.4)
    T(b.get("工事名", ""), 335, 68, 2.2); T(b.get("図面種類", "路線図"), 335, 58, 3.0)
    T(b.get("図面名", ""), 335, 48, 2.8); T(b.get("作成日", ""), 335, 38, 2.8)
    T(scale, 337, 28, 2.8); T(b.get("図番", "1"), 383, 28, 3.0)
    T(b.get("業者名", "有限会社 三雄建設"), 335, 18, 2.8)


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


TEXT_EM = 1.4   # 書き出した PDF の字の幅は、字の高さ（大文字の高さ扱い）から見積もった幅の約 1.4 倍（2026-12-19 実測）


def text_width_drawn(t: str, h: float) -> float:
    """書き出した図（ezdxf の MS ゴシック）での字の幅の実測値：全角 ≒1.32h、半角 ≒0.67h（2026-12-19 bbox で測定）。"""
    return sum(h * 1.32 if ord(c) > 255 else h * 0.67 for c in t)


def fit_text(lay, t: str, x: float, y: float, h: float, maxw: float, al=None, layer: str = "FRAME"):
    """字の高さはそろえたまま、maxw（mm）に入らない時だけ字の幅（width factor）を詰める。"""
    import ezdxf
    e = lay.add_text(str(t), height=h, dxfattribs={"layer": layer})
    w = text_width_drawn(str(t), h)
    if w > maxw:
        e.dxf.width = round(maxw / w, 3)
    e.set_placement((x, y), align=al or ezdxf.enums.TextEntityAlignment.BOTTOM_LEFT)
    return e


def wrap_text(t: str, h: float, maxw: float) -> list[str]:
    """maxw（mm）で折り返す。行の後半に「、」「。」「）」「 」があればその後ろで切り、英数字の並び（3.8m・15.2m 等）の途中では切らない。
    「）」「、」「。」で行を始めない（行頭の禁則）。"""
    close = "）)、。"
    lines, cur = [], ""
    for ch in t:
        if text_width_drawn(cur + ch, h) <= maxw:
            cur += ch
            continue
        if ch in close and len(cur) > 1:       # 追い出し：前の1字と一緒に次の行へ
            lines.append(cur[:-1]); cur = cur[-1] + ch
            continue
        cut = max(cur.rfind(c) for c in "、。）) ")
        if cut < len(cur) // 2:            # 区切りが行の前半にしか無い：英数字の並びの手前で切る
            cut = len(cur)
            while cut > 1 and cur[cut - 1].isascii() and cur[cut - 1].isalnum() and ch.isascii() and ch.isalnum():
                cut -= 1
            cut = cut if cut > 1 else len(cur)
            lines.append(cur[:cut]); cur = cur[cut:] + ch
        else:
            lines.append(cur[:cut + 1]); cur = cur[cut + 1:].lstrip() + ch
    if cur:
        lines.append(cur)
    return lines


MARK_TABLE_WRAPPED: dict = {}   # 区画線の表で欄に収まらず折り返した字（項目名の長い行は許す）。レイアウト名 → 字のリスト


def layout_text_collisions(doc, name: str, pad: float = 0.8) -> list[str]:
    """レイアウトの字（TEXT）の外形（フォントで実測）が、罫線・枠線（LINE・LWPOLYLINE）に触れていないか調べる。
    触れている字を返す（空ならはみ出しなし）。字を縮めて逃げない前提の検査（pdf-layout-boundary-check）。"""
    import ezdxf.bbox as bb
    from shapely.geometry import LineString, box
    for st in doc.styles:
        st.dxf.font = "msgothic.ttc"
    lay = doc.layouts.get(name)
    segs = []
    for e in lay:
        t = e.dxftype()
        if t == "LINE":
            segs.append(LineString([(e.dxf.start.x, e.dxf.start.y), (e.dxf.end.x, e.dxf.end.y)]))
        elif t == "LWPOLYLINE":
            pts = [tuple(q[:2]) for q in e.get_points("xy")]
            if e.closed:
                pts.append(pts[0])
            if len(pts) >= 2:
                segs.append(LineString(pts))
    out = []
    for e in lay.query("TEXT"):
        ex = bb.extents([e], fast=False)
        if not ex.has_data:
            continue
        r = box(ex.extmin.x - pad, ex.extmin.y - pad, ex.extmax.x + pad, ex.extmax.y + pad)
        if any(sg.intersects(r) for sg in segs):
            out.append(e.dxf.text)
    return out


def add_mark_layouts(doc, g: dict, areas: list, sh: dict) -> None:
    """施工範囲ごとに A3 横のレイアウト（名前 = 箇所名）を足し、範囲の拡大と区画線の計上表を置く（2026-12-19 秋津町秋田 43）。
    左：範囲の拡大ビューポート（範囲が収まる 1/100・1/150・1/200…）、右：計上表（内訳 → 項目ごとの合計）、右下：タイトル枠。"""
    import ezdxf
    A = ezdxf.enums.TextEntityAlignment
    F = {"layer": "FRAME"}
    H = MARK_TEXT_H
    for k, ar in enumerate(areas):
        if not ar.get("marks"):
            continue
        rows = mark_quantities(ar)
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
        T(f"{ar['name']} 区画線数量", 312, 268, 6.0)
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

        # 欄の幅（mm）：字の実幅（全角 ≒1.31h・半角 ≒0.66h）から決めた
        cols = [("No.", 8.6, False), ("線種", 31.7, False), ("規格", 25.7, False), ("数量(m)", 17.0, True), ("単価番号", 19.0, True)]
        body = [[c[0] for c in cols]]
        for i, r in enumerate(mark_by_type(rows)):
            body.append([str(i + 1), r["type"] + (f"{r['count']}本" if r["dash"] else ""), mark_spec(r["item"]),
                         f"{r['qty']:.2f}", r["code"]])
        y = table(252.0, cols, body) - 6
        cols2 = [("単価番号", 19.0, False), ("項目", 66.0, False), ("数量(m)", 17.0, True)]
        body2 = [[c[0] for c in cols2]] + [[t["code"], t["item"], f"{t['qty']:.2f}"] for t in mark_totals(rows)]
        table(y, cols2, body2)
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
        w = text_width(txt, th) * TEXT_EM
        a = math.radians(ang)
        ux, uy, vx, vy = math.cos(a), math.sin(a), -math.sin(a), math.cos(a)
        cx, cy = st_to_xy(ar, [(s_, t_)])[0]
        pad = th * 0.3
        hw, hh = w / 2 + pad, th * 0.7 + pad
        out.append((txt, cx, cy, ang, [(cx + ux * i * hw + vx * j * hh, cy + uy * i * hw + vy * j * hh) for i, j in ((-1, -1), (1, -1), (1, 1), (-1, 1))]))
    return out


def draw_area_dims(msp, areas: list, paper_h: float = MARK_TEXT_H) -> None:
    """範囲ごとに展開図の延長・幅を、道路の向きに合わせた白い背景つきの文字で描く（2026-12-19 ユーザー「展開図に描かれている幅と延長位はラベルとして描こう」）。"""
    import ezdxf
    for ar in areas or []:
        if not ar.get("marks"):
            continue
        th = paper_h * mark_scale(ar) / 1000
        for txt, cx, cy, ang, q in area_dim_boxes(ar, th):
            ht = msp.add_hatch(color=7, dxfattribs={"layer": "DIM_LABEL"})
            ht.rgb = (255, 255, 255)
            ht.paths.add_polyline_path(q, is_closed=True)
            e = msp.add_text(txt, height=th, rotation=ang, dxfattribs={"layer": "DIM_LABEL", "color": 1})
            e.set_placement((cx, cy), align=ezdxf.enums.TextEntityAlignment.MIDDLE_CENTER)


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


def rect_corners(cx: float, cy: float, w: float, h: float, ang: float) -> list:
    c, s_ = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    return [(cx + dx * c - dy * s_, cy + dx * s_ + dy * c) for dx, dy in ((-w / 2, -h / 2), (w / 2, -h / 2), (w / 2, h / 2), (-w / 2, h / 2))]


def white_box_rot(msp, cx: float, cy: float, w: float, h: float, pad: float, ang: float, layer: str) -> list:
    """中心 (cx, cy)・角度 ang の白い矩形（字の背面）＋枠。返り値は四隅。"""
    c, s_ = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    hw, hh = w / 2 + pad, h / 2 + pad
    q = [(cx + dx * c - dy * s_, cy + dx * s_ + dy * c) for dx, dy in ((-hw, -hh), (hw, -hh), (hw, hh), (-hw, hh))]
    ht = msp.add_hatch(color=7, dxfattribs={"layer": layer})
    ht.rgb = (255, 255, 255)
    ht.paths.add_polyline_path(q, is_closed=True)
    msp.add_lwpolyline(q, close=True, dxfattribs={"layer": layer})
    return q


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
                msp.add_lwpolyline(xy, dxfattribs={"layer": "MARK", "color": r["color"], "lineweight": 50})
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
            pad = th * 0.25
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
                msp.add_lwpolyline(list(lead.coords), dxfattribs={"layer": "MARK_LABEL", "true_color": 0x000000})
                obst.append(lead.buffer(th * 0.1))
            white_box_rot(msp, cx, cy, tw, th, pad, ang, "MARK_LABEL")
            # 字は黒（緑は見えない。2026-12-19 ユーザー）。白黒反転の色7だと AICAD の暗い背景で白字になるので true_color で黒
            msp.add_text(lab, height=th, rotation=ang, dxfattribs={"layer": "MARK_LABEL", "true_color": 0x000000}).set_placement(
                (cx, cy), align=ezdxf.enums.TextEntityAlignment.MIDDLE_CENTER)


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
    doc = ezdxf.readfile(dxf)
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
            Frontend(RenderContext(doc), MatplotlibBackend(ax), config=cfg).draw_layout(lay, finalize=False)
            ax.set_xlim(0, pw); ax.set_ylim(0, ph); ax.set_aspect("equal")
            pdf.savefig(fig, dpi=300)
            plt.close(fig)
    tmp.replace(out)
    return names


def cmd_layout_pdf(a) -> None:
    names = layouts_to_pdf(Path(a.dxf), Path(a.out), a.layout or None)
    print(f"{len(names)} ページ（{'・'.join(names)}）→ {a.out}")


def cmd_route_dxf(a) -> None:
    sites = [parse_site(s) for s in a.site]
    sheet = json.loads(Path(a.sheet).read_text(encoding="utf-8")) if a.sheet else None
    areas = json.loads(Path(a.areas).read_text(encoding="utf-8")) if a.areas else None
    res = write_route_dxf(Path(a.grid), Path(a.out), sites, snap=a.snap, dim=a.dim, title=a.title, sheet=sheet, areas=areas,
                          hires=a.hires)
    for r in res:
        print(f"{r['name']}: ({r['x']}, {r['y']}) " + (f"交差点へ {r['moved']}m" if r["moved"] is not None else "座標のまま"))
    print(f"→ {a.out}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sp = ap.add_subparsers(dest="cmd", required=True)
    b = sp.add_parser("build"); b.add_argument("--name", required=True)
    b.add_argument("--lat", type=float, required=True); b.add_argument("--lon", type=float, required=True)
    b.add_argument("--half-w", type=float, default=100); b.add_argument("--half-h", type=float, default=70)
    b.add_argument("--res", type=float, default=0.1, help="背景の 1px の長さ（m）")
    b.add_argument("--photo", default="seamlessphoto", help="地理院の写真タイル（seamlessphoto / ort）")
    b.add_argument("--out", required=True); b.add_argument("--cache")
    i = sp.add_parser("add-image"); i.add_argument("grid"); i.add_argument("image")
    i.add_argument("--lat", type=float, required=True); i.add_argument("--lon", type=float, required=True)
    i.add_argument("--zoom", type=float, required=True, help="Google マップの URL の z")
    i.add_argument("--dpr", type=float, default=1.0, help="画像 px / 画面 px")
    i.add_argument("--mask", action="append", help="隠す範囲 x0,y0,x1,y1（画像 px）。google で操作部品をまとめて隠す")
    i.add_argument("--search", type=float, default=15.0, help="見当からずらしてよい距離（m）")
    i.add_argument("--min-cc", type=float, default=0.3)
    i.add_argument("--shift", type=float, nargs=2, metavar=("DX", "DY"),
                   help="突き合わせの後に、方眼で東へ DX・北へ DY（m）ずらす。地理院の写真の目印（橋の両端・交差点の角）に合わせる時に使う")
    i.add_argument("--motion", choices=ECC_MOTIONS + ("none",), default="translation",
                   help="突き合わせで許す動き。北が真上の地図写真は translation（既定）")
    i.add_argument("--source", default=f"©{datetime.date.today().year} Google")
    rb = sp.add_parser("rebuild-bg", help="背景を地理院の写真＋選んだ画像だけで作り直す（重ね位置は grid.json のまま）")
    rb.add_argument("grid")
    rb.add_argument("--layer", action="append",
                    help="下から順に貼る画像: 番号[,feather=m][,inpaint=x0:y0:x1:y1][,mask=google]（番号は grid.json の images）")
    rb.add_argument("--offset", type=int, nargs=2, metavar=("I", "J"), help="画像 I と J のずれを測るだけ")
    rb.add_argument("--offset-shift", type=float, nargs=2, metavar=("DX", "DY"), help="--offset の I をずらして測る（m）")
    rb.add_argument("--no-backup", action="store_true")
    fg = sp.add_parser("fetch-google", help="仮想 4K 1発スクショ＋基盤地図情報エッジ自動補正で背景を Google 高解像度に置き換える（API 不要）")
    fg.add_argument("grid")
    fg.add_argument("--zoom", type=float, default=20.0, help="Google マップの z（20=約480×270m/12.6cm, 21=約240×135m/6.3cm）")
    fg.add_argument("--width", type=int, default=3840); fg.add_argument("--height", type=int, default=2160)
    fg.add_argument("--res", type=float, help="出力背景の m/px（省略時は取得解像度そのまま）")
    fg.add_argument("--max-shift", type=float, default=5.0, help="基盤地図情報への自動補正の最大探索幅（m、0で補正なし）")
    fg.add_argument("--wait", type=float, default=7.0, help="地図タイル読込待ち秒数")
    fg.add_argument("--channel", default="chrome", help="Playwright のブラウザチャネル（chrome / msedge）")
    fg.add_argument("--save-raw", action="store_true", help="元の 4K スクショを google_4k_raw.png として残す")
    fg.add_argument("--no-backup", action="store_true")
    p = sp.add_parser("import-px"); p.add_argument("grid"); p.add_argument("src"); p.add_argument("out")
    p.add_argument("--origin", type=float, nargs=2, required=True, help="写真の左上の z18 世界 px")
    u = sp.add_parser("push"); u.add_argument("grid"); u.add_argument("plan")
    u.add_argument("--opacity", type=float, default=1.0); u.add_argument("--view", help="寄せる: 「倍率 ox oy」(画面の値。例 25 1075 100)"); u.add_argument("--capture")
    l = sp.add_parser("pull"); l.add_argument("out"); l.add_argument("--plan", help="名前を引き継ぐ元の配置表")
    x = sp.add_parser("pptx"); x.add_argument("grid"); x.add_argument("plan"); x.add_argument("out")
    x.add_argument("--name", default="plan"); x.add_argument("--title")
    x.add_argument("--window", type=float, nargs=4, help="x0 y0 x1 y1（m）"); x.add_argument("--margin", type=float, default=20)
    x.add_argument("--parts", help="部品の画像のフォルダ（誘導員.png・看板）"); x.add_argument("--guard-mm", type=float, default=10)
    sh = sp.add_parser("sheet", help="ページの並びを書いた JSON から規制図の pptx を作る"); sh.add_argument("spec")
    sh.add_argument("--editable", action="store_true", help="島・範囲を Google スライドで頂点を動かせる多角形で描く編集用（<out>_編集用.pptx）")
    ps = sp.add_parser("pull-slides", help="Google スライドで直した編集用 pptx の頂点を配置表に書き戻す")
    ps.add_argument("pptx"); ps.add_argument("spec")
    bs = sp.add_parser("bg-to-slide", help="できている pptx の航空写真をスライドの背景に移す（Google スライドで島を選べるように）")
    bs.add_argument("pptx"); bs.add_argument("--out")
    s = sp.add_parser("islands", help="現場の基準（site.json）から島・誘導員・基準線の配置表を作る")
    s.add_argument("site"); s.add_argument("out")
    o = sp.add_parser("opposite", help="片側交互の反対車線の回の site.json を作る（closure の向きを逆に）")
    o.add_argument("site"); o.add_argument("out")
    ss = sp.add_parser("share-signs", help="回ごとの plan の看板（停止位置以外）を遠い方にそろえる")
    ss.add_argument("plans", nargs="+")
    v = sp.add_parser("preview"); v.add_argument("grid"); v.add_argument("out"); v.add_argument("--plan")
    v.add_argument("--layers", help="描くレイヤ（カンマ区切り）"); v.add_argument("--window", type=float, nargs=4)
    v.add_argument("--max", type=int, default=2000)
    v.add_argument("--scale", type=float, default=10, help="出す絵の 1m の px")
    v.add_argument("--dim", type=float, default=0.6, help="写真の明るさ（1 = そのまま）")
    v.add_argument("--no-islands", action="store_true", help="島と誘導員を描かない（基準線だけ確かめる）")
    rd = sp.add_parser("route-dxf", help="方眼から広域の路線図 DXF（基盤地図・OSM の線＋薄い航空写真＋施工箇所）を書く")
    rd.add_argument("grid"); rd.add_argument("out")
    rd.add_argument("--site", action="append", default=[], help="名前:緯度,経度（何度でも）")
    rd.add_argument("--snap", type=float, default=40.0, help="この m 以内の OSM の交差点へ施工箇所を合わせる（0 で合わせない）")
    rd.add_argument("--dim", type=float, default=0.55, help="写真の濃さ（1 = そのまま、0 = 真っ白）")
    rd.add_argument("--title")
    rd.add_argument("--hires", action="append", default=[], help="交差点まわりの高解像度の背景を持つ方眼（fetch-google --zoom 21 済み）。何度でも")
    rd.add_argument("--areas", help="施工範囲の JSON [{name, anchor:[x,y], angle, pts:[[s,t],...]}]（展開図の図形を道路に沿った座標で）")
    rd.add_argument("--sheet", help="Layout1（A3）の中身を書いた JSON（title・rows・notes・block・scale）。無ければモデル空間に枠・注記")
    lp = sp.add_parser("layout-pdf", help="DXF の紙のレイアウトを1枚ずつ A3 横の PDF ページに（図形のまま）")
    lp.add_argument("dxf"); lp.add_argument("out")
    lp.add_argument("--layout", action="append", help="出すレイアウト名（何度でも。省略で Model 以外すべて）")
    a = ap.parse_args()
    {"route-dxf": cmd_route_dxf, "layout-pdf": cmd_layout_pdf, "build": cmd_build, "add-image": cmd_add_image, "import-px": cmd_import_px,
     "push": cmd_push, "pull": cmd_pull, "islands": cmd_islands, "pptx": cmd_pptx, "sheet": cmd_sheet, "bg-to-slide": cmd_bg_to_slide, "pull-slides": cmd_pull_slides, "preview": cmd_preview,
     "rebuild-bg": cmd_rebuild_bg, "fetch-google": cmd_fetch_google, "opposite": cmd_opposite,
     "share-signs": cmd_share_signs}[a.cmd](a)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8"); sys.stderr.reconfigure(encoding="utf-8")
    main()
