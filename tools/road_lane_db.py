#!/usr/bin/env python3
"""道路空間データベース（5m ピッチ・WGS84 lat/lon 基準）の構築・照会・平面図マッピング。

工事が変わっても不変な「道路の幾何構造（幅員・車線数・ゼブラ境目・横断歩道・信号・要SVフラグ）」を
SQLite（既定: I:/マイドライブ/工事書類台帳/road_lanes.sqlite）に蓄積し、
verified（人間確定）区間を保護しながら補正・再利用できるようにする。
"""
from __future__ import annotations

import argparse
import datetime
import json
import math
import sqlite3
import sys
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
import kiseizu_grid as kg

DEFAULT_DB = Path(r"I:\マイドライブ\工事書類台帳\road_lanes.sqlite")

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS branches (
    branch_id   TEXT PRIMARY KEY,
    site_name   TEXT NOT NULL,
    branch_name TEXT NOT NULL,
    origin_lat  REAL NOT NULL,
    origin_lon  REAL NOT NULL,
    length_m    REAL NOT NULL,
    updated_at  TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS segments (
    segment_id    TEXT PRIMARY KEY,
    branch_id     TEXT NOT NULL REFERENCES branches(branch_id),
    s0_m          REAL NOT NULL,
    s1_m          REAL NOT NULL,
    coords_latlon TEXT NOT NULL,
    mid_lat       REAL NOT NULL,
    mid_lon       REAL NOT NULL,
    width_m       REAL,
    lanes         INTEGER,
    feature       TEXT NOT NULL DEFAULT 'none',
    arrows        TEXT NOT NULL DEFAULT '',
    has_signal    INTEGER NOT NULL DEFAULT 0,
    status        TEXT NOT NULL DEFAULT 'estimated',
    source        TEXT NOT NULL DEFAULT '',
    note          TEXT NOT NULL DEFAULT '',
    updated_at    TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_segments_branch ON segments(branch_id, s0_m);
CREATE INDEX IF NOT EXISTS idx_segments_latlon ON segments(mid_lat, mid_lon);
"""


def now_iso() -> str:
    return datetime.datetime.now().strftime("%Y-%m-%dT%H:%M:%S")


def open_db(db_path: Path | str) -> sqlite3.Connection:
    p = Path(db_path)
    p.parent.mkdir(parents=True, exist_ok=True)
    con = sqlite3.connect(str(p))
    con.row_factory = sqlite3.Row
    con.executescript(SCHEMA_SQL)
    return con


def upsert_branch(con: sqlite3.Connection, branch_id: str, site_name: str, branch_name: str,
                  origin_lat: float, origin_lon: float, length_m: float) -> None:
    con.execute(
        """INSERT INTO branches (branch_id, site_name, branch_name, origin_lat, origin_lon, length_m, updated_at)
           VALUES (?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(branch_id) DO UPDATE SET
             site_name=excluded.site_name, branch_name=excluded.branch_name,
             origin_lat=excluded.origin_lat, origin_lon=excluded.origin_lon,
             length_m=excluded.length_m, updated_at=excluded.updated_at""",
        (branch_id, site_name, branch_name, origin_lat, origin_lon, round(length_m, 2), now_iso()),
    )


def upsert_segment(con: sqlite3.Connection, seg: dict, force: bool = False) -> str:
    """1区間を upsert する。既存の status が 'verified' の場合は force=True でない限り保護して 'skipped' を返す。"""
    sid = seg["segment_id"]
    cur = con.execute("SELECT status FROM segments WHERE segment_id = ?", (sid,)).fetchone()
    if cur and cur["status"] == "verified" and not force:
        return "skipped"
    coords = seg["coords_latlon"]
    mid = coords[len(coords) // 2]
    con.execute(
        """INSERT INTO segments (
               segment_id, branch_id, s0_m, s1_m, coords_latlon, mid_lat, mid_lon,
               width_m, lanes, feature, arrows, has_signal, status, source, note, updated_at
           ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(segment_id) DO UPDATE SET
               branch_id=excluded.branch_id, s0_m=excluded.s0_m, s1_m=excluded.s1_m,
               coords_latlon=excluded.coords_latlon, mid_lat=excluded.mid_lat, mid_lon=excluded.mid_lon,
               width_m=excluded.width_m, lanes=excluded.lanes, feature=excluded.feature,
               arrows=excluded.arrows, has_signal=excluded.has_signal, status=excluded.status,
               source=excluded.source, note=excluded.note, updated_at=excluded.updated_at""",
        (
            sid, seg["branch_id"], float(seg["s0_m"]), float(seg["s1_m"]),
            json.dumps(coords, ensure_ascii=False), float(mid[0]), float(mid[1]),
            seg.get("width_m"), seg.get("lanes"), seg.get("feature", "none"),
            seg.get("arrows", ""), int(seg.get("has_signal", 0)),
            seg.get("status", "estimated"), seg.get("source", ""), seg.get("note", ""), now_iso(),
        ),
    )
    return "updated" if cur else "inserted"


def query_radius(con: sqlite3.Connection, lat: float, lon: float, radius_m: float = 150.0) -> list[dict]:
    """(lat, lon) から半径 radius_m 以内にある全 5m 区間を返す。"""
    dlat = radius_m / 111320.0
    dlon = radius_m / (111320.0 * max(0.1, math.cos(math.radians(lat))))
    rows = con.execute(
        """SELECT s.*, b.site_name, b.branch_name
           FROM segments s JOIN branches b ON s.branch_id = b.branch_id
           WHERE s.mid_lat BETWEEN ? AND ? AND s.mid_lon BETWEEN ? AND ?
           ORDER BY s.branch_id, s.s0_m""",
        (lat - dlat, lat + dlat, lon - dlon, lon + dlon),
    ).fetchall()
    fr = kg.Frame(lat, lon)
    out = []
    for r in rows:
        mx, my = fr.ll2m(r["mid_lat"], r["mid_lon"])
        if math.hypot(mx, my) <= radius_m:
            d = dict(r)
            d["coords_latlon"] = json.loads(d["coords_latlon"])
            out.append(d)
    return out


def verify_segment(con: sqlite3.Connection, segment_id: str, lanes: int | None = None,
                   feature: str | None = None, arrows: str | None = None,
                   has_signal: int | None = None, note: str | None = None) -> bool:
    row = con.execute("SELECT * FROM segments WHERE segment_id = ?", (segment_id,)).fetchone()
    if not row:
        return False
    con.execute(
        """UPDATE segments SET
             lanes = COALESCE(?, lanes),
             feature = COALESCE(?, feature),
             arrows = COALESCE(?, arrows),
             has_signal = COALESCE(?, has_signal),
             note = COALESCE(?, note),
             status = 'verified',
             source = 'human_verified',
             updated_at = ?
           WHERE segment_id = ?""",
        (lanes, feature, arrows, has_signal, note, now_iso(), segment_id),
    )
    return True


def _ray_dist(origin, direction, geom, max_d: float = 18.0) -> float | None:
    from shapely.geometry import LineString, Point
    ray = LineString([origin, (origin[0] + direction[0] * max_d, origin[1] + direction[1] * max_d)])
    inter = ray.intersection(geom)
    if inter.is_empty:
        return None
    pts = []
    def collect(g):
        if g.geom_type == "Point":
            pts.append(g)
        elif g.geom_type == "LineString":
            pts.extend([Point(g.coords[0]), Point(g.coords[-1])])
        elif hasattr(g, "geoms"):
            for s in g.geoms:
                collect(s)
    collect(inter)
    op = Point(origin)
    ds = [op.distance(p) for p in pts if op.distance(p) > 0.5]
    return min(ds) if ds else None


def extract_5m_strips_from_grid(grid_dir: Path, site_name: str, site_key: str,
                                center_xy: tuple[float, float] = (0.0, 0.0),
                                max_len: float = 85.0,
                                img_override: tuple[np.ndarray, float, float, float, float] | None = None,
                                custom_branches: list[tuple[str, list[tuple[float, float]], float]] | None = None
                                ) -> tuple[dict, list[tuple[str, np.ndarray, float, float]]]:
    """grid_dir の背景画像＋grid.dxf（または custom_branches）から 5m ピッチ区間メタ（lat/lon 付き）と
    連続展開帯画像を生成する。"""
    import ezdxf
    from shapely.geometry import LineString, Point
    from shapely.ops import unary_union

    g, fr = kg.load_grid(grid_dir)
    if img_override is not None:
        img_arr, x_left, x_right, y_bottom, y_top = img_override
    else:
        img_arr = np.asarray(Image.open(grid_dir / g["background"]).convert("RGB"))
        hw, hh = g["half_w"], g["half_h"]
        x_left, x_right, y_bottom, y_top = -hw, hw, -hh, hh
    H, W = img_arr.shape[:2]

    cw_bounds = None
    osm_lines = []
    dxf_path = grid_dir / "grid.dxf"
    if dxf_path.exists():
        doc = ezdxf.readfile(dxf_path)
        rd_edg, rd_sw = [], []
        for e in doc.modelspace().query("LWPOLYLINE"):
            pts = [(x, y) for x, y, *_ in e.get_points()]
            if len(pts) < 2:
                continue
            ls = LineString(pts)
            lay = e.dxf.layer
            if lay == "道路中心線_OSM":
                osm_lines.append(ls)
            elif lay == "道路の端":
                rd_edg.append(ls)
            elif lay == "歩道の線":
                rd_sw.append(ls)
        if rd_edg or rd_sw:
            cw_bounds = unary_union(rd_edg + rd_sw)

    branches: list[tuple[str, LineString, float]] = []
    if custom_branches:
        for bname, pts, half_w in custom_branches:
            branches.append((bname, LineString(pts), half_w))
    else:
        ic = Point(center_xy)
        near = sorted([(ls, ls.distance(ic)) for ls in osm_lines if ls.length >= 25.0], key=lambda x: -x[0].length)
        main_lines = [ls for ls, d in near if d < 18.0 and ls.length > 50.0][:4]
        for ls in main_lines:
            s_proj = ls.project(ic)
            for s_end in (min(ls.length, s_proj + max_len), max(0.0, s_proj - max_len)):
                if abs(s_end - s_proj) < 20.0:
                    continue
                pts = [ls.interpolate(s) for s in np.linspace(s_proj, s_end, 181)]
                arm = LineString([(p.x, p.y) for p in pts])
                p_ref = arm.interpolate(min(30.0, arm.length))
                ang = math.degrees(math.atan2(p_ref.y - ic.y, p_ref.x - ic.x))
                if -45 <= ang < 45:
                    nm = "東枝"
                elif 45 <= ang < 135:
                    nm = "北枝"
                elif ang >= 135 or ang < -135:
                    nm = "西枝"
                else:
                    nm = "南枝"
                if all(b[0] != nm for b in branches):
                    branches.append((nm, arm, 7.5))
        # Optional side residential road
        side_cands = [(ls, d) for ls, d in near if 25.0 < d < 80.0 and 35.0 < ls.length < 135.0]
        if side_cands:
            ls_c = sorted(side_cands, key=lambda x: x[1])[0][0]
            pts = [ls_c.interpolate(s) for s in np.linspace(0.0, min(ls_c.length, 70.0), 141)]
            branches.append(("脇市道", LineString([(p.x, p.y) for p in pts]), 4.5))

    order = {"北枝": 0, "南枝": 1, "東枝": 2, "西枝": 3, "橋上(南東)": 1, "脇市道": 9}
    branches.sort(key=lambda x: order.get(x[0], 5))

    payload = {
        "site_key": site_key, "site_name": site_name,
        "origin_lat": g["lat0"], "origin_lon": g["lon0"],
        "branches": [],
    }
    strips_vis = []
    for bname, arm, half_w in branches:
        L = arm.length
        s_grid = np.linspace(0, L, int(L / 0.12) + 1)
        t_grid = np.linspace(-half_w, half_w, int(2 * half_w / 0.10) + 1)
        WX = np.zeros((len(s_grid), len(t_grid)))
        WY = np.zeros((len(s_grid), len(t_grid)))
        for i, sv in enumerate(s_grid):
            p = arm.interpolate(sv)
            p0 = arm.interpolate(max(0.0, sv - 1.0))
            p1 = arm.interpolate(min(L, sv + 1.0))
            dx, dy = p1.x - p0.x, p1.y - p0.y
            nm = math.hypot(dx, dy) or 1.0
            nx, ny = -dy / nm, dx / nm
            WX[i, :] = p.x + t_grid * nx
            WY[i, :] = p.y + t_grid * ny
        cols = np.clip(((WX - x_left) / (x_right - x_left) * (W - 1)).astype(int), 0, W - 1)
        rows = np.clip(((y_top - WY) / (y_top - y_bottom) * (H - 1)).astype(int), 0, H - 1)
        strip = img_arr[rows, cols]
        strips_vis.append((bname, strip, half_w, L))

        bid = f"{site_key}:{bname}"
        segs = []
        for s0 in range(0, int(L), 5):
            s1 = min(L, s0 + 5.0)
            if s1 - s0 < 2.5:
                continue
            sm = 0.5 * (s0 + s1)
            p = arm.interpolate(sm)
            p0 = arm.interpolate(max(0.0, sm - 1.0))
            p1 = arm.interpolate(min(L, sm + 1.0))
            dx, dy = p1.x - p0.x, p1.y - p0.y
            nm = math.hypot(dx, dy) or 1.0
            nx, ny = -dy / nm, dx / nm
            w = None
            if cw_bounds is not None:
                dl = _ray_dist((p.x, p.y), (nx, ny), cw_bounds, 16.0)
                dr = _ray_dist((p.x, p.y), (-nx, -ny), cw_bounds, 16.0)
                if dl and dr and max(dl, dr) <= min(dl, dr) * 2.5 + 2.5:
                    w = round(dl + dr, 1)
            coords_ll = []
            for sv in np.linspace(s0, s1, 4):
                pp = arm.interpolate(sv)
                la, lo = fr.m2ll(pp.x, pp.y)
                coords_ll.append([round(la, 7), round(lo, 7)])
            segs.append({
                "segment_id": f"{bid}:{s0:04d}",
                "branch_id": bid,
                "s0_m": float(s0), "s1_m": round(float(s1), 1),
                "coords_latlon": coords_ll,
                "width_m": w, "lanes": None, "feature": "none",
                "arrows": "", "has_signal": 0, "status": "estimated",
                "source": "google_4k_vlm", "note": "",
            })
        payload["branches"].append({"branch_id": bid, "branch_name": bname, "length_m": round(L, 1), "segments": segs})
    return payload, strips_vis


STYLE_MAP = {
    "5車線":           ("#b00020", 7.0),
    "4車線":           ("#e53935", 6.5),
    "3車線":           ("#ff5722", 6.0),
    "ゼブラ境目":      ("#ff9800", 5.8),
    "2車線":           ("#ffd60a", 5.2),
    "レーンなし市道":  ("#00d4ff", 4.5),
    "横断歩道":        ("#ffffff", 6.0),
    "交差点":          ("#bf5af2", 6.0),
    "要SV確認":        ("#ff2d95", 5.2),
}


def segment_style_key(seg: dict) -> str:
    if seg.get("status") == "needs_sv":
        return "要SV確認"
    feat = seg.get("feature", "none")
    if feat == "intersection":
        return "交差点"
    if feat == "crosswalk":
        return "横断歩道"
    if feat == "zebra_taper":
        return "ゼブラ境目"
    lanes = seg.get("lanes")
    if lanes is None:
        return "要SV確認"
    if lanes >= 5:
        return "5車線"
    if lanes == 4:
        return "4車線"
    if lanes == 3:
        return "3車線"
    if lanes == 2:
        return "2車線"
    return "レーンなし市道"


def cmd_stats(a) -> None:
    con = open_db(a.db)
    b_cnt = con.execute("SELECT COUNT(*) FROM branches").fetchone()[0]
    s_cnt = con.execute("SELECT COUNT(*) FROM segments").fetchone()[0]
    print(f"DB: {a.db}  branches={b_cnt}, segments(5m)={s_cnt}")
    for r in con.execute(
        """SELECT b.site_name, COUNT(DISTINCT b.branch_id) AS nb, COUNT(s.segment_id) AS ns,
                  SUM(CASE WHEN s.status='verified' THEN 1 ELSE 0 END) AS nv,
                  SUM(CASE WHEN s.status='needs_sv' THEN 1 ELSE 0 END) AS nsv
           FROM branches b LEFT JOIN segments s ON b.branch_id = s.branch_id
           GROUP BY b.site_name ORDER BY b.site_name"""
    ):
        print(f"  {r['site_name']}: {r['nb']}枝 / {r['ns']}区間 (verified={r['nv']}, needs_sv={r['nsv']})")


def cmd_query(a) -> None:
    con = open_db(a.db)
    rows = query_radius(con, a.lat, a.lon, a.radius)
    print(f"Found {len(rows)} segments within {a.radius:.0f}m of ({a.lat:.5f}, {a.lon:.5f})")
    for r in rows[:30]:
        print(f"  {r['segment_id']} w={r['width_m']}m lanes={r['lanes']} feat={r['feature']} sig={r['has_signal']} [{r['status']}]")


def cmd_verify(a) -> None:
    con = open_db(a.db)
    ok = verify_segment(con, a.segment_id, lanes=a.lanes, feature=a.feature,
                        arrows=a.arrows, has_signal=a.signal, note=a.note)
    con.commit()
    print("verified:" if ok else "not found:", a.segment_id)


def main() -> None:
    ap = argparse.ArgumentParser(description="5m ピッチ道路空間データベース")
    sp = ap.add_subparsers(dest="cmd", required=True)
    p_st = sp.add_parser("stats", help="DB の登録状況を表示")
    p_st.add_argument("--db", default=str(DEFAULT_DB))
    p_q = sp.add_parser("query", help="指定緯度経度の周辺 5m 区間を照会")
    p_q.add_argument("--db", default=str(DEFAULT_DB))
    p_q.add_argument("--lat", type=float, required=True); p_q.add_argument("--lon", type=float, required=True)
    p_q.add_argument("--radius", type=float, default=150.0)
    p_v = sp.add_parser("verify", help="5m 区間を人間確定（verified）に更新")
    p_v.add_argument("segment_id"); p_v.add_argument("--db", default=str(DEFAULT_DB))
    p_v.add_argument("--lanes", type=int); p_v.add_argument("--feature"); p_v.add_argument("--arrows")
    p_v.add_argument("--signal", type=int, choices=[0, 1]); p_v.add_argument("--note")
    a = ap.parse_args()
    {"stats": cmd_stats, "query": cmd_query, "verify": cmd_verify}[a.cmd](a)


if __name__ == "__main__":
    sys.stdout.reconfigure(encoding="utf-8"); sys.stderr.reconfigure(encoding="utf-8")
    main()
