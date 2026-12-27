# Module boundaries (Desktop)

| Layer | Modules | Responsibility | May depend on |
|---|---|---|---|
| Entry | `MainKt`, `UserService`, `aaim-tray.py` | CLI flags, systemd service handoff, tray | `Server`, `Config` |
| Transport | `Server.kt` | Ktor HTTP/WS API, static Web GUI, draft recovery | `Agent`, `Store`, `Heartbeat`, `Channels`, `Automation`, `Transcripts`, `CostLab` |
| Agent core | `Agent.kt` | Model calls, tool loop, streaming, usage/cache accounting | `Tools`, `ContextCompress`, `HistoryThinner`, `Pricing`, `CostLab`, `TaskMarker`, `Config` |
| Tools | `Tools.kt`, `ToolArgs.kt`, `Mcp.kt` | Tool specs, argument repair, DeepSeek Search API (text & image search), stdio MCP client | `Config`, `ContextCompress`, `TaskMarker`; **never `Server`/`Agent`** |
| Storage | `Store.kt`, `Transcripts.kt` | Session files + index, favorites, schedules, crash drafts, search | Pure data; no HTTP / Agent |
| Context | `ContextCompress.kt`, `HistoryThinner.kt` | Send-side tool output spooling, epoch-based thinning, summaries | Pure functions; no model calls |
| Pricing | `Pricing.kt`, `CostLab.kt` | Official peak/off-peak rates, cached-token accounting | Pure computation |
| Automation | `Automation.kt`, `AutomationSelf.kt`, `Heartbeat.kt`, `Scheduler.kt` | Persistent jobs, heartbeat, pacing/delivery | `Agent.runTurn`, `Store`, `Channels`, `TaskMarker` |
| Channels | `Channels.kt`, `SystemNotify.kt` | Telegram / WeChat / Webhook / OS notifications | `Automation`, `Store` |
| Web GUI | `src/main/resources/web/*` | Settings, usage chips, i18n | `/api/*` only |

## Invariants
1. Send-side optimization only; all tools remain default-on.
2. Prefix cache stability: `HistoryThinner` seals fixed epochs (FULL → COMPACT → DROP) instead of sliding per turn.
3. `read`/`readFile` always send complete content to the model; UI shows preview + full-output path.
4. `TaskMarker` injects the `AIM_TASK_DONE` / `AIM_TASK_PENDING` contract per turn; heartbeat discovers interrupted tasks via `/api/tasks/interrupted`.
5. Atomic fsync writes under `~/.aaim/`.
