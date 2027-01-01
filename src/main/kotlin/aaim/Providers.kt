package aaim

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 厂商预设：全部走 OpenAI Chat Completions 兼容协议（和 DeepSeek 一样）。
 * 这里只提供 base_url / 默认模型 / 能力标记，不改变 /api/chat 的结构。
 */
@Serializable
data class ProviderInfo(
    val id: String,
    val name: String,
    @SerialName("base_url") val baseUrl: String,
    val models: List<String> = emptyList(),
    val note: String = "",
    val tools: Boolean = true,
    val vision: Boolean = false,
    val reasoning: Boolean = false,
    val search: Boolean = false,
    @SerialName("max_completion_tokens") val maxCompletionTokens: Boolean = false,
)

object Providers {
    val all: List<ProviderInfo> = listOf(
        ProviderInfo(
            "deepseek", "DeepSeek", "https://api.deepseek.com",
            listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-v4-flash-vision-exp", "deepseek-chat"),
            "官方接口。工具、思考程度、厂商搜索、图片输入都支持。",
            tools = true, vision = true, reasoning = true, search = true,
        ),
        ProviderInfo(
            "openai", "OpenAI", "https://api.openai.com/v1",
            listOf("gpt-4o-mini", "gpt-4.1-mini", "o4-mini"),
            "GPT-4o/4.1 支持工具和视觉；只有 o 系列/GPT-5 可调思考程度。",
            tools = true, vision = true, reasoning = true, search = false,
        ),
        ProviderInfo(
            "gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai",
            listOf("gemini-2.0-flash", "gemini-2.5-pro"),
            "走 Gemini 的 OpenAI 兼容入口；工具/视觉可用，思考参数暂未适配。",
            tools = true, vision = true, reasoning = false, search = false,
        ),
        ProviderInfo(
            "qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            listOf("qwen-plus", "qwen-max", "qwen-vl-max"),
            "DashScope 兼容模式；工具和视觉可用。厂商联网 enable_search 暂未接。",
            tools = true, vision = true, reasoning = false, search = false,
        ),
        ProviderInfo(
            "moonshot", "Kimi / Moonshot", "https://api.moonshot.cn/v1",
            listOf("moonshot-v1-8k", "kimi-k2-0905-preview"),
            "OpenAI 兼容；工具可用，视觉看具体模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4",
            listOf("glm-4-flash", "glm-4-plus", "glm-4v-plus"),
            "OpenAI 兼容；GLM-4V 支持视觉，工具可用。",
            tools = true, vision = true, reasoning = false, search = false,
        ),
        ProviderInfo(
            "baidu", "百度文心", "https://qianfan.baidubce.com/v2",
            listOf("ernie-4.0-8k-latest", "ernie-4.5-turbo-128k"),
            "千帆 v2 OpenAI 兼容接口；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "doubao", "字节豆包 / 火山方舟", "https://ark.cn-beijing.volces.com/api/v3",
            emptyList(),
            "模型名要填方舟的接入点 ID（ep-...），不是模型展示名。",
            tools = true, vision = true, reasoning = false, search = false,
        ),
        ProviderInfo(
            "hunyuan", "腾讯混元", "https://api.hunyuan.cloud.tencent.com/v1",
            listOf("hunyuan-turbos-latest"),
            "OpenAI 兼容；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "spark", "讯飞星火", "https://spark-api-open.xf-yun.com/v1",
            listOf("generalv3.5"),
            "OpenAI 兼容；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "minimax", "MiniMax", "https://api.minimax.chat/v1",
            listOf("MiniMax-Text-01"),
            "OpenAI 兼容；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "yi", "零一万物 Yi", "https://api.lingyiwanwu.com/v1",
            listOf("yi-lightning"),
            "OpenAI 兼容；接口当前返回 410 / server_unavailable，服务可能已停用，建议换别家。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "baichuan", "百川智能", "https://api.baichuan-ai.com/v1",
            listOf("Baichuan4"),
            "OpenAI 兼容；工具可用。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "siliconflow", "硅基流动", "https://api.siliconflow.cn/v1",
            listOf("deepseek-ai/DeepSeek-V3", "deepseek-ai/DeepSeek-R1"),
            "聚合平台；DeepSeek 等推理模型可调思考程度，其他模型跟随厂商。",
            tools = true, vision = false, reasoning = true, search = false,
        ),
        ProviderInfo(
            "4sapi", "4sAPI 中转站", "https://4sapi.org/v1",
            listOf("gpt-6.2-sol", "deepseek-flash"),
            "New-API 中转站：推理模型带工具时自动走 /v1/responses；不启用余额停止线，额度误报时继续发送。",
            tools = true, vision = true, reasoning = true, search = false,
        ),
        ProviderInfo(
            "openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
            listOf("openai/gpt-4o-mini", "anthropic/claude-3.7-sonnet", "deepseek/deepseek-r1"),
            "聚合平台，一个 Key 接多家；工具/视觉/思考都看底层模型。",
            tools = true, vision = true, reasoning = true, search = false,
        ),
        ProviderInfo(
            "groq", "Groq", "https://api.groq.com/openai/v1",
            listOf("llama-3.3-70b-versatile"),
            "OpenAI 兼容，速度快；工具看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "mistral", "Mistral", "https://api.mistral.ai/v1",
            listOf("mistral-small-latest"),
            "OpenAI 兼容；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "xai", "xAI Grok", "https://api.x.ai/v1",
            listOf("grok-3-mini"),
            "OpenAI 兼容；工具可用，视觉看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "together", "Together AI", "https://api.together.xyz/v1",
            listOf("meta-llama/Llama-3.3-70B-Instruct-Turbo"),
            "聚合平台；工具看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "fireworks", "Fireworks AI", "https://api.fireworks.ai/inference/v1",
            emptyList(),
            "端点正常；请填账户里已部署的模型（如 accounts/fireworks/models/...），旧默认模型已不可用。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "deepinfra", "DeepInfra", "https://api.deepinfra.com/v1/openai",
            listOf("meta-llama/Llama-3.3-70B-Instruct"),
            "聚合平台；工具看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "nvidia", "NVIDIA NIM", "https://integrate.api.nvidia.com/v1",
            emptyList(),
            "端点正常；默认模型 meta/llama-3.3-70b-instruct 已于 2026-08 下线，请填当前可用模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "cerebras", "Cerebras", "https://api.cerebras.ai/v1",
            listOf("llama3.3-70b"),
            "OpenAI 兼容，速度快；工具看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "sambanova", "SambaNova", "https://api.sambanova.ai/v1",
            listOf("Meta-Llama-3.3-70B-Instruct"),
            "OpenAI 兼容；工具看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "ollama", "Ollama（本机）", "http://localhost:11434/v1",
            listOf("llama3.2", "qwen2.5"),
            "本机模型；先在 Ollama 里 pull 模型，工具支持看模型。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "lmstudio", "LM Studio（本机）", "http://localhost:1234/v1",
            listOf("local-model"),
            "本机 OpenAI 兼容服务；模型名以 LM Studio 里加载的为准。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
        ProviderInfo(
            "vllm", "vLLM（本机/自建）", "http://localhost:8000/v1",
            listOf("local-model"),
            "自建 OpenAI 兼容服务；模型名以服务端为准。",
            tools = true, vision = false, reasoning = false, search = false,
        ),
    )

    fun find(id: String): ProviderInfo? = all.firstOrNull { it.id == id }

    fun infer(baseUrl: String, model: String): ProviderInfo? {
        val host = baseUrl.substringAfter("://", "").substringBefore('/').lowercase()
        if (host.isNotBlank()) {
            all.firstOrNull { p ->
                val ph = p.baseUrl.substringAfter("://", "").substringBefore('/').lowercase()
                ph.isNotBlank() && host == ph
            }?.let { return it }
        }
        val m = model.lowercase()
        return when {
            m.contains("deepseek") -> find("deepseek")
            m.contains("gemini") -> find("gemini")
            m.startsWith("qwen") -> find("qwen")
            m.contains("kimi") || m.contains("moonshot") -> find("moonshot")
            m.startsWith("glm") -> find("zhipu")
            m.contains("ernie") -> find("baidu")
            m.contains("hunyuan") -> find("hunyuan")
            m.contains("spark") -> find("spark")
            m.contains("minimax") -> find("minimax")
            m.startsWith("yi-") -> find("yi")
            m.contains("baichuan") -> find("baichuan")
            m.startsWith("gpt-") || Regex("^(o1|o3|o4|o5)").containsMatchIn(m) -> find("openai")
            else -> null
        }
    }

    fun resolve(baseUrl: String, model: String, providerId: String): ProviderInfo? =
        find(providerId) ?: infer(baseUrl, model)

    /** 4sAPI（New-API 中转站）适配标记。 */
    fun is4sApi(baseUrl: String): Boolean = baseUrl.contains("4sapi.org", true)

    /** 4sAPI 上 GPT-6 / GPT-5 / o 系列推理模型带工具时 /chat/completions 会拒绝 reasoning_effort，须走 /v1/responses。 */
    fun preferResponses(baseUrl: String, model: String): Boolean =
        is4sApi(baseUrl) && Regex(
            "gpt-6|gpt-5|(^|[/:])o[1345](-|$)", RegexOption.IGNORE_CASE
        ).containsMatchIn(model)

    fun isOpenAiReasoning(model: String): Boolean {
        val m = model.lowercase()
        return Regex("(^|[/:])o[1345](-|$)|gpt-5").containsMatchIn(m)
    }

    /** 只给确实认识的推理模型发 reasoning_effort，避免别的厂商 400。 */
    fun supportsReasoning(p: ProviderInfo?, model: String): Boolean {
        if (p?.id == "deepseek") return true
        if (p == null && model.contains("deepseek", ignoreCase = true)) return true
        return isOpenAiReasoning(model)
    }

    fun isDeepSeek(p: ProviderInfo?, baseUrl: String): Boolean =
        p?.id == "deepseek" || baseUrl.contains("deepseek", ignoreCase = true)

    // ------------------------------------------------------------ 上下文窗口

    /** 认不出来时的保守默认：按 32K 算，宁可早点压缩也不要把请求撑爆。 */
    const val DEFAULT_CONTEXT = 32_768

    /**
     * 该模型的最大上下文窗口（token）。
     *
     * 用途：决定上下文压缩什么时候启动——占用到窗口的 95% 就该压了。
     * 这里不联网查，只按模型名的已知特征匹配：
     *   1. 名字里带 -8k / 128k / 1m 这类后缀的，直接按后缀算（最准）
     *   2. 再按厂商/系列的已知窗口算
     *   3. 都不认识就退回 DEFAULT_CONTEXT
     *
     * 注意窗口是「输入+输出」的总量，调用方要再减去输出预留才是可用输入预算。
     */
    fun contextWindow(model: String, providerId: String = ""): Int {
        val m = model.lowercase().trim()
        if (m.isEmpty()) return DEFAULT_CONTEXT

        Regex("(?:^|[-_/: ])([0-9]{1,4})k(?:$|[-_/: ])").find(m)?.let {
            it.groupValues[1].toIntOrNull()?.let { n -> if (n in 1..4096) return n * 1024 }
        }
        Regex("(?:^|[-_/: ])([0-9]{1,2})m(?:$|[-_/: ])").find(m)?.let {
            it.groupValues[1].toIntOrNull()?.let { n -> if (n in 1..16) return n * 1_048_576 }
        }

        return when {
            m.contains("gemini") -> 1_048_576
            // DeepSeek 两代模型的窗口差一个数量级，必须分开判：
            //   V4 系列（deepseek-flash / deepseek-v4-pro / 旧别名 deepseek-v4-flash）
            //     官方文档：CONTEXT LENGTH = 1M，MAX OUTPUT = 384K；
            //   V3/R1 时代（deepseek-chat / deepseek-reasoner）：128K。
            // 以前一律按 128K，于是 1M 的模型被当成 128K：界面上显示"自动：131072"，
            // 和用户手填的 1M 对不上，压缩阈值也就跟着错。
            m.contains("deepseek") -> when {
                m.contains("flash") || m.contains("v4") || m.contains("v3.2") -> 1_048_576
                else -> 131_072
            }
            m.contains("kimi") || m.contains("moonshot") -> 131_072
            m.contains("qwen-max") -> 32_768
            m.contains("qwen") -> 131_072
            m.contains("glm") -> 131_072
            m.contains("minimax") -> 204_800
            m.contains("ernie-4.5") || m.contains("ernie-turbo") -> 131_072
            m.contains("ernie") -> 8_192
            m.contains("hunyuan") -> 32_768
            m.contains("spark") -> 32_768
            m.contains("doubao") || m.startsWith("ep-") -> 131_072
            m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") -> 200_000
            m.contains("gpt-5") -> 400_000
            m.contains("gpt-4.1") || m.contains("gpt-4o") || m.contains("gpt-4-turbo") -> 128_000
            m.contains("yi-") -> 32_768
            m.contains("claude") -> 200_000
            providerId == "deepseek" -> 131_072
            else -> DEFAULT_CONTEXT
        }
    }
}
