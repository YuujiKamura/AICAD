"""別デスクトップ (画面に出ない) で cadwell_printto.py を走らせる。usage: cadwell_hidden.py <tfv> <out.pdf> [log] | [--log <path>] <tfv> <out.pdf> [<tfv> <out.pdf> ...]"""
import sys, os, time, win32con, win32process, win32event, win32service
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cadwell_args import parse_hidden_args, check_pairs, timeout_seconds, USAGE_HIDDEN

NAME = 'aicad_print'
try:
    pairs, log = parse_hidden_args(sys.argv[1:])
except ValueError as e:
    raise SystemExit(f'{e}\n{USAGE_HIDDEN}')
errors = check_pairs(pairs)
if errors: raise SystemExit('\n'.join(errors))
if log is None: log = os.path.join(os.environ['TEMP'], 'cadwell_hidden.log')
desk = win32service.CreateDesktop(NAME, 0, win32con.GENERIC_ALL, None)
si = win32process.STARTUPINFO()
si.lpDesktop = 'WinSta0\\' + NAME
script = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'cadwell_printto.py')
pair_args = ' '.join(f'"{t}" "{o}"' for t, o in pairs)
cmd = f'cmd /c ""{sys.executable}" -u "{script}" {pair_args} > "{log}" 2>&1"'
env = dict(os.environ, PYTHONIOENCODING='utf-8')
hp, ht, pid, tid = win32process.CreateProcess(None, cmd, None, None, False, win32con.CREATE_NO_WINDOW, env, None, si)
r = win32event.WaitForSingleObject(hp, timeout_seconds(len(pairs)) * 1000)
exit_code = win32process.GetExitCodeProcess(hp)
print('exit', exit_code, 'timeout' if r != 0 else '')
print(open(log, encoding='utf-8', errors='replace').read())
if r != win32event.WAIT_OBJECT_0:
    raise SystemExit('cadwell print timed out')
if exit_code != 0:
    raise SystemExit(f'cadwell print failed with exit code {exit_code}')
missing = [o for _, o in pairs if not os.path.isfile(o) or os.path.getsize(o) == 0]
if missing:
    raise SystemExit(f'cadwell print reported success but output is missing or empty: {missing}')
