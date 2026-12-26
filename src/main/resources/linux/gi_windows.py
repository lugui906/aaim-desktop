import sys, json, subprocess
from concurrent.futures import ThreadPoolExecutor

PROBE_TIMEOUT = 1.5


def run_probe(i):
    import gi
    gi.require_version('Atspi', '2.0')
    from gi.repository import Atspi

    Atspi.init()
    desk = Atspi.get_desktop(0)
    try:
        app = desk.get_child_at_index(i)
    except Exception:
        return []
    if not app:
        return []
    try:
        aname = (app.get_name() or '').replace('\t', ' ')
    except Exception:
        return []
    if not aname:
        return []

    rows = []
    try:
        n = app.get_child_count()
    except Exception:
        n = 0
    for j in range(n):
        try:
            w = app.get_child_at_index(j)
        except Exception:
            continue
        if not w:
            continue
        try:
            role = (w.get_role_name() or '').lower()
        except Exception:
            continue
        if role not in ('frame', 'dialog', 'window', 'alert'):
            continue
        try:
            focused = w.get_state_set().contains(Atspi.StateType.ACTIVE)
        except Exception:
            focused = False
        x = y = wd = ht = 0
        try:
            c = w.get_component_iface()
            if c:
                e = c.get_extents(Atspi.CoordType.SCREEN)
                x, y, wd, ht = int(e.x), int(e.y), int(e.width), int(e.height)
        except Exception:
            pass
        try:
            title = (w.get_name() or '').replace('\t', ' ')
        except Exception:
            title = ''
        rows.append({
            'app': aname, 'title': title, 'x': x, 'y': y, 'w': wd, 'h': ht,
            'focused': bool(focused), 'index': i,
        })
    return rows


def probe(i):
    try:
        out = subprocess.run(
            [sys.executable, __file__, '--probe', str(i)],
            capture_output=True, text=True, timeout=PROBE_TIMEOUT,
        )
        if out.returncode == 0 and out.stdout.strip():
            return json.loads(out.stdout)
    except Exception:
        return None
    return None


if '--probe' in sys.argv:
    idx = int(sys.argv[sys.argv.index('--probe') + 1])
    print(json.dumps(run_probe(idx), ensure_ascii=False))
    sys.exit(0)

import gi
gi.require_version('Atspi', '2.0')
from gi.repository import Atspi

Atspi.init()
desk = Atspi.get_desktop(0)
count = desk.get_child_count()

rows = []
with ThreadPoolExecutor(max_workers=6) as ex:
    for res in ex.map(probe, range(count)):
        if res:
            rows.extend(res)

print("AAIM_WIN_BEGIN")
for r in rows:
    print("%s\t%s\t%d\t%d\t%d\t%d\t%d\t%d" % (
        r['app'], r['title'], r['x'], r['y'], r['w'], r['h'],
        1 if r['focused'] else 0, r['index'],
    ))
