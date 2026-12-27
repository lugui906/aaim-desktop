# 测试（中文 | [English](TESTING.en.md)）

## 核心自测（零外部依赖，离线可跑）
```bash
./gradlew selfTest --offline
# 或
./gradlew check --offline
```
`src/test/kotlin/aaim/CoreTests.kt` 覆盖：
- `HistoryThinner` 纪元封存、确定性与新增轮次时的前缀缓存不变性
- `Pricing` DeepSeek 官方峰谷价、节假日与缓存命中费用
- `ContextCompress` 工具输出落盘与界面预览上限
- `Config` 默认值与美元/汇率配置

## 前端语法与资源
```bash
node --check src/main/resources/web/app.js
node --check src/main/resources/web/i18n.js
node tools/test-i18n.js
python3 tools/check-web-assets.py  # 如有
```

## 端到端手工检查
1. `VERSION=1.4.xx FORCE_SAME_VERSION=1 ./packaging/package-deb.sh` 后 `sudo dpkg -i dist/aaim_*.deb`。
2. `/opt/aaim/aaim --install-service`，访问 `http://127.0.0.1:8731/health` 应为 `ok`。
3. 检查 `/api/config`、`/api/heartbeat`、`/api/costlab`、`/api/tasks/interrupted` 返回正常。
