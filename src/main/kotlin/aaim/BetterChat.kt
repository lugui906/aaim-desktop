package aaim

import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL

/**
 * 内置 Better-chat：高精度研究型问答。
 *
 * 不是独立 UI，也不是可自主操作电脑的 agent；只负责一次研究型问答：
 * - DeepSeek：走服务端 deepseek_web_search / deepseek_read_url，由模型自己规划搜索词、
 *   搜索、阅读页面并引用来源；最多 8 次服务端工具调用。
 * - 输出思考摘要、检索词、结论和来源。主 agent 应信任并原文转交。
 */
object BetterChat {
    // 内部标记：把"报告正文"和"思考/检索过程"分开。UI/模型最终都看不到它。
    const val ANSWER_MARKER = "<!--aaim:conclusion-->"
    private val CONCLUSION_PREFIX = Regex(
        """^\s*(?:#{1,6}\s*结论\s*|(?:\*\*)?结论(?:\*\*)?\s*[：:]\s*|(?:\*\*)?结论(?:\*\*)?\s*\n+)""",
        RegexOption.IGNORE_CASE,
    )

    /** 去掉开头重复的“结论 / ## 结论 / **结论：**”，正文直接开始答案。 */
    fun stripConclusion(text: String): String {
        var t = text.trim()
        while (true) {
            val next = t.replaceFirst(CONCLUSION_PREFIX, "").trim()
            if (next == t) return t
            t = next
        }
    }

    /**
     * 防止协议/JSON 包装泄漏到正文：
     *  - 丢掉 {"aim_...} 事件行
     *  - 拆掉整段 ```json 包裹
     *  - 如果整段是 {"answer":"…"} 这类对象，取出真正的正文
     */
    fun sanitizeAnswer(text: String): String {
        var t = text.trim()
        if (t.isEmpty()) return t
        t = t.lineSequence()
            .filterNot { it.trimStart().startsWith("{\"aim_") }
            .joinToString("\n").trim()
        Regex("""^```(?:json|JSON)\s*\n([\s\S]*?)\n```\s*$""").find(t)?.let {
            t = it.groupValues[1].trim()
        }
        if (t.startsWith("{") && t.endsWith("}")) {
            val obj = runCatching { Json.parseToJsonElement(t) as? JsonObject }.getOrNull()
            if (obj != null) {
                for (k in listOf("answer", "content", "text", "report", "result")) {
                    val v = obj[k]
                    if (v is JsonPrimitive && v.isString) {
                        t = v.content.trim()
                        break
                    }
                }
            }
        }
        return t
    }

    /** 给模型/前端看：去掉内部标记和“结论”标题，保留完整报告。 */
    fun cleanForDisplay(report: String): String {
        val idx = report.indexOf(ANSWER_MARKER)
        if (idx < 0) return sanitizeAnswer(stripConclusion(report))
        val before = report.substring(0, idx).trimEnd()
        val after = stripConclusion(report.substring(idx + ANSWER_MARKER.length))
        return sanitizeAnswer(if (before.isBlank()) after else before + "\n\n" + after)
    }

    /** 自动分流用：返回 (思考/检索过程, 正文答案)。 */
    fun splitReport(report: String): Pair<String, String> {
        val idx = report.indexOf(ANSWER_MARKER)
        if (idx < 0) return "" to sanitizeAnswer(stripConclusion(report))
        val process = report.substring(0, idx).trim()
        val answer = sanitizeAnswer(stripConclusion(report.substring(idx + ANSWER_MARKER.length)))
        return process to answer
    }



    private val IMAGE_ACTION_WORDS = listOf(
        "转换", "调色", "改色", "变色", "亮色", "暗色", "壁纸", "主题", "修图", "美化",
        "滤镜", "裁剪", "旋转", "翻转", "去背景", "抠图", "水印", "压缩图片", "格式转换",
        "生成图片", "画一张", "绘制", "替换颜色", "改成", "换成",
    )

    /** 带图片路径 + 处理动作（转换/调色/裁剪/换亮色…）是工具任务，不是图片问答。 */
    fun looksLikeImageAction(text: String): Boolean {
        val t = text.trim()
        val hasPath = Regex(
            """(?:file://)?/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif)""",
            RegexOption.IGNORE_CASE,
        ).containsMatchIn(t)
        if (listOf("文字", "识别", "OCR", "提取", "内容", "读题", "批改").any { t.contains(it) }) return false
        return hasPath && IMAGE_ACTION_WORDS.any { t.contains(it) }
    }


    /** 兜底：模型忘了调用 suggestNext 时，从“如果需要，我可以…”里提取下一步按钮。 */
    fun autoNextActions(answer: String): List<Pair<String, String>> {
        val t = answer.trim()
        if (t.isEmpty()) return emptyList()
        val cue = listOf(
            "如果需要", "如果你", "如果你想让", "需要的话", "要不要", "需要我",
            "我可以接着", "我可以继续", "我可以帮你", "我能再", "我可以再", "我还能",
            "可以选择", "选项", "接下来", "下一步", "还可以", "两件事", "三件事",
        )
        if (cue.none { t.contains(it) }) return emptyList()
        val markers = listOf('①', '②', '③', '④', '⑤')
        val hits = markers.mapNotNull { m ->
            val p = t.indexOf(m)
            if (p >= 0) p to m else null
        }.sortedBy { it.first }
        if (hits.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for ((i, hit) in hits.withIndex()) {
            val start = hit.first + 1
            val end = hits.getOrNull(i + 1)?.first ?: t.length
            val raw = t.substring(start, end).trim().trim('；', ';', '。', '.', '，', ',').trim()
            if (raw.length < 4) continue
            val label = if (raw.length > 14) raw.take(14) + "…" else raw
            out.add(label to raw)
        }
        return out.take(3)
    }

    private const val TIMEOUT_MS = 240_000

    /** 纯知识问答/图片理解自动走内置研究问答；本机操作和写入任务不拦。 */
    fun shouldAutoAnswer(text: String, hasImages: Boolean, hasHistory: Boolean = false): Boolean {
        val t = text.trim()
        if (t.isBlank()) return false
        // 路径里的“下载”是目录名，不是“下载文件”动作；URL 同理。先移除再判断。
        val clean = t
            // 只去掉“带图片扩展名的绝对路径”；不要把紧跟在路径后的中文指令一起吃掉。
            // 例：/usr/share/backgrounds/a.jpg转换亮色主题 -> " 转换亮色主题"
            .replace(Regex(
                """(?:file://)?/[^\s，。；、）)]*?\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif)""",
                RegexOption.IGNORE_CASE,
            ), " ")
            .replace(Regex("""https?://\S+"""), " ")
        // 图片处理/转换/调色/裁剪是工具任务，不能送进 Better。
        if (looksLikeImageAction(t)) return false

        // 动作类请求一律交给主 agent：Better-chat 没有文件、桌面、命令能力。
        // 「把结果写到桌面」「保存到文件」没有疑问词，但绝不能进 Better。
        val actionVerbs = listOf(
            "打开", "关闭", "点击", "双击", "右键", "运行", "启动", "执行", "安装", "卸载",
            "删除", "移除", "移动", "复制", "拷贝", "粘贴", "重命名", "改名", "整理", "截图", "录屏",
            "录制", "操作", "控制", "创建", "新建", "保存", "写入", "写到", "写进", "写成",
            "写出", "写一份", "写个", "放到", "放在", "放进", "弄到", "存到", "存为", "存成",
            "存一下", "导出", "输出到", "读取", "读一下", "查看文件", "列出", "查找文件",
            "搜索文件", "下载", "上传", "发送", "发给", "发到", "发我", "给我发", "传给我",
            "编译", "构建", "部署", "修复", "调试", "配置", "设置", "修改", "编辑", "改成",
            "换成", "添加", "插入", "合并", "转换", "压缩", "解压", "翻译", "做个", "做一份",
            "生成", "帮我做", "帮我写", "帮我改", "帮我把",
        )
        val action = actionVerbs.any { clean.contains(it) } ||
            (clean.contains("把") && (clean.contains("到") || clean.contains("成") || clean.contains("为")))
        // 「怎么/如何/为什么」是在问方法，不是让你去做，仍按知识问答处理。
        val explain = listOf(
            "是什么", "什么是", "为什么", "如何", "怎么", "怎样", "区别", "原理",
            "解释", "评价", "介绍", "对比",
        ).any { clean.contains(it) }
        if (action && !explain) return false
        if (explain) return true
        // 图片问答/OCR/看图理解一律交给 Better-chat；明确的图片操作（保存/导出/
        // 编辑等）已经被上面的动作判断拦回主 agent。
        if (hasImages) return true
        val question = clean.contains("？") || clean.contains("?") ||
            listOf("最新", "多少", "哪一", "哪个", "吗", "呢", "什么", "是否", "能不能", "可不可以").any { clean.contains(it) }
        if (question) return true
        if (hasHistory) {
            // 续聊只接管“像话题”的短句；带动作或命令意味的（写下来、存一下、放桌面、
            // 弄一下、照这个做、按这个来……）一律交给主 agent，不能因为首轮是问答
            // 就把后续回合锁死在 chat。
            val bareTopic = clean.length <= 20 &&
                listOf("，", "。", "！", "；", "：", "\n").none { clean.contains(it) } &&
                listOf(
                    "把", "请", "帮", "给", "将", "去", "再", "直接", "顺便", "然后", "接着",
                    "现在", "马上", "立刻", "一下", "下来", "起来", "出来", "开始", "继续",
                    "写", "存", "放", "发", "做", "弄", "搞", "改", "删", "建", "开", "关",
                    "点", "跑", "装", "卸", "移", "复", "整", "截", "导", "编", "翻", "传",
                    "保", "加", "插", "合", "转", "压", "解", "执", "运", "启", "换", "调",
                    "设", "配", "修", "试", "部", "署", "生", "成", "制", "作", "照", "按",
                    "来", "查", "看", "读", "列", "搜", "找",
                ).none { clean.contains(it) }
            if (bareTopic) return true
        }
        return false

    }

    /**
     * DeepSeek /responses 对单次输入有硬上限。Chat 模式会把长期记忆、完整历史
     * 和文档一起塞进 context，很容易超过上限；这里按 token 预算裁剪，而不是
     * 等接口返回 400。问题优先保留；上下文保留头尾，中间省略。
     */
    private const val MAX_INPUT_TOKENS = 1_000_000
    private const val IMAGE_RESERVE_TOKENS = 1_500
    private const val TRUNCATE_MARK = "\n\n…（输入过长，中间部分已省略）…\n\n"
    private val lastError = ThreadLocal<String>()

    private fun fitInputText(question: String, context: String, instructions: String, imageCount: Int, maxTokens: Int = MAX_INPUT_TOKENS): String {
        val budget = (maxTokens - ContextCompress.countText(instructions) -
            imageCount * IMAGE_RESERVE_TOKENS).coerceAtLeast(4_000)
        val prefix = "问题：\n"
        val bridge = "\n\n上下文/材料：\n"
        val bodyBudget = (budget - ContextCompress.countText(prefix + bridge)).coerceAtLeast(1_000)

        var q = question
        var ctx = context
        val qTokens = ContextCompress.countText(q)
        if (qTokens + ContextCompress.countText(ctx) > bodyBudget) {
            val ctxBudget = (bodyBudget - qTokens).coerceAtLeast(0)
            if (ctxBudget > 0) {
                ctx = truncateMiddle(ctx, ctxBudget)
            } else {
                q = truncateMiddle(question, bodyBudget)
                ctx = ""
            }
        }

        var text = if (ctx.isBlank()) q else prefix + q + bridge + ctx
        if (ContextCompress.countText(text) > budget) {
            text = truncateMiddle(text, budget)
        }
        return text
    }

    private fun truncateMiddle(text: String, maxTokens: Int): String {
        if (text.isEmpty() || maxTokens <= 0) return ""
        if (ContextCompress.countText(text) <= maxTokens) return text

        val marker = TRUNCATE_MARK
        if (ContextCompress.countText(marker) >= maxTokens) {
            return takePrefixByTokens(text, maxTokens)
        }

        var lo = 0
        var hi = text.length / 2
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            val candidate = text.take(mid) + marker + text.takeLast(mid)
            if (ContextCompress.countText(candidate) <= maxTokens) lo = mid else hi = mid - 1
        }
        if (lo <= 0) return takePrefixByTokens(text, maxTokens)
        return text.take(lo) + marker + text.takeLast(lo)
    }

    private fun takePrefixByTokens(text: String, maxTokens: Int): String {
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (ContextCompress.countText(text.take(mid)) <= maxTokens) lo = mid else hi = mid - 1
        }
        return text.take(lo)
    }

    /** 从厂商 400 错误里解析它真正接受的单次输入上限。 */
    private fun apiInputLimit(errorBody: String): Int? {
        Regex("""exceeds max\s+(\d+)\s+tokens""", RegexOption.IGNORE_CASE)
            .find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        Regex("""(?:maximum|max)\s+(?:context length|input)[^\d]{0,20}(\d{4,})""", RegexOption.IGNORE_CASE)
            .find(errorBody)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return null
    }

    fun run(
        cfg: Config,
        question: String,
        context: String = "",
        deepThink: Boolean = false,
        images: List<Pair<String, String>> = emptyList(),
        voice: Boolean = false,
        thinking: (String) -> Unit = {},
        answerDelta: (String) -> Unit = {},
        progress: (String) -> Unit = {},
    ): String {
        val q = question.trim()
        if (q.isBlank()) return "ERROR: Better-chat 缺少 question"
        if (!cfg.betterChatEnabled) return "ERROR: 深度回答（BetterChat）已在设置中关闭，请在设置里打开或切回 Agent 模式。"
        val prov = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)
        val deepSeekApi = Providers.isDeepSeek(prov, cfg.baseUrl) ||
            cfg.provider.lowercase().contains("deepseek") ||
            cfg.baseUrl.contains("deepseek", true) ||
            cfg.model.lowercase().contains("deepseek")
        val base = cfg.baseUrl.trim().trimEnd('/')
        val key = cfg.apiKey.trim()
        if (key.isBlank()) return "ERROR: Better-chat 没有可用的 API Key"
        // 账户余额停止线：Chat 模式不经过 Agent 的循环，也必须在这里拦住。
        val balance = Quota.cachedStop(cfg)
        if (balance.blocked) return "**已停止**\n\n${balance.message}"

        // 成本和思考档位只改变厂商接口参数（模型/推理强度），不改变提示词。
        // 非语音回答一律使用与高质量模式相同的完整要求；deepThink 仍会传给接口。
        val deep = !voice
        val system = buildString {
            append(BuiltinPrompts.betterChat)
            if (deep) append("\n\n").append(BuiltinPrompts.betterChatDeep)
            append("\n\n").append(UserMeta.block(cfg)).append(Resources.promptBlock())
            append("\n\n【能力边界】你不能直接操作用户的电脑。")
            append("如果任务既需要你回答/生成内容（例如按图片参考答案、整理文本、写方案），又需要实际操作电脑，")
            append("先把内容完整回答出来，最后单独一行输出 __AIM_SWITCH_AGENT__；Agent 会接续执行，并拿到你上面生成的内容。")
            append("如果只是纯电脑操作、没有内容要生成（打开/安装/运行/截图等），只输出一行 __AIM_SWITCH_AGENT__。")
            append("纯知识问答、解释、写作、代码示例、分析不要输出这个标记。不要假装已经完成实际操作。")
            if (voice) {
                append("\n\n【语音通话】当前回答会被直接朗读给用户听，不是在屏幕上阅读。")
                append("必须口语化、简短：1~3 句，尽量 80 字以内；先给结论，不展开推理。")
                append("不要 Markdown、列表、表格、代码块、链接堆砌；不要念搜索过程、工具调用或命令。")
                append("需要确认的信息先用一句话问用户。")
            }
            append("\n\n联网检索策略：按问题需要先发起约 4 个互补查询；看到结果后复核，")
            append("只有存在版本冲突、缺少官方来源或信息不完整时才追加搜索/阅读；")
            append("信息足够就尽快回答，最多 8 次服务端工具调用。最终答案必须带来源，不要混用不同版本。")
            append("\n\n再次强调能力边界：如果本轮既要生成答案/内容又要实际执行电脑操作，先完整输出内容，最后一行输出 __AIM_SWITCH_AGENT__；" +
                "纯操作没有内容时只输出 __AIM_SWITCH_AGENT__；纯知识问答/解释/写作/代码示例不要输出。不要假装完成。")
        }
        if (!deepSeekApi) {
            return runGeneric(cfg, system, q, context, deepThink, images, voice, thinking, answerDelta, progress)
        }
        var inputBudget = MAX_INPUT_TOKENS
        var root: JsonObject? = null
        val respUrl = base.removeSuffix("/v1") + "/responses"
        while (root == null) {
            val inputText = fitInputText(q, context, system, images.size, inputBudget)
            val input: JsonElement = if (images.isEmpty()) JsonPrimitive(inputText) else buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "input_text"); put("text", inputText) })
                        images.take(8).forEach { (b64, mime) ->
                            add(buildJsonObject {
                                put("type", "input_image")
                                put("image_url", "data:$mime;base64,$b64")
                            })
                        }
                    })
                })
            }
            progress("Better-chat 正在使用 DeepSeek 服务端联网（自动规划搜索词/阅读链接）……")

            val body = buildJsonObject {
                put("model", "deepseek-flash")
                put("input", input)
                put("instructions", system)
                put("tools", buildJsonArray {
                    add(buildJsonObject { put("type", "deepseek_web_search") })
                    add(buildJsonObject { put("type", "deepseek_read_url") })
                })
                put("reasoning", buildJsonObject {
                    // 语音通话不深度思考；认真推理：图片/作业走 high；否则跟随思考档位。
                    val effort = when {
                        voice -> "low"
                        deepThink -> "high"
                        cfg.thinkLevel == "off" -> "low"
                        cfg.thinkLevel in setOf("low", "medium", "high") -> cfg.thinkLevel
                        else -> "medium"
                    }
                    put("effort", effort)
                })
                put("max_tool_calls", if (voice) 3 else 8)
                put("max_output_tokens", if (voice) 800 else 393216)
            }
            RequestLog.logRaw("betterchat", body, "", "deepseek-flash")

            lastError.remove()
            // 先走 SSE：搜索词/阅读链接/思考摘要边发生边 progress，前端实时显示。
            val streamed = streamResponses(respUrl, key, body, thinking, answerDelta, progress)
            if (streamed != null && streamed.answer.isNotBlank()) {
                return buildReport(streamed.reasons, streamed.queries, streamed.sources, streamed.answer)
            }
            // 流式不可用时退回一次性请求，功能不丢。
            val plainBody = JsonObject(body.toMutableMap().apply { put("stream", JsonPrimitive(false)) })
            val parsed = postJson(respUrl, key, plainBody)
            if (parsed == null) {
                val err = lastError.get().orEmpty()
                val limit = apiInputLimit(err)
                if (limit != null && inputBudget > limit) {
                    // 本地按 1M 预算放行；如果厂商仍声明 32K 之类的硬上限，
                    // 自动退回该上限再试一次，不让整个回答直接失败。
                    inputBudget = (limit - 2_000).coerceAtLeast(4_000)
                    continue
                }
                return "ERROR: Better-chat 服务端请求失败" +
                    if (err.isBlank()) "" else "（${err.take(200)}）"
            }
            root = parsed
        }

        val reasons = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val sources = mutableListOf<Triple<String, String, String>>()
        val seen = HashSet<String>()
        val answer = StringBuilder()

        root?.get("output")?.jsonArray?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            when (o["type"]?.jsonPrimitive?.contentOrNull) {
                "reasoning" -> o["content"]?.jsonArray?.forEach { c ->
                    val co = c as? JsonObject ?: return@forEach
                    if (co["type"]?.jsonPrimitive?.contentOrNull == "reasoning_text") {
                        co["text"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let { reasons += it }
                    }
                }
                "web_search_call" -> {
                    val action = o["action"] as? JsonObject
                    action?.get("queries")?.jsonArray?.forEach { x ->
                        x.jsonPrimitive.contentOrNull?.trim()?.takeIf { it.isNotBlank() && it !in queries }?.let { queries += it }
                    }
                    action?.get("sources")?.jsonArray?.forEach { s ->
                        val so = s as? JsonObject ?: return@forEach
                        val u = so["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (u.isNotBlank() && seen.add(u)) {
                            sources += Triple(
                                so["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                u,
                                so["published_at"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                            )
                        }
                    }
                }
                "message" -> o["content"]?.jsonArray?.forEach { c ->
                    val co = c as? JsonObject ?: return@forEach
                    if (co["type"]?.jsonPrimitive?.contentOrNull == "output_text") {
                        answer.append(co["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
                        co["annotations"]?.jsonArray?.forEach { a ->
                            val ao = a as? JsonObject ?: return@forEach
                            if (ao["type"]?.jsonPrimitive?.contentOrNull == "url_citation") {
                                val u = ao["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                if (u.isNotBlank() && seen.add(u)) {
                                    sources += Triple(
                                        ao["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                        u,
                                        "",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (answer.isBlank()) return "ERROR: Better-chat 服务端没有返回正文"
        answerDelta(answer.toString())
        queries.forEach { progress("检索词：$it") }
        if (sources.isNotEmpty()) progress("检索完成：${sources.size} 个来源")
        reasons.forEach { thinking(it) }

        return buildReport(reasons, queries, sources, answer.toString())
    }


    private data class Streamed(
        val reasons: List<String>,
        val queries: List<String>,
        val sources: List<Triple<String, String, String>>,
        val answer: String,
    )

    /** 通用 OpenAI 兼容 /chat/completions 路径（OpenAI / Qwen / Moonshot / GLM / Ollama 等）。 */
    private fun runGeneric(
        cfg: Config,
        system: String,
        q: String,
        context: String,
        deepThink: Boolean,
        images: List<Pair<String, String>>,
        voice: Boolean,
        thinking: (String) -> Unit,
        answerDelta: (String) -> Unit,
        progress: (String) -> Unit,
    ): String {
        val base = cfg.baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return "ERROR: Better-chat 缺少 base_url"
        val key = cfg.apiKey.trim()
        if (key.isBlank()) return "ERROR: Better-chat 没有可用的 API Key"
        val rootUrl = if (base.endsWith("/v1")) base else "$base/v1"
        val url = if (base.endsWith("/chat/completions")) base else "$rootUrl/chat/completions"

        // 可选：使用独立搜索工具 API 做一次检索，注入通用模型上下文。
        val queries = mutableListOf<String>()
        val sources = mutableListOf<Triple<String, String, String>>()
        val searchCtx = StringBuilder()
        runCatching {
            val qs = q.replace(Regex("\\s+"), " ").trim().take(200)
            if (qs.isNotBlank() && cfg.webMode != "device" && SearchApi.configured(cfg)) {
                progress("Better-chat 正在检索资料（${SearchApi.style(cfg)}）…")
                val rs = SearchApi.search(cfg, qs, 5, 25, null)
                if (!rs.isNullOrEmpty()) {
                    queries += qs
                    rs.forEach { r ->
                        if (r.url.isNotBlank()) sources += Triple(r.title, r.url, r.date)
                        searchCtx.append("- ").append(r.title)
                        if (r.url.isNotBlank()) searchCtx.append(" (").append(r.url).append(")")
                        val desc = r.summary.ifBlank { r.snippet }.replace(Regex("\\s+"), " ").take(400)
                        if (desc.isNotBlank()) searchCtx.append(": ").append(desc)
                        searchCtx.append('\n')
                    }
                }
            }
        }
        val imagesLimit = images.take(8)
        val userText = buildString {
            if (context.isNotBlank()) append(context.trim()).append("\n\n")
            append(q)
            if (searchCtx.isNotBlank()) append("\n\n【检索资料（供参考，引用时标注来源 URL）】\n").append(searchCtx)
        }
        val genericSystem = system + "\n\n【通用模型模式】当前通过 OpenAI 兼容 /chat/completions 接口调用 " + cfg.model +
            "；如提供了【检索资料】，请基于资料回答并在正文引用来源；不要声称调用了不可用的服务端搜索工具。"
        val userContent: JsonElement = if (imagesLimit.isEmpty()) JsonPrimitive(userText) else buildJsonArray {
            add(buildJsonObject { put("type", "text"); put("text", userText) })
            imagesLimit.forEach { (b64, mime) ->
                add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject { put("url", "data:$mime;base64,$b64") })
                })
            }
        }
        val messages = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("content", genericSystem) })
            add(buildJsonObject { put("role", "user"); put("content", userContent) })
        }
        val body = buildJsonObject {
            put("model", cfg.model)
            put("messages", messages)
            put("stream", true)
        }
        RequestLog.logRaw("betterchat", body, "", cfg.model)
        progress("Better-chat 正在请求 ${cfg.model}…")
        val streamed = streamChatCompletions(url, key, body, thinking, answerDelta)
        if (streamed != null && streamed.answer.isNotBlank()) {
            return buildReport(streamed.reasons, queries, sources, streamed.answer)
        }
        val plainBody = JsonObject(body.toMutableMap().apply { put("stream", JsonPrimitive(false)) })
        val parsed = postJson(url, key, plainBody)
        if (parsed == null) {
            val err = lastError.get().orEmpty()
            return "ERROR: Better-chat 请求失败" + if (err.isBlank()) "" else "（${err.take(200)}）"
        }
        val msg = (parsed["choices"] as? JsonArray)?.firstOrNull()?.let { it as? JsonObject }?.get("message") as? JsonObject
        val reasoning = reasoningText(msg?.get("reasoning_content") ?: msg?.get("reasoning")).trim()
        val content = chatContentText(msg?.get("content")).trim()
        if (reasoning.isNotBlank()) thinking(reasoning)
        if (content.isBlank()) return "ERROR: Better-chat 接口返回空回复"
        answerDelta(content)
        return buildReport(if (reasoning.isBlank()) emptyList() else listOf(reasoning), queries, sources, content)
    }

    private fun chatContentText(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonPrimitive -> el.contentOrNull.orEmpty()
        is JsonArray -> el.joinToString("") { part ->
            val o = part as? JsonObject ?: return@joinToString ""
            o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        else -> ""
    }

    private fun reasoningText(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonPrimitive -> el.contentOrNull.orEmpty()
        is JsonArray -> el.joinToString("\n") { part ->
            val o = part as? JsonObject ?: return@joinToString ""
            o["text"]?.jsonPrimitive?.contentOrNull ?: o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        else -> ""
    }

    /** 通用 /chat/completions SSE（OpenAI 兼容）；返回 null 时调用方退回非流式。 */
    private fun streamChatCompletions(
        url: String,
        key: String,
        body: JsonObject,
        thinking: (String) -> Unit,
        answerDelta: (String) -> Unit,
    ): Streamed? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Accept", "text/event-stream")
        }
        c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        if (code !in 200..299) {
            val err = c.errorStream?.bufferedReader()?.readText().orEmpty()
            lastError.set("HTTP $code：${err.take(300)}")
            c.disconnect()
            return null
        }
        val reasoning = StringBuilder()
        val answer = StringBuilder()
        val raw = StringBuilder()
        val ct = c.contentType.orEmpty().lowercase()
        c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (ct.contains("application/json") && !ct.contains("event-stream")) {
                    raw.append(line).append('\n')
                    continue
                }
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val ev = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                val choice = (ev["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                val delta = (choice["delta"] as? JsonObject) ?: (choice["message"] as? JsonObject)
                if (delta != null) {
                    val rz = reasoningText(delta["reasoning_content"] ?: delta["reasoning"])
                    if (rz.isNotEmpty()) {
                        reasoning.append(rz)
                        thinking(rz)
                    }
                    val ct2 = chatContentText(delta["content"])
                    if (ct2.isNotEmpty()) {
                        answer.append(ct2)
                        answerDelta(ct2)
                    }
                }
            }
        }
        c.disconnect()
        if (answer.isEmpty() && raw.isNotBlank()) {
            val obj = runCatching { Json.parseToJsonElement(raw.toString()) as? JsonObject }.getOrNull()
            val msg = (obj?.get("choices") as? JsonArray)?.firstOrNull()?.let { it as? JsonObject }?.get("message") as? JsonObject
            val rz = reasoningText(msg?.get("reasoning_content") ?: msg?.get("reasoning"))
            if (rz.isNotEmpty()) { reasoning.append(rz); thinking(rz) }
            val ct2 = chatContentText(msg?.get("content"))
            if (ct2.isNotEmpty()) { answer.append(ct2); answerDelta(ct2) }
        }
        if (answer.isEmpty()) null else Streamed(
            reasons = if (reasoning.isBlank()) emptyList() else listOf(reasoning.toString()),
            queries = emptyList(),
            sources = emptyList(),
            answer = answer.toString(),
        )
    }.getOrNull()

    private fun buildReport(
        reasons: List<String>,
        queries: List<String>,
        sources: List<Triple<String, String, String>>,
        answer: String,
    ): String = buildString {
        if (reasons.isNotEmpty()) {
            append("## 思考与检索\n\n").append(reasons.joinToString("\n\n")).append("\n\n")
        }
        if (queries.isNotEmpty()) {
            append("## 检索词\n\n").append(queries.joinToString("\n") { "- `$it`" }).append("\n\n")
        }
        append(ANSWER_MARKER).append("\n\n").append(answer.trim())
        if (sources.isNotEmpty()) {
            append("\n\n## 来源\n\n")
            sources.take(20).forEachIndexed { i, s ->
                val date = if (s.third.isBlank()) "" else "（${s.third.take(10)}）"
                append("${i + 1}. [${s.first.ifBlank { s.second }}](${s.second})$date\n")
            }
        }
    }.trim()

    /**
     * DeepSeek Responses API 的 SSE：
     *  - reasoning_text.delta        -> 思考摘要（节流后 progress）
     *  - output_item.done(search)    -> 检索词 / 来源
     *  - output_item.done(open_page) -> 阅读链接
     *  - output_text.delta           -> 最终正文
     */
    private fun streamResponses(
        url: String,
        key: String,
        body: JsonObject,
        thinking: (String) -> Unit,
        answerDelta: (String) -> Unit,
        progress: (String) -> Unit,
    ): Streamed? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer " + key)
            setRequestProperty("Accept", "text/event-stream")
        }
        val streamBody = JsonObject(body.toMutableMap().apply { put("stream", JsonPrimitive(true)) })
        c.outputStream.use { it.write(streamBody.toString().toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        if (code !in 200..299) {
            val err = c.errorStream?.bufferedReader()?.readText().orEmpty()
            lastError.set("HTTP $code：${err.take(300)}")
            c.disconnect()
            return null
        }
        val reasons = mutableListOf<String>()
        val queries = mutableListOf<String>()
        val sources = mutableListOf<Triple<String, String, String>>()
        val seen = HashSet<String>()
        val answer = StringBuilder()
        val reasoning = StringBuilder()
        c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val event = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                when (event["type"]?.jsonPrimitive?.contentOrNull) {
                    "response.reasoning_text.delta" -> {
                        val d = event["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (d.isNotEmpty()) {
                            reasoning.append(d)
                            thinking(d)
                        }
                    }
                    "response.reasoning_text.done" -> {
                        val text = event["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                        if (reasoning.isBlank() && text.isNotBlank()) {
                            reasoning.append(text)
                            thinking(text)
                        }
                    }
                    "response.output_item.done" -> {
                        val item = event["item"] as? JsonObject ?: continue
                        if (item["type"]?.jsonPrimitive?.contentOrNull != "web_search_call") continue
                        val action = item["action"] as? JsonObject ?: continue
                        when (action["type"]?.jsonPrimitive?.contentOrNull) {
                            "search" -> {
                                action["queries"]?.jsonArray?.forEach { x ->
                                    val q = x.jsonPrimitive.contentOrNull?.trim().orEmpty()
                                    if (q.isNotBlank() && q !in queries) {
                                        queries += q
                                        progress("检索词：" + q)
                                    }
                                }
                                val found = action["sources"]?.jsonArray?.size ?: 0
                                if (found > 0) progress("检索完成：找到 $found 个来源")
                                action["sources"]?.jsonArray?.forEach { s ->
                                    val so = s as? JsonObject ?: return@forEach
                                    val u = so["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                    if (u.isNotBlank() && seen.add(u)) {
                                        val title = so["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        sources += Triple(title, u, so["published_at"]?.jsonPrimitive?.contentOrNull.orEmpty())
                                    }
                                }
                            }
                            "open_page" -> {
                                val u = action["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                if (u.isNotBlank() && seen.add(u)) {
                                    val page = item["page"] as? JsonObject
                                    val title = page?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
                                    sources += Triple(
                                        title,
                                        u,
                                        page?.get("published_at")?.jsonPrimitive?.contentOrNull.orEmpty(),
                                    )
                                    progress("阅读链接：" + (title.ifBlank { u }).take(100))
                                }
                            }
                        }
                    }
                    "response.output_text.delta" -> {
                        val d = event["delta"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (d.isNotEmpty()) {
                            if (answer.isEmpty()) progress("正在整理答案…")
                            answer.append(d)
                            answerDelta(d)
                        }
                    }
                    "response.output_text.annotation.added" -> {
                        val a = event["annotation"] as? JsonObject ?: continue
                        val u = a["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        if (u.isNotBlank() && seen.add(u)) {
                            sources += Triple(a["title"]?.jsonPrimitive?.contentOrNull.orEmpty(), u, "")
                        }
                    }
                    "response.failed", "error" -> return null
                }
            }
        }
        c.disconnect()
        val fullReason = reasoning.toString().trim()
        if (fullReason.isNotBlank()) reasons += fullReason
        if (answer.isBlank()) null else Streamed(reasons, queries, sources, answer.toString())
    }.getOrNull()

    private fun postJson(url: String, key: String, body: JsonObject): JsonObject? {
        // 和 Agent 一样：网络中断、429、5xx 属于可恢复错误，退避后自动重试。
        repeat(3) { attempt ->
            val result = runCatching {
                val c = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15_000
                    readTimeout = TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("Accept", "application/json")
                }
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                c.disconnect()
                if (code !in 200..299) {
                    lastError.set("HTTP $code：${text.take(300)}")
                    if (code in setOf(408, 429) || code in 500..599) null else return null
                } else Json.parseToJsonElement(text) as? JsonObject
            }.getOrNull()
            if (result != null) return result
            if (attempt < 2) runCatching { Thread.sleep(800L * (1L shl attempt)) }
        }
        return null
    }
}

private object BuiltinPrompts {
    val betterChat = """
        你是 Better-chat，一个高精度研究型问答子模型。你没有电脑操作能力，只负责回答问题。
        推理纪律（最重要）：
        1. 先拆解再检索：要回答什么、已知什么、还缺什么。能在推理中解决的，不要用搜索/读图代替思考。
        2. 工具只补充缺失信息。每次调用前问自己："这条新信息会改变结论吗？" 不会就不要调用。
        3. 工具不是思考的替代品。同一个查询不要重复搜，同一个页面/图片不要重复读或反复放大；图片已经随问题给出，就直接看、直接推理。
        4. 信息足够立即停止工具调用，比较来源、处理冲突、排除错误项，再给结论。不要为了凑来源而堆链接。
        5. 回答前自检：结论是否有证据、是否回答了真正的问题、有没有把推测写成事实。
        6. 思考过程不要写进最终答案；正文只给结论、证据、来源和必要说明，不要写“我认为/让我想/等等/实际上”。
        回答结构（必须）：
        - 第一句直接给结论/精华，不要先列检索词、来源或分析过程。
        - 然后给 2–4 条最关键证据，按重要性排序；次要细节省略或放最后。
        - 多来源冲突时先说“以哪个为准/为什么”，再列差异。
        - 资料不足时第一句说“目前能确定的是…”，再说不确定什么。
        - 图片/作业任务第一句给最终答案或批改结论，再逐题/逐空说明。
        - 图片/作业默认直接看整张、直接批改；不要主动切块，也不要在回答里描述切图过程。
        - 需要成绩分析、分数分布、错题分类、趋势/对比时，用 ```aaim-html 输出完整、自包含的 HTML 可视化（内联 CSS/SVG/JS，不引用外部 CDN/图片），先给一句结论，再给可视化。
        - 不要复述问题、不要写“我将搜索/我已检索/让我分析”。
        - 正文不要用“结论”作为标题或前缀，直接写答案。
        回答要求：
        - 先给结论，再给关键证据；区分事实、推断和未知。
        - 不编造事实、数字、版本、链接或引文。
        - 多来源冲突时并列呈现，说明差异和适用条件。
        - 重要结论必须附来源链接；资料不足时明确说明缺什么。
        - 不展示无意义的客套话，不重复用户问题。
    """.trimIndent()

    val betterChatDeep = """
        深度思考模式：
        - 先在内部拆解问题、列假设、找反例、复核证据，再输出最终答案。
        - 只在关键分叉处继续检索；信息足够就收束，不要反复搜索或读取同一材料。
        - 只输出必要的推理摘要，不要输出冗长的隐藏思维链。
    """.trimIndent()
}
