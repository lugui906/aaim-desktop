# Aaim · [中文](README.md) | [English](README.en.md)

**Aaim 是一个本地运行的桌面 AI Agent。** 它把大模型的工具调用能力接到你的电脑上：执行命令、读写文件、抓取网页、生成 Office 文档、观察并操作屏幕，也可以通过插件、MCP、技能和自动化任务扩展能力。

所有配置、历史与记忆默认保存在本机 `~/.aaim`，请求只发往你在设置中配置的模型接口。

- **桌面端**：Kotlin + Ktor 后端，本地 Web GUI（Linux 可套 WebKitGTK 原生窗口）
- **支持平台**：Linux（`.deb`，自带精简 JRE 与 Office Python 依赖）、Windows（MSI，自带 Python + JRE）
- **最新版本**：见 [`CHANGELOG.md`](CHANGELOG.md)

## 目录

- [核心特性](#核心特性)
- [快速开始](#快速开始)
- [配置模型](#配置模型)
- [桌面控制](#桌面控制)
- [自动化与消息通道](#自动化与消息通道)
- [插件、技能与 MCP](#插件技能与-mcp)
- [成本与上下文管理](#成本与上下文管理)
- [数据与隐私](#数据与隐私)
- [项目结构](#项目结构)
- [开发与构建](#开发与构建)
- [已知边界](#已知边界)
- [许可证](#许可证)

## 核心特性

| 能力 | 说明 |
|---|---|
| **通用 Agent 内核** | 工具循环、流式输出、深度思考、无固定步数上限、可随时停止 |
| **文件与命令** | 读 / 写 / 改 / 补丁 / 搜索 / 列目录，Shell 支持超时、后台执行与完整输出文件 |
| **图片搜索** | DeepSeek Search API 以文搜图 / 以图搜图（可附带描述与区域裁剪），结果与文本搜索同价 |
| **网页** | 抓取正文、Bing 搜索、无头 Edge 浏览器控制 |
| **Office** | 通过 `python-docx` / `openpyxl` / `python-pptx` 生成和处理 docx / xlsx / pptx |
| **桌面控制** | 窗口枚举、控件树、点击、输入、粘贴、按键、截图、OCR、剪贴板 |
| **长期记忆** | `remember` / `recall` 写入 `~/.aaim/memory.md` |
| **历史会话** | 持久化、搜索、归档、崩溃恢复，支持多会话切换 |
| **自动化** | 定时 / cron / 间隔 / 事件任务，后台执行并投递结果 |
| **心跳巡检** | 带 scratch 上下文、活跃时段、自调节奏和静默规则的后台巡检 |
| **消息通道** | Telegram Bot、微信 / 企业微信 Webhook、系统通知 |
| **扩展能力** | 本地插件、MCP 服务器、技能管理、并行子 Agent |
| **语音** | TTS 与语音输入（faster-whisper / whisper CLI / OpenAI 兼容接口） |
| **成本控制** | 人民币估算、缓存命中统计、上下文压缩与请求留痕 |

## 快速开始

### Linux（推荐）

从源码构建 `.deb` 并安装：

```bash
./packaging/package-deb.sh
sudo apt install ./dist/aaim_<版本>_amd64.deb
aaim
```

安装包自带 jlink 精简 JRE 与 Office Python 依赖，不需要预装 Java。`apt` 会自动补齐 OCR、GTK4 等依赖；打包与卸载说明见 [`packaging/README.md`](packaging/README.md)。

也可以直接运行源码：

```bash
./aaim
```

### npm

要求 Node.js 16+：

```bash
npm install -g aaim
aaim
```

Linux 会把随包的 `.deb` 解包到 `~/.local/share/aaim`，不需要 sudo；Windows 使用 `aaim install --msi <url>` 引导安装。详见 [`npm/README.md`](npm/README.md)。

### Windows

使用 MSI 安装包（内置 Python 与 JRE），或从源码构建：

```bat
build-msi.cmd -Version 1.4.65
```

产物位于 `dist\aaim-<版本>-x64.msi`。构建步骤、CUA Driver 与卸载说明见 [`README-WINDOWS.md`](README-WINDOWS.md)。

### 源码运行要求

- JDK 17+
- 网络（首次构建下载 Gradle 依赖）

```bash
./gradlew installDist
./aaim --no-browser
```

### 常用命令

```bash
aaim                  # 启动本地服务并打开窗口/浏览器（http://127.0.0.1:8731）
aaim --no-browser     # 只启动本地服务
aaim --doctor         # 检查屏幕 / OCR / Python 依赖
aaim --selftest       # 运行内置自检
aaim --prompt         # 打印当前生效的系统提示词
aaim --tray           # 启动托盘常驻进程
aaim --install-service    # 安装为 systemd 用户服务
aaim --uninstall-service  # 卸载系统服务
aaim --service-status     # 查看服务状态
```

### Linux 可选依赖

按需安装，缺少某项只会影响对应能力：

```bash
sudo apt install xdotool wmctrl imagemagick grim wl-clipboard xclip \
     tesseract-ocr tesseract-ocr-chi-sim espeak-ng
```

## 配置模型

首次运行会生成 `~/.aaim/config.json`，也可以直接在图形界面的 **设置 → 接口与密钥** 中填写接口地址、API Key 并切换模型。

```json
{
  "base_url": "https://api.deepseek.com",
  "api_key": "sk-…",
  "model": "deepseek-chat"
}
```

常见配置项：

| 字段 | 说明 | 默认值 |
|---|---|---|
| `base_url` | OpenAI 兼容接口地址 | — |
| `api_key` | 接口密钥 | — |
| `model` | 模型名称 | — |
| `think_level` | 思考档位：`off` / `low` / `medium` / `high` | `off` |
| `max_tokens` | 最大输出 token | `393216` |
| `stream` | 是否使用流式请求 | `true` |
| `context_window` | 手动指定上下文窗口（0 表示自动判断） | `0` |
| `web_mode` | 联网方式：`api` / `device` | `api` |
| `req_log` | 是否记录每次模型请求 | `true` |
| `compact_old_reads` | 历史回放时压缩旧 read 结果 | `true` |
| `thin_old_tools` | 按轮次渐进精简旧 read/write 内容 | `true` |

接口地址通常填写 OpenAI 兼容的 `/v1` 基础地址；部分厂商可直接填写根地址。支持 DeepSeek、通义千问、Kimi / Moonshot、智谱 GLM、MiniMax、百度、混元、讯飞、零一、百川等国内厂商，以及 OpenAI / Claude / Gemini 等接口。

设置 → 模型 提供两个一键预设：

- **质量优先**：更强模型、高思考档位、最大输出 32K、关闭激进成本压缩
- **省钱优先**：关闭思考、8K 输出、提前压缩并强制修剪

## 桌面控制

Aaim 把屏幕观察与输入做成原生工具，不依赖外部脚本拼接。

| 工具 | 作用 | Linux | Windows |
|---|---|---|---|
| `listWindows` / `activeWindow` | 窗口枚举与焦点 | wmctrl / AT-SPI | PowerShell |
| `readScreen` | 控件树（带可点击编号） | 默认 deskwright；旧版 tine / AT-SPI / OCR | UIAutomation，失败退 OCR |
| `clickElement` | 按控件编号点击 | deskwright / tine / OCR | UIAutomation / OCR |
| `screenshot` / `screenshotOcr` | 截图与 OCR | grim / gnome-screenshot / tesseract | CopyFromScreen / RapidOCR |
| `tap` / `doubleClick` / `rightClick` | 鼠标操作 | xdotool / 输入注入 | mouse_event / CUA |
| `moveMouse` / `mousePos` / `screenSize` | 鼠标与屏幕信息 | xdotool | Cursor / Screen |
| `typeText` / `pasteText` / `key` / `scroll` | 输入与按键 | xdotool / wl-copy / xclip | SendKeys / CUA / Set-Clipboard |
| `clipboardGet` / `clipboardSet` | 剪贴板 | wl-copy / xclip | Get-Clipboard / Set-Clipboard |

所有外部命令都有超时；点击停止会强制结束当前工具进程。

### Linux：虚拟屏

Linux 默认使用虚拟屏插件（`~/.aaim/plugins/deskwright`）：应用运行在不可见的 1280×720 Wayland 屏幕上，`screen_*` 工具负责启动、控件树、点击、填表、打字与截图，不抢占真实鼠标和焦点。

- 适用于 **Debian / Ubuntu + GNOME + Python 3.11+**
- `.deb` 自带 deskwright 工具（`/opt/aaim/deskwright`：CLI、headless、GNOME 扩展、Aaim 插件），首次启动复制到 `~/.aaim/plugins`，不覆盖用户已有同名插件
- 首次调用 `screen_launch` 会启动虚拟屏，通常需要 10–30 秒
- 非 GNOME、Python 版本过低或扩展不兼容时自动回退旧版真实桌面工具
- 可在 **设置 → 应用** 切换回旧版真实桌面

### Linux：旧版真实桌面

Wayland 下 xdotool / wmctrl 基本失效，Aaim 优先使用 [`tine`](https://github.com/smythp/tine)（可选安装）：

```bash
pipx install "tine-cli[ocr]"
tine windows          # 能列出窗口即表示扩展已就绪
```

- 窗口 / 焦点：Aaim 使用 `gi`（Atspi）快速枚举
- 控件树：`tine tree --app <活动应用>`，节点编号 `ref_N`
- 应用不暴露 AT-SPI 子树时：截图 + tesseract OCR，生成 `eN` + 坐标
- 输入：`tine click` / `tine key` / `tine type`
- 没有 tine 时依次回退 AT-SPI、截图 OCR，输入使用 xdotool / ydotool

自检：

```bash
./aaim --doctor
# platform=linux session=wayland
# tine=/usr/local/bin/tine
# tine-windows=ok
# tools=ydotool=yes grim=yes gnome-screenshot=yes ...
```

### Windows

桌面控制默认使用 **CUA Driver**（后台操作、不抢焦点），可在 **设置 → 应用** 检测或开关；旧版隐藏桌面、UIA、前台兜底工具默认关闭，可按需开启。

## 自动化与消息通道

### 自动化任务

通过对话或设置中心创建持久化自动化任务，到点后由后端直接运行一个 Agent 回合，不依赖浏览器窗口：

- 触发方式：定时、cron、间隔、进程检测、检测命令、开机启动
- 结果可投递到 Telegram、Webhook、微信 / 企业微信、系统通知
- 运行历史保存在 `~/.aaim/automation/runs.jsonl`，支持失败重试
- 相关工具：`automationAdd` / `automationList` / `automationRuns` / `automationRemove`

### 心跳巡检

心跳任务用于定期检查状态并只在需要时通知你：

- 使用私有 scratch 上下文（`automationSelf` 读写，带 revision 保护）
- 支持活跃时段、空闲时执行、scratch 为空时跳过
- 支持 `NO_REPLY` / `HEARTBEAT_OK` 静默约定
- 可用 `next_check` 自调节奏，受 pacing 上下限约束
- 记录 `no_change` / `progress` / `done` / `blocked` / `needs_attention` 结果

### 消息通道

- **Telegram Bot**：长轮询接入，支持 `/start /help /new /status /jobs`
- **微信**：支持 Gewechat 协议服务或通用微信桥接 Webhook
- **企业微信群机器人**：Webhook 投递
- **系统通知**：Linux `notify-send` / DBus、Windows Toast、macOS 通知中心
- 会话持久化并纳入对话列表，可用 `conversationList` / `conversationSummary` / `conversationSend` / `conversationCreate` 管理

## 插件、技能与 MCP

### 本地插件

插件目录：

```text
~/.aaim/plugins/<插件名>/
```

插件可以增加工具、注入系统指令、在每轮开始前执行 `before_turn` 钩子、在回答后执行 `after_turn` 副作用，也可以用 `ui.css` / `ui.js` / `ui.html` 修改界面。插件以当前用户权限运行，只安装可信来源。

一个最小 `plugin.json`：

```json
{
  "name": "天气插件",
  "version": "1.0.0",
  "tools": [
    {
      "name": "weather",
      "description": "查询指定城市的天气",
      "command": ["python3", "main.py"],
      "parameters": {
        "city": { "type": "string", "required": true }
      }
    }
  ]
}
```

参数以 JSON 从 stdin 传入，stdout 作为工具输出；非 0 退出码或超时会返回错误。界面深度定制见 [`docs/PLUGIN-UI.md`](docs/PLUGIN-UI.md)。

### 技能与 MCP

- 内置 `skill*` 工具，可安装、列出、移除技能
- 支持通过 stdio JSON-RPC 连接 `~/.aaim/mcp.json` 中启用的 MCP 服务器，发现的工具以 `mcp_<server>_<tool>` 注册给模型
- 可用 `mcpList` / `mcpRefresh` 查看连接状态与重新连接
- 应用内 **设置 → 插件** 可以安装、启用、停用、删除和重新加载插件

### 并行子 Agent

通过 `spawnAgents` 一次并行派发多个子任务；子 Agent 的 token 与费用计入当前会话统计。

## 成本与上下文管理

- 每轮回答统计行显示「本次对话 ≈¥…」，成本面板与 `costStats()` 给出人民币估算
- 支持 DeepSeek 等厂商空闲 / 高峰单价、缓存命中与未命中分别计价；人民币价格小数位数可调
- 成本控制默认开启，可在设置中关闭：缓存锚定、缓冲修剪、历史账本、摘要压缩、旧工具输出裁剪
- 上下文控制：按窗口自动计算阈值、结构化摘要、按轮次精简旧 read/write 内容、工具输出超限落盘到 `~/.aaim/tool-output/`
- 默认只下发核心工具集，其余工具由模型通过 `listTools` / `enableTool` 按需开启
- 请求留痕：每次模型请求写入 `~/.aaim/request-log/requests-yyyyMMdd.jsonl`，可在 `config.json` 中设置 `"req_log": false` 关闭

## 数据与隐私

所有配置、历史、记忆和插件默认保存在本机：

```text
~/.aaim/config.json       配置与 API Key
~/.aaim/history/          历史对话（index.json + sessions/<id>.json）
~/.aaim/history/archive/  超出上限后归档的历史会话
~/.aaim/drafts/           正在生成的回合草稿（崩溃恢复）
~/.aaim/memory.md         长期记忆
~/.aaim/plugins/          本地插件
~/.aaim/schedule.json     自动化任务
~/.aaim/plans.json        执行计划
~/.aaim/channels.json     消息通道配置
~/.aaim/mcp.json          MCP 服务器配置
~/.aaim/transcripts/      回合转录
~/.aaim/request-log/      模型请求留痕
~/.aaim/tool-output/      超长工具输出完整文件
~/.aaim/server.log        服务日志
```

Aaim 不把对话上传到自己的服务器，请求只发往你在设置中配置的模型接口。

## 项目结构

```text
src/main/kotlin/aaim/
  Main.kt            入口（服务 / 浏览器 / 调度器 / 局域网）
  Agent.kt           Agent 内核：工具循环、流式协议、思考与重试
  Tools.kt           内置工具
  Server.kt          Ktor：GUI 与全部 HTTP API
  Config.kt          ~/.aaim/config.json
  Store.kt           历史 / 收藏 / 日程持久化
  Conversations.kt   会话管理
  HistoryThinner.kt  历史 read/write 渐进精简
  ContextCompress.kt 上下文压缩、摘要与工具输出裁剪
  RequestLog.kt      请求留痕
  CostLab.kt / Pricing.kt  成本控制与计费估算
  Quota.kt           API 余额 / 额度查询
  SubAgents.kt       并行子 Agent
  BetterChat.kt      内置深度问答工具
  Automation.kt      持久化自动化任务
  Heartbeat.kt       心跳巡检
  Channels.kt        Telegram / 微信 / Webhook 通道
  SystemNotify.kt    跨平台系统通知
  Transcripts.kt     回合转录与搜索
  Mcp.kt             MCP 客户端
  Plugins.kt         本地插件
  MemoryStore.kt     长期记忆
  Platform.kt        Linux / Windows 桌面控制
  A11y.kt            AT-SPI / UIAutomation / OCR
  Tine.kt            Wayland 旧版回退（tine）
  Browser.kt         无头 Edge 浏览器控制
  Asr.kt / Tts.kt    语音输入 / 输出
  Scheduler.kt       日程触发（time / cron / event）
  Lan.kt             局域网发现、投递与收件箱
  UpdateChecker.kt   版本检查
src/main/resources/
  web/               Web GUI
  linux/             Linux 辅助脚本
  win/               Windows 辅助脚本
  prompts/           系统提示词
  skills/            内置技能
docs/                场景介绍与插件界面文档
packaging/           Linux .deb 打包脚本与说明
npm/                 npm 安装器与说明
plugins/             示例插件
skills-market/       技能市场资源
vendor/              随项目分发的第三方组件与依赖
```

## 开发与构建

### 本地构建

```bash
./gradlew installDist
./aaim --no-browser
```

### Linux 打包

```bash
VERSION=1.4.65 ./packaging/package-deb.sh
```

产物：`dist/aaim_<版本>_amd64.deb`。详见 [`packaging/README.md`](packaging/README.md)。

### Windows 打包

```bat
build-msi.cmd -Version 1.4.65
```

流程：`prepare-payload.ps1` → `heat` → `candle` → `light`，产物位于 `dist\aaim-<版本>-x64.msi`。详见 [`README-WINDOWS.md`](README-WINDOWS.md)。

### npm 发布包

npm 包是桌面版的安装器 / 启动器：Linux 解包随包 `.deb`，Windows 引导 MSI。详见 [`npm/README.md`](npm/README.md)。

### 更多文档

| 文档 | 内容 |
|---|---|
| [`CHANGELOG.md`](CHANGELOG.md) | 按版本记录的功能与修复 |
| [`README-WINDOWS.md`](README-WINDOWS.md) | Windows 版说明、MSI 打包、CUA Driver、卸载 |
| [`packaging/README.md`](packaging/README.md) | Linux `.deb` 打包、安装、升级、卸载 |
| [`npm/README.md`](npm/README.md) | npm 安装器 |
| [`docs/SCENARIOS.md`](docs/SCENARIOS.md) | 面向办公、开发、运维、内容等场景的介绍 |
| [`docs/PLUGIN-UI.md`](docs/PLUGIN-UI.md) | 插件界面深度定制 |

## 已知边界

1. Windows 功能已实现，部分屏幕控制 / 隐藏桌面能力仍需按目标机实机验证；Linux 已验证截屏、OCR、剪贴板、日程与局域网收发闭环。
2. Wayland 下 AT-SPI 需要系统开启无障碍（`toolkit-accessibility`），否则回退 OCR；默认 deskwright 虚拟屏需要 Debian / Ubuntu + GNOME + Python 3.11+。
3. 语音输入依赖识别后端：本机安装 `faster-whisper` 或 `whisper`，或所用 API 支持 `/audio/transcriptions`；Windows 本地录音还需要 `ffmpeg`。
4. 请求留痕会额外占用磁盘空间，长期使用可定期清理 `~/.aaim/request-log/`，或设置 `"req_log": false`。
5. 成本数据是按 token 与公开牌价做的估算，不包含厂商活动价、阶梯价与精确缓存账单，实际扣费以厂商账单为准。

## 许可证

[GPL-3.0-or-later](LICENSE)。随包第三方组件见 `installer/License.txt`。

---

Copyright (C) 2027 **TS Soft · BSSN AI编程社** · 以 [GPL-3.0](LICENSE) 发布 · 详见 [NOTICE](NOTICE)。
