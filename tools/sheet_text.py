"""紙面の字と枠: 字の幅の見積り・折り返し・白地の札・表題欄・字と線の重なり検査。

kiseizu_grid.py から分けた（2026-12-19）。路線図・区画線数量図・規制図のどれからも使う。
"""

from __future__ import annotations

import json
import math
import re
from pathlib import Path

import numpy as np
from PIL import Image


def text_width(t: str, h: float) -> float:
    """MS ゴシックの文字の幅の見当（全角 = 高さ、半角 = 高さの 0.55）。"""
    return sum(h if ord(c) > 255 else h * 0.55 for c in t)


def white_box(msp, x: float, y: float, w: float, h: float, pad: float, layer: str) -> None:
    """文字の背面の白い矩形（AICAD は 0xFFFFFF の SOLID ハッチを線より上・文字より下に描く）＋枠。"""
    q = [(x - pad, y - pad), (x + w + pad, y - pad), (x + w + pad, y + h + pad), (x - pad, y + h + pad)]
    ht = msp.add_hatch(color=51, dxfattribs={"layer": layer})
    ht.rgb = (255, 255, 220)
    ht.paths.add_polyline_path(q, is_closed=True)
    msp.add_lwpolyline(q, close=True, dxfattribs={"layer": layer})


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


TEXT_EM = 1.4   # 書き出した PDF の字の幅は、字の高さ（大文字の高さ扱い）から見積もった幅の約 1.4 倍（2026-12-19 実測）


def text_width_drawn(t: str, h: float) -> float:
    """MS ゴシック (capHeightRatio=0.770) の実測幅。msgothic.ttc が読めれば実グリフ幅、無ければ等幅比で算出。"""
    try:
        from PIL import ImageFont
        font = getattr(text_width_drawn, "_font", None)
        if font is None:
            font = ImageFont.truetype("msgothic.ttc", 100)
            text_width_drawn._font = font
        # TextRenderer.kt と同じ capHeightRatio = 0.770 基準 (fontSize = h / 0.770)
        return font.getlength(t) * (h / 77.0)
    except Exception:
        return sum(h * 1.2987 if ord(c) > 255 else h * 0.6494 for c in t)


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


def rect_corners(cx: float, cy: float, w: float, h: float, ang: float) -> list:
    c, s_ = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    return [(cx + dx * c - dy * s_, cy + dx * s_ + dy * c) for dx, dy in ((-w / 2, -h / 2), (w / 2, -h / 2), (w / 2, h / 2), (-w / 2, h / 2))]


def white_box_rot(msp, cx: float, cy: float, w: float, h: float, pad: float, ang: float, layer: str) -> list:
    """中心 (cx, cy)・角度 ang の白い矩形（字の背面）＋枠。返り値は四隅。"""
    c, s_ = math.cos(math.radians(ang)), math.sin(math.radians(ang))
    hw, hh = w / 2 + pad, h / 2 + pad
    q = [(cx + dx * c - dy * s_, cy + dx * s_ + dy * c) for dx, dy in ((-hw, -hh), (hw, -hh), (hw, hh), (-hw, hh))]
    ht = msp.add_hatch(color=51, dxfattribs={"layer": layer})
    ht.rgb = (255, 255, 220)
    ht.paths.add_polyline_path(q, is_closed=True)
    msp.add_lwpolyline(q, close=True, dxfattribs={"layer": layer})
    return q


def _ensure_truetype_style(doc, style_name: str = "Standard", font_name: str = "msgothic.ttc") -> None:
    if style_name in doc.styles:
        st = doc.styles.get(style_name)
        if not st.dxf.font or st.dxf.font.lower() in ("txt", "txt.shx"):
            st.dxf.font = font_name


def measure_glyph_bbox(doc, text: str, h: float, style: str = "Standard") -> tuple[float, float, float, float]:
    """Measure actual glyph extents (xmin, ymin, xmax, ymax) via ezdxf.bbox (with text_width_drawn fallback)."""
    import ezdxf.bbox as ezdxf_bbox
    from ezdxf.enums import TextEntityAlignment
    _ensure_truetype_style(doc, style)
    tmp_name = "_TMP_GLYPH_MEASURE"
    if tmp_name in doc.blocks:
        doc.blocks.delete_block(tmp_name, safe=False)
    tmp_blk = doc.blocks.new(name=tmp_name)
    try:
        t = tmp_blk.add_text(text, dxfattribs={"height": h, "rotation": 0.0, "style": style})
        t.set_placement((0.0, 0.0), align=TextEntityAlignment.LEFT)
        ex = ezdxf_bbox.extents([t], fast=False)
        if ex.has_data and ex.size.x > 0:
            return (ex.extmin.x, ex.extmin.y, ex.extmax.x, ex.extmax.y)
    finally:
        doc.blocks.delete_block(tmp_name, safe=False)
    w = text_width_drawn(text, h)
    return (0.0, -0.16 * h, w, 1.02 * h)


def add_label_block(
    msp,
    block_name: str,
    cx: float,
    cy: float,
    w: float,
    h: float,
    pad: float,
    ang: float,
    layer: str,
    text: str,
    text_color: int = 7,
    text_true_color: int | None = None,
    lead_pts: list[tuple[float, float]] | None = None,
) -> None:
    """背景塗り＋枠＋文字（＋引出線）を 1 つの DXF BLOCK にグループ化して配置する。"""
    doc = msp.doc
    if block_name in doc.blocks:
        idx = 1
        while f"{block_name}_{idx}" in doc.blocks:
            idx += 1
        block_name = f"{block_name}_{idx}"

    gx0, gy0, gx1, gy1 = measure_glyph_bbox(doc, text, h, style="Standard")
    tw_raw = max(gx1 - gx0, text_width_drawn(text, h))
    box_w = max(w, tw_raw)
    pad_x = max(pad, h * 0.45)
    pad_y = max(pad * 0.85, h * 0.35)
    hw, hh = box_w / 2.0 + pad_x, max(h, gy1 - gy0) / 2.0 + pad_y
    q = [(-hw, -hh), (hw, -hh), (hw, hh), (-hw, hh)]
    blk = doc.blocks.new(name=block_name)
    if lead_pts:
        rad = math.radians(-ang)
        ca, sa = math.cos(rad), math.sin(rad)
        local_lead = [((px - cx) * ca - (py - cy) * sa, (px - cx) * sa + (py - cy) * ca) for px, py in lead_pts]
        ld_att = {"layer": layer, "color": text_color}
        if text_true_color is not None:
            ld_att["true_color"] = text_true_color
        blk.add_lwpolyline(local_lead, dxfattribs=ld_att)

    ht = blk.add_hatch(color=51, dxfattribs={"layer": layer})
    ht.rgb = (255, 255, 220)
    ht.paths.add_polyline_path(q, is_closed=True)
    blk.add_lwpolyline(q, close=True, dxfattribs={"layer": layer})

    t_att = {"layer": layer, "color": text_color}
    if text_true_color is not None:
        t_att["true_color"] = text_true_color
    blk.add_text(text, height=h, dxfattribs=t_att).set_placement((-tw_raw / 2.0, -h * 0.50))

    msp.add_blockref(block_name, (cx, cy), dxfattribs={"layer": layer, "rotation": ang})
