package aaim

import com.knuddels.jtokkit.Encodings
import com.knuddels.jtokkit.api.Encoding
import com.knuddels.jtokkit.api.EncodingType
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/**
 * 上下文压缩：对话快撑满模型上下文窗口时，把「较早的那部分」压成摘要。
 *
 * 触发条件按**模型真实上下文窗口**算，而不是固定字符数：
 *   已用 token ≥ (窗口 - 输出预留) × 0.95
 * 也就是说离撑爆只剩 5% 时才开始压，尽量把完整的近期对话留给模型。
 *
 * 几个刻意的设计：
 *  - **摘要进系统提示，不伪造消息**。包成 user 消息会让模型以为用户真说过，
 *    容易顺着编；放进系统提示是「背景资料」，语义准确。
 *  - **按 HistMsg 整条丢**。工具调用与结果在同一条里（results 挂在上面），
 *    整条丢弃永远不会出现「有 tool_calls 但没有对应 tool 结果」的 400。
 *  - **缓存摘要**。每轮重新摘要等于每轮多花一次大模型调用；
 *    用「已压缩条数 + 这段内容指纹」判断，历史没变就复用。
 *  - **压到水位线以下**，不是只留固定条数。否则压完立刻又超，反复摘要。
 */
object ContextCompress {

    /** 触发比例：占满可用预算的 95% 时开始压缩。 */
    const val TRIGGER_RATIO = 0.95

    /** 压缩后的目标水位：降到可用预算的 50%，留足后续几轮的空间。 */
    const val TARGET_RATIO = 0.50

    /** 无论怎么压，至少保留最近这么多条原文。 */
    const val KEEP_RECENT = 6

    /** opencode：保留给回复和摘要的最小窗口；reserve 取窗口 15% 与它的较大值。 */
    const val RESERVE_SHARE = 0.15
    const val RESERVE_MIN = 16_000
    /** opencode：摘要输出至少要有这么多空间，避免刚压完就超。 */
    const val SUMMARY_OUTPUT_FLOOR = 32_000

    /**
     * 跨轮保留的压缩状态。
     *
     * **这是"每次发送都压缩"那个 bug 的修法核心**：前端每轮上传的都是**完整历史**
     * （它不知道服务端压过），所以如果服务端不记住"我已经把前 N 条压成摘要了"，
     * 每轮都会重新判定占用、重新摘要一遍 —— 而且因为历史更长，
     * 每轮丢的条数和摘要内容都不同，指纹缓存必然失效，等于每轮多烧一次大模型调用。
     */
    data class CompressState(
        /** 已压缩掉的条数（历史前缀长度）。 */
        val droppedCount: Int,
        /** 那段前缀在当时的总 token 数，用于校验"前缀没变"。 */
        val headTokens: Int,
        /** 压缩出来的摘要。 */
        val summary: String,
    )

    data class Result(
        val messages: List<HistMsg>,
        val summary: String,
        /** 一共压掉了多少条（含以前压的）。用于界面上"已压缩 N 条"。 */
        val droppedCount: Int,
        /** 压缩后估算的上下文占用（token），用于界面显示。 */
        val usedTokens: Int = 0,
        /** 可用输入预算（token）。 */
        val budgetTokens: Int = 0,
        /** **本轮**新压掉的条数。0 = 只是沿用之前的摘要，没有真的干活。 */
        val newlyDropped: Int = 0,
        /** 本轮结束后的压缩状态，调用方要按会话存下来，下一轮传回来。 */
        val state: CompressState? = null,
        /** 摘要调用本身消耗的输入/输出 token（要计入本任务费用）。 */
        val summaryIn: Long = 0,
        val summaryOut: Long = 0,
    ) {
        /** 是否**本轮真的压缩了**（决定要不要弹那条提示）。
            以前写成 droppedCount>0，于是沿用旧摘要也会反复提示"已压缩"。 */
        val compressed: Boolean get() = newlyDropped > 0
        val ratio: Double get() = if (budgetTokens > 0) usedTokens.toDouble() / budgetTokens else 0.0
    }

    // ------------------------------------------------------------ token 计数

    private val encoding: Encoding by lazy {
        runCatching {
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE)
        }.getOrElse { Encodings.newDefaultEncodingRegistry().getEncoding(EncodingType.CL100K_BASE) }
    }

    /** 纯文本的 token 数。CL100K 对中英文都按字节切分，估算够用。 */
    fun countText(text: String): Int =
        if (text.isEmpty()) 0 else runCatching { encoding.countTokens(text) }.getOrElse {
            // 兜底：中文 1 字≈1 token，英文 4 字符≈1 token
            text.length / 2
        }

    /**
     * 同一条消息在压缩决策里会被 countTokens 扫很多次（原始历史、剪枝后、
     * 压缩计划、摘要状态）。按**对象身份**缓存每条消息的 token 数，避免
     * 对同一份长工具输出反复分词。每个回合开始时清一次，避免跨轮持有旧消息。
     */
    private val tokenCache = java.util.Collections.synchronizedMap(
        java.util.IdentityHashMap<HistMsg, Int>()
    )

    fun beginTurn() {
        tokenCache.clear()
    }

    private fun messageTokens(h: HistMsg): Int {
        synchronized(tokenCache) { tokenCache[h]?.let { return it } }
        var n = countText(h.content) + 8          // 8 是每条消息的结构开销
        h.toolCalls.forEach { c ->
            n += countText(c.name) + countText(c.arguments) + 12
            h.results[c.id]?.let { n += countText(it) }
        }
        synchronized(tokenCache) { tokenCache[h] = n }
        return n
    }

    /** 一组历史占用的 token 数（含工具调用名、参数、结果）。 */
    fun countTokens(list: List<HistMsg>): Int = list.sumOf { messageTokens(it) }

    /** 用于复用摘要的指纹：已压缩条数 + 这段内容的 token 数。 */
    fun fingerprint(list: List<HistMsg>, n: Int): String {
        val head = list.subList(0, n.coerceAtMost(list.size))
        return "$n:${countTokens(head)}"
    }

    /**
     * opencode 的 ceiling = 窗口 - reserve。
     * reserve = max(窗口 15%, 16000, min(maxOutput, 32000))：
     * 1M 窗口留 150K，约 850K 才自动压缩；128K 窗口留 32K，约 96K 触发。
     */
    fun budget(contextWindow: Int, maxOutput: Int): Int {
        if (contextWindow <= 0) return 0
        val reserve = maxOf(
            (contextWindow * RESERVE_SHARE).toInt(),
            RESERVE_MIN,
            maxOutput.coerceAtMost(SUMMARY_OUTPUT_FLOOR).coerceAtLeast(0),
        )
        return (contextWindow - reserve).coerceAtLeast(1)
    }

    /** 是否该压缩了：占用达到可用预算的 95%。 */
    fun shouldCompress(
        usedTokens: Int,
        budgetTokens: Int,
        triggerRatio: Double = TRIGGER_RATIO,
    ): Boolean = budgetTokens > 0 && usedTokens >= (budgetTokens * triggerRatio).toInt()

    /** 距离触发还有多少 token（已超则返回 0）。 */
    fun tokensUntilTrigger(usedTokens: Int, budgetTokens: Int): Int {
        val trigger = (budgetTokens * TRIGGER_RATIO).toInt()
        return (trigger - usedTokens).coerceAtLeast(0)
    }

    // ------------------------------------------------------------ 主入口

    /**
     * 需要时压缩。
     *
     * @param prior        上一轮留下的压缩状态（调用方按会话存着，本轮传回来）。
     *                     传 null 表示这个会话还没压过。**必须跨轮保留**，
     *                     否则前端每轮上传完整历史时会被反复判定超线、反复摘要。
     * @param budgetTokens 可用输入预算（用 [budget] 算）
     * @param fixedTokens  每轮都占的固定开销（系统提示 + 工具定义）
     */
    /**
     * 压缩决策（**纯函数，不调模型**）。
     *
     * 单独抽出来是为了能被直接测试：这个项目里"每轮都压缩"是个代价很高的 bug
     * （每轮多一次大模型调用），必须有自动化断言盯着，不能靠肉眼看界面。
     *
     * @return 决策结果；[Plan.needsSummary] 为 false 表示这轮**不用**调模型。
     */
    data class Plan(
        /** 前多少条已经压过、本轮直接沿用摘要。 */
        val base: Int,
        /** 沿用的旧摘要（可能为空）。 */
        val summary: String,
        /** 按"已压缩后"估的上下文占用。 */
        val used: Int,
        /** 本轮要新压的区间 [dropFrom, dropTo)；相等表示不用压。 */
        val dropFrom: Int,
        val dropTo: Int,
    ) {
        val needsSummary: Boolean get() = dropTo > dropFrom
        /** 本轮新压掉多少条。 */
        val dropNow: Int get() = dropTo - dropFrom
    }

    fun plan(
        list: List<HistMsg>,
        prior: CompressState?,
        budgetTokens: Int,
        fixedTokens: Int = 0,
        keepRecent: Int = KEEP_RECENT,
        triggerRatio: Double = TRIGGER_RATIO,
        targetRatio: Double = TARGET_RATIO,
        /** >0 时用绝对 token 触发；仍然不会超过窗口预算的 95%，防止小窗口永远不触发。 */
        triggerTokens: Int = 0,
        /** >0 时用绝对 token 作为目标水位；最多压到触发线的 80%，避免压完立刻又超。 */
        targetTokens: Int = 0,
        /** 厂商返回的真实输入 token（本地估算常低估图片/工具定义），只用于触发判断。 */
        minUsedTokens: Int = 0,
    ): Plan {
        // ---------- 第一步：能不能沿用上次压出来的摘要 ----------
        // 校验方式：这轮发来的历史里，前 droppedCount 条的 token 总数
        // 和当初摘要时一致 → 前缀没变，摘要依然有效。
        // （不比对全文是因为逐字比对要遍历整段内容，token 总数已足够区分。）
        var base = 0
        var summary = ""
        if (prior != null && prior.droppedCount > 0 && list.size > prior.droppedCount) {
            val headNow = countTokens(list.subList(0, prior.droppedCount))
            if (headNow == prior.headTokens) {
                base = prior.droppedCount
                summary = prior.summary
            }
        }

        val rest = list.subList(base, list.size)
        val summaryTokens = countText(summary)
        val used = fixedTokens + countTokens(rest) + summaryTokens
        // 负数触发线 = 无限上限 = 关闭自动压缩；仍保留已压缩前缀的摘要。
        if (triggerTokens < 0) return Plan(base, summary, used, base, base)
        // 绝对触发线是“用户希望多早压”，但不能早于窗口本身装不下。
        // 小结：摘要先压（默认 45K），账本更晚（默认 120K），账本保留的信息更细。
        val trigger = if (triggerTokens > 0) {
            // opencode：用户触发线只在超过 ceiling 时封顶，不做额外的 1/12 成本截断。
            triggerTokens.coerceAtMost(budgetTokens)
        } else {
            // opencode 自动档就是 ceiling 本身（触发线 = 可用预算）。
            budgetTokens
        }
        val effectiveUsed = maxOf(used, minUsedTokens)
        if (budgetTokens <= 0 || effectiveUsed < trigger) {
            return Plan(base, summary, used, base, base)
        }

        /*
         * 兜底：如果光是「系统提示 + 工具定义 + 已有摘要」就已经吃掉整个预算，
         * 那怎么压历史都压不回水位以下 —— 压了也是白压，而且会变成
         * 「压完仍超线 → 两轮后体积又上来 → 再压」的循环，每轮多烧一次调用。
         * 这种情况直接不压，日志留痕方便排查（通常是 context_window 填小了，
         * 或者设了很长的系统提示/很多工具）。
         */
        if (fixedTokens + summaryTokens >= budgetTokens) {
            AimLog.warn("ctx.skip.futile", "fixed" to fixedTokens,
                "summary" to summaryTokens, "budget" to budgetTokens)
            return Plan(base, summary, used, base, base)
        }

        // ---------- 第二步：确实超线，只压 base 之后的部分 ----------
        if (rest.size <= keepRecent + 2) return Plan(base, summary, used, base, base)

        val target = if (targetTokens > 0) {
            // 目标线必须明显低于触发线，否则会“刚压完又立刻超”。
            targetTokens.coerceAtMost((trigger * 0.8).toInt()).coerceAtLeast(1)
        } else {
            (budgetTokens * targetRatio.coerceIn(0.10, 0.90)).toInt()
        }
        // opencode 默认保留约 15K token 的最近原文，而不是固定 6 条消息。
        val tailLimit = maxOf(
            target - fixedTokens - summaryTokens,
            minOf(15_000, (budgetTokens * 0.4).toInt()),
        )
        val keepTail = pickTail(rest, tailLimit, keepRecent)
        val dropNow = rest.size - keepTail
        if (dropNow <= 0) return Plan(base, summary, used, base, base)
        return Plan(base, summary, used, base, base + dropNow)
    }

    /**
     * 智能上下文节省：每轮都做、不调用模型。
     *
     * 长任务里最占 token 的不是正文，而是**旧的工具输出**（读大文件、命令回显）。
     * 保留最近 [keepRecent] 条完整，较早的工具结果只留头尾，既保住"当时查到了什么"，
     * 又不会让几十万字符的旧输出每轮重复计费。
     */
    fun slimOldToolOutputs(
        list: List<HistMsg>,
        keepRecent: Int = 8,
        maxChars: Int = 1600,
        /** 是否压缩历史工具调用参数（writeFile 的整份文件内容、长 shell 命令）。只改发送给模型的副本。 */
        clipArgs: Boolean = true,
        /**
         * 是否裁剪历史工具结果。为了前缀缓存命中，默认不改已发送过的结果：
         * 结果在首次进入 msgs 时已按 capToolOutputForModel 规范化，之后必须逐字不变。
         */
        clipResults: Boolean = false,
    ): List<HistMsg> {
        val cut = list.size - keepRecent
        if (cut <= 0) return list
        fun clip(v: String): String =
            if (v.length <= maxChars || v.contains("较早的内容已省略")) v
            else v.take(maxChars - 320) + "\n…（较早的内容已省略 " +
                (v.length - maxChars + 320) + " 字）…\n" + v.takeLast(300)
        return list.mapIndexed { i, m ->
            if (i >= cut) return@mapIndexed m
            val slimResults = if (clipResults) m.results.mapValues { (_, v) -> clip(v) } else m.results
            val slimCalls = if (clipArgs && m.toolCalls.isNotEmpty()) {
                m.toolCalls.map { c -> c.copy(arguments = shrinkToolArgs(c.name, c.arguments)) }
            } else m.toolCalls
            m.copy(results = slimResults, toolCalls = slimCalls)
        }
    }

    /**
     * 压缩发给模型的「历史」工具调用参数（本地历史与界面仍保留完整参数）。
     * 长会话里旧 writeFile 参数（整份文件内容）和长 shell 命令每轮都重发，能占到请求的 60%+。
     * 尽量保持 JSON 合法：把超长字符串字段换成短占位；解析不了就整个换成带说明的小 JSON。
     */
    fun shrinkToolArgs(tool: String, raw: String, maxArgChars: Int = 360): String {
        if (raw.length <= maxArgChars) return raw
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw) as? kotlinx.serialization.json.JsonObject
        }.getOrNull()
        if (obj == null) {
            return "{\"_note\":\"历史 ${escJson(tool)} 参数已省略（原 ${raw.length} 字）\"}"
        }
        // 写入/编辑/文件类工具：发送回模型时只保留一行路径（内容已落盘，模型需要时可 read(path)）。
        val pathKeys = listOf("path", "file_path", "filePath", "file", "target", "target_path", "dir", "directory")
        for (k in pathKeys) {
            val v = obj[k]
            if (v is kotlinx.serialization.json.JsonPrimitive && v.isString && v.content.isNotBlank()) {
                return kotlinx.serialization.json.buildJsonObject {
                    put("path", kotlinx.serialization.json.JsonPrimitive(v.content))
                    put("_note", kotlinx.serialization.json.JsonPrimitive("历史 ${tool} 参数已省略，完整内容见该路径"))
                }.toString()
            }
        }
        // 其它（shell 等）：超长字符串字段换短占位，保持 JSON 合法。
        val out = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
        for ((k, v) in obj) {
            when {
                v is kotlinx.serialization.json.JsonPrimitive && v.isString -> {
                    val s = v.content
                    out[k] = if (s.length <= 80) v
                    else kotlinx.serialization.json.JsonPrimitive(s.take(70) + "…[历史参数已省略 ${s.length} 字]")
                }
                v.toString().length <= 120 -> out[k] = v
                else -> out[k] = kotlinx.serialization.json.JsonPrimitive("…[历史参数已省略 ${v.toString().length} 字]")
            }
        }
        var res = kotlinx.serialization.json.JsonObject(out).toString()
        if (res.length > maxArgChars) {
            res = "{\"_note\":\"历史 ${escJson(tool)} 调用参数已省略（原 ${raw.length} 字）\"}"
        }
        return res
    }

    private fun escJson(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * 参考 opencode 的 exchange 级 transcript 裁剪：旧对话按「离现在多远」分级缩短。
     * 只在**回合开始**调用一次，不在工具循环中改写已发送前缀，缓存仍然命中。
     *
     * 级别：
     *  1. 最近的旧消息：工具结果 1250 字、工具参数 2000 字、正文 2000 字；
     *  2. 更早：折叠成一条 assistant 说明，保留工具名和少量参数/结果，不再发完整 tool_calls；
     *  3. 最旧：只留一句「早期步骤已省略」（用户原话仍保留，截断到 2000 字）。
     * 摘要/账本负责保留结论，这里只负责把发给模型的体积压下来。
     */
    fun shapeTranscript(list: List<HistMsg>, keepRecent: Int = 8): List<HistMsg> {
        if (list.size <= keepRecent + 2) return list
        val cut = list.size - keepRecent
        if (cut <= 0) return list
        fun clip(v: String, max: Int): String = when {
            v.length <= max -> v
            max <= 1 -> v.take(max)
            else -> v.take(max - 80) + "…[省略 " + (v.length - max) + " 字]…" + v.takeLast(60)
        }
        return list.mapIndexed { i, m ->
            if (i >= cut) return@mapIndexed m
            val age = cut - i // 1 = 最靠近保留段的旧消息，cut = 最旧
            val third = (cut + 2) / 3
            when {
                age <= third -> m.copy(
                    content = clip(m.content, 2_000),
                    toolCalls = m.toolCalls.map { it.copy(arguments = clip(it.arguments, 2_000)) },
                    results = m.results.mapValues { clip(it.value, 1_250) },
                )
                age <= third * 2 -> {
                    if (m.role == "user") {
                        m.copy(content = clip(m.content, 2_000))
                    } else {
                        val calls = m.toolCalls.take(6).joinToString("；") { c ->
                            c.name + "(" + clip(c.arguments, 800) + ")"
                        }
                        val results = m.results.values.take(3).joinToString("；") { clip(it, 800) }
                        val note = listOf("[早期操作]", m.content, calls, results)
                            .filter { it.isNotBlank() }.joinToString(" ")
                        m.copy(role = "assistant", content = clip(note, 2_000),
                            toolCalls = emptyList(), results = emptyMap())
                    }
                }
                else -> {
                    if (m.role == "user") m.copy(content = clip(m.content, 2_000))
                    else m.copy(role = "assistant", content = "[早期步骤已省略；结论见摘要]",
                        toolCalls = emptyList(), results = emptyMap())
                }
            }
        }
    }

    /**
     * 回合内工具输出裁剪（保留给测试/后续按需启用；当前请求循环不调用它，
     * 因为每步改写已发送前缀会让服务商前缀缓存全部失效）。
     */
    fun slimOldChatToolOutputs(
        msgs: MutableList<dev.langchain4j.data.message.ChatMessage>,
        keepRecent: Int = 4,
        maxChars: Int = 1250,
    ): Long {
        var saved = 0L
        val idx = msgs.indices.filter { msgs[it] is ToolExecutionResultMessage }
        for (i in idx.dropLast(keepRecent)) {
            val m = msgs[i] as ToolExecutionResultMessage
            val text = m.text()
            if (text.length <= maxChars) continue
            val head = maxChars - 300
            val short = text.take(head) + "\n…（较早的工具输出已省略 " +
                (text.length - maxChars) + " 字）…\n" + text.takeLast(280)
            saved += (text.length - short.length).coerceAtLeast(0).toLong()
            msgs[i] = ToolExecutionResultMessage.from(m.id(), m.toolName(), short)
        }
        return saved
    }

    /**
     * 参考 opencode ToolOutput.truncate：单个工具输出最多给模型 2000 行 / 50 KiB。
     * 超出的完整内容落到 ~/.aaim/tool-output/ 文件，只回预览和文件路径；
     * 模型需要后续内容时可以用 read(path, offset) 分页读取，不影响任务。
     */
    fun boundToolOutput(text: String, tool: String = "tool"): String {
        if (text.isEmpty()) return text
        val maxLines = 2_000
        val maxBytes = 50 * 1024
        var lines = 1
        text.forEach { if (it == '\n') lines++ }
        if (lines <= maxLines && text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val dir = java.io.File(System.getProperty("user.home"), ".aaim/tool-output").apply { mkdirs() }
        val f = java.io.File(dir, "${tool.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(20)}-${System.currentTimeMillis()}-${(1000..9999).random()}.log")
        runCatching { f.writeText(text) }
        var bytes = 0
        var count = 1
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            val b = when {
                cp <= 0x7f -> 1
                cp <= 0x7ff -> 2
                cp <= 0xffff -> 3
                else -> 4
            }
            if (bytes + b > maxBytes || (cp == '\n'.code && count >= maxLines)) break
            if (cp == '\n'.code) count++
            bytes += b
            i += n
        }
        val shown = text.substring(0, i).trimEnd('\n')
        val where = if (f.isFile) "完整内容保存到 ${f.absolutePath}，可用 read(path, offset) 分页读取" else "完整内容无法保存"
        return shown + "\n[输出过长，已截断（最多 2000 行 / 50 KiB）；$where]"
    }

    /**
     * 工具输出进入 msgs 时的硬上限（发送侧根治）。
     *
     * 为什么在这里做、而不是发请求前裁剪：DeepSeek 的前缀缓存要求逐字相同的前缀。
     * 回合内每步把已发过的旧输出裁短，会让前缀每步都变，缓存全部失效；
     * 所以在输出**第一次写进 msgs** 时就把体积压下来，之后每一步前缀都稳定且很小。
     * 完整内容落盘，模型需要细节时用 read(path, offset) 分页取。
     */
    fun capToolOutputForModel(text: String, tool: String, maxChars: Int = 800): String {
        if (text.isEmpty() || text.length <= maxChars) return text
        val dir = java.io.File(System.getProperty("user.home"), ".aaim/tool-output").apply { mkdirs() }
        val safe = tool.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(20)
        val f = java.io.File(dir, "$safe-${System.currentTimeMillis()}-${(1000..9999).random()}.log")
        runCatching { f.writeText(text) }
        val where = if (f.isFile) f.absolutePath else "（无法保存完整内容）"
        // 不截断正文：完整输出落盘，发回模型时只给一行文件路径，需要细节时 read(path, offset)。
        return "[完整输出：${where}]"
    }

    /**
     * 主 Agent 历史重建（零模型调用）。
     *
     * 保留最近一段完整消息，把更早的内容压成一份"账本"：谁说了什么、
     * 调用过哪些工具、关键结果是什么。账本由调用方放进易变的 system 块，
     * 不再每轮把几十万 token 的旧原文重复发给模型。
     */
    fun reconstruct(
        list: List<HistMsg>,
        keepRecent: Int = 10,
        ledgerMaxChars: Int = 3200,
    ): Pair<List<HistMsg>, String> {
        if (list.size <= keepRecent + 4) return list to ""
        val tail = list.takeLast(keepRecent)
        val dropped = list.dropLast(keepRecent)
        val ledger = dropped.takeLast(24).joinToString("\n") { h ->
            val who = when (h.role) {
                "user" -> "用户"
                "assistant" -> "助手"
                else -> h.role
            }
            val body = h.content.replace("\n", " ").trim().take(180)
            val tools = h.toolCalls.joinToString("，") { it.name }.take(120)
            val result = h.results.values.firstOrNull()?.replace("\n", " ")?.take(160).orEmpty()
            buildString {
                append("- [").append(who).append("] ").append(body)
                if (tools.isNotBlank()) append("；工具：").append(tools)
                if (result.isNotBlank()) append("；结果：").append(result)
            }
        }.take(ledgerMaxChars)
        return tail to ledger
    }

    /**
     * 空闲压缩：不等上下文撑满，直接把较早的部分压成摘要。
     * 只由实验的空闲调度器调用；失败时返回 null，不影响下一轮。
     */
    suspend fun forceCompress(
        model: ChatModel,
        list: List<HistMsg>,
        prior: CompressState?,
        keepRecent: Int = 6,
    ): Result? {
        if (list.size <= keepRecent + 2) return null
        val dropTo = list.size - keepRecent
        val so = runCatching { summarize(model, list.take(dropTo), prior?.summary ?: "") }.getOrNull()
        val merged = so?.text.orEmpty().trim()
        if (merged.isBlank()) return null
        val tail = list.drop(dropTo)
        val state = CompressState(dropTo, countTokens(list.take(dropTo)), merged)
        return Result(
            tail, merged, dropTo,
            countText(merged) + countTokens(tail), 0,
            newlyDropped = dropTo, state = state,
            summaryIn = so?.inTok ?: 0, summaryOut = so?.outTok ?: 0,
        )
    }

    suspend fun maybeCompress(
        model: ChatModel,
        list: List<HistMsg>,
        prior: CompressState?,
        budgetTokens: Int,
        fixedTokens: Int = 0,
        keepRecent: Int = KEEP_RECENT,
        triggerRatio: Double = TRIGGER_RATIO,
        targetRatio: Double = TARGET_RATIO,
        triggerTokens: Int = 0,
        targetTokens: Int = 0,
        minUsedTokens: Int = 0,
    ): Result {
        val p = plan(
            list, prior, budgetTokens, fixedTokens, keepRecent,
            triggerRatio, targetRatio, triggerTokens, targetTokens, minUsedTokens,
        )

        // 不需要新压：沿用旧摘要（或者压根没到线）。
        // 注意这里 newlyDropped=0 —— 界面不会因为"沿用"而反复弹"已压缩"。
        if (!p.needsSummary) {
            return Result(
                list, p.summary, p.base, p.used, budgetTokens,
                newlyDropped = 0,
                state = if (p.base > 0) CompressState(p.base, countTokens(list.subList(0, p.base)), p.summary) else null,
            )
        }

        val older = list.subList(p.dropFrom, p.dropTo)
        val so = runCatching { summarize(model, older, p.summary) }.getOrNull()
        val merged = so?.text
        if (merged.isNullOrBlank()) {
            // 摘要失败（接口抖动/额度不足）：不丢历史，宁可这一轮先不压
            AimLog.warn("ctx.compress.fail", "drop" to p.dropNow, "used" to p.used, "budget" to budgetTokens)
            return Result(list, p.summary, p.base, p.used, budgetTokens,
                newlyDropped = 0,
                state = prior?.takeIf { p.base > 0 })
        }

        val tail = list.drop(p.dropTo)
        val newState = CompressState(p.dropTo, countTokens(list.subList(0, p.dropTo)), merged)
        AimLog.info(
            "ctx.compress", "dropNow" to p.dropNow, "droppedTotal" to p.dropTo,
            "used" to p.used, "budget" to budgetTokens,
            "trigger" to if (triggerTokens > 0) triggerTokens else (budgetTokens * triggerRatio).toInt(),
            "summary" to merged.length,
        )
        return Result(
            tail, merged, p.dropTo,
            fixedTokens + countTokens(tail) + countText(merged), budgetTokens,
            newlyDropped = p.dropNow, state = newState,
            summaryIn = so?.inTok ?: 0, summaryOut = so?.outTok ?: 0,
        )
    }

    /** 从尾部往前选出要保留的条数：尽量不超过 limit，但至少 keepRecent 条。 */
    private fun pickTail(list: List<HistMsg>, limit: Int, keepRecent: Int): Int {
        var acc = 0
        var n = 0
        for (i in list.indices.reversed()) {
            val t = messageTokens(list[i])
            if (n >= keepRecent && acc + t > limit) break
            acc += t
            n++
        }
        return n.coerceAtLeast(1)
    }

    /**
     * 摘要。
     *
     * @param prior 已有的摘要。非空时把「旧摘要 + 新增对话」**合并成一份**，
     *              而不是简单拼接——拼接会让摘要无限膨胀，
     *              多压几轮后摘要本身就吃掉半个上下文，等于白压。
     */
    private data class SummaryOut(val text: String, val inTok: Long = 0, val outTok: Long = 0)

    /** 按 opencode transcript 级别生成摘要输入：0 完整；1 裁工具输出；2 裁参数；3 只留 user；4 只留最近几条。 */
    private fun buildSummaryBody(older: List<HistMsg>, level: Int): String {
        fun clip(v: String, max: Int): String =
            if (v.length <= max) v else v.take(max) + "…[截断 " + (v.length - max) + " 字]"
        val list = if (level >= 4) older.takeLast(8) else older
        val sb = StringBuilder()
        if (level >= 3) {
            list.forEach { h ->
                if (h.role == "user") sb.append("[用户] ").append(clip(h.content, 2000)).append('\n')
                else if (h.content.isNotBlank()) sb.append("[助手] ").append(clip(h.content, 1000)).append('\n')
            }
            return sb.toString()
        }
        list.forEach { h ->
            val who = when (h.role) { "user" -> "用户"; "assistant" -> "助手"; else -> h.role }
            if (h.content.isNotBlank()) sb.append("[$who] ").append(clip(h.content, 2000)).append('\n')
            if (level <= 1) {
                h.toolCalls.forEach { c ->
                    val a = if (level == 0) 2000 else 1500
                    sb.append("[工具] ").append(c.name).append(' ').append(clip(c.arguments, a)).append('\n')
                    h.results[c.id]?.let { r ->
                        val lim = if (level == 0) 2000 else 1250
                        sb.append("[结果] ").append(clip(r, lim)).append('\n')
                    }
                }
            } else {
                h.toolCalls.take(6).forEach { c ->
                    sb.append("[工具] ").append(c.name).append(' ').append(clip(c.arguments, 800)).append('\n')
                    h.results[c.id]?.let { r -> sb.append("[结果] ").append(clip(r, 800)).append('\n') }
                }
            }
        }
        return sb.toString()
    }

    private suspend fun summarize(model: ChatModel, older: List<HistMsg>, prior: String = ""): SummaryOut =
        withContext(Dispatchers.IO) {
            // opencode 式逐级裁剪，直到摘要输入不超过 12 万字符。
            var body = ""
            for (level in 0..4) {
                body = buildSummaryBody(older, level).take(120_000)
                if (body.length < 120_000 || level == 4) break
            }
            val req = ChatRequest.builder().messages(
                listOf(
                    SystemMessage.from(
                        "你在压缩一段很长的对话记录。按 opencode 的结构输出（可省略不适用的小节）：\n" +
                            "## 目标\n- 用户想完成什么\n" +
                            "## 要求\n- 明确约束、偏好、范围\n" +
                            "## 已决策\n- 已定方案和原因\n" +
                            "## 工作状态\n- 已改文件/路径、已验证的数据、已完成与未完成\n" +
                            "## 阻塞\n- 已知问题、失败的尝试、不要重复踩的坑\n" +
                            "## 下一步\n- 继续任务的具体动作\n" +
                            "## 关键文件\n- 路径与用途\n" +
                            "## 重要上下文\n- 其它必须保留的事实\n\n" +
                            "规则：只写紧凑结论，不写寒暄和重复过程；务必合并旧摘要，不要分成两段。"
                    ),
                    UserMessage.from(
                        if (prior.isBlank()) "以下是需要压缩的早期对话：\n\n$body"
                        else "【已有摘要】\n$prior\n\n【之后新增的对话】\n$body\n\n" +
                            "请把上面两部分**合并成一份**新摘要：保留已有摘要里的结论性事实，" +
                            "再并入新增对话的关键信息，不要写成两段。"
                    ),
                )
            ).build()
            RequestLog.log(req, "", "", "summary")
            val resp = model.chat(req)
            val tu = resp.tokenUsage()
            SummaryOut(
                (resp.aiMessage()?.text() ?: "").trim(),
                (tu?.inputTokenCount() ?: 0).toLong(),
                (tu?.outputTokenCount() ?: 0).toLong(),
            )
        }

    /** 摘要块（直接拼到系统提示后面）。 */
    fun renderSummary(summary: String, dropped: Int): String =
        if (summary.isBlank()) "" else
            "\n\n# 早期对话摘要（已压缩 $dropped 条以节省上下文）\n" +
                "以下内容发生在很久以前，是背景资料；如需细节可以用工具重新查证。\n$summary\n"

    /**
     * 压缩历史回放副本里的旧 read/readFile 工具结果（只影响发送给模型的文本，不改本地历史/界面）。
     * 当前回合新产生的工具结果不在 histMsgs 里，保持完整；下一页需要内容时模型可重新 read。
     */
    fun compactHistoricalReads(list: List<HistMsg>, maxChars: Int = 500): List<HistMsg> {
        val lastUser = list.indexOfLast { it.role == "user" }
        return list.mapIndexed { i, m ->
            if (m.role != "assistant" || m.toolCalls.isEmpty()) return@mapIndexed m
            if (lastUser >= 0 && i >= lastUser) return@mapIndexed m
            val reads = m.toolCalls.filter { it.name == "read" || it.name == "readFile" }.associateBy { it.id }
            if (reads.isEmpty() || m.results.isEmpty()) return@mapIndexed m
            var changed = false
            val nr = m.results.mapValues { (id, out) ->
                val tc = reads[id]
                if (tc != null && out.length > maxChars) {
                    changed = true
                    val path = runCatching {
                        (Json.parseToJsonElement(tc.arguments) as? JsonObject)
                            ?.get("path")?.jsonPrimitive?.contentOrNull
                    }.getOrNull().orEmpty().take(160)
                    "[历史 read 输出已压缩：原 ${out.length} 字符" +
                        (if (path.isNotBlank()) "，文件 $path" else "") +
                        "；需要内容请重新调用 read（limit<50）]"
                } else out
            }
            if (changed) m.copy(results = nr) else m
        }
    }

    /** 界面/历史展示用的工具输出上限：长任务时避免 WebView 堆积几十万字符 DOM 节点而崩溃；完整原文落盘。 */
    /** 界面/历史展示用工具输出：默认 maxChars=0 即显示完整结果（配置 ui_tool_preview_chars 可再限幅）。 */
    fun displayToolOutput(text: String, tool: String = "tool", maxChars: Int = 0): String {
        if (text.isEmpty() || maxChars <= 0 || text.length <= maxChars) return text
        val dir = java.io.File(System.getProperty("user.home"), ".aaim/tool-output").apply { mkdirs() }
        val safe = tool.replace(Regex("[^A-Za-z0-9_.-]"), "_").take(20)
        val f = java.io.File(dir, "ui-$safe-${System.currentTimeMillis()}-${(1000..9999).random()}.log")
        runCatching { f.writeText(text) }
        val where = if (f.isFile) f.absolutePath else "（无法保存完整内容）"
        val head = text.take((maxChars - 200).coerceAtLeast(100))
        return head + "\n…（界面仅显示前 ${head.length} 字符，完整 ${text.length} 字符：$where）"
    }
}
