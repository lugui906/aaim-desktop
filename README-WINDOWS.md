# Aaim —— Windows 打包（MSI）

Aaim Windows 版是一个本地桌面 AI Agent：命令行、文件、网页、Office、屏幕控制、
本地插件、长期记忆和成本控制。MSI 按当前用户安装（免管理员），内置 Python 与
Java 运行时，目标机不需要另装 Python / Java。

版本号随打包参数写入（如 `-Version 1.4.35`），最新变更见 [`CHANGELOG.md`](CHANGELOG.md)。
结构对齐 `~/chinai3-win`：**payload → heat 采集 → candle → light → MSI**。

> 仓库里已有的旧 MSI 不会自动变成新版本；发版前请在 Windows 上重新运行
> `build-msi.cmd -Version <版本>`，例如 `build-msi.cmd -Version 1.4.35`。
> 已构建的 MSI 位于 `~/aaim-win/dist/`；Linux 的 `.deb` 位于 `~/aaim/dist/`。

## 前置

- Windows 10/11（x64 或 arm64）
- JDK 17+（构建 `installDist` 用；没有 JDK 也能自动下载 JRE 作为运行环境）
- 联网（下载嵌入式 Python、pip 依赖、JRE/WiX；内网可用 `-WixDir` 指定本地 WiX）
- 不需要目标机装 Python / Java

## 一键

```bat
build-msi.cmd
```

产物：`dist\aaim-<版本>-x64.msi`

可选参数：

```bat
build-msi.cmd -Version 1.4.35
build-msi.cmd -Arch arm64
build-msi.cmd -SkipPayload          rem 复用 build\payload-x64
build-msi.cmd -RebuildPayload       rem 清空 payload 重来
build-msi.cmd -WixDir D:\wix311
```

## MSI 安装后

```
%LOCALAPPDATA%\Programs\Aaim\
  app\            Aaim 主程序（installDist 的 bin + lib）
  runtime\        精简 JRE（jlink 或 Temurin 17）
  python\         嵌入式 Python 3.12 + python-docx / openpyxl / python-pptx
  aaim.ico
  aaim.bat        控制台调试入口
```

- 开始菜单 / 桌面快捷方式：`javaw.exe -cp "…\app\lib\*" aaim.MainKt`（无控制台窗口）
- 用户 PATH 追加：`python`、`python\Scripts`、`runtime\bin`、`app\bin`
- 环境变量：`AAIM_HOME=%LOCALAPPDATA%\Programs\Aaim`
- 配置：`%USERPROFILE%\.aaim\config.json`（也可在 GUI 里填接口地址 / Key）

## Windows 适配细节

- **窗口列表**：Win32 `EnumWindows`，输出 `标题 [进程名] 宽x高 at (x,y) (focused)`
- **切换窗口**：`WScript.Shell.AppActivate`（标题或进程名），失败会明确返回 `NOTFOUND`
- **截图**：`SystemInformation.VirtualScreen`（多显示器全屏）
- **鼠标 / 键盘**：`mouse_event` / `SendKeys`；中文一律用 `pasteText`（剪贴板 + Ctrl+V）
- **控件树**：UI Automation，带 `[eN]` 编号和 `BoundingRectangle`，可直接 `clickElement`
- **OCR**：随包 Python 的 **RapidOCR**（onnxruntime），不需要 tesseract；`look()` 会给识别框编号
- **全桌面控件树**：`readAllA11y()` 走 UIA 根节点，最多 1200 节点 / 8 秒
- **界面窗口**：优先用 Edge/Chrome 的 `--app=` 模式（无地址栏），没有就用默认浏览器
- `--doctor` 可看 UIA / Python / 屏幕信息

## Office 怎么工作

Windows 版**不内置 Office 生成代码**，而是随包一个 Python 环境；
系统提示词要求模型在需要 docx / xlsx / pptx 时直接执行 Python 命令行：

```bat
python -c "from docx import Document; ..."
```

`python-docx`、`openpyxl`、`python-pptx` 以及 `rapidocr` / `onnxruntime` 已经装进
`payload\python\Lib\site-packages`，OCR 模型在打包时会预热下载，目标机离线也能用。
Linux 版同理，用系统的 `python3`。

## 插件与扩展

Windows 版和 Linux 共用同一套插件格式：

```text
%USERPROFILE%\.aaim\plugins\<插件名>\plugin.json
```

插件可以增加工具、写入系统指令、执行 `before_turn` / `after_turn` 钩子，
也可以用 `ui.css`、`ui.js`、`ui.html` 修改界面。插件工具由 Aaim 主进程按当前
用户权限启动子进程执行，参数走 stdin，结果走 stdout。

## 内核崩溃与自动重连

Windows 外壳会每 4 秒检查一次后端：如果 Java 内核异常退出，会自动重新启动；
用户主动退出（退出码 0）不会重启。前端在检测到后端恢复后会自动刷新页面，
不再长期停在“连不上”。Linux 版由启动器/桌面外壳做同样的自动重启。

## 隐藏桌面/扫码的退出安全

旧版隐藏桌面在扫码/确认时会把用户切到隔离桌面。现在 `hiddenShow` 最多停留 3 分钟，
超时自动切回；Aaim 退出前也会先切回用户桌面。提示词要求 AI 在切前台前告诉用户：
VirtualBox 全屏按 **右 Ctrl+F** 退出，操作完成后立即 `hiddenHide`。

## 桌面控制：CUA Driver 与旧版工具

Windows 版默认使用 **Cua Driver** 做后台桌面控制：它通过 UIA + 窗口消息操作应用，
默认不抢焦点、不动用户真实鼠标。第一次使用前在桌面会话中安装：

```powershell
irm https://cua.ai/driver/install.ps1 | iex
cua-driver autostart kick
cua-driver status
```

设置 → 应用：

- **CUA Driver 开启/关闭**（默认开启）
- **旧版桌面工具 开启/关闭**（默认关闭）
- **检测 CUA Driver**：显示是否安装、守护进程是否运行

CUA 工具包括 `cuaStatus`、`cuaListTools`、`cuaCall`、`cuaSnapshot`。
Aaim **不接入 MCP**：这里只调用 `cua-driver status/list-tools/call` CLI，不注册 MCP server。
`cuaSnapshot` 会把窗口截图作为视觉输入带到下一轮；通用动作通过
`cuaCall` 调用 `list_apps`、`list_windows`、`click`、`type_text`、`press_key` 等。

如果暂时不安装 CUA Driver，可以打开「旧版桌面工具」，继续使用原来的
`hiddenStart` / `readScreen` / `tap` 等工具。

## API 额度与成本控制

设置 → **接口与密钥** 可以查询当前 Key 的余额/额度；设置 → **成本** 控制
缓存锚定、缓冲修剪、历史账本和摘要压缩，默认开启，可在设置中关闭；设置 → 模型
提供「质量优先 / 省钱优先」一键预设。模型请求可通过 `~/.aaim/request-log/`
留痕，`config.json` 中 `"req_log": false` 可关闭。

## 分步（调试用）

```powershell
powershell -ExecutionPolicy Bypass -File prepare-payload.ps1 -Rebuild
powershell -ExecutionPolicy Bypass -File build-msi.ps1 -SkipPayload
```

只准备 payload、不打包：`prepare-payload.ps1`。
只打包、不重建 payload：`build-msi.ps1 -SkipPayload`。

## 安装后自检

在目标机 PowerShell 里：

```powershell
powershell -ExecutionPolicy Bypass -File tools-windows-selftest.ps1
```

会检查：JRE / Python Office 库 / 主程序 `--selftest` / UIAutomation / 全屏截屏 / 剪贴板 / SendKeys。

## 常见问题

| 现象 | 处理 |
|---|---|
| 启动后界面「请求失败」/ 服务没起来 | 先看 `%USERPROFILE%\.aaim\shell-server.log`；如果是 `ClassNotFoundException: aaim.ServerKt...`，说明是增量编译残留，跑 `gradlew clean installDist` 再打包（现在的 `prepare-payload.ps1` 已默认 clean） |
| WiX 下载失败 | 手动下载 `wix311-binaries.zip` 解压，`-WixDir <目录>` |
| pip 装得慢 | 先 `set PIP_INDEX_URL=https://pypi.tuna.tsinghua.edu.cn/simple` |
| 没有 JDK | 仍可打包（自动下载 JRE），但 `gradlew installDist` 需要 JDK 17+ |
| 安装时 SmartScreen | MSI 未签名，选“仍要运行”；正式分发建议买代码签名证书 |
| 快捷方式无图标 | 确认 `installer\aaim.ico` 存在后重跑 |

## 卸载

设置 → 应用 → Aaim → 卸载；或：

```bat
msiexec /x dist\aaim-<版本>-x64.msi /qn
```

卸载不会删除 `%USERPROFILE%\.aaim`（配置、历史、记忆、日程都在里面）。
