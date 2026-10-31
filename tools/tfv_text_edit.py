"""CADWe'll .tfv text editor (in-place string replacement of text entities).

Layout (reverse engineered):
  file: 'TFAS' header, section offset table (u32 LE) at 88.., then 8-byte aligned
        records [u32 len (incl. 8-byte header)][u16 type][u16 ver] payload.
  type 0x2001 records hold a zlib stream (entity data).
  entity stream: flat records [u32 len][u16 type][u16 ver]; text entity = type 3 with
        '1e' u32 L '0f' u32 L payload(L) ; payload[0]==0x70 ; font\0 text\0 ...
"""
import os, struct, zlib, sys

FONT = 'ＭＳ ゴシック'.encode('cp932')


def iter_outer(data, start=328):
    p = start
    while p + 8 <= len(data):
        l, t, v = struct.unpack_from('<IHH', data, p)
        if l < 8:
            break
        yield p, l, t, v
        p = (p + l + 7) // 8 * 8


def text_records(u):
    p = 0
    while p < len(u):
        if p + 8 > len(u):
            raise ValueError(f'truncated TFV entity header at offset {p}')
        l, t, v = struct.unpack_from('<IHH', u, p)
        if l < 8 or p + l > len(u):
            raise ValueError(f'invalid TFV entity length {l} at offset {p}')
        if t == 3 and l < 30:
            raise ValueError(f'truncated TFV text entity at offset {p}')
        if t == 3 and u[p + 8] == 0x1e and u[p + 13] == 0x0f and u[p + 18] == 0x70:
            f = u.find(FONT, p, p + l)
            if f > 0:
                n = u.find(b'\0', f)
                e = u.find(b'\0', n + 1)
                if n < 0 or e < 0 or f - 63 < p or f + len(FONT) > p + l:
                    raise ValueError(f'malformed TFV text payload at offset {p}')
                if f + len(FONT) > p + l or e >= p + l:
                    raise ValueError(f'truncated TFV text payload at offset {p}')
                if f - 63 + 48 > p + l or p + 30 > p + l:
                    raise ValueError(f'truncated TFV text geometry at offset {p}')
                x, y, rot, h, w, ratio = struct.unpack_from('<6d', u, f - 63)
                col = struct.unpack_from('<I', u, p + 26)[0] & 0x7fffffff
                yield dict(rec=p, len=l, fp=f, ts=n + 1, te=e, text=u[n + 1:e].decode('cp932'),
                           x=x, y=y, rot=rot, h=h, w=w, ratio=ratio, align=u[f - 1], col=col)
        p += l


def edit_stream(u, edits):
    """edits: list of (match_fn, change). match_fn(rec)->bool, must match exactly once.
    change: new text (str) or dict with any of text / x / y / align (CADWe'll align flag)."""
    recs = list(text_records(u))
    plan = []
    for fn, new in edits:
        hits = [r for r in recs if fn(r)]
        if len(hits) != 1:
            raise SystemExit(f'edit {new!r}: {len(hits)} matches')
        plan.append((hits[0], new))
    plan.sort(key=lambda a: a[0]['rec'], reverse=True)
    b = bytearray(u)
    for r, change in plan:
        if isinstance(change, str):
            change = {'text': change}
        f = r['fp']
        if 'x' in change:
            struct.pack_into('<d', b, f - 63, change['x'])
        if 'y' in change:
            struct.pack_into('<d', b, f - 55, change['y'])
        if 'align' in change:
            b[f - 1] = change['align']
        if 'text' not in change:
            continue
        new = change['text']
        old = b[r['ts']:r['te']]
        nl = b'\n' if old.endswith(b'\n') else b''
        nb = new.encode('cp932') + nl
        d = len(nb) - len(old)
        b[r['ts']:r['te']] = nb
        p = r['rec']
        for off in (0, 9, 14):
            v = struct.unpack_from('<I', b, p + off)[0]
            struct.pack_into('<I', b, p + off, v + d)
    return bytes(b), plan


def apply(src, dst, edits, quiet=False):
    if os.path.exists(dst):
        raise FileExistsError(f"refusing to overwrite output: {dst}")
    data = open(src, 'rb').read()
    recs = list(iter_outer(data))
    # pick the stream that contains all matches
    remaining = list(edits)
    patches = []  # (start, old_end_padded, new_bytes_padded)
    for p, l, t, v in recs:
        if t != 0x2001 or data[p + 8] != 0x78 or not remaining:
            continue
        u = zlib.decompress(data[p + 8:p + l])
        rs = list(text_records(u))
        mine = [e for e in remaining if sum(1 for r in rs if e[0](r)) >= 1]
        if not mine:
            continue
        nu, plan = edit_stream(u, mine)
        for e in mine:
            remaining.remove(e)
        comp = zlib.compress(nu, 6)
        rec = struct.pack('<IHH', 8 + len(comp), t, v) + comp
        rec += b'\0' * ((-len(rec)) % 8)
        old_end = (p + l + 7) // 8 * 8
        patches.append((p, old_end, rec))
        if not quiet:
            for r, new in plan:
                print(f'  [{p}] {r["text"].strip()!r} -> {new!r}')
    if remaining:
        raise SystemExit(f'{len(remaining)} edits unmatched')
    patches.sort()
    out = bytearray()
    cur = 0
    shifts = []
    for s, e, rec in patches:
        out += data[cur:s]
        out += rec
        cur = e
        shifts.append((e, len(rec) - (e - s)))
    out += data[cur:]

    def shifted(pos):
        return pos + sum(d for e, d in shifts if pos >= e)
    # section offset table at 88.. (u32 values, 0xffffffff = none) up to first record at 328
    for off in range(88, 328, 4):
        v = struct.unpack_from('<I', out, off)[0]
        if v != 0xffffffff and 0 < v <= len(data):
            struct.pack_into('<I', out, off, shifted(v))
    open(dst, 'wb').write(out)
    return out


def dump(path, colfilter=None):
    data = open(path, 'rb').read()
    for p, l, t, v in iter_outer(data):
        if t == 0x2001 and data[p + 8] == 0x78:
            u = zlib.decompress(data[p + 8:p + l])
            for r in text_records(u):
                if colfilter is None or r['col'] == colfilter:
                    print(f"{p} rec{r['rec']} col{r['col']} x={r['x']:.0f} y={r['y']:.0f} r={r['rot']:.0f} h={r['h']:.0f} {r['text']!r}")


if __name__ == '__main__':
    dump(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else None)
