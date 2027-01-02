# Aaim 更新日志

## 1.4.99

- **修复心跳配置无法保存**：后台心跳巡检会自动更新 scratch 留言与 `scratch_revision`，前端保存间隔/提示等字段时带回的旧 revision 被误判为版本冲突。现在 scratch 内容未变化时不校验旧 revision、也不白白递增 revision；仅当用户确实修改了留言且版本冲突时才拒绝，并在界面自动同步最新 revision 后提示再保存。


## 1.4.98

- **明确提示 4sAPI 中转站不返回深度思考**：实测 4sAPI 全部模型即使请求 `reasoning.summary=auto/concise/detailed`，`reasoning_tokens` 仍为 0 且不输出思考摘要；首次确认无思考时给出一次性说明（对话与工具不受影响），设置 → 模型显示提示并建议切换到支持思考的官方接口。


## 1.4.97

- **中转站自动重试计数按成功清零**：只要有一次正常模型响应，立即清零网络重试与额度不足重试计数；长任务中偶发失败后仍享有完整 5 次额度重试额度，不会累计耗尽。
- 合并任务标记自测断言，核心自测 40 项通过。


## 1.4.96

- **`parallelSh` 兼容直接传 shell 脚本**：模型把多行命令脚本文本塞进 `commands`（而非 JSON 数组）时不再报「commands 解析失败」，改为原样交给 bash 单次执行，保留续行 `\`、管道和重定向语义；JSON 数组 / 单对象 / 单字符串仍按原并行方式执行。


## 1.4.95

- **非 DeepSeek 额度不足持续重试 5 次**：中转站返回额度不足 / 预扣费失败时，不再只重试 1 次，而是最多续发 5 次（带 1–3 秒退避与次数提示），应对中转站误报或自动切换通道；5 次仍拒绝才显示最终错误。仅对 DeepSeek 官方接口启用余额停止线。


## 1.4.94

- **4sAPI 域名兼容**：匹配所有 `4sapi` 域名（如 `4sapi.org`、`4sapi.ai`），统一启用 `/v1/responses` 直连、非 DeepSeek 额度误报继续发送与余额查询说明。


## 1.4.93

- **原生适配 4sAPI 中转站（4sapi.org）**：
  - 新增厂商预设「4sAPI 中转站」（`https://4sapi.org/v1`，默认模型 `gpt-6.2-sol` / `deepseek-flash`），`/v1/models` 模型列表自动可用。
  - GPT-6 / GPT-5 / o 系列推理模型带工具时**直接走 `/v1/responses`**，不再先撞一次 `/v1/chat/completions` 的 `reasoning_effort + tools` 400；思考强度使用 4sAPI 支持的 `low/medium/high/xhigh/max`。
  - 余额查询对 4sAPI 返回清晰说明（中转站无统一余额接口，以站内后台为准），不启用余额停止线，额度误报时仍继续发送。
  - 已用真实 4sAPI Key 实测：零报错、零重试提示直接返回回答。


## 1.4.92

- **防止中转站以「额度不足」作祟**：余额停止线只对 DeepSeek 官方接口（`api.deepseek.com`）生效；非 DeepSeek / 中转站接口不再因缓存余额或误报预先拦截，且收到 `insufficient / quota / balance / 余额不足` 错误时仍自动继续发送一次，只有真实持续拒绝才给出明确提示。
- 设置 → 接口与密钥 → 余额停止线新增说明；Android 1.1.03 同步实现。


## 1.4.91

- **修复中转站 `gpt-6.2-sol` 等模型「Function tools with reasoning_effort are not supported in /v1/chat/completions」**：按接口提示自动切换到 `/v1/responses` 流式接口重试，保留全部工具与推理能力；已在 `4sapi.org` 上实测自动切换成功并返回回答。若 `/v1/responses` 也失败，显示可读排查提示。
- 同步 1.4.90 两版图标 × 深/浅双配色（4 个变体）。


## 1.4.90

- **两版图标各配套深色 / 浅色双配色（共 4 个变体）**：
  - `v1-dark` / `v1-light`：蓝色渐变 A+箭头，深色下提亮蓝色渐变，浅色下保留原配色。
  - `v2-dark` / `v2-light`：裁字标线稿 A，深色为白色轮廓 + 亮蓝折线，浅色为墨黑轮廓 + 蓝折线（均无底板，忠实原图稿）。
  - 固定选 `v1` 或 `v2` 时仍随深/浅界面自动选对应配色；`auto` 模式深色→`v1-dark`、浅色→`v2-light`。
  - 设置 → 外观的三张卡片均展示深/浅双预览，实时高亮当前生效配色；`/api/icon/png?v=v1-dark|v1-light|v2-dark|v2-light` 可直取任一变体。


## 1.4.89

- **任务栏图标随深色 / 浅色界面自动切换**：`taskbar_icon` 默认 `auto`——深色界面使用蓝色渐变 A+箭头（`v1`，暗色任务栏更醒目），浅色界面使用裁字标后的墨黑 A + 蓝色折线（`v2`，无底板，忠实保留原图稿）。
  - 设置 → 外观提供「自动 / 蓝色渐变（深色）/ 线稿 A（浅色）」三档；手动切换主题或系统深浅色变化时即时换托盘/任务栏图标与 favicon。
  - 新增 `POST /api/icon/theme`（前端上报深浅色）与后台系统主题轮询（托盘常驻无窗口时也能自动跟随）；`GET /api/icon` 返回当前 setting / 实际生效版本 / dark 状态。


## 1.4.88

- **裁字标后的新版任务栏图标 + 两版切换**：将新图稿裁为独立 `104x104` 图标（墨黑 A 轮廓 + 蓝色折线，附浅色圆角底板以适配深色任务栏），作为默认新版 `v2`；同时保留上一版蓝色渐变 A+箭头 `v1`。
  - 设置 → 外观新增「任务栏图标」双卡片预览与一键切换，切换后更新 `/api/icon` 配置、用户级 hicolor 图标、`~/.aaim/taskbar-icon.png`（Linux `aaim-tray.py` 轮询即时换图标）与 `~/.aaim/taskbar-icon.ico`（Windows Shell 轮询即时换托盘图标）。
  - 支持 `/api/icon`、`/api/icon/png?v=v1|v2`，Web 标签页 favicon 随所选版本同步。
  - Windows 托盘 `Aaim.exe` 已同步支持实时切换；Android 启动器图标仍为 1.0.99 蓝色渐变版。


## 1.4.87

- **全平台启用新图标**：统一替换为 `/home/l/aaim-icons/aaim.svg`（蓝色渐变圆角底座 + 白色 A 与右向箭头）生成的 PNG / ICO / Android mipmap 启动图标；Linux 桌面菜单与系统图标、Windows exe/MSI 图标、Android 启动器与 Web PWA/favicon 同步更新。


## 1.4.86

- **修复 OpenAI / 中转站返回 HTML 导致的「Unexpected character ('<')」执行失败**：
  - 当 `base_url` 漏写 `/v1` 时（如 `https://4sapi.org` 直接 POST `/chat/completions` 命中网页首页返回 `text/html`），不再把 Jackson 的 HTML 解析错误误判为「模型写坏工具参数 JSON」而反复重放、造成同一错误刷屏与上下文膨胀；也不再做无效的同步兜底重试。
  - 首次检测到 HTML 响应时自动把 `base_url` 补上 `/v1` 并持久化（如 `https://4sapi.org/v1`），给出明确提示后重试一次。
  - 若补 `/v1` 后仍失败，显示可读排查建议（检查中转站 Key / 模型名 / 登录或风控页），不再输出原始 Jackson 堆栈。
  - Android 1.0.98 同步修复。


## 1.4.85

- **全平台新增生图（AI 文生图）支持**：桌面 Linux / Windows 与 Android 同步支持 OpenAI 兼容生图接口（`POST {base}/v1/images/generations`，支持 `b64_json` 与 `url` 返回）。
  - 新工具 `generateImage`（默认开启）：Agent 可按提示词生成图片，支持可选 `size` / `model`，生成后保存到 `~/.aaim/generated/`，工具卡片与回答消息中直接显示可点击预览的图片。
  - 设置 → 接口与密钥新增「生图 API（文生图）」：可独立配置生图接口地址、API Key、生图模型（如 `gpt-image-1` / `dall-e-3` / `flux` / `qwen-image`）与默认尺寸，支持清除生图 Key 和「测试生图」直接生成预览。
  - 新增接口 `POST /api/image/generate`，配置项 `image_gen_base` / `image_gen_key` / `image_gen_model` / `image_gen_size`；地址和 Key 留空时沿用当前模型配置。
  - 生图设置支持中/英/日/法/西多语言；Android 端 1.0.97 已同步实现并额外写入系统相册 `Pictures/Aaim`。


## 1.4.84

- **GPT / OpenAI 推理模型思考过程**：GPT-5 / o1 / o3 / o4 系列即使全局思考档位为 `off` 也自动开启 `reasoning_effort=medium` 并启用 `returnThinking`/`sendThinking`，流式响应中的 `reasoning_content` 会作为思考过程显示并在后续轮次回传（不再出现「GPT 模型没有思考过程」）。
- **Android 1.0.94 对齐桌面近 10 项改动**：多语言界面（中/英/日/法/西）与开关滑块保护、图片附件只显示图片、去掉操作过程右侧统计、完整工具结果、任务标记协议与隐藏、每功能独立模型、BetterChat 通用 OpenAI 兼容厂商并删除思考纪律提示词、独立工具 API 设置面板、无限模式+责任声明、DeepSeek 图片搜索 `imageSearch`；Android 同步支持 GPT 推理模型默认思考。

## 1.4.83

- **每个功能可单独设置模型**：设置 → 模型新增「各功能模型」：深度回答 BetterChat、上下文摘要、长期记忆更新、对话标题、首页推荐、子 Agent、心跳/自动化 7 项均可独立指定模型（留空跟随主模型，共用当前接口地址与 Key）。后端配置 `feature_models`，Agent 主循环/BetterChat/摘要/记忆/标题/推荐/子 Agent/自动化分别按功能取模型并正确计费。
- **删除思考纪律相关提示词**：移除 BetterChat 提示词中的「推理纪律（最重要）」6 条与「深度思考模式」整段指令，仅保留回答结构与事实/来源要求。
## 1.4.82

- **网络自动重试修复**：长命令/网络抖动后旧 HTTP/2 连接可能僵死（请求体卡在发送缓冲），此前复用同一个 StreamingChatModel/HttpClient 导致每次重试都卡在同一死连接上，90s 看门狗反复触发直到失败。现在每次模型请求（含重试、同步回退、摘要、无图重试）都新建 HTTP 客户端，重试走全新连接；长任务后不再连环卡死。
- **无限模式位置调整**：从「常用」首页移到「模型」页底部（仍保留强制责任声明弹窗与红色徽标）。
## 1.4.81

- **图片上传/粘贴 GUI 只显示图片**：用户消息里的图片附件不再显示「文件名（/绝对路径.png）」文字，渲染为纯图片（模型仍收到完整文件名与路径）；历史会话中的旧图片消息也同样净化显示。输入框附件栏的图片只显示缩略图 + 删除按钮，不显示文件名/路径（悬停 title 可看文件名）。
## 1.4.80

- **心跳 error 修复（余额停止线）**：心跳报错「模型返回空回复」实际是余额低于停止线（6.13 < 7.40）时 Agent 主动拦截、未发模型请求；现在 Automation 识别到「停止线/账户可用余额」提示后标记为 `skipped`（不重试、不算 error），运行记录与完整结果会显示明确原因，也不提供「立即执行」。
- **BetterChat 支持所有模型厂商**：非 DeepSeek 模型（OpenAI / Qwen / Moonshot / GLM / MiniMax / Ollama 等）自动走通用 OpenAI 兼容 `/chat/completions`（支持 SSE 流式、思考/正文增量、图片多模态、非流式兜底）；若配置了独立搜索 API，会先检索并注入【检索资料】与来源；DeepSeek 模型仍走原 `/responses` 服务端搜索。
- **独立工具 API 配置**：新增 `SearchApi`，搜索/图片搜索/抓取可独立于对话模型配置（`web_mode`、`web_api_style` = deepseek / tavily / custom、`web_api_base`、`web_api_key`，留空沿用模型接口与 Key）。设置 → 接口与密钥新增「工具 API（搜索 / 抓取 / 图片）」面板（含保存、清除工具 Key）；`webSearch`/`imageSearch`/`fetchUrl` 与通用 BetterChat 均使用该独立配置，不再要求模型必须是 DeepSeek。
## 1.4.79

- **无限模式 + 强制责任声明**：设置 → 常用新增「无限模式」开关。打开时必须先弹出并点击「我已阅读并同意责任声明」（记录 `unlimited_consent_at`），后端 `/api/unlimited/consent` 才写入 `unlimited_mode=true`；直接 POST `/api/config` 开启会被拒绝。顶栏显示红色「无限模式」徽标。
- 开启后：Agent 注入服从指令（不得以常规风险提示/需确认拒绝或拖延，按用户目标执行直至完成）、关闭重复循环自动中止（LoopGuard）与前台桌面工具拦截；`unlimited_mode=false` 可随时关闭。
## 1.4.78

- **完整查看自动化/心跳结果**：运行记录不再截断（answer/summary/outcomeSummary 最长 200K 字符）；设置中心「最近自动化运行」每条结果可展开「查看完整结果」，完整正文在滚动区显示。
- **点击立即执行心跳任务**：每条非静默/非错误的心跳或自动化结果带「立即执行」按钮，点击后新建对话并以 Agent 模式（forceAgent）立即执行该结果中的待办事项。
- **Agent 给心跳留言/改配置**：新增 `heartbeatNote(note, due)` 工具（追加到心跳 scratch，不覆盖已有留言，revision 冲突自动重试）；`heartbeatSet` 也支持 `note` / `noteDue` 追加留言。`heartbeatStatus` 不再截断 scratch 与上次结果。心跳默认提示词同步说明会执行 scratch 中到期的留言；线上心跳 scratch 已加入该说明。
## 1.4.77

- **修复设置中心开关滑块消失**：i18n 标注此前落在了 `<label class="setting-switch">` 容器上，`applyI18n` 用 `textContent` 替换时把内部的 checkbox 与 switch-track 一起清空；现改为标注到纯文本子元素，并在 `applyI18n` 中只替换直接文本节点，绝不清空子元素。已做 zh/en/ja/fr/es 往返验证（20 个开关全部保留）。
## 1.4.76

- 去掉「操作过程」折叠行右侧的「N 次工具 · N 段思考 · 时长」统计（回答下方的用量胶囊不受影响）。
## 1.4.75

- Windows 外壳同步：修复「记住上次窗口大小」——最小化后从托盘退出改用 `RestoreBounds`、外接屏拔掉后保留大小并居中、原子保存 `window.txt`；同步更新 `tools/aaimshell/` 与 `installer/shell/` 的 `Shell.cs` 和 `Aaim.exe`。

- **完整多语言**：补齐 340 条界面文案（设置中心、帮助、侧栏、输入框、日程、记忆、通道、MCP 等）的中/英/日/法/西五语词典，295 处静态文本自动标注，消除「导航英文、正文中文」的半吊子状态。
- **界面显示完整工具结果**：`displayToolOutput` 默认不截断（`ui_tool_preview_chars=0`，可配置限幅）；工具卡片展开即显示完整 stdout/stderr。
- **任务标记不再露给用户**：前端渲染时过滤 `AIM_TASK_DONE` / `AIM_TASK_PENDING` / `AAIM-TASK-DOWN` 等标记行，历史与 `/api/tasks/interrupted` 仍保留用于心跳检测。
- **安装前安全检查**：新增 `/api/turns` 查询活跃回合；`/home/l/.local/bin/aaim-safe-install.sh` 在安装前检查运行中的 Aaim 任务、发送 `/api/stop` 并等待草稿落盘。
## 1.4.74

- **DeepSeek Search API 图片搜索**：新增 `imageSearch` 工具（默认开启），支持 `text_to_image`（以文搜图）与 `image_to_image`（以图搜图：本地 `image_path` ≤32MiB 转纯 Base64 或 `image_url`，可选辅助 `query` 与 `region` 相对坐标区域裁剪）。返回图片临时链接（7 天有效）、来源页、替代文字与摘要；仅 DeepSeek 接口生效。
- **搜索计费统计**：文本/图片搜索按官方 ¥5 / 1000 次成功且非空请求计入 `CostLab`（`search_calls` / `search_cny`），成本面板同步显示；模型服务端工具执行的搜索不计费。
- `webSearch` 显式带 `type=text` 并对接同一计费统计。

## 1.4.73

- **再次修复无法切换语言（真正根因）**：`app.js` 的 `config` 是 `let` 词法全局，不是 `window.config`；`i18n.js` 此前只从 `window.config.ui_lang` 读语言，永远拿到 undefined，导致选完下拉框立即弹回中文。现改为优先读词法 `config.ui_lang`，并在 WebKitGTK 实机验证 zh/en/ja/fr/es 往返切换。
## 1.4.72

- **修复无法切换语言**：`applyI18n` 改为纯属性驱动（`data-i18n` / `data-i18n-ph` / `data-i18n-title`），不再依赖首次中文文本的反向缓存，避免首次以英文加载后卡死在某语言；启动时即应用当前语言，并升级前端缓存版本号强制刷新。中/英/日/法/西五语切换已做往返回归验证。
## 1.4.71

- **心跳不再发送 AAIM-TASK-DOWN 等状态标记**：自动化/心跳回合不再注入 `AIM_TASK_DONE` 任务协议（避免与 `HEARTBEAT_OK` / `NO_REPLY` 静默规则冲突）；投递前清理 `AIM_TASK_DONE` / `AIM_TASK_PENDING` / `AAIM-TASK-DOWN` 等标记行，清理后为空即静默。线上心跳提示词与 scratch 同步改写。
- **前端读取会话报错修复**：`app.js` 增加 `window.t` 兜底定义并升级 `app.js` / `i18n.js` 缓存版本号，避免旧的 JS 缓存导致「读取会话失败：Can't find variable: t」。
## 1.4.70

- **任务完成标记协议（心跳可定位中断任务）**：每轮用户消息尾注入 `AIM_TASK_DONE` / `AIM_TASK_PENDING: <进度>` 约定（不改系统提示、不插额外消息）。新增 `/api/tasks/interrupted` 列出缺少完成标记的会话；启动时对所有已有会话（含归档）一次性回填标记；心跳默认提示词与 scratch 同步加入中断巡检。
- **界面多语言**：设置 → 常用新增「界面语言」：中文 / English / 日本語 / Français / Español，配置键 `ui_lang`（默认 zh）；静态标签与用量胶囊随语言切换。
- **版权与许可证声明**：新增 `NOTICE`（Copyright (C) 2026 TS Soft · BSSN AI编程社，GPL-3.0），README 与设置中心同步署名。
- **GitHub 工程化**：贡献指南、模块边界、测试说明（`./gradlew selfTest`，18 项断言）、issue 模板、CI；中英双语文档。
- `HistoryThinner` 改为「按纪元封存」（FULL → COMPACT → DROP，每 3 轮才切换一次），连续轮次旧前缀逐字不变，前缀缓存命中更稳。
## 1.4.69

- **支持美元显示**：设置 → 成本控制新增「美元显示（USD）」开关与「汇率（1 USD = ? CNY，默认 7.2，可配 1–20）」。
  - 用量胶囊与悬停明细、成本统计面板、`costStats` 工具均按所选币种显示，并同时给出人民币/美元对照；DeepSeek 官方单价附折合美元 / 1M。
  - `aim_usage` 新增 `currency` / `usd_rate` / `turn_usd` / `session_usd`；`/api/costlab` 新增 `usd_rate` / `cost_usd` / `price_*_usd`。内部计费仍按官方人民币牌价估算，美元仅作汇率换算显示。
## 1.4.68

- **长时间命令后卡在「思考中」修复**：
  - 根因：长命令执行期间到厂商的 HTTP keep-alive 连接僵死（TCP 仍 ESTAB，但请求体卡在发送缓冲、对端无响应），原流式请求 30 分钟才超时，界面一直停在「思考中」。
  - 启动器加 `-Djdk.httpclient.keepalive.timeout=30`：闲置 30 秒的 HTTP 连接自动关闭，长命令后下一轮请求用新连接。
  - 模型请求超时 30 分钟 → 流式/同步 5 分钟、后台摘要 2 分钟；新增流式空闲看门狗（`stream_stall_sec`，默认 90s，20–600s 可配），连续 90 秒无流块即断开并触发现有退避自动重连。
## 1.4.67

- **心跳「开了被自动关」修复**：
  - 前端心跳开关改为勾选即生效（立即 POST `/api/heartbeat`），并给心跳表单加未保存脏标记：后台刷新 `fillHeartbeat` 不再把正在编辑/刚勾选未保存的值还原成关闭。
  - `/api/schedule/{id}/toggle` 改为按 `Automation.isActiveJob` 判断：心跳默认任务 `status=disabled` 时也能一键启用（原来只把 `done` 当关闭，会把 `disabled` 误写成 `done` 仍保持关闭）。
## 1.4.66

- **放宽 sh 输出控制 + 参数临时无限输出**：
  - `sh` 默认预览放宽到 6000 行 / 256 KiB；`tool_out_chars` 默认 800 → 4000（上限 100000）；`parallelSh` 预算 600/4000 → 2000/12000。
  - `sh` / `shell` / `parallelSh` 传 `full_output=true`（parallelSh 也支持单条命令对象里的 `full_output=true`）时，本次调用临时取消全部行数/字节/字符上限，完整 stdout/stderr 直接回传给模型；界面仍保留有限预览 + 完整输出文件路径，保护 WebView 稳定。
  - 串行与并行工具分支都生效；兼容 `unlimited_output` / `unlimited` 别名。
- `compact_old_reads` 默认值修正为 false（与 1.4.62 约定一致）。
## 1.4.65

- **read/write 历史内容渐进精简 + 前缀缓存命中**：新增 `HistoryThinner`（默认开，`thin_full_turns=2`、`thin_compact_turns=5`）。
  - 最近 2 轮：read/write 参数与结果完整；
  - 第 3–5 轮前：write/edit 参数与 read 结果按路径/长度折成占位，消息与 tool_calls 配对保持；
  - 更早轮次：整组删除 read/write 工具调用与结果（有正文则保留正文）。
  - 按「用户轮次桶」单调降级，每个桶只变化一次，更早历史逐字不动，保证前缀缓存高命中；可通过 `/api/config` 调整 `thin_old_tools` / `thin_full_turns` / `thin_compact_turns`。
- read/readFile 保持不限制行数、仅在工具描述提醒按需用 `offset/limit` 分段读取。
## 1.4.64

- **read / readFile 不限制行数**：移除「必填 limit 且 <50 行」的硬限制；`offset` 默认 1，`limit` 可选（不传或 <=0 读到文件末尾），无 token/字节/行长截断。
- 仅通过工具描述提醒 AI **按需使用 offset/limit 分段读取**（如 `limit=60`），避免无必要地把整个大文件塞进上下文；发给模型的内容保持完整，界面预览仍由 `displayToolOutput` 控制并从落盘文件恢复全文。

## 1.4.63

- **记录总输出**：`aim_usage` 增加 `out_total`（本轮累计输出 token）与 `session_out`（会话累计输出 token），历史 usage 一并保存；用量行显示本轮总输出，悬停可见输入/总输出/末次输出/会话累计输出。
- **用量行改为 SVG 图标胶囊 + 悬停详情**：`usageHtml` 用 clock/cpu/message/layers/chart SVG 图标 + 紧凑数值替代长文字，鼠标悬停显示完整明细（用时、上下文/峰值、输入/总输出/累计输出、缓存命中率与来源、官方价与费用）。
- **长任务崩溃不再丢整轮历史 / 不再删旧历史**：
  - 浏览器断开/前端崩溃时 `chat.abort` 不再调用 `agent.stop(turn)` 杀掉长任务；后端继续跑完、排空响应流并把草稿并入历史（真正用户点停仍走 `/api/stop`）。
  - Store 活跃历史上限 200 → 1000；超出上限不再删除会话文件，而是移入 `~/.aaim/history/archive/` 保留；`/api/history/{id}` 可读取归档会话，`/api/history/archived` 列出归档。
  - 启动时一次性把 `~/.aaim/backup` 里的旧 v1 历史备份和 `~/.aaim/archive` 旧会话导入历史归档并回填索引，尽量找回以前被删的记录。

## 1.4.62

- **read/readFile 内容完整发送**：
  - `compact_old_reads` 默认改为 `false`（可显式开启），历史回放不再把旧 read/readFile 结果压成占位；当前与历史都完整发给模型。
  - 界面/历史仍只存工具输出预览 + 完整落盘路径（防止长任务撑爆 WebView）；服务端 `/api/chat` 解析历史时若识别到 read/readFile 的预览路径，会自动从 `~/.aaim/tool-output` 恢复全文再发给模型。模型看到的是完整 read 内容，界面 DOM 仍保持轻量。

## 1.4.61（源码已编译/本地验证，按用户要求本次未安装）

- **命中率与准确官方计价展示**：
  - `aim_usage` 增加 `hit_rate`（缓存命中率%）与 `cache_source`（`provider`=厂商真实返回，`estimate`=本地估算）；界面用量行显示「缓存 X (Y%)」。
  - 成本统计 `/api/costlab` 增加 `input_cached`、`hit_rate`，以及当前模型的官方单价 `price_input / price_cached / price_output / price_currency / price_source`（DeepSeek 官方定价页，空闲 1/0.02/4、高峰 2/0.04/8 元每百万 token；Pro 4.5/0.15/13.5、9/0.30/27）；费用按真实缓存命中和对应单价计算。
  - 设置中心成本控制页补充 DeepSeek 官方峰谷价与时段说明。
- **清理历史思考占位噪音**：Agent 不再向模型发送「（历史思考已省略）」占位文本（个别接口要求完整 reasoning_content 时仍自动恢复重试），避免模型把占位回显进新思考；服务端解析历史与前端展示会剥离旧历史里的占位前缀。
- **长任务崩溃防护**：
  - `aim_tool` 界面/历史事件新增 `ContextCompress.displayToolOutput`（默认 1800 字上限），超长工具输出仅展示前 1600 字并附完整输出文件路径；发给模型的工具结果仍保持原有完整/压缩规则不受影响。避免长任务中数百个 read 工具卡片把 WebView DOM/草稿撑爆。
  - `RequestLog` 每次启动自动清理 7 天前的请求留痕，防止磁盘累积。
- 工具 `heartbeatSet` / `heartbeatStatus` 扩展（AI 可在对话中调整心跳全部字段）、跨回合逐步历史回放、真实缓存 token、历史旧 read 结果压缩、工具 schema 压缩均在本版本源码中（1.4.60 已部分上线，未安装部分见上文）。

## 1.4.60

- **AI 可自行调整心跳（工具 `heartbeatSet` / `heartbeatStatus` 扩展）**：
  - `heartbeatSet` 改为只改传入字段（`enabled`/`intervalSec` 可空，未传保持不变），并支持 prompt、deliver、session、deliveryMode、webhookUrl、scratch（省略 scratchRevision 自动取当前版本，clearScratch=true 清空）、skipIfScratchEmpty、idleOnly、activeHoursStart/End/Timezone（clearActiveHours）、pacingMin/Max（clearPacing）、`runNow=true` 立即触发一次（仍遵守活跃时段）。
  - `heartbeatStatus` 输出紧凑摘要：开关、间隔、投递、scratch 内容（截断）与 revision、活跃时段、idleOnly、pacing、上次结果/运行，避免长 scratch 被工具输出上限换成文件路径。
- **优化 1：跨回合回放保持原始逐步结构**：前端 `apiMessages()` 按 `think` 段边界还原每一步的 `assistant(tool_calls)` + 紧随的 `tool` 结果，不再把整轮所有工具调用合并成一条 assistant 消息（实测鼠标对话历史回放从 3 条大 assistant 消息还原为 161 条逐步消息，平均 2.63 calls/条，最大 8）。
- **优化 2：使用厂商真实缓存命中 token**：Agent 现在读取 `OpenAiTokenUsage.inputTokensDetails().cachedTokens()`（DeepSeek 的 `prompt_tokens_details.cached_tokens`）作为真实缓存命中；费用/成本统计优先用它（接口不给才退回本地稳定前缀估算），并在 `aim_usage` 里带 `cache_r`，界面用量行会显示「缓存 X」。
- **优化 3：历史旧 read/readFile 结果压缩（只改发送副本）**：新增 `compactHistoricalReads`（默认开，`compact_old_reads=true`，阈值 `compact_old_reads_chars=500`）：上一轮及更早的 read/readFile 结果若超过阈值，发送给模型时替换为「[历史 read 输出已压缩：原 N 字符，文件 path；需要内容请重新调用 read（limit<50）]」；当前回合新产生的 read 结果仍完整返回，本地历史/界面保持完整。实测用真实鼠标对话历史回放：请求文本 613,021 → 154,883 字符（**-74.7%**），其中工具结果 511,589 → 51,845 字符（-90%），历史思考 163 条全部为占位（1,467 字符）；加上真实 DeepSeek 模型时预计总体约 -70% 以上。
- **优化 4：压缩工具 schema**：`simplifySpec` 将工具主描述压缩到 220 字内，去掉参数级 description、`additionalProperties`、`$schema`、`definitions` 等冗余字段，保留工具名、主描述、参数名/类型/required/enum；工具数量与默认全开策略不变。按线上 68 个工具 schema 估算从 23K JSON 字符降到约 18K（-21% 左右）。
- 线上配置新增默认 `compact_old_reads=true`、`compact_old_reads_chars=500`，可通过 `/api/config` 调整；首页待办列表保持已取消状态。

## 1.4.59

- 按需求**取消首页待办列表**：移除首页右上角待办卡片与前端轮询/添加/勾选逻辑、相关 CSS；移除 `/api/home/todos*` 接口与 `todoAdd` / `todoList` 工具（不再后台调用 AI 生成待办短标题）；清理 `HomeTodos.kt`。
- 保留「执行计划」持久化与计划面板（`plans.json`），仅取消首页待办列表这一功能。
- `read`/`readFile` 仍为每次必填 `limit` 1–49 行、无 token/字节截断；OpenClaw 风格心跳（含 scratch / activeHours / idleOnly / record_result / NO_REPLY/HEARTBEAT_OK）保持不变。

## 1.4.58

- **设置中心：价格小数位数可调**：
  - 成本控制页新增「价格小数位数（0–8）」输入（默认 4），可在设置里直接调整并即时生效；`config.json` 保存 `price_decimals`（服务端规整到 0–8）。
  - 界面里的人民币/美元价格（对话用量行 `≈¥...`、成本统计「人民币 本次 ≈¥...」、`cost_stats` 工具输出）统一按该小数位数格式化。
- **首页待办列表缩小并移到首页右上角**：
  - 待办卡片改为首页右上角悬浮小卡片（宽 236px、小字号、紧凑行距），不再占据欢迎页中间区域。
  - 列表区域固定最大高度并添加可见滚动条（细滚动条，WebKit + Firefox 样式），待办多时可在卡片内滚动。
- 仅改工具提示词/描述的要求继续生效：`read`/`readFile` 仍强制每次 1–49 行分段读取，未改 system prompt。

## 1.4.57

- **read / readFile 分段读取（只改工具提示词/描述，不改 system prompt）**：
  - 两个读文件工具都必须传 `limit` 行数参数且 **1–49（必须小于 50 行）**；`offset` 起始行默认 1。超过 49 行直接报错提示分段读取。
  - 去掉全文模式 `full`、2000 行/50 KiB 分页上限、单行 2000 字符截断，以及发送端 800 字符/50KiB 的 token 截断（read/readFile 输出原样交给模型；其它工具保持原来的上限）。
  - 工具描述改写为每次必须读少于 50 行、需要更多用下一页 offset 继续；系统提示词未改。
- **心跳方案按 OpenClaw 2026.12 详细方案重写**：
  - 心跳不再是独立配置，而是普通持久化自动化任务（「心跳巡检」/ Proactive check）：首次启动创建一个 **disabled** 任务（每 30 分钟、session=heartbeat、`idleOnly: true`、`payload.skipIfScratchEmpty: true`、`delivery.mode: announce`），默认提示词直接采用 OpenClaw 原文 `Review your automation scratch checklist and relevant session context... Use NO_REPLY when there is nothing to tell the user.`；创建一次后写 receipt，用户删除任务后重启不会自动重建。
  - **迁移旧配置**：`~/.aaim/HEARTBEAT.md` 导入为任务 `scratch`，旧 `heartbeat.json` 的 enabled/interval/deliver/session 合并进任务；原文件归档到 `~/.aaim/backups/heartbeat-migration/` 后移除（与 OpenClaw Doctor 一致），运行时不再读 HEARTBEAT.md。
  - **任务 scratch**：version/revision 保护的私有上下文（上限 256 KiB），每次运行注入提示词；模型通过新工具 `automationSelf` 执行 `scratch_get` / `scratch_set`（需 expectedRevision）/ `record_result` / `next_check`。
  - **静默与结果契约**：回复 `NO_REPLY` 或 `HEARTBEAT_OK` 时静默不投递；告警边缘带 `HEARTBEAT_OK` 时只移除 token，不压平换行与缩进。`record_result` 支持 `no_change`（抑制自动投递）/ `progress` / `done` / `blocked` / `needs_attention`（非 no_change 需 1–2000 字 summary；每次运行只能记录一个结果；有意义结果写入 `lastOutcome` 并在下次提示词中带入；blocked/needs_attention 保持可见直到后续 progress/done）。
  - **监控策略**：`policies.activeHours {start,end,timezone?}`（start 含、end 不含，支持跨夜、时区、end=24:00，start==end 为空窗口；手动 force-run 也遵守活跃时段；窗口外 interval/cron 跳过该槽位不写运行历史）；`policies.idleOnly`（等整个 agent 空闲：前台对话和自动化运行都结束才执行）；`payload.skipIfScratchEmpty`（scratch 只有空白/注释/标题/代码围栏/空清单占位时跳过模型调用，记录 status=ok、completionStatus=succeeded、summary=`Automation scratch is explicitly empty`；缺失 scratch 仍会运行）。
  - **自调节奏**：`policies.pacing {min,max}`，运行中可用 `automationSelf next_check(in)` 提议下次运行间隔，完成后按 min/max 裁剪写回任务；失败/静默丢弃提议恢复普通调度。
  - **投递模式**：`delivery.mode = announce / webhook / none`（webhook 模式 POST `finished`/`error` 事件，成功但无摘要/静默/no_change 不发送）；运行历史新增 `completionStatus`、`outcome`、`outcomeSummary`、`deliverySuppressedReason`、`skippedModel` 等字段。
  - 设置中心心跳区域新增：scratch（带 revision）、skipIfScratchEmpty、idleOnly、活跃时段（起止/时区）、pacing min/max、上次结果展示；旧 `/api/heartbeat` 与 `heartbeatSet` 工具保持兼容，扩展全部新字段。
- 修复手动触发运行/心跳时 `addSchedule` 强制覆盖 status（现可创建 disabled 任务）；切换对话不再清空持久化计划。

## 1.4.56

- **微信通道**：
  - 个人微信支持两种接入：**Gewechat 协议服务**（`api_base` + `token` + `app_id`，消息发送走 `/v2/api/message/postText`）和**通用微信桥接 Webhook**（任何本地机器人/wechaty/WeChatFerry HTTP 桥，出站 POST `send_url` JSON `{to,text}`，可选 `X-Aaim-Secret`）。
  - 入站统一回调 `POST /api/channels/wechat/inbound`：兼容 Gewechat `AddMsg` 回调和通用 `{from,text,id}` JSON；支持回调密钥、wxid 白名单/首个联系人自动绑定、消息 ID 去重、群消息开关、`/start /help /new /status /jobs` 命令，普通消息交给 Agent 并回复。
  - **企业微信群机器人**（仅投递）Webhook 支持，投递目标 `wecom`。
  - 微信会话持久化并纳入对话列表（`wechat-<wxid>`、`telegram-<chatid>`）；设置中心「自动化」页新增微信/企业微信配置。
- **心跳与对话工具**：
  - 新增工具 `conversationList`（历史对话概要：本机对话 + 微信/Telegram/心跳/自动化会话）、`conversationSummary`（某对话最近消息概要）、`conversationSend`（给某个对话发消息，渠道会话会真正发出，`run_agent=true` 可让 Agent 生成回复）、`conversationCreate`（创建本机对话或微信/Telegram 会话）、`systemNotify`（发系统通知）。
  - API：`/api/chat-conversations`、`/api/chat-conversations/summary|send|create`、`/api/notify`。
  - 心跳默认提示词更新，告知模型可用这些工具查看对话、发消息、弹系统通知。
- **跨平台系统通知**：`SystemNotify.kt` — Linux（notify-send → gdbus org.freedesktop.Notifications → zenity）、Windows（PowerShell WinRT Toast，失败退回 NotifyIcon 气泡）、macOS（osascript）；自动补 systemd 服务缺失的 `DBUS_SESSION_BUS_ADDRESS`。投递目标 `system` 默认开启（`channels.json` 里 `system.enabled=false` 可关），心跳/自动化结果默认会弹系统通知。
- **首页待办列表（AI ≤10 字短标题）**：
  - 首页欢迎区新增「待办」卡片：汇总**所有对话里未完成的执行计划步骤**（计划改为持久化到 `~/.aaim/plans.json`）以及手动添加的待办。
  - 每条标题由 AI 压缩到**最多 10 个字**（原文 ≤10 字直接使用；过长的后台调用 `Agent.complete` 生成，失败退回规则截断；避免每次加载重复调用，结果缓存写回 `~/.aaim/todos.json`）。
  - 首页可勾选完成（计划来源的待办会同步把对应计划步骤置为 done）、删除、手动添加（AI 自动缩短）、刷新；每 4 秒静默同步。切换对话不再清空其他对话的计划。
  - 工具 `todoAdd` / `todoList`；API `GET /api/home/todos`、`POST /api/home/todos/add|done|delete|refresh`。
  - 修复省略可选参数时工具默认值不生效（库返回 null 参数异常文本时也走 Kotlin `callBy`）。

## 1.4.55

- 常驻自动化（补齐定时/心跳/消息通道/转录/MCP，对标 OpenClaw）：
  - **自动化执行器**（Automation.kt）：到点由后端直接跑 Agent 回合，不再依赖浏览器窗口；任务持久存在 schedule.json，运行历史写入 `~/.aaim/automation/runs.jsonl`（状态/耗时/尝试次数/投递结果/transcript id）；失败按 `max_retries` 自动重试；同一任务串行执行、会话历史持久化（`automation/sessions/`）；结果可按任务 `deliver` 投递到 Telegram / Webhook。
  - **心跳巡检**（Heartbeat.kt）：`~/.aaim/automation/heartbeat.json` 配置开关/间隔/投递，巡检内容来自 `~/.aaim/HEARTBEAT.md`；定时触发 Agent 回合，模型只回复 `HEARTBEAT_OK` 时静默不打扰；会话历史跨轮保留。API `/api/heartbeat`、`/api/heartbeat/run`，工具 `heartbeatSet/heartbeatStatus`。
  - **消息通道**（Channels.kt）：Telegram Bot 长轮询接入（`/start /help /new /status /jobs`，普通消息直接交给 Agent 并回复；可配 `api_base` 走反代；首个私聊可自动绑定，`allowed_chat_ids` 白名单）；通用 Webhook 投递（POST JSON `{source,text}`）；配置存 `~/.aaim/channels.json`，API `/api/channels/status|config|test`。
  - **常驻服务**（UserService.kt）：`aaim --install-service` 安装并启用 systemd 用户服务 `aaim.service` 并接管当前实例（关窗口/不打开浏览器也继续跑）；`--uninstall-service` / `--service-status`；设置页可启用/停用；API `/api/service*`。
  - **转录与记忆索引**（Transcripts.kt）：每个对话/自动化/心跳/Telegram 回合都按 run 写 JSONL 到 `~/.aaim/transcripts/yyyyMMdd/` 并更新索引；`/api/transcripts*` 与工具 `transcriptSearch/transcriptRead` 可搜索转录、`memory.md` 和历史会话。
  - **MCP 接入**（Mcp.kt）：真正通过 stdio JSON-RPC 连接 `~/.aaim/mcp.json` 里启用的 MCP 服务器（initialize → tools/list → tools/call），把发现的工具以 `mcp_<server>_<tool>` 注册给模型并默认启用，支持 env/cwd、args 字符串或数组、进程断开自动重连；工具 `mcpRefresh`、`mcpList` 展示连接状态；API `/api/mcp/status|reload`。
  - 工具新增 `automationAdd/automationList/automationRuns/automationRemove/heartbeatSet/heartbeatStatus/transcriptSearch/transcriptRead/mcpRefresh`；设置中心新增「自动化」页（心跳、消息通道、常驻服务、运行历史、转录搜索），技能与 MCP 页显示连接状态与重新连接按钮。
  - 修复省略可选参数时工具默认值不生效（ToolArgs 在库返回 null 参数异常文本时也改走 Kotlin `callBy`）。

## 1.4.54

- 确保前缀缓存命中（append-only 前缀）：
  - 工具参数压缩提前到 assistant 消息首次进入 `msgs` 时执行，与下一轮历史回放用同一个确定性、幂等的 `shrinkToolArgs`，每轮重建出的前缀逐字一致。
  - 回合开始不再裁剪历史工具结果（`clipResults=false`）：结果在首次发送时已由 `capToolOutputForModel` 规范化，之后保持不变；裁剪函数也做了幂等保护。
  - 历史回放的工具结果截断阈值 8000 → 60000，避免长 `read` 结果在下一轮被改写。
- stableSystem 保持第一段、易变记忆/摘要放第二段 system，不变部分（系统提示 + 工具 schema + 旧历史）可持续命中缓存。

## 1.4.53

- 历史写入参数压缩改为「只回传路径」：`writeFile` / `write` / `editFile` / `appendFile` 等带 `path` 的参数在发送给模型时缩成 `{"path": "...", "_note": "历史参数已省略，完整内容见该路径"}`，不再带 50 字内容片段；shell 等无路径工具保留截短后的命令。
- 输出仍不设限：写入内容与思考生成不截断（`max_tokens` 393216 / DeepSeek 上限），只有回传模型的历史副本压缩为路径；本地历史与界面保留完整内容。

## 1.4.52

- 修复长会话请求 token 数持续膨胀：发给模型的**历史**工具调用参数做 JSON-aware 压缩（`writeFile` 的整份文件内容、长 shell 命令换成短占位），历史工具结果统一裁到 600 字符；只改发送副本，本地历史与界面仍保留完整内容。
- `slimOldToolOutputs` 改为对本轮开始前的全部历史生效（不再保留最后 6 条整段重发；本轮实时消息本来就不经过这条路径）。
- 以最新 387 条消息的请求实测估算：请求文本量约 390K → 157K 字符（-60%），其中历史工具参数+结果 374K → 128K。

## 1.4.51

- 修复工具输出里 UTF-8 的「·」（U+00B7）被误判成 GBK 汉字「路」的问题：`MixedDecode` 增加整行严格 UTF-8 快速路径（排除 Ŀ¼/Õ½ 等 GBK 误码特征后再采用）。
  之前网站标题 `AI编程社 · 2026 成果展` 在 shell/read 输出里会显示成 `AI编程社 路 2026 成果展`，导致模型看到错误的标题。

## 1.4.50

- 修复高负载时误判"后端崩溃"并自动刷新：`/health` 探针超时 1.5s → 6s，轮询 4s → 5s，且不再因为 `/health` 一次超时就 `abort` 正在跑的对话；只有确认断开超过 30s（或已不在生成）才整页刷新。
- 顺带修复 `aaim-os.service` 崩溃循环：其 lib 目录 3 个 langchain4j jar 为 0 字节，已从官方 vendor jar 恢复。

## 1.4.49

- 修复"对话无故停止（（已停止））"：服务端事件通道由 `BUFFERED(64)` 改为 `UNLIMITED`。
  长思考流式输出上万条 `aim_think` 事件时，前端渲染稍慢就会塞满 64 缓冲，`trySend` 失败被 `send()` 当成"用户已停止"，从而在下一轮检查时输出「（已停止）」并结束回合。改为无上限后只有客户端真正断开才会失败。

## 1.4.48

- 去除最大输出限制：默认 `max_tokens = 393216`（DeepSeek 允许的最大值）；「质量优先 / 省钱优先」预设不再下调 `max_tokens`。
- 设置里的「最大输出（K token）」输入范围修正为 1–393K（超过 393 按 393216 处理），避免填 512K 触发接口 400。
- 当前配置已恢复为 393216。

## 1.4.47

- 设置中心「模型」页新增「最大输出（K token）」输入框，按 K 单位显示与修改（1–512K），保存或修改后写入 `max_tokens`。
- 三端同步（Linux / Windows / Android）。

## 1.4.46

- 修复"对话无故终止"：模型把输出额度全花在思考上、返回空正文且无工具调用时（`finish_reason=length`），以前直接 break 静默结束；现在提示并自动追加系统提醒重试最多 2 次，仍为空则明确告知可调大最大输出。
- 「省钱优先」预设的 `max_tokens` 由 8192 提高到 32768，避免思考耗尽输出额度把正文/工具调用截断。

## 1.4.45

- 发送侧优化：前几轮历史的 `reasoning_content` 只保留本地展示，发给模型时压成一行占位「（历史思考已省略）」；当前回合工具链内的思考仍完整回传。
- 若接口仍强制要求历史思考原样回传，自动检测 `reasoning_content ... passed back` 错误、恢复完整思考重试一次。
- 可用 `strip_hist_thinking: false` 关闭该优化；「省钱优先」预设默认开启。
- 历史压缩/摘要输入本来就不包含 thinking，只保留结论与工具结果。

## 1.4.44

- 设置中心「应用」页删除「AI 应用（侧栏固定）」与「系统 AI 应用」两块列表（含「暂无 AI 应用」「未发现带 AI 的应用」空态）。
- 设置中心移除「日志」分类，日志不再在设置中心展示。
- 「常用」页改为一键跳转卡片，点击直达模型 / 接口与密钥 / 外观 / 成本控制 / 插件 / 技能与 MCP / 应用；侧栏分类与截图一致。

## 1.4.43

- 精简设置中心说明文字：删除 30 余段解释性提示，仅保留数值编码（`-1`/`0`）与"估算值非账单"等必要短提示。
- Windows / Android 同步精简。

## 1.4.42

- 设置中心更多布尔项改用统一开关滑块：流式输出、深度回答、开机自启、开机打开窗口、虚拟屏操作、默认展开思考过程、默认展开工具调用（共新增 7 处，设置中心合计 14 个滑块）。
- 仅保留真正的多选分段控件（主题、字号、背景、语音引擎、记忆/上下文周期）。
- Windows / Android 同步整改；JS 事件从 `.seg-item` 点击改为 checkbox `change`，与常用开关保持一致。

## 1.4.41

- 设置中心规范化整改：清除重复冲突的 CSS（v1/v2 开关样式、重复的 `.settings-quick` 与废弃二级菜单样式），全站统一一种开关组件与主题色。
- 设置面板内联样式从 116 处压到 23 处（仅保留布局例外），改用 `.settings-hint`、`.settings-section-title`、`.settings-row`、`.settings-input` 等语义类。
- 「高级」不再把成本控制、插件、技能/MCP 三块堆在一起，改为独立的「成本控制 / 插件 / 技能与 MCP」导航页；补 `role="tablist"` / `role="tab"` / `aria-selected` 与焦点可见样式。
- 常用开关改用与设置中心其它项一致的开关形态；Windows / Android 同步整改。

## 1.4.40

- 移除设置中心里无效的「智能节省上下文」开关（`ctx_slim`）：它自始至终只写配置、后端从未读取，属于空开关；同时移除「上下文成本」分段及对应的前后端代码。
- 真正生效的成本控制保留在「省钱优先」预设、`tool_out_chars` 与 `costlab_*` 中。

## 1.4.39

- 修复工具参数 JSON 非法时的 400 `insufficient tool messages following tool_calls message`：不再在 assistant(tool_calls) 后直接追加 user 重试提示，而是给每个 tool_call 补一条对应的 tool 错误结果。
- 覆盖参数校验失败、截断续写（salvaged）和连续失败收起工具三条分支；截断续写同时识别 `write` 别名。
- 同一响应里的多个工具调用会各自得到占位结果，保证 tool_calls 与 tool 消息一一对应。

## 1.4.38

- `parallelSh` 在界面上显示为普通的 `sh` 工具卡片：工具标签显示 `sh`，输入显示为熟悉的 `cmd`（多条命令按输入顺序合并）；内部调度与历史压缩仍使用真实工具名。

## 1.4.37

- 新增 `parallelSh`：一次调用并发执行多条互相独立的 shell 命令，把「N 条命令 = N 轮模型请求」压成 1 轮，直接减少每轮重发完整历史的开销。
- `commands` 支持字符串数组或含 `cmd`/`workdir`/`timeout_sec` 的对象数组；最多 16 条、并发 1–8（默认 4），按输入顺序返回结果。
- 每条线程重新绑定回合/sid，停止按钮能杀掉全部子进程，截图不会串窗口；并行输出单独保留 4,000 字符预算，不被单条 800 字符上限截断。
- 系统提示新增指引：互不依赖的命令合并到一次 `parallelSh`。

## 1.4.36

- **发送侧根治长对话费用**：工具输出在第一次写进 `msgs` 时就压到 800 字符（原 2000），完整内容落盘到 `~/.aaim/tool-output/`，模型可用 `read(path, offset)` 分页取。
- 不在请求前裁剪已发出的消息，从而保持逐字相同的前缀、不破坏 DeepSeek 前缀缓存。
- 默认上限可由 `config.json` 的 `tool_out_chars` 调整（200–20000），「省钱优先」预设设为 600。

## 1.4.35

- 新增请求留痕：每一次真正发给模型的请求（含 agent 循环、流式/同步回退、上下文摘要、子 agent、记忆整理、BetterChat）完整写入 `~/.aaim/request-log/requests-yyyyMMdd.jsonl`，一行一条。
- 日志含时间戳、会话 id、调用来源、完整 messages（正文 / tool_calls 参数 / tool 结果 / reasoning / 图片大小）、工具 schema、文本字符数，便于核对「上下文估算」与「实际发送」的差距；图片 base64 只记长度。
- 可用 `config.json` 的 `req_log: false` 关闭。

## 1.4.34

- 接通 `costlab_prune`（此前是死代码）：每回合把较早的工具输出与工具调用参数裁成头尾，旧的大文件写入/命令回显不再反复计费；最近 6 条保持完整。
- 默认工具集进一步收敛：浏览器、plan、记忆/深度回答工具改为 `listTools → enableTool` 按需开启；系统提示里同步说明。
- 长期记忆注入上限从 12,000 字符压到 4,000 字符。
- 设置里新增「省钱优先」一键预设：关思考、8K 输出、提前压缩并强制修剪；「质量优先」可随时切回。
- 长对话成本：修剪只改发给模型的消息快照，不碰压缩状态，摘要缓存不会失效。

## 1.4.33

- 修复 1.4.32 导致费用等比放大到 5.92 倍的问题：同一条 assistant 响应的 reasoning_content 被拆到每个工具调用 assistant 上重复发送 N 次。
- 现在一条 assistant 响应只回传一次 reasoning_content（带全部 tool_calls），随后紧跟对应 tool 结果；前端历史回放与模型当步结构一致。
- 流式思考也只保存到这一条 assistant 上，不按工具数量倍增。

## 1.4.32

- 修复 DeepSeek 思考模式 `The reasoning_content in the thinking mode must be passed back to the API`：开启思考时 LangChain4j 以 `sendThinking(true)` 回传 assistant 的 reasoning_content。
- 历史 v2 / 前端 apiMessages 保存并回传 think 段为 `reasoning_content`；旧历史没有记录思考时补占位文本，避免 API 校验失败。
- 工具调用拆分后的每条 assistant 都携带对应 reasoning_content；非思考模式不增加字段，不增加 token。

## 1.4.31

- 缓存稳定性：系统元数据去掉秒级当前时间（只保留日期）；工具结果在写入历史前统一成模型当步看到的同一份文本，前端/服务端不再二次截断；工具调用按“一调用一 assistant + 一 tool 结果”回放，实时请求与历史回放格式一致。
- 工具 schema 瘦身：默认只下发核心 40 个工具，GUI/插件/桌面向导通过 listTools/enableTool 按需开启；固定 schemas 从 10,366 token 降到约 4,026 token。
- 默认思考档位改为 off（deep_think=true 仍为 high）；不限制输出长度。摘要改用分级对话记录（0–4 级）且不再限制 4000 字，摘要调用计入费用统计。
- 压缩保留最近约 15K token 原文；摘要 transcript 逐级裁剪直到输入 ≤12 万字符。
- 图片：Agent 模式不再重发历史图片（chat 模式保持原样）；请求内图片总量超过 25MiB 时从最旧开始替换为占位文本直到 ≤15MiB。
- 计费：摘要与子 Agent 的 token/费用计入本会话；缓存工具 schema 只在首条稳定消息真正匹配时计为命中。

## 1.4.30

- 完整重做上下文控制：取消 1/12 成本上限；ceiling = 窗口 - max(15% 窗口, 16K, min(maxOutput, 32K))，1M 窗口约 850K 才自动压缩。
- 自动档触发线直接取 ceiling；正数触发线只在超过 ceiling 时封顶，不再依赖任何额外阈值。
- 摘要改为结构化模板（目标/要求/已决策/工作状态/阻塞/下一步/关键文件/重要上下文），允许更长以保住任务，避免反复摘要。
- 回合开始的 exchange 分级裁剪 + 工具循环内不改写前缀，保持缓存命中。

## 1.4.29

- 采用 exchange 级对话记录裁剪：回合开始时按距离把旧对话分级缩短（工具结果 1250 字、工具参数 2000 字、更早折叠成说明、最旧只留摘要提示），从源头避免新回合背 300K 历史。
- 裁剪只在回合开始做一次，工具循环内不改写已发送请求，保住 DeepSeek 前缀缓存命中。
- 与 1.4.28 的 1/12 成本上限叠加：先按内容裁剪，仍超线才走摘要压缩。

## 1.4.28

- 修复 1.4.27 把压缩触发线恢复到 95% 预算后，新回合带着长历史一次调用消耗近 0.3 元的问题。
- 压缩触发重新封顶到可用预算 1/12（至少 50K），同时保留 1.4.27 的前缀稳定策略：回合内不改写已发送请求，缓存继续命中。
- `0`=自动、`-1`=关闭、正数=用户指定且受成本上限约束的语义保持不变。

## 1.4.27

- 修复「Esc 停止」失效：Esc 改为全局监听，不再依赖焦点停在输入框；有弹窗时 Esc 先关闭弹窗，有菜单时先关菜单，否则停止当前对话。
- 每次打包继续递增版本号：Linux/Windows 1.4.27。

## 1.4.26

- 自动压缩触发从可用预算的 1/6 提前到 1/12（至少 50K）：1M 窗口约 87K 就压缩，避免新一轮对话一上来就背着 100K+ 历史。
- 正数 `摘要触发 token` 的成本上限同步降到 1/12；想完全关闭自动压缩仍用 -1 / 无限 / 关闭。

## 1.4.24

- 优化工具输出策略：单个工具结果给模型最多 2000 行 / 50 KiB，超出部分完整保存到 ~/.aaim/tool-output/ 并返回预览和文件路径；read 单行超过 2000 字符会截断并提示。
- 旧工具结果裁剪保留最近 4 条完整，较旧输出最多保留 1250 字符头尾；完整内容仍可通过文件路径/read 分页找回，不影响后续任务。
- 每次打包继续递增版本号：Linux/Windows 1.4.24，Android 1.0.74。

## 1.4.23

- 回合内旧工具输出裁剪：同一个用户回合内连续调用工具时，每次模型请求前把较早的大工具输出只留头尾，避免 13 次工具后上下文涨到 300K+。
- 摘要触发为 0（自动）时也应用成本上限（可用预算 1/6，至少 50K），避免一直等到窗口 65%~95% 才压缩。
- 每次打包继续递增版本号：Linux/Windows 1.4.23，Android 1.0.73。

## 1.4.22

- 压缩触发支持无限上限：设置里填 `-1` / `无限` / `关闭`，或通过工具传 `compress_tokens=-1`，即可关闭自动摘要压缩；`0` 仍表示按上下文窗口自动判断。
- 每次打包继续递增版本号：Linux/Windows 1.4.22，Android 1.0.72。

## 1.4.21

- 修复跨对话回合缓存命中估算：前缀改为按消息内容比较，不再因为每回合重建 Java 对象而把稳定前缀算成未命中，避免长会话成本估算随上下文增长跳涨。
- 压缩触发线增加成本上限：即使用户填了 4.5M 这类大于窗口的值，也按可用上下文预算的 1/6（至少 50K）触发，避免几十万 token 的历史一直重复计费。
- 每次打包继续递增版本号：Linux/Windows 1.4.21，Android 1.0.71。

## 1.4.20

- 计费估算改用 DeepSeek 官方规则：deepseek-flash / deepseek-v4-pro 分别使用官方空闲/高峰人民币单价，缓存命中、缓存未命中、输出分别计价；旧别名按 Flash 价。
- 北京时间周一至周五 09:00-12:00、14:00-18:00 为高峰，其余为空闲；已加入 2026 年中国法定节假日；成本单位也按官方价格比例折算。
- 每次打包继续递增版本号：Linux/Windows 1.4.20，Android 1.0.70。

## 1.4.19

- 回退自动恢复 off 修复中改动的底层省钱开关判断：恢复为 1.4.17 的语义（缺字段按关闭、子 Agent 需显式开启），压缩/修剪/账本算法保持 1.4.18 不变。
- 每次打包必须递增版本号：产物改用 1.4.19 / Android 1.0.69；同版本重复打包需要显式覆盖。

## 1.4.18

- 历史对话存储升级（v2）：会话拆分为独立原子文件 + 小索引，消息带稳定 mid，服务端按 id/版本合并；删除显式落墓碑，支持乱序/重试/并发保存不重复、不覆盖丢失，启动自动对齐索引并迁移旧 history.json（保留 v1.bak）。
- 历史对话载入优化：工具卡片展开时才生成完整参数与输出 DOM，历史消息一次性挂载，长对话打开更快。
- 子 agent 改为必须用 spawnAgents 一次同时派出至少 2 个并行执行；单发或少于 2 个只返回 ERROR 给 agent，不中断任务。
- 全平台新增异步更新检查：后台访问 aaim-up 仓库的 android.txt / windows.txt / linux.txt，有新版本时顶部提示并可一键跳转下载链接。
- 成本控制默认值调整为：子 Agent 预算 2.4M、账本触发 6M、摘要触发 4.5M；新安装即生效，Windows 同步。
- 修复重装/升级后成本控制被关闭：配置增加一次性迁移并原子写入，旧配置恢复默认开启；缺失字段按开启处理；「质量优先」预设不再关闭成本控制。
- 生成文件/执行命令时显示实时流式生成状态（转圈 +「正在生成文件/正在生成命令」）：卡片默认折叠，点击哪张只展开哪张查看实时内容，生成结束后原地衔接工具执行卡片。
- 新对话第一条消息发出时立即异步生成标题，不再等整轮回答结束；历史标题增加定稿保护，迟到保存不会覆盖已生成标题。
- 成本控制恢复可关闭：设置页重新提供成本控制总开关及缓存/修剪/重建开关，默认开启；用户显式关闭后重启保留。
- 省钱模式实时状态指示：仅在设置页成本控制区域显示「已开启并生效/部分生效/已关闭/无法读取」，每 30 秒向服务端校验一次。
- 修复成本控制开关显示与后端不一致：修正 checkbox 选择器，页面加载时正确同步开启状态，点击开关也能真正保存并刷新状态行。
- 修复设置中心搜索框：统一绑定输入事件，按关键词实时筛选所有设置分页，无结果显示提示，点击左侧分类会自动清空搜索并回到对应分页。

## 1.4.17

- 成本控制默认开启。
- 设置中心搜索框固定在顶部，左侧导航保留。

## 1.4.16

- 网络中断/超时重试加强：桌面最多 6 次、总上限 12 次，退避 1s→30s；安卓补齐同样的自动重试。

## 1.4.15

- 设置中心恢复左侧导航；按钮恢复原有圆角；保留搜索和 iOS 滑块。

## 1.4.14

- 设置中心：顶部导航、搜索、iOS 风格滑块。
- 图片附件可点击放大；发送后的消息里图片仍可点开。
- 拍照后弹出完成/裁剪/圈画/再拍操作条，编辑后可上传替换。

## 1.4.13

- 设置中心：精简说明、缩小按钮圆角、成本项标注单位、四个成本开关改为滑块。
- 修正总用时格式化：不再出现 5m60s，超过 1 小时显示小时。

## 1.4.12

- 模型请求超时从默认值提高到 30 分钟，长命令/长思考不再因 HTTP 超时中断。

## 1.4.11

- 成本控制保存后从服务端回读配置，避免输入值被旧内存值覆盖回默认数字。

## 1.4.10

- 提示词新增一条：修复/验证成功后立即停止检查，不再重复跑测试或重开同一文件。

## 1.4.9

- 设置中心底部「保存」现在会一起提交成本控制数值；「应用」仍然可用。

## 1.4.8

- 恢复思考框 320px 高度上限。
- 移除输出截断提示；全平台默认输出上限提高到 393216 token。

## 1.4.7

- 全平台移除深度思考长度限制：报告里的 200K 思考文本上限、界面里的 320px 思考框高度上限。

## 1.4.6

- 还原 1.4.5：工具描述 800 字符上限、历史工具输出 8000 字符截断恢复。

## 1.4.5

- 去除工具描述 800 字符上限和前端历史工具输出 8000 字符截断，恢复完整描述与完整输出。

## 1.4.4

- 桌面/Windows：模型因 `max_tokens` 截断时明确提示，不再静默截断。

## 1.4.3

- 省钱模式仍默认开启，但恢复为更不积极的推荐配置：摘要触发 45K、摘要目标 28K、账本触发 60K、预算 2M、空闲压缩 30 分钟。
- 裁剪强度恢复原值：保留最近 8 条完整消息，旧工具输出上限 1600 字符。

## 1.4.2

- 默认开启省钱模式，并把裁剪/压缩调得更积极：保留最近 6 条完整消息、旧工具输出 1200 字符；压缩触发 200K、重建 400K、目标 24K。
- 修复开机自启选“只驻留托盘”仍开窗口：默认改为托盘，配置与 Linux autostart .desktop 同步写入 `--tray`。

## 1.4.1

- 修复工具 schema：保留完整工具说明和参数说明，不再砍成第一句。
- 修正可选参数（read/glob/grep/sh/edit 等）的 required 标记，对齐通用工具定义。
- `read` / `edit` / `shell` / `write` / `patch` 现在带完整用法，模型可以正常选择。

## 1.4.0

- 全部版本号统一升级到 1.4.0。
- 移除工具步骤上限、进度守卫、编码模式及其工具过滤；工具默认允许重复。
- 精简系统提示词，只保留通用基线 + 少量 Aaim 差异规则。
- 重构设置中心：宽屏双栏布局、左侧分类导航、按页显示，移除二级菜单和重复快捷开关。
- 修正对话统计显示：不再把时间线段数误报为“步”，改为显示真实工具调用数与思考段数。
- 修复删除 coding mode 徽标后遗留调用点导致的历史对话无法切换问题。
- `read` / `readFile` 统一支持 png/jpg/webp/gif/bmp 图片，作为图像直接进入下一轮。

## 1.3.5

- AI 可通过 `sh(..., full_output=true)` 临时关闭工具输出截断，用于完整读取大 PPT、大日志；只对当前命令生效，默认仍截断以节省上下文。
- **全平台任务拆解**：多步任务默认先 `planSet` 拆成 3–7 步再执行；桌面/Windows/TSAI-OS/Android 计划面板恢复实时显示，Android 输入框上方任务拆解面板重新启用；CLI 每轮结束自动打印任务清单。
- 界面：思考块和「思考中」占位不再显示计时（秒/分钟），工具耗时和整轮用时保留。
- 修复流式思考计时被累计两次：思考结束事件改为取最大时长而不是相加，
  重复的 end 事件不会再把时长翻倍。
- 0ms 思考也会正常结束，不会留下一直走的“思考中”秒表。
- 桌面、Windows、TSAI-OS、Android 前端同步。

Linux 桌面控制：

- Linux deb 现在**自带 deskwright 实际虚拟屏工具**（约 0.8MB）：
  `deskwright` / `deskwright-headless` / GNOME 扩展 / Aaim 插件都打进 `/opt/aaim/deskwright`，
  首次启动自动把插件复制到 `~/.aaim/plugins/deskwright`，不再依赖 pipx 或用户手工安装。
- 自带工具优先使用包内路径；用户已安装同名插件时不覆盖。
- 增加运行时探测和失败回退：缺 `gnome-shell`/`gdbus`/`dconf`/`gsettings`/`dbus-daemon`/`python3`，
  或虚拟屏启动报错时，下一轮自动恢复旧版真实桌面工具，避免“插件存在但不可用”。

- 默认使用用户安装的 `deskwright` 虚拟屏插件（`~/.aaim/plugins/deskwright`）：
  在不可见的 1280x720 Wayland 屏上启动应用、读控件树、点击、填表、打字和截图，
  不抢真实鼠标/键盘/焦点；模型侧工具名是 `plugin_deskwright_screen_*`。
- 装有该插件时，旧版 `readScreen` / `look` / `tap` / `typeText` / `activateWindow` / `launch`
  默认从工具列表隐藏；设置 → 应用 可切回「旧版真实桌面」。
- 插件不可用或关闭时自动回退旧版工具；Aaim 本体不注册 MCP。

界面：

- 思考过程实时跟随：流式思考块默认展开、计时器跟着走、内容自动滚到底部；
  用户手动上滚后不会被强行拉回。
- 工具参数改成可读的键值卡片（命令、路径、查询、网址等），原始 JSON 收进
  「原始参数」折叠项；工具返回的 JSON 也会自动缩进，不再一行糊在屏幕上。

人民币费用：

- 每轮 `aim_usage` 新增 `turn_cny` / `session_cny`，界面显示「本次对话 ≈¥…」；
  成本面板、`costStats`、CLI `/status` 同步显示人民币估算。
- 支持 DeepSeek、通义千问、Kimi/Moonshot、智谱 GLM、MiniMax、百度、混元、讯飞、零一、
  百川等国内厂商牌价；OpenAI/Claude/Gemini 按 1 USD≈7.2 CNY 折算。
- 按 token 数和公开牌价估算，DeepSeek 使用本地估算的缓存命中前缀；实际账单以厂商为准。

生成质量：

- 新增「质量优先」一键预设：DeepSeek 自动切到 `deepseek-v4-pro`，思考高、
  输出 32K、关闭激进成本压缩；其他厂商只提高思考和输出上限。
- 系统提示新增「准确度与深度」硬要求：事实必须查证、复杂问题给依据/边界/下一步、
  代码改完必须验证；低思考档也不再鼓励省略关键依据。
- DeepSeek 模型列表加入 V4 Pro / V4 Flash Vision；旧的 `deepseek-chat` 保留兼容。

稳定性：

- 启动增加单实例检查：已有 Aaim 在跑时第二个进程直接退出，不再抢 8731 抛 `BindException`。
- Linux 启动器增加内核退出自动重启（最多 5 次退避），GUI 外壳也会在 Java 异常退出后重新拉起。
- 前端每 4 秒探一次 `/health`：内核重启后自动刷新页面，不再长期停在“连不上”。
- deb 升级前会先停掉正在运行的 Aaim，避免覆盖 jar/runtime 时旧 JVM 出现 `ClassNotFoundException`。
- Windows 外壳 `Aaim.exe` 也监控后端：异常退出后自动重启（正常退出码 0 不重启），
  WebView 页面检测到后端恢复后自动刷新。
- 修复 Linux 外壳在系统主题切换（含手动切 Yaru 深色）时卡死：
  `gtk-application-prefer-dark-theme` 的 notify 回调里又设置同一属性，
  GTK 会再次发 notify，形成无限递归，主线程 100% 占满并弹「Aaim 无响应」。
  现在主题监听合并到 180ms 执行、加 re-entry 保护，并用 `Gio.Settings`
  直接读 `color-scheme`，不再在 GTK 主循环里同步起 `gsettings` 子进程。

界面：

- 修复切换历史对话后没有落到最新消息、必须手动点「回到底部」：
  `scroll-behavior: smooth` 会在大段历史渲染时停在半路。程序化到底改为瞬时滚动，
  并在渲染完成后下一帧、再下一帧和 120ms 后各钉一次底部。
- 修复「回到底部」按钮和输入框重叠：按钮底部按 `#inputBar` 的实际高度动态计算
  （附件/排队/多行输入变高时同步抬高）。
- 修复开启「思考过程/操作过程：展开」后「完成后折叠」失效：
  `turn-log` 现在始终默认收起，展开设置只作用于里面的步骤。
- 修复内核重启/流式连接假死后思考、工具、总耗时一直走：
  `/health` 连续 5 秒不可达时中止死请求并清理秒表；流式 60 秒收不到任何数据
  （心跳也断了）自动超时停止，不再让 `generating` 永远为 true。
- 修复历史/崩溃恢复里的思考块用陈旧 `t0` 现算时间，出现「思考 · 540m」这类
  跨夜假时长：历史思考一律标记结束，没有 `ms` 就不显示时长。
- 移除「每 N 步折叠」：菜单不再显示，`fold_every` 默认 0，步骤不再按 N 合并；
  「完成后折叠」保留。

工具：

- 取消 `readFile` 的读取上限：文本不再截断到 60K；回灌给模型的工具结果和前端
  工具卡片也不再对 `readFile` 做 2K/4K 截断。其他工具仍保留上下文保护。
  大文件会完整进入上下文，读超大文件时请自行注意 token 消耗。

对话防丢：

- 服务端在每轮生成时把「用户消息 + 已生成正文」写到 `~/.aaim/drafts/<id>.json`，
  每 1~2 秒 fsync 一次；电脑崩溃/进程被杀后，下次启动自动并回 `history.json`。
- `history.json` 改为临时文件 fsync + 原子替换；前端和 CLI 在 `/api/chat` 里携带
  会话 id/title，崩溃恢复能准确归到原会话。
- 正常结束会等前端保存完整版本；前端已保存时只删草稿，不重复重写历史。

Windows：

- 修复切到隐藏桌面/虚拟桌面后用户退不出：`hiddenShow` 最多 3 分钟自动切回，
  进程退出前也会先 `hiddenHide`；提示词要求扫码前告诉用户退出方式，完成后立刻切回。

- 桌面控制默认接入 **Cua Driver**（`cuaStatus` / `cuaListTools` / `cuaCall` /
  `cuaSnapshot`），后台操作、不抢焦点；截图会随下一轮发给模型。
- 旧版隐藏桌面 / UIA / 前台兜底工具默认关闭，可在 设置 → 应用 开启。
- 设置 → 应用 新增 Cua Driver 开关、旧版工具开关和「检测 Cua Driver」。
- Aaim 不接入 MCP；CUA 只通过 `cua-driver status/list-tools/call` CLI 调用。

## 1.3.4

- 修复 `aim_usage` JSON 泄漏到正文：流式最后一块文字没有换行时，
  统计事件会粘成 `…文字{"aim_usage":…}`。现在先补正文换行，再发 usage。
- 桌面、Windows、TSAI-OS 同步修复。

## 1.3.3

- 电脑版默认开启流式输出（可设置关闭）；接口不支持时自动退回同步。
- 桌面流式思考补上 `stream:true` 增量标记，避免前端把逐 token 思考拼成一行一段。
- 与 Android 对齐：启用 `returnThinking(true)`，思考内容边生成边显示。
- 设置 → 模型新增「流式输出」开关。

## 1.3.2

- 修复长期记忆不自动载入新对话：不再只注入 memory.md 最前面的 4000 字，
  改为从最新条目往前取，保证新记忆一定进入新会话。
- 长期记忆写入限长：每条最多 240 字、最多 120 条 / 12K 字，自动去重并保留最新；
  写入前备份 memory.md.bak。
- remember 工具和系统提示增加记忆规则：只记稳定偏好/环境事实，每次 1 条、≤80 字，
  不记临时任务、命令输出、文件全文或整段回答。
- 自动记忆摘要最多 5 条、每条 ≤80 字。
- Android 1.0.27 同步记忆压缩、最近条目注入和 remember 限长。

## 1.3.1

- 修复桌面任务清单不显示：`pollPlan` 改用与 `/api/chat` 相同的 `chatSid(convId)`，
  不再使用页面实例 id `AAIM_UI_SESSION`。
- Android 1.0.26：新增本地插件页（HTTP 工具、UI 扩展、启停/删除/示例/zip URL 安装）；
  插件指令可追加到系统提示；桌面 Web 界面同步插件 API。
- 插件安装文案区分文件夹与 Android zip 地址。

## 1.3.0

- 插件 UI 深度定制：
  - `ui.slot` 可挂到侧栏、顶栏、聊天区、输入区、设置区或任意选择器；
  - `ui.theme` / `ui.theme_dark` 支持背景、主色、按钮、文字、圆角、字体、玻璃变量；
  - `AaimPlugins` 新增 `theme`、`setCSSVars`、`setBackground`、`injectCSS`、`addButton`、`mount`、`query`、`html`。
- 新增 `docs/PLUGIN-UI.md`，包含主题、布局、按钮和 DOM 修改示例。
- 插件 UI 安装/启用后自动加载，支持 slot 和主题。

## 1.2.6

- 完善 `.deb`、npm 和 Windows 打包说明。
- Debian 包补充安装位置、依赖策略、升级/卸载和用户数据说明。
- npm 安装器修复随包 deb 版本硬编码，改为按 `package.json` 版本查找。
- npm 包许可证统一为 GPL-3.0-or-later，并附带 LICENSE。
- 根 README、Windows 打包说明同步当前功能与版本。

## 1.2.5

- 插件可以修改 Agent 行为：
  - `agent.instructions` 注入系统指令；
  - `before_turn` 每轮钩子，可返回 `system_append`；
  - `after_turn` 回答结束钩子，用于通知/记录等副作用。
- 插件可以修改界面：
  - `ui.css` / `ui.js` / `ui.html`；
  - 自动注入 `#pluginMounts`；
  - `window.AaimPlugins` 提供事件、API、toast、mount。
- 插件安装/启用后自动加载 UI；插件列表显示缺失资产错误。
- 插件工具继续支持 stdin JSON → stdout 文本、超时和停止。

## 1.2.0

- 新增本地插件系统：
  - `~/.aaim/plugins/<插件名>/plugin.json`；
  - 插件工具自动进入模型工具清单；
  - 设置 → 插件：安装、启用/停用、删除、重新加载、打开目录、示例。
- 新增 AI 工具 `reloadPlugins()`。

## 1.1.9

- 桌面版恢复显示任务清单（执行计划面板）。
- 任务清单重新轮询 `/api/plan` 并渲染。

## 1.1.8

- 新增 API 额度查询：`/api/quota`、设置页按钮、AI 工具 `apiQuota`。
- 支持 DeepSeek / Moonshot / OpenRouter 等常见余额接口。
- 成本控制默认关闭；摘要触发 45K → 目标 28K，账本触发 120K（账本 > 摘要）。
- AI 可通过 `costStats()` / `tuneCostControl()` 调整成本参数。
- 删除会话预算硬停止：预算只统计，不阻断发送、不中途切断回答。

## 1.1.6

- 会话预算达到上限后不再停止发送。
- 设置页成本说明改为“仅统计，不阻断发送”。

## 1.1.5

- 生命周期设置补充标题和含义说明。
- 用户消息操作按钮颜色和可见性调整。
- 执行计划面板在桌面/Android 隐藏（1.1.9 在桌面恢复）。
