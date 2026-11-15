"""CADWe'll printto DDE -> Microsoft Print to PDF. usage: printto.py <tfv> <out.pdf>"""
import sys, os, time, subprocess, win32gui, win32con, win32ui, dde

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

def main(tfv, out):
    import psutil
    if not os.path.isfile(tfv): raise SystemExit(f'input tfv not found: {tfv}')
    if os.path.exists(out): raise SystemExit(f'refusing to overwrite output: {out}')
    if not os.path.isdir(os.path.dirname(os.path.abspath(out))):
        raise SystemExit(f'output directory not found: {os.path.dirname(os.path.abspath(out))}')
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
    c.Exec(f'[printto("{tfv}","{PRN}","winspool","PORTPROMPT:")]')
    print('printto sent')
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
                    raise SystemExit(f'save dialog has no recognized Save button: {title!r}')
                win32gui.SendMessage(btn[0], win32con.BM_CLICK, 0, 0)
                print('saved via dialog:', title)
                for _ in range(60):
                    time.sleep(1)
                    if os.path.exists(out) and os.path.getsize(out) > 0:
                        time.sleep(2); print('done', os.path.getsize(out), flush=True); close_civil(); return
                raise SystemExit('pdf not written')
    raise SystemExit('save dialog not found; windows: ' + str([win32gui.GetWindowText(h) for h in wins()][:20]))

if len(sys.argv) == 2 and sys.argv[1] == '--close':
    close_civil()
elif len(sys.argv) == 3:
    main(sys.argv[1], sys.argv[2])
else:
    raise SystemExit('usage: cadwell_printto.py <input.tfv> <new-output.pdf> | --close')
