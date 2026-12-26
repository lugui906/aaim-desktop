#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aaim 桌面套壳：GTK4 + WebKitGTK。

启动时自动拉起本地服务（如果没在跑），窗口关闭时把它收掉。
优先 WebKit 6.0（GTK4）；不装 WebKit 时由 aaim 启动脚本回退到浏览器。
"""
import os
import shutil
import signal
import subprocess
import sys
import threading
import time
import urllib.request

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gdk", "4.0")
gi.require_version("WebKit", "6.0")

from gi.repository import Gdk, Gio, GLib, Gtk, WebKit  # noqa: E402

ROOT = os.path.dirname(os.path.abspath(__file__))
PORT = int(os.environ.get("AAIM_PORT", "8731"))
URL = f"http://127.0.0.1:{PORT}/"
LOG = os.path.join(os.path.expanduser("~"), ".aaim", "shell-server.log")


def lib_dir():
    for rel in ("build/install/aaim/lib", "app/lib"):
        p = os.path.join(ROOT, rel)
        if os.path.isdir(p):
            return p
    return ""


def find_java_home():
    jh = os.environ.get("JAVA_HOME", "")
    if jh and os.path.isfile(os.path.join(jh, "bin", "java")):
        return jh
    j = shutil.which("java")
    if j:
        return os.path.dirname(os.path.dirname(os.path.realpath(j)))
    for c in (
        "/home/l/android/toolchain/jdk",
        "/usr/lib/jvm/default-java",
        "/usr/lib/jvm/java-17-openjdk-amd64",
        "/usr/lib/jvm/java-21-openjdk-amd64",
    ):
        if os.path.isfile(os.path.join(c, "bin", "java")):
            return c
    return ""


def healthy():
    try:
        with urllib.request.urlopen(URL + "health", timeout=0.6) as r:
            return 200 <= r.status < 300
    except Exception:
        return False


def js_message_text(result):
    """从 script-message-received 的参数里取出 JS 传来的字符串。

    WebKit 版本之间这个参数的类型**不一样**，这里必须都兼容：
      · WebKitGTK 4.x：`WebKit.JavascriptResult` → 要 `.get_js_value().to_string()`
      · WebKitGTK 6.0：直接是 `WebKit.Value`（JSCValue）→ 直接 `.to_string()`
    以前只写了 4.x 那条，在 6.0 上每次抛 AttributeError，被 except 吞成 ""，
    于是**所有脚本消息都变成空字符串**，minimize/restore/newwindow 全部静默失效
    （表现就是「点新窗口没反应」「截图时窗口没有被最小化」）。
    """
    # 6.0：Value 自身就有 to_string
    try:
        v = result.to_string()
        if isinstance(v, str):
            return v
    except Exception:
        pass
    # 4.x：JavascriptResult → JSCValue
    try:
        return result.get_js_value().to_string()
    except Exception:
        pass
    return ""


def system_prefers_dark():
    """系统是否要求暗色。

    GNOME 42+ 用 color-scheme（prefer-dark / default / prefer-light）；
    老环境回退看 GTK 主题名里有没有 dark。

    这里必须用 Gio.Settings 直接读，不能起 `gsettings` 子进程：
    主题切换的信号跑在 GTK 主循环里，同步 subprocess 会把界面卡住，
    GNOME 几秒后就弹「Aaim 无响应」。
    """
    try:
        s = Gio.Settings.new("org.gnome.desktop.interface")
        out = s.get_string("color-scheme")
        if out == "prefer-dark":
            return True
        if out == "prefer-light":
            return False
        # "default" 表示没有强制偏好：继续看 GTK 主题名，
        # 这样手动切到 Yaru-dark 之类的主题也能跟着变暗。
    except Exception:
        pass
    try:
        name = (Gtk.Settings.get_default().get_property("gtk-theme-name") or "").lower()
        return "dark" in name
    except Exception:
        return False


_titlebar_provider = [None]
_titlebar_pending = [0]
_titlebar_applying = [False]
_theme_settings = [None]
_titlebar_state = [None]


def apply_titlebar(prefer_dark=None):
    """让窗口标题栏跟随系统浅/暗。

    这个函数会被 GTK 的 notify 信号调用，而它自己又会设置
    gtk-application-prefer-dark-theme —— GTK 即使值没变也会再发一次 notify。
    没有重入保护时就是无限递归，主循环 100% 占满，GNOME 弹「无响应」。
    """
    if _titlebar_applying[0]:
        return
    _titlebar_applying[0] = True
    try:
        _apply_titlebar_locked(prefer_dark)
    finally:
        _titlebar_applying[0] = False


def _apply_titlebar_locked(prefer_dark=None):
    """让窗口标题栏跟随系统浅/暗，而不是永远浅色。

    以前这里无条件把 gtk-application-prefer-dark-theme 设成 False 并硬写
    #eef1f7，于是系统切到暗色后标题栏还是白的；更麻烦的是 WebKit 的
    prefers-color-scheme 也跟着变 light —— 网页里所有暗色样式全部失效。
    """
    if prefer_dark is None:
        prefer_dark = system_prefers_dark()
    prefer_dark = bool(prefer_dark)
    # 同一状态下不重复重建 CSS Provider。主题名变更（Yaru 蓝/紫等）
    # 不需要重做标题栏；避免一次切换触发多轮全窗口样式重算。
    if _titlebar_state[0] == prefer_dark:
        return
    _titlebar_state[0] = prefer_dark
    try:
        settings = Gtk.Settings.get_default()
        if settings:
            # 交还给系统：WebKit 的 prefers-color-scheme 也依赖这个值。
            # 只在真的变化时写，减少一次 WebKit 样式重算。
            if bool(settings.get_property("gtk-application-prefer-dark-theme")) != prefer_dark:
                settings.set_property("gtk-application-prefer-dark-theme", prefer_dark)
    except Exception:
        pass

    if prefer_dark:
        bg, fg, fg_back, brd = "#23262c", "#e8eaed", "#9aa0a6", "rgba(255,255,255,0.08)"
    else:
        bg, fg, fg_back, brd = "#eef1f7", "#1c1c1e", "#6e6e73", "rgba(0,0,0,0.08)"

    # 选择器必须写得比 Yaru 更"重"，否则会被主题覆盖。
    #
    # Yaru 的规则是：
    #   .titlebar:not(headerbar), headerbar { background: #ebebeb linear-gradient(...); }
    # 特异性 = class(10) + :not 里的元素(1) = 11。
    # 而 GtkApplicationWindow 没有 set_titlebar()，GTK4 画的默认装饰带的是
    # `.titlebar` class（不是 headerbar），正好命中 Yaru 那条。
    # 只写 `.titlebar`（10）或 `headerbar`（1）都**比不上 11**，于是：
    #   · 我的纯色被 Yaru 覆盖
    #   · 那条 background 简写带 linear-gradient，标题栏就渲染成渐变
    # 这就是「GNOME 顶栏是渐变」的根因。
    # 加一层 `window`（元素 1）后是 12 / 22，稳超 Yaru 的 11 / 21。
    css = f"""
    window .titlebar:not(headerbar),
    window headerbar,
    window .titlebar,
    headerbar,
    .titlebar {{
        background: none;
        background-color: {bg};
        background-image: none;
        box-shadow: none;
        border: none;
        border-bottom: 1px solid {brd};
        border-radius: 0;
        color: {fg};
    }}
    window .titlebar:backdrop:not(headerbar),
    window headerbar:backdrop,
    window .titlebar:backdrop,
    headerbar:backdrop,
    .titlebar:backdrop {{
        background: none;
        background-color: {bg};
        background-image: none;
        box-shadow: none;
        color: {fg_back};
    }}
    window headerbar .title, window .titlebar .title {{ color: {fg}; }}
    """.encode("utf-8")
    try:
        provider = Gtk.CssProvider()
        provider.load_from_data(css)
        display = Gdk.Display.get_default()
        if display:
            # 把上一次的撤掉，否则叠加后颜色不会跟着变
            old = _titlebar_provider[0]
            if old is not None:
                try:
                    Gtk.StyleContext.remove_provider_for_display(display, old)
                except Exception:
                    pass
            Gtk.StyleContext.add_provider_for_display(
                display, provider, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION
            )
            _titlebar_provider[0] = provider
    except Exception:
        pass


def _schedule_titlebar(*_):
    """把一次主题变化合并到 180ms 后执行。

    一次主题切换会连续发出多个 notify（theme-name、color-scheme、
    prefer-dark-theme），每个都重建 CSS Provider 会卡住主循环。
    """
    if _titlebar_pending[0]:
        return
    _titlebar_pending[0] = GLib.timeout_add(180, _run_scheduled_titlebar)


def _run_scheduled_titlebar():
    _titlebar_pending[0] = 0
    apply_titlebar()
    return False


def watch_theme():
    """系统切换浅/暗时，标题栏跟着变（GNOME 设置面板切换是实时的）。"""
    try:
        settings = Gtk.Settings.get_default()
        if settings:
            settings.connect("notify::gtk-theme-name", _schedule_titlebar)
    except Exception:
        pass
    # GNOME 42+ 的浅/暗开关是 GSettings 的 color-scheme；用 Gio 监听，
    # 不要起子进程轮询。也不要监听 prefer-dark-theme —— 那是我们自己在写，
    # 监听它只会制造递归。
    try:
        # 必须把 Gio.Settings 存到全局，否则函数返回后对象被回收，信号连接也消失。
        _theme_settings[0] = Gio.Settings.new("org.gnome.desktop.interface")
        _theme_settings[0].connect("changed::color-scheme", _schedule_titlebar)
    except Exception:
        pass


def install_icon():
    """安装图标和 .desktop，Wayland 任务栏/概览才会显示 Aaim 自己的图标。"""
    home = os.path.expanduser("~")
    try:
        src = os.path.join(ROOT, "installer", "aaim.png")
        if os.path.isfile(src):
            for size in ("256x256", "128x128", "64x64", "48x48"):
                dst_dir = os.path.join(home, ".local/share/icons/hicolor", size, "apps")
                os.makedirs(dst_dir, exist_ok=True)
                shutil.copyfile(src, os.path.join(dst_dir, "aaim.png"))
        Gtk.Window.set_default_icon_name("aaim")
    except Exception:
        pass

    # .desktop：GNOME 用 app_id 匹配 desktop 文件名，缺它就会显示通用图标
    try:
        apps = os.path.join(home, ".local/share/applications")
        os.makedirs(apps, exist_ok=True)
        launcher = os.path.join(ROOT, "aaim")
        exec_cmd = launcher if os.access(launcher, os.X_OK) else f"python3 {os.path.join(ROOT, 'aaim-shell.py')}"
        entry = f"""[Desktop Entry]
Type=Application
Name=Aaim
Comment=跨平台自主 agent
Exec={exec_cmd}
Icon=aaim
Terminal=false
Categories=Utility;Development;
StartupWMClass=com.tsai.aaim
StartupNotify=true
"""
        # 原子写：应用在写 .desktop 时被关闭会留下 0 字节文件，启动器里就“消失”了
        dst = os.path.join(apps, "com.tsai.aaim.desktop")
        tmp = dst + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(entry)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, dst)
        for cmd in (
            ["gtk-update-icon-cache", "-f", "-t", os.path.join(home, ".local/share/icons/hicolor")],
            ["update-desktop-database", os.path.join(home, ".local/share/applications")],
        ):
            subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
    except Exception:
        pass


class AaimApp(Gtk.Application):
    def __init__(self):
        # 单实例：以前用了 NON_UNIQUE，导致每次点开始菜单里的快捷方式都会
        # 另起一个进程 + 另一个窗口，任务栏同一个图标下就出现两个指示点
        # （用户看到的就是「点一下冒出 2 个 Aaim」）。改成默认唯一实例后，
        # 第二次点击只会把已有窗口激活到最前；应用内「更多 → 新窗口」仍然
        # 能开多窗口（走 _new_window，同一进程内）。
        super().__init__(application_id="com.tsai.aaim")
        self.proc = None
        self._server_lock = threading.Lock()
        self._quitting = False
        self._supervisor = None
        self.window = None
        self.web = None
        self.windows = []          # 所有打开的窗口（含"新窗口"开出来的）
        self._pidfile = os.path.join("/tmp", f"aaim-shell-{os.getuid()}.pid")
        try:
            with open(self._pidfile, "w") as f:
                f.write(str(os.getpid()))
        except Exception:
            pass

    # ------------------------------------------------------------- 服务
    def start_server(self):
        # 启动器和 GUI 激活可能同时调用；没有锁会起两个 JVM 抢 8731。
        with self._server_lock:
            return self._start_server_locked()

    def _start_server_locked(self):
        if healthy():
            return True
        libs = lib_dir()
        jh = find_java_home()
        if not libs or not jh:
            print("[Aaim] 缺少 Java 或 app/lib，无法启动服务", file=sys.stderr)
            return False
        os.makedirs(os.path.dirname(LOG), exist_ok=True)
        log = open(LOG, "ab", buffering=0)
        env = os.environ.copy()
        env["JAVA_HOME"] = jh
        cmd = [os.path.join(jh, "bin", "java"), "-cp", os.path.join(libs, "*"),
               "aaim.MainKt", "--no-browser"]
        self.proc = subprocess.Popen(cmd, cwd=ROOT, env=env, stdout=log, stderr=log)
        for _ in range(160):  # 最多等 40s
            if healthy():
                return True
            if self.proc.poll() is not None:
                return False
            time.sleep(0.25)
        return False

    def _ensure_supervisor(self):
        if self._supervisor and self._supervisor.is_alive():
            return
        self._supervisor = threading.Thread(target=self._supervise, daemon=True)
        self._supervisor.start()

    def _supervise(self):
        """内核意外退出时自动拉起；/api/shutdown 的正常退出（rc=0）不重启。"""
        import time
        while not self._quitting:
            p = self.proc
            if p is None:
                if not healthy():
                    self.start_server()
                time.sleep(2)
                continue
            rc = p.wait()
            if self._quitting:
                return
            if rc == 0:
                return
            # 端口被另一个实例接管时不要再起
            time.sleep(2)
            if self._quitting:
                return
            if not healthy():
                self.start_server()
            time.sleep(1)

    def stop_server(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=4)
            except Exception:
                self.proc.kill()

    # ------------------------------------------------------------- 界面
    def do_startup(self):
        Gtk.Application.do_startup(self)
        apply_titlebar()
        watch_theme()
        install_icon()

    # ------------------------------------------------------------- 窗口
    def _build_webview(self, win):
        """为一个窗口造 WebView。

        每个窗口用独立的 UserContentManager：脚本消息（截图时的
        minimize/restore）必须落到自己的窗口上，不能共享。
        """
        settings = WebKit.Settings()
        settings.set_javascript_can_open_windows_automatically(False)
        settings.set_enable_developer_extras(True)
        settings.set_enable_back_forward_navigation_gestures(False)
        for name, value in (
            ("set_enable_media_stream", True),
            ("set_media_playback_requires_user_gesture", False),
        ):
            try:
                getattr(settings, name)(value)
            except Exception:
                pass

        manager = WebKit.UserContentManager()
        manager.register_script_message_handler("aaimWin")

        def on_script_message(_mgr, result):
            msg = js_message_text(result)
            if not msg:
                return
            if msg == "minimize":
                win.minimize()
            elif msg == "restore":
                win.present()
            elif msg == "newwindow":
                # 新窗口走这里，不经过 WebKit 的 popup 机制
                opener = getattr(win, "_open_new_window", None)
                if opener:
                    opener()

        manager.connect("script-message-received::aaimWin", on_script_message)

        web = WebKit.WebView(settings=settings, user_content_manager=manager)
        web.set_background_color(Gdk.RGBA(0.933, 0.945, 0.969, 1))

        # 麦克风/摄像头：WebKitGTK 默认拒绝 getUserMedia。
        # 这里只放行 UserMedia 请求，其它权限仍保持拒绝。
        def on_permission_request(_web, request):
            try:
                if isinstance(request, WebKit.UserMediaPermissionRequest):
                    request.allow()
                else:
                    request.deny()
            except Exception:
                try:
                    request.deny()
                except Exception:
                    pass
            return True

        web.connect("permission-request", on_permission_request)

        key = Gtk.EventControllerKey()

        def on_key(_c, keyval, _code, state):
            if keyval == Gdk.KEY_F12:
                try:
                    web.get_inspector().show()
                except Exception:
                    pass
                return True
            if keyval in (Gdk.KEY_r, Gdk.KEY_R) and (state & Gdk.ModifierType.CONTROL_MASK):
                web.reload()
                return True
            return False

        key.connect("key-pressed", on_key)
        win.add_controller(key)

        # 【不要连接 WebKit 的 "create" 信号】
        # WebKitGTK 6.0 里，一旦应用连接了 create，页面执行 window.open()
        # 就会让 WebKit 走到 std::optional<WindowFeatures> 未初始化的分支：
        #   Assertion 'this->_M_is_engaged()' failed  ->  SIGABRT
        # 表现为点「新窗口」整个 Aaim 闪退（进程被 abort，不是窗口关掉）。
        # 新窗口改由前端 postMessage("newwindow") 触发，见下面的 _open_new_window。
        win._open_new_window = lambda: self._new_window()
        return web

    def _new_window(self, uri=None):
        """开一个新窗口（前端「更多 → 新窗口」走这里）。

        以前 create 返回 None，WebKit 就直接拒绝建窗口，点了完全没反应。
        """
        win = Gtk.ApplicationWindow(application=self, title="Aaim")
        win.set_default_size(1280, 840)
        win.set_size_request(480, 400)
        web = self._build_webview(win)
        win.set_child(web)
        win.connect("close-request", self.on_close)
        web.load_uri(uri or URL)
        win.present()
        self.windows.append(win)
        return web

    # 说明：这里曾实现 WebKit 的 "create" 信号处理器，现已移除。
    # 连接 create 会让 window.open() 触发上述断言并让整个应用崩溃；
    # 新窗口统一走 postMessage("newwindow") -> _new_window()。

    def do_activate(self):
        # 已经有窗口（包括最小化在任务栏里）：只还原并提到最前，不再新建。
        # 唯一实例模式下，第二次点击桌面快捷方式会走到这里。
        if self.window:
            self.window.unminimize()
            self.window.present()
            return

        if not self.start_server():
            dlg = Gtk.AlertDialog(message="Aaim 服务启动失败")
            dlg.set_detail(f"看日志：{LOG}")
            dlg.show(None)
            return

        win = Gtk.ApplicationWindow(application=self, title="Aaim")
        win.set_default_size(1280, 840)
        win.set_size_request(480, 400)

        web = self._build_webview(win)
        web.load_uri(URL)

        win.set_child(web)
        win.connect("close-request", self.on_close)
        win.present()

        self.window = win
        self.web = web
        self.windows.append(win)

    def _ensure_tray(self):
        """窗口关闭时拉起托盘常驻进程；已有则不重复启动。"""
        pidfile = os.path.join("/tmp", f"aaim-tray-{os.getuid()}.pid")
        try:
            with open(pidfile) as f:
                old = int(f.read().strip())
            os.kill(old, 0)
            return
        except Exception:
            pass
        tray = os.path.join(ROOT, "aaim-tray.py")
        if not os.path.isfile(tray):
            return
        try:
            subprocess.Popen([sys.executable, tray], cwd=ROOT,
                             stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                             start_new_session=True)
        except Exception:
            pass

    def on_close(self, win=None, *_):
        # 点窗口 × 只收进托盘，不结束后端。真正退出走托盘菜单或「更多 → 退出」。
        self._ensure_tray()
        try:
            win.hide()
        except Exception:
            pass
        return True

    def do_shutdown(self):
        # Gtk 自己退出（Ctrl+C / 注销）时同样保留后端，避免误杀正在跑的任务。
        self._quitting = True
        try:
            os.remove(self._pidfile)
        except Exception:
            pass
        Gtk.Application.do_shutdown(self)


def main():
    app = AaimApp()
    app._ensure_supervisor()

    def on_signal(*_):
        app._quitting = True
        app.stop_server()
        Gtk.Application.quit(app)

    for s in (signal.SIGINT, signal.SIGTERM):
        GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, s, lambda *a: (on_signal(), False)[1])

    app.run(sys.argv[:1])


if __name__ == "__main__":
    main()
