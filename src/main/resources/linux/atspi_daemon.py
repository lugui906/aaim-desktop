import sys, json, os, time
import pyatspi

LIMIT = 800
DEADLINE_SEC = 3.0
REFS = {}
APP_INDEX = -1
APP_NAME = ""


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


def extents(n, ox=0, oy=0):
    try:
        c = n.queryComponent()
        e = c.getExtents(pyatspi.DESKTOP_COORDS)
        if e.x == 0 and e.y == 0:
            # GTK4/Wayland 的 SCREEN 坐标常是 (0,0)：用窗口内坐标 + 窗口原点
            w = c.getExtents(pyatspi.WINDOW_COORDS)
            return w.x + ox, w.y + oy, int(w.width), int(w.height)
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


def find_window(app):
    if app is None:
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
            return w
    for w in windows:
        if has_state(w, pyatspi.STATE_SHOWING):
            return w
    return windows[0] if windows else None


def do_tree(index, ox=0, oy=0):
    global REFS, APP_INDEX, APP_NAME
    desk = pyatspi.Registry.getDesktop(0)
    if index < 0 or index >= desk.childCount:
        return {"ok": False, "error": "应用索引无效"}
    app = desk.getChildAtIndex(index)
    if app is None:
        return {"ok": False, "error": "应用不存在"}
    APP_INDEX = index
    APP_NAME = name(app)
    root = find_window(app)
    if root is None:
        return {"ok": False, "error": "没有窗口"}

    REFS = {}
    lines = ["[AT-SPI] 活动窗口: " + (name(root) or "(无标题)") + ((" · " + APP_NAME) if APP_NAME else "")]
    count = [0]
    deadline = time.time() + DEADLINE_SEC

    def walk(n, d):
        if n is None or count[0] >= LIMIT or time.time() > deadline:
            return
        count[0] += 1
        r = role(n)
        label = " ".join((name(n) or text(n)).split())
        if label and r != "application":
            if len(label) > 120:
                label = label[:120] + "…"
            x, y, w, h = extents(n, ox, oy)
            acts = actions(n)
            if r in ("frame", "window", "dialog", "alert"):
                acts = []
            idx = count[0]
            act_txt = ("  {" + ",".join(acts) + "}") if acts else ""
            lines.append("%s[e%d] %s %s (%d,%d %dx%d)%s" % ("  " * d, idx, r or "?", label, x, y, w, h, act_txt))
            REFS["e%d" % idx] = {
                "app_index": APP_INDEX, "role": r, "name": label,
                "x": x, "y": y, "w": w, "h": h, "actions": acts,
            }
        try:
            nc = n.childCount
        except Exception:
            nc = 0
        for k in range(nc):
            if count[0] >= LIMIT or time.time() > deadline:
                break
            walk(safe(lambda: n.getChildAtIndex(k)), d + 1)

    walk(root, 0)
    elems = []
    for rid, e in REFS.items():
        elems.append("%s\t%s\t%s\t%d\t%d\t%d\t%d\t%s" % (
            rid[1:], e["role"], e["name"], e["x"], e["y"], e["w"], e["h"], ",".join(e["actions"]),
        ))
    return {"ok": True, "tree": "\n".join(lines), "elems": "\n".join(elems)}


def norm(s):
    return " ".join((s or "").split())


def matches(n, ref):
    try:
        if (n.getRoleName() or "") != (ref.get("role") or ""):
            return False
        nm = norm(n.name or text(n))
        target = norm(ref.get("name"))
        return nm == target or nm.startswith(target.rstrip("…"))
    except Exception:
        return False


def find_node(n, ref, depth=0):
    if n is None or depth > 14:
        return None
    if matches(n, ref):
        return n
    try:
        count = n.childCount
    except Exception:
        count = 0
    for i in range(count):
        got = find_node(safe(lambda: n.getChildAtIndex(i)), ref, depth + 1)
        if got is not None:
            return got
    return None


def do_action(rid):
    ref = REFS.get(rid)
    if not ref:
        return {"ok": False, "error": "没有 %s（界面可能已变化）" % rid}
    desk = pyatspi.Registry.getDesktop(0)
    node = None
    try:
        app = desk.getChildAtIndex(ref["app_index"])
        node = find_node(app, ref)
    except Exception:
        node = None
    if node is None:
        return {"ok": False, "error": "找不到元素"}
    try:
        a = node.queryAction()
        if a.nActions <= 0:
            return {"ok": False, "noaction": True, "error": "没有 action"}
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
            return {"ok": False, "noaction": True, "error": "只有窗口级 action"}
        a.doAction(idx)
        return {"ok": True, "action": a.getName(idx) or ""}
    except Exception as e:
        return {"ok": False, "error": "action 失败: %s" % e}


def main():
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            print(json.dumps({"ok": False, "error": "bad json"}), flush=True)
            continue
        cmd = req.get("cmd")
        try:
            if cmd == "ping":
                res = {"ok": True}
            elif cmd == "tree":
                res = do_tree(int(req.get("index", -1)), int(req.get("x", 0)), int(req.get("y", 0)))
            elif cmd == "action":
                res = do_action(str(req.get("ref", "")))
            elif cmd == "quit":
                print(json.dumps({"ok": True}), flush=True)
                return
            else:
                res = {"ok": False, "error": "unknown cmd"}
        except Exception as e:
            res = {"ok": False, "error": str(e)}
        print(json.dumps(res, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
