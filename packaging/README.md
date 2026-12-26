# Linux 打包（.deb）

> 文档导航见 [`../README.md`](../README.md)；变更记录见 [`../CHANGELOG.md`](../CHANGELOG.md)。

Aaim 的 Linux 安装包目标是：**一条命令装完，不要求用户预装 Java、Python 包或浏览器扩展**。
安装后从应用菜单启动，也可以直接运行 `aaim`。

## 构建

```bash
cd ~/aaim

# 默认版本由脚本里的 VERSION 决定
./packaging/package-deb.sh

# 指定版本
VERSION=1.4.35 ./packaging/package-deb.sh

# 产物
ls -lh dist/aaim_1.4.35_amd64.deb
```

构建脚本会自动执行 `installDist`，不用先手动构建；如果只想复用已有构建，确保
`build/install/aaim/lib/aaim.jar` 存在。

可覆盖的变量：

| 变量 | 默认值 | 说明 |
|---|---|---|
| `VERSION` | 脚本内 `VERSION` | 写入 deb 的版本号 |
| `WORK` | `/tmp/aaim-deb-build` | 临时打包目录 |
| `JAVA_HOME` | 构建机 JDK | 用来执行 `jlink` |

## 安装

推荐用 `apt`，它会自动补齐 `Depends`：

```bash
sudo apt install ./dist/aaim_1.4.35_amd64.deb
```

依赖已经齐全、或离线环境：

```bash
sudo dpkg -i ./dist/aaim_1.4.35_amd64.deb
sudo apt -f install        # 只在依赖缺失时需要
```

安装后：

```bash
aaim                       # 打开 Aaim
aaim --no-browser          # 只启动服务，不打开窗口
aaim --doctor              # 检查屏幕 / OCR / Python 依赖
aaim --selftest            # 运行内置自检
```

查看包信息和文件清单：

```bash
apt show aaim
dpkg -L aaim
dpkg -s aaim
```

## 升级

```bash
sudo apt install ./dist/aaim_<新版本>_amd64.deb
```

直接覆盖安装即可。`~/.aaim` 下的配置、历史、记忆、插件不会被删除。

## 卸载

```bash
sudo apt remove aaim
```

如果连系统级配置也一起清理：

```bash
sudo apt purge aaim
```

**用户数据默认保留**：

```text
~/.aaim/config.json       接口 / Key / 模型 / 成本与插件配置
~/.aaim/history/          历史对话（index.json + sessions/<id>.json）
~/.aaim/memory.md         长期记忆
~/.aaim/plugins/          本地插件
~/.aaim/schedule.json     日程
~/.aaim/favorites.json    收藏
~/.aaim/server.log        服务日志
~/.aaim/shell-server.log  桌面外壳日志
```

需要彻底删除时手动执行：

```bash
rm -rf ~/.aaim ~/.local/share/aaim
```

## 安装到哪里

```text
/opt/aaim/runtime/            jlink 精简 JRE，不依赖系统 Java
/opt/aaim/app/lib/*.jar       应用和依赖 jar
/opt/aaim/python-libs/        Office 的 Python 依赖（docx/openpyxl/pptx）
/opt/aaim/aaim-shell.py       GTK4 + WebKitGTK 原生窗口外壳
/opt/aaim/aaim                启动器
/opt/aaim/README.md           使用说明
/usr/bin/aaim                 → /opt/aaim/aaim
/usr/share/applications/aaim.desktop
/usr/share/icons/hicolor/*/apps/aaim.png
/usr/share/doc/aaim/          版权、README、变更记录
```

## 依赖策略

| 类别 | 处理方式 | 原因 |
|---|---|---|
| Java 运行时 | **随包**（jlink） | 目标机器不用装 JDK/JRE |
| Office Python 库 | **随包**（wheel 解包到 python-libs） | 目标机器不用 pip 联网 |
| tesseract / 中文 OCR | **Depends** | 共享库多，交给 apt 安装更稳 |
| python3-gi / GTK4 | **Depends** | 原生窗口外壳需要 |
| WebKitGTK | **Recommends** | 有就用原生窗口，没有自动退回浏览器 |
| grim / gnome-screenshot / wl-clipboard / xclip / xdotool / wmctrl | **Recommends** | 缺哪个少哪个能力，不影响主流程 |

`apt install ./xxx.deb` 会自动处理 `Depends`；`Recommends` 在默认配置下也会安装。

## 首次使用

1. 启动 `aaim`；
2. 打开 **设置 → 接口与密钥**；
3. 填接口地址、API Key、模型；
4. 回到对话输入框开始使用。

配置也可以直接编辑 `~/.aaim/config.json`：

```json
{
  "base_url": "https://api.deepseek.com",
  "api_key": "sk-…",
  "model": "deepseek-flash"
}
```

## 插件

插件目录：

```text
~/.aaim/plugins/<插件名>/
```

每个插件放一个 `plugin.json`。插件可以：

- 增加工具；
- 注入系统指令；
- 在每轮开始前执行 `before_turn` 钩子；
- 用 `ui.css` / `ui.js` / `ui.html` 修改界面。

插件以当前用户权限运行，只安装可信来源。详见应用内 **设置 → 插件**。

## 常见问题

| 现象 | 处理 |
|---|---|
| `aaim: command not found` | 重新登录，或执行 `hash -r`；确认 `/usr/bin/aaim` 存在 |
| 启动后没有窗口 | 没有 WebKitGTK 时会退回浏览器；看 `~/.aaim/shell-server.log` |
| 屏幕控制不可用 | 运行 `aaim --doctor`，按提示安装 `tesseract` / `xdotool` / `grim` 等 |
| Wayland 下无法点击 | 默认使用 deskwright 虚拟屏；旧版真实桌面可安装 tine，或退回 AT-SPI / OCR |
| 服务起不来 | 看 `~/.aaim/server.log`，常见原因是端口占用或配置未填 |
| 升级后界面没变化 | 关闭所有 Aaim 进程后重新打开；必要时 `sudo apt install --reinstall` |
| 想确认用了哪个 Java | 启动器始终使用 `/opt/aaim/runtime/bin/java` |

## 验证清单

发版前建议执行：

```bash
dpkg-deb -I dist/aaim_<version>_amd64.deb
dpkg-deb -c dist/aaim_<version>_amd64.deb | head
desktop-file-validate /usr/share/applications/aaim.desktop
sudo dpkg -i dist/aaim_<version>_amd64.deb
aaim --doctor
aaim --selftest
curl -fsS http://127.0.0.1:8731/health
```
