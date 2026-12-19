import itertools
import json
import math

import ezdxf
import pytest

import kiseizu_grid as K

HW, HH, M = 100.0, 70.0, 5.0
LIM_X, LIM_Y = HW + M, HH + M

# 線の始点・終点の置き場所（範囲の中 / 縁の上 / 外の4方向）
PLACES = {
    "中": (10.0, -20.0),
    "縁": (LIM_X, 0.0),
    "東の外": (3000.0, 5.0),
    "西の外": (-3000.0, -5.0),
    "北の外": (5.0, 3000.0),
    "南の外": (-5.0, -3000.0),
}


def inside(p, eps=1e-6):
    return abs(p[0]) <= LIM_X + eps and abs(p[1]) <= LIM_Y + eps


@pytest.mark.parametrize("a,b", list(itertools.product(PLACES, PLACES)))
def test_切った線は必ず範囲内に収まる(a, b):
    pts = [PLACES[a], PLACES[b]]
    runs = K.clip_polyline(pts, HW, HH)
    for run in runs:
        assert len(run) >= 2
        assert all(inside(p) for p in run), (a, b, run)


@pytest.mark.parametrize("a", ["中"])
@pytest.mark.parametrize("b", list(PLACES))
def test_中から出る線は中の端を残す(a, b):
    if a == b:
        pytest.skip("同じ点は線にならない")
    runs = K.clip_polyline([PLACES[a], PLACES[b]], HW, HH)
    assert len(runs) == 1
    assert runs[0][0] == pytest.approx(PLACES[a])


def test_範囲内だけの線はそのまま():
    pts = [(0.0, 0.0), (10.0, 5.0), (20.0, -3.0)]
    assert K.clip_polyline(pts, HW, HH) == [pts]


def test_範囲外だけの線は消える():
    assert K.clip_polyline([(500.0, 500.0), (900.0, 500.0)], HW, HH) == []


def test_出て戻る線は二本に分かれる():
    runs = K.clip_polyline([(0.0, 0.0), (500.0, 0.0), (500.0, 10.0), (0.0, 10.0)], HW, HH)
    assert len(runs) == 2
    assert runs[0][0] == pytest.approx((0.0, 0.0))
    assert runs[1][-1] == pytest.approx((0.0, 10.0))


def test_外を横切る線は縁から縁():
    runs = K.clip_polyline([(-3000.0, 0.0), (3000.0, 0.0)], HW, HH)
    assert runs == [[pytest.approx((-LIM_X, 0.0)), pytest.approx((LIM_X, 0.0))]]


def test_点が1つでは線にならない():
    assert K.clip_polyline([(0.0, 0.0)], HW, HH) == []


def test_図面の線を切り直す(tmp_path):
    doc = ezdxf.new("R2010")
    msp = doc.modelspace()
    msp.add_lwpolyline([(0, 0), (5000, 0)], dxfattribs={"layer": "川の線"})
    msp.add_lwpolyline([(0, 0), (10, 10)], dxfattribs={"layer": "道路の端"})
    msp.add_lwpolyline([(900, 900), (950, 900)], dxfattribs={"layer": "川の線"})
    msp.add_line((-HW, -HH), (-HW, HH), dxfattribs={"layer": "方眼"})
    f = tmp_path / "grid.dxf"
    doc.saveas(f)

    assert K.clip_dxf(f, HW, HH) == 2

    m2 = ezdxf.readfile(f).modelspace()
    polys = list(m2.query("LWPOLYLINE"))
    assert len(polys) == 2
    for e in polys:
        assert all(inside((x, y)) for x, y, *_ in e.get_points())
    assert {e.dxf.layer for e in polys} == {"川の線", "道路の端"}
    assert len(list(m2.query("LINE"))) == 1
    assert K.clip_dxf(f, HW, HH) == 0, "2回目は何も変えない"


@pytest.mark.parametrize("x,y", list(itertools.product([-100.0, 0.0, 37.5], [-70.0, 0.0, 12.25])))
def test_メートルと緯度経度は往復で戻る(x, y):
    fr = K.Frame(33.0, 130.7)
    lat, lon = fr.m2ll(x, y)
    assert fr.ll2m(lat, lon) == pytest.approx((x, y), abs=1e-6)


# ---------------------------------------------------------------- 寸法で決める島
DIRS = [0.0, 90.0, 180.0, 270.0, 15.7, 193.9, -88.3, 99.4]      # 道路の向き（東西南北と、斜めの道路）
OFFSETS = [0.0, 0.2, -2.96]
LANES_IN = [[5.4], [3.3, 3.3], [2.8, 3.7, 3.0]]
CENTER = (3.0, -29.0)


def side(d, off=0.0, lanes=(3.3, 3.3), stop=21.0):
    return K.Side("北側", CENTER, {"dir": d, "offset": off, "stop": stop, "in": list(lanes), "out": [3.6]})


def local(sd, p):
    dx, dy = p[0] - CENTER[0], p[1] - CENTER[1]
    return dx * sd.u[0] + dy * sd.u[1], dx * sd.n[0] + dy * sd.n[1] - sd.offset


@pytest.mark.parametrize("d,off,lanes", list(itertools.product(DIRS, OFFSETS, LANES_IN)))
def test_点は道路の向きと横の位置で決まる(d, off, lanes):
    sd = side(d, off, lanes)
    for s, S in [(["中心", 0], 0.0), (["停止線", 0], 21.0), (["停止線", 12.5], 33.5), (["停止線", -4], 17.0)]:
        for t, T in [("中央線", 0.0), ("車道端", sum(lanes)), ("外側の車道端", -3.6), (["車道端", -1.0], sum(lanes) - 1)]:
            assert local(sd, sd.at(s, t)) == pytest.approx((S, T))


@pytest.mark.parametrize("d", DIRS)
def test_流入側は外へ向かう向きの右手(d):
    sd = side(d)
    x, y = sd.at(["停止線", 0], "車道端")
    cx, cy = sd.at(["停止線", 0], "中央線")
    ux, uy = sd.u
    assert ux * (y - cy) - uy * (x - cx) < 0, "左側通行: 入ってくる車は外向きの右側"


def test_交差点北側の流入側は東():
    sd = side(90.0)
    assert sd.at(["停止線", 0], "車道端")[0] > sd.at(["停止線", 0], "中央線")[0]


@pytest.mark.parametrize("lanes", LANES_IN)
def test_車線境の位置(lanes):
    sd = side(0.0, 0.0, lanes)
    for k in range(1, len(lanes)):
        assert sd.t_of(f"車線境{k}") == pytest.approx(sum(lanes[:k]))
    with pytest.raises(ValueError):
        sd.t_of(f"車線境{len(lanes)}")


def _lane_cases():
    for d, off, lanes in itertools.product(DIRS, OFFSETS, LANES_IN):
        n = len(lanes)
        for a in range(1, n + 1):
            for b in range(a, n + 1):
                for d0, d1 in [(0.0, 12.0), (1.0, 14.0)]:
                    yield d, off, lanes, list(range(a, b + 1)), d0, d1


@pytest.mark.parametrize("d,off,lanes,pick,d0,d1", list(_lane_cases()))
def test_小さい島は停止線から道路に沿って伸びる台形(d, off, lanes, pick, d0, d1):
    site = {"center": list(CENTER),
            "sides": {"X": {"dir": d, "offset": off, "stop": 21.0, "in": lanes, "out": [3.6]}},
            "islands": [{"name": "島", "side": "X", "lanes": pick, "from": ["停止線", d0], "to": ["停止線", d1],
                         "far": [["中央線", 1.0], ["車道端", -1.0]]}]}
    sd = K.Side("X", CENTER, site["sides"]["X"])
    p = K.site_plan(site)["islands"][0]["pts"]
    (s0a, t0a), (s0b, t0b), (s1b, t1b), (s1a, t1a) = (local(sd, q) for q in p)
    # 停止線の側の辺は道路と直角（どの向きの道路でも）
    assert s0a == pytest.approx(21.0 + d0, abs=1e-3) and s0b == pytest.approx(21.0 + d0, abs=1e-3)
    # 車が来る側の辺は、道路に沿って外へ
    assert s1a == pytest.approx(21.0 + d1, abs=1e-3) and s1b == pytest.approx(21.0 + d1, abs=1e-3)
    # 停止線の側は、選んだ車線の幅いっぱい
    assert (t0a, t0b) == pytest.approx((sum(lanes[:pick[0] - 1]), sum(lanes[:pick[-1]])), abs=1e-3)
    assert (t1a, t1b) == pytest.approx((1.0, sum(lanes) - 1.0), abs=1e-3)


@pytest.mark.parametrize("bad", [
    {"lanes": [3], "from": ["停止線", 0], "to": ["停止線", 10]},
    {"lanes": [0], "from": ["停止線", 0], "to": ["停止線", 10]},
    {"lanes": [1], "from": ["停止線", 10], "to": ["停止線", 10]},
    {"lanes": [1], "from": ["停止線", 10], "to": ["停止線", 2]},
    {"lanes": [1], "from": ["横断歩道", 0], "to": ["停止線", 10]},
    {"near": ["車線境5", "車道端"], "from": ["停止線", 0], "to": ["停止線", 10]},
])
def test_決め方の誤りは理由つきで断る(bad):
    site = {"center": list(CENTER), "sides": {"X": {"dir": 0, "stop": 20, "in": [3.0, 3.0], "out": [3.0]}},
            "islands": [dict(name="島", side="X", **bad)]}
    with pytest.raises(ValueError):
        K.site_plan(site)


@pytest.mark.parametrize("f,d,expect", [(0, 0, (0.0, 0.0)), (1, 0, (0.0, -10.0)), (0.5, 0, (0.0, -5.0)), (0.5, 2, (-2.0, -5.0))])
def test_基準線の上の点(f, d, expect):
    site = {"center": [0, 0], "sides": {}, "lines": {"J": [[0, 0], [0, -10]]}}
    assert K.site_point(site, {}, {"on": "J", "f": f, "d": d}) == pytest.approx(expect)


def test_配置表に基準線が出る():
    site = {"center": list(CENTER), "sides": {"西側": {"dir": 193.9, "offset": -2.96, "stop": 20.9, "in": [3.3, 3.3], "out": [3.6]}},
            "guards": [{"name": "西側", "side": "西側", "s": ["停止線", 5], "t": ["車線境1", 1.6]}]}
    plan = K.site_plan(site)
    names = {ln["name"] for ln in plan["lines"]}
    assert {"西側_中央線", "西側_車道端", "西側_外側の車道端", "西側_停止線", "西側_車線境1"} <= names
    sd = K.Side("西側", CENTER, site["sides"]["西側"])
    g = plan["guards"][0]
    assert local(sd, (g["x"], g["y"])) == pytest.approx((25.9, 4.9), abs=1e-3)


def _stagger_site():
    # 北側も南側も 右折＋直進 と 出ていく1車線。中央線は右折レーンの分だけ互い違い
    return {"center": [0.0, 0.0],
            "sides": {"北側": {"dir": 90, "offset": -1.0, "stop": 20, "in": [3.0, 3.5], "in_names": ["右折", "直進"], "out": [3.5]},
                      "南側": {"dir": -90, "offset": -1.0, "stop": 20, "in": [3.0, 3.5], "in_names": ["右折", "直進"], "out": [3.5]}},
            "links": {"北側中央線のつながり": [["北側", "中央線"], ["南側", "車線境1"]],
                      "南側中央線のつながり": [["北側", "車線境1"], ["南側", "中央線"]]}}


def test_中央線は互い違いにつながる():
    plan = K.site_plan(_stagger_site())
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    (x0, y0), (x1, y1) = L["北側中央線のつながり"]
    # 北側の中央線（x = -1）から、南側の右折と直進の境（x = 1 − 3 = −2）へ
    assert (x0, y0) == pytest.approx((-1.0, 20.0)) and (x1, y1) == pytest.approx((-2.0, -20.0))
    (x0, y0), (x1, y1) = L["南側中央線のつながり"]
    assert (x0, y0) == pytest.approx((2.0, 20.0)) and (x1, y1) == pytest.approx((1.0, -20.0))
    assert "北側_右折と直進の境" in L and "北側_中央線" in L
    assert L["北側_中央線"][0] == pytest.approx([-1.0, 20.0]), "各側の中央線は停止線から外へ（交差点の中はつながりの線で）"


@pytest.mark.parametrize("lanes,expect", [(["直進"], (3.0, 6.5)), (["右折"], (0.0, 3.0)), (["右折", "直進"], (0.0, 6.5)), ([2], (3.0, 6.5))])
def test_車線は名前でも選べる(lanes, expect):
    sd = K.Side("北側", (0, 0), _stagger_site()["sides"]["北側"])
    assert sd.lane_range(lanes) == pytest.approx(expect)


def test_無い車線の名前は断る():
    sd = K.Side("北側", (0, 0), _stagger_site()["sides"]["北側"])
    with pytest.raises(ValueError, match="左折"):
        sd.lane_range(["左折"])


@pytest.mark.parametrize("m", [0.0, 5.0, 20.0, 40.0])
def test_つながりの線の上に始点から何mで置ける(m):
    site = _stagger_site()
    site["islands"] = [{"name": "島", "kind": "points", "pts": [
        {"on": "北側中央線のつながり", "m": m}, {"side": "北側", "s": ["停止線", 5], "t": "中央線"}, {"side": "北側", "s": ["停止線", 5], "t": "車道端"}]}]
    p = K.site_plan(site)["islands"][0]["pts"][0]
    L = math.hypot(1.0, 40.0)
    assert p == pytest.approx([-1.0 - m / L, 20.0 - 40.0 * m / L], abs=1e-3)


def test_無い基準線は断る():
    site = _stagger_site()
    site["guards"] = [{"name": "g", "on": "東西の中央線", "f": 0.5}]
    with pytest.raises(ValueError, match="東西の中央線"):
        K.site_plan(site)


TURN_W = [2.0, 2.7, 3.3]


@pytest.mark.parametrize("d,road_off,rt", list(itertools.product(DIRS, [0.0, 1.2, -1.3], TURN_W)))
def test_中央線は道路中心線から右折レーンの半幅だけ出ていく側へ寄る(d, road_off, rt):
    sd = K.Side("X", CENTER, {"dir": d, "road_offset": road_off, "stop": 20, "in": [rt, 3.4], "in_names": ["右折", "直進"], "out": [3.6]})
    road = sd.at("停止線", "道路中心線")
    mid = sd.at("停止線", "中央線")
    assert local(sd, road) == pytest.approx((20.0, rt / 2), abs=1e-6)
    assert local(sd, road)[1] + sd.offset == pytest.approx(road_off)
    # 右折レーンは道路中心線をはさんで半分ずつ
    a, b = sd.lane_range(["右折"])
    assert (a + b) / 2 == pytest.approx(sd.t_of("道路中心線"))
    assert math.dist(road, mid) == pytest.approx(rt / 2)


@pytest.mark.parametrize("name,d,axis,sign", [("北側", 90, 0, -1), ("南側", -90, 0, +1), ("東側", 0, 1, +1), ("西側", 180, 1, -1)])
def test_中央線の寄る向き(name, d, axis, sign):
    # 北側は西、南側は東、東側は北、西側は南へ寄る
    sd = K.Side(name, (0, 0), {"dir": d, "road_offset": 0.0, "stop": 20, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]})
    road = sd.at("停止線", "道路中心線")
    mid = sd.at("停止線", "中央線")
    assert (mid[axis] - road[axis]) * sign == pytest.approx(1.5)


def test_右折レーンが無ければ中央線と道路中心線は同じ():
    sd = K.Side("X", (0, 0), {"dir": 90, "road_offset": 0.7, "stop": 20, "in": [3.4], "in_names": ["直進"], "out": [3.6]})
    assert sd.at("停止線", "道路中心線") == pytest.approx(sd.at("停止線", "中央線"))
    assert sd.offset == pytest.approx(0.7)


def _bent_site(shift=1.5):
    # 南北の中心線は交差点で折れる（北へは真北から西へ 20° 振れる）。東西はまっすぐ
    r = math.radians(110)
    north = (40 * math.cos(r), 40 * math.sin(r))
    return {"shift": shift,
            "roads": {"南北": {"pts": [[0, -40], [0, 0], list(north)]}, "東西": {"pts": [[-40, 0], [40, 0]]}},
            "sides": {"北側": {"road": "南北", "toward": "終点", "stop": 15, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]},
                      "南側": {"road": "南北", "toward": "始点", "stop": 18, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]},
                      "東側": {"road": "東西", "toward": "終点", "stop": 16, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]},
                      "西側": {"road": "東西", "toward": "始点", "stop": 17, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]}}}


def test_交差点の中心は中心線の交わる点():
    assert K.site_plan(_bent_site())["center"] == pytest.approx([0.0, 0.0])


@pytest.mark.parametrize("name,expect_u", [("北側", (math.cos(math.radians(110)), math.sin(math.radians(110)))), ("南側", (0, -1)), ("東側", (1, 0)), ("西側", (-1, 0))])
def test_各側の向きは中心線の折れに沿う(name, expect_u):
    site = _bent_site()
    plan = K.site_plan(site)
    roads = {k: K.Polyline(v["pts"]) for k, v in site["roads"].items()}
    sd = K.Side(name, (0, 0), {"shift": 1.5} | site["sides"][name], roads[site["sides"][name]["road"]])
    assert sd.u == pytest.approx(expect_u)
    # 停止線は中心線に沿って stop m 先、中央線は中心線から出ていく側へ 1.5m
    road_pt = sd.at("停止線", "道路中心線")
    assert math.hypot(*road_pt) == pytest.approx(site["sides"][name]["stop"])
    mid = sd.at("停止線", "中央線")
    out_dir = (-sd.n[0], -sd.n[1])
    assert ((mid[0] - road_pt[0]) * out_dir[0] + (mid[1] - road_pt[1]) * out_dir[1]) == pytest.approx(1.5)


@pytest.mark.parametrize("name,axis,sign", [("北側", 0, -1), ("南側", 0, +1), ("東側", 1, +1), ("西側", 1, -1)])
def test_中央線は北側は西_南側は東_東側は北_西側は南へ寄る(name, axis, sign):
    plan = K.site_plan(_bent_site())
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    site = _bent_site()
    roads = {k: K.Polyline(v["pts"]) for k, v in site["roads"].items()}
    sd = K.Side(name, (0, 0), {"shift": 1.5} | site["sides"][name], roads[site["sides"][name]["road"]])
    mid = L[f"{name}_中央線"][0]
    road_pt = sd.at("停止線", "道路中心線")
    assert (mid[axis] - road_pt[axis]) * sign > 1.0


@pytest.mark.parametrize("bend", [-30.0, -10.0, 0.0, 15.0, 40.0])
@pytest.mark.parametrize("stop,d1", [(10.0, 30.0), (15.0, 12.0)])
def test_小さい島は折れた中心線に沿う(bend, stop, d1):
    r = math.radians(90 + bend)
    site = {"shift": 1.5,
            "roads": {"A": {"pts": [[0, -40], [0, 0], [60 * math.cos(r), 60 * math.sin(r)]]}, "B": {"pts": [[-40, 0], [40, 0]]}},
            "sides": {"北側": {"road": "A", "toward": "終点", "stop": stop, "in": [3.0, 3.4], "in_names": ["右折", "直進"], "out": [3.6]}},
            "islands": [{"name": "島", "side": "北側", "lanes": ["直進"], "from": ["停止線", 0], "to": ["停止線", d1]}]}
    p = K.site_plan(site)["islands"][0]["pts"]
    u = (math.cos(r), math.sin(r))
    # 停止線の側の辺は折れた後の中心線と直角、長辺は中心線と平行
    e = (p[1][0] - p[0][0], p[1][1] - p[0][1])
    # 配置表は mm で丸めるので 2mm まで
    assert e[0] * u[0] + e[1] * u[1] == pytest.approx(0, abs=2e-3)
    side_vec = (p[3][0] - p[0][0], p[3][1] - p[0][1])
    assert side_vec[0] * u[1] - side_vec[1] * u[0] == pytest.approx(0, abs=2e-3)
    assert math.hypot(*side_vec) == pytest.approx(d1, abs=2e-3)


def test_中心線の上の位置を求める():
    pl = K.Polyline([[0, 0], [10, 0], [10, 10]])
    assert pl.length == pytest.approx(20)
    assert pl.project((5, 3)) == pytest.approx(5)
    assert pl.project((13, 4)) == pytest.approx(14)
    assert pl.point(15) == pytest.approx((10, 5))
    assert pl.point(-2) == pytest.approx((-2, 0)), "始点の外は端の線を延ばす"
    assert pl.point(22) == pytest.approx((10, 12))
    assert pl.tangent(10, 1) == pytest.approx((0, 1)) and pl.tangent(10, -1) == pytest.approx((1, 0))


def test_交わらない中心線は断る():
    with pytest.raises(ValueError):
        K.Polyline([[0, 0], [10, 0]]).crossing(K.Polyline([[0, 5], [10, 5]]))


def test_道路中心線が無い側は断る():
    site = _bent_site()
    site["sides"]["北側"]["road"] = "国道"
    with pytest.raises(ValueError, match="国道"):
        K.site_plan(site)


def test_交差点の中はねじれた十字になる():
    site = _bent_site(shift=1.5)
    site["crossings"] = {"南北": ["北側", "南側"], "東西": ["西側", "東側"]}
    plan = K.site_plan(site)
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    P = {q["name"]: q["pt"] for q in plan["points"]}
    # 4点 = 各側の停止位置を出ていく側へ 1.5m ずらした点
    for k in ("北側", "南側", "東側", "西側"):
        assert math.dist(P[f"{k}_停止位置"], P[f"{k}_区分線と停止線の交点"]) == pytest.approx(1.5, abs=1e-3)
        assert math.hypot(*P[f"{k}_停止位置"]) == pytest.approx(site["sides"][k]["stop"], abs=1e-3)
    ns, ew = L["交差点内の中央線_南北"], L["交差点内の中央線_東西"]
    assert ns == [P["北側_区分線と停止線の交点"], P["南側_区分線と停止線の交点"]]
    assert ew == [P["西側_区分線と停止線の交点"], P["東側_区分線と停止線の交点"]]
    # 南北の線は北で西・南で東に寄るので、中心線（南北）に対して斜め（ねじれ）。2本は交差点の中で交わる
    assert ns[0][0] < 0 < ns[1][0] or ns[0][0] < ns[1][0]
    assert ew[0][1] < ew[1][1]
    x = K.Polyline(ns).crossing(K.Polyline(ew))   # 交わらなければここで断られる
    xs = [P[f"{k}_区分線と停止線の交点"] for k in ("北側", "南側", "東側", "西側")]
    assert min(q[0] for q in xs) < x[0] < max(q[0] for q in xs) and min(q[1] for q in xs) < x[1] < max(q[1] for q in xs)


@pytest.mark.parametrize("shift", [0.0, 1.0, 1.5, 2.0])
def test_まっすぐな交差点でずらさなければ十字は中心を通る(shift):
    site = _bent_site(shift=shift)
    site["roads"]["南北"]["pts"] = [[0, -40], [0, 0], [0, 40]]
    site["crossings"] = {"南北": ["北側", "南側"], "東西": ["西側", "東側"]}
    plan = K.site_plan(site)
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    ns, ew = L["交差点内の中央線_南北"], L["交差点内の中央線_東西"]
    x = K.Polyline(ns).crossing(K.Polyline(ew))
    if shift == 0.0:
        assert x == pytest.approx((0.0, 0.0), abs=1e-3)
    # 南北の線は北の点が西へ、南の点が東へ shift ずつ寄る → 2×shift だけ斜め（ねじれ）
    assert ns[1][0] - ns[0][0] == pytest.approx(2 * shift, abs=1e-3)
    assert ew[1][1] - ew[0][1] == pytest.approx(2 * shift, abs=1e-3)


@pytest.mark.parametrize("name,label", [
    ("交差点内の中央線_南北", "交差点の中の中央線（4点を結ぶ）"),
    ("南北_道路中心線", "道路中心線（折れ線）"),
    ("北側_道路中心線", "道路中心線（折れ線）"),
    ("北側_中央線", "中央線（中心線をずらした線）"),
    ("北側_停止線", "停止線"),
    ("北側_停止位置のずらし", "停止位置 → 出ていく側へずらす"),
    ("北側_車道端", "車道端"),
    ("北側_外側の車道端", "車道端"),
    ("北側_右折と直進の境", "右折と直進の境（車線の境）"),
    ("北側_車線境1", "車道端"),
    ("東へ抜ける車の通り道_北の端", "一般車の通り道の端"),
    ("ジョイント", "ジョイント"),
    ("東側横断歩道_内側の端", "横断歩道の端"),
    ("何か", "車道端"),
])
def test_基準線は名前で見え方が決まる(name, label):
    assert K.line_style(name)[2] == label


def test_preview_は凡例つきで描ける(tmp_path):
    # 小さな方眼（背景 20m×20m）に配置表を描く
    from PIL import Image
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (200, 200), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"lat0": 33, "lon0": 130.7, "half_w": 10, "half_h": 10, "res": 0.1,
                                             "background": "background.png"}), encoding="utf-8")
    ezdxf.new().saveas(g / "grid.dxf")
    site = _bent_site(); site["crossings"] = {"南北": ["北側", "南側"]}
    plan = K.site_plan(site)
    (tmp_path / "plan.json").write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
    out = tmp_path / "pv.png"
    import types
    K.cmd_preview(types.SimpleNamespace(grid=str(g), out=str(out), plan=str(tmp_path / "plan.json"), layers="なし",
                                        window=[-10, -10, 10, 10], scale=20, dim=0.6, no_islands=True, max=2000))
    im = Image.open(out)
    assert im.size == (400, 400)
    assert im.getpixel((12, 12)) == (0, 0, 0), "左上に凡例の黒い箱"


@pytest.mark.parametrize("label", [s[3] for s in K.LINE_STYLES])
def test_凡例の名前はどれもAICADの色と線幅を持つ(label):
    aci, w = K.LINE_ACI[label]
    assert 1 <= aci <= 255 and 1 <= w <= 9


@pytest.mark.parametrize("ang", [0.0, 30.0, 75.0, 120.0])
@pytest.mark.parametrize("dA,dB", [(0.0, 0.0), (0.5, 0.0), (0.0, -0.5), (-1.0, 2.0)])
def test_2本の線の交点で点を決める(ang, dA, dB):
    r = math.radians(ang)
    lines = {"A": [[0, 0], [10, 0]], "B": [[3 - 5 * math.cos(r + 0.3), -5 * math.sin(r + 0.3)], [3 + 5 * math.cos(r + 0.3), 5 * math.sin(r + 0.3)]]}
    p = K.site_point({}, {}, {"cross": ["A", "B"], "d": [dA, dB]}, lines)
    # A をずらした線（右 + = 南）の上
    assert p[1] == pytest.approx(-dA, abs=1e-9)
    # B をずらした線の上: B の向きに対する横の距離が dB
    (x0, y0), (x1, y1) = lines["B"]; L = math.hypot(x1 - x0, y1 - y0); ux, uy = (x1 - x0) / L, (y1 - y0) / L
    assert (p[0] - x0) * uy - (p[1] - y0) * ux == pytest.approx(dB, abs=1e-9)


def test_平行な線の交点は断る():
    with pytest.raises(ValueError, match="平行"):
        K.site_point({}, {}, {"cross": ["A", "B"]}, {"A": [[0, 0], [1, 0]], "B": [[0, 1], [1, 1]]})


def test_無い線の交点は断る():
    with pytest.raises(ValueError, match="C"):
        K.site_point({}, {}, {"cross": ["A", "C"]}, {"A": [[0, 0], [1, 0]]})


@pytest.mark.parametrize("name", ["北側", "南側", "東側", "西側"])
@pytest.mark.parametrize("shift", [1.0, 1.5, 1.8])
@pytest.mark.parametrize("w_turn", [2.0, 2.7, 3.3])
def test_右折レーンは道路中心線を真ん中に挟む(name, shift, w_turn):
    site = _bent_site(shift=shift)
    site["sides"][name]["in"] = [w_turn, 3.4]
    roads = {k: K.Polyline(v["pts"]) for k, v in site["roads"].items()}
    sd = K.Side(name, (0, 0), {"shift": shift} | site["sides"][name], roads[site["sides"][name]["road"]])
    c = sd.at("停止線", "道路中心線")
    mid, b1 = sd.at("停止線", "中央線"), sd.at("停止線", "車線境1")
    assert math.dist(c, mid) == pytest.approx(shift) and math.dist(c, b1) == pytest.approx(shift)
    assert (mid[0] - c[0]) * (b1[0] - c[0]) + (mid[1] - c[1]) * (b1[1] - c[1]) < 0, "中央線と右折直進の境は中心線の反対側"
    # 直進レーンの幅はそのまま
    assert math.dist(b1, sd.at("停止線", "車道端")) == pytest.approx(3.4)


@pytest.mark.parametrize("name", ["北側", "南側", "東側", "西側"])
@pytest.mark.parametrize("s_out,s_in", [(-1.0, -1.0), (-5.4, -8.0), (-8.0, -5.4)])
def test_基準線の点を停止線からの距離で決める(name, s_out, s_in):
    site = _bent_site()
    site["lines"] = {"横断歩道": [{"side": name, "s": ["停止線", s_out], "t": "外側の車道端"},
                                  {"side": name, "s": ["停止線", s_in], "t": "車道端"}]}
    site["islands"] = [{"name": "島", "kind": "points", "pts": [{"on": "横断歩道", "f": 0}, {"on": "横断歩道", "f": 1}, {"side": name, "s": ["停止線", 5], "t": "中央線"}]}]
    plan = K.site_plan(site)
    roads = {k: K.Polyline(v["pts"]) for k, v in site["roads"].items()}
    sd = K.Side(name, (0, 0), {"shift": 1.5} | site["sides"][name], roads[site["sides"][name]["road"]])
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    assert L["横断歩道"][0] == pytest.approx(list(sd.at(["停止線", s_out], "外側の車道端")), abs=1e-3)
    assert L["横断歩道"][1] == pytest.approx(list(sd.at(["停止線", s_in], "車道端")), abs=1e-3)
    assert plan["islands"][0]["pts"][0] == pytest.approx(L["横断歩道"][0], abs=1e-3)


@pytest.mark.parametrize("a,b", [("北側", "南側"), ("南側", "北側"), ("東側", "西側"), ("西側", "東側")])
def test_直進の導流線は右折と直進の境から向かいの中央線へ(a, b):
    site = _bent_site()
    site["links"] = {"直進の導流線": [[a, "車線境1"], [b, "中央線"]]}
    plan = K.site_plan(site)
    L = {ln["name"]: ln["pts"] for ln in plan["lines"]}
    P = {q["name"]: q["pt"] for q in plan["points"]}
    assert L["直進の導流線"][0] == pytest.approx(P[f"{a}_右折直進境と停止線の交点"], abs=1e-3)
    assert L["直進の導流線"][1] == pytest.approx(P[f"{b}_区分線と停止線の交点"], abs=1e-3)
    assert K.line_style("直進の導流線")[2].startswith("直進の導流線")
    # 境の点は中心線をはさんで中央線の反対側、中心線から shift
    assert math.dist(P[f"{a}_右折直進境と停止線の交点"], P[f"{a}_停止位置"]) == pytest.approx(1.5, abs=1e-3)


def _poly_dist(pts, q):
    from shapely.geometry import Point, Polygon
    P = Polygon(pts)
    return P.contains(Point(q)), P.exterior.distance(Point(q))


TAPERS = {  # 停止線の側が幅 w、内側の辺が L_in まで、L_tip で尖る（スライドの小さい島の形）
    f"w{w}_in{li}_tip{lt}": [(0, 0), (0, w), (li, w), (lt, 0)]
    for w in (2.0, 3.0, 4.5) for li, lt in ((7, 13), (8.5, 13), (0.5, 6))}


@pytest.mark.parametrize("name", list(TAPERS))
@pytest.mark.parametrize("end", [0, 3])
@pytest.mark.parametrize("r", [0.5, 1.2, 3.0])
def test_誘導員は規制端部で島に収まる(name, end, r):
    pts = TAPERS[name]
    q, rr = K.guard_at_end(pts, end, r)
    inside, d = _poly_dist(pts, q)
    assert inside and d >= rr + 0.1 - 1e-9, "円は島の中に収まる（縁と 0.1m あける）"
    assert rr <= r
    # 収まる範囲で端部にいちばん近い: 端部へ 0.1m 戻ると、もう半径 rr+余裕 が取れないか島の外
    tip = pts[end]
    if rr == r:
        L = math.dist(tip, q)
        back = (q[0] + (tip[0] - q[0]) * 0.1 / L, q[1] + (tip[1] - q[1]) * 0.1 / L)
        ib, db = _poly_dist(pts, back)
        assert not ib or db < r + 0.1 + 1e-6


def test_誘導員の島が無いと断る():
    site = _bent_site(); site["guards"] = [{"name": "g", "island": "無い島"}]
    with pytest.raises(ValueError, match="無い島"):
        K.site_plan(site)


def test_誘導員は島の頂点から決まり_配置表に半径が入る():
    site = _bent_site()
    site["islands"] = [{"name": "島", "kind": "points", "pts": [
        {"side": "南側", "s": ["停止線", 0], "t": ["車道端", -0.5]}, {"side": "南側", "s": ["停止線", 0], "t": "車線境1"},
        {"side": "南側", "s": ["停止線", 8], "t": "車線境1"}, {"side": "南側", "s": ["停止線", 13], "t": ["車道端", -0.5]}]}]
    site["guards"] = [{"name": "南", "island": "島", "end": 3, "r": 1.2}]
    plan = K.site_plan(site)
    g = plan["guards"][0]; isl = plan["islands"][0]["pts"]
    inside, d = _poly_dist(isl, (g["x"], g["y"]))
    assert inside and d >= g["r"] + 0.1 - 1e-3 and 0 < g["r"] <= 1.2
    # 尖った端（頂点 3）の側にいる: 停止線の辺より尖った端に近い
    assert math.dist((g["x"], g["y"]), isl[3]) < math.dist((g["x"], g["y"]), isl[0])


@pytest.mark.parametrize("arm", [15.0, 25.0, 40.0])
@pytest.mark.parametrize("w", [5.0, 6.0, 8.0])
def test_細長い腕の先の端部でも端の近くに置く(arm, w):
    # L 字の島（南北の太い部分 + 東へ伸びる腕）。腕の先が端部
    pts = [(0, 0), (12, 0), (12, 20 - w), (12 + arm, 20 - w / 2), (12, 20), (0, 20)]
    q, r = K.guard_at_end(pts, 3, 1.2)
    assert r == 1.2
    assert math.dist(q, pts[3]) < 0.6 * arm, "腕の先の近く（島の太い部分へ行かない）"
    inside, d = _poly_dist(pts, q)
    assert inside and d >= 1.3 - 1e-9


CURB = [[(-30, 10), (-10, 10), (-2, 8), (2, 2), (4, -10), (4, -30)]]   # 交差点の角を回る縁石


@pytest.mark.parametrize("d", [0.0, 0.5, 1.0])
@pytest.mark.parametrize("a,b", [((-25, 8), (2, -25)), ((2, -25), (-25, 8)), ((-15, 9), (3, -5))])
def test_歩車道境界をなぞる(a, b, d):
    out = K.follow_line(CURB + [[(100, 100), (120, 100)]], a, b, d)
    P = K.Polyline(CURB[0])
    # 端は a・b に近い所、間は縁石の折れ点を全部通る
    assert math.dist(out[0], a) < math.dist(out[-1], a)
    inner = [v for v in CURB[0] if min(P.project(a), P.project(b)) < P.project(v) < max(P.project(a), P.project(b))]
    assert len(out) == len(inner) + 2
    # どの点も縁石から d 離れ、a のある側（車道側）
    from shapely.geometry import LineString, Point
    ls = LineString(CURB[0])
    for q in out:
        assert ls.distance(Point(q)) == pytest.approx(d, abs=0.35 * d + 1e-6)


def test_なぞる線のレイヤが無いと断る():
    site = _bent_site()
    site["islands"] = [{"name": "島", "kind": "points", "pts": [
        {"follow": "歩道の線", "from": {"side": "北側", "s": ["停止線", 0], "t": "車道端"}, "to": {"side": "北側", "s": ["停止線", 5], "t": "車道端"}},
        {"side": "北側", "s": ["停止線", 2], "t": "中央線"}]}]
    with pytest.raises(ValueError, match="歩道の線"):
        K.site_plan(site, {})


@pytest.mark.parametrize("flip", [(False, False), (True, False), (False, True), (True, True)])
@pytest.mark.parametrize("order", [0, 1])
def test_切れた線をつないでからなぞる(flip, order):
    whole = CURB[0]
    p1, p2 = whole[:3], whole[2:]
    if flip[0]: p1 = p1[::-1]
    if flip[1]: p2 = p2[::-1]
    pieces = [p1, p2] if order == 0 else [p2, p1]
    ch = K.chain_lines(pieces + [[(100, 100), (120, 100)]])
    joined = [c for c in ch if len(c) == len(whole)]
    assert len(joined) == 1 and (joined[0] == whole or joined[0] == whole[::-1])
    out = K.follow_line(pieces, (-25, 8), (2, -25), 0.5)
    assert len(out) == 2 + 4, "角の折れ点を全部通る"


def test_重なった点は1つにする():
    assert K.drop_close([(0, 0), (0.1, 0), (5, 0), (5, 5), (0.05, 0.1)]) == [(0, 0), (5, 0), (5, 5)]


SIGN_SET = ["停止位置", "御協力お願い", "徐行", "片側交互通行", "50m先工事中", "100m先工事中"]


def _long_site():
    s = _bent_site()
    s["roads"] = {"南北": {"pts": [[0, -250], [0, 0], [0, 250]]}, "東西": {"pts": [[-250, 0], [250, 0]]}}
    return s


@pytest.mark.parametrize("side", ["北側", "南側", "東側", "西側"])
@pytest.mark.parametrize("start", ["guard", ["停止線", 13]])
@pytest.mark.parametrize("gap", [5.0, 8.0, 12.0])
def test_看板は誘導員から外へ順に車道の外に並ぶ(side, start, gap):
    site = _long_site()
    st = {"side": side, "kinds": SIGN_SET, "gap": gap}
    if start == "guard":
        site["guards"] = [{"name": "G", "side": side, "s": ["停止線", 11], "t": "車線境1"}]
        st["guard"] = "G"
    else:
        st["start"] = start
    site["sign_sets"] = [st]
    plan = K.site_plan(site)
    sg = plan["signs"]
    assert [x["kind"] for x in sg] == SIGN_SET
    d = [x["from_guard"] for x in sg]
    assert d[0] == 0 and all(b - a >= gap - 0.05 for a, b in zip(d, d[1:])), "外へ順に gap 以上離れる"
    assert d[4] == pytest.approx(max(50, d[3] + gap), abs=0.05) and d[5] == pytest.approx(max(100, d[4] + gap), abs=0.05)
    sd = K.Side(side, (0, 0), {"shift": 1.5} | site["sides"][side], K.Polyline(site["roads"][site["sides"][side]["road"]]["pts"]))
    stop = sd.stop + 13 if start != "guard" else sd.stop + 11 + 2.0
    for x in sg:
        # 停止線より外（交差点から遠い側）で、流入側の車道端より 1m 外
        along = x["x"] * sd.u[0] + x["y"] * sd.u[1]
        assert along == pytest.approx(stop + x["from_guard"], abs=0.05)
        kerb = sd.at(stop + x["from_guard"], "車道端")
        assert math.dist((x["x"], x["y"]), kerb) == pytest.approx(1.0, abs=1e-6)
        assert math.dist((x["x"], x["y"]), sd.at(stop + x["from_guard"], "中央線")) > math.dist(kerb, sd.at(stop + x["from_guard"], "中央線"))


@pytest.mark.parametrize("bad,msg", [({"guard": "無い人"}, "無い人"), ({"start": ["停止線", 0], "kinds": ["存在しない看板"]}, "存在しない看板")])
def test_看板の起点や種類が無いと断る(bad, msg):
    site = _long_site()
    site["sign_sets"] = [{"side": "北側", "kinds": ["停止位置"]} | bad]
    with pytest.raises(ValueError, match=msg):
        K.site_plan(site)


def test_sheet_は島と誘導員と看板とトレイを1ページずつ描く(tmp_path):
    from PIL import Image
    from pptx import Presentation
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (2000, 2000), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 200, "half_h": 200, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    parts = tmp_path / "parts"; parts.mkdir()
    for f in set(K.SIGN_FILES.values()) | {f for f, _ in K.TRAY_SAFETY}:
        Image.new("RGB", (40, 160), (255, 255, 255)).save(parts / f)
    site = _long_site()
    site["islands"] = [{"name": "島", "kind": "points", "pts": [{"side": "北側", "s": ["停止線", 0], "t": "車道端"},
                       {"side": "北側", "s": ["停止線", 0], "t": "中央線"}, {"side": "北側", "s": ["停止線", 10], "t": "中央線"}]}]
    site["guards"] = [{"name": "G", "side": "北側", "s": ["停止線", 5], "t": "車線境1"}]
    site["sign_sets"] = [{"side": "北側", "guard": "G", "kinds": SIGN_SET}]
    (tmp_path / "plan.json").write_text(json.dumps(K.site_plan(site), ensure_ascii=False), encoding="utf-8")
    spec = {"out": "out.pptx", "parts": "parts", "tray": True,
            "pages": [{"title": "広く", "grid": "g", "plan": "plan.json"},
                      {"title": "拡大", "grid": "g", "plan": "plan.json", "window": [-20, -5, 20, 40]}]}
    (tmp_path / "spec.json").write_text(json.dumps(spec, ensure_ascii=False), encoding="utf-8")
    import types
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json")))
    prs = Presentation(tmp_path / "out.pptx")
    assert len(prs.slides) == 2
    W, H = prs.slide_width, prs.slide_height
    for sl in prs.slides:
        names = [s.name for s in sl.shapes]
        assert "島_島" in names and "誘導員_G" in names and "枠_看板" in names and "枠_保安施設" in names
        for s in sl.shapes:
            assert s.left >= 0 and s.top >= 0 and s.left + s.width <= W and s.top + s.height <= H, s.name
    first = {s.name: s for s in prs.slides[0].shapes}
    marks = [n for n in first if n.startswith("看板番号_北側_")]
    assert len(marks) == 6, "広い図には6枚とも〇番号で載る"
    assert {first[n].text_frame.text for n in marks} == {"1", "2", "3", "4", "5", "6"}
    cnt = {n[len("凡例枚数_"):]: first[n].text_frame.text for n in first if n.startswith("凡例枚数_")}
    assert cnt["停止位置"] == "1枚" and cnt["100m先工事中"] == "1枚" and "工事予告" not in cnt


@pytest.mark.parametrize("side", ["北側", "南側", "東側", "西側"])
@pytest.mark.parametrize("anchor", ["外", "中心"])
@pytest.mark.parametrize("marker_mm", [4.0, 6.0])
def test_看板の番号の円は路線に重ならない(tmp_path, side, anchor, marker_mm):
    # 「外」なら円の全体が車道端より外、「中心」なら円の中心が看板の点
    from PIL import Image
    from pptx import Presentation
    from pptx.util import Mm
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (2000, 2000), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 200, "half_h": 200, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    site = _long_site()
    site["guards"] = [{"name": "G", "side": side, "s": ["停止線", 5], "t": "車線境1"}]
    site["sign_sets"] = [{"side": side, "guard": "G", "kinds": SIGN_SET, "anchor": anchor, "t": ["車道端", 0.0]}]
    plan = K.site_plan(site)
    prs = Presentation(); prs.slide_width, prs.slide_height = Mm(420), Mm(297)
    r = K.add_map_page(prs, g, plan, "t", [-150, -150, 150, 150], marker_mm=marker_mm)
    sd = K.Side(side, (0, 0), {"shift": 1.5} | site["sides"][side], K.Polyline(site["roads"][site["sides"][side]["road"]]["pts"]))
    shapes = {s.name: s for s in prs.slides[0].shapes}
    for sg in plan["signs"]:
        o = shapes.get(f"看板番号_{side}_{sg['kind']}")
        assert o is not None, sg["kind"]
        cmx, cmy = (o.left + o.width / 2) / Mm(1), (o.top + o.height / 2) / Mm(1)
        # 図の mm → 方眼の m
        X = r["x0"] + (cmx - (10 + (400 - (r["x1"] - r["x0"]) * r["scale"]) / 2)) / r["scale"]
        Y = r["y1"] - (cmy - 14) / r["scale"]
        S = X * sd.u[0] + Y * sd.u[1]
        off = (X - sd.at(S, "中央線")[0]) * sg["out"][0] + (Y - sd.at(S, "中央線")[1]) * sg["out"][1]
        kerb = math.dist(sd.at(S, "車道端"), sd.at(S, "中央線"))
        rad = marker_mm / 2 / r["scale"]
        if anchor == "外":
            assert off - rad >= kerb - 1e-3, "円の内側の縁が車道端より外"
        else:
            # 中心は看板の点。ほかの丸と重なる時だけ、路線から離れる向きへずらす（2026-12-07 free_spot）
            moved = math.dist((X, Y), (sg["x"], sg["y"]))
            if moved >= 0.05:
                pt_off = ((sg["x"] - sd.at(S, "中央線")[0]) * sg["out"][0] + (sg["y"] - sd.at(S, "中央線")[1]) * sg["out"][1])
                assert off >= pt_off - 1e-3, "路線の側へ寄せていない"
    circles = [o for n, o in shapes.items() if n.startswith("看板番号_")]
    for i, a in enumerate(circles):                     # 丸どうしは重ならない
        for b in circles[i + 1:]:
            ca = ((a.left + a.width / 2) / Mm(1), (a.top + a.height / 2) / Mm(1))
            cb = ((b.left + b.width / 2) / Mm(1), (b.top + b.height / 2) / Mm(1))
            assert math.dist(ca, cb) >= marker_mm - 1e-3


_LEGEND_CASES = ([[]] + [[k] for k, _ in K.TRAY_SIGNS] + [[k for k, _ in K.TRAY_SIGNS]]
                 + [["工事予告", "法令掲示板", "件名板", "停止位置", "御協力お願い", "片側交互通行", "50m先工事中"]])


@pytest.mark.parametrize("used", _LEGEND_CASES, ids=lambda u: "・".join(u) or "なし")
def test_凡例は置いた看板だけ_無ければ全種類(tmp_path, used):
    from PIL import Image
    from pptx import Presentation
    import types
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    parts = tmp_path / "parts"; parts.mkdir()
    for f in set(K.SIGN_FILES.values()) | {f for f, _ in K.TRAY_SAFETY}:
        Image.new("RGB", (40, 160), (255, 255, 255)).save(parts / f)
    signs = [{"kind": k, "side": "北", "x": i * 3.0 - 15, "y": 0.0, "from_guard": 0, "out": [0, 1], "anchor": "外"}
             for i, k in enumerate(used)]
    (tmp_path / "plan.json").write_text(json.dumps({"islands": [], "guards": [], "lines": [], "signs": signs}, ensure_ascii=False), encoding="utf-8")
    (tmp_path / "spec.json").write_text(json.dumps({"out": "out.pptx", "parts": "parts", "tray": True,
                                                    "pages": [{"title": "t", "grid": "g", "plan": "plan.json", "window": [-20, -20, 20, 20]}]}, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json")))
    names = [s.name for s in Presentation(tmp_path / "out.pptx").slides[0].shapes]
    legend = [n[len("凡例番号_"):] for n in names if n.startswith("凡例番号_")]
    letters = [k for k, _ in K.TRAY_SIGNS if K.SIGN_NO[k][1].isalpha()]
    want = ([k for k in letters if k in used] + [k for k in used if k not in letters]) if used else [k for k, _ in K.TRAY_SIGNS]
    assert legend == want


_FOUR = ["停止位置", "御協力お願い", "片側交互通行", "50m先工事中"]


@pytest.mark.parametrize("order", list(__import__("itertools").permutations(_FOUR)), ids="・".join)
@pytest.mark.parametrize("with_letters", [False, True])
def test_番号は置いた順に振り直す(order, with_letters):
    signs = [{"kind": k} for k in order] * 2
    if with_letters:
        signs = [{"kind": "工事予告"}] + signs + [{"kind": "法令掲示板"}, {"kind": "件名板"}]
    nums = K.sign_numbers(signs)
    assert [nums[k][1] for k in order] == ["1", "2", "3", "4"]
    assert [nums[k][0] for k in order] == ["①", "②", "③", "④"]
    assert (nums["工事予告"], nums["法令掲示板"], nums["件名板"]) == (("Y", "Y"), ("H", "H"), ("K", "K"))


def test_番号は看板が無ければDBのまま():
    assert K.sign_numbers([]) == K.SIGN_NO


@pytest.mark.parametrize("side", ["北側", "南側", "東側", "西側"])
@pytest.mark.parametrize("off", [-8.0, -3.0, 0.0, 4.0, 8.0, 15.0])
@pytest.mark.parametrize("angle", [90.0, 45.0, 10.0])
@pytest.mark.parametrize("clear", [None, 6.0])
@pytest.mark.parametrize("avoid", [True, False])
def test_看板は脇道の口を避けて外へずれる(side, off, angle, clear, avoid):
    # 2枚目（停止位置から 20m）の近く off m に、角度 angle で脇道が交わる。±clear に入れば脇道の向こうへずれる
    site = _long_site()
    st = {"side": side, "start": ["停止線", 13], "kinds": ["停止位置", "片側交互通行"], "gap": 20.0, "avoid_side_roads": avoid}
    if clear is not None:
        st["side_road_clear"] = clear
    site["sign_sets"] = [st]
    sd = K.Side(side, (0, 0), {"shift": 1.5} | site["sides"][side], K.Polyline(site["roads"][site["sides"][side]["road"]]["pts"]))
    S0 = sd.stop + 13
    hit = S0 + 20 + off
    (px, py), (qx, qy) = sd.at(hit, ["車道端", 1.0]), sd.at(hit + 1, ["車道端", 1.0])
    ux, uy = qx - px, qy - py
    a = math.radians(angle)
    vx, vy = ux * math.cos(a) - uy * math.sin(a), ux * math.sin(a) + uy * math.cos(a)
    road = [(px - 20 * vx, py - 20 * vy), (px + 20 * vx, py + 20 * vy)]
    sg = K.site_plan(site, {"道路中心線_OSM": [road]})["signs"]
    c = 9.0 if clear is None else clear
    want = 20.0
    if avoid and angle >= 30 and hit - c < S0 + 20 < hit + c:
        want = 20 + off + c
    assert sg[0]["from_guard"] == 0
    assert sg[1]["from_guard"] == pytest.approx(want, abs=0.05)
    if avoid and angle >= 30:
        assert abs(S0 + sg[1]["from_guard"] - hit) >= c - 0.05, "脇道の口 ±clear に看板が無い"


@pytest.mark.parametrize("angle,n", [(90.0, 1), (45.0, 1), (29.0, 0), (0.0, 0)])
def test_脇道の交わりは横から交わる道だけ数える(angle, n):
    a = math.radians(angle)
    road = [(10 - 30 * math.cos(a), -30 * math.sin(a)), (10 + 30 * math.cos(a), 30 * math.sin(a) + 1e-9 * (angle == 0) + (0.5 if angle == 0 else 0))]
    hits = K.side_road_hits(lambda s: (s, 0.0), 0.0, 40.0, [road])
    assert len(hits) == n
    if n:
        assert hits[0] == pytest.approx(10.0, abs=0.01)


@pytest.mark.parametrize("ang", [0.0, 90.0, 200.0, 290.0])
@pytest.mark.parametrize("m", [0.0, 7.5, 15.0])
@pytest.mark.parametrize("d", [-3.5, 0.0, 3.5])
@pytest.mark.parametrize("anchor", ["外", "中心"])
@pytest.mark.parametrize("kind", ["片側交互通行", "工事予告"])
def test_看板を1枚だけ点で置く_脇道の上(ang, m, d, anchor, kind):
    site = _long_site()
    a = math.radians(ang)
    site["lines"] = {"脇道": [[30.0, 30.0], [30.0 + 30 * math.cos(a), 30.0 + 30 * math.sin(a)]]}
    site["sign_sets"] = [{"at": {"on": "脇道", "m": m, "d": d}, "kinds": [kind], "anchor": anchor, "from_guard": 30}]
    sg = K.site_plan(site)["signs"]
    assert len(sg) == 1 and sg[0]["kind"] == kind and sg[0]["anchor"] == anchor and sg[0]["from_guard"] == 30
    ux, uy = math.cos(a), math.sin(a)
    want = (30 + m * ux + d * uy, 30 + m * uy - d * ux)       # 進む向きの右が +
    assert (sg[0]["x"], sg[0]["y"]) == pytest.approx(want, abs=1e-3)
    ox, oy = sg[0]["out"]
    if d == 0:
        assert (ox, oy) == (0.0, 0.0)
    else:
        assert (ox, oy) == pytest.approx((math.copysign(1, d) * uy, -math.copysign(1, d) * ux), abs=1e-3), "線から点へ向く"


@pytest.mark.parametrize("kinds", [[], ["停止位置", "片側交互通行"], ["無い看板"]])
def test_点で置く看板は種類1つ(kinds):
    site = _long_site()
    site["lines"] = {"脇道": [[30.0, 30.0], [30.0, 60.0]]}
    site["sign_sets"] = [{"at": {"on": "脇道", "m": 5}, "kinds": kinds}]
    with pytest.raises(ValueError, match="種類1つ"):
        K.site_plan(site)


def _corner_curb(qx, qy, w, r, rev, split):
    arc = [(qx * (w + r - r * math.cos(math.radians(f))), qy * (w + r - r * math.sin(math.radians(f)))) for f in range(0, 91, 10)]
    pl = [(qx * w, qy * 60.0)] + arc + [(qx * 60.0, qy * w)]
    if rev:
        pl = pl[::-1]
    return [pl[:6], pl[5:]] if split else [pl]


@pytest.mark.parametrize("qx,qy", [(1, 1), (1, -1), (-1, 1), (-1, -1)])
@pytest.mark.parametrize("r", [5.0, 10.0])
@pytest.mark.parametrize("err", [-1.0, 0.0, 1.5])
@pytest.mark.parametrize("angle", [10.0, 20.0])
@pytest.mark.parametrize("rev", [False, True])
@pytest.mark.parametrize("split", [False, True])
def test_島の角は直線を車道の線_Rだけ縁石から(qx, qy, r, err, angle, rev, split):
    # 車道の線は 4.5m、縁石（OSM）は 4.5+err m の所に R 付きで引かれている
    w0 = 4.5
    A = lambda s: (qx * w0, qy * s)
    B = lambda s: (qx * s, qy * w0)
    out = K.fillet_path(A, 30.0, B, 30.0, _corner_curb(qx, qy, w0 + err, r, rev, split), angle)
    assert out[0] == pytest.approx(A(30.0)) and out[-1] == pytest.approx(B(30.0))
    c = (qx * (w0 + err + r), qy * (w0 + err + r))
    kinds = []
    for x, y in out:
        if abs(x - qx * w0) < 1e-6:
            kinds.append("A")
        elif abs(y - qy * w0) < 1e-6:
            kinds.append("B")
        else:
            assert math.dist((x, y), c) == pytest.approx(r, abs=1e-6), "直線でない所は縁石の R の上"
            kinds.append("R")
    assert "R" in kinds, "R が入る"
    seq = [k for i, k in enumerate(kinds) if i == 0 or k != kinds[i - 1]]
    assert seq == ["A", "R", "B"], "A の直線 → R → B の直線の順"
    from shapely.geometry import LineString
    assert LineString(out).is_simple


def test_角が無い_縁石が無いと断る():
    with pytest.raises(ValueError, match="交わらない"):
        K.fillet_path(lambda s: (4.5, s), 30, lambda s: (-4.5, s), 30, _corner_curb(1, 1, 4.5, 5, False, False))
    with pytest.raises(ValueError, match="縁石の線が無い"):
        K.fillet_path(lambda s: (4.5, s), 30, lambda s: (s, 4.5), 30, [])


@pytest.mark.parametrize("rot", [0.0, 90.0, 180.0, 270.0, 33.0])
@pytest.mark.parametrize("between", [60.0, 90.0, 120.0])
@pytest.mark.parametrize("r", [3.0, 8.0, 15.0])
@pytest.mark.parametrize("swap", [False, True])
def test_島の角は半径rの円弧(rot, between, r, swap):
    # 交わる点 M=(5,-3) から A・B が between 度開いて伸びる。円弧は両方に接する半径 r
    M = (5.0, -3.0)
    ra, rb = math.radians(rot), math.radians(rot + between)
    A = lambda s: (M[0] + s * math.cos(ra), M[1] + s * math.sin(ra))
    B = lambda s: (M[0] + s * math.cos(rb), M[1] + s * math.sin(rb))
    if swap:
        A, B = B, A
    out = K.arc_fillet_path(A, 60.0, B, 60.0, r)
    assert out[0] == pytest.approx(A(60.0)) and out[-1] == pytest.approx(B(60.0))
    T = r / math.tan(math.radians(between) / 2)
    PA, PB = A(T), B(T)
    bis = (math.cos(ra) + math.cos(rb), math.sin(ra) + math.sin(rb)); bl = math.hypot(*bis)
    h = r / math.sin(math.radians(between) / 2)
    O = (M[0] + bis[0] / bl * h, M[1] + bis[1] / bl * h)
    assert math.dist(PA, O) == pytest.approx(r, abs=1e-6) and math.dist(PB, O) == pytest.approx(r, abs=1e-6)
    onA = lambda q: abs((q[0] - M[0]) * math.sin(ra if not swap else rb) - (q[1] - M[1]) * math.cos(ra if not swap else rb)) < 1e-4
    onB = lambda q: abs((q[0] - M[0]) * math.sin(rb if not swap else ra) - (q[1] - M[1]) * math.cos(rb if not swap else ra)) < 1e-4
    kinds = ["A" if onA(q) else "B" if onB(q) else "R" for q in out]
    for q, k in zip(out, kinds):
        if k == "R":
            assert math.dist(q, O) == pytest.approx(r, abs=1e-6), "角の点は円弧の上"
    seq = [k for i, k in enumerate(kinds) if i == 0 or k != kinds[i - 1]]
    assert seq == ["A", "R", "B"]
    assert all(math.dist(q, M) >= min(math.dist(PA, M), h - r) - 1e-6 for q in out), "角の頂点には寄らない"
    from shapely.geometry import LineString
    assert LineString(out).is_simple


@pytest.mark.parametrize("bad,msg", [(-1.0, "正の"), (0.0, "正の"), (200.0, "大きすぎ")])
def test_円弧のRがおかしいと断る(bad, msg):
    with pytest.raises(ValueError, match=msg):
        K.arc_fillet_path(lambda s: (s, 0.0), 30.0, lambda s: (0.0, s), 30.0, bad)


def test_円弧は平行な線では断る():
    with pytest.raises(ValueError):
        K.arc_fillet_path(lambda s: (s, 0.0), 30.0, lambda s: (s, 4.0), 30.0, 5.0)


@pytest.mark.parametrize("gx,gy", [(0.0, 0.0), (-12.5, 7.0), (14.0, -9.0)])
@pytest.mark.parametrize("guard_mm", [6.0, 9.0, 12.0])
@pytest.mark.parametrize("shape", [(40, 160), (160, 160), (160, 40)])
def test_誘導員の絵は足元が誘導員の点(tmp_path, gx, gy, guard_mm, shape):
    # 足元（画像の下の真ん中）が点に来る＝島の中の点に立つ。絵の真ん中を点にすると足が島の外へ出る
    from PIL import Image
    from pptx import Presentation
    from pptx.util import Emu
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    parts = tmp_path / "parts"; parts.mkdir()
    Image.new("RGB", shape, (255, 255, 255)).save(parts / "誘導員.png")
    from pptx import Presentation as _P
    prs = _P(); prs.slide_width, prs.slide_height = Emu(int(420 / 25.4 * 914400)), Emu(int(297 / 25.4 * 914400))
    plan = {"islands": [], "guards": [{"name": "G", "x": gx, "y": gy}], "lines": [], "signs": []}
    info = K.add_map_page(prs, g, plan, "t", window=[-20, -20, 20, 20], parts=parts, guard_mm=guard_mm)
    pic = next(s for s in prs.slides[0].shapes if s.name == "誘導員_G")
    foot_x, foot_y = Emu(pic.left + pic.width // 2).mm, Emu(pic.top + pic.height).mm
    L, T, mw, mh = 10.0, 14.0, 400.0, 205.0
    sc = info["scale"]
    px = L + (gx - info["x0"]) * sc + (mw - (info["x1"] - info["x0"]) * sc) / 2
    py = T + (info["y1"] - gy) * sc + (mh - (info["y1"] - info["y0"]) * sc) / 2
    assert (foot_x, foot_y) == pytest.approx((px, py), abs=0.3)


# ---- Google の画面の部品を隠す範囲（parse_masks）
# 軸: 画像の大きさ（画面の撮り方で変わる）× 指定（google / 数字 / 両方）
_MASK_SIZES = [(1568, 744), (1568, 778), (784, 372), (1920, 1080)]
_MASK_SPECS = {"google": ["google"], "数字": ["10,20,30,40"], "両方": ["google", "10,20,30,40"]}


@pytest.mark.parametrize("wh,spec", list(itertools.product(_MASK_SIZES, _MASK_SPECS)))
def test_隠す範囲は画像の中に収まる(wh, spec):
    w, h = wh
    ms = K.parse_masks(_MASK_SPECS[spec], w, h)
    n_google = len(K.GOOGLE_UI) if "google" in _MASK_SPECS[spec] else 0
    assert len(ms) == n_google + (1 if spec != "google" else 0)
    for x0, y0, x1, y1 in ms:
        assert 0 <= x0 < x1 <= w and 0 <= y0 < y1 <= h


@pytest.mark.parametrize("wh,yfrac", list(itertools.product(_MASK_SIZES, [0.0, 0.3, 0.5, 0.8, 0.99])))
def test_googleは左端の縦の帯を上から下まで隠す(wh, yfrac):
    # 2026-12 の Google マップは左端に「マップに相談・保存済み・最近」の帯があり、写真に写り込んだ
    w, h = wh
    ms = K.parse_masks(["google"], w, h)
    x, y = int(0.02 * w), int(yfrac * h)
    assert any(x0 <= x < x1 and y0 <= y < y1 for x0, y0, x1, y1 in ms)


# ---- 写真の突き合わせ（align_ecc）
# 軸: 動きの種類 × 写真のずれ（dx, dy px）× 写真に入っている回転（0 / 1.5°）
def _ecc_pair(dx, dy, rot):
    import cv2
    import numpy as np
    rng = np.random.default_rng(0)
    base = cv2.GaussianBlur(rng.random((160, 200)).astype(np.float32), (0, 0), 3)
    M = cv2.getRotationMatrix2D((100, 80), rot, 1.0)
    M[0, 2] += dx; M[1, 2] += dy
    img = cv2.warpAffine(base, M, (200, 160), flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT)
    ref = cv2.normalize(base, None, 0, 1, cv2.NORM_MINMAX)
    img = cv2.normalize(img, None, 0, 1, cv2.NORM_MINMAX)
    return ref, img, np.full((160, 200), 255, np.uint8)


@pytest.mark.parametrize("motion,dx,dy,rot", list(itertools.product(
    K.ECC_MOTIONS, [-3.0, 0.0, 2.5], [-2.0, 0.0, 3.0], [0.0, 1.5])))
def test_突き合わせ_translationは回さずずれを戻す(motion, dx, dy, rot):
    ref, img, mask = _ecc_pair(dx, dy, rot)
    cc, W = K.align_ecc(ref, img, mask, motion)
    ang = math.degrees(math.atan2(W[1, 0], W[0, 0]))
    if motion == "translation":
        assert W[0, 0] == 1 and W[1, 1] == 1 and W[0, 1] == 0 and W[1, 0] == 0   # 回転しない
        if rot == 0.0:
            assert abs(W[0, 2] - dx) < 0.3 and abs(W[1, 2] - dy) < 0.3 and cc > 0.95
    else:
        if rot == 0.0:
            assert abs(ang) < 0.2 and abs(W[0, 2] - dx) < 0.3 and abs(W[1, 2] - dy) < 0.3


@pytest.mark.parametrize("motion", ["affine", "", "TRANSLATION"])
def test_突き合わせ_知らない動きはエラー(motion):
    ref, img, mask = _ecc_pair(0, 0, 0)
    with pytest.raises(ValueError, match="motion"):
        K.align_ecc(ref, img, mask, motion)


# ---- 写真を手でずらす（shift_world）
# 軸: 東西のずれ × 南北のずれ × 画像の倍率（z20 / z21 相当）
@pytest.mark.parametrize("dx,dy,s", list(itertools.product([-2.7, 0.0, 1.5], [-1.0, 0.0, 2.25], [4.0, 8.0])))
def test_手で与えたずれは方眼でそのまま動く(dx, dy, s):
    import numpy as np
    fr = K.Frame(33.0, 130.7)
    cwx, cwy = K.world_px(33.0, 130.7)
    M = np.array([[1 / s, 0, cwx - 100 / s], [0, 1 / s, cwy - 50 / s]])
    M2 = K.shift_world(M, dx, dy, fr.mpp)
    for px, py in [(0, 0), (200, 0), (200, 100), (0, 100)]:
        a = fr.w2m(*(M @ [px, py, 1])); b = fr.w2m(*(M2 @ [px, py, 1]))
        assert abs(b[0] - a[0] - dx) < 1e-9 and abs(b[1] - a[1] - dy) < 1e-9
    assert np.allclose(M2[:, :2], M[:, :2])          # 向きと大きさは変えない


# ---- 車道端を縁の線まで取る（Side.set_edges / edge_d）
# 軸: 流入側か流出側 × 縁までの距離 × 脇道の口（縁が切れる）の有無 × 道路の向き（始点へ / 終点へ）
@pytest.mark.parametrize("side,w,gap,toward", list(itertools.product([1, -1], [2.5, 4.2], [False, True], ["終点", "始点"])))
def test_車道端は縁の線までで脇道の口は前後でつなぐ(side, w, gap, toward):
    road = K.Polyline([[0, -100], [0, 100]])
    sd = K.Side("X", (0, 0), {"toward": toward, "stop": 2.0, "in": [1.0], "out": [1.0]}, road)
    sgn = 1 if toward == "終点" else -1
    # 流入側 n は外向き u の右手。u=(0,sgn) なら n=(sgn,0)
    x = side * sgn * w
    far = side * sgn * (w + 5.0)                     # 口の奥の線（駐車場の縁など）
    if gap:
        lines = [[(x, sgn * -5), (x, sgn * 10)], [(x, sgn * 20), (x, sgn * 120)], [(far, sgn * 10), (far, sgn * 20)]]
    else:
        lines = [[(x, -150), (x, 150)]]
    sd.set_edges(lines)
    for S in (3.0, 15.0, 40.0):
        assert abs(sd.edge_d(S, side) - w) < 1e-6
    name = "車道端" if side == 1 else "外側の車道端"
    px, py = sd.at(15.0, name)
    assert abs(px - x) < 1e-6


def test_縁の線が無ければ固定幅():
    road = K.Polyline([[0, -50], [0, 50]])
    sd = K.Side("X", (0, 0), {"toward": "終点", "stop": 2.0, "in": [1.7], "out": [2.2]}, road)
    sd.set_edges([])
    assert sd.edge_d(5, 1) is None
    assert abs(sd.at(5, "車道端")[0] - 1.7) < 1e-9 and abs(sd.at(5, "外側の車道端")[0] + 2.2) < 1e-9


# ---- 島どうしの間（斜めの先っちょ同士）
# 軸: 2つ目の島の離れ方 × 2つ目の島の南の先っちょが西の縁か東の縁か。期待値は手計算
# A の北の先っちょは西の縁 (0,15)。B の南の先っちょが同じ西 (0,15+gap) なら gap、
# 東 (3,15+gap) なら (0,15) との斜めの距離（gap 0 は B の斜めの辺と A の先っちょの距離 15/√34）
@pytest.mark.parametrize("gap,flip,want", [(0.0, False, 0.0), (12.0, False, 12.0), (25.0, False, 25.0),
                                           (0.0, True, 2.6), (12.0, True, 12.4), (25.0, True, 25.2)])
def test_島の間は先っちょ同士のいちばん近い所(gap, flip, want):
    a = {"name": "A", "pts": [[0, 0], [3, 0], [3, 10], [0, 15]]}
    tip = [[0, 15 + gap], [3, 20 + gap], [3, 30 + gap], [0, 30 + gap]] if not flip else           [[3, 15 + gap], [0, 20 + gap], [0, 30 + gap], [3, 30 + gap]]
    (na, nb, d), = K.island_gaps([a, {"name": "B", "pts": tip}])
    assert (na, nb) == ("A", "B") and abs(d - want) < 0.051


# ---- 保安施設の置き場所（along_ring / place_devices）
# 軸: コーンの間隔 × 島の大きさ
@pytest.mark.parametrize("gap,side", list(itertools.product([1.0, 2.5, 3.0], [6.0, 9.0, 10.0])))
def test_コーンは島の周りに間隔どおり(gap, side):
    sq = [[0, 0], [side, 0], [side, side], [0, side]]
    pts = K.along_ring(sq, gap)
    n = 4 * side / gap
    assert len(pts) in (math.floor(n - 1e-9), math.ceil(n - 1e-9), math.floor(n - 1e-9) + 1)
    ring = pts + [pts[0]]
    for a, b in zip(ring, ring[1:-1]):
        # 角をまたがない区間の点どうしは gap ちょうど
        if a[0] == b[0] or a[1] == b[1]:
            assert abs(math.dist(a, b) - gap) < 1e-6
    assert all(min(abs(x), abs(x - side), abs(y), abs(y - side)) < 1e-9 for x, y in pts)   # 周の上


@pytest.mark.parametrize("kind,end,flip", list(itertools.product(["LED矢印板", "回転灯"], [0, 2], [False, True])))
def test_矢印板と回転灯は頭から島の中へ(kind, end, flip):
    isl = {"A": [[0, 0], [4, 0], [4, 20], [0, 20]]}
    (d,) = K.place_devices([{"kind": kind, "island": "A", "end": end, "in": 2.0, "flip": flip}], isl, {})
    vx, vy = isl["A"][end]
    assert abs(math.dist((d["x"], d["y"]), (vx, vy)) - 2.0) < 1e-3 and d["flip"] == flip
    from shapely.geometry import Point, Polygon
    assert Polygon(isl["A"]).contains(Point(d["x"], d["y"]))


def test_保安施設の名前と相手が無ければエラー():
    with pytest.raises(ValueError):
        K.place_devices([{"kind": "看板", "island": "A"}], {"A": [[0, 0], [1, 0], [1, 1]]}, {})
    with pytest.raises(ValueError):
        K.place_devices([{"kind": "コーン", "island": "無い"}], {}, {})
    with pytest.raises(ValueError):
        K.place_devices([{"kind": "バルーンライト", "guard": "無い"}], {}, {})
    (b,) = K.place_devices([{"kind": "バルーンライト", "guard": "G", "dx": 1.5}], {}, {"G": (2.0, 3.0)})
    assert (b["x"], b["y"]) == (3.5, 3.0)


# ---------------------------------------------------------------- rebuild-bg（2026-12-07 間島橋：背景に36枚重なって継ぎ目・カーソル）
def _bg_site(tmp_path, n_img=1):
    """地理院の写真の代わりに灰色、Google の画像の代わりに模様のある画像を置いた方眼"""
    import numpy as np
    from PIL import Image
    g = {"name": "t", "lat0": 32.76547, "lon0": 130.76912, "half_w": 20.0, "half_h": 15.0, "res": 0.1,
         "background": "background.png", "images": [], "sources": []}
    fr = K.Frame(g["lat0"], g["lon0"]); g["z18_mpp"] = fr.mpp
    wl, wt = fr.m2w(-20, 15); wr, wb = fr.m2w(20, -15)
    pw, ph = math.ceil(wr) - math.floor(wl), math.ceil(wb) - math.floor(wt)
    Image.new("RGB", (pw, ph), (90, 90, 90)).save(tmp_path / "gsi_z18.jpg")
    rng = np.random.default_rng(0)
    for k in range(n_img):
        a = rng.integers(0, 255, (200, 300, 3), dtype=np.uint8)
        f = tmp_path / f"img{k}.png"; Image.fromarray(a).save(f)
        # 画像 300×200px を 30m×20m に（1m = 10px）、中心 (0,0)
        g["images"].append({"file": str(f), "img_px_per_m": 10.0,
                            "corners_m": [[-15, 10], [15, 10], [15, -10], [-15, -10]]})
    (tmp_path / "grid.json").write_text(json.dumps(g, ensure_ascii=False), encoding="utf-8")
    return g, fr


@pytest.mark.parametrize("spec,expect", [
    ("3", {"index": 3, "feather_m": 0.0, "shift_m": [0.0, 0.0], "inpaint": [], "masks": []}),
    ("0,feather=4", {"index": 0, "feather_m": 4.0, "shift_m": [0.0, 0.0], "inpaint": [], "masks": []}),
    ("1,shift=-0.99:-0.27", {"index": 1, "feather_m": 0.0, "shift_m": [-0.99, -0.27], "inpaint": [], "masks": []}),
    ("2,inpaint=1:2:3:4+5:6:7:8,mask=google", {"index": 2, "feather_m": 0.0, "shift_m": [0.0, 0.0],
                                                "inpaint": [[1, 2, 3, 4], [5, 6, 7, 8]], "masks": ["google"]}),
    ("2,mask=0:0:10:10", {"index": 2, "feather_m": 0.0, "shift_m": [0.0, 0.0], "inpaint": [], "masks": ["0,0,10,10"]}),
])
def test_layerの書き方を読む(spec, expect):
    assert K.parse_layer(spec) == expect


def test_layerの知らない項目はエラー():
    with pytest.raises(ValueError):
        K.parse_layer("0,blur=3")


@pytest.mark.parametrize("shift", [(0.0, 0.0), (1.0, 0.0), (0.0, -2.0), (-0.99, -0.27)])
def test_画像の四隅が背景の正しい画素に写る(tmp_path, shift):
    g, _ = _bg_site(tmp_path)
    T = K.image_to_bg(g["images"][0], (300, 200), g, shift)
    for (ix, iy), (mx, my) in zip([(0, 0), (300, 0), (300, 200), (0, 200)], g["images"][0]["corners_m"]):
        bx, by = T @ [ix, iy, 1]
        assert bx == pytest.approx((mx + shift[0] + 20) / 0.1, abs=1e-3)
        assert by == pytest.approx((15 - my - shift[1]) / 0.1, abs=1e-3)


def test_作り直すと前の重ね貼りが消え選んだ画像だけになる(tmp_path):
    import numpy as np
    g, fr = _bg_site(tmp_path)
    bg, log = K.compose_background(g, fr, tmp_path, [])
    a = np.asarray(bg)
    assert log == [] and abs(a.mean() - 90) < 3          # 画像なし＝地理院の写真だけ
    bg, log = K.compose_background(g, fr, tmp_path, [K.parse_layer("0")])
    a = np.asarray(bg).astype(int)
    src = np.asarray(__import__("PIL.Image", fromlist=["Image"]).open(g["images"][0]["file"])).astype(int)
    # 画像の真ん中 (0,0) は背景の (200,150)px。元画像の (150,100)px と同じ色
    assert np.abs(a[150, 200] - src[100, 150]).max() <= 40
    assert np.abs(a[5, 5] - 90).max() <= 3               # 画像の外は地理院のまま


def test_写り込みを埋めると箱の中が周りの色になる(tmp_path):
    import numpy as np
    from PIL import Image
    g, fr = _bg_site(tmp_path)
    flat = np.full((200, 300, 3), 120, np.uint8); flat[90:110, 140:160] = 0        # 黒いカーソル
    Image.fromarray(flat).save(g["images"][0]["file"])
    bg, _ = K.compose_background(g, fr, tmp_path, [K.parse_layer("0,inpaint=138:88:162:112")])
    a = np.asarray(bg).astype(int)
    assert np.abs(a[145:155, 195:205] - 120).max() <= 6    # 真ん中の黒が消えた


def test_ぼかしは縁だけで内側は画像のまま(tmp_path):
    import numpy as np
    from PIL import Image
    g, fr = _bg_site(tmp_path)
    Image.fromarray(np.full((200, 300, 3), 200, np.uint8)).save(g["images"][0]["file"])
    bg, _ = K.compose_background(g, fr, tmp_path, [K.parse_layer("0,feather=2")])
    a = np.asarray(bg).astype(int)[..., 0]
    assert abs(a[150, 200] - 200) <= 1                    # 真ん中
    edge = a[150, 52]                                     # 左端（x=-15m）から 0.2m 内側
    assert 90 < edge < 200                                # 縁はなじむ途中


@pytest.mark.parametrize("dx,dy", [(0.0, 0.0), (1.0, 0.0), (0.0, 0.5), (-0.8, -0.3)])
def test_二枚のずれを測る(tmp_path, dx, dy):
    g, _ = _bg_site(tmp_path, 2)
    g["images"][1]["corners_m"] = [[x + dx, y + dy] for x, y in g["images"][1]["corners_m"]]
    import shutil
    shutil.copy(g["images"][0]["file"], g["images"][1]["file"])
    ex, ny, _ = K.layer_offset_m(g, tmp_path, 0, 1)
    assert ex == pytest.approx(dx, abs=0.15) and ny == pytest.approx(dy, abs=0.15)
    ex, ny, _ = K.layer_offset_m(g, tmp_path, 0, 1, (dx, dy))   # ずらして測り直すと 0
    assert abs(ex) < 0.15 and abs(ny) < 0.15


# ---------------------------------------------------------------- 丸番号を誘導員に重ねない（2026-12-07 間島橋：東の誘導員が Y の下に）
def _overlaps(x, y, d, boxes):
    r = d / 2
    return any(x + r > a and x - r < c and y + r > b and y - r < e for a, b, c, e in boxes)


@pytest.mark.parametrize("prefer,box,d", list(itertools.product(
    [(1, 0), (0, -1), (-1, 1), (0, 0)],                         # 外へ逃がす向き（0 = 向きなし）
    [(-2, -2, 2, 2), (-1, -8, 1, 0), (0, -3, 6, 3), (-5, -1, 5, 1)],  # 誘導員の絵の箱
    [4.5, 7.0])))
def test_丸は誘導員の箱から逃げる(prefer, box, d):
    x, y = K.free_spot(0.0, 0.0, d, prefer, [box])
    assert not _overlaps(x, y, d, [box])
    assert math.hypot(x, y) <= 15.0


def test_重ならなければ動かさない():
    assert K.free_spot(10.0, 10.0, 5.0, (1, 0), [(-2, -2, 2, 2)]) == (10.0, 10.0)


def test_向きがあればまずその向きへ逃がす():
    x, y = K.free_spot(0.0, 0.0, 4.0, (1, 0), [(-2, -2, 2, 2)])
    assert y == 0.0 and x > 0


# ---------------------------------------------------------------- 寸法で書く工事の島・停止の島と、反対車線（opposite）
def _cross_site(joint_y: float, dir_: str, head: float = 25.0, stop_n: float = 6.0, stop_s: float = 3.0,
                corner_guard: bool = False):
    """南北・東西のまっすぐな十字路。南北の道の上 y=joint_y にジョイント（西の車線から東の車線まで）"""
    return {
        "roads": {"南北": {"pts": [[0, -150], [0, 150]]}, "東西": {"pts": [[-150, 0], [150, 0]]}},
        "sides": {"南側": {"road": "南北", "toward": "始点", "stop": stop_s, "in": [3.0], "out": [3.0]},
                  "北側": {"road": "南北", "toward": "終点", "stop": stop_n, "in": [3.0], "out": [3.0]},
                  "西側": {"road": "東西", "toward": "始点", "stop": 4.0, "in": [3.0], "out": [3.0]},
                  "東側": {"road": "東西", "toward": "終点", "stop": 4.0, "in": [3.0], "out": [3.0]}},
        "lines": {"ジョイント": [[-3.0, joint_y], [3.0, joint_y]]},
        "islands": [{"name": "工事の島", "kind": "closure", "road": "南北", "dir": dir_, "work": "ジョイント",
                     "head": head, "tail": 2.0, "taper": 5.0, "margin": 0.3},
                    {"name": "小さい島_北" if dir_ == "始点→終点" else "小さい島_南", "kind": "stop", "for": "工事の島",
                     "gap": 25.0}],
        "guards": [{"name": "南側", "island": "工事の島" if dir_ == "始点→終点" else "小さい島_南", "end": "頭", "r": 0.5},
                   {"name": "北側", "island": "小さい島_北" if dir_ == "始点→終点" else "工事の島", "end": "頭", "r": 0.5},
                   {"name": "東の堤防", "side": "東側", "s": ["停止線", 2], "t": ["車道端", -1.0]}]
                  + ([{"name": "西の堤防", "island": "工事の島", "end": "上流の角", "r": 0.5}] if corner_guard else []),
        "sign_sets": [{"side": "東側", "guard": "東の堤防", "kinds": ["停止位置"], "gap": 15},
                      {"side": "西側", "start": ["停止線", 6], "kinds": ["停止位置"], "gap": 15}],
    }


JOINTS = [-1.0, -10.0, -30.0, 2.0, 12.0]        # 交差点の中・南の橋の上（近い・遠い）・北
CROSS_JOINTS = [-1.0, 2.0]                       # 1回目も2回目も工事の島が交差点をまたぐ（角に誘導員が立てる）
DIRS = ["始点→終点", "終点→始点"]
HEADS = [15.0, 25.0]


@pytest.mark.parametrize("joint,dir_,head", list(itertools.product(JOINTS, DIRS, HEADS)))
def test_工事の島は閉じる車線の側にあり施工箇所を覆う(joint, dir_, head):
    from shapely.geometry import Point, Polygon
    plan = K.site_plan(_cross_site(joint, dir_, head))
    isl = next(i for i in plan["islands"] if i["name"] == "工事の島")
    xs = [p[0] for p in isl["pts"]]
    if dir_ == "始点→終点":                    # 北行き＝左側通行で西の車線
        assert max(xs) <= 0.31 and min(xs) < -2
    else:
        assert min(xs) >= -0.31 and max(xs) > 2
    lane_x = -1.5 if dir_ == "始点→終点" else 1.5
    assert Polygon(isl["pts"]).buffer(0.01).contains(Point(lane_x, joint))      # 施工箇所を覆う
    ys = [p[1] for p in isl["pts"]]
    tip = ys[0]
    info = plan["island_info"]["工事の島"]
    if not info["頭を停止線の外まで延ばした"]:
        assert tip == pytest.approx(joint - head if dir_ == "始点→終点" else joint + head, abs=0.05)
    else:                                       # 頭が交差点の中に掛かる時は停止線の外から絞る
        assert (tip <= -3.0 - 5.0 + 0.05) if dir_ == "始点→終点" else (tip >= 6.0 + 5.0 - 0.05)
    info = plan["island_info"]["工事の島"]
    tail = info["範囲"][1] if dir_ == "始点→終点" else info["範囲"][0]
    assert not (-3.0 < tail - (5.0 if dir_ == "始点→終点" else -5.0) < 6.0)    # 尻の起点は交差点の中に無い


@pytest.mark.parametrize("joint,dir_", list(itertools.product(JOINTS, DIRS)))
def test_停止の島は反対の車線で工事の島から決めた間をあける(joint, dir_):
    plan = K.site_plan(_cross_site(joint, dir_))
    stop = next(i for i in plan["islands"] if i["name"].startswith("小さい島"))
    xs = [p[0] for p in stop["pts"]]
    if dir_ == "始点→終点":                    # 南行きの車を止める＝東の車線
        assert min(xs) >= -0.01
    else:
        assert max(xs) <= 0.01
    gaps = dict(((a, b), d) for a, b, d in K.island_gaps(plan["islands"]))
    d = next(v for k, v in gaps.items() if "工事の島" in k)
    assert 22.0 <= d <= 27.0


@pytest.mark.parametrize("joint,dir_", list(itertools.product(CROSS_JOINTS, DIRS)))
def test_反対車線を2回作ると元に戻る(joint, dir_):
    s = _cross_site(joint, dir_, corner_guard=True)
    back = K.opposite_site(K.opposite_site(s))
    a, b = K.site_plan(s), K.site_plan(back)
    assert a["islands"] == b["islands"]
    assert [(g["name"], g["x"], g["y"]) for g in a["guards"]] == [(g["name"], g["x"], g["y"]) for g in b["guards"]]


@pytest.mark.parametrize("joint", CROSS_JOINTS)
def test_反対車線は誘導員と横の道の看板を入れ替える(joint):
    s = _cross_site(joint, "始点→終点", corner_guard=True)
    t = K.opposite_site(s)
    p1, p2 = K.site_plan(s), K.site_plan(t)
    w1 = next(i for i in p1["islands"] if i["name"] == "工事の島")
    w2 = next(i for i in p2["islands"] if i["name"] == "工事の島")
    assert max(p[0] for p in w1["pts"]) <= 0.31 and min(p[0] for p in w2["pts"]) >= -0.31   # 西 → 東
    assert any(i["name"] == "小さい島_南" for i in p2["islands"])
    g1 = {g["name"]: (g["x"], g["y"]) for g in p1["guards"]}
    g2 = {g["name"]: (g["x"], g["y"]) for g in p2["guards"]}
    assert g1["南側"][1] < 0 and g2["南側"][1] < 0 and g1["北側"][1] > 0 and g2["北側"][1] > 0   # 名前の側に立つ
    assert g1["東の堤防"][0] > 0 and g2["西の堤防"][0] < 0       # 横の道の上に立つ人は反対の道へ
    assert g2["東の堤防"][0] > -0.01                              # 角の人は東の車線（工事の島の中）
    sets = {st["side"]: st for st in t["sign_sets"]}
    assert sets["西側"].get("guard") == "西の堤防" and "start" in sets["東側"]


@pytest.mark.parametrize("joint,dir_", list(itertools.product(JOINTS, DIRS)))
def test_反対車線の工事の島は同じ範囲で左右に単純反転(joint, dir_):
    # 規制替えの手間を最小に：範囲（南北の端）は1回目のまま、車線だけ反対（2026-12-07 ユーザー指摘）
    s = _cross_site(joint, dir_)
    w1 = next(i for i in K.site_plan(s)["islands"] if i["name"] == "工事の島")
    w2 = next(i for i in K.site_plan(K.opposite_site(s))["islands"] if i["name"] == "工事の島")
    a = sorted((round(-x, 2), round(y, 2)) for x, y in w1["pts"])
    b = sorted((round(x, 2), round(y, 2)) for x, y in w2["pts"])
    assert a == b


@pytest.mark.parametrize("joint,dir_", list(itertools.product(JOINTS, DIRS)))
def test_反対車線の停止の島は開いた車線の車が来る側に(joint, dir_):
    s = _cross_site(joint, dir_)
    p2 = K.site_plan(K.opposite_site(s))
    w = next(i for i in p2["islands"] if i["name"] == "工事の島")
    st = next(i for i in p2["islands"] if i["name"].startswith("小さい島"))
    wy = [p[1] for p in w["pts"]]; sy = [p[1] for p in st["pts"]]
    if dir_ == "始点→終点":      # 2回目は南行きを閉じる → 北行きの車を南で止める
        assert max(sy) <= min(wy) and min(p[0] for p in st["pts"]) <= 0.01 and max(p[0] for p in st["pts"]) <= 0.01
    else:
        assert min(sy) >= max(wy) and min(p[0] for p in st["pts"]) >= -0.01


def test_交差点をまたがない工事の島には角が無い():
    s = _cross_site(-30.0, "始点→終点", corner_guard=True)
    with pytest.raises(ValueError, match="上流の角"):
        K.site_plan(s)


def test_closure_は端の名前が無いとエラー():
    s = _cross_site(-10.0, "始点→終点")
    s["guards"][0]["end"] = "まんなか"
    with pytest.raises(ValueError):
        K.site_plan(s)


@pytest.mark.parametrize("xy", [[0, 0], [14.6, 7.0], [-30.5, -2.25]])
def test_点を方眼の座標でじかに書ける(xy):
    # 予告看板は縛れる電柱・支柱の所に置く。その位置は航空写真・ストリートビューで読んだ座標で書く（2026-12-07）
    assert K.site_point({}, {}, {"xy": xy, "what": "電柱"}) == (float(xy[0]), float(xy[1]))


@pytest.mark.parametrize("order", list(__import__("itertools").permutations(_FOUR)), ids="・".join)
def test_番号は誘導員から近い順で停止位置が1(order):
    # 停止位置の無い側のセットが先に並んでも、停止位置が①、あとは誘導員から近い順
    dist = {"停止位置": 0.0, "御協力お願い": 8.0, "片側交互通行": 16.0, "50m先工事中": 50.0}
    side_a = [{"kind": k, "from_guard": dist[k] + 2} for k in order if k != "停止位置"]
    side_b = [{"kind": k, "from_guard": dist[k]} for k in order]
    nums = K.sign_numbers(side_a + side_b)
    assert [nums[k][1] for k in sorted(dist, key=dist.get)] == ["1", "2", "3", "4"]


@pytest.mark.parametrize("cx", [-40.0, 0.0, 40.0])
def test_看板そろえは交差点の中心から遠い方(cx):
    near = {"side": "南側", "kind": "片側交互通行", "x": cx, "y": -20.0}
    farr = {"side": "南側", "kind": "片側交互通行", "x": cx, "y": -35.0}
    p1 = {"center": [cx, 0.0], "signs": [dict(near)]}
    p2 = {"center": [cx, 0.0], "signs": [dict(farr)]}
    K.share_signs([p1, p2])
    assert p1["signs"][0]["y"] == p2["signs"][0]["y"] == -35.0


def test_番号は横の道の片側交互通行が近くても本線の並び():
    main = [{"kind": k, "from_guard": d} for k, d in (("停止位置", 0), ("御協力お願い", 8), ("片側交互通行", 16), ("50m先工事中", 50))]
    levee = [{"kind": "片側交互通行", "from_guard": 0.0}]
    nums = K.sign_numbers(levee + main)
    assert [nums[k][1] for k in ("停止位置", "御協力お願い", "片側交互通行", "50m先工事中")] == ["1", "2", "3", "4"]


@pytest.mark.parametrize("counts", [{}, {"コーン": 20, "LED矢印板": 6, "バルーンライト": 4, "回転灯": 2}])
def test_保安施設の数は図に描かずに指定できる(counts):
    s = _cross_site(-1, "始点→終点")
    if counts:
        s["device_counts"] = counts
    p = K.site_plan(s)
    assert p["device_counts"] == counts and p["devices"] == []
    assert K.site_plan(K.opposite_site(s))["device_counts"] == counts


@pytest.mark.parametrize("how", ["なし", "図に置く", "数だけ"])
@pytest.mark.parametrize("page_devices", [False, True])
def test_規制車は置いた時か数を言われた時だけ凡例に出て枠に収まる(tmp_path, how, page_devices):
    """2026-12-07 中之瀬橋、ユーザー「電光板つんだ規制車を２台配備した方が良い。暗い場所が多い」"""
    from PIL import Image
    from pptx import Presentation
    from pptx.util import Emu
    import types
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    parts = tmp_path / "parts"; parts.mkdir()
    for f in set(K.SIGN_FILES.values()) | {f for f, _ in K.TRAY_SAFETY} | set(K.DEVICE_FILES.values()):
        Image.new("RGB", (60, 40), (255, 255, 255)).save(parts / f)
    plan = {"islands": [], "guards": [], "lines": [], "signs": [], "devices": []}
    if how == "図に置く":
        plan["devices"] = [{"kind": "規制車", "x": -5.0, "y": 0.0}, {"kind": "規制車", "x": 5.0, "y": 0.0}]
    if how == "数だけ":
        plan["device_counts"] = {"規制車": 2}
    (tmp_path / "plan.json").write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
    (tmp_path / "spec.json").write_text(json.dumps({"out": "out.pptx", "parts": "parts", "tray": True, "pages": [
        {"title": "t", "grid": "g", "plan": "plan.json", "window": [-20, -20, 20, 20], "devices": page_devices}]}, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json")))
    shapes = list(Presentation(tmp_path / "out.pptx").slides[0].shapes)
    count = [s for s in shapes if s.name == "保安枚数_規制車(電光板)"]
    if how == "なし":
        assert count == []
    else:
        assert [s.text_frame.text for s in count] == ["2台"]
    # 保安施設の凡例は枠（x 10〜126mm）からはみ出さない
    for s in shapes:
        if s.name.startswith("保安枚数_") or s.name.startswith("部品_"):
            assert Emu(s.left).mm >= 10 - 0.01 and Emu(s.left + s.width).mm <= 126 + 0.01, s.name
    on_map = [s for s in shapes if s.name == "保安_規制車"]
    assert len(on_map) == (2 if how == "図に置く" and page_devices else 0)


@pytest.mark.parametrize("where", ["中", "半分外", "外"])
def test_施工範囲は青で描き枠の外は切る(tmp_path, where):
    from PIL import Image
    from pptx import Presentation
    import types
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    x0 = {"中": -5.0, "半分外": 15.0, "外": 200.0}[where]   # 窓は紙の縦横比に合わせて広がるので「外」は遠くに
    plan = {"islands": [], "guards": [], "lines": [], "signs": [],
            "areas": [{"name": "施工範囲", "pts": [[x0, -1], [x0 + 10, -1], [x0 + 10, 1], [x0, 1]]}]}
    (tmp_path / "plan.json").write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
    (tmp_path / "spec.json").write_text(json.dumps({"out": "out.pptx", "pages": [
        {"title": "t", "grid": "g", "plan": "plan.json", "window": [-20, -20, 20, 20]}]}, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json")))
    names = [s.name for s in Presentation(tmp_path / "out.pptx").slides[0].shapes]
    assert names.count("範囲_施工範囲") == (0 if where == "外" else 1)


@pytest.mark.parametrize("window", [[-20, -20, 20, 20], [-30, -5, 30, 5], [-5, -30, 5, 30]])
def test_航空写真はスライドの背景に敷き図形にしない(tmp_path, window):
    """Google スライドで島の上をクリックすると写真が選ばれ頂点編集できなかった（2026-12-08）。
    写真は p:bg の画像塗りにし、地図の枠の位置に写真・それ以外は白、が保たれることを見る"""
    import io, sys, types
    from pathlib import Path
    from PIL import Image
    from pptx import Presentation
    from pptx.enum.shapes import MSO_SHAPE_TYPE
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (200, 30, 30)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    plan = {"islands": [{"name": "工事の島", "pts": [[-3, -1], [3, -1], [3, 1], [-3, 1]]}], "guards": [], "lines": [], "signs": []}
    (tmp_path / "plan.json").write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
    (tmp_path / "spec.json").write_text(json.dumps({"out": "out.pptx", "pages": [
        {"title": "t", "grid": "g", "plan": "plan.json", "window": window}]}, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json")))
    prs = Presentation(tmp_path / "out.pptx"); sl = prs.slides[0]
    assert not [s for s in sl.shapes if s.shape_type == MSO_SHAPE_TYPE.PICTURE and s.name.startswith("背景")]
    sys.path.insert(0, str(Path.home() / "construction-skills" / "kiseizu-shitaji" / "scripts"))
    import pptx_to_pdf
    blob = pptx_to_pdf.slide_background(sl)
    assert blob is not None
    im = Image.open(io.BytesIO(blob)).convert("RGB")
    assert abs(im.size[0] / im.size[1] - prs.slide_width / prs.slide_height) < 0.01
    isl = next(s for s in sl.shapes if s.name == "島_工事の島")
    cx, cy = (isl.left + isl.width / 2) / prs.slide_width, (isl.top + isl.height / 2) / prs.slide_height
    r, gg, b = im.getpixel((int(cx * im.size[0]), int(cy * im.size[1])))
    assert r > 150 and gg < 80 and b < 80           # 島の下は写真
    assert im.getpixel((im.size[0] // 2, im.size[1] - 3)) == (255, 255, 255) or min(im.getpixel((im.size[0] // 2, im.size[1] - 3))) > 245
    pptx_to_pdf.convert(tmp_path / "out.pptx")
    import fitz
    pg = fitz.open(tmp_path / "out.pdf")[0]
    pix = pg.get_pixmap(dpi=40); x, y = int(cx * pix.width), int(cy * pix.height)
    pr, pgc, pb = pix.pixel(x, int(cy * pix.height) - int(isl.height / prs.slide_height * pix.height))  # 島のすぐ上（写真だけ）
    assert pr > 150 and pgc < 80 and pb < 80           # PDF にも写真が出る


@pytest.mark.parametrize("extra", ["なし", "手で足した図形"])
def test_bg_to_slide_は写真だけ背景に移し他の図形は残す(tmp_path, extra):
    import io, types
    from PIL import Image
    from pptx import Presentation
    from pptx.util import Mm
    from pptx.enum.shapes import MSO_SHAPE
    prs = Presentation(); prs.slide_width, prs.slide_height = Mm(420), Mm(297)
    sl = prs.slides.add_slide(prs.slide_layouts[6])
    buf = io.BytesIO(); Image.new("RGB", (400, 200), (200, 30, 30)).save(buf, "PNG"); buf.seek(0)
    sl.shapes.add_picture(buf, Mm(10), Mm(14), Mm(400), Mm(200)).name = "背景_航空写真"
    sl.shapes.add_shape(MSO_SHAPE.RECTANGLE, Mm(100), Mm(100), Mm(20), Mm(10)).name = "島_工事の島"
    if extra != "なし":
        sl.shapes.add_shape(MSO_SHAPE.OVAL, Mm(50), Mm(50), Mm(5), Mm(5)).name = "引出線_手描き"
    p = tmp_path / "a.pptx"; prs.save(p)
    before = [s.name for s in sl.shapes if s.name != "背景_航空写真"]
    K.cmd_bg_to_slide(types.SimpleNamespace(pptx=str(p), out=None))
    sl2 = Presentation(p).slides[0]
    assert [s.name for s in sl2.shapes] == before
    from lxml import etree
    assert sl2._element.find(".//{http://schemas.openxmlformats.org/drawingml/2006/main}blipFill/{http://schemas.openxmlformats.org/drawingml/2006/main}blip") is not None


def _editable_case(tmp_path, kind, where, pages=1):
    import types
    from PIL import Image
    g = tmp_path / "g"; g.mkdir()
    Image.new("RGB", (400, 400), (128, 128, 128)).save(g / "background.png")
    (g / "grid.json").write_text(json.dumps({"name": "t", "lat0": 33, "lon0": 130.7, "half_w": 40, "half_h": 40, "res": 0.2,
                                             "background": "background.png", "sources": ["テスト"]}), encoding="utf-8")
    x0 = {"中": -5.0, "半分外": 35.0}[where]   # 窓は紙の縦横比で広がるが方眼の端（±40m）で止まる
    pts = [[x0, -2.0], [x0 + 8, -3.0], [x0 + 10, 2.0], [x0 + 1, 3.0]]
    plan = {"islands": [], "guards": [], "lines": [], "signs": [], "areas": []}
    plan["islands" if kind == "島" else "areas"].append({"name": "工事の島", "pts": pts})
    (tmp_path / "plan.json").write_text(json.dumps(plan, ensure_ascii=False), encoding="utf-8")
    pg = {"title": "t", "grid": "g", "plan": "plan.json", "window": [-20, -20, 20, 20]}
    (tmp_path / "spec.json").write_text(json.dumps({"out": "out.pptx", "pages": [pg] * pages}, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json"), editable=True))
    return pts


def _move_vertex(sh, k, dx_emu, which="両方"):
    """編集用の多角形の k 番目の頂点（配置表の順）を右へ動かす。パスは [q0, q1, ..., q(n-1), q0]。
    始点の角は点が2つ重なる：which="先"/"後" でその片方だけ動かす（Google スライドで片方だけつかんだ時）"""
    from pptx.oxml.ns import qn
    els = [e for e in sh._element.spPr.find(qn("a:custGeom")).find(qn("a:pathLst"))[0] if e.tag in (qn("a:moveTo"), qn("a:lnTo"))]
    idx = [k] if k else {"両方": [0, len(els) - 1], "先": [0], "後": [len(els) - 1]}[which]
    for i in idx:
        pt = els[i].find(qn("a:pt")); pt.set("x", str(int(pt.get("x")) + dx_emu))


@pytest.mark.parametrize("kind,where,move", list(itertools.product(["島", "範囲"], ["中", "半分外"], ["なし", "1点", "始点両方", "始点の先だけ", "始点の後だけ", "2ページとも"])))
@pytest.mark.parametrize("renamed", [False, True])
def test_編集用は閉じない多角形で描き_動かした頂点を配置表に戻す(tmp_path, kind, where, move, renamed):
    """renamed: Google スライドで保存し直すと図形の名前が「Google Shape;N;pK」に変わる（2026-12-08 中之瀬橋）。名前が無くても描いた順で読む"""
    import types
    from pptx import Presentation
    from pptx.oxml.ns import qn
    from pptx.util import Mm
    pts = _editable_case(tmp_path, kind, where, pages=2 if move == "2ページとも" else 1)
    out = tmp_path / "out_編集用.pptx"
    prs = Presentation(out)
    name = f"{kind}_工事の島"
    shapes = [next(s for s in sl.shapes if s.name == name) for sl in prs.slides]
    edit = [json.loads(sl.notes_slide.notes_text_frame.text)["kiseizu"]["edit"] for sl in prs.slides]
    closes = [len(list(s._element.iter(qn("a:close")))) for s in shapes]
    if where == "半分外":                        # 枠からはみ出す形は切って描き、直せる形にしない（切った形を書き戻すと元が壊れる）
        assert all(e == [] for e in edit) and all(c == 1 for c in closes)
    else:                                        # close があると Google スライドで頂点を動かせない
        assert all(e == [name] for e in edit) and all(c == 0 for c in closes)
    k = 0 if move.startswith("始点") else 1
    if move != "なし":
        _move_vertex(shapes[0], k, Mm(10), {"始点の先だけ": "先", "始点の後だけ": "後"}.get(move, "両方"))
        if move == "2ページとも":
            _move_vertex(shapes[1], k, Mm(4))
    if renamed:
        for j, sl in enumerate(prs.slides):
            for i, s_ in enumerate(sl.shapes):
                s_.name = f"Google Shape;{100 + i};p{j + 1}"
    if move != "なし" or renamed:
        prs.save(out)
    K.cmd_pull_slides(types.SimpleNamespace(pptx=str(out), spec=str(tmp_path / "spec.json")))
    got = json.loads((tmp_path / "plan.json").read_text(encoding="utf-8"))["islands" if kind == "島" else "areas"][0]["pts"]
    if where == "半分外":
        assert got == pts; return
    scale = json.loads(prs.slides[0].notes_slide.notes_text_frame.text)["kiseizu"]["scale"]
    assert len(got) == len(pts)
    for i, (p, q) in enumerate(zip(got, pts)):
        dx = 10 / scale if (i == k and move != "なし") else 0.0
        assert abs(p[0] - (q[0] + dx)) < 0.01 and abs(p[1] - q[1]) < 0.01


@pytest.mark.parametrize("form,start", list(itertools.product(["close", "始点に戻る"], range(4))))
@pytest.mark.parametrize("norm", [False, True])
def test_多角形の点を読む_Googleが書き出す形の違いを吸収(form, start, norm):
    """Google が書き出し直す時に close を付ける・始点を変える・座標を 21600 に正規化する、のどれでも同じ点が読める"""
    from pptx import Presentation
    from pptx.oxml.ns import qn
    from pptx.util import Mm
    prs = Presentation(); sl = prs.slides.add_slide(prs.slide_layouts[6])
    q = [(Mm(20), Mm(30)), (Mm(90), Mm(20)), (Mm(100), Mm(130)), (Mm(30), Mm(150))]
    q = q[start:] + q[:start]
    if form == "close":
        path, close = q, True
    else:
        path, close = q + [q[0]], False
    fb = sl.shapes.build_freeform(*path[0], scale=1.0); fb.add_line_segments(path[1:], close=close)
    sh = fb.convert_to_shape()
    if norm:
        pe = sh._element.spPr.find(qn("a:custGeom")).find(qn("a:pathLst"))[0]
        W, H = int(pe.get("w")), int(pe.get("h"))
        for pt in pe.iter(qn("a:pt")):
            pt.set("x", str(round(int(pt.get("x")) * 21600 / W))); pt.set("y", str(round(int(pt.get("y")) * 21600 / H)))
        pe.set("w", "21600"); pe.set("h", "21600")
    got = K.polygon_points(sh)
    want = [(x / 36000, y / 36000) for x, y in q]
    assert len(got) == 4
    r = min(range(4), key=lambda r: math.dist(got[r], want[0]))     # 始点は読み方で変わる、並びは同じ
    got = got[r:] + got[:r]
    for g, w in zip(got, want):
        assert abs(g[0] - w[0]) < 0.02 and abs(g[1] - w[1]) < 0.02


def test_編集用もPDFにできる(tmp_path):
    import sys
    from pathlib import Path
    _editable_case(tmp_path, "島", "中")
    sys.path.insert(0, str(Path.home() / "construction-skills" / "kiseizu-shitaji" / "scripts"))
    import pptx_to_pdf
    pptx_to_pdf.convert(tmp_path / "out_編集用.pptx")
    assert (tmp_path / "out_編集用.pdf").stat().st_size > 1000


@pytest.mark.parametrize("titles", [["t 広域", "t 拡大"], ["t 拡大", "t 広域"], ["t 広域", "t 広域2"]])
def test_編集用の直せる形は拡大ページだけ_拡大が無ければ全部(tmp_path, titles):
    import types
    from pptx import Presentation
    from pptx.oxml.ns import qn
    _editable_case(tmp_path, "島", "中", pages=2)
    spec = json.loads((tmp_path / "spec.json").read_text(encoding="utf-8"))
    for pg, t in zip(spec["pages"], titles):
        pg["title"] = t
    (tmp_path / "spec.json").write_text(json.dumps(spec, ensure_ascii=False), encoding="utf-8")
    K.cmd_sheet(types.SimpleNamespace(spec=str(tmp_path / "spec.json"), editable=True))
    prs = Presentation(tmp_path / "out_編集用.pptx")
    for sl, t in zip(prs.slides, titles):
        sh = [s for s in sl.shapes if s.name == "島_工事の島"]
        want = "拡大" in t or not any("拡大" in x for x in titles)
        note = sl.notes_slide.notes_text_frame.text if sl.has_notes_slide else ""
        edit = json.loads(note)["kiseizu"]["edit"] if note else []
        assert len(sh) == 1 and edit == (["島_工事の島"] if want else [])
        assert len(list(sh[0]._element.iter(qn("a:close")))) == (0 if want else 1)


@pytest.mark.parametrize("extra", [0, 1])
def test_名前が消えて多角形の数が合わない時は読まない(tmp_path, extra):
    """名前が消え、直せる形の数と多角形の数が違う時は、取り違えるので配置表を変えない（extra=0 は合う時の対照）"""
    import types
    from pptx import Presentation
    from pptx.util import Mm
    pts = _editable_case(tmp_path, "島", "中", pages=1)
    out = tmp_path / "out_編集用.pptx"
    prs = Presentation(out); sl = prs.slides[0]
    sh = next(s for s in sl.shapes if s.name == "島_工事の島")
    _move_vertex(sh, 1, Mm(10))
    if extra:
        fb = sl.shapes.build_freeform(Mm(1), Mm(1), scale=1.0); fb.add_line_segments([(Mm(5), Mm(1)), (Mm(5), Mm(5))]); fb.convert_to_shape()
    for i, s_ in enumerate(sl.shapes):
        s_.name = f"Google Shape;{100 + i};p1"
    prs.save(out)
    K.cmd_pull_slides(types.SimpleNamespace(pptx=str(out), spec=str(tmp_path / "spec.json")))
    got = json.loads((tmp_path / "plan.json").read_text(encoding="utf-8"))["islands"][0]["pts"]
    assert (got == pts) == bool(extra)


def test_format_sourcesはGoogleマップ表記を著作権表記に統一する():
    assert K.format_sources(["国土地理院 シームレス空中写真", "Google マップ"], year=2026) == "背景：国土地理院 シームレス空中写真、©2026 Google"
    assert K.format_sources(["国土地理院", "©2026 Google", "Google マップ"], year=2026) == "背景：国土地理院、©2026 Google"
    assert K.format_sources(["テスト"], year=2026) == "背景：テスト"


def test_parse_google_maps_urlはz表記とm表記の両方からmppを算出する():
    lat, lon, mpp_z = K.parse_google_maps_url("https://www.google.com/maps/@32.76452,130.7526,20z/data=!3m1!1e3", 0, 0, 18, 2160)
    assert abs(lat - 32.76452) < 1e-6 and abs(lon - 130.7526) < 1e-6
    assert abs(mpp_z - 0.1255) < 0.001
    lat2, lon2, mpp_m = K.parse_google_maps_url("https://www.google.com/maps/@32.76452,130.7526,271m/data=!3m1!1e3", 0, 0, 18, 2160)
    assert abs(lat2 - 32.76452) < 1e-6 and abs(lon2 - 130.7526) < 1e-6
    assert abs(mpp_m - mpp_z) < 0.001


def test_align_image_to_fgdは既知の平行移動シフトを復元できる():
    import numpy as np
    import cv2
    # Create synthetic road edges at x=-5, x=+5, y=-4, y=+4 in [-40..40, -40..40]
    W, H = 640, 640
    xl, xr, yb, yt = -40.0, 40.0, -40.0, 40.0
    true_dx, true_dy = -1.5, -2.25  # image must shift by (true_dx, true_dy) to match FGD
    # So image features are currently drawn at (x - true_dx, y - true_dy)
    img = np.full((H, W, 3), 80, dtype=np.uint8)
    def m2px(x, y):
        return (int(round((x - xl) / (xr - xl) * (W - 1))), int(round((yt - y) / (yt - yb) * (H - 1))))
    # Draw bright road rectangle shifted by (-true_dx, -true_dy)
    cv2.rectangle(img, m2px(-5.0 - true_dx, 30.0 - true_dy), m2px(5.0 - true_dx, -30.0 - true_dy), (200, 200, 200), -1)
    cv2.rectangle(img, m2px(-30.0 - true_dx, 4.0 - true_dy), m2px(30.0 - true_dx, -4.0 - true_dy), (200, 200, 200), -1)
    polylines = [
        [(-5.0, -30.0), (-5.0, 30.0)],
        [(5.0, -30.0), (5.0, 30.0)],
        [(-30.0, -4.0), (30.0, -4.0)],
        [(-30.0, 4.0), (30.0, 4.0)],
    ]
    dx, dy, sc = K.align_image_to_fgd(img, xl, xr, yb, yt, polylines, max_shift_m=4.0, grid_res=0.25)
    assert abs(dx - true_dx) <= 0.25, f"dx={dx} != {true_dx}"
    assert abs(dy - true_dy) <= 0.25, f"dy={dy} != {true_dy}"
    assert sc > 0


def test_resample_to_gridは指定解像度の画像を返す():
    import numpy as np
    img = np.full((200, 300, 3), 128, dtype=np.uint8)
    out = K.resample_to_grid(img, -30, 30, -20, 20, 0.0, 0.0, 20.0, 10.0, 0.5)
    assert out.size == (80, 40)


# ---------------------------------------------------------------- 路線図 DXF（route-dxf）

# 2本の折れ線の出会い方 × 並べる順（入れ替えても同じ点が出るか）
MEETS = {
    "十字": ([(-10, 0), (10, 0)], [(0, -10), (0, 10)], [(0, 0)]),
    "T字": ([(-10, 0), (10, 0)], [(3, 0), (3, 10)], [(3, 0)]),
    "L字（端どうし）": ([(-10, 0), (0, 0)], [(0, 0), (0, 10)], [(0, 0)]),
    "一直線につながる": ([(-10, 0), (0, 0)], [(0, 0), (10, 0)], [(0, 0)]),
    "離れている": ([(-10, 0), (10, 0)], [(-10, 5), (10, 5)], []),
    "折れ線の折れ点で交わる": ([(-10, -10), (0, 0), (10, -10)], [(0, -5), (0, 10)], [(0, 0)]),
}


@pytest.mark.parametrize("kind,order", list(itertools.product(MEETS, ["そのまま", "入れ替え"])))
def test_中心線の出会う点(kind, order):
    a, b, want = MEETS[kind]
    lines = [a, b] if order == "そのまま" else [b, a]
    got = K.line_meets(lines)
    assert len(got) == len(want), (kind, got)
    for w in want:
        assert any(math.dist(w, g) < 1e-6 for g in got), (kind, got)


def test_1本の折れ線の中の折れ点は出会いに数えない():
    assert K.line_meets([[(0, 0), (10, 0), (10, 10), (20, 10)]]) == []


@pytest.mark.parametrize("d,max_d,moved", [(5.0, 40.0, True), (39.9, 40.0, True), (40.1, 40.0, False), (5.0, 0.0, False)])
def test_施工箇所は近い交差点にだけ合わせる(d, max_d, moved):
    q, m = K.snap_site((d, 0.0), [(0.0, 0.0), (500.0, 0.0)], max_d)
    if moved:
        assert q == (0.0, 0.0) and m == pytest.approx(d)
    else:
        assert q == (d, 0.0) and m is None


def test_施工箇所の書き方():
    assert K.parse_site("丸1:32.7684,130.77515") == ("丸1", 32.7684, 130.77515)


def _fake_grid(tmp_path):
    from PIL import Image
    g = {"name": "試し", "lat0": 32.77, "lon0": 130.78, "half_w": 100.0, "half_h": 60.0, "res": 0.5,
         "background": "background.png", "background_placement": {"x": -100.0, "y": -60.0, "w": 200.0, "h": 120.0},
         "sources": ["基盤地図情報", "OpenStreetMap", "Google"]}
    (tmp_path / "grid.json").write_text(json.dumps(g, ensure_ascii=False), encoding="utf-8")
    Image.new("RGB", (400, 240), (40, 80, 40)).save(tmp_path / "background.png")
    doc = ezdxf.new("R2010")
    for n in ("道路の端", "道路中心線_OSM", "方眼"):
        doc.layers.add(n)
    m = doc.modelspace()
    m.add_lwpolyline([(-90, 0), (90, 0)], dxfattribs={"layer": "道路中心線_OSM"})
    m.add_lwpolyline([(20, -50), (20, 50)], dxfattribs={"layer": "道路中心線_OSM"})
    m.add_lwpolyline([(-90, 3), (90, 3)], dxfattribs={"layer": "道路の端"})
    m.add_line((0, -60), (0, 60), dxfattribs={"layer": "方眼"})
    m.add_lwpolyline([(-100, 10), (100, 10)], dxfattribs={"layer": "方眼"})
    doc.saveas(tmp_path / "grid.dxf")
    return g


def test_路線図DXFは線と写真と施工箇所を持ち方眼を持たない(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    lat, lon = fr.m2ll(26.0, 4.0)          # 交差点 (20,0) から約 7.2m
    far_lat, far_lon = fr.m2ll(-70.0, 40.0)
    out = tmp_path / "路線図.dxf"
    res = K.write_route_dxf(tmp_path, out, [("丸1", lat, lon), ("丸2", far_lat, far_lon)])
    assert res[0]["moved"] == pytest.approx(math.hypot(6, 4), abs=0.1) and (res[0]["x"], res[0]["y"]) == (20.0, 0.0)
    assert res[1]["moved"] is None and res[1]["x"] == pytest.approx(-70.0, abs=0.01)
    doc = ezdxf.readfile(out)
    msp = doc.modelspace()
    assert doc.header["$INSUNITS"] == 6
    assert doc.styles.get("Standard").dxf.font == "msgothic.ttc"   # 日本語の文字が出るフォント
    layers = {e.dxf.layer for e in msp}
    assert "方眼" not in layers and {"道路の端", "道路中心線_OSM", "AERIAL_BG", "SITE", "SITE_LABEL", "FRAME", "NOTE"} <= layers
    imgs = list(msp.query("IMAGE"))
    assert len(imgs) == 1
    im = imgs[0]
    assert tuple(im.dxf.insert)[:2] == (-100.0, -60.0)
    assert im.dxf.u_pixel[0] * 400 == pytest.approx(200.0) and im.dxf.v_pixel[1] * 240 == pytest.approx(120.0)
    assert (tmp_path / im.image_def.dxf.filename).exists()   # 相対名で DXF の横に置く
    texts = [e.dxf.text for e in msp.query("TEXT")] + [
        b.dxf.text for ins in msp.query("INSERT") for b in ins.virtual_entities() if b.dxftype() == "TEXT"
    ]
    assert "丸1" in texts and "丸2" in texts
    assert any("©" in t and "Google" in t for t in texts)      # Google のクレジットを必ず残す
    assert any("丸1" in t and "合わせた" in t for t in texts) and any("丸2" in t and "座標のまま" in t for t in texts)


@pytest.mark.parametrize("dim", [0.0, 0.55, 1.0])
def test_写真を薄くする(dim):
    from PIL import Image
    out = K.dim_image(Image.new("RGB", (2, 2), (0, 100, 255)), dim)
    r, g, b = out.getpixel((0, 0))
    assert (r, g, b) == (round(255 - 255 * dim), round(255 - 155 * dim), 255) or abs(r - (255 - 255 * dim)) <= 1


def test_路線は2か所以上を通る中心線だけ_脇道は入れない(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    a, b = fr.m2ll(20.0, 0.0), fr.m2ll(-60.0, 0.0)     # 2か所とも東西の道の上、(20,0) は南北の道との交差点
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", [("A", *a), ("B", *b)])
    route = list(ezdxf.readfile(tmp_path / "r.dxf").modelspace().query('LWPOLYLINE[layer=="ROUTE"]'))
    assert len(route) == 1 and {round(p[1], 3) for p in route[0].get_points("xy")} == {0.0}


def test_A3の路線図は広域と箇所ごとの拡大を持ち_拡大では路線と箇所名を止める(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    sites = [("田んぼ①", *fr.m2ll(20.0, 0.0)), ("田んぼ②", *fr.m2ll(-60.0, 0.0))]
    sheet = {"title": "試し路線図", "scale": 2500, "detail_scale": 500, "notes": ["※ 注記"],
             "block": {"工事名": "工事", "図面種類": "路線図", "図面名": "試し", "作成日": "令和8年12月19日"}}
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", sites, sheet=sheet)
    doc = ezdxf.readfile(tmp_path / "r.dxf")
    lay = doc.layouts.get("Layout1")
    assert (lay.dxf.paper_width, lay.dxf.paper_height) == (420, 297)
    vps = [v for v in lay.query("VIEWPORT") if v.dxf.id != 1 and v.dxf.view_height < 1000]
    wide = [v for v in vps if abs(v.dxf.view_height / v.dxf.height - 2.5) < 1e-6]
    det = [v for v in vps if abs(v.dxf.view_height / v.dxf.height - 0.5) < 1e-6]
    assert len(wide) == 1 and len(det) == 2
    assert all(set(v.frozen_layers) >= {"ROUTE", "SITE_LABEL", "SITE"} for v in det)
    assert set(wide[0].frozen_layers) <= {"AERIAL_HI", "DIM_LABEL", "MARK_LABEL"}
    texts = [e.dxf.text for e in lay.query("TEXT")]
    for t in ("試し路線図", "路線図", "1/2500", "有限会社 三雄建設", "※ 注記"):
        assert t in texts, t
    assert any(t.startswith("田んぼ① 拡大 1/500") for t in texts)


@pytest.mark.parametrize("left,right", [(3.5, -2.5), (3.0, -3.0), (2.0, -4.0)])
def test_中心線は左右の道路の端の真ん中へ寄せる(left, right):
    edges = [[(-50, left), (50, left)], [(-50, right), (50, right)], [(10, -40), (10, 40)]]   # 横切る脇道の端は無視
    got = K.center_to_edges([(-40, 0), (40, 0)], edges)
    assert all(abs(y - (left + right) / 2) < 1e-9 for _, y in got)


def test_片側しか端が無い所は中心線をそのまま():
    got = K.center_to_edges([(-40, 0), (40, 0)], [[(-50, 3.5), (50, 3.5)]])
    assert all(y == 0 for _, y in got)


def test_交差点で切れた中心線も路線に入れる(tmp_path):
    g = _fake_grid(tmp_path)
    import ezdxf as _e
    doc = _e.readfile(tmp_path / "grid.dxf")
    m = doc.modelspace()
    for e in list(m.query('LWPOLYLINE[layer=="道路中心線_OSM"]')):
        m.delete_entity(e)
    m.add_lwpolyline([(-90, 0), (20, 0)], dxfattribs={"layer": "道路中心線_OSM"})
    m.add_lwpolyline([(20, 0), (90, 0)], dxfattribs={"layer": "道路中心線_OSM"})   # ここで切れている
    m.add_lwpolyline([(20, -50), (20, 50)], dxfattribs={"layer": "道路中心線_OSM"})
    doc.saveas(tmp_path / "grid.dxf")
    fr = K.Frame(g["lat0"], g["lon0"])
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", [("A", *fr.m2ll(-60.0, 0.0)), ("B", *fr.m2ll(20.0, 0.0))])
    route = list(_e.readfile(tmp_path / "r.dxf").modelspace().query('LWPOLYLINE[layer=="ROUTE"]'))
    xs = sorted(p[0] for r in route for p in r.get_points("xy"))
    assert len(route) == 1 and xs[0] == pytest.approx(-90) and xs[-1] == pytest.approx(90)   # つないで1本


def test_車道の真ん中に食い込んだ道路の端の点は外す():
    edges = [[(-20, 3.0), (0, 3.0), (2, 0.8), (4, 3.0), (20, 3.0)], [(-20, -3.0), (20, -3.0)]]
    got, n = K.drop_edge_notches(edges, [[(-30, 0), (30, 0)]])
    assert n == 1 and (2, 0.8) not in got[0] and len(got[1]) == 2


def test_交差点の角に引っぱられず中心線はならす():
    edges = [[(-50, 3.0), (50, 3.0)], [(-50, -3.0), (-2, -3.0)], [(-2, -3.0), (2, -1.0)], [(2, -1.0), (50, -1.2)][:0] or [(2, -3.0), (50, -3.0)]]
    edges.append([(-1, -1.5), (1, -1.5)])   # 交差点の口にだけある短い端
    got = K.center_to_edges([(-40, 0), (40, 0)], edges)
    assert all(abs(y) < 1e-9 for _, y in got)


# ---- 施工範囲にかかる区画線の計上（2026-12-19 秋津町秋田 43） ----
_RECT = {"name": "R", "anchor": [0.0, 0.0], "angle": 0.0, "pts": [[0, 0], [10, 0], [10, 3], [0, 3]]}
_POS = {"中": (1.5, -5, 15), "またぐ": (1.5, 5, 15), "外": (5.0, -5, 15), "線幅で境界にかかる": (-0.05, -5, 15)}


def _mark(kind, pos):
    t, a, b = _POS[pos]
    if kind == "実線":
        return {"kind": "線", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[a, t], [b, t]]}
    if kind == "破線":
        ds = [[-3, -2], [1, 2], [4, 5], [9.5, 10.5], [12, 13]] if pos != "またぐ" else [[-0.5, 0.5], [12, 13]]
        return {"kind": "破線", "code": "705", "item": "区画線 溶融式 破線15cm", "w": 0.15, "t": t, "unit": 1.0, "dashes": ds}
    return {"kind": "記号", "code": "703", "item": "区画線 溶融式 実線30cm", "w": 0.30, "length": 2.3,
            "pts": [[a if pos == "またぐ" else 3, t], [a + 2 if pos == "またぐ" else 5, t]] if pos != "またぐ" else [[9, t], [11, t]]}


_EXPECT = {("実線", "中"): 10.0, ("実線", "またぐ"): 5.0, ("実線", "外"): 0.0, ("実線", "線幅で境界にかかる"): 10.0,
           ("破線", "中"): 3.0, ("破線", "またぐ"): 1.0, ("破線", "外"): 0.0, ("破線", "線幅で境界にかかる"): 3.0,
           ("記号", "中"): 2.3, ("記号", "またぐ"): 2.3, ("記号", "外"): 0.0, ("記号", "線幅で境界にかかる"): 2.3}


@pytest.mark.parametrize("kind,pos", list(itertools.product(("実線", "破線", "記号"), _POS)))
def test_区画線は施工範囲にかかる分だけ計上する(kind, pos):
    rows = K.mark_quantities(dict(_RECT, marks=[_mark(kind, pos)]))
    got = sum(r["qty"] for r in rows)
    assert abs(got - _EXPECT[(kind, pos)]) < 1e-6
    assert all(r["qty"] > 0 for r in rows)          # かからない線は表に出さない


def test_区画線の計上は項目ごとにまとめ_本数も残す():
    ar = dict(_RECT, marks=[_mark("実線", "中"), _mark("実線", "またぐ"), _mark("破線", "中")])
    tot = K.mark_totals(K.mark_quantities(ar))
    assert [(t["code"], t["qty"]) for t in tot] == [("701", 15.0), ("705", 3.0)]
    assert next(t for t in tot if t["code"] == "705")["count"] == 3


def test_区画線は範囲ごとのA3レイアウトに図と表で出す(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    areas = [dict(_RECT, name="田んぼ①", anchor=[-60.0, -1.5], marks=[_mark("実線", "中"), _mark("破線", "中")]),
             dict(_RECT, name="田んぼ②", anchor=[20.0, -1.5], marks=[_mark("記号", "中")])]
    sites = [("田んぼ①", *fr.m2ll(-55.0, 0.0)), ("田んぼ②", *fr.m2ll(25.0, 0.0))]
    sheet = {"title": "試し", "block": {"工事名": "工事"}, "mark_notes": ["※ 数え方"]}
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", sites, sheet=sheet, areas=areas)
    doc = ezdxf.readfile(tmp_path / "r.dxf")
    assert [l.name for l in doc.layouts if l.name not in ("Model", "Layout1")] == ["田んぼ①", "田んぼ②"]
    lay = doc.layouts.get("田んぼ①")
    assert (lay.dxf.paper_width, lay.dxf.paper_height) == (420, 297)
    vps = [v for v in lay.query("VIEWPORT") if v.dxf.id != 1 and v.dxf.view_height < 1000]
    assert len(vps) == 1 and {"ROUTE", "SITE_LABEL", "SITE"} <= set(vps[0].frozen_layers)
    texts = [e.dxf.text for e in lay.query("TEXT")]
    for t in ("実線 W=15cm", "破線 W=15cm", "10.0", "3.0", "※ 数え方", "有限会社 三雄建設"):
        assert any(t in x for x in texts), t
    # 表：線種の行と同じ高さに計上の番号がある（対応が読める）。線種・規格の欄には番号を書かない
    ty = {}
    for e in lay.query("TEXT"):
        ty.setdefault(round(e.dxf.insert.y, 2), []).append(e.dxf.text)
    row15 = next(v for v in ty.values() if "実線 W=15cm" in v)
    assert "701" in row15 and "10.00" in row15
    rowd = next(v for v in ty.values() if "破線 W=15cm" in v)
    assert "705" in rowd and "3.00" in rowd and any(x.endswith("3本") for x in rowd)
    assert not any(c in x for x in texts for c in ("701 ", "705 "))            # 規格の文字に番号を混ぜない
    assert len(doc.modelspace().query('LWPOLYLINE[layer=="MARK"]')) >= 2
    texts2 = [e.dxf.text for e in doc.layouts.get("田んぼ②").query("TEXT")]
    assert any("実線 W=30cm" in x for x in texts2) and any("2.3" in x for x in texts2)


@pytest.mark.parametrize("w,h,want", [(8.7, 3.1, 50), (23.0, 10.2, 100), (38.0, 18.0, 150), (60.0, 30.0, 250)])
def test_箇所ごとの縮尺は範囲が収まる一番大きいもの(w, h, want):
    ar = {"anchor": [0, 0], "angle": 0.0, "pts": [[0, 0], [w, 0], [w, h], [0, h]]}
    assert K.mark_scale(ar) == want


def test_外側線は展開図の辺の長さで数える():
    ar = {"anchor": [0, 0], "angle": 0.0, "pts": [[0, 3], [4, 3], [5, 5], [7, 5], [8, 3], [12, 3], [12, -3], [0, -3]],
          "marks": [{"kind": "外側線", "code": "701", "item": "実線15", "edge": [0, 2]},
                    {"kind": "外側線", "code": "701", "item": "実線15", "edge": [3, 5]},
                    {"kind": "外側線", "code": "701", "item": "実線15", "edge": [6, 8]}]}   # 6→7→0（一周してつなぐ）
    q = [r["qty"] for r in K.mark_quantities(ar)]
    assert q == [K.round_half_up(4 + math.hypot(1, 2), 0.1), K.round_half_up(math.hypot(1, 2) + 4, 0.1), 18.0]   # 外側線は 10cm 単位


def test_図は実際の線の位置で描き_数量は展開図の辺のまま():
    ar = {"anchor": [0, 0], "angle": 0.0, "pts": [[0, 3], [10, 3], [10, -3], [0, -3]],
          "marks": [{"kind": "外側線", "code": "701", "item": "実線15", "edge": [0, 1], "draw": [[-5, 2.7], [15, 2.7]]}]}
    r = K.mark_quantities(ar)[0]
    assert r["qty"] == 10.0
    assert [[round(c, 6) for c in p] for p in (r["geoms"][0][0], r["geoms"][0][-1])] == [[0, 2.7], [10, 2.7]]


@pytest.mark.parametrize("ua,ub", [((-1, 0), (0, 1)), ((1, 0), (0, 1)), ((-1, 0), (0, -1)), ((1, 0), (0, -1))])
@pytest.mark.parametrize("r", [1.0, 2.4, 4.0])
def test_外側線の隅切りは2本の線に接する円弧(ua, ub, r):
    c = (2.0, -1.0)
    pl = K.fillet_line(c, ua, ub, r, la=10, lb=10)
    o = (c[0] + (ua[0] + ub[0]) * r, c[1] + (ua[1] + ub[1]) * r)     # 直交なら中心は角から (ua+ub)*r
    arc = pl[1:-1]
    assert all(abs(math.dist(o, q) - r) < 1e-9 for q in arc)
    assert abs(math.dist(arc[0], (c[0] + ua[0] * r, c[1] + ua[1] * r))) < 1e-9     # 接点は角から r
    assert abs(math.dist(arc[-1], (c[0] + ub[0] * r, c[1] + ub[1] * r))) < 1e-9
    assert len(arc) >= 10                                              # 折れ線でなく円弧に見える細かさ


@pytest.mark.parametrize("r", [1.5, 2.4, 6.0])
def test_なぞった点から隅切りの半径を当てる(r):
    c, ua, ub = (0.0, 0.0), (-1, 0), (0, 1)
    pts = K.fillet_line(c, ua, ub, r, la=0, lb=0)[1:-1]
    assert abs(K.fit_fillet_r(c, ua, ub, pts) - r) < 0.02


def test_内訳は線種ごとにまとめる():
    ar = {"anchor": [0, 0], "angle": 0.0, "pts": [[0, 3], [10, 3], [10, -3], [0, -3]],
          "marks": [{"kind": "外側線(北)", "code": "701", "item": "実線15", "edge": [0, 1]},
                    {"kind": "中央線(西)", "code": "701", "item": "実線15", "pts": [[0, 0], [4, 0]]},
                    {"kind": "外側線(南)", "code": "701", "item": "実線15", "edge": [2, 3]},
                    {"kind": "破線(北) 写真で2本", "code": "705", "item": "破線15", "t": 2.5, "dashes": [[1, 2], [3, 4]]},
                    {"kind": "破線(南)", "code": "705", "item": "破線15", "t": -2.5, "dashes": [[1, 2]]}]}
    got = [(t["type"], t["code"], t["qty"], t["count"]) for t in K.mark_by_type(K.mark_quantities(ar))]
    assert got == [("外側線", "701", 20.0, 2), ("中央線", "701", 4.0, 1), ("破線", "705", 3.0, 3)]


@pytest.mark.parametrize("item,want", [("区画線 溶融式 実線15cm", "実線 W=15cm"), ("区画線 溶融式 破線15cm", "破線 W=15cm"),
                                       ("区画線 溶融式 実線30cm", "実線 W=30cm"), ("区画線 溶融式 実線45cm", "実線 W=45cm"),
                                       ("路面カラー 高耐久性溶融式 30cm幅 50m未満", "W=30cm")])
def test_線種には単価表の番号でなく規格を添える(item, want):
    assert K.mark_spec(item) == want


def test_箇所ごとのレイアウトの字は見出し以外そろえる(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    areas = [dict(_RECT, name="田んぼ①", anchor=[-60.0, -1.5], marks=[_mark("実線", "中"), _mark("破線", "中"),
             dict(_mark("記号", "中"), note="長い注記" * 10)])]
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", [("田んぼ①", *fr.m2ll(-55.0, 0.0))], sheet={"title": "試し", "mark_notes": ["※ 数え方"]}, areas=areas)
    hs = {round(e.dxf.height, 3) for e in ezdxf.readfile(tmp_path / "r.dxf").layouts.get("田んぼ①").query("TEXT")}
    assert hs == {K.MARK_TEXT_H, 6.0}


@pytest.mark.parametrize("t", ["青囲みは中央線の切れ目（約4m）の内側に W30 で引いた囲みとみて 3.8m角 ×4辺 = 15.2m（現地で確認）",
                               "東区(1工区)道路舗装災害復旧工事(単価契約)の長い長い名前", "短い"])
def test_注記は枠の幅で折り返し_数字の途中で切らない(t):
    lines = K.wrap_text(t, 3.2, 86)
    assert "".join(lines).replace(" ", "") == t.replace(" ", "")
    assert all(K.text_width_drawn(x, 3.2) <= 86 + 1e-9 for x in lines)
    for a, b in zip(lines, lines[1:]):
        assert not (a[-1:].isascii() and a[-1:].isalnum() and b[:1].isascii() and b[:1].isalnum()), (a, b)


def test_レイアウトを1枚ずつA3横のPDFにする(tmp_path):
    fitz = pytest.importorskip("fitz")
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    areas = [dict(_RECT, name="田んぼ①", anchor=[-60.0, -1.5], marks=[_mark("実線", "中")])]
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", [("田んぼ①", *fr.m2ll(-55.0, 0.0))], sheet={"title": "試し"}, areas=areas)
    names = K.layouts_to_pdf(tmp_path / "r.dxf", tmp_path / "r.pdf")
    d = fitz.open(tmp_path / "r.pdf")
    assert names == ["Layout1", "田んぼ①"] and d.page_count == 2
    assert all(abs(pg.rect.width - 420 / 25.4 * 72) < 1 and abs(pg.rect.height - 297 / 25.4 * 72) < 1 for pg in d)
    px = d[1].get_pixmap(dpi=20)                       # 字は図形で描かれる（検索はできない）ので、白紙でないことを見る
    assert sum(1 for i in range(0, len(px.samples), 3) if px.samples[i] < 128) > 50


@pytest.mark.parametrize("pts,L,W", [
    ([[-32.45, 3.05], [-23.75, 3.05], [-23.75, -0.05], [-32.45, -0.05]], "L=8.70", "W=3.10"),
    ([[-15.59, 3], [-4.15, 3], [-2.2, 5], [2.2, 5], [4.15, 3], [7.41, 3], [7.41, -3], [3.61, -3], [2.31, -5.2], [-2.29, -5.2], [-3.59, -3], [-15.59, -3]], "L=23.00", "W=6.00"),
])
def test_展開図の延長と幅をラベルにする(pts, L, W):
    got = K.area_dims({"anchor": [0, 0], "angle": 23.5, "pts": pts})
    assert [g[0] for g in got] == [L, W]


def test_箇所ごとのレイアウトの字は罫線や枠からはみ出さない(tmp_path):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    marks = [_mark("実線", "中"), _mark("破線", "中"), _mark("記号", "中"),
             {"kind": "青囲み", "code": "734", "item": "路面カラー 高耐久性溶融式 30cm幅 50m未満", "w": 0.3, "length": 15.2,
              "pts": [[3, 1], [5, 1], [5, 2], [3, 2]], "closed": True}]
    areas = [dict(_RECT, name="田んぼ②", anchor=[-60.0, -1.5], marks=marks)]
    sheet = {"title": "試し", "credit": "背景：©2026 Google 航空写真",
             "block": {"工事名": "東区（１工区）道路舗装災害復旧工事（単価契約）", "図面名": "秋津町秋田（43）", "作成日": "令和8年12月19日"}}
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", [("田んぼ②", *fr.m2ll(-55.0, 0.0))], sheet=sheet, areas=areas)
    assert K.layout_text_collisions(ezdxf.readfile(tmp_path / "r.dxf"), "田んぼ②") == []
    assert K.MARK_TABLE_WRAPPED["田んぼ②"] == []      # 表の欄で字が折り返されていない（「番／号」「16／本」のような割れ方をしない）


def test_線種ごとの内訳は単価番号順_同じ番号は出てきた順():
    rows = [{"type": "外側線", "code": "701", "item": "a", "qty": 1.0, "count": 1, "dash": False},
            {"type": "破線", "code": "705", "item": "b", "qty": 2.0, "count": 2, "dash": True},
            {"type": "停止線", "code": "704", "item": "c", "qty": 1.5, "count": 1, "dash": False},
            {"type": "中央線", "code": "701", "item": "a", "qty": 3.0, "count": 1, "dash": False},
            {"type": "T字", "code": "703", "item": "d", "qty": 2.3, "count": 1, "dash": False}]
    assert [t["type"] for t in K.mark_by_type(rows)] == ["外側線", "中央線", "T字", "停止線", "破線"]


def test_外側線のラベルは箇所ごとの延長を添える(tmp_path):
    import ezdxf as E
    doc = E.new(); msp = doc.modelspace()
    ar = dict(_RECT, name="田んぼ②", anchor=[-60.0, -1.5], marks=[
        {"kind": "外側線", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[0, 1], [4, 1]]},
        {"kind": "外側線", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[5, 2], [7, 2]]},
        _mark("破線", "中")])
    K.draw_marks(msp, [ar])
    mark_texts = [e for e in msp.query("TEXT") if e.dxf.layer == "MARK_LABEL"] + [
        b for ins in msp.query("INSERT") if ins.dxf.layer == "MARK_LABEL"
        for b in ins.virtual_entities() if b.dxftype() == "TEXT"
    ]
    labs = sorted(e.dxf.text for e in mark_texts)
    assert [x for x in labs if " L=" in x] == ["1 外側線 L=2.0", "1 外側線 L=4.0"]   # 番号 線種 区間の延長
    rots = {e.dxf.text: e.dxf.rotation for e in mark_texts if " L=" in e.dxf.text}
    assert all(abs(math.remainder(math.radians(v - ar["angle"]), math.pi)) < 1e-6 for v in rots.values())   # 道路の向きと同じ角度
    assert not any(" L=" in x for x in labs if not x.startswith("1"))     # 破線などは番号だけ
    assert all(e.dxf.get("true_color") == 0 for e in mark_texts)   # 字は黒（緑は見えない）


@pytest.mark.parametrize("v, want", [(6.05, 6.1), (14.23, 14.2), (6.36, 6.4), (14.56, 14.6), (2.0, 2.0), (0.04, 0.0), (8.70, 8.7), (20.249999, 20.2)])
def test_四捨五入は10cm単位で偶数丸めにしない(v, want):
    assert K.round_half_up(v, 0.1) == pytest.approx(want)


def test_外側線と中央線は区間ごとに10cm単位で丸めて計上する():
    ar = dict(_RECT, marks=[
        {"kind": "外側線(北)", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[0, 1], [6.05, 1]]},
        {"kind": "外側線(南)", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[0, 2], [6.36, 2]]},
        {"kind": "中央線", "code": "701", "item": "区画線 溶融式 実線15cm", "w": 0.15, "pts": [[0, 3], [6.36, 3]]}])
    q = {r["kind"]: r["qty"] for r in K.mark_quantities(ar)}
    assert q["外側線(北)"] == pytest.approx(6.1) and q["外側線(南)"] == pytest.approx(6.4)
    assert q["中央線"] == pytest.approx(6.4)      # 中央線も丸める（2026-12-19 ユーザー「中央線もだな」）
    assert {t["code"]: t["qty"] for t in K.mark_totals(K.mark_quantities(ar))}["701"] == pytest.approx(18.9)


@pytest.mark.parametrize("ang", [0, 23.5, 90, 135, -60, 180])
@pytest.mark.parametrize("side", [1, -1])
def test_外側線のラベルは線と同じ角度で線の外側に置き_線に重ならない(ang, side):
    from shapely.geometry import LineString, Polygon
    a = math.radians(ang)
    p0, p1 = (0.0, 0.0), (10 * math.cos(a), 10 * math.sin(a))
    away = (5 * math.cos(a) - side * 3 * math.sin(a), 5 * math.sin(a) + side * 3 * math.cos(a))   # 範囲の中心は線の片側
    (cx, cy), r = K.along_label(p0, p1, away, 4.0, 1.0, 0.5)
    assert -90 < r <= 90 and abs(math.remainder(math.radians(r - ang), math.pi)) < 1e-9     # 線と平行・逆さにしない
    c, s_ = math.cos(math.radians(r)), math.sin(math.radians(r))
    box = Polygon([(cx + dx * c - dy * s_, cy + dx * s_ + dy * c) for dx, dy in ((-2, -0.5), (2, -0.5), (2, 0.5), (-2, 0.5))])
    line = LineString([p0, p1])
    assert not box.intersects(line) and box.distance(line) == pytest.approx(0.5)
    assert (cx - away[0]) * (away[0] - (p0[0] + p1[0]) / 2) + (cy - away[1]) * (away[1] - (p0[1] + p1[1]) / 2) < 0   # 中心と反対側


def test_ラベルは折れ線のうち直線のいちばん長い所に沿う():
    arc = [(10 + 2 * math.sin(math.radians(k * 10)), 2 - 2 * math.cos(math.radians(k * 10))) for k in range(10)]
    xy = [(0.0, 0.0), (4.0, 0.0), (10.0, 0.0)] + arc[1:]
    assert K.straight_run(xy) == ((0.0, 0.0), (10.0, 0.0))


# 区画線の無い施工範囲でも、箇所ごとの下地レイアウト（拡大・延長と幅・面積・表題）を出す（2026-12-19 基盤整備）
_MARKS_CASES = [("なし", None), ("空", []), ("あり", "mark")]


@pytest.mark.parametrize("label,marks", _MARKS_CASES, ids=[c[0] for c in _MARKS_CASES])
@pytest.mark.parametrize("other", [False, True], ids=["単独", "区画線ありと混在"])
def test_区画線が無い範囲も箇所ごとの下地レイアウトを出す(tmp_path, label, marks, other):
    g = _fake_grid(tmp_path)
    fr = K.Frame(g["lat0"], g["lon0"])
    ar = dict(_RECT, name="範囲A", anchor=[-60.0, -1.5])
    if marks == "mark":
        ar["marks"] = [_mark("実線", "中")]
    elif marks is not None:
        ar["marks"] = marks
    areas = [ar]
    sites = [("範囲A", *fr.m2ll(-55.0, 0.0))]
    if other:
        areas.append(dict(_RECT, name="範囲B", anchor=[20.0, -1.5], marks=[_mark("実線", "中")]))
        sites.append(("範囲B", *fr.m2ll(25.0, 0.0)))
    sheet = {"title": "試し", "block": {"工事名": "工事"}}
    K.write_route_dxf(tmp_path, tmp_path / "r.dxf", sites, sheet=sheet, areas=areas)
    doc = ezdxf.readfile(tmp_path / "r.dxf")
    names = [l.name for l in doc.layouts if l.name not in ("Model", "Layout1")]
    assert names == [a["name"] for a in areas]
    lay = doc.layouts.get("範囲A")
    assert (lay.dxf.paper_width, lay.dxf.paper_height) == (420, 297)
    vps = [v for v in lay.query("VIEWPORT") if v.dxf.id != 1 and v.dxf.view_height < 1000]
    assert len(vps) == 1
    texts = [e.dxf.text for e in lay.query("TEXT")]
    has_marks = marks == "mark"
    assert any(("区画線数量" if has_marks else "施工範囲") in t for t in texts)
    if not has_marks:
        assert not any("区画線" in t for t in texts)
        for t in ("面積(m2)", "30.00", "延長", "10.00", "幅", "3.00", "施工範囲図"):
            assert any(t in x for x in texts), t
    # 延長・幅のラベルは区画線の有無にかかわらず模型空間に描く
    dims = []
    for e in doc.modelspace().query("INSERT TEXT"):
        if e.dxftype() == "INSERT":
            dims += [v.dxf.text for v in e.virtual_entities() if v.dxftype() == "TEXT" and v.dxf.layer == "DIM_LABEL"]
        elif e.dxf.layer == "DIM_LABEL":
            dims.append(e.dxf.text)
    assert "L=10.00" in dims and "W=3.00" in dims


def test_画像の場所はDXFからの相対で別ドライブなら絶対(tmp_path, monkeypatch):
    import route_dxf as R
    assert R.image_ref(tmp_path / "_cache" / "a.jpg", tmp_path) == "_cache/a.jpg"
    def boom(*a, **k):
        raise ValueError("path is on mount 'I:', start on mount 'C:'")
    monkeypatch.setattr(R.os.path, "relpath", boom)
    ref = R.image_ref(tmp_path / "_cache" / "a.jpg", tmp_path)
    assert ref.endswith("/_cache/a.jpg") and "\\" not in ref and R.Path(ref).is_absolute()
