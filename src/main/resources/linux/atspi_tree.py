import os, sys, time, json

try:
    import pyatspi
except Exception as e:
    print("AAIM_TREE_ERROR: 没有 pyatspi (%s)" % e)
    sys.exit(0)

LIMIT = 800
DEADLINE = time.time() + 5.0
APP_INDEX = -1
if len(sys.argv) > 1:
    try:
        APP_INDEX = int(sys.argv[1])
    except Exception:
        APP_INDEX = -1
TARGET = (sys.argv[2] if len(sys.argv) > 2 else "").strip().lower()
OFF_X = int(sys.argv[3]) if len(sys.argv) > 3 and sys.argv[3].lstrip("-").isdigit() else 0
OFF_Y = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4].lstrip("-").isdigit() else 0


def safe(fn, default=None):
    try:
        return fn()
    except Exception:
        return default


def role(n):
    return safe(n.getRoleName, "") or ""


def name(n):
    return (safe(lambda: n.name, "") or "").strip()


def text(n):
    try:
        t = n.queryText()
        return (t.getText(0, min(t.characterCount, 160)) or "").strip()
    except Exception:
        return ""


def extents(n):
    try:
        c = n.queryComponent()
        e = c.getExtents(pyatspi.DESKTOP_COORDS)
        if e.x == 0 and e.y == 0:
            w = c.getExtents(pyatspi.WINDOW_COORDS)
            return w.x + OFF_X, w.y + OFF_Y, int(w.width), int(w.height)
        return int(e.x), int(e.y), int(e.width), int(e.height)
    except Exception:
        return 0, 0, 0, 0


def actions(n):
    out = []
    try:
        a = n.queryAction()
        for i in range(a.nActions):
            out.append(a.getName(i))
    except Exception:
        pass
    return out


def has_state(n, st):
    try:
        return n.getState().contains(st)
    except Exception:
        return False


desk = pyatspi.Registry.getDesktop(0)
root = None
app_name = ""


def pick_window(app):
    global app_name
    if app is None:
        return None
    aname = name(app)
    if not aname:
        return None
    if TARGET and TARGET not in aname.lower():
        return None
    windows = []
    try:
        for j in range(app.childCount):
            w = app.getChildAtIndex(j)
            if w is not None and role(w) in ("frame", "dialog", "window", "alert"):
                windows.append(w)
    except Exception:
        return None
    for w in windows:
        if has_state(w, pyatspi.STATE_ACTIVE):
            app_name = aname
            return w
    for w in windows:
        if has_state(w, pyatspi.STATE_SHOWING):
            app_name = aname
            return w
    if windows:
        app_name = aname
        return windows[0]
    return None


if APP_INDEX >= 0:
    try:
        root = pick_window(desk.getChildAtIndex(APP_INDEX))
    except Exception:
        root = None
else:
    for i in range(desk.childCount):
        app = desk.getChildAtIndex(i)
        if app is None:
            continue
        aname = name(app)
        if not aname:
            continue
        root = pick_window(app)
        if root is not None:
            break

if root is None:
    print("AAIM_TREE_ERROR: AT-SPI 没找到活动窗口（应用未暴露无障碍树）")
    sys.exit(0)

lines = []
refs = {}
count = [0]
title = name(root) or "(无标题)"
lines.append("[AT-SPI] 活动窗口: " + title + ((" · " + app_name) if app_name else ""))


def walk(n, d):
    if n is None or count[0] >= LIMIT or time.time() > DEADLINE:
        return
    count[0] += 1
    r = role(n)
    label = name(n) or text(n)
    label = " ".join(label.split())
    if label and r != "application":
        if len(label) > 120:
            label = label[:120] + "…"
        x, y, w, h = extents(n)
        acts = actions(n)
        if r in ("frame", "window", "dialog", "alert"):
            acts = []  # 窗口级动作（win.close 等）不给模型，避免误关窗口
        idx = count[0]
        act_txt = ("  {" + ",".join(acts) + "}") if acts else ""
        lines.append("%s[e%d] %s %s (%d,%d %dx%d)%s" % ("  " * d, idx, r or "?", label, x, y, w, h, act_txt))
        refs["e%d" % idx] = {
            "app": app_name, "role": r, "name": label,
            "x": x, "y": y, "w": w, "h": h, "actions": acts,
        }
    nc = safe(lambda: n.childCount, 0) or 0
    for k in range(nc):
        if count[0] >= LIMIT or time.time() > DEADLINE:
            break
        walk(safe(lambda: n.getChildAtIndex(k)), d + 1)


walk(root, 0)

try:
    d = os.path.expanduser("~/.aaim")
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "atspi_refs.json"), "w", encoding="utf-8") as f:
        json.dump({"app": app_name, "app_index": APP_INDEX, "refs": refs}, f, ensure_ascii=False)
except Exception:
    pass

print("AAIM_TREE_BEGIN")
print("\n".join(lines))
print("AAIM_ELEM_BEGIN")
for rid, e in refs.items():
    print("%s\t%s\t%s\t%d\t%d\t%d\t%d\t%s" % (
        rid[1:], e["role"], e["name"], e["x"], e["y"], e["w"], e["h"], ",".join(e["actions"]),
    ))
