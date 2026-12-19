import itertools
import math

import ezdxf
import pytest

import tenkai as T


def _rot(p, ang, ox=0.0, oy=0.0):
    c, s = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    return [ox + p[0] * c - p[1] * s, oy + p[0] * s + p[1] * c]


def _spec(ang=0.0, ox=0.0, oy=0.0, split="四角2", w0=4.0, w1=4.0, L=30.0):
    """道路の向き ang・原点 (ox, oy) の長さ L・幅 w0→w1 の台形。区画は split で分ける。"""
    raw = {"A": [0, -w0 / 2], "B": [L, -w1 / 2], "C": [L, w1 / 2], "D": [0, w0 / 2],
           "M1": [L / 2, -(w0 + w1) / 4], "M2": [L / 2, (w0 + w1) / 4]}
    pts = {k: _rot(v, ang, ox, oy) for k, v in raw.items()}
    blocks = {"四角1": [["A", "B", "C", "D"]],
              "四角2": [["A", "M1", "M2", "D"], ["M1", "B", "C", "M2"]],
              "三角2": [["A", "B", "C"], ["A", "C", "D"]],
              "取り忘れ": [["A", "M1", "M2", "D"]]}[split]
    cl = [_rot([0, 0], ang, ox, oy), _rot([L, 0], ang, ox, oy)]
    return {"name": "試し", "points": pts, "target": ["A", "M1", "B", "C", "M2", "D"], "blocks": blocks,
            "centerlines": [{"name": "本線", "pts": cl, "pitch": 10, "extra": [{"name": "断面B-B", "s": 13.6}]}],
            "block": {"工事名": "工事", "業者名": "有限会社 三雄建設"}}


ANGLES = [0.0, 37.0, 90.0, 135.0, 200.0, -60.0]
ORIGINS = [(0.0, 0.0), (-38000.0, 12000.0)]          # 平面直角座標の大きな値でも同じ結果
SPLITS = ["四角1", "四角2", "三角2"]
WIDTHS = [(4.0, 4.0), (4.0, 6.0)]


@pytest.mark.parametrize("ang,origin,split,ws", list(itertools.product(ANGLES, ORIGINS, SPLITS, WIDTHS)))
def test_求積は区画の合計と範囲の座標求積が一致し向きと原点によらない(ang, origin, split, ws):
    sp = _spec(ang, *origin, split=split, w0=ws[0], w1=ws[1])
    t = T.calc_table(sp)
    expect = 30.0 * (ws[0] + ws[1]) / 2
    assert t["area"] == pytest.approx(expect, abs=0.01)
    assert t["blocks_sum"] == pytest.approx(expect, abs=0.02)
    assert t["warn"] is None
    assert [r["no"] for r in t["rows"]] == list("①②"[:len(sp["blocks"])])


@pytest.mark.parametrize("ang,origin", list(itertools.product(ANGLES, ORIGINS)))
def test_測点ごとの幅員は直角の断面で測る(ang, origin):
    sp = _spec(ang, *origin, w0=4.0, w1=6.0)
    res = T.write_tenkai_dxf(sp, __import__("pathlib").Path(__import__("tempfile").mkdtemp()) / "t.dxf")
    got = {s["label"]: s["w"] for s in res["stations"]}
    assert got["起点 No.0"] == pytest.approx(4.0, abs=0.01)
    assert got["No.1 (10m)"] == pytest.approx(4.0 + 2.0 * 10 / 30, abs=0.01)
    assert got["断面B-B (No.1+3.6m)"] == pytest.approx(4.0 + 2.0 * 13.6 / 30, abs=0.01)
    assert got["終点 (30.00m)"] == pytest.approx(6.0, abs=0.01)


def test_区画を取り忘れると注意を出す():
    t = T.calc_table(_spec(split="取り忘れ"))
    assert t["warn"] and "60.00" in t["warn"] and "120.00" in t["warn"]


@pytest.mark.parametrize("ws,expect", [((4.0, 4.0), "L=30.0m / W=4.0m"), ((4.0, 6.0), "L=30.0m / W=4.0-6.0m")])
def test_四角形の区画は延長と幅員の範囲を書く(ws, expect):
    r = T.block_row(0, ["A", "B", "C", "D"], _spec(w0=ws[0], w1=ws[1])["points"])
    assert r["dims"] == expect and r["no"] == "①"


def test_三角形の区画は底辺と高さを書く():
    r = T.block_row(2, ["A", "B", "C"], _spec()["points"])
    assert r["dims"] == "L=30.0m / 三角形 h=4.0m" and r["area"] == pytest.approx(60.0) and r["no"] == "③"


@pytest.mark.parametrize("total,pitch,labels", [
    (30.0, 10, ["起点 No.0", "No.1 (10m)", "No.2 (20m)", "終点 (30.00m)"]),
    (27.68, 20, ["起点 No.0", "No.1 (20m)", "終点 (27.68m)"]),
    (20.0, 20, ["起点 No.0", "終点 (20.00m)"]),
    (5.0, 20, ["起点 No.0", "終点 (5.00m)"]),
])
def test_測点は起点からピッチごとに終点まで(total, pitch, labels):
    assert [l for l, _ in T.station_list(total, pitch)] == labels


def test_追加の断面は距離順に入りNoとプラスで書く():
    st = T.station_list(60.0, 20, [{"name": "二重断面B-B", "s": 43.6}])
    assert ("二重断面B-B (No.2+3.6m)", 43.6) in st
    assert [s for _, s in st] == sorted(s for _, s in st)
    with pytest.raises(ValueError):
        T.station_list(60.0, 20, [{"name": "外", "s": 61}])


def test_折れた中心線の上の点と向き():
    q = [(0, 0), (10, 0), (10, 10)]
    assert T.point_at(q, 5) == pytest.approx((5, 0, 1, 0))
    assert T.point_at(q, 15) == pytest.approx((10, 5, 0, 1))
    assert T.polyline_length(q) == 20


def test_知らない測点名はエラー():
    with pytest.raises(KeyError, match="Z9"):
        T.resolve(["A", "Z9"], {"A": [0, 0]})


@pytest.mark.parametrize("ang", [0.0, 37.0, 135.0, -60.0])
def test_字は逆さにならない(ang):
    for a in (ang, ang + 180, ang - 360):
        r = T.readable(a)
        assert -90 < r <= 90 and math.isclose(math.cos(math.radians(r - a)) ** 2, 1, abs_tol=1e-9)


@pytest.mark.parametrize("split", SPLITS)
def test_DXFは画層ごとに図と表と表題を持つ(tmp_path, split):
    res = T.write_tenkai_dxf(_spec(37.0, split=split), tmp_path / "t.dxf")
    doc = ezdxf.readfile(tmp_path / "t.dxf")
    msp = doc.modelspace()
    for ly in ("AREA_BOUNDARY", "TARGET_FILL", "BLOCK_DIV", "SURVEY_PTS", "CENTERLINE", "STATIONS", "DIM_WIDTH", "DIM_LENGTH"):
        assert len(msp.query(f'*[layer=="{ly}"]')) > 0, ly
    lay = doc.layouts.get("Layout1")
    assert (lay.dxf.paper_width, lay.dxf.paper_height) == (420, 297)
    texts = [e.dxf.text for e in lay.query("TEXT")]
    for t in ("試し 求積計算表", "番号", "構成測点", "面積(m2)", "①", "舗装展開図", "有限会社 三雄建設", f"S=1/{res['scale']}"):
        assert any(t in x for x in texts), t
    assert any("120.00" in x for x in texts)
    assert res["wrapped"] == [] or all(len(w) > 0 for w in res["wrapped"])
    assert not any(e.dxf.color == 3 for e in lay.query("TEXT"))        # 緑の字は使わない
    green = {l.dxf.name for l in doc.layers if abs(l.color) == 3}
    assert not [e for e in msp.query("TEXT") if e.dxf.layer in green or e.dxf.color == 3]


def test_コマンドは表と測点を出し取り忘れは終了コード1(tmp_path, capsys):
    import json
    p = tmp_path / "s.json"
    p.write_text(json.dumps(_spec(), ensure_ascii=False), encoding="utf-8")
    assert T.main([str(p), str(tmp_path / "o.dxf")]) == 0
    out = capsys.readouterr().out
    assert "① A-M1-M2-D" in out and "範囲 120.00 m2" in out and "断面B-B" in out
    p.write_text(json.dumps(_spec(split="取り忘れ"), ensure_ascii=False), encoding="utf-8")
    assert T.main([str(p), str(tmp_path / "o2.dxf")]) == 1


def test_道路区域があれば幅員は道路区域で測り求積は施工範囲で(tmp_path):
    sp = _spec(w0=4.0, w1=6.0)
    sp["road"] = [[-5, -5], [35, -5], [35, 5], [-5, 5]]          # 幅 10 m の道路区域の中の台形
    res = T.write_tenkai_dxf(sp, tmp_path / "t.dxf")
    assert {s["w"] for s in res["stations"]} == {10.0}
    assert res["table"]["area"] == pytest.approx(150.0)


def test_旧名boundaryも読み施工範囲が無ければエラー():
    sp = _spec()
    sp["boundary"] = sp.pop("target")
    assert T.calc_table(sp)["area"] == pytest.approx(120.0)
    del sp["boundary"]
    with pytest.raises(KeyError, match="target"):
        T.calc_table(sp)


def test_起点終点が範囲の辺に乗っても幅員を測り広すぎる断面は書かない():
    poly = [(0, -2), (30, -2), (30, 2), (0, 2)]
    q = [(0, 0), (30, 0)]
    assert T.station_width(poly, q, 0.0, 30.0)[2] == pytest.approx(4.0)
    assert T.station_width(poly, q, 30.0, 30.0)[2] == pytest.approx(4.0)
    wide = [(0, -20), (30, -20), (30, 20), (0, 20)]
    assert T.station_width(wide, q, 10.0, 30.0) is None
    assert T.station_width(wide, q, 10.0, 30.0, max_w=50)[2] == pytest.approx(40.0)


@pytest.mark.parametrize("ang", ANGLES)
def test_斜めに切った四角形の幅員は道路に直角に測る(ang):
    # 延長 10 m・幅 4 m の区画を、終わりの辺だけ 3 m ずらして斜めに切る（辺の長さは 5 m だが幅員は 4 m）
    raw = {"a": [0, 0], "b": [10, 0], "c": [13, 4], "d": [3, 4]}
    pts = {k: _rot(v, ang, 100.0, -50.0) for k, v in raw.items()}
    r = T.block_row(0, ["a", "b", "c", "d"], pts)
    assert r["dims"] == "L=10.0m / W=4.0m" and r["area"] == pytest.approx(40.0)


@pytest.mark.parametrize("ang,split", list(itertools.product(ANGLES, SPLITS)))
def test_延長幅員測点の字は互いにも線にも重ならない(tmp_path, ang, split):
    from shapely.geometry import LineString, Polygon
    sp = _spec(ang, split=split, w0=4.0, w1=6.0)
    res = T.write_tenkai_dxf(sp, tmp_path / "t.dxf")
    assert res["collisions"] == []
    doc = ezdxf.readfile(tmp_path / "t.dxf")
    al = {0: "L", 1: "C", 2: "R"}
    boxes = []
    for e in doc.modelspace().query("TEXT"):
        if e.dxf.layer not in ("DIM_LENGTH", "DIM_WIDTH", "STATIONS"):
            continue
        x, y = e.dxf.align_point.x, e.dxf.align_point.y
        boxes.append(Polygon(T.label_box(e.dxf.text, x, y, e.dxf.height, e.dxf.rotation, al[e.dxf.halign])))
    assert len(boxes) >= 8
    for i, a in enumerate(boxes):
        for b in boxes[i + 1:]:
            assert not a.intersects(b)
    road = T.resolve(sp["target"], sp["points"])
    edge = LineString(road + road[:1])
    assert not any(b.intersects(edge) for b in boxes)
