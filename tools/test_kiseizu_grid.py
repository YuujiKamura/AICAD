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
