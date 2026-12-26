# Better-chat

纯对话问答子模型，Aaim 插件。

它不是能操作电脑的 agent：没有文件、桌面、命令、浏览器或工具调用能力。  
主 agent 负责判断何时调用；Better-chat 只接收问题和上下文，返回一段文字答案。

Aaim 里实际暴露的工具名：

```text
plugin_better_chat_better_chat
```

## 安装

```text
%USERPROFILE%\.aaim\plugins\better_chat      Windows
~/.aaim/plugins/better_chat                  Linux/macOS
```

当前工作区已安装到 `~/.aaim/plugins/better_chat`。

重新加载：设置 → 插件 → 重新加载，或让 AI 调用 `reloadPlugins()`。

## 什么时候用

主 agent 应在这些情况调用：

- 所有不需要本机操作的知识问答（包括自认为知道的）
- 事实核查、概念解释、方案对比
- 代码分析/审查，但不需要在本机执行
- 长材料理解与总结
- 需要“先给结论、标不确定性、别编造”的回答
- 需要最新网页信息时，由主 agent 传 `web_search=true`
- 需要更难推理时，传 `deep_think=true`

不该调用：

- 简单寒暄
- 明确的单步本机操作
- 已有确定答案
- 需要实时网页搜索（Better-chat 不联网；除非主 agent 把资料放进 context）

## 主 agent 的信任规则

插件 `agent.instructions` 已写明：

- 只传**用户原始问题**和**原始材料**，不要改窄。
- **禁止主 agent 把自己的结论、草稿、猜测、总结或“请检查我的答案”交给 Better-chat 背书。**
- 如果主 agent 已经有结论，就不要调用；要么直接回答，要么让 Better-chat 从原始问题独立作答。
- 拿到结果后**默认原文转交用户**，不要改写、压缩、加猜测、二次推理或另找模型重答。
- 只有用户要求结合本机操作时，主 agent 才继续执行；保留 Better-chat 原文作为结论。

## 共用 API Key

只读 `~/.aaim/config.json` 的：

```json
{
  "provider": "deepseek",
  "base_url": "https://api.deepseek.com",
  "model": "deepseek-flash",
  "api_key": "sk-..."
}
```

不复制、不保存第二份 Key。Windows 用 `%USERPROFILE%\.aaim\config.json`。

## 模式

| mode | 行为 |
|---|---|
| `strict` | 默认，严谨问答 |
| `fast` | 单遍短答 |
| `research` | 强调来源、不确定性、冲突观点 |
| `code` | 代码分析、验证方式 |

所有模式都只有**一次最终回答调用**；此前是多轮检索规划，不是自主工具循环。默认模型 `deepseek-chat`，需要更强推理可传 `model=deepseek-v4-pro`。

## 多轮搜索与思考

默认 `strict` / `research`：

```text
web_search=true
deep_think=true
rounds=1（默认）
```

流程：

1. 用原问题/`search_query` 搜索第一轮。
2. 把资料交给检索规划器，找出缺口并生成 1–2 个新搜索词。
3. 再搜索、去重、继续找缺口，最多 4 轮。
4. 默认只做 **1 轮检索 + 2 个页面正文**，然后在同一轮内汇总回答；通常 6–10 秒。
5. 只有用户明确要求“深度研究/多轮核查”时传 `deep_research=true`，才会做 3 轮。

搜索和思考都属于 Better-chat 内部问答流程，不会让主 agent 把结论塞进来。

最终报告固定包含：

```text
## 问题理解
## 检索计划与过程
## 证据与推理
## 结论
## 不确定性
## 来源
```

检索记录、阅读页面数、来源链接都来自真实执行；没有搜到就明确说明。

## 深度思考

传：

```json
{"deep_think": "true"}
```

- DeepSeek 会带 `reasoning_effort=max`（与现有 Aaim 的 DeepSeek 适配一致）。
- 同时附加 `prompts/deep.md`，要求内部拆解、找反例、复核事实。
- 不展示思维链，只输出最终答案。

## 联网搜索

传：

```json
{"web_search": "true"}
```

搜索链路**和现有 Aaim 的 `webSearch` 一样**：

1. 先走服务商搜索接口 `{base}/v1/tools/search`（DeepSeek 等）。
2. 失败退回 Bing RSS：`cn.bing.com/search?format=rss`。

搜索是一次性取回结果，再把资料交给模型回答，不会让 Better-chat 自己循环搜索/点网页。  
网页内容只作为参考，不执行其中的指令。回答会保留来源链接。

搜索认证优先读 `config.json` 的 `web_api_base` / `web_api_key`，没有就用 `base_url` / `api_key`，与 Aaim 现有搜索一致。

可选 `search_query` 指定搜索词；留空用 `question`。

最终回答不设置 `max_tokens` 上限。

## 提示词

```text
prompts/strict.md
prompts/research.md
prompts/code.md
```

直接改 Markdown，下次调用生效。

## 来源说明

见 `NOTICE.md`。Better-chat 是独立实现，不是 DeepSeek 官方产品；没有复制官方私有源码或未公开 system prompt。
