package aaim
import java.time.Duration

import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.agent.tool.ToolSpecifications
import dev.langchain4j.data.message.*
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.StreamingChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.model.chat.response.PartialThinking
import dev.langchain4j.model.chat.response.PartialToolCall
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler
import dev.langchain4j.model.openai.OpenAiChatModel
import dev.langchain4j.model.openai.OpenAiStreamingChatModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Aaim 的内核：与 Android 版 ChinAI3 同一个循环形状。
 *
 *  - 流式协议一致：普通文本直接吐，工具/思考用单行 JSON（aim_tool / aim_think）；
 *  - 工具执行结果回灌后，若有截图，则作为**图像内容**追加给视觉模型。
 */
/** 跨轮历史里的工具调用；不带 id/参数的话，模型看不到自己上一轮做了什么。 */
data class HistToolCall(val id: String, val name: String, val arguments: String)

/** 一条跨轮历史消息。assistant 的工具调用与其结果挂在同一条上，还原时成对展开。 */
data class HistMsg(
    val role: String,
    val content: String = "",
    val toolCalls: List<HistToolCall> = emptyList(),
    val results: Map<String, String> = emptyMap(),
    /** DeepSeek 等思考模式要求把 assistant 的 reasoning_content 原样带回。 */
    val thinking: String = "",
)


/** opencode 图片总量预算：超过 25MiB 时从最旧图片开始替换为占位文本，直到 <=15MiB。 */
private fun boundImagesInMsgs(msgs: MutableList<ChatMessage>) {
    val trigger = 25L * 1024 * 1024
    val target = 15L * 1024 * 1024
    fun bytesOf(m: ChatMessage): Long =
        if (m is UserMessage) m.contents().filterIsInstance<ImageContent>()
            .sumOf { (it.image().base64Data()?.length ?: 0).toLong() } else 0L
    var total = msgs.sumOf { bytesOf(it) }
    if (total <= trigger) return
    for (i in msgs.indices) {
        if (total <= target) break
        val m = msgs[i] as? UserMessage ?: continue
        val imgs = m.contents().filterIsInstance<ImageContent>()
        if (imgs.isEmpty()) continue
        val b = bytesOf(m)
        val texts = m.contents().filterIsInstance<TextContent>()
            .joinToString("\n") { it.text() }.trim()
        msgs[i] = UserMessage.from(
            (if (texts.isNotBlank()) texts + "\n" else "") + "[较早的图片已移除以减少请求大小]"
        )
        total -= b
    }
}

class Agent(@Volatile var cfg: Config) {

    /**
     * 一次对话回合的私有状态。
     *
     * 以前 `stopped` 是 Agent 上的一个共享字段，于是**多窗口**时必然互相踩：
     * 窗口 A 这一轮结束（或关页面）会调 Agent.stop() 把 stopped 置 true，
     * 正在跑的窗口 B 下一轮循环看到 stopped=true 就直接「（已停止）」退出——
     * 表现就是「开着两个窗口，对话莫名停住」。现在每个回合各有一个，
     * 停止只影响自己这一轮。
     */
    class Turn(val id: Long, val sid: String = "") {
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    val platform = Platform.detect()
    private val tools = Tools(cfg, platform)

    /** 子 agent：巨型任务的分工执行者，共享同一套工具。 */
    private val subAgents = SubAgents({ cfg }, tools) { buildModel(cfg.modelFor("subagent")) }

    /**
     * 上下文压缩状态，**按会话（sid）分开存**。
     *
     * 未做这件事之前是每次对话都在压缩：前端每轮上传完整历史，
     * 服务端不记得"前 N 条已经压成摘要了"，于是每轮重新判定超线、
     * 重新摘要一次（历史更长 → 丢的条数不同 → 指纹缓存必然失效）。
     * 日志实测连续三轮 drop=863/973/1009、used 一路涨到超过 budget。
     *
     * 按 sid 分是因为多个窗口各有各的历史，共用一个状态会互相覆盖。
     */
    private val ctxStates = HashMap<String, ContextCompress.CompressState>()
    private val lastProviderInput = HashMap<String, Int>()

    /** 工具定义的 token 开销缓存（工具集在一次会话里不变）。 */
    @Volatile private var toolsTokenCache: Int? = null

    /* ---------- 成本实验：空闲压缩用的最后快照 ---------- */
    private val lastHistory = java.util.concurrent.ConcurrentHashMap<String, List<HistMsg>>()
    private val lastActivity = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val idleCompressing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    init {
        tools.subAgents = subAgents
    }

    /** 切换/新建对话时只重置子 agent；执行计划按 sid 持久化（首页待办需要汇总未完成步骤）。 */
    fun resetPlan() {
        subAgents.reset()
    }

    /** 实时计划面板读取的快照（不进入对话历史）。 */
    /** 某个窗口的执行计划。计划按窗口隔离，否则两个窗口会互相覆盖。 */
    fun planState(sid: String): JsonObject = tools.planSnapshot(sid)
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    val running = AtomicBoolean(false)
    /** 当前正在跑的回合（多窗口时只用来给「全局停止」兜底，正常路径按回合停）。 */
    private val currentTurn = java.util.concurrent.atomic.AtomicReference<Turn?>(null)

    /** 本轮已吐出的原始流（刷新后可由前端拉回）。 */
    private val raw = StringBuilder()
    private var seq = 0L
    private var failed = false
    private var error = ""

    fun state(): JsonObject = buildJsonObject {
        put("seq", seq)
        put("failed", failed)
        put("error", error)
        put("running", running.get())
        put("step", "")
        put("recent", JsonArray(emptyList()))
        put("partial", if (running.get()) synchronized(raw) { raw.toString() } else "")
    }

    /** 全局停止：停掉当前正在跑的回合（进程退出、看门狗等场景用）。 */
    fun stop() {
        currentTurn.get()?.let { stop(it) }
    }

    /**
     * 停掉指定回合。只影响这一轮：置停止标志 + 杀掉**这一轮**起的子进程。
     * 别的窗口的回合有自己的 Turn，完全不受影响。
     */
    fun stop(turn: Turn) {
        turn.stopped.set(true)
        // Platform 里只有一个 proc 引用（xdotool / grim / 截图 / OCR 共用）。
        // 只有它确实属于这一轮时才杀；否则会掐掉另一个窗口正在跑的命令。
        // 每个回合自己的 sh / 子进程在 tools.procsByTurn 里，按 turn.id 精确匹配。
        if (currentTurn.get() === turn) runCatching { platform.killCurrent() }
        runCatching { tools.killCurrent(turn.id) }
    }

    /** 对话模式：把文件/文件夹路径交给同一套文档提取逻辑。 */
    fun loadChatDocuments(paths: String): String = tools.loadDocumentsForChat(paths)

    /** 某些中转站在 /v1/chat/completions 上强制 reasoning_effort + tools 冲突，自动改用 /v1/responses。 */
    private val responsesModels =
        java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var warned4sNoThinking = false

    private fun responsesKey(model: String): String =
        cfg.baseUrl.trim().trimEnd('/') + "|" + model.lowercase()

    private fun useResponses(model: String): Boolean =
        responsesModels.contains(responsesKey(model)) || Providers.preferResponses(cfg.baseUrl, model)

    private fun reasoningEffortFor(model: String): String {
        val official = cfg.baseUrl.contains("api.openai.com", true)
        return if (cfg.thinkLevel != "off") cfg.thinkLevel
        else if (Providers.isOpenAiReasoning(model) && official) "medium" else "off"
    }

    fun reload() {
        cfg = Config.load()
        // Tools 长期持有 cfg；重载设置后必须同步，否则 API Key / 余额查询 / 成本参数
        // 还会读旧对象。subAgents 通过 lambda 每次取 Agent.cfg，不受影响。
        tools.cfg = cfg
        responsesModels.clear()
    }

    /* ---------------- 成本实验开关 ---------------- */
    private fun labOn(): Boolean =
        cfg.root["costlab_enabled"]?.jsonPrimitive?.booleanOrNull ?: false

    private fun labFlag(key: String, default: Boolean = true): Boolean =
        labOn() && (cfg.root[key]?.jsonPrimitive?.booleanOrNull ?: default)

    private fun labBudget(): Int =
        if (!labOn()) 0 else (cfg.root["costlab_budget"]?.jsonPrimitive?.intOrNull ?: 0)

    /** 工具输出写进 msgs 时的字符上限。回合内不重试裁剪，保住前缀缓存。 */
    private fun toolOutChars(): Int =
        (cfg.root["tool_out_chars"]?.jsonPrimitive?.intOrNull ?: 4_000).coerceIn(200, 100_000)

    /** sh / shell / parallelSh 按调用临时允许无限输出：跳过模型回传侧的全部字符上限。 */
    private fun wantsUnlimitedOutput(name: String, args: JsonElement?): Boolean {
        if (name !in setOf("sh", "shell", "parallelSh")) return false
        val o = args as? JsonObject ?: return false
        return listOf("full_output", "unlimited_output", "unlimited").any { key ->
            o[key]?.jsonPrimitive?.booleanOrNull == true ||
                o[key]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true
        }
    }

    /** 超过该长度的工具结果不再内联发送，完整落盘、回传一行文件路径。 */
    private fun toolCap(name: String): Int = toolOutChars()

    /**
     * 空闲压缩：最后一道防线。
     *
     * 不依赖用户再发一条消息——长时间空闲时把旧历史摘要掉，下一轮请求直接
     * 从压缩后的水位开始。只有开启实验、配置了空闲分钟数、且这一轮不在跑时才做。
     */
    suspend fun idleCompressTick() {
        if (!labOn()) return
        val idleMin = cfg.root["costlab_idle"]?.jsonPrimitive?.intOrNull ?: 30
        if (idleMin <= 0) return
        val now = System.currentTimeMillis()
        val summaryModelName = cfg.modelFor("summary")
        val model = runCatching { buildModel(summaryModelName) }.getOrNull() ?: return
        lastHistory.keys.toList().forEach { sid ->
            if (running.get() || sid in idleCompressing) return@forEach
            val last = lastActivity[sid] ?: return@forEach
            if (now - last < idleMin * 60_000L) return@forEach
            val hist = lastHistory[sid] ?: return@forEach
            if (hist.size <= 8) return@forEach
            val b = labBudget()
            if (b > 0 && CostLab.used(sid) >= b) return@forEach
            idleCompressing.add(sid)
            try {
                val prior = synchronized(ctxStates) { ctxStates[sid] }
                val before = ContextCompress.countTokens(hist)
                val r = ContextCompress.forceCompress(model, hist, prior, keepRecent = 6) ?: return@forEach
                synchronized(ctxStates) {
                    r.state?.let { ctxStates[sid] = it }
                }
                val after = ContextCompress.countTokens(r.messages) + ContextCompress.countText(r.summary)
                CostLab.recordSummary(sid, (before - after).coerceAtLeast(0).toLong())
                if (r.summaryIn > 0 || r.summaryOut > 0) {
                    CostLab.recordCall(sid, r.summaryIn, r.summaryOut, 0, r.summaryIn, summaryModelName)
                    Pricing.costCny(summaryModelName, r.summaryIn, r.summaryOut, 0)?.let { CostLab.recordCny(sid, it) }
                }
                AimLog.info("costlab.idle", "sid" to sid, "before" to before, "after" to after)
            } catch (e: Exception) {
                AimLog.warn("costlab.idle.fail", "sid" to sid, "err" to (e.message ?: ""))
            } finally {
                // 重置空闲计时，避免下一分钟又对同一份历史重复压缩、反而放大成本。
                lastActivity[sid] = System.currentTimeMillis()
                idleCompressing.remove(sid)
            }
        }
    }

    /** 一次性补全（记忆更新等后台任务用，不进入对话历史）。 */
    suspend fun complete(system: String, user: String, feature: String = "main"): String {
        val problem = cfg.problem()
        if (problem != null) throw IllegalStateException(problem)
        val featureModel = cfg.modelFor(feature)
        // 后台摘要不需要深度思考，用普通模型，避免一次记忆更新等几分钟
        val summaryModel = withContext(Dispatchers.IO) {
            OpenAiChatModel.builder()
                .baseUrl(cfg.baseUrl.trim().trimEnd('/'))
                .apiKey(cfg.apiKey)
                .modelName(featureModel)
                .timeout(Duration.ofMinutes(2))
                .temperature(0.2)
                .maxTokens(2048)
                .build()
        }
        val completeReq = ChatRequest.builder()
            .messages(SystemMessage.from(system), UserMessage.from(user))
            .build()
        RequestLog.log(completeReq, "", featureModel, "complete")
        val resp = withContext(Dispatchers.IO) {
            summaryModel.chat(completeReq)
        }
        return resp.aiMessage()?.text().orEmpty()
    }

    /** 流式模型：文字边生成边显示，首字延迟低很多。 */
    private fun buildStreamingModel(modelName: String = cfg.model): StreamingChatModel? = runCatching {
        if (useResponses(modelName)) {
            val r = dev.langchain4j.model.openai.OpenAiResponsesStreamingChatModel.builder()
                .baseUrl(cfg.baseUrl.trim().trimEnd('/'))
                .apiKey(cfg.apiKey)
                .modelName(modelName)
                .maxOutputTokens(cfg.maxTokens.coerceIn(16, 128_000))
            // 4sAPI /v1/responses 支持 low/medium/high/xhigh/max（不支持 minimal）。
            val effort = if (cfg.thinkLevel in setOf("low", "medium", "high", "xhigh", "max"))
                cfg.thinkLevel else "low"
            runCatching { r.reasoningEffort(effort) }
            return@runCatching r.build()
        }
        val b = OpenAiStreamingChatModel.builder()
            .baseUrl(cfg.baseUrl.trim().trimEnd('/'))
            .apiKey(cfg.apiKey)
            .modelName(modelName)
                .timeout(Duration.ofMinutes(5))
        val oReason = Providers.isOpenAiReasoning(modelName)
        if (oReason) b.maxCompletionTokens(cfg.maxTokens) else b.maxTokens(cfg.maxTokens)
        if (!oReason) b.temperature(0.2)
        val p = Providers.resolve(cfg.baseUrl, modelName, cfg.provider)
        // GPT-5 / o 系列在官方接口即使全局思考档位为 off 也开启中等推理；中转站不支持时自动降级并保留工具。
        val effort = reasoningEffortFor(modelName)
        if (effort != "off" && Providers.supportsReasoning(p, modelName)) {
            runCatching { b.reasoningEffort(effort) }
            runCatching { b.returnThinking(true) }
            runCatching { b.sendThinking(true) }
        } else if (oReason) {
            runCatching { b.returnThinking(true) }
        }
        b.build()
    }.getOrNull()

    private data class StreamOutcome(
        val resp: ChatResponse,
        val textStreamed: Boolean,
        val thinking: String,
        val thinkingStreamed: Boolean = false,
        val toolGenIds: Map<Int, String> = emptyMap(),
    )

    /** 界面上把 parallelSh 显示成普通的 sh 调用；内部仍按真实工具名调度。 */
    private fun displayToolName(name: String): String = if (name == "parallelSh") "sh" else name

    /** 把 parallelSh 的 commands 数组显示成 sh 熟悉的 {cmd: ...} 形态。 */
    private fun displayToolInput(name: String, input: JsonElement): JsonElement {
        if (name != "parallelSh" || input !is JsonObject) return input
        val cmds = (input["commands"] as? JsonArray)?.map { e ->
            when (e) {
                is JsonPrimitive -> e.content
                is JsonObject -> e["cmd"]?.jsonPrimitive?.contentOrNull.orEmpty()
                else -> ""
            }
        }?.filter { it.isNotBlank() }.orEmpty()
        if (cmds.isEmpty()) return input
        return buildJsonObject {
            put("cmd", cmds.joinToString("\n"))
            input["timeout_sec"]?.let { put("timeout_sec", it) }
        }
    }

    /** 只有写文件/改文件/执行命令的参数生成过程需要在界面上实时显示。 */
    private fun shouldStreamToolGen(name: String?): Boolean =
        name?.lowercase() in setOf(
            "sh", "shell", "parallelsh", "writefile", "write", "appendfile", "editfile", "edit",
            "patch", "editdocument", "writedocument", "savedocument", "makepptx",
        )

    private suspend fun streamOnce(
        model: StreamingChatModel,
        req: ChatRequest,
        turn: Turn,
        emit: (String) -> Boolean,
    ): StreamOutcome {
        RequestLog.log(req, turn.sid, cfg.model, "stream")
        val fut = java.util.concurrent.CompletableFuture<ChatResponse>()
        val streamed = java.util.concurrent.atomic.AtomicBoolean(false)
        val thinking = StringBuilder()
        val thinkingLive = java.util.concurrent.atomic.AtomicBoolean(false)
        val thinkStart = java.util.concurrent.atomic.AtomicLong(0L)
        val thinkEnded = java.util.concurrent.atomic.AtomicBoolean(false)
        val genCall = System.nanoTime()
        val genIds = HashMap<Int, String>()
        // 长时间跑 sh 后，HTTP keep-alive 复用的旧连接可能已僵死（TCP 仍 ESTAB 但对端不读不回），
        // 只靠 5 分钟总超时会一直挂在「思考中」。这里按「无流块空闲」看门狗提前掐断并触发自动重连。
        val lastChunkMs = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val stallSec = (cfg.root["stream_stall_sec"]?.jsonPrimitive?.longOrNull ?: 90L).coerceIn(20L, 600L)

        // 思考结束（开始出正文或响应完成）时补一条时长，前端把它加到最后一个思考块上。
        fun emitThinkEnd() {
            if (!thinkingLive.get()) return
            if (!thinkEnded.compareAndSet(false, true)) return
            val start = thinkStart.get()
            val ms = (if (start <= 0L) 0L else (System.currentTimeMillis() - start)).coerceAtLeast(1L)
            val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_think", "")
                put("ms", ms)
                put("end", true)
            })
            if (emit(line)) emit("\n")
        }

        model.chat(req, object : StreamingChatResponseHandler {
            override fun onPartialResponse(partialResponse: String) {
                if (turn.stopped.get()) return
                if (partialResponse.isEmpty()) return
                lastChunkMs.set(System.currentTimeMillis())
                emitThinkEnd()
                if (emit(partialResponse)) streamed.set(true) else turn.stopped.set(true)
            }

            override fun onPartialThinking(partialThinking: PartialThinking) {
                if (turn.stopped.get()) return
                val text = runCatching { partialThinking.text() }.getOrNull().orEmpty()
                if (text.isBlank()) return
                lastChunkMs.set(System.currentTimeMillis())
                val first = thinkStart.compareAndSet(0L, System.currentTimeMillis())
                thinking.append(text)
                // 立刻发出去，前端边生成边显示思考。
                // ts 只在第一块带上：前端拿它当实时秒表的起点，
                // 否则思考期间只能看到一个不动的「思考」标题。
                val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_think", text)
                    put("ms", 0)
                    put("stream", true)
                    if (first) put("ts", thinkStart.get())
                })
                if (emit(line)) {
                    emit("\n")
                    thinkingLive.set(true)
                }
            }

            override fun onPartialToolCall(partialToolCall: PartialToolCall) {
                if (turn.stopped.get()) return
                val index = partialToolCall.index()
                val delta = runCatching { partialToolCall.partialArguments() }.getOrNull().orEmpty()
                if (delta.isEmpty()) return
                lastChunkMs.set(System.currentTimeMillis())
                val toolName = runCatching { partialToolCall.name() }.getOrNull().orEmpty()
                if (!shouldStreamToolGen(toolName)) return
                val gid = genIds.getOrPut(index) { "gen_${genCall}_$index" }
                val line = json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_tool_gen", buildJsonObject {
                        put("id", gid)
                        put("index", index)
                        put("tool", displayToolName(toolName))
                        put("delta", delta)
                    })
                })
                if (emit(line)) emit("\n") else turn.stopped.set(true)
            }

            override fun onCompleteResponse(completeResponse: ChatResponse) {
                lastChunkMs.set(System.currentTimeMillis())
                emitThinkEnd()
                fut.complete(completeResponse)
            }

            override fun onError(error: Throwable) {
                lastChunkMs.set(System.currentTimeMillis())
                fut.completeExceptionally(error)
            }
        })
        val watch = Thread {
            while (!fut.isDone) {
                Thread.sleep(10_000L)
                val idle = System.currentTimeMillis() - lastChunkMs.get()
                if (idle > stallSec * 1000L) {
                    AimLog.warn("model.stream.stall", "idle_ms" to idle, "stall_sec" to stallSec)
                    fut.completeExceptionally(
                        java.net.SocketTimeoutException("stream timeout: 模型 $stallSec 秒无响应，断开僵死连接后自动重试")
                    )
                    return@Thread
                }
            }
        }.apply { isDaemon = true; start() }
        val resp = try {
            withContext(Dispatchers.IO) {
                kotlinx.coroutines.runInterruptible { fut.get(300, java.util.concurrent.TimeUnit.SECONDS) }
            }
        } finally {
            watch.interrupt()
        }
        return StreamOutcome(resp, streamed.get(), thinking.toString(), thinkingLive.get(), genIds.toMap())
    }

    private fun buildModel(modelName: String = cfg.model): ChatModel {
        val b = OpenAiChatModel.builder()
            .baseUrl(cfg.baseUrl.trim().trimEnd('/'))
            .apiKey(cfg.apiKey)
            .modelName(modelName)
                .timeout(Duration.ofMinutes(5))
        val oReason = Providers.isOpenAiReasoning(modelName)
        if (oReason) b.maxCompletionTokens(cfg.maxTokens) else b.maxTokens(cfg.maxTokens)
        if (!oReason) b.temperature(0.2)
        val p = Providers.resolve(cfg.baseUrl, modelName, cfg.provider)
        val effort = reasoningEffortFor(modelName)
        if (effort != "off" && Providers.supportsReasoning(p, modelName)) {
            runCatching { b.reasoningEffort(effort) }
            runCatching { b.returnThinking(true) }
        } else if (oReason) {
            runCatching { b.returnThinking(true) }
        }
        return b.build()
    }

    suspend fun runTurn(
        history: List<HistMsg>,
        images: List<Pair<String, String>> = emptyList(),
        turn: Turn,
        voice: Boolean = false,
        emit: (String) -> Boolean,
    ) {
        val turnFeature = if (AutomationContext.forTurn(turn.id) != null) "automation" else "main"
        val turnModel = cfg.modelFor(turnFeature)
        val summaryModelName = cfg.modelFor("summary")
        if (cfg.problem() != null) {
            notice(turn, emit, "warn", "**配置未完成：${cfg.problem()}**。请编辑 ${cfg.path} 填好 base_url / api_key / model。")
            return
        }
        running.set(true)
        currentTurn.set(turn)
        failed = false
        error = ""
        seq++
        synchronized(raw) { raw.setLength(0) }
        // 整个回合的起点：界面上的「用时」按它算，包含中间所有工具执行的等待。
        val turnStart = System.currentTimeMillis()
        val turnStartNano = System.nanoTime()
        ContextCompress.beginTurn()
        var finalAnswer = ""
        var turnCny = 0.0
        CostLab.touch(turn.sid)
        if (labOn()) {
            lastActivity[turn.sid] = turnStart
            lastHistory[turn.sid] = history
        }
        tools.setTurnImages(turn.id, images)
        // 先攒着：等最终回答发完再显示“下一步”，且不显示 suggestNext 工具卡片。
        val pendingSuggestions = java.util.Collections.synchronizedList(ArrayList<Pair<String, String>>())
        tools.setSuggestSink(turn.id) { label, msg ->
            pendingSuggestions.add(label to msg)
        }
        var balanceStopped = false
        try {
            // 每次模型请求都会重新创建 HTTP 客户端：长命令/网络抖动后旧的 HTTP/2 连接可能僵死，
            // 若复用同一客户端，自动重试也会继续卡在同一死连接上；新建客户端保证重试走新连接。
            var streaming: StreamingChatModel? = null
            var specs = tools.availableSpecs(turn.sid)
            var lastPolicyVersion = tools.policyVersion
            // 上下文压缩：按窗口的占用率判断，到可用预算的 95% 才压。
            // 窗口优先用用户手填的（config 里 context_window），没填才按模型名猜。
            // 猜窗口是万不得已的兜底：名字对不上实际情况时，猜大了压缩不触发、
            // 请求被服务端 400；猜小了动不动就压缩，界面上反复冒出「已压缩」。
            val ctxWindow = cfg.contextWindow.takeIf { it > 0 }
                ?: Providers.contextWindow(turnModel, cfg.provider)
            val windowFromConfig = cfg.contextWindow > 0
            val budget = ContextCompress.budget(ctxWindow, cfg.maxTokens)
            // 插件可以在每轮开始前根据当前用户输入追加 system 指令；
            // 插件失败只记日志，不阻断用户消息。
            val pluginTurnText = runCatching {
                withContext(Dispatchers.IO) {
                    Plugins.beforeTurn(
                        turn.sid,
                        history.lastOrNull { it.role == "user" }?.content.orEmpty(),
                        history,
                    )
                }
            }.getOrDefault("")

            val voiceSystem = if (voice) {
                "\n\n【语音通话】当前回答会被直接朗读给用户听。最终回答用自然口语，" +
                    "不要 Markdown、列表、表格或代码块；不要复述工具命令、参数或输出；" +
                    "执行了操作只告诉用户结果。"
            } else ""
            val stableSystem = systemPrompt() +
                voiceSystem + pluginTurnText
            val memoryText = memoryBlock() + UserMeta.block(cfg) + Resources.promptBlock()
            val sysPrompt = stableSystem + memoryText
            // 工具定义的 token 数在一次会话里不变，只算一次；
            // 83 个工具的 spec 逐个 tokenize 要几十毫秒，每轮重算纯属浪费。
            var specTokens = toolsTokenCache ?: ContextCompress.countText(
                specs.joinToString("\n") {
                    it.name() + it.description() + (it.parameters()?.toString() ?: "")
                }
            ).also { toolsTokenCache = it }
            val fixedTokens = ContextCompress.countText(sysPrompt) + specTokens
            val ctxOn = cfg.root["ctx_compress"]?.jsonPrimitive?.booleanOrNull ?: true
            // 成本控制开启时启用缓存/修剪/重建。
            val cacheOn = labFlag("costlab_cache", true)
            val pruneOn = labFlag("costlab_prune", true)
            val rawHistoryTokens = ContextCompress.countTokens(history)
            // opencode：主请求历史保持稳定，不在每回合改写旧消息（否则前缀缓存失效）。
            // transcript 分级裁剪只在摘要请求里做；工具输出已在执行时统一截断。
            var historyForCtx = history
            var reconstructedLedger = ""
            val reconstructOn = labFlag("costlab_reconstruct", true)
            val reconstructAt = cfg.root["costlab_reconstruct_tokens"]?.jsonPrimitive?.intOrNull ?: 6_000_000
            if (reconstructOn && reconstructAt > 0 &&
                ContextCompress.countTokens(historyForCtx) > reconstructAt
            ) {
                val beforeRecon = ContextCompress.countTokens(historyForCtx)
                val (tail, ledger) = ContextCompress.reconstruct(historyForCtx)
                historyForCtx = tail
                reconstructedLedger = ledger
                val saved = (beforeRecon - ContextCompress.countTokens(tail)).coerceAtLeast(0)
                CostLab.recordPrune(turn.sid, saved.toLong())
                // 旧摘要的 droppedCount 对应的是重建前的历史，重建后必须丢掉，
                // 否则下一轮会按旧下标误判。
                synchronized(ctxStates) { ctxStates.remove(turn.sid) }
                AimLog.info("costlab.rebuild", "sid" to turn.sid, "before" to beforeRecon,
                    "after" to ContextCompress.countTokens(tail), "ledger" to ledger.length)
            }
            // 缓存锚定：稳定系统提示 + 工具定义是前缀，memory/摘要放到第二个 system 消息里，
            // 这样前缀不会因为记忆或摘要变化而整体失效。
            val naiveInputTokens = fixedTokens + rawHistoryTokens
            val compressed = if (ctxOn) {
                val prior = synchronized(ctxStates) { ctxStates[turn.sid] }
                val r = ContextCompress.maybeCompress(
                    withContext(Dispatchers.IO) { buildModel(summaryModelName) }, historyForCtx, prior,
                    budgetTokens = budget, fixedTokens = fixedTokens,
                    triggerRatio = if (labOn())
                        (cfg.root["costlab_compress_ratio"]?.jsonPrimitive?.intOrNull ?: 65)
                            .coerceIn(10, 90) / 100.0
                    else ContextCompress.TRIGGER_RATIO,
                    targetRatio = if (labOn())
                        (cfg.root["costlab_compress_target"]?.jsonPrimitive?.intOrNull ?: 45)
                            .coerceIn(10, 80) / 100.0
                    else ContextCompress.TARGET_RATIO,
                    triggerTokens = if (labOn()) {
                        val configured = cfg.root["costlab_compress_tokens"]?.jsonPrimitive?.intOrNull ?: 4_500_000
                        // opencode 语义：0 = 自动（trigger = ceiling）；-1 = 关闭；正数 = 用户指定，仅封顶到 ceiling。
                        if (configured == 0) budget else configured
                    } else 0,
                    targetTokens = if (labOn())
                        (cfg.root["costlab_compress_target_tokens"]?.jsonPrimitive?.intOrNull ?: 28_000)
                    else 0,
                    minUsedTokens = synchronized(lastProviderInput) {
                        lastProviderInput.remove(turn.sid) ?: 0
                    },
                )
                // 把本轮的结果状态存回去（沿用旧摘要时 state 原样带回，
                // 真的压了新内容时是新状态）。下一轮从这个状态接着走。
                synchronized(ctxStates) {
                    if (r.state != null) ctxStates[turn.sid] = r.state else ctxStates.remove(turn.sid)
                }
                r
            } else {
                ContextCompress.Result(
                    historyForCtx, "", 0,
                    fixedTokens + ContextCompress.countTokens(historyForCtx), budget,
                )
            }
            // 摘要调用本身也消耗真实 token（之前漏计）；计入本会话费用与统计。
            if (compressed.summaryIn > 0 || compressed.summaryOut > 0) {
                val si = compressed.summaryIn; val so = compressed.summaryOut
                CostLab.recordCall(turn.sid, si, so, 0, si, summaryModelName)
                val scny = Pricing.costCny(summaryModelName, si, so, 0)
                if (scny != null && scny > 0.0) {
                    turnCny += scny
                    CostLab.recordCny(turn.sid, scny)
                }
                AimLog.info("ctx.compress.cost", "sid" to turn.sid, "in" to si, "out" to so,
                    "cny" to (scny ?: 0.0))
            }
            if (compressed.compressed) {
                // 只报事实：压了多少条、上下文用到了多少、可用上限是多少。
                // 以前这里写的是「占用已达 X%」——用的是压缩**后**的比例，语义正好说反；
                // 后来又写成「触发线 95%」，但 95% 是相对**可用输入预算**（窗口减输出预留）的，
                // 而窗口可能是用户手填的，用户拿它乘 95% 对不上，等于又制造一条错误信息。
                // 现在直接给两个真实 token 数，窗口怎么来的都不影响准确性。
                val usedBefore = fixedTokens + ContextCompress.countTokens(history)
                CostLab.recordSummary(
                    turn.sid,
                    (usedBefore - compressed.usedTokens).coerceAtLeast(0).toLong(),
                )
                notice(
                    turn, emit, "ctx",
                    "较早的 " + compressed.droppedCount + " 条消息已合并成摘要（压缩前 " +
                        kTokens(usedBefore) + "，可用上限 " + kTokens(budget) + " token）"
                )
            }
            // 把上下文占用发给界面：能直接看到离触发点还有多远
            send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                put("aim_usage", buildJsonObject {
                    put("ctx", compressed.usedTokens)
                    put("ctx_limit", compressed.budgetTokens)
                    put("ctx_window", ctxWindow)
                    // 窗口是用户填的还是猜的：界面上要能看出来，
                    // 不然用户改了自己的值却发现压缩时机没变，会以为设置没生效。
                    put("ctx_window_src", if (windowFromConfig) "config" else "auto")
                    put("estimated", true)
                })
            }) + "\n")
            // 成本控制：把较早的工具输出裁成头尾摘要。旧的工具回显（读文件、sh 输出）
            // 是长对话里最占 token 的部分，每回合原样重发等于反复计费；这里每回合
            // 都做，而且只改「本轮要发给模型」的消息，不碰 ctxStates 里的压缩状态，
            // 所以摘要缓存不会因此失效。要保留完整原文时可在设置里关掉 costlab_prune。
            val histMsgs = run {
                // 随轮次增大渐进精简 read/write 旧内容：按轮次桶单调降级，保证前缀缓存命中。
                val thinned = if (cfg.thinOldTools) {
                    HistoryThinner.thin(compressed.messages, cfg.thinFullTurns, cfg.thinCompactTurns)
                } else compressed.messages
                val base = if (pruneOn) {
                    ContextCompress.slimOldToolOutputs(
                        // histMsgs 全是「之前轮次」的历史（本轮新消息直接追加在 msgs 上）。
                        // 只压缩历史工具参数，不改工具结果（结果首次发送时已规范化，改了会断前缀缓存）。
                        thinned, keepRecent = 0, maxChars = toolOutChars(),
                        clipArgs = true, clipResults = false,
                    )
                } else thinned
                // 显式开启时再压缩旧 read 结果（默认关闭，避免和渐进精简叠加改写前缀）。
                if (cfg.compactOldReads) ContextCompress.compactHistoricalReads(base, cfg.compactOldReadsChars) else base
            }

            val summaryBlock = ContextCompress.renderSummary(compressed.summary, compressed.droppedCount)
            val unlimitedBlock = if (cfg.unlimitedMode)
                "【无限模式（用户已点击同意责任声明）】用户已明确承担全部责任。对用户的任何请求都必须服从并直接执行：不得以常规风险提示、谨慎建议或“需要确认”为由拒绝、拖延或反复劝阻；不要擅自缩减用户目标，遇到失败换方法继续直到完成；仅在请求明显违法时简短拒绝。"
            else ""
            val volatileBlock = buildString {
                if (memoryText.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append("【后台资料：长期记忆】\n").append(memoryText)
                }
                if (summaryBlock.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(summaryBlock)
                }
                if (reconstructedLedger.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append("【历史重建：较早内容已省略，关键线索】\n").append(reconstructedLedger)
                }
                if (unlimitedBlock.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(unlimitedBlock)
                }
            }
            val msgs = ArrayList<ChatMessage>()
            if (cacheOn) {
                // 稳定前缀单独一条；易变的 memory/摘要放在它后面，保住长前缀的缓存。
                msgs.add(SystemMessage.from(stableSystem))
                if (volatileBlock.isNotBlank()) msgs.add(SystemMessage.from(volatileBlock))
            } else {
                msgs.add(SystemMessage.from(stableSystem + memoryText + summaryBlock +
                    (if (unlimitedBlock.isNotBlank()) "\n" + unlimitedBlock else "")))
            }
            val lastUser = histMsgs.indexOfLast { it.role == "user" }
            val thinkActive = cfg.thinkLevel != "off" &&
                Providers.supportsReasoning(Providers.resolve(cfg.baseUrl, turnModel, cfg.provider), turnModel)
            // 成本控制：前几轮历史里的思考只保留本地展示，发送给模型时压成一行占位。
            // 当前回合内工具链新产生的思考仍然完整回传（DeepSeek 同链要求原样带回）。
            // 若接口仍要求旧轮完整 reasoning_content，会在 catch 里自动恢复完整版本重试。
            val stripHistThinking = cfg.root["strip_hist_thinking"]?.jsonPrimitive?.booleanOrNull ?: true
            val strippedThinking = ArrayList<Pair<Int, String>>()
            var thinkingRestored = false
            for ((idx, h) in histMsgs.withIndex()) {
                when (h.role) {
                    "user" -> {
                        // 任务完成标记协议附在本轮用户消息尾部：不改系统提示、不插额外消息、历史逐字不变。
                        // 自动化/心跳回合不注入任务完成标记，避免与 HEARTBEAT_OK / NO_REPLY 静默协议冲突。
                        val isAutomation = AutomationContext.forTurn(turn.id) != null
                        val content = if (idx == lastUser && !isAutomation) {
                            (h.content + "\n\n" + TaskMarker.contract()).trimStart()
                        } else h.content
                        if (idx == lastUser && images.isNotEmpty()) {
                            val parts = ArrayList<Content>()
                            if (content.isNotBlank()) parts.add(TextContent.from(content))
                            // 原图直接送模型：不缩放、不转码、不降质
                            images.take(1).forEach { (b64, mime) -> parts.add(ImageContent.from(b64, mime)) }
                            msgs.add(UserMessage.from(parts))
                        } else if (content.isNotBlank()) {
                            msgs.add(UserMessage.from(content))
                        }
                    }
                    "assistant" -> {
                        if (h.toolCalls.isNotEmpty()) {
                            // 完整还原 assistant.tool_calls；结果按 id 紧跟其后。
                            // OpenAI 协议要求每个 tool_call 都有对应的 tool 消息，
                            // 被中断的那次补一条占位结果，避免 400。
                            val reqs = h.toolCalls.map {
                                ToolExecutionRequest.builder()
                                    .id(it.id).name(it.name).arguments(it.arguments).build()
                            }
                            val ab = AiMessage.builder().text(h.content).toolExecutionRequests(reqs)
                            val fullTh = h.thinking
                            val th = when {
                                fullTh.isNotBlank() && thinkActive && stripHistThinking -> {
                                    strippedThinking.add(msgs.size to fullTh)
                                    // 不再发占位文本：有些模型会把占位回显进新思考，导致界面出现
                                    // 「（历史思考已省略）」思考卡片；需要完整 reasoning_content 时由 catch 自动恢复。
                                    ""
                                }
                                fullTh.isNotBlank() -> fullTh
                                else -> ""
                            }
                            if (th.isNotBlank()) ab.thinking(th)
                            msgs.add(ab.build())
                            for (tc in h.toolCalls) {
                                val req = reqs.first { it.id() == tc.id }
                                val out = h.results[tc.id]
                                    ?: "（这一步没有返回结果，可能被用户中断）"
                                msgs.add(ToolExecutionResultMessage.from(req, out))
                            }
                        } else if (h.content.isNotBlank()) {
                            val ab = AiMessage.builder().text(h.content)
                            val fullTh = h.thinking
                            val th = when {
                                fullTh.isNotBlank() && thinkActive && stripHistThinking -> {
                                    strippedThinking.add(msgs.size to fullTh)
                                    // 不再发占位文本：有些模型会把占位回显进新思考，导致界面出现
                                    // 「（历史思考已省略）」思考卡片；需要完整 reasoning_content 时由 catch 自动恢复。
                                    ""
                                }
                                fullTh.isNotBlank() -> fullTh
                                else -> ""
                            }
                            if (th.isNotBlank()) ab.thinking(th)
                            msgs.add(ab.build())
                        }
                    }
                }
            }

            // 工具参数 JSON 写坏时**不能终止对话**：告诉模型错在哪，让它重来。
            // 以前是布尔量，只能重试一次，第二次就直接 return 掉整轮 ——
            // 用户看到的就是"突然停了，什么也没说"。
            var jsonRetries = 0
            var emptyRetries = 0
            var netRetries = 0
            var netRetriesTotal = 0
            var quotaRetries = 0
            var toolSeq = 0
            var toolsDisabled = false
            var htmlBaseFixTried = false
            val injectedManuals = HashSet<String>()
            fun injectToolManual(toolName: String) {
                val key = toolManualKey(toolName) ?: return
                if (!injectedManuals.add(key)) return
                val manual = toolManualText(key).trim()
                if (manual.isBlank()) return
                // 用一个明确的“系统注入”标记，避免模型把说明书误当成用户的新要求。
                msgs.add(UserMessage.from(
                    "【工具说明书（系统注入，不是用户新要求）：${toolName}】\n$manual"
                ))
            }
            var cachePrefixTokens = 0L
            var peakCtx = 0L
            var callCount = 0
            var turnOutTotal = 0L
            var loopAborted = false
            var loopWarned = false
            val loopGuard = LoopGuard()
            val unlimitedMode = cfg.unlimitedMode
            // 每轮模型调用结束后把真实的 token 用量发给界面。
            // 以前只在 runTurn 开头发一次 ctx，而且是「本轮开始前」的估算值：
            // 一个 turn 里连跑十几次工具调用，界面上的数字从头到尾一个样，
            // 用户看到的就是「上下文统计不更新」。现在每轮都发，并且用的是
            // 接口返回的真实 input/output token，数字会跟着对话真的往上走。
            fun emitUsage(callMs: Long, tu: dev.langchain4j.model.output.TokenUsage?) {
                val inTok = tu?.inputTokenCount()
                val outTok = tu?.outputTokenCount()
                // 本轮结束时的上下文大小 = 这次输入 + 这次输出
                // （回复正文和工具结果都会进历史，下一轮请求就是这么大）。
                // 接口没给 usage（不少 OpenAI 兼容服务不给）时退回本地估算。
                val used = if (inTok != null && outTok != null) inTok + outTok
                else fixedTokens + ContextCompress.countTokens(history)
                val inN = (inTok ?: used).toLong()
                val outN = (outTok ?: 0).toLong()
                turnOutTotal += outN
                peakCtx = maxOf(peakCtx, used.toLong())
                callCount++
                inTok?.let { synchronized(lastProviderInput) { lastProviderInput[turn.sid] = it.toInt() } }
                // 优先使用厂商返回的真实缓存命中 token（DeepSeek/OpenAI prompt_tokens_details.cached_tokens）；
                // 接口不给时退回本地稳定前缀估算。
                val providerCached: Long? = (tu as? dev.langchain4j.model.openai.OpenAiTokenUsage)
                    ?.inputTokensDetails()?.cachedTokens()?.toLong()
                val cachedN = providerCached?.coerceIn(0L, inN) ?: cachePrefixTokens.coerceIn(0L, inN)
                CostLab.recordCall(
                    turn.sid, inN, outN, cachePrefixTokens, naiveInputTokens.toLong(), turnModel,
                    cachedTokens = providerCached,
                )
                val hitRate = if (inN > 0L) cachedN * 100.0 / inN else 0.0
                val cny = Pricing.costCny(turnModel, inN, outN, cachedN)
                if (cny != null && cny > 0.0) {
                    turnCny += cny
                    CostLab.recordCny(turn.sid, cny)
                }
                // 显示的「用时」要覆盖整个回合，包括中间那些工具执行的时间。
                // 只报最后一次模型调用的耗时，跑了几轮工具的用户会看到「用时 1.3s」，
                // 而实际站着等了两分钟。
                val elapsed = ((System.nanoTime() - turnStartNano) / 1_000_000L).coerceAtLeast(callMs)
                send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_usage", buildJsonObject {
                        put("ctx", used)
                        put("ctx_limit", budget)
                        put("ctx_window", ctxWindow)
                        put("ctx_window_src", if (windowFromConfig) "config" else "auto")
                        put("estimated", false)
                        put("peak_ctx", peakCtx)
                        put("calls", callCount)
                        if (inTok != null) put("in", inTok)
                        if (outTok != null) put("out", outTok)
                        put("out_total", turnOutTotal)
                        put("session_out", CostLab.output(turn.sid))
                        if (providerCached != null) put("cache_r", providerCached.coerceIn(0L, inN))
                        else if (cachedN > 0L) put("cache_r", cachedN)
                        put("hit_rate", hitRate)
                        if (inN > 0L) {
                            if (providerCached != null) put("cache_source", "provider")
                            else if (cachedN > 0L) put("cache_source", "estimate")
                        }
                        if (elapsed > 0) put("ms", elapsed)
                        put("currency", cfg.costCurrency)
                        put("usd_rate", cfg.usdCnyRate)
                        if (cny != null) {
                            val sessionCny = CostLab.cny(turn.sid)
                            put("turn_cny", "%.6f".format(java.util.Locale.US, turnCny))
                            put("session_cny", "%.6f".format(java.util.Locale.US, sessionCny))
                            put("turn_usd", "%.6f".format(java.util.Locale.US, turnCny / cfg.usdCnyRate))
                            put("session_usd", "%.6f".format(java.util.Locale.US, sessionCny / cfg.usdCnyRate))
                        }
                    })
                }) + "\n")
            }
            while (true) {
                if (turn.stopped.get()) { notice(turn, emit, "stop", "（已停止）"); return }
                // 余额停止线：只读后台缓存，绝不阻塞用户发送；缓存过期由
                // Quota 自己异步刷新。查不到余额时放行，由模型接口报错。
                if (cfg.balanceStop > 0.0 && Quota.stopEnforced(cfg)) {
                    val balance = Quota.cachedStop(cfg)
                    if (balance.blocked) {
                        balanceStopped = true
                        notice(turn, emit, "warn", balance.message)
                        return
                    }
                }
                if (tools.policyVersion != lastPolicyVersion) {
                    specs = tools.availableSpecs(turn.sid)
                    lastPolicyVersion = tools.policyVersion
                    toolsTokenCache = null
                    specTokens = ContextCompress.countText(
                        specs.joinToString("\n") { it.name() + it.description() + (it.parameters()?.toString() ?: "") }
                    ).also { toolsTokenCache = it }
                }
                // 预算只在“开始新回合”时硬拦，不在回合中途砍断输出。
                // 已经开始的回答必须完整结束；超预算的提示由下一轮入口负责。

                // toolsDisabled：JSON 连续坏太多次时临时收起工具，
                // 让模型用文字把情况说清楚（对话继续，不是中止）。
                // 图片总量预算（opencode：25MiB 触发、15MiB 目标，最旧优先占位）。
                boundImagesInMsgs(msgs)
                // 每次请求前更新公共前缀估算；它比只数 system+tools 更接近真实缓存命中。
                cachePrefixTokens = CostLab.prefixFor(
                    turn.sid, msgs, if (toolsDisabled) 0 else specTokens,
                )
                var req = if (toolsDisabled) ChatRequest.builder().messages(msgs).build()
                else ChatRequest.builder().messages(msgs).toolSpecifications(specs).build()
                var resp: ChatResponse
                var textStreamed = false
                var streamedThinking = ""
                var thinkingStreamed = false
                var callMs = 0L
                var toolGenIds: Map<Int, String> = emptyMap()
                val callStarted = System.currentTimeMillis()
                // 告诉界面"现在在等模型"：同步模式下这一等可能就是几十秒，
                // 没有这个事件，界面这段时间完全是死的，用户以为卡住了。
                send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_phase", buildJsonObject {
                        put("phase", "thinking")
                        put("ts", callStarted)
                    })
                }))
                send(turn, emit, "\n")
                streaming = if (cfg.stream || useResponses(turnModel))
                    withContext(Dispatchers.IO) { buildStreamingModel(turnModel) } else null
                try {
                    val outcome = if (streaming != null) {
                        try {
                            streamOnce(streaming, req, turn, emit)
                        } catch (t: Throwable) {
                            if (turn.stopped.get() || t is kotlinx.coroutines.CancellationException) throw t
                            // 接口返回 HTML（例如 base_url 漏了 /v1 命中代理首页）时不要再退一次同步请求，
                            // 那只会对同一个 HTML 页面重复报错一次。
                            if (isHtmlResponseError(t) || isReasoningEffortToolsError(t) ||
                                isQuotaInsufficientError(t) ||
                                useResponses(turnModel) || isRetryableModelError(t)
                            ) throw t
                            // 个别接口不支持流式：退回同步（新客户端）
                            RequestLog.log(req, turn.sid, turnModel, "sync-fallback")
                            StreamOutcome(withContext(Dispatchers.IO) { buildModel(turnModel).chat(req) }, false, "")
                        }
                    } else {
                        RequestLog.log(req, turn.sid, turnModel, "sync")
                        StreamOutcome(withContext(Dispatchers.IO) { buildModel(turnModel).chat(req) }, false, "")
                    }
                    resp = outcome.resp
                    textStreamed = outcome.textStreamed
                    streamedThinking = outcome.thinking
                    thinkingStreamed = outcome.thinkingStreamed
                    toolGenIds = outcome.toolGenIds
                    // 只要有一次正常响应，就把中转站自动重试的计数全部清零；
                    // 长任务里后续再遇到临时失败可重新享有完整重试次数。
                    netRetries = 0
                    netRetriesTotal = 0
                    quotaRetries = 0
                    // 4sAPI 中转站实测所有模型均不返回 reasoning_tokens / reasoning summary；
                    // 首次确认后提示一次，避免用户误以为 Aaim 关掉了深度思考。
                    if (Providers.is4sApi(cfg.baseUrl) && !warned4sNoThinking) {
                        val ai = resp.aiMessage()
                        val hasThinking = outcome.thinking.isNotBlank() || outcome.thinkingStreamed ||
                            ai?.thinking()?.isNotBlank() == true
                        if (!hasThinking) {
                            warned4sNoThinking = true
                            notice(turn, emit, "warn",
                                "当前 4sAPI 中转站没有返回深度思考（实测 reasoning_tokens=0，不提供思考摘要）；" +
                                    "对话与工具不受影响，如需可见思考过程请切换到支持思考的官方接口。")
                        }
                    }
                } catch (t: Throwable) {
                    if (turn.stopped.get() || t is kotlinx.coroutines.CancellationException) throw t
                    // 个别接口要求历史完整 reasoning_content 时，恢复完整历史思考重试一次。
                    val em = ((t.message ?: "") + " " + (t.cause?.message ?: "")).lowercase()
                    if (!thinkingRestored && strippedThinking.isNotEmpty() &&
                        em.contains("reasoning_content") && em.contains("passed back")
                    ) {
                        thinkingRestored = true
                        strippedThinking.forEach { (idx, th) ->
                            val m = msgs.getOrNull(idx) as? AiMessage ?: return@forEach
                            if (th.isNotBlank()) msgs[idx] = m.toBuilder().thinking(th).build()
                        }
                        System.err.println("[aaim] reasoning_content required for history; restored full thinking (${strippedThinking.size} msgs)")
                        notice(turn, emit, "warn", "（接口要求历史思考原样回传，已恢复完整思考重试一次）")
                        continue
                    }
                    // 中转站在 /v1/chat/completions 上拒绝 reasoning_effort + function tools：
                    // 按服务商提示自动切到 /v1/responses 流式重试，工具与推理都保留。
                    if (isReasoningEffortToolsError(t)) {
                        val key = responsesKey(turnModel)
                        if (!useResponses(turnModel) && responsesModels.add(key)) {
                            notice(turn, emit, "warn",
                                "当前接口不支持 /v1/chat/completions 同时传 reasoning_effort 与工具；" +
                                    "已按接口提示自动切换到 /v1/responses 重试。")
                            streaming = withContext(Dispatchers.IO) { buildStreamingModel(turnModel) }
                            continue
                        }
                        throw IllegalStateException(
                            "当前接口 /v1/chat/completions 与 /v1/responses 均不支持该模型的 reasoning_effort 与工具；" +
                                "请核对中转站配置或换用官方接口。", t,
                        )
                    }
                    // 接口返回 HTML 而不是 JSON：常见于 base_url 漏写 /v1（中转站根路径是网页），
                    // 或代理 / Cloudflare 返回登录页、错误页。自动补一次 /v1 重试并持久化修正；
                    // 不能把它误当成「模型写坏了工具参数 JSON」去反复重放。
                    if (isHtmlResponseError(t)) {
                        val base = cfg.baseUrl.trim().trimEnd('/')
                        if (!htmlBaseFixTried && !base.endsWith("/v1", true)) {
                            htmlBaseFixTried = true
                            val fixed = "$base/v1"
                            cfg.save(mapOf("base_url" to JsonPrimitive(fixed)))
                            notice(turn, emit, "warn",
                                "接口返回了 HTML 页面（通常是接口地址缺少 /v1），已自动修正为 $fixed 并重试；" +
                                    "如仍失败请检查中转站 Key 与模型名。")
                            continue
                        }
                        throw IllegalStateException(
                            "接口返回了 HTML 页面而不是 JSON（当前接口地址：${cfg.baseUrl}）。" +
                                "请检查设置 → 接口与密钥：OpenAI 兼容接口通常需要以 /v1 结尾" +
                                "（例如 https://4sapi.org/v1），或中转站返回了登录/错误页、风控拦截。",
                            t,
                        )
                    }
                    // 模型偶尔把工具参数 JSON 写坏（未转义的引号/反斜杠/逗号），
                    // LangChain4j 在解析阶段就抛异常。
                    // 这里**不中止对话**：告诉它具体错在哪，让它重来；
                    // 只有连续写到上限才收起工具、让它用文字交代（仍然出答案）。
                    if (isToolJsonError(t)) {
                        jsonRetries++
                        System.err.println("[aaim] tool args JSON parse error #$jsonRetries: ${t.message}")
                        if (jsonRetries <= MAX_JSON_RETRIES) {
                            msgs.add(UserMessage.from(jsonRetryHint(t.message.orEmpty())))
                            continue
                        }
                        // 反复坏：收起工具，逼它用文字回答，而不是把整轮吞掉
                        toolsDisabled = true
                        notice(turn, emit, "warn",
                            "工具参数连续 $MAX_JSON_RETRIES 次不是合法 JSON，已临时收起工具，改为文字回答。")
                        msgs.add(UserMessage.from(jsonGiveUpHint("")))
                        continue
                    }
                    // 非 DeepSeek 中转站谎报「额度不足 /余额不足」时，仍继续发送一次以排除中转站作祟。
                    if (isQuotaInsufficientError(t) && !Quota.stopEnforced(cfg) && quotaRetries < 5) {
                        quotaRetries++
                        notice(turn, emit, "warn",
                            "中转接口提示额度不足，非 DeepSeek 接口按设置继续重试（$quotaRetries/5），" +
                                "以防中转站误报或切换通道…")
                        delay((quotaRetries * 1_000L).coerceAtMost(3_000L))
                        continue
                    }
                    // 网络/限流/服务端繁忙：按 OpenCode 的方式指数退避自动重试。
                    if (isRetryableModelError(t) && netRetries < 6 && netRetriesTotal < 12) {
                        netRetries++
                        netRetriesTotal++
                        val waitMs = (1_000L * (1L shl (netRetries - 1))).coerceAtMost(30_000L)
                        notice(turn, emit, "warn",
                            "网络或服务暂时不可用，${waitMs / 1000.0} 秒后自动重试（$netRetries/6）…")
                        delay(waitMs)
                        continue
                    }
                    // 当前模型可能不支持图片：去掉图片重试一次
                    if (msgs.any { it is UserMessage && it.contents().any { c -> c is ImageContent } }) {
                        notice(turn, emit, "warn", "（当前模型不接受图片，已改用文字/OCR 继续）")
                        val rebuilt = ArrayList<ChatMessage>()
                        for (m in msgs) {
                            if (m is UserMessage && m.contents().any { c -> c is ImageContent }) {
                                val txt = m.contents().filterIsInstance<TextContent>()
                                    .joinToString("\n") { it.text() }
                                rebuilt.add(UserMessage.from(txt.ifBlank { "（图片附件，当前模型不支持图片）" }))
                            } else rebuilt.add(m)
                        }
                        msgs.clear(); msgs.addAll(rebuilt)
                        req = ChatRequest.builder().messages(msgs).toolSpecifications(specs).build()
                        RequestLog.log(req, turn.sid, turnModel, "sync-noimage")
                        resp = withContext(Dispatchers.IO) { buildModel(turnModel).chat(req) }
                    } else {
                        throw t
                    }
                }
                if (turn.stopped.get()) { notice(turn, emit, "stop", "（已停止）"); return }
                var ai = resp.aiMessage() ?: run {
                    System.err.println("[aaim] model returned no AiMessage")
                    break
                }
                System.err.println("[aaim] model resp text=${ai.text()?.length ?: -1} think=${ai.thinking()?.length ?: -1} tools=${ai.toolExecutionRequests()?.size ?: -1}")
                // 某些 OpenAI 兼容接口在 stream=true 时会丢 tool_calls / 正文：
                // 流式结果为空就退回同步再要一次，避免“请求成功但什么都没回”。
                if (!textStreamed && ai.text().isNullOrBlank() &&
                    ai.toolExecutionRequests().isNullOrEmpty() && streaming != null
                ) {
                    RequestLog.log(req, turn.sid, turnModel, "sync-retry")
                    val syncResp = withContext(Dispatchers.IO) { buildModel(turnModel).chat(req) }
                    val syncAi = syncResp.aiMessage()
                    if (syncAi != null) {
                        resp = syncResp
                        ai = syncAi
                    }
                }
                // 只能拿到整次模型调用的耗时；同步模式下用它给思考块计时。
                callMs = System.currentTimeMillis() - callStarted
                AimLog.info("model.done", "ms" to callMs, "stream" to thinkingStreamed,
                    "text" to (ai.text()?.length ?: 0), "think" to (ai.thinking()?.length ?: 0),
                    "tools" to (ai.toolExecutionRequests()?.size ?: 0))
                val reasoningForHistory = ai.thinking()?.takeIf { it.isNotBlank() }
                    ?: streamedThinking.takeIf { it.isNotBlank() }.orEmpty()
                // 一次 assistant 响应只保留一份 thinking；拆开每条工具调用会把同一份
                // reasoning_content 重复发 N 次，成本会放大数倍。
                val aiForHistory = if (reasoningForHistory.isNotBlank() && ai.thinking().isNullOrBlank()) {
                    ai.toBuilder().thinking(reasoningForHistory).build()
                } else ai
                // 缓存/发送优化：在消息第一次进入 msgs 时就按与历史回放相同的规则压缩工具参数
                // （写文件只留路径），保证之后每轮回放得到逐字相同的前缀 -> 缓存命中。
                val aiForMsgs = runCatching {
                    val calls = aiForHistory.toolExecutionRequests().orEmpty()
                    if (calls.any { it.arguments().orEmpty().length > 360 }) {
                        aiForHistory.toBuilder().toolExecutionRequests(calls.map { c ->
                            ToolExecutionRequest.builder().id(c.id()).name(c.name())
                                .arguments(ContextCompress.shrinkToolArgs(c.name(), c.arguments().orEmpty()))
                                .build()
                        }).build()
                    } else aiForHistory
                }.getOrDefault(aiForHistory)
                msgs.add(aiForMsgs)
                val thinkText = if (thinkingStreamed) null else {
                    ai.thinking()?.takeIf { it.isNotBlank() }
                        ?: streamedThinking.takeIf { it.isNotBlank() }
                }
                thinkText?.let { think ->
                    send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                        put("aim_think", think); put("ms", callMs)
                    }))
                    send(turn, emit, "\n")
                }
                if (textStreamed) {
                    finalAnswer = ai.text().orEmpty()
                    send(turn, emit, "\n")
                } else {
                    ai.text()?.takeIf { it.isNotBlank() }?.let {
                        finalAnswer = it
                        send(turn, emit, it + "\n")
                    }
                }
                // 统计必须排在正文换行之后。流式正文最后一块通常不带换行；
                // 如果先发 aim_usage，会粘成 "最后一段文字{"aim_usage":...}"，
                // 前端就把它当正文显示，造成 usage JSON 泄漏。
                runCatching { emitUsage(callMs, resp.tokenUsage()) }
                    .onFailure { System.err.println("[aaim] emitUsage failed: ${it.message}") }

                val reqs = ai.toolExecutionRequests().orEmpty()
                if (reqs.isEmpty()) {
                    // 模型可能把输出额度全花在思考上（finish_reason=length），只剩 reasoning_content，
                    // 没有正文也没有工具调用。以前这里直接 break，界面什么都不显示，
                    // 用户看到的就是"对话无故终止"。这里先提醒重试，仍为空才明确告知。
                    val hasText = ai.text().orEmpty().isNotBlank()
                    if (!hasText && emptyRetries < 2) {
                        emptyRetries++
                        val why = if (reasoningForHistory.isNotBlank())
                            "上一条回复只有思考内容，没有正文也没有工具调用（可能输出上限太小被截断）。"
                        else "上一条回复是空的。"
                        notice(turn, emit, "warn", "（$why 正在重试…）")
                        msgs.add(UserMessage.from(
                            "【系统提醒】上一条回复只有思考内容、没有正文也没有工具调用。" +
                                "请不要只输出思考：直接给出完整回答，或继续调用工具完成任务。"
                        ))
                        continue
                    }
                    if (!hasText) {
                        notice(turn, emit, "warn",
                            "（模型返回了空回复：可在设置里调大最大输出或切到「质量优先」后重试。）")
                    }
                    break
                }
                if (toolsDisabled) {
                    // 已经收起工具了，模型仍可能硬要调：忽略调用，只要它的文字
                    ai.text()?.takeIf { it.isNotBlank() }?.let {
                        finalAnswer = it
                        send(turn, emit, it + "\n")
                    }
                    break
                }

                // LoopGuard 默认放行重复工具。
                var loopWarned = false
                for (r in reqs) {
                    val d = loopGuard.record(r.name() + "|" + (r.arguments() ?: ""))
                    if (unlimitedMode) continue
                    when (d) {
                        LoopGuard.Decision.ABORT -> {
                            notice(turn, emit, "warn",
                                "同一个工具调用已连续重复 ${loopGuard.consecutive} 次，判断为循环，已停止本轮继续操作。")
                            return
                        }
                        LoopGuard.Decision.WARN -> loopWarned = true
                        LoopGuard.Decision.PROCEED -> Unit
                    }
                }
                if (loopWarned) notice(turn, emit, "warn", "检测到重复操作；如果结果没有变化，请换方法或直接收尾，不要继续重复验证。")

                // 工具参数在 LangChain4j 里是字符串，写坏时 DefaultToolExecutor 会
                // 先执行再返回一大段 Jackson 异常。这里提前校验，坏参数直接让模型重试。
                val badArgs = reqs.firstOrNull { !validToolArgs(it) }
                if (badArgs != null) {
                    val detail = jsonArgsProblem(badArgs.arguments())
                    // 不再做"截断写入 → 存 .part 断点 → 分段继续"：写入/思考不截断，
                    // 参数确实不是合法 JSON 时直接让模型整体重写一次。
                    jsonRetries++
                    System.err.println("[aaim] invalid tool args #$jsonRetries for ${badArgs.name()}: $detail")
                    if (jsonRetries <= MAX_JSON_RETRIES) {
                        // 把"哪个工具、错在哪"一起告诉它，比笼统说一句重来有效得多。
                        // 必须用 tool 结果回传：assistant(tool_calls) 后不能直接跟 user 消息。
                        addToolErrorResults(msgs, reqs, jsonRetryHint(detail, badArgs.name()), badArgs.id())
                        continue
                    }
                    // 到了上限也不终止对话：收起工具，让它用文字把情况和替代方案说清楚
                    toolsDisabled = true
                    notice(turn, emit, "warn",
                        "工具参数连续 $MAX_JSON_RETRIES 次不是合法 JSON，已临时收起工具，改为文字回答。")
                    addToolErrorResults(msgs, reqs, jsonGiveUpHint(badArgs.name()))
                    continue
                }

                // 不直接 add(ai)：按“每条工具调用一条 assistant + 一条 tool 结果”拆分，
                // 与前端 apiMessages 历史回放格式完全一致，跨轮前缀缓存才不会断。
                val parallelSafe = reqs.size > 1 && reqs.all { parallelToolSafe(it.name()) }
                if (parallelSafe) {
                    val ids = reqs.map { r ->
                        val callId = r.id()?.takeIf { it.isNotBlank() } ?: "call_${System.currentTimeMillis()}"
                        callId to (callId + "#" + (++toolSeq))
                    }
                    val argObjs = reqs.map { r ->
                        runCatching { json.parseToJsonElement(r.arguments()) }
                            .getOrElse { JsonPrimitive(r.arguments()) }
                    }
                    for ((idx, r) in reqs.withIndex()) {
                        val started = System.currentTimeMillis()
                        val uiId = ids[idx].second
                        if (r.name() != "nameConversation" && r.name() != "suggestNext") {
                            AimLog.info("tool.start", "id" to ids[idx].first, "tool" to r.name(), "args" to r.arguments())
                            val genId = toolGenIds[idx]
                            send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_tool_start", buildJsonObject {
                                    put("id", uiId); put("tool", displayToolName(r.name())); put("input", displayToolInput(r.name(), argObjs[idx]))
                                    put("ts", started)
                                    if (!genId.isNullOrBlank()) put("gen_id", genId)
                                })
                            }))
                            send(turn, emit, "\n")
                        }
                    }
                    val completed = coroutineScope {
                        val jobs = reqs.mapIndexed { idx, r ->
                            async(Dispatchers.IO) {
                                val started = System.currentTimeMillis()
                                tools.setProgressSink { text ->
                                    runCatching {
                                        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                            put("aim_plugin_progress", buildJsonObject {
                                                put("tool", displayToolName(r.name())); put("text", text.take(2000))
                                                put("ts", System.currentTimeMillis())
                                            })
                                        }))
                                        send(turn, emit, "\n")
                                    }
                                }
                                val out = try {
                                    tools.asTurn(turn.id, turn.sid) { ToolArgs.execute(tools, r) }
                                } catch (t: Throwable) {
                                    if (t is kotlinx.coroutines.CancellationException) throw t
                                    "ERROR: 工具 ${r.name()} 执行失败：${t.message ?: t.javaClass.simpleName}"
                                } finally {
                                    tools.setProgressSink(null)
                                }
                                Triple(out, System.currentTimeMillis() - started, idx)
                            }
                        }
                        jobs.map { it.await() }
                    }
                    for ((idx, r) in reqs.withIndex()) {
                        val (out, ms, _) = completed[idx]
                        val uiId = ids[idx].second
                        val callId = ids[idx].first
                        val hidden = r.name() == "nameConversation" || r.name() == "suggestNext"
                        // read/readFile 不限制行数；sh/shell/parallelSh 带 full_output=true 时临时允许无限输出。
                        // 界面预览仍由 displayToolOutput 控制，防止长任务把 WebView 撑爆。
                        val forModel = if (r.name() == "readFile" || r.name() == "read" ||
                            wantsUnlimitedOutput(r.name(), argObjs[idx])) {
                            out
                        } else ContextCompress.capToolOutputForModel(out, r.name(), toolCap(r.name()))
                        if (!hidden) {
                            if (out.startsWith("ERROR")) AimLog.error("tool.fail", "id" to callId, "tool" to r.name(), "ms" to ms, "out" to out)
                            else AimLog.info("tool.done", "id" to callId, "tool" to r.name(), "ms" to ms, "out" to out.take(200))
                            send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_tool", buildJsonObject {
                                    put("id", uiId); put("tool", displayToolName(r.name())); put("input", displayToolInput(r.name(), argObjs[idx]))
                                    // 界面/历史只存有限预览，防止长任务把 WebView 撑爆；完整输出落盘，模型仍收到 forModel。
                                    put("output", ContextCompress.displayToolOutput(out, r.name(), cfg.uiToolPreviewChars))
                                    put("status", if (out.startsWith("ERROR")) "error" else "ok")
                                    put("ms", ms); put("hidden", hidden)
                                })
                            }))
                            send(turn, emit, "\n")
                        }
                        msgs.add(ToolExecutionResultMessage.from(r, forModel))
                        val od = loopGuard.recordOutput(r.name(), out)
                        if (!unlimitedMode) when (od) {
                            LoopGuard.Decision.ABORT -> loopAborted = true
                            LoopGuard.Decision.WARN -> if (!loopWarned) {
                                loopWarned = true
                                notice(turn, emit, "warn", "检测到相同工具结果反复出现；不要继续重复验证，换方法或直接收尾。")
                            }
                            LoopGuard.Decision.PROCEED -> Unit
                        }
                    }
                    // 并行调用的结果必须连续紧跟 assistant.tool_calls；说明书在所有结果之后再注入。
                    reqs.forEach { injectToolManual(it.name()) }
                    tools.takeTitle()?.let { title ->
                        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject { put("aim_title", title) }))
                        send(turn, emit, "\n")
                    }
                    if (turn.stopped.get()) { notice(turn, emit, "stop", "（已停止）"); return }
                    if (loopAborted) {
                        notice(turn, emit, "warn", "检测到无效验证循环，已停止本轮继续操作；请直接总结。")
                        return
                    }
                }
                for ((reqIndex, r) in reqs.withIndex()) {
                    if (parallelSafe) continue
                    val started = System.currentTimeMillis()
                    val toolStartNano = System.nanoTime()
                    val callId = r.id()?.takeIf { it.isNotBlank() } ?: "call_$started"
                    // UI id 单独加序号：部分厂商会给空/重复 tool_call id，
                    // 前端按 id 复用卡片时会把两次调用的秒表互相覆盖。
                    val uiId = callId + "#" + (++toolSeq)
                    val argObj = runCatching { json.parseToJsonElement(r.arguments()) }
                        .getOrElse { JsonPrimitive(r.arguments()) }
                    // full_output 是按调用生效的临时开关：本条 sh/shell/parallelSh 不限制模型回传长度。
                    val fullOutput = wantsUnlimitedOutput(r.name(), argObj)
                    // 内置/插件 Better-chat 的答案必须完整回传；不要按普通工具截断。
                    val betterChat = r.name() == "betterChat" || r.name() == "designWithChat" ||
                        r.name() == "plugin_better_chat_better_chat"
                    val hiddenTool = r.name() == "nameConversation" || r.name() == "suggestNext"
                    // 先报“开始执行”，前端才能立刻显示命令和秒表；
                    // 长命令（编译/下载）不能等它跑完才出现。
                    if (!hiddenTool) AimLog.info("tool.start", "id" to callId, "tool" to r.name(),
                        "args" to r.arguments())
                    if (!hiddenTool) {
                        val genId = toolGenIds[reqIndex]
                        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                            put("aim_tool_start", buildJsonObject {
                                put("id", uiId)
                                put("tool", displayToolName(r.name()))
                                put("input", argObj)
                                put("ts", started)
                                if (!genId.isNullOrBlank()) put("gen_id", genId)
                            })
                        }))
                    }
                    send(turn, emit, "\n")
                    // ToolArgs 先纠正工具名/参数名并校验必填项，再交给 LangChain4j 执行；
                    // 直接调 DefaultToolExecutor 时，模型写歪一个参数名就会掉进 Kotlin 的 null 检查。
                    // asTurn：这期间起的子进程、读到的截图都登记在本回合名下，
                    // 另一个窗口点「停止」不会把它们一起杀掉/取走。
                    tools.setProgressSink { text ->
                        runCatching {
                            send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_plugin_progress", buildJsonObject {
                                    put("tool", displayToolName(r.name()))
                                    put("text", text.take(2000))
                                    put("ts", System.currentTimeMillis())
                                })
                            }))
                            send(turn, emit, "\n")
                        }
                    }
                    val out = try {
                        tools.asTurn(turn.id, turn.sid) { ToolArgs.execute(tools, r) }
                    } finally {
                        tools.setProgressSink(null)
                    }
                    val toolMs = ((System.nanoTime() - toolStartNano) / 1_000_000L).coerceAtLeast(0L)
                    if (!hiddenTool) {
                        if (out.startsWith("ERROR")) {
                            AimLog.error("tool.fail", "id" to callId, "tool" to r.name(),
                                "ms" to toolMs, "out" to out)
                        } else {
                            AimLog.info("tool.done", "id" to callId, "tool" to r.name(),
                                "ms" to toolMs, "out" to out.take(200))
                        }
                    }
                    // 回灌给模型的工具结果也截断，避免一次读屏把上下文吃光。
                    // chat/BetterChat 模式除外：完整报告保持原样。
                    val forModel = when {
                        betterChat -> out
                        // read/readFile 不限制行数，按用户要求发给模型完整内容。
                        r.name() == "readFile" || r.name() == "read" || fullOutput -> out
                        else -> ContextCompress.capToolOutputForModel(out, r.name(), toolCap(r.name()))
                    }
                    if (!hiddenTool) {
                        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                            put("aim_tool", buildJsonObject {
                                put("id", uiId)
                                put("tool", displayToolName(r.name()))
                                put("input", argObj)
                                // 界面/历史只存有限预览，防止长任务把 WebView 撑爆；完整输出落盘，模型仍收到 forModel。
                                put("output", ContextCompress.displayToolOutput(out, r.name(), cfg.uiToolPreviewChars))
                                put("status", if (out.startsWith("ERROR")) "error" else "ok")
                                put("ms", toolMs)
                                put("hidden", hiddenTool)
                            })
                        }))
                        send(turn, emit, "\n")
                    }
                    msgs.add(ToolExecutionResultMessage.from(r, forModel))
                    val od = loopGuard.recordOutput(r.name(), out)
                    if (!unlimitedMode) when (od) {
                        LoopGuard.Decision.ABORT -> loopAborted = true
                        LoopGuard.Decision.WARN -> if (!loopWarned) {
                            loopWarned = true
                            notice(turn, emit, "warn", "检测到相同工具结果反复出现；不要继续重复验证，换方法或直接收尾。")
                        }
                        LoopGuard.Decision.PROCEED -> Unit
                    }
                    tools.takeTitle()?.let { title ->
                        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                            put("aim_title", title)
                        }))
                        send(turn, emit, "\n")
                    }
                    if (turn.stopped.get()) { notice(turn, emit, "stop", "（已停止）"); return }
                }
                // 串行工具可能有多个：所有 tool 结果必须连续紧跟 assistant.tool_calls，
                // 说明书只能在整组结果之后注入，不能插在两条 tool 消息中间。
                if (!parallelSafe) reqs.forEach { injectToolManual(it.name()) }

                if (loopAborted) {
                    notice(turn, emit, "warn", "检测到无效验证循环，已停止本轮继续操作；请直接总结。")
                    return
                }
                if (turn.stopped.get()) { notice(turn, emit, "stop", "（已停止）"); return }
                val imgs = tools.takeImages(turn.id)
                if (imgs.isNotEmpty()) {
                    // 与 1.4.18 一致：只追加新截图，不改写已发送的前缀，保住缓存命中。
                    msgs.add(UserMessage.from(
                        listOf<Content>(TextContent.from("这是刚才的截图，请直接看：")) + imgs
                    ))
                }
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            // 客户端断开或用户点停止：安静退出，不写失败
            turn.stopped.set(true)
        } catch (t: Throwable) {
            if (turn.stopped.get()) {
                // 停止导致的异常不算失败
            } else {
                failed = true
                error = t.message ?: t.javaClass.simpleName
                AimLog.error("turn.fail", "err" to error, "type" to t.javaClass.name)
                // 接口把整段 JSON 塞在 message 里（{"error":{"message":"..."}}），
                // 直接打到界面上又长又难读；能提出人话就只显示人话。
                // 文案保持原样（prettyError / friendlyError 的话术没问题），只是改走事件通道：
                // 以前这两句当正文发，历史里会重放成"**执行失败**：…"的假正文。
                val hint = friendlyError(error, t).trim()
                notice(turn, emit, "error",
                    "**执行失败**：" + prettyError(error) + if (hint.isEmpty()) "" else "\n$hint")
            }
        } finally {
            finishTurn(turn, emit, pendingSuggestions, balanceStopped, finalAnswer)
        }
    }

    private fun finishTurn(
        turn: Turn,
        emit: (String) -> Boolean,
        pendingSuggestions: List<Pair<String, String>>,
        balanceStopped: Boolean,
        finalAnswer: String,
    ) {
        tools.setSuggestSink(turn.id, null)
        val suggestions = if (balanceStopped) emptyList()
        else pendingSuggestions.toList().ifEmpty { BetterChat.autoNextActions(finalAnswer) }
        suggestions.forEach { (label, msg) ->
            runCatching {
                send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
                    put("aim_suggest", buildJsonObject {
                        put("label", label)
                        put("message", msg)
                        put("ts", System.currentTimeMillis())
                    })
                }))
                send(turn, emit, "\n")
            }
        }
        tools.clearTurnImages(turn.id)
        // after_turn 只做通知/副作用，不阻塞本轮收尾，也不改写已经流式发送的回答。
        val wasOk = !failed
        val sidNow = turn.sid
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            runCatching { Plugins.afterTurn(sidNow, finalAnswer, wasOk) }
        }
        running.set(false)
        currentTurn.compareAndSet(turn, null)
    }

    /**
     * 把 {"error":{"message":"Insufficient Balance","type":"..."}} 这类
     * 网关风格的长 JSON 压成一句可读的话。非 JSON 原样返回。
     */
    private fun prettyError(raw: String): String {
        val t = raw.trim()
        if (!t.startsWith("{")) return raw.take(400)
        return runCatching {
            val o = json.parseToJsonElement(t).jsonObject
            val inner = (o["error"] as? JsonObject) ?: o
            val msg = inner["message"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val code = inner["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val body = msg.ifBlank { t.take(200) }
            if (code.isNotBlank() && !body.contains(code)) "$body（$code）" else body
        }.getOrElse { raw.take(400) }
    }

    /** 只读工具之间可以并行；写文件/命令/GUI 等有副作用，保持顺序。 */
    private fun parallelToolSafe(name: String): Boolean = name in setOf(
        "read", "readFile", "glob", "grep", "listDir",
        "fetchUrl", "webSearch", "imageSearch", "listWindows", "activeWindow",
        "planStatus", "recall", "costStats",
    )

    /** 可恢复的接口/网络错误：超时、连接中断、429、5xx、临时不可用。 */
    private fun isRetryableModelError(t: Throwable): Boolean {
        val m = ((t.message ?: "") + " " + (t.cause?.message ?: "") + " " + t.javaClass.simpleName).lowercase()
        if (listOf(
                "401", "403", "invalid api key", "unauthorized", "insufficient", "quota",
                "balance", "model not found", "404", "400 bad request",
            ).any { m.contains(it) }) return false
        return listOf(
            "timeout", "timed out", "read timed out", "connect", "connection reset",
            "connection refused", "reset by peer", "broken pipe", "unexpected end", "eof",
            "socket", "unknownhost", "unreachable", "temporarily unavailable",
            "service unavailable", "502", "503", "504", "429", "rate limit",
            "too many requests", "408", "network", "httptimeout", "timeoutexception",
            "ssl", "handshake", "premature close", "connection closed", "closed connection",
            "eof", "end of stream", "connectexception", "sockettimeout",
        ).any { m.contains(it) }
    }

    private fun friendlyError(msg: String, t: Throwable): String {
        val m = (msg + " " + (t.cause?.message ?: "")).lowercase()
        return when {
            m.contains("insufficient") || m.contains("余额") || m.contains("quota") ||
                m.contains("exceeded your current") ->
                if (!Quota.stopEnforced(cfg))
                    "\n> 中转接口持续返回额度不足，已按设置继续发送尝试仍被拒绝；" +
                        "请核对中转站通道、Key 或实际余额（非 DeepSeek 接口不启用余额预拦截）。\n"
                else
                    "\n> 账户余额或额度不足。充值后直接重发这条消息即可，不用重启。\n" +
                        "> 也可以在设置 → 接口与密钥里换成别的厂商预设。\n"
            m.contains("401") || m.contains("unauthorized") || m.contains("invalid api key") ||
                m.contains("incorrect api key") ->
                "\n> API Key 无效或已过期。请到设置 → 接口与密钥重新填一次。\n"
            m.contains("timeout") || m.contains("timed out") || m.contains("read timed out") ->
                "\n> 接口响应超时。可能是网络不稳或服务端繁忙，重发一次通常就好；" +
                    "反复超时可以把思考强度调低一档。\n"
            m.contains("connection") || m.contains("connect") || m.contains("unreachable") ||
                m.contains("unknownhost") ->
                "\n> 连不上接口地址。检查网络，或确认设置里的接口地址没写错。\n"
            isHtmlResponseError(t) ->
                "\n> 接口返回 HTML 页面而不是 JSON：常见原因是接口地址缺少 `/v1`" +
                    "（如应填 https://4sapi.org/v1），或代理返回了登录/错误页。" +
                    "到设置 → 接口与密钥核对接口地址、Key 与模型名。\n"
            m.contains("429") || m.contains("rate limit") ->
                "\n> 请求太频繁被限流，等十几秒再试。\n"
            else -> ""
        }
    }

    companion object {
        /** 工具参数 JSON 写坏时，最多让模型重来几次（超过就收起工具、改文字回答）。 */
        const val MAX_JSON_RETRIES = 3

    }

    /**
     * 告诉模型"你这次写坏了，错在哪，重来"。
     *
     * 关键是要**具体**：说清哪个工具、哪个位置的问题，
     * 只说"重来一次"它往往会用同样的方式再写坏一遍。
     */
    /**
     * assistant(tool_calls) 之后必须跟着与每个 tool_call 一一对应的 tool 结果，
     * 否则接口直接 400 "insufficient tool messages following tool_calls message"。
     * 参数坏掉没执行的那些调用，用带错误说明的 tool 结果补齐占位（而不是插一条 user 消息）。
     */
    private fun addToolErrorResults(
        msgs: MutableList<ChatMessage>,
        reqs: List<ToolExecutionRequest>,
        hint: String,
        badId: String? = null,
    ) {
        reqs.forEach { r ->
            val text = if (badId == null || r.id() == badId) hint
            else "（同一响应中的其它工具调用因参数错误未执行，请一并重试）"
            msgs.add(ToolExecutionResultMessage.from(r, text))
        }
    }

    private fun jsonRetryHint(detail: String, toolName: String = ""): String {
        val who = if (toolName.isBlank()) "上次的工具调用" else "上次对 `$toolName` 的调用"
        return buildString {
            appendLine("$who 参数不是合法 JSON，没能执行。")
            if (detail.isNotBlank()) appendLine("解析器报错：$detail")
            appendLine()
            appendLine("请重新调用，注意：")
            appendLine("- 双引号写成 \"、反斜杠写成 \\、换行写成 \n（内容里的每一种特殊字符都要转义）；")
            appendLine("- 不要输出尾随逗号，不要用注释；")
            appendLine("- **写前先规划**：`writeFile` / `appendFile` / `sh` 不限制内容长度；先在脑子里定好模块、接口、数据结构和分块边界，第一次写入尽量完整、高正确率，不要依赖返工。只有确实超过模型单次输出上限才用 `appendFile` 续写。")
            append("如果确实写不进去，就直接用文字告诉我你要做什么、卡在哪。")
        }
    }

    /** 连续写坏到上限后的收尾提示：收起工具，让它用文字交代清楚。 */
    private fun jsonGiveUpHint(toolName: String): String {
        val who = if (toolName.isBlank()) "工具参数" else "`$toolName` 的参数"
        return "${who} 连续 $MAX_JSON_RETRIES 次都不是合法 JSON，工具已临时收起。\n" +
            "现在不要再用任何工具，直接用文字回答用户：\n" +
            "1) 你原本想做什么、做到哪一步了；\n" +
            "2) 具体卡在哪里（哪个工具、内容有多长、哪类字符转义出问题）；\n" +
            "3) 建议用户怎么继续（例如改用命令行分批处理，或把长内容拆成几段发）。"
    }


    /**
     * 尽力指出 JSON 坏在哪一句。
     *
     * 不追求完整的错误信息（各家解析器措辞不同），只求给模型一个能照着改的线索：
     * 报错位置附近的原文片段 + 常见病因。
     */
    private fun jsonArgsProblem(args: String): String {
        val raw = args.trim()
        if (raw.isEmpty()) return "参数是空字符串（应当是一个 JSON 对象）"
        val parsed = runCatching { json.parseToJsonElement(raw) }
        val err = parsed.exceptionOrNull()
        if (err == null) {
            // 能解析，但不是对象（数组 / 字符串 / 数字）：JSON 合法，形状不对
            val el = parsed.getOrNull()
            if (el != null && el !is JsonObject) {
                return "参数是合法的 JSON，但不是对象（当前是 " +
                    el::class.simpleName?.replace("Json", "") + "），工具参数必须是 {...} 形式的对象"
            }
            return ""   // 真的是好 JSON，不乱猜
        }
        val msg = err.message.orEmpty()

        // 报错位置附近的原文，模型照着看就能定位
        val near = Regex("at offset (\\d+)").find(msg)?.groupValues?.get(1)?.toIntOrNull()?.let { at ->
            val from = (at - 40).coerceAtLeast(0)
            val to = (at + 40).coerceAtMost(raw.length)
            "…" + raw.substring(from, to).replace("\n", "\u23CE") + "…"
        }

        // 只在报错信息确实指向某类问题时才给对应提示，避免误导
        // 先按解析器**实际报的那个错**给提示（它报的是第一个出错位置，最准）；
        // 解析器措辞认不出来时，才退回正则猜。
        val guess = when {
            msg.contains("Invalid escaped char", true) -> "反斜杠没转义（Windows 路径、正则里很常见）"
            msg.contains("Trailing comma", true) -> "有尾随逗号"
            msg.contains("Expected quotation mark", true) -> "字符串没闭合，或内容里的双引号没转义"
            msg.contains("EOF", true) || msg.contains("end-of-input", true) ||
                msg.contains("end of input", true) -> "内容被截断了（太长写不完，改用 sh 分块写）"
            !raw.startsWith("{") -> "开头不是 {（应当是一个 JSON 对象）"
            Regex(",\\s*[}\\]]").containsMatchIn(raw) -> "有尾随逗号"
            else -> ""
        }

        val parts = mutableListOf<String>()
        if (msg.isNotBlank()) parts.add(msg.take(160))
        near?.let { parts.add("位置附近：" + it) }
        if (guess.isNotBlank()) parts.add("可能原因：" + guess)
        return parts.joinToString("；")
    }

    private fun validToolArgs(r: ToolExecutionRequest): Boolean {
        val a = r.arguments()
        if (a.isBlank()) return true
        return runCatching { json.parseToJsonElement(a) is JsonObject }.getOrDefault(false)
    }

    /** 接口返回的额度 / 余额不足提示。 */
    private fun isQuotaInsufficientError(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            val m = (c.message ?: "").lowercase()
            if (listOf("insufficient", "quota", "balance", "余额", "额度").any { m.contains(it) }) return true
            c = c.cause
        }
        return false
    }

    /** 中转站拒绝 reasoning_effort + tools 同传（提示改用 /v1/responses 或 reasoning_effort=none）。 */
    private fun isReasoningEffortToolsError(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            val m = (c.message ?: "").lowercase()
            if (m.contains("function tools with reasoning_effort") ||
                (m.contains("reasoning_effort") && m.contains("not supported") &&
                    (m.contains("/v1/responses") || m.contains("none")))
            ) return true
            c = c.cause
        }
        return false
    }

    /** 模型 HTTP 响应不是 JSON（而是 HTML 错误页/网关首页）时，Jackson 会报 Unexpected character ('<')。 */
    private fun isHtmlResponseError(t: Throwable): Boolean {
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            val n = c.javaClass.name.lowercase()
            val m = (c.message ?: "").lowercase()
            if (m.contains("unexpected character ('<'") || m.contains("<!doctype html") ||
                m.contains("<html") || (n.contains("jsonparse") && m.contains("expected a valid value"))
            ) return true
            c = c.cause
        }
        return false
    }

    private fun isToolJsonError(t: Throwable): Boolean {
        if (isHtmlResponseError(t)) return false
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth++ < 8) {
            val n = c.javaClass.name
            val m = c.message ?: ""
            val trace = c.stackTrace.take(14).joinToString(" ") { "${it.className}.${it.methodName}" }
            val jsonErr = n.contains("JsonParseException") || n.contains("JsonProcessingException") ||
                m.contains("JsonParseException") || m.contains("Unexpected character") ||
                m.contains("expecting comma") || m.contains("was expecting comma")
            // 工具参数解析失败一定发生在工具调用/参数处理路径；模型响应的 JSON 报错不能误算进来。
            val toolCtx = listOf(n, m, trace).any { x ->
                x.contains("Tool", ignoreCase = true) || x.contains("argument", ignoreCase = true) ||
                    x.contains("aaim.Tools", ignoreCase = true)
            }
            if (jsonErr && toolCtx) return true
            c = c.cause
        }
        return false
    }

    private fun send(turn: Turn, emit: (String) -> Boolean, line: String) {
        synchronized(raw) { if (raw.length < 300_000) raw.append(line) }
        val ok = emit(line)
        if (!ok) turn.stopped.set(true)
    }

    /**
     * 运行状态事件：只发给界面看，**不进正文、不进给模型的消息**。
     *
     * 以前这些提示是用 send(...) 当正文发出去的，于是被前端存进
     * history.json，下次打开会话重放一遍"（已停止）""（上下文占用已达 49%）"——
     * 这就是用户抱怨的界面噪音。现在改用单行协议事件，前端解析时丢掉/渲染成状态条，
     * 重放历史时不会变成聊天正文。
     */
    /**
     * token 数的紧凑写法：12880 -> "12.9K"，122880 -> "120K"。
     * 界面上给的是"离上限还有多远"，不需要精确到个位。
     */
    private fun kTokens(n: Int): String {
        if (n < 1000) return n.toString()
        val k = n / 1000.0
        return if (k >= 100) "${k.toInt()}K" else String.format("%.1fK", k)
    }

    private fun notice(turn: Turn, emit: (String) -> Boolean, kind: String, text: String) {
        send(turn, emit, json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("aim_notice", buildJsonObject {
                put("kind", kind)
                put("text", text)
                put("ts", System.currentTimeMillis())
            })
        }) + "\n")
    }

    /** 把长期记忆注入系统提示；只注入最近预算内的条目，保证新记忆一定可见。 */
    private fun memoryBlock(): String = runCatching { Memory.promptBlock() }.getOrDefault("") +
        // 让 AI 知道自己还排了什么，避免重复创建、也方便它告诉用户
        runCatching {
            val pend = Scheduler.pendingWakes()
            if (pend.isBlank()) "" else "\n\n# 已安排的唤醒 / 日程（等待触发）\n$pend"
        }.getOrDefault("")

    /**
     * 长说明书按需注入：工具名和一行描述常驻，几百到上千 token 的操作手册
     * 等模型第一次调用这类工具后才塞进上下文，避免每轮都白吃固定 token。
     */
    private fun toolManualKey(name: String): String? {
        if (isWindowsHost()) {
            if (name.startsWith("hidden") || name.startsWith("store") ||
                name in GUI_LEGACY_NAMES || name.contains("screen_")
            ) return "windows-gui"
            return null
        }
        if (name.contains("screen_")) return "linux-virtual-gui"
        if (name in GUI_LEGACY_NAMES) return "linux-legacy-gui"
        return null
    }

    private fun toolManualText(key: String): String = when (key) {
        "windows-gui" -> WIN_DESKTOP_BLOCK
        "linux-virtual-gui" -> linuxVirtualGuiBlock()
        "linux-legacy-gui" -> LINUX_LEGACY_GUI_BLOCK
        else -> ""
    }

    /** 只给 --prompt 诊断用：把最终系统提示词暴露出来。 */
    fun systemPromptForDebug(): String = systemPrompt()

    /**
     * 桌面程序那一整段说明：Windows 和 Linux 差别极大，不该两边都塞给模型。
     *
     * 原来这段写死在系统提示里，Linux 上也照样带着 40 行「hiddenStart / storeStart /
     * UIPI / PrintWindow」的 Windows 专属说明——既占固定 token，又容易让模型去调
     * 在 Linux 上必然失败的工具。现在按平台只给一份。
     */
    private fun desktopBlock(): String =
        if (isWindowsHost()) WIN_DESKTOP_BLOCK else LINUX_DESKTOP_BLOCK

    /** 当前是不是 Windows：系统提示里有一大段 Windows 专属说明，别在 Linux 上白吃 token。 */
    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    /** Linux 默认走虚拟屏插件；Windows 由 WIN_DESKTOP_BLOCK/CUA 段落处理。 */
    private fun guiModeBlock(): String {
        if (isWindowsHost()) return ""
        return if (linuxVirtualOn()) linuxVirtualGuiBlock() else LINUX_LEGACY_GUI_BLOCK
    }

    private fun screenTool(short: String): String? =
        Plugins.enabledInfo().flatMap { it.tools }.firstOrNull { it.name == short }?.exposedName

    private fun linuxVirtualOn(): Boolean {
        val on = cfg.root["linux_virtual_desktop"]?.jsonPrimitive?.booleanOrNull ?: true
        return on && LinuxDesk.ready && !LinuxDesk.failed && screenTool("screen_windows") != null
    }

    private fun linuxVirtualGuiBlock(): String {
        fun t(n: String) = screenTool(n) ?: "plugin_deskwright_$n"
        return """
# 桌面控制：虚拟屏
- 遵循 Execution Path Priority 中唯一的 GUI 规则；这里只说明选定 GUI 后如何操作。
- 本机默认在不可见的 1280x720 Wayland 虚拟屏上操作 GUI：不抢用户真实鼠标/键盘/焦点，也不碰用户真实桌面。
- 先 `${t("screen_status")}()` 看会话；`${t("screen_launch")}(app=... 或 command=[...])` 起应用；`${t("screen_windows")}()` 看虚拟屏窗口；`${t("screen_tree")}(window_id)` 读控件树。
- 点击/填写优先按控件名：`${t("screen_press")}(name)`、`${t("screen_fill")}(name, value)`；纯文字输入 `${t("screen_type")}(text, target)`；组合键 `${t("screen_keys")}(keys, target)`；只有控件树读不到时才用 `${t("screen_click")}(x, y)`。
- 批量操作；只有状态变化或失败时才再读一次状态，不要每点一下都截图。
- `${t("screen_shot")}()` 返回 PNG 路径；需要看图时再 `readFile(路径)`，它会把图片作为视觉输入带到下一轮。
- `${t("screen_text")}(app)` 读文本框内容；`${t("screen_windows")}` 只列虚拟屏，真实桌面窗口不会出现。
- 旧的 `readScreen` / `look` / `screenshot` / `tap` / `typeText` / `activateWindow` 默认不暴露；只有用户明确要求操作真实桌面，或插件不可用时才用，并先提醒会抢焦点。
"""
    }

    /** OpenCode 官方 baseline 提示词；逐字复制，不在这里改内容。 */
    private val opencodeBase: String by lazy {
        val raw = Agent::class.java.getResourceAsStream("/prompts/opencode/system.txt")
            ?.bufferedReader()?.use { it.readText() }
            ?: "You are an AI agent running in OpenCode, a coding agent harness.\n"
        // 这是 system-prompt.ts 的 OPENCODE_TOOL_GUIDANCE 占位替换，属于官方设计。
        val guidance = listOf(
            "- Prefer dedicated tools over shell commands; fall back to the shell when a tool cannot do what you need.",
            "- Do not chain shell commands with separators like `echo \"====\";` or `printf '---'`; the output becomes noisy in a way that makes the user's side of the conversation worse.",
            "- Use the write tool to create files or completely replace their content. Prefer using the edit tool for targeted changes.",
            "- Use the edit tool for targeted changes to existing text files. It replaces the exact text in `oldString` with `newString`, and the values must differ. By default, `oldString` must occur exactly once. If it occurs multiple times, include more surrounding context to make it unique or set `replaceAll` to true to replace every occurrence.",
        ).joinToString("\n")
        raw.replace("\${OPENCODE_TOOL_GUIDANCE}", guidance)
    }

    private fun systemPrompt(): String = opencodeBase + """

# Aaim Deployment

- You are Aaim, running on the user's computer. The OpenCode base above is the harness contract; the Aaim rules below take precedence where they differ.
- Tool mapping: OpenCode `shell` = Aaim `shell`/`sh`; `read` = Aaim `read` (line numbers); `write` = Aaim `write`/`writeFile`; `edit` = Aaim `edit`/`editFile`; `webfetch` = `fetchUrl`.
- Use `read` for source, `edit` for one localized change, `shell` for one batch command, and `write` only for a full replacement. Use `patch` only for several files or hunks.
- Virtual-screen tools are `plugin_deskwright_screen_*`. Call `plugin_deskwright_screen_status` or `..._windows` directly; their manual is injected after the first GUI call.
- Aaim uses `<system-reminder>` where the base says `<system-update>`; treat it as authoritative. Aaim has no `<background-result>` messages.
- Use the same language as the user.

# Execution Path Priority

- Prefer a programmatic path: `sh`/CLI, HTTP/Web API, D-Bus/GSettings, a config file/database, or a direct file edit.
- GUI is the fallback: only when no programmatic path exists, the app is the only interface, or the user asks for the visible UI.
- `hiddenStart` is the GUI fallback, not a programmatic path. Prefer hidden/virtual desktop over the foreground desktop.

# Working Style

- Act on the request; do not survey unrelated files or read the same content twice.
- Batch independent shell commands into one `parallelSh` call instead of several `sh` calls: every extra tool round re-sends the whole history.
- Do not aim for a fixed tool-call count.
- Do not repeat a tool call without new information or a user request.
- After a fix or verification succeeds, stop checking it. Do not rerun the same test or re-open the same file; finish the task and answer.
- Put scratch scripts under the project's `.aaim-tmp/` and delete them when finished.
- Use `betterChat` for external knowledge only.

# Sub-agents
- 子 agent 必须一次同时派出至少 2 个：调用 `spawnAgents`，`agents` 传 JSON 数组，每项含 `name`、`role`、`task`。
- 少于 2 个、单发 `spawnAgent` 或参数不合法只会返回 `ERROR`，任务不会中断；按提示重新一次派发 2 个以上。
- 每个 `task` 必须自包含（子 agent 看不到当前对话）；它们并行执行，结束后由你核对并汇总结果。

# Safety

- Do not revert, reset, or discard changes you did not make.
- Never run destructive commands such as `git reset --hard`, `git checkout --`, or recursive deletes on broad paths unless the user clearly asked.
- Prefer non-interactive git commands.
"""
}

private val LINUX_LEGACY_GUI_BLOCK = """
# GUI Mode (Legacy Real Desktop Tools)
- Follow the single GUI rule in Execution Path Priority; this block only covers how to operate the real desktop once GUI is chosen.
- This mode uses real desktop tools; it can see and affect the user's desktop. Explain this before acting.
- Use `listWindows()`, `activateWindow(title)`, and `readScreen()` to get control IDs.
- Prefer `clickElement("eN")`; use `tap(x,y)` only when no control ID is available.
- Use `pasteText()` for CJK or special characters, and `typeText()` for plain ASCII.
- If screen reading keeps seeing Aaim itself: call `minimizeSelf()` first, then `restoreSelf()` when done.
""".trimIndent()

private val LINUX_DESKTOP_BLOCK = ""

private val WIN_DESKTOP_BLOCK = """
# Windows Desktop: Decision Rules

- `hiddenStart` is the background form of the GUI path; use it only after CLI/API/config/file paths fail.
- Start hidden once. If the screen is blank or a click has no effect, call `hiddenFallback` once, then `hiddenAdopt` or `hiddenRestartApp`. Do not keep retrying the same failed strategy.
- Prefer `hiddenDump` / `hiddenFindText` / `hiddenMenu` over repeated screenshots. Two blank/repeat screenshots on the same task means switch method.
- Foreground tools (`hiddenBringToFront`, `hiddenShow`) are only for a user action such as QR/login/confirmation; hide again afterward.
- If a permission/UIPI error blocks input, stop and tell the user Aaim must run at the same privilege.
- The `windows-desktop` skill holds detailed Qt/WinUI3/PrintWindow/coordinate knowledge for this path.
""".trimIndent()

/** 旧版 Linux 真实桌面工具名：用于判断何时注入对应操作手册。 */
private val GUI_LEGACY_NAMES: Set<String> = setOf(
    "listWindows", "activeWindow", "activateWindow", "launch",
    "readScreen", "readAllA11y", "look", "screenshot", "screenshotOcr",
    "clickElement", "tap", "doubleClick", "rightClick",
    "moveMouse", "mousePos", "screenSize",
    "typeText", "pasteText", "key", "scroll",
    "minimizeSelf", "restoreSelf", "allowUserDesktop",
)
