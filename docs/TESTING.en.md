# Testing (English | [中文](TESTING.md))

## Core self-tests (no external test deps, works offline)
```bash
./gradlew selfTest --offline
# or: ./gradlew check --offline
```
`src/test/kotlin/aaim/CoreTests.kt` covers `HistoryThinner` epoch sealing & prefix-cache stability, official `Pricing` rates, `ContextCompress` spooling/preview, and `Config` defaults / USD conversion.

## Web assets
```bash
node --check src/main/resources/web/app.js
node --check src/main/resources/web/i18n.js
```

## Manual smoke test
Build the deb, install, run `/opt/aaim/aaim --install-service`, then verify `/health`, `/api/config`, `/api/heartbeat`, `/api/costlab`, `/api/tasks/interrupted`.
