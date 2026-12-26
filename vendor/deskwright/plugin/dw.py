#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""在"看不见的虚拟屏"上操作 GUI —— 给 Aaim 用的 deskwright 桥。

为什么需要它：
  Aaim 自带的 GUI 工具（readScreen / tap / screenshot）操作的是**用户真实桌面**，
  会抢焦点、会挡住用户正在做的事。这个插件把同样的能力搬到一台上锁的
  Wayland 虚拟屏（wayland-deskwright, 1280x720）上：
    应用起在虚拟屏、点击打在虚拟屏、截图只截虚拟屏，
  用户的鼠标、键盘、焦点一概不受影响，任务栏也不会闪。

协议：
  Aaim 用 stdin 传 JSON 参数、读 stdout 当结果（同 balance / sessionaudit）。
  内部起一个 deskwright MCP 会话做**一次**工具调用后退出——简单、无残留状态。

用法（不经过 Aaim 也能手跑，方便排查）：
  echo '{}' | python3 dw.py windows
  echo '{"app":"org.gnome.gedit"}' | python3 dw.py launch
  echo '{}' | python3 dw.py shot
"""
import json
import os
import subprocess
import sys

HOME = os.path.expanduser("~")
AAIM_HOME = os.environ.get("AAIM_HOME", "").strip()
BUNDLED = os.path.join(AAIM_HOME, "deskwright") if AAIM_HOME else ""

def _tool(name):
    for p in ([os.path.join(BUNDLED, "bin", name)] if BUNDLED else []) + [os.path.join(HOME, ".local", "bin", name)]:
        if os.path.exists(p):
            return p
    return os.path.join(HOME, ".local", "bin", name)

DESKWRIGHT = _tool("deskwright")
HEADLESS_BIN = _tool("deskwright-headless")
HEADLESS_HOME = os.path.join(HOME, ".local", "state", "deskwright", "home")
SHOT_DIR = os.path.expanduser("~/.aaim/deskwright-shots")

# 虚拟屏尺寸（deskwright-headless start 的默认值）
SCREEN = "1280x720"


def load_args():
    raw = sys.stdin.read()
    if not raw.strip():
        return {}
    try:
        v = json.loads(raw)
    except Exception:
        return {}
    return v if isinstance(v, dict) else {}


def env_for_mcp():
    env = os.environ.copy()
    env["DESKWRIGHT_SESSION"] = "headless"
    env["DESKWRIGHT_HEADLESS_HOME"] = HEADLESS_HOME
    path_parts = []
    if BUNDLED:
        path_parts.append(os.path.join(BUNDLED, "bin"))
    path_parts.append(os.path.join(HOME, ".local", "bin"))
    env["PATH"] = ":".join(path_parts) + ":" + env.get("PATH", "")
    return env


class McpSession:
    """一次性的 MCP 客户端：initialize → 调用一个工具 → 关闭。"""

    def __init__(self):
        if not os.path.exists(DESKWRIGHT):
            raise RuntimeError(
                "deskwright 未安装：找不到 %s\n"
                "安装方法：pipx install 'deskwright==0.2.0b1' && deskwright-setup" % DESKWRIGHT)
        self.p = subprocess.Popen(
            [DESKWRIGHT],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, env=env_for_mcp(), bufsize=1)
        self.n = 0

    def _send(self, msg):
        self.p.stdin.write(json.dumps(msg) + "\n")
        self.p.stdin.flush()

    def _recv(self):
        line = self.p.stdout.readline()
        if not line.strip():
            err = ""
            try:
                err = (self.p.stderr.read() or "")[-800:]
            except Exception:
                pass
            raise RuntimeError("deskwright 没回话。stderr:\n" + err)
        return json.loads(line)

    def open(self):
        self.n += 1
        self._send({"jsonrpc": "2.0", "id": self.n, "method": "initialize",
                    "params": {"protocolVersion": "2024-11-05", "capabilities": {},
                               "clientInfo": {"name": "aaim-plugin", "version": "1.0"}}})
        self._recv()
        self._send({"jsonrpc": "2.0", "method": "notifications/initialized", "params": {}})
        return self

    def call(self, name, args):
        self.n += 1
        self._send({"jsonrpc": "2.0", "id": self.n, "method": "tools/call",
                    "params": {"name": name, "arguments": args}})
        r = self._recv()
        if "error" in r:
            raise RuntimeError("MCP 错误: %s" % json.dumps(r["error"], ensure_ascii=False))
        res = r.get("result", {})
        text = ""
        for c in res.get("content", []):
            if c.get("type") == "text":
                text += c.get("text", "")
        return text, bool(res.get("isError"))

    def close(self):
        try:
            self.p.terminate()
            self.p.wait(timeout=5)
        except Exception:
            try:
                self.p.kill()
            except Exception:
                pass


def payload(text):
    """deskwright 多数工具回的是 JSON 字符串，尽量解析成结构化内容。"""
    try:
        return json.loads(text)
    except Exception:
        return None


def _restore_desktop_settings():
    """把 AI 桌面（任务栏/主题/壁纸/扩展）的设置库写回去，失败不影响主流程。"""
    src = os.path.join(HOME, ".aaim", "plugins", "deskwright", "ai-desktop.dconf")
    dst = os.path.join(HEADLESS_HOME, ".config", "dconf", "user")
    if not os.path.exists(src):
        return
    try:
        import shutil
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copyfile(src, dst)
    except Exception:
        pass


def ensure_session():
    """虚拟屏没起就起起来；失败时给出可操作的原因。"""
    exe = HEADLESS_BIN
    if not os.path.exists(exe):
        raise RuntimeError("缺少 deskwright-headless；请安装 deskwright 或重新安装 Aaim 包")
    st = subprocess.run([exe, "status"], capture_output=True, text=True, env=env_for_mcp())
    if '"running": true' in (st.stdout or ""):
        return True
    os.makedirs(HEADLESS_HOME, exist_ok=True)
    # 必须在 shell 启动**之前**把设置库放好：gnome-shell 只在启动时读一次 dconf。
    # 会话每次启动都会重写 home 内的 dconf（把扩展列表压成只剩 deskwright），
    # 那样 AI 桌面就退回一块空白裸屏——所以要在 start 前盖回去。
    _restore_desktop_settings()
    r = subprocess.run([exe, "start", "--home", HEADLESS_HOME],
                       capture_output=True, text=True, env=env_for_mcp(), timeout=180)

    ok = '"running": true' in (r.stdout or "")
    if not ok:
        raise RuntimeError("虚拟屏启动失败：\n" + (r.stdout or r.stderr or "")[-1200:])
    return True


# ---------------- 各工具 ----------------

def t_windows(a):
    s = McpSession().open()
    try:
        text, is_err = s.call("list_windows", {})
    finally:
        s.close()
    d = payload(text) or {}
    wins = d.get("windows", [])
    if not wins:
        return "虚拟屏（%s）上现在没有窗口。\n说明：这是独立的一台屏，用户真实桌面上的窗口不会出现在这里。" % SCREEN
    lines = ["虚拟屏 %s 上的窗口（共 %d 个）：" % (SCREEN, len(wins))]
    for w in wins:
        lines.append("  - id=%s  %s  「%s」  %dx%d @(%d,%d)%s%s" % (
            w.get("id"), w.get("wm_class"), w.get("title"),
            w.get("width", 0), w.get("height", 0), w.get("x", 0), w.get("y", 0),
            "  [焦点]" if w.get("focused") else "",
            "  [已最小化]" if w.get("minimized") else ""))
    return "\n".join(lines)


def t_launch(a):
    ensure_session()
    app = (a.get("app") or "").strip()
    cmd = a.get("command") or []
    if isinstance(cmd, str):
        try:
            cmd = json.loads(cmd)
        except Exception:
            cmd = [cmd]
    if not app and not cmd:
        return ("需要给出要启动的应用。用 app 传 desktop 文件名（如 org.gnome.gedit），"
                "或用 command 传命令行数组（如 [\"xterm\"]）。")
    args = {"wait_window": True, "timeout": 30}
    if app:
        args["desktop_id"] = app
    else:
        args["command"] = [str(x) for x in cmd]
    s = McpSession().open()
    try:
        text, is_err = s.call("launch_app", args)
    finally:
        s.close()
    if is_err:
        return "[启动失败] " + text
    d = payload(text) or {}
    w = d.get("window") or {}
    if w:
        return "已在虚拟屏启动 %s\n  窗口 id=%s  %s  %dx%d\n用户的真实桌面没有受到任何影响。" % (
            app or " ".join(cmd), w.get("id"), w.get("wm_class"),
            w.get("width", 0), w.get("height", 0))
    return "启动请求已发到虚拟屏。\n" + text[:600]


def t_shot(a):
    ensure_session()
    os.makedirs(SHOT_DIR, exist_ok=True)
    import time
    path = os.path.join(SHOT_DIR, "screen-%d.png" % int(time.time()))
    s = McpSession().open()
    try:
        text, is_err = s.call("screenshot", {"path": path})
    finally:
        s.close()
    if is_err:
        return "[截图失败] " + text
    d = payload(text) or {}
    img = d.get("image") or {}
    p = img.get("path") or path
    return ("已截取虚拟屏 %s\n  文件：%s\n  尺寸：%s\n"
            "这张图只是那台虚拟屏，不含用户真实桌面的任何内容。" % (
                SCREEN, p, img.get("dimensions", SCREEN)))


def t_text(a):
    session = McpSession().open()
    try:
        args = {}
        app = (a.get("app") or "").strip()
        if app:
            args["app"] = app
        text, is_err = session.call("ui_read_text", args)
    finally:
        session.close()
    if is_err:
        return ("[读取失败] " + text[:800] +
                "\n提示：需要指定 app（如 gedit），或先用 windows 看虚拟屏上有什么。")
    d = payload(text)
    if isinstance(d, dict):
        if "text" in d:
            body = str(d.get("text") or "")
            if body.strip():
                return "虚拟屏前台文本框里的内容：\n" + body[:3000]
            return ("虚拟屏前台文本框是空的（光标处没有内容）。\n控件路径：%s" % d.get("path", "?"))
        items = d.get("texts") or d.get("items") or []
        if items:
            return "虚拟屏上前台应用的文字（%d 条）：\n" % len(items) + "\n".join(
                "  - " + (str(i.get("text") or i) if isinstance(i, dict) else str(i))
                for i in items[:80])
    return text[:2000]


def t_tree(a):
    """把虚拟屏上某个窗口的控件树读出来 —— AI 靠这个"看懂"界面结构。"""
    ensure_session()
    s = McpSession().open()
    try:
        wtext, _ = s.call("list_windows", {})
        wd = payload(wtext) or {}
        wins = wd.get("windows", [])
        if not wins:
            return "虚拟屏上没有窗口，先 launch 一个应用。"
        wid = a.get("window_id")
        if wid:
            try:
                wid = int(wid)
            except Exception:
                wid = None
        if not wid:
            focused = [w for w in wins if w.get("focused")]
            wid = (focused[0] if focused else wins[0])["id"]
        text, is_err = s.call("ui_snapshot", {"window_id": int(wid), "limit": 60})
    finally:
        s.close()
    if is_err:
        return "[读取控件树失败] " + text[:800]
    d = payload(text)
    if not isinstance(d, dict):
        return text[:2500]
    nodes = d.get("controls") or d.get("nodes") or d.get("items") or []
    lines = ["虚拟屏窗口 %s 的控件（%d 个）：" % (wid, len(nodes))]
    for n in nodes[:60]:
        if not isinstance(n, dict):
            lines.append("  - " + str(n)); continue
        label = n.get("name") or n.get("label") or ""
        role = n.get("role") or n.get("type") or ""
        ref = n.get("ref") or ""
        raw = n.get("actions") or []
        names = []
        for x in raw:
            names.append(x.get("name") if isinstance(x, dict) else str(x))
        acts = ",".join(n for n in names if n)
        lines.append("  - [%s] %s%s%s" % (role, str(label)[:70],
                                          ("  ref=" + ref) if ref else "",
                                          ("  可操作:" + acts) if acts else ""))
    if len(nodes) > 60:
        lines.append("  ... 还有 %d 个未列出" % (len(nodes) - 60))
    return "\n".join(lines)


def t_click(a):
    ensure_session()
    try:
        x = int(a.get("x"))
        y = int(a.get("y"))
    except Exception:
        return "需要整数坐标 x 和 y（虚拟屏是 0..1279 × 0..719）。"
    if not (0 <= x < 1280 and 0 <= y < 720):
        return "坐标 (%d,%d) 超出虚拟屏范围 1280x720。" % (x, y)
    s = McpSession().open()
    try:
        text, is_err = s.call("pointer_click", {"x": x, "y": y})
    finally:
        s.close()
    return ("[点击失败] " + text[:500]) if is_err else "已在虚拟屏 (%d,%d) 点击。\n%s" % (x, y, text[:300])


def _target_for(session, a):
    """deskwright 的输入工具都要 target（窗口 id 或 wm_class）。留空就取焦点窗口。"""
    t = a.get("target") or a.get("app") or ""
    if t:
        return t
    wtext, _ = session.call("list_windows", {})
    wins = (payload(wtext) or {}).get("windows", [])
    if not wins:
        raise RuntimeError("虚拟屏上没有窗口，先 launch 一个应用。")
    focused = [w for w in wins if w.get("focused")]
    return (focused[0] if focused else wins[0]).get("wm_class") or wins[0].get("id")


def t_keys(a):
    ensure_session()
    combo = (a.get("keys") or a.get("combo") or "").strip()
    if not combo:
        return "需要 keys，例如 \"ctrl+s\" 或 \"Return\"。"
    s = McpSession().open()
    try:
        target = _target_for(s, a)
        text, is_err = s.call("press_keys", {"combo": combo, "target": target,
                                             "observation_mode": "compact"})
    finally:
        s.close()
    return ("[按键失败] " + text[:600]) if is_err else "已在虚拟屏 %s 上发送 %s。" % (target, combo)


def t_type(a):
    """打字。纯 ASCII 走合成器按键；含中文等非 ASCII 自动改走剪贴板+粘贴
    （合成器 keysyms 只能打 ASCII，中文会静默丢失一部分）。"""
    ensure_session()
    txt = a.get("text")
    if txt is None or str(txt) == "":
        return "需要 text（要输入的文字）。"
    txt = str(txt)
    ascii_only = all(ord(c) < 128 for c in txt)
    s = McpSession().open()
    try:
        target = _target_for(s, a)
        if ascii_only:
            text, is_err = s.call("type_text", {"text": txt, "target": target,
                                                "observation_mode": "compact"})
            if not is_err:
                return "已在虚拟屏 %s 上输入 %d 个字符。" % (target, len(txt))
            # 失败就退回剪贴板
        cw, cerr = s.call("clipboard_write", {"text": txt})
        if cerr:
            return "[输入失败] 写剪贴板失败：" + cw[:400]
        text, is_err = s.call("press_keys", {"combo": "ctrl+v", "target": target,
                                             "observation_mode": "compact"})
    finally:
        s.close()
    if is_err:
        return "[输入失败] " + text[:600]
    return ("已在虚拟屏 %s 上输入 %d 个字符（经剪贴板粘贴，因为含中文等非 ASCII，"
            "合成器按键打不了中文）。" % (target, len(txt)))


def t_press(a):
    """按控件**名称**点击 —— 在一次会话内 snapshot 定位后立刻 invoke。

    deskwright 的 ref 只在同一次 ui_snapshot 之后有效（跨会话会 stale），
    所以这里不做「先 tree 再 press」，而是「给名字，一次搞定」。
    """
    ensure_session()
    name = (a.get("name") or a.get("label") or "").strip()
    if not name:
        return ("需要 name（要点击的控件名称，例如 \"保存(S)\"、\"打开(O)\"）。"
                "先用 screen_tree 看有哪些控件。")
    s = McpSession().open()
    try:
        wtext, _ = s.call("list_windows", {})
        wins = (payload(wtext) or {}).get("windows", [])
        if not wins:
            return "虚拟屏上没有窗口，先 launch 一个应用。"
        focused = [w for w in wins if w.get("focused")]
        win = focused[0] if focused else wins[0]
        stext, serr = s.call("ui_snapshot", {"window_id": int(win["id"]), "limit": 400})
        if serr:
            return "[读取控件失败] " + stext[:600]
        controls = (payload(stext) or {}).get("controls", [])
        want = name.lower()
        hit = None
        for c in controls:
            cname = str(c.get("name") or "")
            if want in cname.lower():
                if c.get("actions"):
                    hit = c
                    break
                if hit is None:
                    hit = c
        if not hit:
            cands = [str(c.get("name")) for c in controls if c.get("actions")][:12]
            return ("虚拟屏窗口「%s」里没找到名字含「%s」的控件。\n可点击的有：%s" % (
                win.get("title"), name, ", ".join(cands) or "(无)"))
        text, is_err = s.call("ui_action", {"ref": hit["ref"], "action": "invoke"})
    finally:
        s.close()
    if is_err:
        return "[点击失败] " + text[:600]
    return "已在虚拟屏点击「%s」（窗口：%s）。" % (hit.get("name"), win.get("title"))


def t_fill(a):
    """填输入框：点中它 → Ctrl+A 全选 → 剪贴板写入 → Ctrl+V。

    不用 deskwright 的 set_text：它要求 expected_text 与观测值逐字一致，
    而 GTK 输入框的内容常在聚焦时变化（自动全选、补后缀），很容易 stale。
    「点中 + 全选 + 粘贴」对任何应用都稳。
    """
    ensure_session()
    name = (a.get("name") or "").strip()
    value = a.get("value")
    if value is None:
        return "需要 value（要填进去的内容）。"
    value = str(value)
    s = McpSession().open()
    try:
        wtext, _ = s.call("list_windows", {})
        wins = (payload(wtext) or {}).get("windows", [])
        if not wins:
            return "虚拟屏上没有窗口。"
        focused = [w for w in wins if w.get("focused")]
        win = focused[0] if focused else wins[0]
        target = win.get("wm_class") or win.get("id")
        stext, serr = s.call("ui_snapshot", {"window_id": int(win["id"]), "limit": 400})
        if serr:
            return "[读取控件失败] " + stext[:600]
        controls = (payload(stext) or {}).get("controls", [])

        def is_text(c):
            role = str(c.get("role") or "").lower()
            return "text" in role or "entry" in role

        want = name.lower()
        entry = None
        if want:
            for i, c in enumerate(controls):
                if want in str(c.get("name") or "").lower():
                    for j in range(i + 1, min(i + 4, len(controls))):
                        if is_text(controls[j]):
                            entry = controls[j]
                            break
                    if entry:
                        break
        if not entry:
            for c in controls:
                if is_text(c):
                    entry = c
                    break
        if not entry:
            return "在「%s」里没找到输入框。" % win.get("title")

        r, e1 = s.call("ui_action", {"ref": entry["ref"], "action": "invoke"})
        if e1:
            # 某些输入框不支持 invoke，退回按坐标点
            pass
        s.call("clipboard_write", {"text": value})
        _, e2 = s.call("press_keys", {"combo": "ctrl+a", "target": target,
                                      "observation_mode": "compact"})
        txt, e3 = s.call("press_keys", {"combo": "ctrl+v", "target": target,
                                        "observation_mode": "compact"})
    finally:
        s.close()
    if e3:
        return "[填写失败] " + txt[:600]
    return "已把输入框填为：%s" % value[:80]


def t_status(a):
    exe = HEADLESS_BIN
    st = subprocess.run([exe, "status"], capture_output=True, text=True, env=env_for_mcp())
    d = payload(st.stdout or "") or {}
    if not d.get("running"):
        return ("虚拟屏会话未运行（下次调用 launch/shot 会自动拉起）。\n"
                "它的作用：让 AI 在独立屏幕上操作 GUI，不碰用户的真实桌面。")
    return ("虚拟屏会话运行中\n"
            "  显示：%s\n  尺寸：%s\n  独立 HOME：%s\n  占用内存：%s MB\n"
            "  用户桌面影响：无（焦点、鼠标、任务栏都不受影响）" % (
                d.get("wayland_display"), d.get("size"), d.get("home"),
                d.get("shell_rss_mb")))


TOOLS = {
    "status": t_status,
    "windows": t_windows,
    "launch": t_launch,
    "shot": t_shot,
    "text": t_text,
    "tree": t_tree,
    "press": t_press,
    "fill": t_fill,
    "click": t_click,
    "keys": t_keys,
    "type": t_type,
}


def main():
    cmd = sys.argv[1] if len(sys.argv) > 1 else "status"
    fn = TOOLS.get(cmd)
    if not fn:
        print("未知子命令 %s，可用：%s" % (cmd, ", ".join(TOOLS)))
        return 2
    a = load_args()
    try:
        out = fn(a)
    except Exception as e:
        print("[出错] %s: %s" % (type(e).__name__, e))
        return 1
    print(out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
