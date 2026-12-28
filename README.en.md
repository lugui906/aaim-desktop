# Aaim (English | [中文](README.md))

**Aaim is a local-first desktop AI agent.** It connects an LLM's tool-calling capability to your computer: shell commands, file read/write, web fetching, Office documents, screen observation/control, plus plugins, MCP, skills, and persistent automation.

All configuration, history, and memory stay on your machine under `~/.aaim`; requests go only to the model endpoint you configure.

- **Stack**: Kotlin + Ktor backend, local Web GUI (WebKitGTK native window on Linux)
- **Platforms**: Linux (`.deb` with bundled JRE + Office Python deps), Windows (MSI)
- **Changelog**: [`CHANGELOG.md`](CHANGELOG.md) · **Version**: see [`VERSION`](VERSION)

| Capability | Notes |
|---|---|
| Agent core | Tool loop, streaming, thinking, no fixed step cap, stop anytime |
| Shell & files | `sh` / `parallelSh` with per-call `full_output=true` for unlimited output; `read`/`readFile` send complete content to the model with optional `offset`/`limit` |
| Image search | DeepSeek Search API text-to-image / image-to-image with optional query and region crop, same price as text search |
| Context & cost | Prefix-cache-friendly epoch thinning (`HistoryThinner`), official DeepSeek peak/off-peak pricing, CNY/USD display with configurable exchange rate |
| Automation & heartbeat | Persistent jobs, OpenClaw-style heartbeat, `AIM_TASK_DONE` / `AIM_TASK_PENDING` markers to detect interrupted tasks via `/api/tasks/interrupted` |
| Channels & MCP | Telegram / WeChat / Webhook / OS notifications, real stdio MCP client |
| Extensibility | Plugins, skills, local Web GUI |

## Quick start
1. Download the `.deb` (Linux) or MSI (Windows) and install; bundled runtimes included.
2. Open the GUI, go to **Settings → API & Keys**, enter `base_url`, `api_key`, and `model`.
3. Run `aaim --install-service` on Linux to enable the background systemd service (`aaim.service`, port 8731).

## Documentation
- [Tool map](docs/TOOL-MAP.md) · [Contributing](CONTRIBUTING.en.md) · [中文](CONTRIBUTING.md)
- [Module boundaries](docs/ARCHITECTURE.en.md) · [中文](docs/ARCHITECTURE.md)
- [Testing](docs/TESTING.en.md) · [中文](docs/TESTING.md)
- [Plugin UI](docs/PLUGIN-UI.md) · [Scenarios](docs/SCENARIOS.md)

## Privacy & data
`~/.aaim/` contains `config.json`, `history/{index.json,sessions,archive}`, `tool-output/`, `drafts/`, `transcripts/`, `automation/`. Nothing is uploaded except requests to your chosen model API and optional channel webhooks.

## License & copyright
Copyright (C) 2026 **TS Soft · BSSN AI Programming Club**.
Licensed under [GNU GPL v3.0](LICENSE) (GPL-3.0-only). See [`NOTICE`](NOTICE).
