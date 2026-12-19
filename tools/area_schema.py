"""施工範囲 JSON (areas.json) の検証・要約・汎用/区画線データの分離。

汎用項目（name, anchor, angle, pts, note, anchor_src）と
区画線固有項目（marks）の境界を明確にし、不正な入力を早期に検出する。
"""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any


GENERIC_AREA_KEYS = ("name", "anchor", "angle", "pts", "note", "anchor_src", "fit")


def _is_num(v: Any) -> bool:
    return isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(float(v))


def _poly_area(pts: list[list[float]]) -> float:
    return abs(
        sum(
            float(p0[0]) * float(p1[1]) - float(p1[0]) * float(p0[1])
            for p0, p1 in zip(pts, pts[1:] + pts[:1])
        )
    ) / 2.0


def validate_areas(areas: Any, require_marks: bool = False) -> list[str]:
    """areas.json の構造を検証し、エラーメッセージのリストを返す（空なら正常）。"""
    errors: list[str] = []
    if not isinstance(areas, list):
        return ["areas.json のルートは配列（list）である必要があります"]
    if not areas:
        return ["areas.json が空です（1件以上の施工範囲が必要です）"]

    seen_names: set[str] = set()
    for idx, ar in enumerate(areas):
        tag = f"[{idx}]"
        if not isinstance(ar, dict):
            errors.append(f"{tag}: 各要素はオブジェクト（dict）である必要があります")
            continue

        name = ar.get("name")
        if not isinstance(name, str) or not name.strip():
            errors.append(f"{tag}: 'name'（箇所名）が空または文字列ではありません")
        else:
            tag = f"[{idx}:{name}]"
            if name in seen_names:
                errors.append(f"{tag}: 'name' が重複しています")
            seen_names.add(name)

        anchor = ar.get("anchor")
        if (
            not isinstance(anchor, list)
            or len(anchor) != 2
            or not all(_is_num(v) for v in anchor)
        ):
            errors.append(f"{tag}: 'anchor' は数値2要素 [x, y] である必要があります")

        if "angle" in ar and not _is_num(ar["angle"]):
            errors.append(f"{tag}: 'angle' は数値（度）である必要があります")

        pts = ar.get("pts")
        if not isinstance(pts, list) or len(pts) < 3:
            errors.append(f"{tag}: 'pts' は3頂点以上の [[s, t], ...] である必要があります")
            pts_valid = False
        else:
            pts_valid = True
            for pi, p in enumerate(pts):
                if not isinstance(p, list) or len(p) != 2 or not all(_is_num(v) for v in p):
                    errors.append(f"{tag}: 'pts[{pi}]' は数値2要素 [s, t] である必要があります")
                    pts_valid = False
                    break
            if pts_valid and _poly_area(pts) < 1e-6:
                errors.append(f"{tag}: 'pts' が構成する多角形の面積が 0 に近すぎます")

        marks = ar.get("marks")
        if require_marks and not marks:
            errors.append(f"{tag}: 'marks' が必須ですが空または未指定です")
        if marks is not None:
            if not isinstance(marks, list):
                errors.append(f"{tag}: 'marks' は配列である必要があります")
            else:
                for mi, m in enumerate(marks):
                    mtag = f"{tag}.marks[{mi}]"
                    if not isinstance(m, dict):
                        errors.append(f"{mtag}: 各 mark はオブジェクトである必要があります")
                        continue
                    has_edge = "edge" in m
                    has_dashes = "dashes" in m
                    has_pts = "pts" in m
                    if not (has_edge or has_dashes or has_pts):
                        errors.append(f"{mtag}: 'edge' / 'dashes' / 'pts' のいずれかが必要です")
                    if has_edge:
                        edge = m["edge"]
                        if (
                            not isinstance(edge, list)
                            or len(edge) != 2
                            or not all(isinstance(v, int) and not isinstance(v, bool) for v in edge)
                        ):
                            errors.append(f"{mtag}: 'edge' は整数2要素 [i0, i1] である必要があります")
                        elif pts_valid and any(v < 0 or v >= len(pts) for v in edge):
                            errors.append(f"{mtag}: 'edge' {edge} が 'pts'（長さ {len(pts)}）の範囲外です")
                    if has_dashes:
                        if "t" not in m or not _is_num(m["t"]):
                            errors.append(f"{mtag}: 'dashes' 指定時は数値 't' が必要です")
                        dashes = m["dashes"]
                        if not isinstance(dashes, list) or not dashes:
                            errors.append(f"{mtag}: 'dashes' は空でない [[s0, s1], ...] が必要です")
                        else:
                            for di, d in enumerate(dashes):
                                if not isinstance(d, list) or len(d) != 2 or not all(_is_num(v) for v in d):
                                    errors.append(f"{mtag}.dashes[{di}]: 数値2要素 [s0, s1] が必要です")
                                    break

        cuts = ar.get("cuts")
        if cuts is not None:
            if not isinstance(cuts, list):
                errors.append(f"{tag}: 'cuts' は配列である必要があります")
            else:
                for ci, c in enumerate(cuts):
                    ctag = f"{tag}.cuts[{ci}]"
                    if not isinstance(c, dict):
                        errors.append(f"{ctag}: 各 cut はオブジェクトである必要があります")
                        continue
                    if "edge" in c:
                        edge = c["edge"]
                        if (
                            not isinstance(edge, list)
                            or len(edge) != 2
                            or not all(isinstance(v, int) and not isinstance(v, bool) for v in edge)
                        ):
                            errors.append(f"{ctag}: 'edge' は整数2要素 [i0, i1] である必要があります")
                        elif pts_valid and any(v < 0 or v >= len(pts) for v in edge):
                            errors.append(f"{ctag}: 'edge' {edge} が 'pts'（長さ {len(pts)}）の範囲外です")
                    elif "pts" not in c:
                        errors.append(f"{ctag}: 'edge' または 'pts' が必要です")

    return errors


def load_areas(path: Path | str, require_marks: bool = False) -> list[dict]:
    """areas.json を読み込み、検証を通ったリストを返す。不正時は ValueError。"""
    p = Path(path)
    data = json.loads(p.read_text(encoding="utf-8"))
    errors = validate_areas(data, require_marks=require_marks)
    if errors:
        raise ValueError(f"{p} の検証エラー ({len(errors)}件):\n  - " + "\n  - ".join(errors))
    return data


def strip_marks(areas: list[dict]) -> list[dict]:
    """区画線固有の 'marks' 等を除いた汎用施工範囲データのみを抽出する。"""
    out: list[dict] = []
    for ar in areas:
        item = {k: ar[k] for k in GENERIC_AREA_KEYS if k in ar}
        out.append(item)
    return out


def summarize_areas(areas: list[dict]) -> list[dict]:
    """各施工範囲の面積・s/t 範囲・marks 件数の要約を返す。"""
    summary: list[dict] = []
    for ar in areas:
        pts = ar["pts"]
        ss = [float(p[0]) for p in pts]
        ts = [float(p[1]) for p in pts]
        summary.append(
            {
                "name": ar["name"],
                "area_m2": round(_poly_area(pts), 2),
                "vertices": len(pts),
                "s_min": round(min(ss), 2),
                "s_max": round(max(ss), 2),
                "t_min": round(min(ts), 2),
                "t_max": round(max(ts), 2),
                "marks_count": len(ar.get("marks") or []),
            }
        )
    return summary
