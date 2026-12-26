#!/usr/bin/env bash
# Aaim — Linux .deb 打包脚本
#   自带 jlink 运行时（不需要系统 Java）、自带 Office 的 Python 依赖、
#   安装到 /opt/aaim、注册应用菜单与图标。对标 Windows 的 MSI。
#
#   ./packaging/package-deb.sh            # 打 dist/aaim_<ver>_amd64.deb
#   VERSION=1.0.1 ./packaging/package-deb.sh
set -euo pipefail

VERSION="${VERSION:-1.4.33}"
ARCH="amd64"
PRETTY="Aaim"
PKG="aaim"

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JDK="${JAVA_HOME:-/home/l/android/toolchain/jdk}"
[ -x "$JDK/bin/jlink" ] || { echo "找不到 jlink：$JDK"; exit 1; }

WORK="${WORK:-/tmp/aaim-deb-build}"
STAGE="$WORK/stage"
APPDIR="$STAGE/opt/$PKG"
OUT="$HERE/dist"
DEB="$OUT/${PKG}_${VERSION}_${ARCH}.deb"

# 每次打包必须递增版本号；同版本重复打包需要显式 FORCE_SAME_VERSION=1。
if [ -f "$DEB" ] && [ "${FORCE_SAME_VERSION:-0}" != "1" ]; then
  echo "ERROR: $DEB 已存在。请递增 VERSION 后再打包；确需覆盖请设置 FORCE_SAME_VERSION=1。" >&2
  exit 1
fi

say() { printf '\n\033[1;36m==> %s\033[0m\n' "$1"; }
ok()  { printf '    \033[32m[OK]\033[0m %s\n' "$1"; }

# ---------------------------------------------------------------- 1. 构建
say "1/7 构建 jar"
cd "$HERE"
if [ ! -f build/install/aaim/lib/aaim.jar ]; then
  JAVA_HOME="$JDK" GRADLE_USER_HOME=/home/l/android/toolchain/gradle-home \
    /home/l/android/toolchain/gradle/bin/gradle installDist --offline -q
fi
ok "jar: $(ls -lh build/install/aaim/lib/aaim.jar | awk '{print $5}')"

# ---------------------------------------------------------------- 2. 运行时
rm -rf "$WORK"; mkdir -p "$STAGE/DEBIAN" "$APPDIR" "$OUT"

say "2/7 生成自带 JRE（jlink，剥离调试信息）"
MODS="java.base,java.desktop,java.instrument,java.management,java.net.http,java.sql,jdk.unsupported,jdk.crypto.ec"
"$JDK/bin/jlink" --add-modules "$MODS" --strip-debug --no-header-files --no-man-pages \
  --compress=2 --output "$APPDIR/runtime"
ok "runtime: $(du -sh "$APPDIR/runtime" | awk '{print $1}')"

# ---------------------------------------------------------------- 3. 应用文件
say "3/7 拷贝应用与依赖"
mkdir -p "$APPDIR/app/lib" "$APPDIR/installer" "$APPDIR/python-libs"
cp build/install/aaim/lib/*.jar "$APPDIR/app/lib/"
cp aaim-shell.py "$APPDIR/"
cp aaim-tray.py "$APPDIR/"
cp installer/aaim.png "$APPDIR/installer/"
cp README.md "$APPDIR/" 2>/dev/null || true
cp CHANGELOG.md "$APPDIR/" 2>/dev/null || true
cp docs/SCENARIOS.md "$APPDIR/" 2>/dev/null || true
mkdir -p "$APPDIR/docs"
cp docs/SCENARIOS.md "$APPDIR/docs/" 2>/dev/null || true
cp docs/PLUGIN-UI.md "$APPDIR/docs/" 2>/dev/null || true
# 自带 Linux 虚拟屏工具：deskwright 运行时 + Aaim 插件；首次启动复制到 ~/.aaim/plugins。
if [ -d vendor/deskwright ]; then
  mkdir -p "$APPDIR/deskwright"
  cp -a vendor/deskwright/. "$APPDIR/deskwright/"
  chmod -R a+rX "$APPDIR/deskwright"
  chmod 0755 "$APPDIR"/deskwright/bin/* 2>/dev/null || true
  ok "deskwright: $(du -sh "$APPDIR/deskwright" | awk '{print $1}')"
fi
ok "lib: $(ls "$APPDIR/app/lib" | wc -l) 个 jar，$(du -sh "$APPDIR/app/lib" | awk '{print $1}')"

# Office 文档（docx/xlsx/pptx）的 Python 依赖：解包 wheel 到 python-libs，
# 启动脚本把 PYTHONPATH 指过去，目标机器不必装任何 pip 包。
WHEELS="$WORK/wheels"
if [ ! -d "$WHEELS" ] || [ -z "$(ls -A "$WHEELS" 2>/dev/null)" ]; then
  mkdir -p "$WHEELS"
  pip3 download -q --only-binary=:all: --dest "$WHEELS" \
    python-docx openpyxl python-pptx || echo "    [!] wheel 下载失败，跳过随包 Python 依赖"
fi
if [ -n "$(ls -A "$WHEELS" 2>/dev/null)" ]; then
  python3 - "$WHEELS" "$APPDIR/python-libs" <<'PY'
import sys, zipfile, pathlib
src, dst = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
for whl in src.glob("*.whl"):
    with zipfile.ZipFile(whl) as z:
        z.extractall(dst)
print("    解包 %d 个 wheel" % len(list(src.glob("*.whl"))))
PY
  find "$APPDIR/python-libs" -name "__pycache__" -type d -prune -exec rm -rf {} + 2>/dev/null || true
  find "$APPDIR/python-libs" -name "*.dist-info" -type d -prune -exec rm -rf {} + 2>/dev/null || true
  ok "python-libs: $(du -sh "$APPDIR/python-libs" | awk '{print $1}')"
fi

# ---------------------------------------------------------------- 4. 启动器
say "4/7 写启动器"
cat > "$APPDIR/aaim" <<'LAUNCH_EOF'
#!/usr/bin/env bash
# Aaim 启动器（deb 安装版）
#   - Java 用随包 runtime，不依赖系统的 java
#   - Office 的 Python 依赖在 python-libs 里，通过 PYTHONPATH 注入
#   - 有 WebKitGTK 就用自带外壳，否则退回浏览器
HERE="$(cd "$(dirname "$(readlink -f "$0")")" && pwd)"
export JAVA_HOME="$HERE/runtime"
export PATH="$JAVA_HOME/bin:$PATH"
export AAIM_HOME="$HERE"
if [ -d "$HERE/python-libs" ]; then
    export PYTHONPATH="$HERE/python-libs${PYTHONPATH:+:$PYTHONPATH}"
fi
export LANG="${LANG:-zh_CN.UTF-8}"

run_server() {
    local failures=0
    while true; do
        "$JAVA_HOME/bin/java" -Djdk.httpclient.keepalive.timeout=30 -cp "$HERE/app/lib/*" aaim.MainKt "$@"
        local rc=$?
        [ "$rc" -eq 0 ] && exit 0
        failures=$((failures + 1))
        [ "$failures" -ge 5 ] && exit "$rc"
        sleep $((failures * 2))
    done
}

aaim_version() {
    if [ -f "$HERE/VERSION" ]; then
        tr -d '\r\n' < "$HERE/VERSION"
    elif command -v dpkg-query >/dev/null 2>&1; then
        dpkg-query -W -f='${Version}' aaim 2>/dev/null || true
    fi
}

aaim_help() {
    local ver
    ver="$(aaim_version)"
    [ -n "$ver" ] || ver="unknown"
    cat <<EOF
Aaim $ver — 桌面 AI 助手

用法：
  aaim [选项]

选项：
  无              启动本地服务并打开窗口（已有实例则激活）
  --no-browser    只启动本地服务，不打开窗口
  --tray          启动托盘常驻进程
  --install-service   安装并启用 systemd 用户服务（常驻后台，关窗口也继续跑）
  --uninstall-service 停用并删除 systemd 用户服务
  --service-status    查看常驻服务状态
  --doctor        检查平台、屏幕、OCR 与 Python 依赖
  --selftest      打印平台、工具数量和提示词 token 开销
  --prompt        打印当前生效的系统提示词
  -h, --help      显示本帮助并退出
  -v, --version   显示版本并退出

环境变量：
  AAIM_PORT        本地服务端口（默认 8731）
  AAIM_NO_WINDOW=1 等同 --no-browser

文档：$HERE/README.md
EOF
}

case "${1:-}" in
    -h|--help) aaim_help; exit 0 ;;
    -v|--version)
        ver="$(aaim_version)"
        echo "${ver:-unknown}"
        exit 0
        ;;
    --tray) exec python3 "$HERE/aaim-tray.py" ;;
    --no-browser|--doctor|--prompt|--selftest|--install-service|--service-handoff|--uninstall-service|--service-status) run_server "$@" ;;
esac
[ "${AAIM_NO_WINDOW:-}" = "1" ] && run_server --no-browser

if command -v python3 >/dev/null 2>&1 && \
   python3 -c "import gi; gi.require_version('WebKit','6.0')" >/dev/null 2>&1; then
    exec python3 "$HERE/aaim-shell.py" "$@"
fi
run_server --no-browser
LAUNCH_EOF
chmod 0755 "$APPDIR/aaim"
printf '%s\n' "$VERSION" > "$APPDIR/VERSION"

mkdir -p "$STAGE/usr/bin"
ln -sf "/opt/$PKG/aaim" "$STAGE/usr/bin/$PKG"
ok "usr/bin/$PKG -> /opt/$PKG/aaim"

# ---------------------------------------------------------------- 5. 菜单与图标
say "5/7 应用菜单 + 图标"
mkdir -p "$STAGE/usr/share/applications" "$STAGE/usr/share/icons/hicolor"
cat > "$STAGE/usr/share/applications/$PKG.desktop" <<'DESK_EOF'
[Desktop Entry]
Type=Application
Name=Aaim
GenericName=AI Agent
Comment=本地桌面 AI Agent：命令行、文件、网页、Office、屏幕控制与本地插件
Comment[en]=Local desktop AI agent with shell, files, web, Office, screen control and plugins
Comment[zh_CN]=本地桌面 AI Agent：命令行、文件、网页、Office、屏幕控制与本地插件
Exec=aaim
Icon=aaim
Terminal=false
Categories=Utility;
Keywords=AI;agent;assistant;automation;shell;Aaim;
StartupNotify=true
StartupWMClass=com.tsai.aaim
DESK_EOF
chmod 0644 "$STAGE/usr/share/applications/$PKG.desktop"

python3 - "$HERE/installer/aaim.png" "$STAGE/usr/share/icons/hicolor" <<'PY'
import sys, pathlib
try:
    from PIL import Image
except Exception:
    sys.exit(0)
src, root = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
img = Image.open(src).convert("RGBA")
for size in (16, 24, 32, 48, 64, 128, 256, 512):
    d = root / f"{size}x{size}" / "apps"
    d.mkdir(parents=True, exist_ok=True)
    img.resize((size, size), Image.LANCZOS).save(d / "aaim.png")
print("    生成 8 种尺寸图标")
PY
ok "desktop + 图标"

# ---------------------------------------------------------------- 6. 包元数据
say "6/7 DEBIAN 元数据"
INSTALLED_KB=$(du -sk "$STAGE" | awk '{print $1}')
cat > "$STAGE/DEBIAN/control" <<CTRL_EOF
Package: $PKG
Version: $VERSION
Section: utils
Priority: optional
Architecture: $ARCH
Maintainer: Aaim <aaim@localhost>
Installed-Size: $INSTALLED_KB
Depends: python3 (>= 3.11), python3-gi, python3-pil, python3-dbus, gir1.2-gtk-4.0, gir1.2-atspi-2.0, gnome-shell, mutter, dconf-cli, libglib2.0-bin, at-spi2-core, tesseract-ocr, tesseract-ocr-chi-sim
Recommends: gir1.2-webkit-6.0, python3-gi-cairo, grim, gnome-screenshot, imagemagick, wl-clipboard, xclip, xdotool, wmctrl
Description: 本地桌面 AI Agent（工具、插件、屏幕控制，自带 Java 运行时）
 Aaim 是一个本地运行的桌面 AI Agent。它把大模型的工具调用能力接到真实电脑上，
 可以用命令行、文件、网页、Office 和屏幕控制完成任务，也可以通过本地插件扩展
 工具、Agent 行为和界面。
 .
 主要能力：
  * 命令行执行、文件读写、网页抓取/搜索、Office 文档生成；
  * Linux 自带 deskwright 虚拟屏：在不可见 1280x720 屏上操作 GUI，不抢真实焦点；
  * Windows 屏幕观察、控件树、点击、输入和 OCR；
  * 本地插件：新增工具、系统指令、before_turn/after_turn 钩子、CSS/JS/HTML 界面扩展；
  * 长期记忆、历史会话、收藏、日程、局域网协同；
  * API 余额查询和可选的缓存/压缩成本控制。
 .
 本包自带 jlink 精简 Java 运行时，安装后无需另装 JDK/JRE；
 随包提供 python-docx / openpyxl / python-pptx，目标机不需要 pip 联网安装。
 .
 OCR 与桌面外壳通过 Depends 由 apt 自动装齐（tesseract、python3-gi、GTK4）；
 想使用原生窗口而非浏览器，再安装 gir1.2-webkit-6.0 即可。
CTRL_EOF

cat > "$STAGE/DEBIAN/preinst" <<'PREINST_EOF'
#!/bin/sh
# 升级前先停掉正在运行的 Aaim：
# 直接覆盖 /opt/aaim 里的 jar/runtime 会让旧 JVM 在运行中加载不到类，
# 典型表现就是 ClassNotFoundException，然后界面“连不上”。
set -e
case "$1" in
  upgrade|install)
    if command -v pkill >/dev/null 2>&1; then
      pkill -TERM -f '^/opt/aaim/runtime/bin/java .*aaim\.MainKt' 2>/dev/null || true
      pkill -TERM -f '^python3 /opt/aaim/aaim-shell\.py' 2>/dev/null || true
      # 只杀真正的启动器/外壳，不要用宽泛的 /opt/aaim/aaim 子串：
      # dpkg 自己的命令行也可能包含这个字符串，会把安装终端一起 SIGTERM。
      pkill -TERM -f '^bash /opt/aaim/aaim( |$)' 2>/dev/null || true
      pkill -TERM -f '^/bin/bash /opt/aaim/aaim( |$)' 2>/dev/null || true
      pkill -TERM -f '^/opt/aaim/aaim( |$)' 2>/dev/null || true
      sleep 2
      pkill -KILL -f '^/opt/aaim/runtime/bin/java .*aaim\.MainKt' 2>/dev/null || true
    fi
    ;;
esac
exit 0
PREINST_EOF

cat > "$STAGE/DEBIAN/postinst" <<'POST_EOF'
#!/bin/sh
set -e
if command -v gtk-update-icon-cache >/dev/null 2>&1; then
    gtk-update-icon-cache -f -t /usr/share/icons/hicolor >/dev/null 2>&1 || true
fi
if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
fi
exit 0
POST_EOF

cat > "$STAGE/DEBIAN/postrm" <<'POSTRM_EOF'
#!/bin/sh
set -e
if command -v gtk-update-icon-cache >/dev/null 2>&1; then
    gtk-update-icon-cache -f -t /usr/share/icons/hicolor >/dev/null 2>&1 || true
fi
if command -v update-desktop-database >/dev/null 2>&1; then
    update-desktop-database /usr/share/applications >/dev/null 2>&1 || true
fi
exit 0
POSTRM_EOF

chmod 0755 "$STAGE/DEBIAN/preinst" "$STAGE/DEBIAN/postinst" "$STAGE/DEBIAN/postrm"

mkdir -p "$STAGE/usr/share/doc/$PKG"
cp "$HERE/installer/License.txt" "$STAGE/usr/share/doc/$PKG/copyright" 2>/dev/null || true
cp "$HERE/README.md" "$STAGE/usr/share/doc/$PKG/README.md" 2>/dev/null || true
cp "$HERE/CHANGELOG.md" "$STAGE/usr/share/doc/$PKG/CHANGELOG.md" 2>/dev/null || true
cp "$HERE/docs/SCENARIOS.md" "$STAGE/usr/share/doc/$PKG/SCENARIOS.md" 2>/dev/null || true
cp "$HERE/docs/PLUGIN-UI.md" "$STAGE/usr/share/doc/$PKG/PLUGIN-UI.md" 2>/dev/null || true
cp "$HERE/packaging/README.md" "$STAGE/usr/share/doc/$PKG/README-LINUX-PACKAGING.md" 2>/dev/null || true
gzip -9n -c "$HERE/CHANGELOG.md" > "$STAGE/usr/share/doc/$PKG/changelog.gz" 2>/dev/null || true

# ---------------------------------------------------------------- 7. 打包
say "7/7 打包"
find "$STAGE" -type d -exec chmod 0755 {} +
rm -f "$DEB"
fakeroot dpkg-deb --root-owner-group -Zxz --build "$STAGE" "$DEB" >/dev/null
ok "$DEB  ($(du -h "$DEB" | awk '{print $1}'))"
dpkg-deb -f "$DEB" Package Version Architecture Installed-Size
