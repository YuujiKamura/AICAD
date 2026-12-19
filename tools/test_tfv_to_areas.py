"""tfv_to_areas.py の単体テスト。"""

from __future__ import annotations

import math
from pathlib import Path

import ezdxf
import pytest

from area_schema import load_areas, summarize_areas
from tfv_to_areas import estimate_corner_fillet, extract_areas_from_dxf


def test_extract_areas_merges_adjacent_triangles_with_gap(tmp_path: Path):
    doc = ezdxf.new()
    msp = doc.modelspace()
    # 10m x 4m rectangle split into two triangles with a 2mm gap (in mm coordinates)
    msp.add_lwpolyline([(0, 0), (10000, 0), (10000, 4000)], close=True)
    msp.add_lwpolyline([(0, 2), (9998, 4000), (0, 4000)], close=True)
    dxf_p = tmp_path / "survey.dxf"
    doc.saveas(dxf_p)

    areas = extract_areas_from_dxf(dxf_p, unit_scale=0.001, merge_gap_m=0.02)
    assert len(areas) == 1
    assert areas[0]["area_m2"] == pytest.approx(40.0, abs=0.05)

    # Validate compatibility with area_schema
    out_json = tmp_path / "areas.json"
    import json
    out_json.write_text(json.dumps(areas, ensure_ascii=False), encoding="utf-8")
    loaded = load_areas(out_json)
    summ = summarize_areas(loaded)
    assert summ[0]["area_m2"] == pytest.approx(40.0, abs=0.05)


def test_estimate_corner_fillet_recovers_radius():
    r_true = 3.5
    # Corner at (0, 0), legs along +x and +y
    center = (r_true, r_true)
    pts = [
        (center[0] + r_true * math.cos(a), center[1] + r_true * math.sin(a))
        for a in (math.pi * 1.1, math.pi * 1.25, math.pi * 1.4)
    ]
    r_est = estimate_corner_fillet((0.0, 0.0), (1.0, 0.0), (0.0, 1.0), pts)
    assert abs(r_est - r_true) < 0.05


def test_extract_areas_prefers_area_boundary_and_auto_scales_meters(tmp_path: Path):
    doc = ezdxf.new()
    msp = doc.modelspace()
    msp.add_lwpolyline([(0, 0), (10, 0), (10, 5), (0, 5)], close=True, dxfattribs={"layer": "AREA_BOUNDARY"})
    msp.add_lwpolyline([(0, 0), (100, 0), (100, 100), (0, 100)], close=True, dxfattribs={"layer": "OTHER"})
    dxf_p = tmp_path / "nagamine.dxf"
    doc.saveas(dxf_p)

    areas = extract_areas_from_dxf(dxf_p)
    assert len(areas) == 1
    assert areas[0]["area_m2"] == pytest.approx(50.0, abs=0.05)
