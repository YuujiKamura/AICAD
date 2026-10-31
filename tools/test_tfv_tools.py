import struct
import zlib

import pytest

import tfv_redline_layout as RL
import tfv_text_edit as T


def rec(text, x=0.0, y=0.0, align=1, h=2500.0, w=2500.0, rot=0.0, ratio=100.0):
    return dict(rec=0, text=text, x=x, y=y, align=align, h=h, w=w,
                rot=rot, ratio=ratio, col=8)


def make_text_record(text, *, x=10.0, y=20.0, align=RL.AL_BL, color=8):
    encoded = text.encode("cp932")
    font = T.FONT
    font_pos = 100
    end = font_pos + len(font) + 1 + len(encoded) + 1
    data = bytearray(end)
    struct.pack_into("<IHH", data, 0, end, 3, 1)
    data[8] = 0x1E
    struct.pack_into("<I", data, 9, 4)
    data[13] = 0x0F
    struct.pack_into("<I", data, 14, 4)
    data[18] = 0x70
    struct.pack_into("<I", data, 26, color)
    struct.pack_into("<6d", data, font_pos - 63, x, y, 0.0, 2500.0, 2500.0, 0.0)
    data[font_pos - 1] = align
    data[font_pos:font_pos + len(font)] = font
    text_pos = font_pos + len(font) + 1
    data[text_pos:text_pos + len(encoded)] = encoded
    return bytes(data)


def make_tfv(path, text="LABEL=1"):
    stream = make_text_record(text)
    compressed = zlib.compress(stream, 6)
    first = struct.pack("<IHH", 8 + len(compressed), 0x2001, 1) + compressed
    first += b"\0" * ((-len(first)) % 8)
    next_record_pos = 328 + len(first)
    second = struct.pack("<IHH", 8, 0x2002, 1)

    data = bytearray(328)
    data[:4] = b"TFAS"
    struct.pack_into("<I", data, 88, next_record_pos)
    data.extend(first)
    data.extend(second)
    path.write_bytes(data)
    return next_record_pos


def test_weight_and_width_ratio():
    assert RL.weight("ab") == 1.0
    assert RL.weight("全角") == 2.0
    assert RL.weight("ｷﾞ") == 1.0
    assert RL.advance(rec("x", ratio=0.0)) == 2500.0
    assert RL.advance(rec("x", ratio=100.0)) == 2500.0 * RL.K


def test_text_box_alignment():
    width = 2500.0 * RL.K
    assert RL.text_box(rec("ab"))[:3] == (0.0, width, 0.0)
    left, right, bottom, _ = RL.text_box(rec("ab", align=RL.AL_BC))
    assert pytest.approx(right - left) == width
    assert pytest.approx((left + right) / 2) == RL.BIAS
    assert RL.text_box(rec("ab", align=8))[2] == -1250.0


def test_substring_span_selects_last_match():
    r = rec("L=1m L=1m")
    x0, x1, _ = RL.substring_span(r, "L=1m", last=True)
    assert pytest.approx(x0) == 2.5 * 2500.0 * RL.K
    assert pytest.approx(x1 - x0) == 2.0 * 2500.0 * RL.K


def test_segment_intersection():
    box = (0, 10, 0, 10)
    assert RL._seg_hits_box((-5, 5, 15, 5), box)
    assert not RL._seg_hits_box((-5, 20, 15, 20), box)
    assert RL._seg_hits_box((-5, -5, 15, 15), box)


def test_apply_edits_synthetic_tfv_and_updates_section_offset(tmp_path):
    src = tmp_path / "source.tfv"
    dst = tmp_path / "edited.tfv"
    old_next = make_tfv(src)

    T.apply(src, dst, [
        (lambda r: r["text"] == "LABEL=1",
         {"text": "LABEL=LONGER", "x": 321.0, "y": 654.0, "align": RL.AL_BC})
    ], quiet=True)

    result = dst.read_bytes()
    outer = list(T.iter_outer(result))
    stream = zlib.decompress(result[outer[0][0] + 8:outer[0][0] + outer[0][1]])
    edited = list(T.text_records(stream))
    assert len(edited) == 1
    assert (edited[0]["text"], edited[0]["x"], edited[0]["y"], edited[0]["align"]) == (
        "LABEL=LONGER", 321.0, 654.0, RL.AL_BC)
    new_next = struct.unpack_from("<I", result, 88)[0]
    assert new_next > old_next
    assert outer[1][0] == new_next


def test_apply_requires_exactly_one_matching_record(tmp_path):
    src = tmp_path / "source.tfv"
    dst = tmp_path / "edited.tfv"
    make_tfv(src)

    with pytest.raises(SystemExit, match="edits unmatched"):
        T.apply(src, dst, [(lambda r: r["text"] == "missing", "replacement")], quiet=True)

    assert not dst.exists()


def test_apply_refuses_to_overwrite_existing_output(tmp_path):
    src = tmp_path / "source.tfv"
    dst = tmp_path / "existing.tfv"
    make_tfv(src)
    dst.write_bytes(b"keep this file")

    with pytest.raises(FileExistsError, match="refusing to overwrite"):
        T.apply(src, dst, [(lambda r: r["text"] == "LABEL=1", "LABEL=2")], quiet=True)

    assert dst.read_bytes() == b"keep this file"


def test_text_records_rejects_truncated_entity_header():
    with pytest.raises(ValueError, match="truncated TFV entity header"):
        list(T.text_records(b"\0" * 7))


def test_text_records_rejects_entity_length_past_end():
    with pytest.raises(ValueError, match="invalid TFV entity length"):
        list(T.text_records(struct.pack("<IHH", 16, 1, 1) + b"\0" * 4))
