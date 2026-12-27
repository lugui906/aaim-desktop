# 模块边界（桌面版）

## 分层
| 层 | 模块 | 职责 | 允许依赖 |
|---|---|---|---|
| 入口 | `MainKt`, `UserService`, `aaim-tray.py` | 启动参数、systemd 服务接管、托盘 | `Server`, `Config` |
| 传输 | `Server.kt` | Ktor HTTP/WS API、静态 Web 资源、历史草稿保存与恢复 | `Agent`, `Store`, `Heartbeat`, `Channels`, `Automation`, `Transcripts`, `CostLab` |
| Agent 核心 | `Agent.kt` | 模型调用、工具循环、流式输出、历史重建、缓存前缀与 usage 统计 | `Tools`, `ContextCompress`, `HistoryThinner`, `Pricing`, `CostLab`, `TaskMarker`, `Config` |
| 工具层 | `Tools.kt`, `ToolArgs.kt`, `Mcp.kt` | 工具声明/参数校验与执行、DeepSeek Search API（文本/图片搜索）、stdio MCP 客户端 | `Config`, `ContextCompress`, `TaskMarker`；**不得直接依赖 `Server`/`Agent`** |
| 存储 | `Store.kt`, `Transcripts.kt` | 会话文件 + 索引、收藏、日程、草稿崩溃恢复、转录搜索 | 纯数据层；不依赖 HTTP / Agent |
| 上下文 | `ContextCompress.kt`, `HistoryThinner.kt` | 发送侧工具输出落盘/预览、历史渐进精简、摘要 | 纯函数/数据；不发起模型请求 |
| 定价 | `Pricing.kt`, `CostLab.kt` | 官方峰谷价、缓存命中计费、token/费用统计 | 纯计算；不依赖网络 |
| 自动化 | `Automation.kt`, `AutomationSelf.kt`, `Heartbeat.kt`, `Scheduler.kt` | 常驻任务、心跳巡检、主动节奏与投递 | `Agent.runTurn`, `Store`, `Channels`, `TaskMarker` |
| 通道 | `Channels.kt`, `SystemNotify.kt` | Telegram / 微信 / Webhook / 系统通知 | `Automation`, `Store` |
| 前端 | `src/main/resources/web/*` | Web GUI、设置中心、用量胶囊、i18n | 仅通过 `/api/*` 与后端通信 |

## 关键约束
1. **发送侧优化**：默认工具全部开启；裁剪只作用于发往模型的副本与界面预览。
2. **前缀缓存**：历史消息逐字稳定；`HistoryThinner` 按纪元封存（FULL → COMPACT → DROP），不按轮数滑动改写。
3. **read 完整性**：`read`/`readFile` 不限制行数，完整发给模型；界面只展示预览 + 完整输出文件路径。
4. **任务状态协议**：`TaskMarker` 在每轮用户消息尾注入 `AIM_TASK_DONE` / `AIM_TASK_PENDING` 约定；心跳通过 `/api/tasks/interrupted` 定位中断任务。
5. **数据落盘**：`~/.aaim/history/{index.json,sessions,archive}`、`~/.aaim/tool-output/`、`~/.aaim/drafts/`；所有写操作原子 + fsync。
