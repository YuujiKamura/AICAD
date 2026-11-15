"""CADWe'll printto DDE -> Microsoft Print to PDF. usage: printto.py <tfv> <out.pdf> [<tfv> <out.pdf> ...]"""
import sys, os, time, subprocess, win32gui, win32con, win32ui, dde
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cadwell_args import parse_pairs, check_pairs, USAGE_PRINTTO

EXE = os.path.expandvars(r'%ProgramFiles(x86)%\Daitec\Civil\Civil.exe')
PRN = 'Microsoft Print to PDF'

def wins():
    out = []
    win32gui.EnumWindows(lambda h, _: out.append(h) if win32gui.IsWindowVisible(h) else None, None)
    return out

def children(h):
    out = []
    try: win32gui.EnumChildWindows(h, lambda c, _: out.append(c), None)
    except Exception: pass
    return out

_login_seen = {}

def click_ok_login():
    # 起動直後に出る (/dde 起動だと非表示の) 確認ダイアログ。可視判定せずに OK を押す
    tops = []
    win32gui.EnumWindows(lambda h, _: tops.append(h), None)
    for h in tops:
        # "CADWe'll 土木 11" (起動確認) と "ログイン" (レンタル認証: 保存済み ID/パスワードのまま ＯＫ)
        if win32gui.GetClassName(h) != '#32770' or not win32gui.GetWindowText(h).startswith(("CADWe'll", 'ログイン')):
            continue
        if win32gui.GetWindowText(h) == 'ログイン':
            first = _login_seen.setdefault(h, time.time())
            if time.time() - first < 3:  # 保存済み ID/パスワードが入るのを待つ
                continue
        for c in children(h):
            if win32gui.GetClassName(c) == 'Button' and win32gui.GetWindowText(c) in ('ＯＫ', 'OK'):
                win32gui.SendMessage(c, win32con.BM_CLICK, 0, 0); return win32gui.GetWindowText(h)
    return None

def dump_new(seen):
    tops = []
    win32gui.EnumWindows(lambda h, _: tops.append(h), None)
    for h in tops:
        if h in seen or win32gui.GetClassName(h) != '#32770': continue
        seen.add(h)
        kids = [(win32gui.GetClassName(c), win32gui.GetWindowText(c)[:80]) for c in children(h)]
        print(time.strftime('%H:%M:%S'), 'dialog', h, win32gui.IsWindowVisible(h), repr(win32gui.GetWindowText(h)), kids, flush=True)

def click_button(title, label):
    tops = []
    win32gui.EnumWindows(lambda h, _: tops.append(h), None)
    for h in tops:
        if win32gui.GetWindowText(h) == title:
            for c in children(h):
                if win32gui.GetWindowText(c) == label:
                    win32gui.SendMessage(c, win32con.BM_CLICK, 0, 0); return True
    return False

def main_window():
    tops = []
    win32gui.EnumWindows(lambda h, _: tops.append(h), None)
    return any(win32gui.GetWindowText(h) == "CADWe'll" and win32gui.GetClassName(h).startswith('Afx:')
               and win32gui.IsWindowVisible(h) for h in tops)

def close_civil():
    # 隠しデスクトップに残すと次の手動起動が DDE で見えない側に吸われる。WM_CLOSE で正規終了 (ライセンス返却)
    import psutil, win32process
    tops = []
    win32gui.EnumWindows(lambda h, _: tops.append(h), None)
    for h in tops:
        if win32gui.GetWindowText(h) == "CADWe'll" and win32gui.GetClassName(h).startswith('Afx:'):
            win32gui.PostMessage(h, win32con.WM_CLOSE, 0, 0)
    for _ in range(30):
        time.sleep(1)
        click_button('WebCADD Service System', 'ＯＫ')  # 終了時の「ご利用時間は…」
        if not any(p.info['name'] == 'Civil.exe' for p in psutil.process_iter(['name'])):
            print('civil closed', flush=True); return
    print('civil still running', flush=True)

def conv():
    srv = dde.CreateServer(); srv.Create('pyclient')
    c = dde.CreateConversation(srv)
    c.ConnectTo('Civil', 'System')
    return srv, c

class PairFailed(Exception):
    pass

def connect():
    import psutil
    fresh = not any(p.info['name'] == 'Civil.exe' for p in psutil.process_iter(['name']))
    if fresh:
        subprocess.Popen([EXE, '/dde'])
    c = None
    seen = set()
    # ログインが済んで本体窓が出るまで DDE を投げない (起動中の WM_DDE_INITIATE で落ちる疑い、2026-10-28)
    logged_in = False
    for _ in range(300):
        dump_new(seen)
        t = click_ok_login()
        if t:
            print(time.strftime('%H:%M:%S'), 'login ok:', t, flush=True)
            if t == 'ログイン': logged_in = True
        if (logged_in or not fresh) and main_window():
            time.sleep(3)
            try:
                srv, c = conv(); break
            except Exception:
                pass
        time.sleep(1)
    if c is None: raise SystemExit('DDE connect failed')
    print('dde connected', flush=True)
    return srv, c

def print_one(c, tfv, out):
    c.Exec(f'[printto("{tfv}","{PRN}","winspool","PORTPROMPT:")]')
    print('printto sent', tfv, flush=True)
    for _ in range(60):
        time.sleep(1)
        for h in wins():
            if win32gui.GetClassName(h) != '#32770': continue
            ed = [x for x in children(h) if win32gui.GetClassName(x) == 'Edit']
            title = win32gui.GetWindowText(h)
            if ed and ('保存' in title or 'Save' in title):
                win32gui.SendMessage(ed[0], win32con.WM_SETTEXT, 0, out)
                btn = [x for x in children(h) if win32gui.GetClassName(x) == 'Button' and win32gui.GetWindowText(x).startswith(('保存', '&Save', 'Save'))]
                if not btn:
                    raise PairFailed(f'save dialog has no recognized Save button: {title!r}')
                win32gui.SendMessage(btn[0], win32con.BM_CLICK, 0, 0)
                print('saved via dialog:', title, flush=True)
                for _ in range(60):
                    time.sleep(1)
                    if os.path.exists(out) and os.path.getsize(out) > 0:
                        time.sleep(2); return os.path.getsize(out)
                raise PairFailed('pdf not written')
    raise PairFailed('save dialog not found; windows: ' + str([win32gui.GetWindowText(h) for h in wins()][:20]))

def main(pairs):
    errors = check_pairs(pairs)
    if errors: raise SystemExit('\n'.join(errors))
    results = []
    try:
        srv, c = connect()
        for tfv, out in pairs:
            try:
                size = print_one(c, tfv, out)
                results.append(f'done {out} {size}')
            except Exception as e:
                results.append(f'failed {out} {e}')
                print(results[-1], flush=True)
    finally:
        close_civil()  # 途中で失敗してもライセンスは必ず返す
    for r in results: print(r, flush=True)
    if len(results) < len(pairs) or any(r.startswith('failed') for r in results):
        raise SystemExit(1)

if len(sys.argv) == 2 and sys.argv[1] == '--close':
    close_civil()
else:
    try:
        _pairs = parse_pairs(sys.argv[1:])
    except ValueError as e:
        raise SystemExit(f'{e}\n{USAGE_PRINTTO}')
    main(_pairs)
