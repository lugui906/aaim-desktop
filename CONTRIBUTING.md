# 贡献指南（中文 | [English](CONTRIBUTING.en.md)）

感谢参与 Aaim！ Copyright (C) 2026 TS Soft · BSSN AI编程社，项目以 GPL-3.0 发布。

## 行为准则
- 尊重其他贡献者，聚焦可复现的事实与最小改动。
- 不要提交 API Key、账号密码、个人会话历史等隐私数据。

## 开发环境
- 桌面版：JDK 17+、Gradle（项目内 `gradlew` 或本机 toolchain）、Python 3.11+（Office 依赖）。
- 安卓版：Android SDK / JDK 17+，设备调试可用 `adb`。

## 分支与提交
- `main` 为可发布分支；每次发布打 annotated tag `v<版本号>`（安卓 `android-v<版本号>`），方便回滚。
- 提交信息格式：`release: Aaim <版本> — <说明>` 或 `fix/feat/docs: <说明>`。
- 自动同步脚本会按 `CHANGELOG.md` 顶部版本号打标签；请勿直接改写已推送的标签。

## 开发流程
1. 先开 Issue 描述问题/提案（使用 `.github/ISSUE_TEMPLATE` 模板），避免重复工作。
2. 小步改动，保持模块边界（见 [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)）。
3. 运行测试：
   - 桌面：`./gradlew selfTest --offline`（或 `./gradlew check`）；前端 `node --check src/main/resources/web/app.js`。
   - 安卓：`./gradlew test`（21 组 JVM 单元测试）。
4. 更新 `CHANGELOG.md` 顶部条目；如变更版本号，同时更新 `VERSION`。
5. 提交并推送，或等待本机自动同步（每 2 分钟，20 秒编辑防抖）。

## 成本与隐私红线
- 所有 token/费用优化必须在「发送侧」完成；不得默认隐藏工具。
- 系统提示保持不动；提示优化仅通过工具描述 / 工具说明书进行。
- `read` / `readFile` 发给模型的内容必须完整；历史精简要满足前缀缓存稳定（见 `HistoryThinner`）。

## 许可证
提交即表示同意你的贡献以 GPL-3.0 与本项目一同发布。
