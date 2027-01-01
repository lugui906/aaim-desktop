#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Aaim Linux 托盘常驻进程。

由 `aaim --tray` 或窗口关闭时自动启动：
- 图标常驻系统托盘
- 打开 Aaim：唤出已有窗口，或启动 aaim-shell.py
- 退出 Aaim：请求后端 /api/shutdown，并结束托盘

依赖 AyatanaAppIndicator3；没有时退回 Gtk3 StatusIcon。
"""

import json
import os
import signal
import subprocess
import sys
import time
import urllib.request

import gi

gi.require_version("Gtk", "3.0")
from gi.repository import GLib, Gtk  # noqa: E402

ROOT = os.path.dirname(os.path.abspath(__file__))
PORT = int(os.environ.get("AAIM_PORT", "8731"))
URL = f"http://127.0.0.1:{PORT}/"
PIDFILE = os.path.join("/tmp", f"aaim-tray-{os.getuid()}.pid")
SHELL_PIDFILE = os.path.join("/tmp", f"aaim-shell-{os.getuid()}.pid")

_indicator = None
_status_icon = None
USER_ICON = os.path.join(os.path.expanduser("~"), ".aaim", "taskbar-icon.png")
_icon_path = None
_icon_mtime = 0


def tray_icon_path():
    """后端按设置写入 ~/.aaim/taskbar-icon.png；没有时回退安装目录图标。"""
    if os.path.isfile(USER_ICON):
        return USER_ICON
    p = os.path.join(ROOT, "installer", "aaim.png")
    return p if os.path.isfile(p) else "aaim"


def sync_tray_icon():
    global _icon_path, _icon_mtime
    path = tray_icon_path()
    mtime = os.path.getmtime(path) if os.path.isfile(path) else 0
    if path == _icon_path and mtime == _icon_mtime:
        return
    _icon_path, _icon_mtime = path, mtime
    try:
        if _indicator is not None:
            _indicator.set_icon(path)
        elif _status_icon is not None:
            _status_icon.set_from_file(path)
    except Exception:
        pass


def healthy():
    try:
        with urllib.request.urlopen(URL + "health", timeout=0.7) as r:
            return 200 <= r.status < 300
    except Exception:
        return False


def systemd_service_enabled():
    unit = os.path.expanduser("~/.config/systemd/user/aaim.service")
    if not os.path.isfile(unit):
        return False
    try:
        r = subprocess.run(["systemctl", "--user", "is-enabled", "aaim.service"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=2)
        return r.returncode == 0
    except Exception:
        return False


def start_backend():
    if healthy():
        return
    # 装了 systemd 常驻服务时交给 systemd 管理，避免托盘再拉一个实例抢端口。
    if systemd_service_enabled():
        try:
            subprocess.run(["systemctl", "--user", "start", "aaim.service"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5)
        except Exception:
            pass
        return
    launcher = os.path.join(ROOT, "aaim")
    if not os.path.isfile(launcher):
        return
    env = os.environ.copy()
    env["AAIM_NO_WINDOW"] = "1"
    try:
        subprocess.Popen([launcher, "--no-browser"], cwd=ROOT, env=env,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         start_new_session=True)
    except Exception:
        pass


def open_window():
    launcher = os.path.join(ROOT, "aaim")
    try:
        subprocess.Popen([launcher], cwd=ROOT, start_new_session=True,
                         stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    except Exception:
        pass


def quit_app():
    try:
        req = urllib.request.Request(URL + "api/shutdown", data=b"{}",
                                     headers={"Content-Type": "application/json"})
        urllib.request.urlopen(req, timeout=1.2).read()
    except Exception:
        pass
    try:
        with open(SHELL_PIDFILE) as f:
            pid = int(f.read().strip())
        os.kill(pid, signal.SIGTERM)
    except Exception:
        pass
    Gtk.main_quit()


def build_menu():
    menu = Gtk.Menu()
    item = Gtk.MenuItem(label="打开 Aaim")
    item.connect("activate", lambda *_: open_window())
    menu.append(item)
    menu.append(Gtk.SeparatorMenuItem())
    q = Gtk.MenuItem(label="退出 Aaim")
    q.connect("activate", lambda *_: quit_app())
    menu.append(q)
    menu.show_all()
    return menu


def main():
    # 单实例：已有托盘进程时直接退出
    try:
        with open(PIDFILE) as f:
            old = int(f.read().strip())
        os.kill(old, 0)
        return
    except Exception:
        pass
    try:
        with open(PIDFILE, "w") as f:
            f.write(str(os.getpid()))
    except Exception:
        pass

    start_backend()
    menu = build_menu()
    icon_path = tray_icon_path()

    global _indicator, _status_icon
    _icon_path = icon_path
    _icon_mtime = os.path.getmtime(icon_path) if os.path.isfile(icon_path) else 0
    try:
        gi.require_version("AyatanaAppIndicator3", "0.1")
        from gi.repository import AyatanaAppIndicator3 as AppIndicator3
        _indicator = AppIndicator3.Indicator.new(
            "aaim-tray", icon_path, AppIndicator3.IndicatorCategory.APPLICATION_STATUS)
        _indicator.set_status(AppIndicator3.IndicatorStatus.ACTIVE)
        _indicator.set_menu(menu)
    except Exception:
        # 没有 AppIndicator 时退回旧的 Gtk StatusIcon（GNOME 可能需要扩展）
        _status_icon = Gtk.StatusIcon.new_from_file(icon_path)
        _status_icon.set_tooltip_text("Aaim")
        _status_icon.connect("activate", lambda *_: open_window())
        _status_icon.connect("popup-menu", lambda icon, button, t: menu.popup(None, None, None, None, button, t))

    # 图标两版切换：后端改写 ~/.aaim/taskbar-icon.png 后 2 秒内即时换图标
    GLib.timeout_add_seconds(2, lambda: (sync_tray_icon() or True))
    # 后端挂了就拉起；窗口关闭后托盘继续存在
    GLib.timeout_add_seconds(5, lambda: (start_backend() or True))
    Gtk.main()
    try:
        os.remove(PIDFILE)
    except Exception:
        pass


if __name__ == "__main__":
    main()
