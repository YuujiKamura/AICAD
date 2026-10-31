"""朱書きをシアン原数値の直上に揃える配置計算 (CADWe'll .tfv 用)。

文字送り: 全角 = w*k, 半角 = w*k/2。k はレコードの幅比欄で決まる
  (幅比 100 -> K=1.0607: CADWe'll 画面実測 / 幅比 0 -> 1.0: 第5号 実線行を user が手で揃えた位置から逆算)。
置き場所の優先順 (2026-10-27 user 手直しより): 直上 -> 右 -> 直下。注記ごとに prefer='below' で 直上 -> 直下 -> 右。
  直上: 基線 = 原数値の基線 + 1.0895h / 直下: 上端 = 原数値の基線 - 0.27h (user が横断歩道で置いた位置)
  右: 同じ基線、全角1字空け
"""
import struct, zlib
import tfv_text_edit as T

K = 1.0607
BIAS = 0.0  # 中央揃え文字列の左端補正。user の横断歩道手直し位置 (124900 vs 理論 124840) から 0 に戻した
V_OFFSET = 1.0895
BELOW_GAP = 0.27  # 直下置きの、原数値の基線から朱書き上端までの間隔 (文字高比)
CLEAR = 0.1  # 文字高に対する最小クリアランス

AL_BL, AL_BC = 0x01, 0x02
_HL = {1: 'L', 8: 'L', 0x10: 'L', 0x40: 'L', 2: 'C', 4: 'C', 0x20: 'C', 3: 'R', 0x0c: 'R'}
_VL = {1: 'B', 2: 'B', 3: 'B', 4: 'M', 8: 'M', 0x0c: 'M', 0x10: 'T', 0x20: 'T', 0x40: 'T'}


def weight(s):
    return sum(0.5 if (0x20 <= ord(c) <= 0x7e or 0xff61 <= ord(c) <= 0xff9f) else 1.0 for c in s)


def advance(r):
    """全角1字の送り (幅比欄 0 は文字幅ちょうど、100 は CADWe'll 実測の K 倍)"""
    return r['w'] * (K if r.get('ratio', 100.0) > 0 else 1.0)


def text_box(r, text=None):
    """(left, right, bottom, top) 回転0のみ厳密、それ以外は外接矩形の近似"""
    s = (r['text'] if text is None else text).rstrip('\n')
    wid = weight(s) * advance(r)
    h = r['h']
    hl, vl = _HL.get(r['align'], 'L'), _VL.get(r['align'], 'B')
    left = r['x'] - {'L': 0, 'C': wid / 2, 'R': wid}[hl] + (BIAS if hl == 'C' else 0)
    bottom = r['y'] - {'B': 0, 'M': h / 2, 'T': h}[vl]
    rot = round(r['rot']) % 360
    if rot == 0:
        return left, left + wid, bottom, bottom + h
    # 90/270: 挿入点まわりに回転した外接矩形
    import math
    pts = [(left - r['x'], bottom - r['y']), (left + wid - r['x'], bottom - r['y']),
           (left - r['x'], bottom + h - r['y']), (left + wid - r['x'], bottom + h - r['y'])]
    a = math.radians(rot)
    xs = [r['x'] + px * math.cos(a) - py * math.sin(a) for px, py in pts]
    ys = [r['y'] + px * math.sin(a) + py * math.cos(a) for px, py in pts]
    return min(xs), max(xs), min(ys), max(ys)


def substring_span(r, target, last=False):
    s = r['text'].rstrip('\n')
    i = s.rfind(target) if last else s.find(target)
    if i < 0:
        raise SystemExit(f'{target!r} not in {s!r}')
    l, _, b, _ = text_box(r)
    unit = advance(r)
    x0 = l + weight(s[:i]) * unit
    return x0, x0 + weight(target) * unit, b


def lines_in_stream(u):
    """水平・垂直・単独線分 (x1,y1,x2,y2)"""
    out = []
    q = 0
    while q < len(u):
        L, t, v = struct.unpack_from('<IHH', u, q)
        if t == 3 and u[q + 8] == 0x1e:
            rl = struct.unpack_from('<I', u, q + 9)[0]
            tv = struct.unpack_from('<I', u, q + 18)[0]
            if rl == 0x28 and tv == 24:
                y, a, b = struct.unpack_from('<3d', u, q + 34)
                out.append((a, y, b, y))
            elif rl == 0x28 and tv == 32:
                x, a, b = struct.unpack_from('<3d', u, q + 34)
                out.append((x, a, x, b))
            elif rl == 0x30:
                out.append(struct.unpack_from('<4d', u, q + 34))
        q += L
    return out


def _seg_hits_box(seg, box):
    x1, y1, x2, y2 = seg
    l, r, b, t = box
    if max(x1, x2) < l or min(x1, x2) > r or max(y1, y2) < b or min(y1, y2) > t:
        return False
    # Liang-Barsky
    dx, dy = x2 - x1, y2 - y1
    t0, t1 = 0.0, 1.0
    for p, q in ((-dx, x1 - l), (dx, r - x1), (-dy, y1 - b), (dy, t - y1)):
        if p == 0:
            if q < 0:
                return False
        else:
            tt = q / p
            if p < 0:
                t0 = max(t0, tt)
            else:
                t1 = min(t1, tt)
            if t0 > t1:
                return False
    return True


def _overlap(a, b):
    return a[0] < b[1] and b[0] < a[1] and a[2] < b[3] and b[2] < a[3]


class Layout:
    """1 ストリーム分の配置。obstacles は配置済み朱書きを含め逐次更新する。"""

    def __init__(self, u):
        self.recs = list(T.text_records(u))
        self.lines = lines_in_stream(u)
        self.placed = []  # (box, label)
        self.moved = {}   # rec -> override dict (cyan 行の移動など)
        self.managed = set()  # 再配置する朱書き (旧位置は障害物から外す)

    def find(self, pred):
        hits = [r for r in self.recs if pred(r)]
        if len(hits) != 1:
            raise SystemExit(f'{len(hits)} matches')
        return hits[0]

    def eff(self, r):
        o = self.moved.get(r['rec'])
        return dict(r, **o) if o else r

    def collides(self, box, ignore):
        h = box[3] - box[2]
        pad = h * CLEAR
        grown = (box[0] - pad, box[1] + pad, box[2] - pad, box[3] + pad)
        for r in self.recs:
            if r['rec'] in ignore or r['rec'] in self.managed:  # 再配置中の朱書きは placed で判定
                continue
            if _overlap(grown, text_box(self.eff(r))):
                return f"text {r['text'].strip()[:20]!r}"
        for b, lab in self.placed:
            old_h = b[3] - b[2]
            old_pad = old_h * CLEAR
            old_grown = (b[0] - old_pad, b[1] + old_pad, b[2] - old_pad, b[3] + old_pad)
            if _overlap(grown, old_grown):
                return f'red {lab!r}'
        shrunk = (box[0] + pad, box[1] - pad, box[2] + pad, box[3] - pad)
        for seg in self.lines:
            if _seg_hits_box(seg, shrunk):
                return f'line {tuple(round(v) for v in seg)}'
        return None

    def place(self, red, cyan, target, new_text, last=False, prefer='above'):
        """red: 朱書きレコード, cyan: 原数値レコード。戻り値 edit change dict"""
        c = self.eff(cyan)
        x0, x1, base = substring_span(c, target, last)
        h = red['h']
        ditto = new_text == '〃'
        tw = weight(new_text) * advance(red)
        cands = []
        above_y = base + V_OFFSET * c['h']
        if ditto:
            cx = (x0 + x1) / 2
            cands.append(('above', dict(x=cx, y=above_y, align=AL_BC), (cx - tw / 2, cx + tw / 2, above_y, above_y + h)))
        else:
            cands.append(('above', dict(x=x0, y=above_y, align=AL_BL), (x0, x0 + tw, above_y, above_y + h)))
        below_y = base - BELOW_GAP * c['h'] - h
        if ditto:
            cands.append(('below', dict(x=cx, y=below_y, align=AL_BC), (cx - tw / 2, cx + tw / 2, below_y, below_y + h)))
        else:
            cands.append(('below', dict(x=x0, y=below_y, align=AL_BL), (x0, x0 + tw, below_y, below_y + h)))
        gap = advance(red)  # 全角1字空け
        cands.append(('right', dict(x=x1 + gap, y=base, align=AL_BL), (x1 + gap, x1 + gap + tw, base, base + h)))
        # 既定は 直上 -> 右 -> 直下 (表の行内の〃は右のまま: user 手直しで維持された配置)。
        # prefer='below' は 直上 -> 直下 -> 右 (横断歩道のように右へ出すと引出線から外れる注記)
        order = ['above', 'below', 'right'] if prefer == 'below' else ['above', 'right', 'below']
        cands.sort(key=lambda c: order.index(c[0]))
        why = []
        for name, ch, box in cands:
            hit = self.collides(box, {cyan['rec'], red['rec']})
            if not hit:
                self.placed.append((box, new_text))
                ch['text'] = new_text
                return name, ch
            why.append(f'{name}: {hit}')
        raise SystemExit(f'{new_text!r} over {target!r}: no free position ({"; ".join(why)})')


def stream_of(data, want):
    for p, l, t, v in T.iter_outer(data):
        if p == want:
            return zlib.decompress(data[p + 8:p + l])
    raise SystemExit(f'stream {want} not found')
