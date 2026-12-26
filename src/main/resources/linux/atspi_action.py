import os, sys, json

try:
    import pyatspi
except Exception as e:
    print("ERROR: 没有 pyatspi (%s)" % e)
    sys.exit(0)

rid = sys.argv[1] if len(sys.argv) > 1 else ""
cache_path = os.path.expanduser("~/.aaim/atspi_refs.json")
try:
    with open(cache_path, encoding="utf-8") as f:
        cache = json.load(f)
except Exception as e:
    print("ERROR: 读不到 ref 缓存 (%s)" % e)
    sys.exit(0)

ref = (cache.get("refs") or {}).get(rid)
if not ref:
    print("ERROR: 没有 %s" % rid)
    sys.exit(0)


def norm(s):
    return " ".join((s or "").split())


def matches(n, r):
    try:
        if (n.getRoleName() or "") != (r.get("role") or ""):
            return False
        nm = norm(n.name or text(n))
        target = norm(r.get("name"))
        if not (nm == target or nm.startswith(target.rstrip("…"))):
            return False
        c = n.queryComponent()
        e = c.getExtents(pyatspi.DESKTOP_COORDS)
        return abs(int(e.x) - int(r.get("x", 0))) <= 4 and abs(int(e.y) - int(r.get("y", 0))) <= 4
    except Exception:
        return False


def find(n, r, depth=0):
    if n is None or depth > 14:
        return None
    if matches(n, r):
        return n
    try:
        count = n.childCount
    except Exception:
        count = 0
    for i in range(count):
        try:
            c = n.getChildAtIndex(i)
        except Exception:
            continue
        got = find(c, r, depth + 1)
        if got is not None:
            return got
    return None


desk = pyatspi.Registry.getDesktop(0)
node = None

app_index = cache.get("app_index", -1)
if isinstance(app_index, int) and app_index >= 0:
    try:
        app = desk.get_child_at_index(app_index)
        if app is not None:
            node = find(app, ref)
    except Exception:
        node = None

if node is None:
    for i in range(desk.childCount):
        app = desk.getChildAtIndex(i)
        if app is None:
            continue
        aname = norm(app.name)
        if not aname:
            continue
        if cache.get("app") and aname != norm(cache["app"]):
            continue
        node = find(app, ref)
        if node is not None:
            break

if node is None:
    for i in range(desk.childCount):
        app = desk.getChildAtIndex(i)
        if app is None:
            continue
        if not norm(app.name):
            continue
        node = find(app, ref)
        if node is not None:
            break

if node is None:
    print("ERROR: 找不到元素（界面可能已变化）")
    sys.exit(0)

try:
    a = node.queryAction()
    if a.nActions <= 0:
        print("NOACTION")
        sys.exit(0)
    dangerous = {"win.close", "window.close", "win.quit", "window.quit"}
    prefer = ("click", "press", "activate", "toggle", "open", "default.activate")
    idx = None
    for want in prefer:
        for i in range(a.nActions):
            if (a.getName(i) or "").lower() == want:
                idx = i
                break
        if idx is not None:
            break
    if idx is None:
        for i in range(a.nActions):
            nm = (a.getName(i) or "").lower()
            if nm not in dangerous and not nm.startswith("win.") and not nm.startswith("window."):
                idx = i
                break
    if idx is None:
        print("NOACTION")
        sys.exit(0)
    a.doAction(idx)
    print("OK %s" % (a.getName(idx) or ""))
except Exception as e:
    print("ERROR: 执行 action 失败 (%s)" % e)
