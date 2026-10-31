"""DXF -> PDF (A3, 1:1 frame) via ezdxf+matplotlib. Text style 'txt' is mapped to MS Gothic in memory only."""
import os, sys, ezdxf, matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from ezdxf.addons.drawing import RenderContext, Frontend
from ezdxf.addons.drawing.matplotlib import MatplotlibBackend
from ezdxf.addons.drawing.config import Configuration, BackgroundPolicy, ColorPolicy

if len(sys.argv) != 3:
    raise SystemExit('usage: dxf2pdf.py <input.dxf> <new-output.pdf>')
src, out = sys.argv[1], sys.argv[2]
if not os.path.isfile(src): raise SystemExit(f'input DXF not found: {src}')
if os.path.exists(out): raise SystemExit(f'refusing to overwrite output: {out}')
if not os.path.isdir(os.path.dirname(os.path.abspath(out))):
    raise SystemExit(f'output directory not found: {os.path.dirname(os.path.abspath(out))}')
doc = ezdxf.readfile(src)
for s in doc.styles:
    s.dxf.font = 'msgothic.ttc'
W, H = 420500, 297000
fig = plt.figure(figsize=(W / 25400, H / 25400))
ax = fig.add_axes([0, 0, 1, 1]); ax.set_axis_off()
cfg = Configuration(background_policy=BackgroundPolicy.WHITE)
Frontend(RenderContext(doc), MatplotlibBackend(ax), config=cfg).draw_layout(doc.modelspace(), finalize=False)
ax.set_xlim(0, W); ax.set_ylim(0, H); ax.set_aspect('equal')
with open(out, 'xb') as output:
    fig.savefig(output, format='pdf')
