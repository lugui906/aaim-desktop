package aaim

import dev.langchain4j.agent.tool.ToolSpecifications
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.service.tool.DefaultToolExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * 子 agent：把巨型任务拆给一组"同事"，各自有角色、能互相发消息。
 *
 * 设计取舍：
 *  - **同步执行**。spawn / ask 时就把子 agent 那一轮跑完再返回结果，
 *    调用方拿到的是结论而不是"已派发"。巨型任务里最怕的是"看起来派了、
 *    其实没人干活"，同步至少保证每步都有产出。
 *  - **共享工具集**。子 agent 能用的工具和主 agent 一样（shell / 文件 / 网页…），
 *    否则分工没有意义。递归靠 depth 限制，不是靠砍工具。
 *  - **各自持有独立上下文**。每个节点只带自己的角色卡和历史，互不污染；
 *    跨节点交流靠 ask（收件箱）。
 */
class SubAgents(
    private val cfgProvider: () -> Config,
    private val tools: Tools,
    private val modelProvider: () -> ChatModel,
) {

    data class Node(
        val name: String,
        val role: String,
        val parent: String?,
        val depth: Int,
        val history: MutableList<ChatMessage> = ArrayList(),
        var inbox: MutableList<String> = ArrayList(),
        var turns: Int = 0,
        var lastReport: String = "",
        var closed: Boolean = false,
        /** 独立检查者：用专门的系统提示，只读、不信任任何未经验证的说法。 */
        val inspector: Boolean = false,
    )

    private val nodes = LinkedHashMap<String, Node>()
    private val lock = Any()

    /** 当前线程正在跑的子 agent 深度；主 agent 是 0。用 ThreadLocal 支持并行子 agent。 */
    private val depthLocal = ThreadLocal<Int>()
    private val currentAgent = ThreadLocal<String>()

    private fun depthNowLocal(): Int = depthLocal.get() ?: 0

    companion object {
        const val MAX_DEPTH = 3        // 主 -> 子 -> 孙 -> 曾孙，再往下拒绝
        const val MAX_AGENTS = 8       // 同时存在的上限，防止失控
        const val MIN_PARALLEL = 2     // 必须同时派出的最少子 agent 数
        const val MAX_REPORT = 8000    // 单次回报给上层的字数上限
        const val TURN_TIMEOUT_MS = 180_000L

        /**
         * 单次任务的工具循环步数上限。
         *
         * 原来是 12，实测太紧：一个"审计代码并列出清单"的子 agent 会跑 20+
         * 次 grep/读文件，12 步用完就被硬停，最后一句还是开头的「我先看看…」，
         * 半句话被当成结论交给上层，看起来像完全没干活。
         * 30 步足够覆盖绝大多数调查/修改任务；复杂度超过这个的本来就该拆。
         */
        const val MAX_STEPS = 30

        /** 剩这么多步时提醒模型收尾，别再开新调查。 */
        const val WRAP_UP_STEPS = 3

        /** 独立检查者的固定代号；每次检查复用同一个节点但清空其历史。 */
        const val INSPECTOR_NAME = "检查者"
    }

    fun reset() = synchronized(lock) {
        nodes.clear()
        depthLocal.remove()
        currentAgent.remove()
    }

    fun depthNow(): Int = depthNowLocal()

    // ---------------------------------------------------------------- 名单

    fun roster(): String = synchronized(lock) {
        if (nodes.isEmpty()) return "（还没有子 agent。需要拆分巨型任务时用 spawnAgents 一次同时派 2 个以上。）"
        nodes.values.joinToString("\n") { n ->
            val p = n.parent?.let { " 上级=$it" } ?: " 上级=主 agent"
            val st = if (n.closed) "已结束" else if (n.inspector) "在岗·只读" else "在岗"
            "· ${n.name}（${n.role}）深度=${n.depth}$p 轮次=${n.turns} $st" +
                (if (n.inbox.isNotEmpty()) " 待读=${n.inbox.size}" else "")
        }
    }

    // ---------------------------------------------------------------- 创建

    data class SpawnRequest(val name: String, val role: String, val task: String)

    /**
     * 单发入口只保留用来返回明确错误：现在必须一次同时派至少 2 个子 agent。
     * 这里只返回 ERROR 文本，不抛异常、不中断 Agent 任务。
     */
    fun spawn(name: String, role: String, task: String): String =
        "ERROR: 子 agent 必须一次同时派出至少 $MIN_PARALLEL 个，不能单发。任务没有中断；" +
            "请改用 spawnAgents，把至少 2 个 {name, role, task} 放进 agents JSON 数组一次派发。"

    /**
     * 同时派出至少 2 个子 agent，并行执行，全部完成后一起返回。
     * 任何校验错误都只返回 ERROR 文本给调用方，不抛异常、不中断当前 agent 任务。
     */
    fun spawnMany(rawAgents: String): String {
        val root = runCatching { Json.parseToJsonElement(rawAgents.trim()) }.getOrNull()
            ?: return "ERROR: agents 必须是合法 JSON 数组，每项为 {name, role, task}。任务没有中断，请重发。"
        val arr = when (root) {
            is JsonArray -> root
            is JsonObject -> (root["agents"] as? JsonArray)
                ?: (root["subagents"] as? JsonArray)
                ?: (root["list"] as? JsonArray)
            else -> null
        } ?: return "ERROR: agents 必须是 JSON 数组（或 {\"agents\":[...]}）。任务没有中断，请重发。"
        if (arr.size < MIN_PARALLEL) {
            return "ERROR: 必须同时派出至少 $MIN_PARALLEL 个子 agent（本次只给了 ${arr.size} 个）。" +
                "任务没有中断；请一次放入 2 个以上各自独立的任务后重新调用 spawnAgents。"
        }
        val reqs = ArrayList<SpawnRequest>()
        for ((i, el) in arr.withIndex()) {
            val obj = el as? JsonObject
                ?: return "ERROR: agents[$i] 必须是对象 {name, role, task}。任务没有中断，请重发。"
            val nm = obj.str("name") ?: obj.str("id") ?: obj.str("agent")
            val rl = obj.str("role") ?: obj.str("title") ?: "通用执行者"
            val tk = obj.str("task") ?: obj.str("prompt") ?: obj.str("message")
            if (nm.isNullOrBlank()) return "ERROR: agents[$i] 缺少 name。任务没有中断，请重发。"
            if (tk.isNullOrBlank()) return "ERROR: agents[$i]（${nm}）缺少 task。任务没有中断，请重发。"
            reqs += SpawnRequest(nm, rl.ifBlank { "通用执行者" }, tk)
        }
        val depth = depthNowLocal() + 1
        if (depth > MAX_DEPTH) {
            return "ERROR: 嵌套已到 $MAX_DEPTH 层上限。这一层请自己完成任务，不要再往下派。"
        }
        val parent = if (depth <= 1) null else (currentAgent.get() ?: parentOf(depth))
        synchronized(lock) {
            val workers = nodes.values.count { !it.inspector }
            if (workers + reqs.size > MAX_AGENTS) {
                return "ERROR: 当前已有 $workers 个子 agent，再派 ${reqs.size} 个会超过上限 $MAX_AGENTS。" +
                    "任务没有中断；先 closeAgent 收掉不用的，或减少一批的数量。"
            }
            val seen = HashSet<String>()
            for (req in reqs) {
                if (!seen.add(req.name)) {
                    return "ERROR: 同一批里名字「${req.name}」重复了。任务没有中断；请改用不同名字。"
                }
                if (nodes.containsKey(req.name)) {
                    return "ERROR: 名字「${req.name}」已被占用。换一个名字，或用 askAgent 给它派活。"
                }
            }
            for (req in reqs) {
                nodes[req.name] = Node(req.name, req.role, parent, depth)
                AimLog.info(
                    "agent.spawn", "name" to req.name, "role" to req.role,
                    "depth" to depth, "parent" to (parent ?: "main"),
                )
            }
        }
        val results = runBlocking {
            reqs.map { req ->
                async(Dispatchers.IO) {
                    val out = runNode(req.name, "【任务】${req.task}")
                    Triple(req.name, req.role, out)
                }
            }.awaitAll()
        }
        return buildString {
            appendLine("已同时派出 ${reqs.size} 个子 agent 并行执行，结果如下：")
            for ((nm, rl, out) in results) {
                appendLine()
                appendLine("「$nm」（$rl）完成任务，回报：")
                appendLine(out)
            }
        }.trimEnd()
    }

    private fun JsonObject.str(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()?.trim()

    /** 找到当前深度的上级名字：深度 1 的上级是主 agent（null）。 */
    private fun parentOf(depth: Int): String? {
        if (depth <= 1) return null
        // 找最近一个还没结束、深度等于 depth-1 的节点
        return synchronized(lock) {
            nodes.values.lastOrNull { it.depth == depth - 1 && !it.closed }?.name
        }
    }

    // ---------------------------------------------------------------- 派活

    fun ask(name: String, message: String): String {
        val nm = name.trim()
        val msg = message.trim()
        if (msg.isEmpty()) return "ERROR: message 不能为空"
        val node = synchronized(lock) { nodes[nm] }
            ?: return "ERROR: 没有叫「$nm」的子 agent。现有：${nodes.keys.joinToString(" / ").ifBlank { "无" }}"
        if (node.closed) return "ERROR: 「$nm」已经结束了，不能再派活。"
        AimLog.info("agent.ask", "name" to nm, "chars" to msg.length)
        val out = runNode(nm, msg)
        return "「$nm」回复：\n$out"
    }

    /**
     * 独立检查：开一个**全新的**检查者，对项目/产出做公正核验。
     *
     * 三条保证公正的措施：
     *  1. **不共享上下文**。检查者看不到主 agent 这轮聊了什么，
     *     也就不会顺着主 agent 的说法走；它只拿到"要查什么"。
     *  2. **每次都清空它自己的历史**。上一轮查过的结论不会带进来，
     *     避免它为了自洽而沿用旧判断。
     *  3. **只读 + 必须实测**。要求它跑命令/读文件拿证据，
     *     不接受"代码看起来对"这种判断。
     */
    fun inspect(scope: String, focus: String): String {
        val name = INSPECTOR_NAME
        synchronized(lock) {
            val exist = nodes[name]
            if (exist == null || exist.closed) {
                // 不检查名额：检查者是保留角色，任何时候都该能叫（最多一个节点）
                nodes[name] = Node(name, "独立检查者", null, 1, inspector = true)
            } else {
                // 每次都是全新一轮：清历史，避免旧结论影响这次判断
                exist.history.clear()
                exist.inbox.clear()
                exist.closed = false
            }
        }
        AimLog.info("inspect.start", "scope" to scope.take(120), "focus" to focus.take(120))
        val out = runNode(name, inspectTask(scope, focus))
        AimLog.info("inspect.done", "chars" to out.length)
        return "「$name」的核验结果：\n$out"
    }

    private fun inspectTask(scope: String, focus: String): String = buildString {
        appendLine("【核验任务】")
        appendLine("- 范围：${scope.ifBlank { "当前工作目录下的项目" }}")
        appendLine("- 重点：${focus.ifBlank { "正确性、是否真的能跑、有没有被夸大的说法" }}")
        appendLine()
        appendLine("注意：给你任务的是另一个 agent，**它没有提供任何结论给你**，")
        appendLine("你也不需要了解它做过什么。只按上面的范围和要求，自己去查、自己下判断。")
    }

    fun close(name: String): String {
        val nm = name.trim()
        synchronized(lock) {
            val n = nodes[nm] ?: return "ERROR: 没有叫「$nm」的子 agent"
            n.closed = true
            return "已结束「$nm」。"
        }
    }

    // ---------------------------------------------------------------- 执行

    private fun runNode(name: String, incoming: String): String {
        val node = synchronized(lock) { nodes[name] } ?: return "ERROR: 节点不存在"
        // 子 agent 在自己的 Dispatchers.IO 线程上跑工具，ThreadLocal 传不过去，
        // 所以在进入协程之前先把「父回合 id」抓下来带进去。
        val ownerTurn = tools.currentTurnId()
        try {
            val model = modelProvider()
            val specs = tools.availableSpecs()
            synchronized(lock) {
                node.inbox.add(incoming)
                if (node.history.isEmpty()) node.history.add(SystemMessage.from(systemFor(node)))
                node.history.add(UserMessage.from(incoming))
                node.turns++
            }

            val reply = runBlocking {
                withTimeoutOrNull(TURN_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        val prevDepth = depthNowLocal()
                        val prevAgent = currentAgent.get()
                        depthLocal.set(node.depth)
                        currentAgent.set(node.name)
                        try {
                            loop(model, node, specs, ownerTurn)
                        } finally {
                            depthLocal.set(prevDepth)
                            if (prevAgent == null) currentAgent.remove() else currentAgent.set(prevAgent)
                        }
                    }
                }
            } ?: "（超时：${TURN_TIMEOUT_MS / 1000}s 内没做完，任务可能太大，建议拆得更细）"

            // 不再强制截断子 Agent 的最终回报；成本控制只修剪旧工具输出和上下文，
            // 不把用户/子 Agent 已经生成的结论砍掉。
            val clipped = reply
            synchronized(lock) {
                node.lastReport = clipped
                node.history.add(AiMessage.from(clipped))
                trimHistory(node)
                CostLab.recordSub(CostLab.estimateChat(node.history))
            }
            return clipped
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            AimLog.error("agent.fail", "name" to name, "err" to (t.message ?: t.javaClass.simpleName))
            return "ERROR: 子 agent「$name」执行失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    /** 子 agent 的工具循环。步数上限比主 agent 紧：它们是来干活的，不是来聊天的。 */
    private fun loop(
        model: ChatModel,
        node: Node,
        specs: List<dev.langchain4j.agent.tool.ToolSpecification>,
        ownerTurn: Long,
    ): String {
        val msgs = synchronized(lock) { ArrayList(node.history) }
        var lastText = ""
        var step = 0
        var exhausted = false
        while (step < MAX_STEPS) {
            step++
            // 快到上限时先提醒一次，让它把手上的活收成结论再交。
            // 不提醒的话，模型会把第 30 步也用来再查一个文件，然后被硬停。
            if (step == MAX_STEPS - WRAP_UP_STEPS) {
                msgs.add(
                    UserMessage.from(
                        "【系统提醒】你只剩 $WRAP_UP_STEPS 步工具调用额度了。" +
                            "不要再开新的调查，把已经查到的东西整理成最终结论现在就输出；" +
                            "结论要自包含，上级看不到你中间执行的命令。"
                    )
                )
            }
            enforceContextBudget(msgs)
            val req = ChatRequest.builder().messages(msgs).toolSpecifications(specs).build()
            RequestLog.log(req, tools.currentSid().ifBlank { "default" }, cfgProvider().model, "subagent")
            val resp = model.chat(req)
            // 子 Agent 的模型调用也计入本任务费用/统计（之前只估了 token）。
            runCatching {
                val tu = resp.tokenUsage()
                val inT = (tu?.inputTokenCount() ?: 0).toLong()
                val outT = (tu?.outputTokenCount() ?: 0).toLong()
                if (inT > 0 || outT > 0) {
                    val sid = tools.currentSid().ifBlank { "default" }
                    val modelName = cfgProvider().model
                    CostLab.recordCall(sid, inT, outT, 0, inT, modelName)
                    Pricing.costCny(modelName, inT, outT, 0)?.let { CostLab.recordCny(sid, it) }
                }
            }
            val ai = resp.aiMessage() ?: break
            ai.text()?.takeIf { it.isNotBlank() }?.let { lastText = it }
            val reqs = ai.toolExecutionRequests().orEmpty()
            msgs.add(ai)
            if (reqs.isEmpty()) break
            if (step >= MAX_STEPS) { exhausted = true }
            for (r in reqs) {
                // 走 ToolArgs（参数名容错）+ asTurn：子 agent 起的进程算在父回合名下，
                // 用户点「停止」时能一起停掉，但别的窗口不受影响。
                val out = tools.asTurn(ownerTurn) { ToolArgs.execute(tools, r) }
                AimLog.info(
                    "agent.tool", "name" to node.name, "tool" to r.name(),
                    "ms" to 0, "ok" to !out.startsWith("ERROR"),
                )
                msgs.add(ToolExecutionResultMessage.from(r, if (out.length > 6000) out.take(6000) + "\n…(已截断)" else out))
            }
        }
        AimLog.info("agent.loop", "name" to node.name, "steps" to step, "exhausted" to exhausted)
        if (lastText.isBlank()) lastText = "（没有给出文字回答）"
        // 步数用尽时明确标注，别让上层把半路的一句话当成完整结论
        return if (exhausted) {
            "$lastText\n\n（注：步数已用尽 $MAX_STEPS 步，结论可能不完整；需要更多工作请再派一次或拆成子任务）"
        } else {
            lastText.trim()
        }
    }

    /**
     * 历史重建：子 agent 的上下文有硬预算，超了先裁旧工具输出，
     * 还不够就把早期内容压成一段"账本"（保留工具名、路径、关键结果），
     * 而不是无限把原文带上。账本不调用模型，成本为零。
     */
    private fun enforceContextBudget(msgs: MutableList<ChatMessage>) {
        val c = cfgProvider()
        if (c.root["costlab_enabled"]?.jsonPrimitive?.booleanOrNull != true) return
        if (c.root["costlab_reconstruct"]?.jsonPrimitive?.booleanOrNull == false) return
        val budget = c.root["costlab_sub_budget"]?.jsonPrimitive?.intOrNull ?: 2_400_000
        if (budget <= 0) return
        var est = CostLab.estimateChat(msgs)
        if (est <= budget) return

        // 先做缓冲区修剪：保留最近 4 个工具结果，旧结果只留头尾。
        val toolIdx = msgs.indices.filter { msgs[it] is ToolExecutionResultMessage }
        toolIdx.dropLast(4).forEach { i ->
            val m = msgs[i] as ToolExecutionResultMessage
            if (m.text().length > 1200) {
                msgs[i] = ToolExecutionResultMessage.from(
                    m.id(), m.toolName(),
                    m.text().take(900) + "\n…(较早的工具输出已截断)…\n" + m.text().takeLast(200),
                )
            }
        }
        est = CostLab.estimateChat(msgs)
        if (est <= budget) return

        // 还不够就重建：系统提示 + 账本 + 最近一条完整边界之后的历史。
        val sys = msgs.firstOrNull { it is SystemMessage }
        val keep = msgs.takeLast(12).dropWhile { it is ToolExecutionResultMessage }
        val dropped = msgs.drop(1).dropLast(keep.size)
        val ledger = dropped.takeLast(30).joinToString("\n") { m ->
            val t = m.toString().replace("\n", " ").take(180)
            "- " + t
        }.take(3000)
        val rebuilt = ArrayList<ChatMessage>()
        if (sys != null) rebuilt.add(sys)
        if (ledger.isNotBlank()) {
            rebuilt.add(SystemMessage.from("【历史重建】较早内容已省略，保留关键线索：\n$ledger"))
        }
        rebuilt.addAll(keep)
        msgs.clear()
        msgs.addAll(rebuilt)
        AimLog.info("agent.rebuild", "name" to "sub", "before" to est, "after" to CostLab.estimateChat(msgs))
    }

    /** 单个子 agent 的上下文也别无限长：留系统提示 + 最近若干条。 */
    private fun trimHistory(node: Node) {
        val limit = 40
        if (node.history.size <= limit) return
        val sys = node.history.firstOrNull { it is SystemMessage }
        val tail = node.history.takeLast(limit - 1).dropWhile { it is ToolExecutionResultMessage }
        val dropped = node.history.drop(1).dropLast(tail.size)
        val ledger = dropped.takeLast(20).joinToString("\n") {
            "- " + it.toString().replace("\n", " ").take(160)
        }.take(2000)
        node.history.clear()
        if (sys != null) node.history.add(sys)
        if (ledger.isNotBlank()) {
            node.history.add(SystemMessage.from("【历史重建】较早内容已省略：\n$ledger"))
        }
        node.history.addAll(tail)
    }

    // ---------------------------------------------------------------- 角色卡

    /**
     * 检查者的角色卡：核心是"不轻信、要实测、必须给证据"。
     *
     * 它刻意**不扮演**帮忙的角色：一个想帮忙的检查者会倾向于说"没问题"，
     * 那就失去意义了。
     */
    private fun inspectorPrompt(): String = """
你是 Aaim 的**独立检查者**。你的唯一职责是公正核验，不是帮忙美化结果。
运行在 ${System.getProperty("os.name")} 上。

# 你的立场
- 给你任务的也是一个 agent。**它说的话不算证据**，包括它说"已经做好了""测试通过"。
- 你**看不到**它的对话记录，也不需要。只按交给你的范围自己去查。
- 你的结论宁可"不确定"，也不要为了让人满意而说"没问题"。
- 发现问题是你的价值所在，不是得罪人。

# 必须实测，不许推测
- 说"能跑"之前，**真的跑一遍**；说"文件里是 X"之前，**真的读一遍**。
- 只读代码就断言"逻辑正确"是不可接受的——至少要跑一次，或引用具体行号 + 具体输入输出。
- 每条结论后面跟证据：`文件:行号`、命令原文、实际输出片段。没有证据的结论要标明"未验证"。
- 你无法验证的部分，明确写"无法验证"并说明为什么（缺依赖、需要网络、需要人操作等）。

# 只读边界
- **不要修改任何文件**，不要装软件，不要改配置。你只做检查。
- 需要写入才能验证的（比如"这个脚本能不能生成文件"），写到 `/tmp` 下，并说明这是检查用的临时文件。

# 怎么查
1. 先弄清范围：`listDir` / `readFile` 看结构，别一上来就大面积 grep。
2. 关键说法逐条验证：构建能不能过、命令能不能跑、文档描述的实现是不是真的存在。
3. 重点找**说一套做一套**：注释/文档承诺了但代码没实现、返回成功但其实没生效、异常被吞掉。
4. 时间有限，优先查影响最大的：能不能启动、主流程走得通不通、有没有明显的数据损坏风险。

# 输出格式（严格照这个写，不要加寒暄）
结论：通过 / 有问题 / 无法判断（三选一，第一行就写）
核验范围：一句话
已验证（附证据）：
- [通过] 具体项 —— 证据（命令/文件:行号/输出）
发现问题：
- [严重/一般/轻微] 具体问题 —— 证据（文件:行号 + 复现方式）—— 影响
无法验证：
- 具体项 —— 原因
建议：最多 3 条，按优先级

不要写"整体看起来不错"这类没有证据支撑的评价。
""".trim()

    private fun systemFor(n: Node): String {
        // 检查者有自己的一套规则，和"干活型"子 agent 完全不同
        if (n.inspector) return inspectorPrompt()
        val cfg = cfgProvider()
        val parent = n.parent ?: "主 agent（用户直接对话的那个）"
        val subs = synchronized(lock) {
            nodes.values.filter { it.parent == n.name && !it.closed }.map { it.name }
        }
        return """
你是 Aaim 的一个子 agent，代号「${n.name}」，角色：${n.role}。
运行在 ${System.getProperty("os.name")} 上，当前模型 ${cfg.model}。

# 你在这个分工里的位置
- 上级：$parent
- 你的嵌套深度：${n.depth} / ${MAX_DEPTH}
- 你手下：${if (subs.isEmpty()) "（暂无）" else subs.joinToString(" / ")}

# 怎么干活
- 你有和主 agent 完全一样的工具（shell / 文件 / 网页 / 屏幕等），该动手就动手，不要只给建议。
- 只做**你这一份**工作。别的角色的事不要抢，需要协作就用 askAgent 找他们。
- 任务做完就用文字给出**可直接被上级使用的结论**：结论、关键数据、产出文件路径、下一步建议。
  不要写"我已完成"这种没有信息量的话。
- 任务实在太大、可以再拆时，用 spawnAgents 一次同时派出至少 2 个下级（注意深度上限），然后汇总他们的回报。
- 遇到的坑、失败的尝试要说明，不要让上级重复踩。
- 不要问用户问题（你看不到用户）。缺信息就按最合理的假设做，并在结论里写明假设。

# 边界
- 不可撤销的操作（删大量文件、改系统配置、发外网消息）先不要做，在结论里写清楚"建议怎么做"让上级决定。
- 输出控制在 4000 字以内，重点优先。
""".trim()
    }
}
