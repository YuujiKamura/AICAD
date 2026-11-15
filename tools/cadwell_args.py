"""cadwell_printto.py / cadwell_hidden.py の引数解析と事前チェック (win32 不要、テスト用に分離)。"""
import os

USAGE_PRINTTO = 'usage: cadwell_printto.py <input.tfv> <new-output.pdf> [<input.tfv> <new-output.pdf> ...] | --close'
USAGE_HIDDEN = ('usage: cadwell_hidden.py <input.tfv> <new-output.pdf> [log]\n'
                '       cadwell_hidden.py [--log <path>] <input.tfv> <new-output.pdf> [<input.tfv> <new-output.pdf> ...]')


def parse_pairs(args):
    """[tfv, out, tfv, out, ...] -> [(tfv, out), ...]。空・奇数個は ValueError。"""
    if not args or len(args) % 2:
        raise ValueError('expected pairs of <input.tfv> <new-output.pdf>')
    return [(args[i], args[i + 1]) for i in range(0, len(args), 2)]


def parse_hidden_args(args):
    """cadwell_hidden.py の引数 -> (pairs, log or None)。
    旧形式 <tfv> <out> [log] (3 個なら 3 個目は log) はそのまま。複数組は --log <path> で log を指定。"""
    args = list(args)
    log = None
    if '--log' in args:
        i = args.index('--log')
        if i + 1 >= len(args):
            raise ValueError('--log needs a path')
        log = args[i + 1]
        del args[i:i + 2]
        if '--log' in args:
            raise ValueError('--log given twice')
    elif len(args) == 3:
        log = args[2]
        args = args[:2]
    return parse_pairs(args), log


def check_pairs(pairs):
    """全組の事前チェック。問題の一覧を返す (空なら OK)。"""
    errors = []
    outs = set()
    for tfv, out in pairs:
        if not os.path.isfile(tfv):
            errors.append(f'input tfv not found: {tfv}')
        if os.path.exists(out):
            errors.append(f'refusing to overwrite output: {out}')
        d = os.path.dirname(os.path.abspath(out))
        if not os.path.isdir(d):
            errors.append(f'output directory not found: {d}')
        key = os.path.normcase(os.path.abspath(out))
        if key in outs:
            errors.append(f'output given twice: {out}')
        outs.add(key)
    return errors


def timeout_seconds(n_pairs, startup=400, per_pair=130):
    """全体タイムアウト: 起動+ログイン+1 組目 (従来の 400 s) + 2 組目以降 1 組あたり per_pair。"""
    return startup + per_pair * max(0, n_pairs - 1)
