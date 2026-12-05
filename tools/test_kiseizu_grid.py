import itertools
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
