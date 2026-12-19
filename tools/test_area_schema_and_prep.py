import json
import subprocess
import sys
from pathlib import Path
from types import SimpleNamespace

import ezdxf
import pytest
from PIL import Image

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from area_schema import load_areas, strip_marks, summarize_areas, validate_areas
import route_dxf


def _sample_areas():
    return [
        {
            "name": "施工箇所A",
            "anchor": [10.0, 20.0],
            "angle": 15.0,
            "pts": [[0.0, 0.0], [10.0, 0.0], [10.0, 3.0], [0.0, 3.0]],
            "note": "試験用",
            "marks": [
                {"kind": "外側線", "edge": [0, 1], "w": 0.15, "code": "701", "item": "実線15cm"},
                {"kind": "破線", "t": 1.5, "dashes": [[1.0, 2.0], [3.0, 4.0]], "unit": 1.0, "w": 0.15},
            ],
        }
    ]


def test_validate_areas_valid():
    assert validate_areas(_sample_areas()) == []
    assert validate_areas(_sample_areas(), require_marks=True) == []


@pytest.mark.parametrize(
    "bad,require_marks,substr",
    [
        ({}, False, "配列"),
        ([], False, "空"),
        ([{"name": "", "anchor": [0, 0], "pts": [[0, 0], [1, 0], [1, 1]]}], False, "name"),
        ([{"name": "A", "anchor": [0], "pts": [[0, 0], [1, 0], [1, 1]]}], False, "anchor"),
        ([{"name": "A", "anchor": [0, 0], "pts": [[0, 0], [1, 0]]}], False, "3頂点"),
        ([{"name": "A", "anchor": [0, 0], "pts": [[0, 0], [1, 0], [2, 0]]}], False, "面積が 0"),
        ([{"name": "A", "anchor": [0, 0], "pts": [[0, 0], [1, 0], [1, 1]]}], True, "marks"),
        (
            [
                {
                    "name": "A",
                    "anchor": [0, 0],
                    "pts": [[0, 0], [1, 0], [1, 1]],
                    "marks": [{"edge": [0, 5]}],
                }
            ],
            False,
            "範囲外",
        ),
        (
            [
                {
                    "name": "A",
                    "anchor": [0, 0],
                    "pts": [[0, 0], [1, 0], [1, 1]],
                    "marks": [{"dashes": [[0, 1]]}],
                }
            ],
            False,
            "数値 't'",
        ),
    ],
)
def test_validate_areas_errors(bad, require_marks, substr):
    errs = validate_areas(bad, require_marks=require_marks)
    assert errs
    assert any(substr in e for e in errs)


def test_validate_areas_duplicate_name():
    data = _sample_areas() + _sample_areas()
    errs = validate_areas(data)
    assert any("重複" in e for e in errs)


def test_load_areas_raises_on_invalid(tmp_path: Path):
    p = tmp_path / "bad.json"
    p.write_text("[]", encoding="utf-8")
    with pytest.raises(ValueError, match="検証エラー"):
        load_areas(p)


def test_strip_marks_and_summarize():
    data = _sample_areas()
    stripped = strip_marks(data)
    assert len(stripped) == 1
    assert "marks" not in stripped[0]
    assert stripped[0]["name"] == "施工箇所A"

    summary = summarize_areas(data)
    assert summary == [
        {
            "name": "施工箇所A",
            "area_m2": 30.0,
            "vertices": 4,
            "s_min": 0.0,
            "s_max": 10.0,
            "t_min": 0.0,
            "t_max": 3.0,
            "marks_count": 2,
        }
    ]


def test_cmd_route_prep_local_grid_to_dxf_and_pdf(tmp_path: Path):
    grid_dir = tmp_path / "grid"
    grid_dir.mkdir()
    (grid_dir / "grid.json").write_text(
        json.dumps(
            {
                "name": "テスト路線",
                "lat0": 32.77,
                "lon0": 130.77,
                "half_w": 50.0,
                "half_h": 40.0,
                "res": 0.5,
                "background": "background.png",
                "sources": ["テスト地図"],
            }
        ),
        encoding="utf-8",
    )
    Image.new("RGB", (200, 160), (220, 220, 220)).save(grid_dir / "background.png")
    doc = ezdxf.new("R2010")
    doc.layers.add("道路の端")
    doc.layers.add("道路中心線_OSM")
    msp = doc.modelspace()
    msp.add_lwpolyline([(-20, -3), (30, -3)], dxfattribs={"layer": "道路の端"})
    msp.add_lwpolyline([(-20, 3), (30, 3)], dxfattribs={"layer": "道路の端"})
    msp.add_lwpolyline([(-20, 0), (30, 0)], dxfattribs={"layer": "道路中心線_OSM"})
    doc.saveas(grid_dir / "grid.dxf")

    areas_path = tmp_path / "areas.json"
    areas_path.write_text(
        json.dumps(
            [
                {
                    "name": "箇所1",
                    "anchor": [0.0, 0.0],
                    "angle": 0.0,
                    "pts": [[0.0, -2.0], [10.0, -2.0], [10.0, 2.0], [0.0, 2.0]],
                    "cuts": [{"edge": [1, 2]}, {"edge": [3, 0]}],
                }
            ]
        ),
        encoding="utf-8",
    )
    sheet_path = tmp_path / "sheet.json"
    sheet_path.write_text(
        json.dumps({"title": "テスト路線図", "scale": 1000, "detail_scale": 500, "block": {}}),
        encoding="utf-8",
    )

    out_dxf = tmp_path / "out" / "route.dxf"
    args = SimpleNamespace(
        spec=None,
        grid=str(grid_dir),
        out=str(out_dxf),
        name=None,
        lat=None,
        lon=None,
        half_w=None,
        half_h=None,
        res=None,
        photo=None,
        google=False,
        google_zoom=None,
        rebuild=False,
        refetch=False,
        site=["箇所1:32.77,130.77"],
        hires=[],
        areas=str(areas_path),
        sheet=str(sheet_path),
        snap=None,
        dim=None,
        title=None,
        pdf=True,
    )
    route_dxf.cmd_route_prep(args)

    assert out_dxf.is_file()
    assert out_dxf.with_suffix(".pdf").is_file()
    saved = ezdxf.readfile(out_dxf)
    assert saved.styles.get("Standard").get_xdata("ACAD") == [(1000, "MS Gothic"), (1071, 32817)]
    msp = saved.modelspace()
    assert len(list(msp.query("LWPOLYLINE[layer=='AREA']"))) == 1
    assert len(list(msp.query("LWPOLYLINE[layer=='CUT']"))) == 2
    assert len(list(msp.query("INSERT[layer=='CUT_LABEL']"))) == 2
    # CADWe'll 互換: ラベルは BLOCK (INSERT) でグループ化され、背景 HATCH は color=51、TEXT は LEFT 配置
    inserts = list(msp.query("INSERT[layer=='SITE_LABEL']"))
    assert len(inserts) == 1
    blk = saved.blocks.get(inserts[0].dxf.name)
    for ht in blk.query("HATCH"):
        assert ht.dxf.color == 51
    for e in blk.query("TEXT"):
        assert e.dxf.halign == 0 and e.dxf.valign == 0
    for e in msp:
        lw = getattr(e.dxf, "lineweight", -3)
        assert lw <= 0


def test_cli_validate_areas(tmp_path: Path):
    areas_path = tmp_path / "areas.json"
    areas_path.write_text(json.dumps(_sample_areas(), ensure_ascii=False), encoding="utf-8")
    stripped_path = tmp_path / "generic.json"
    res = subprocess.run(
        [
            sys.executable,
            str(TOOLS_DIR / "kiseizu_grid.py"),
            "validate-areas",
            str(areas_path),
            "--strip-marks",
            str(stripped_path),
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    assert res.returncode == 0, res.stderr
    assert "A=30.0m2" in res.stdout
    loaded = json.loads(stripped_path.read_text(encoding="utf-8"))
    assert "marks" not in loaded[0]
