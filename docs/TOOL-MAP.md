# 工具地图（TOOL-MAP）

工具总数：**128**（按 `src/main/kotlin/aaim/Tools.kt` 中带 `@Tool` 注解的方法数统计）

| 工具名 | 说明 | 参数 |
| --- | --- | --- |
| `activateWindow` | （GUI 模式）把窗口激活到前台。 | title |
| `activeWindow` | （GUI 模式）当前活动窗口标题。 | — |
| `allowUserDesktop` | （后台策略）仅当用户明确要求查看/操作他自己的桌面时调用；调用后前台 GUI 工具（readScreen/look/activateWindow/tap 等）… | reason |
| `apiQuota` | 查询当前 API Key 的余额 / 额度。 | — |
| `appendFile` | 在文本文件末尾追加内容（文件不存在则新建）。 | path, content |
| `askAgent` | 给已存在的子 agent 追加任务（保留它之前的上下文），返回回复。 | name, message |
| `automationAdd` | （自动化）创建持久化自动化任务：到条件时后端直接跑一个 Agent 回合（不依赖浏览器），结果可投递到 Telegram/Webhook，并写入运行历史和 t… | title, trigger, when, task, deliver, retries, session |
| `automationList` | （自动化）列出所有自动化任务（含状态和最近一次运行结果）。 | — |
| `automationRemove` | （自动化）删除一个自动化任务，id 从 automationList 里看。 | id |
| `automationRuns` | （自动化）查看最近的自动化运行记录（jobId 留空看全部），返回状态/耗时/摘要。 | jobId, limit |
| `automationSelf` | （自动化任务内）只对当前自动化/心跳任务生效（自作用域）：action=scratch_get 读取本任务私有 scratch（可传 offset/maxCh… | action, content, expectedRevision, clear, outcome, summary, in, offset, maxChars |
| `betterChat` | （内置研究问答）纯知识问答、图片理解、文档问答优先调用。 | question, context, deepThink, images, documents |
| `browserClick` | （浏览器）在当前无头 Edge 页面按可见文字点击链接或按钮（比如新闻标题）。 | text |
| `browserClose` | （浏览器）关闭无头 Edge，释放进程和调试端口。 | — |
| `browserEval` | （浏览器）在当前无头 Edge 页面执行一段 JS，返回结果。 | js |
| `browserOpen` | （浏览器）用无头 Edge 打开网址，返回标题和正文。 | url |
| `browserScreenshot` | （浏览器）截取当前无头 Edge 页面。 | — |
| `browserText` | （浏览器）读取当前无头 Edge 页面的标题、地址和正文。 | — |
| `browserType` | （浏览器）在当前无头 Edge 页面按 CSS 选择器填写输入框。 | selector, text |
| `clickElement` | （GUI 模式）按编号点击（编号来自最近一次 readScreen()，例如 e12 / ref_12 / ref_t3）。 | id |
| `clipboardGet` | 读取系统剪贴板。 | — |
| `clipboardSet` | 设置系统剪贴板。 | text |
| `closeAgent` | 结束一个子 agent 并释放名额。 | name |
| `conversationCreate` | （对话）创建新对话。 | title, first_message, kind, target, role, notify |
| `conversationList` | （对话）查看历史对话概要：涵盖本机历史对话和微信/Telegram/心跳/自动化会话。 | keyword, limit |
| `conversationSend` | （对话）给某个对话发消息。 | id, text, role, run_agent, notify |
| `conversationSummary` | （对话）查看某个对话的概要（最近几条消息）。 | id, limit |
| `copyFile` | 复制文件或目录（overwrite=false 时目标已存在会报错，避免误覆盖）。 | from, to, overwrite |
| `costStats` | 查看成本控制参数和本会话用量。 | — |
| `deleteFile` | 删除文件或目录（文件编码/普通任务）。 | path, recursive |
| `designWithChat` | 设计交接（内部步骤，不对用户分阶段）：Agent 只收集客观事实（用户原话目标、技术栈、目录、已有组件、硬约束），不提交自己的设计创意；Chat 独立输出完整… | goal, basic_info, constraints |
| `disableGuiTools` | 关闭 GUI 工具，回到纯命令行/文件模式。 | — |
| `disableTool` | 一次性关闭多个工具，names 用逗号/空格/换行分隔；管理工具不能关闭。 | names |
| `doubleClick` | （GUI 模式）双击 (x,y)。 | x, y |
| `edit` | 精确替换文件内容（OpenCode 兼容别名，等同 editFile）。 | path, old_string, new_string, replace_all |
| `editFile` | 精确替换文件内容。 | path, old_string, new_string, replace_all |
| `enableGuiTools` | 需要操作界面时调用，开启 GUI 工具。 | — |
| `enableTool` | 一次性开启多个工具，names 用逗号/空格/换行分隔。 | names |
| `fetchUrl` | 抓取网页正文（会去掉脚本/标签，返回纯文本）。 | url, timeout_sec |
| `glob` | 按 glob 模式查找文件。 | pattern, path, hidden, limit |
| `grep` | 按正则或字面量搜索文件内容。 | pattern, path, include, literal, case_sensitive, limit |
| `heartbeatSet` | （心跳）调整 OpenClaw 风格心跳任务（心跳巡检）：只传要改的字段，未传的保持不变。 | enabled, intervalSec, prompt, deliver, session, deliveryMode, webhookUrl, scratch, scratchRevision, clearScratch, skipIfScratchEmpty, idleOnly, activeHoursStart, activeHoursEnd, activeHoursTimezone, clearActiveHours, pacingMin, pacingMax, clearPacing, runNow |
| `heartbeatStatus` | （心跳）查看心跳任务状态：开关、间隔、投递、scratch 内容与 revision、活跃时段、idleOnly、pacing、上次结果。 | — |
| `hiddenAdopt` | （隐藏桌面）单实例应用（QQ/微信/中国移动云盘等）在隐藏桌面开不出新窗口时，用它接管用户桌面上已在运行的窗口：压到最底层、不抢焦点，之后 hiddenSho… | exe, title, hwnd |
| `hiddenBringToFront` | （最后手段）隐藏桌面和用户桌面底层都失败时，把接管的窗口提到前台（会抢焦点、占用你的桌面）。 | — |
| `hiddenClick` | （隐藏桌面）按 hiddenShot 图像坐标点击隐藏桌面里的位置。 | x, y |
| `hiddenClickText` | （隐藏桌面）OCR 兜底：按屏幕上的文字定位并点击（适合没有 UIA/标准控件的自绘界面）。 | text |
| `hiddenDoubleClick` | （隐藏桌面）按 hiddenShot 图像坐标双击。 | x, y |
| `hiddenDump` | （隐藏桌面）列出窗口的 UIA 控件树（类型/名称/AutomationId）。 | depth |
| `hiddenFallback` | （隐藏桌面）渲染空白时自动降级：换 bitblt → 隐藏桌面重启(关GPU) → 落用户桌面底层(不抢焦点)。 | — |
| `hiddenFileDialog` | （隐藏桌面）文件选择/保存对话框：把路径填进当前弹出的“打开/选择/保存”对话框并确认。 | path |
| `hiddenFindText` | （隐藏桌面）OCR 兜底：只列出匹配文字的位置，不点击。 | text |
| `hiddenHide` | （隐藏桌面）从「提到前台」切回用户原来的桌面。 | — |
| `hiddenInvoke` | （隐藏桌面）按 AutomationId 或控件名触发控件（UIA Invoke）。 | automationId, name |
| `hiddenKey` | （隐藏桌面）发送按键/语义组合键：ctrl+c / ctrl+v / ctrl+a / enter / tab / esc；ctrl+s/o/n/p/f/h … | combo |
| `hiddenMenu` | （隐藏桌面）展开菜单并列出条目（如 File/Edit/文件）。 | name |
| `hiddenRestart` | （隐藏桌面）重启当前目标；Chromium/Electron 会自动加 --disable-gpu 等参数，解决隐藏桌面白屏。 | gpuOff |
| `hiddenRestartApp` | （隐藏桌面）应用收在托盘/挂死、hiddenAdopt 只找到浮窗时用它：杀掉该 exe 的所有旧进程并重新启动，窗口在用户桌面底层起来，不抢焦点。 | exe, args |
| `hiddenShot` | （隐藏桌面）截取隐藏桌面，图像随下一轮发给你；点击坐标按这张图来。 | — |
| `hiddenShow` | （隐藏桌面）仅在必须让用户亲自操作时（扫码/验证码/确认框）把隐藏桌面切到前台；用户完成后立刻 hiddenHide。 | — |
| `hiddenStart` | （隐藏桌面）**只有确认没有 CLI/API/文件接口、必须走 GUI 时**才用：在 Windows 隔离桌面启动程序（默认 notepad.exe），不占… | exe, args |
| `hiddenStop` | （隐藏桌面）关闭隐藏桌面和目标程序。 | — |
| `hiddenType` | （隐藏桌面）向隐藏桌面当前编辑框输入文字（WM_CHAR，不抢焦点）。 | text |
| `hiddenWindows` | （隐藏桌面）列出隐藏桌面里的窗口。 | — |
| `imageSearch` | DeepSeek 图片搜索（Search API，支持以文搜图与以图搜图，计费与文本搜索一致）。 | mode, query, image_path, image_url, region, count, timeout_sec |
| `key` | （GUI 模式）发送按键组合，例如 'ctrl+s'。 | combo |
| `launch` | 启动一个程序或打开 URL/文件（shell 命令 / 路径）。 | cmd |
| `listAgents` | 列出当前所有子 agent（名字、角色、深度、轮次、是否有未读消息）。 | — |
| `listDir` | 列目录。 | path |
| `listTools` | 列出全部工具及开/关状态。 | — |
| `listWindows` | （GUI 模式）列出当前打开的窗口标题；默认不要用。 | — |
| `look` | （GUI 模式）看一眼当前屏幕：截图 + OCR，并把识别到的目标画上 [eN] 编号，图像随下一轮发给你。 | — |
| `mcpAdd` | （资源）新增或更新一个 MCP 服务器配置（name + command + args）。 | name, command, args |
| `mcpList` | （资源）列出已保存的 MCP 服务器配置及连接/工具状态。 | — |
| `mcpRefresh` | （MCP）重新连接所有已启用的 MCP 服务器，返回发现到的工具列表和错误信息。 | — |
| `mcpRemove` | （资源）删除一个 MCP 服务器配置。 | name |
| `minimizeSelf` | （GUI 模式）最小化 Aaim 自己的窗口，避免全屏挡住目标应用；操作完用 restoreSelf 恢复。 | — |
| `mousePos` | （GUI 模式）当前鼠标坐标。 | — |
| `moveMouse` | （GUI 模式）移动鼠标到 (x,y)。 | x, y |
| `nameConversation` | 给当前会话起一个 2–10 字的标题。 | title |
| `openArtifact` | 打开产物文件。 | path |
| `parallelSh` | 并行执行多条互相独立的 shell 命令：一次调用并发跑完，按输入顺序返回每条的 exit 与输出。 | commands, timeout_sec, max_parallel, full_output |
| `pasteText` | 粘贴一段文字到当前焦点（走剪贴板，支持中文）。 | text |
| `patch` | 应用多文件补丁。 | patch_text |
| `planClear` | （任务拆解）清空当前任务拆解（任务结束或换话题时）。 | — |
| `planSet` | （任务拆解，可选）把目标拆成 3–7 步，steps 用换行分隔。 | title, steps |
| `planStatus` | （任务拆解）查看当前任务拆解和完成情况。 | — |
| `planUpdate` | （任务拆解）更新某一步。 | index, status, note |
| `read` | 读文件（不限制行数；建议按需传 offset/limit 分段读取，例如 offset=1 limit=60，避免一次把大文件全塞进上下文）。 | path, offset, limit |
| `readAllA11y` | （GUI 模式）整个桌面的控件树，较慢（10–30 秒）。 | app, max_chars |
| `readFile` | 读文件（不限制行数；建议按需传 offset/limit 分段读取，例如 offset=1 limit=60，避免一次把大文件全塞进上下文）。 | path, offset, limit |
| `readScreen` | （GUI 模式）读取当前活动窗口（Linux 有 tine 时走 tine tree/OCR，否则 AT-SPI；Windows 走 UIAutomation… | — |
| `recall` | 查看最近的长期记忆。 | — |
| `reloadPlugins` | 重新扫描 ~/.aaim/plugins，安装/修改插件后调用；返回当前插件和工具数量。 | — |
| `remember` | 保存一条长期记忆。 | text |
| `renameFile` | 重命名或移动文件/目录（目标已存在会覆盖；跨分区自动复制后删除）。 | from, to |
| `restoreSelf` | （GUI 模式）恢复 Aaim 自己的窗口。 | — |
| `rightClick` | （GUI 模式）右键点击 (x,y)。 | x, y |
| `screenSize` | （GUI 模式）屏幕分辨率（宽 高）。 | — |
| `screenshot` | （GUI 模式）截屏并送给视觉模型。 | — |
| `screenshotOcr` | （GUI 模式）截屏后做 OCR，返回屏幕上的文字（带大致位置）。 | lang |
| `scroll` | （GUI 模式）滚动（正数向上，负数向下）。 | amount |
| `sh` | 执行 shell 命令，返回 exit code + stdout/stderr。 | cmd, timeout_sec, full_output, workdir, background |
| `shell` | 执行 shell 命令（OpenCode 兼容别名，等同 sh）。 | cmd, timeout_sec, full_output, workdir, background |
| `skillInstall` | （资源）安装一个本地 Skill 文件夹（必须包含 SKILL.md）。 | path |
| `skillList` | （资源）列出本机已安装的 Skill（技能）和它们的用途。 | — |
| `skillRemove` | （资源）删除一个已安装 Skill。 | name |
| `spawnAgent` | 单发子 agent 已停用：调用只会返回错误提示且任务不中断。 | name, role, task |
| `spawnAgents` | 一次同时派出至少 2 个子 agent 并行执行，全部完成后汇总返回。 | agents |
| `storeDump` | （商店应用）列出 UIA 控件树（类型/名称/AutomationId），用来找要操作的按钮。 | depth |
| `storeHide` | （商店应用）把商店应用窗口压回最底层。 | — |
| `storeInvoke` | （商店应用）按 AutomationId 或控件名触发控件（UIAutomation Invoke，不依赖焦点）。 | automationId, name, stateId |
| `storeShot` | （商店应用）截取商店应用窗口，图像随下一轮发给你。 | — |
| `storeShow` | （商店应用）仅在必须让用户亲自操作时（扫码/验证码/确认）把窗口提到最前；用户完成后立刻 storeHide。 | — |
| `storeStart` | （商店应用）后台启动 UWP/MSIX 应用（AppID 形如 Microsoft.WindowsCalculator_8wekyb3d8bbwe!App）。 | aumid |
| `storeState` | （商店应用）读取状态元素文本，例如计算器的 CalculatorResults。 | id |
| `storeStop` | （商店应用）关闭商店应用窗口。 | — |
| `suggestNext` | 任务完成后，如果存在不需要用户补充信息的明确下一步，给用户加一个一键发送按钮。 | label, message |
| `systemNotify` | （通知）发送系统通知（Linux notify-send/DBus、Windows Toast、macOS 通知中心）。 | title, text |
| `tap` | （GUI 模式）在屏幕坐标 (x,y) 点击左键。 | x, y |
| `transcriptRead` | （记忆/转录）读取某个 transcript id 的完整转录内容（最近 2000 行）。 | id |
| `transcriptSearch` | （记忆/转录）搜索历史：按 run 保存的会话转录（transcript）、长期记忆 memory.md、历史会话文件。 | query, limit |
| `tuneCostControl` | 调整成本控制参数。 | enabled, cache, prune, reconstruct, compress_tokens, compress_target_tokens, reconstruct_tokens, budget, idle_minutes, sub_budget, reason |
| `typeText` | （GUI 模式）输入文字（当前焦点窗口）。 | text |
| `wakeLater` | 给未来的自己排一次任务，条件满足时自动跑一轮。 | title, trigger, when, task |
| `webSearch` | 搜索网页，返回标题/网址/摘要。 | query, limit, timeout_sec |
| `write` | 写入/覆盖完整文件（OpenCode 兼容别名，等同 writeFile）。 | path, content |
| `writeFile` | 写文本文件（覆盖）。 | path, content |

## 可并行工具

来自 `src/main/kotlin/aaim/Agent.kt` 的 `parallelToolSafe` 集合（共 13 个）：

- `read`
- `readFile`
- `glob`
- `grep`
- `listDir`
- `fetchUrl`
- `webSearch`
- `imageSearch`
- `listWindows`
- `activeWindow`
- `planStatus`
- `recall`
- `costStats`
