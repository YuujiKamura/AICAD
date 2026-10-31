"""別デスクトップ (画面に出ない) で cadwell_printto.py を走らせる。usage: cadwell_hidden.py <tfv> <out.pdf> [log]"""
import sys, os, time, win32con, win32process, win32event, win32service

if len(sys.argv) not in (3, 4):
    raise SystemExit('usage: cadwell_hidden.py <input.tfv> <new-output.pdf> [log]')
NAME = 'aicad_print'
tfv, out = sys.argv[1], (sys.argv[2] if len(sys.argv) > 2 else '')
if not os.path.isfile(tfv): raise SystemExit(f'input tfv not found: {tfv}')
if os.path.exists(out): raise SystemExit(f'refusing to overwrite output: {out}')
if not os.path.isdir(os.path.dirname(os.path.abspath(out))):
    raise SystemExit(f'output directory not found: {os.path.dirname(os.path.abspath(out))}')
log = sys.argv[3] if len(sys.argv) > 3 else os.path.join(os.environ['TEMP'], 'cadwell_hidden.log')
desk = win32service.CreateDesktop(NAME, 0, win32con.GENERIC_ALL, None)
si = win32process.STARTUPINFO()
si.lpDesktop = 'WinSta0\\' + NAME
script = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'cadwell_printto.py')
cmd = f'cmd /c ""{sys.executable}" -u "{script}" "{tfv}" "{out}" > "{log}" 2>&1"'
env = dict(os.environ, PYTHONIOENCODING='utf-8')
hp, ht, pid, tid = win32process.CreateProcess(None, cmd, None, None, False, win32con.CREATE_NO_WINDOW, env, None, si)
r = win32event.WaitForSingleObject(hp, 400 * 1000)
exit_code = win32process.GetExitCodeProcess(hp)
print('exit', exit_code, 'timeout' if r != 0 else '')
print(open(log, encoding='utf-8', errors='replace').read())
if r != win32event.WAIT_OBJECT_0:
    raise SystemExit('cadwell print timed out')
if exit_code != 0:
    raise SystemExit(f'cadwell print failed with exit code {exit_code}')
if not os.path.isfile(out) or os.path.getsize(out) == 0:
    raise SystemExit(f'cadwell print reported success but output is missing or empty: {out}')
