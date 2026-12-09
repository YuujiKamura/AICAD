import sys
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import road_lane_db as R


def test_upsertはverified区間を上書き保護する(tmp_path):
    con = R.open_db(tmp_path / "test.sqlite")
    R.upsert_branch(con, "site1:north", "テスト橋", "北枝", 32.7645, 130.7526, 50.0)
    seg = {
        "segment_id": "site1:north:0020",
        "branch_id": "site1:north",
        "s0_m": 20.0, "s1_m": 25.0,
        "coords_latlon": [[32.7645, 130.7526], [32.76455, 130.7526]],
        "width_m": 10.3, "lanes": 3, "feature": "none", "status": "estimated", "source": "google_4k_vlm",
    }
    assert R.upsert_segment(con, seg) == "inserted"
    assert R.verify_segment(con, "site1:north:0020", lanes=3, arrows="直進,右折", note="現地確認") is True

    # Re-importing estimated data must NOT overwrite verified
    seg_est = dict(seg, lanes=2, status="estimated")
    assert R.upsert_segment(con, seg_est) == "skipped"
    row = con.execute("SELECT lanes, status, arrows, note FROM segments WHERE segment_id=?", ("site1:north:0020",)).fetchone()
    assert row["lanes"] == 3 and row["status"] == "verified" and row["arrows"] == "直進,右折"


def test_query_radiusは近隣の別原点から登録済み区間を引ける(tmp_path):
    con = R.open_db(tmp_path / "test.sqlite")
    R.upsert_branch(con, "site1:north", "下江津橋", "北枝", 32.76452, 130.75260, 50.0)
    R.upsert_segment(con, {
        "segment_id": "site1:north:0000", "branch_id": "site1:north",
        "s0_m": 0.0, "s1_m": 5.0,
        "coords_latlon": [[32.76452, 130.75260], [32.76456, 130.75260]],
        "width_m": 10.3, "lanes": 3, "feature": "none", "status": "estimated",
    })
    R.upsert_segment(con, {
        "segment_id": "site1:north:far", "branch_id": "site1:north",
        "s0_m": 500.0, "s1_m": 505.0,
        "coords_latlon": [[32.77000, 130.75260], [32.77005, 130.75260]],
        "width_m": 7.0, "lanes": 2, "feature": "none", "status": "estimated",
    })
    con.commit()
    hits = R.query_radius(con, 32.76460, 130.75265, radius_m=100.0)
    assert [h["segment_id"] for h in hits] == ["site1:north:0000"]


def test_segment_style_keyの優先順位():
    assert R.segment_style_key({"status": "needs_sv", "lanes": 2, "feature": "none"}) == "要SV確認"
    assert R.segment_style_key({"status": "estimated", "lanes": 3, "feature": "zebra_taper"}) == "ゼブラ境目"
    assert R.segment_style_key({"status": "estimated", "lanes": 5, "feature": "none"}) == "5車線"
    assert R.segment_style_key({"status": "estimated", "lanes": 0, "feature": "none"}) == "レーンなし市道"
