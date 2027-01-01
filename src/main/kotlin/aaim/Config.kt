package aaim

import kotlinx.serialization.json.*
import java.io.File

/** ~/.aaim/config.json（与 Android 版同一组字段：base_url / api_key / model / max_tokens / deep_think） */
class Config(val path: String, @Volatile var root: JsonObject) {

    val baseUrl: String get() = root["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val apiKey: String get() = root["api_key"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val model: String get() = root["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
    /** 各功能独立模型（better_chat/summary/memory/title/suggestions/subagent/automation）；留空跟随主模型。 */
    val featureModels: Map<String, String>
        get() {
            val o = root["feature_models"] as? JsonObject ?: return emptyMap()
            val out = LinkedHashMap<String, String>()
            o.forEach { (k, v) ->
                val m = v.jsonPrimitive.contentOrNull?.trim().orEmpty()
                if (m.isNotBlank() && k in FEATURE_MODEL_KEYS) out[k] = m
            }
            return out
        }
    fun modelFor(feature: String): String = featureModels[feature]?.takeIf { it.isNotBlank() } ?: model
    val maxTokens: Int get() = root["max_tokens"]?.jsonPrimitive?.intOrNull ?: 393_216
    /** 价格显示小数位数（0–8，默认 4）：只影响界面/成本统计里的价格格式。 */
    val priceDecimals: Int get() = (root["price_decimals"]?.jsonPrimitive?.intOrNull ?: 4).coerceIn(0, 8)
    /** 回放历史对话时是否额外压缩 read/readFile 结果（默认关：用户要求 read 内容完整发送；界面预览由文件恢复）。 */
    val compactOldReads: Boolean get() = root["compact_old_reads"]?.jsonPrimitive?.booleanOrNull ?: false
    val compactOldReadsChars: Int get() = (root["compact_old_reads_chars"]?.jsonPrimitive?.intOrNull ?: 500).coerceIn(100, 10000)
    /** 随轮次增大渐进精简历史 read/write 内容（缓存友好：按轮次桶单调降级）。 */
    val thinOldTools: Boolean get() = root["thin_old_tools"]?.jsonPrimitive?.booleanOrNull ?: true
    val thinFullTurns: Int get() = (root["thin_full_turns"]?.jsonPrimitive?.intOrNull ?: 2).coerceIn(0, 20)
    val thinCompactTurns: Int get() = (root["thin_compact_turns"]?.jsonPrimitive?.intOrNull ?: 5).coerceIn(0, 40)
    /** 成本显示币种：CNY（默认，官方人民币牌价）或 USD（按 usd_cny_rate 换算显示）。 */
    val costCurrency: String get() =
        if (root["cost_currency"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase() == "USD") "USD" else "CNY"
    /** 美元显示汇率：1 USD = N CNY（默认 7.2，可配 1–20）。 */
    /** 界面语言：zh / en / ja / fr / es（默认中文）。 */
    /** 界面工具结果字符上限：0 = 不限制（默认显示完整工具结果）。 */
    val uiToolPreviewChars: Int get() =
        (root["ui_tool_preview_chars"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 200_000)
    /** 无限模式：仅在用户点击同意责任声明后生效（必须同时存在 consent 时间戳）。 */
    val unlimitedMode: Boolean
        get() = (root["unlimited_mode"]?.jsonPrimitive?.booleanOrNull ?: false) && unlimitedConsentAt.isNotBlank()
    val unlimitedConsentAt: String
        get() = root["unlimited_consent_at"]?.jsonPrimitive?.contentOrNull.orEmpty()
    /** 任务栏/托盘图标：auto（深色→v1 蓝色渐变，浅色→v2 线稿 A）/ v1 / v2。 */
    val taskbarIcon: String get() = TaskbarIcon.normalizeSetting(root["taskbar_icon"]?.jsonPrimitive?.contentOrNull)
    val uiLang: String get() {
        val v = root["ui_lang"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        return if (v in setOf("zh", "en", "ja", "fr", "es")) v!! else "zh"
    }
    val usdCnyRate: Double get() {
        val v = root["usd_cny_rate"]?.jsonPrimitive?.doubleOrNull
            ?: root["usd_cny_rate"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull() ?: 7.2
        return if (v in 1.0..20.0) v else 7.2
    }

    /**
     * 用户手填的最大上下文窗口（token）。0 / 缺失 = 让程序按模型名自动判断。
     *
     * 为什么要能手填：Providers.contextWindow 是**按模型名猜**的，同一串名字在不同
     * 服务商那里窗口并不一样（比如挂着 128k 名字、实际只给 64k），猜大了压缩不会触发、
     * 请求被服务端 400 掉；猜小了动不动就压缩，界面上不断冒出「上下文已压缩」。
     * 填了就以用户为准，压缩时机和界面上的提示都跟着它走。
     */
    val contextWindow: Int get() {
        val v = root["context_window"]?.jsonPrimitive?.intOrNull ?: 0
        return if (v in 1_000..20_000_000) v else 0
    }
    val deepThink: Boolean get() = root["deep_think"]?.jsonPrimitive?.booleanOrNull ?: false
    /** 默认流式；个别接口不支持时 Agent 会自动退回同步。 */
    val stream: Boolean get() = root["stream"]?.jsonPrimitive?.booleanOrNull ?: true
    /** 深度回答（内置 BetterChat）。关闭后不把 betterChat 工具给模型。 */
    val betterChatEnabled: Boolean get() = root["better_chat_enabled"]?.jsonPrimitive?.booleanOrNull ?: true
    /** 思考程度：off / low / medium / high。旧字段 deep_think=true 视为 high。 */
    val thinkLevel: String get() {
        val v = root["think_level"]?.jsonPrimitive?.contentOrNull?.lowercase()
        if (v in setOf("off", "low", "medium", "high")) return v!!
        // 默认不额外思考；用户显式开 deep_think 才用 high，或在设置里选档位。
        return if (deepThink) "high" else "off"
    }

    /**
     * 账户余额停止线（按余额接口返回的币种）。0 / 未设置 = 不启用。
     * 余额低于或等于这个值时，不再发起新的模型请求。
     */
    val balanceStop: Double get() {
        val p = root["balance_stop"]?.jsonPrimitive ?: return 0.0
        val v = p.doubleOrNull ?: p.contentOrNull?.toDoubleOrNull() ?: return 0.0
        return if (v > 0.0) v else 0.0
    }

    /** 厂商预设 id（deepseek/openai/...）；空 = 自定义。 */
    val provider: String get() = root["provider"]?.jsonPrimitive?.contentOrNull.orEmpty()

    /** 联网方式：api = 服务商搜索接口，device = 本机 Bing RSS。默认服务商。 */
    val webMode: String get() = root["web_mode"]?.jsonPrimitive?.contentOrNull ?: "api"
    /** 独立的搜索 Key/地址；留空时沿用模型的。 */
    val webApiKey: String get() = root["web_api_key"]?.jsonPrimitive?.contentOrNull ?: ""
    val webApiBase: String get() = root["web_api_base"]?.jsonPrimitive?.contentOrNull ?: ""
    val webApiStyle: String get() = root["web_api_style"]?.jsonPrimitive?.contentOrNull ?: "deepseek"

    /** 生图（文生图）独立配置；地址/Key 留空时沿用模型配置。 */
    val imageGenBase: String get() = root["image_gen_base"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val imageGenKey: String get() = root["image_gen_key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val imageGenModel: String get() = root["image_gen_model"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    val imageGenSize: String
        get() = root["image_gen_size"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            ?: "1024x1024"

    fun problem(): String? = when {
        baseUrl.isBlank() -> "还没填 base_url"
        apiKey.isBlank() -> "还没填 api_key"
        model.isBlank() -> "还没填 model"
        else -> null
    }

    /** 合并写入（只改给出的键），原子替换文件，避免进程/更新中断写出半截配置。 */
    @Synchronized
    fun save(update: Map<String, JsonElement>) {
        val merged = root.toMutableMap()
        merged.putAll(update)
        val f = File(path)
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp-" + ProcessHandle.current().pid() + "-" + System.nanoTime())
        tmp.writeText(JsonObject(merged).toString())
        try {
            java.nio.file.Files.move(
                tmp.toPath(), f.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            java.nio.file.Files.move(
                tmp.toPath(), f.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
        }
        root = JsonObject(merged)
    }

    companion object {
        /** 配置结构版本；升级时用于执行一次性迁移。 */
        const val CONFIG_SCHEMA_VERSION = 2

        fun load(): Config {
            val dir = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
            val f = File(dir, "config.json")
            if (!f.isFile) {
                f.writeText(
                    """
                    {
                      "base_url": "",
                      "api_key": "",
                      "model": "",
                      "max_tokens": 393216,
                      "deep_think": false
                    }
                    """.trimIndent()
                )
            }
            val o = runCatching {
                Json.parseToJsonElement(f.readText()) as JsonObject
            }.getOrElse { JsonObject(emptyMap()) }
            val cfg = Config(f.absolutePath, o)
            // 默认开启省钱选项（设置里的「成本控制」）：缓存锚定、修剪旧工具输出、
            // 历史重建、空闲压缩都会生效。用户仍可在设置里关掉。
            val defaults: Map<String, JsonElement> = mapOf(
                "costlab_enabled" to JsonPrimitive(true),
                "costlab_cache" to JsonPrimitive(true),
                "costlab_prune" to JsonPrimitive(true),
                "costlab_reconstruct" to JsonPrimitive(true),
                "costlab_compress_tokens" to JsonPrimitive(4_500_000),
                "costlab_compress_target_tokens" to JsonPrimitive(28_000),
                "costlab_reconstruct_tokens" to JsonPrimitive(6_000_000),
                "costlab_budget" to JsonPrimitive(2_000_000),
                "costlab_sub_budget" to JsonPrimitive(2_400_000),
                "costlab_idle" to JsonPrimitive(30),
                "autostart_open_window" to JsonPrimitive(false),
                "automation_enabled" to JsonPrimitive(true),
                "automation_headless" to JsonPrimitive(true),
                "price_decimals" to JsonPrimitive(4),
                "compact_old_reads" to JsonPrimitive(false),
                "compact_old_reads_chars" to JsonPrimitive(500),
                "thin_old_tools" to JsonPrimitive(true),
                "thin_full_turns" to JsonPrimitive(2),
                "thin_compact_turns" to JsonPrimitive(5),
                "cost_currency" to JsonPrimitive("CNY"),
                "usd_cny_rate" to JsonPrimitive(7.2),
                "ui_lang" to JsonPrimitive("zh"),
                "unlimited_mode" to JsonPrimitive(false),
            )
            val update = LinkedHashMap<String, JsonElement>()
            val schema = cfg.root["config_version"]?.jsonPrimitive?.intOrNull ?: 1
            if (schema < CONFIG_SCHEMA_VERSION) {
                // 只升级配置结构版本号；成本控制开关保持原有语义（缺失字段走 defaults，显式值保留）。
                update["config_version"] = JsonPrimitive(CONFIG_SCHEMA_VERSION)
            }
            defaults.forEach { (k, v) ->
                if (cfg.root[k] == null && update[k] == null) update[k] = v
            }
            if (update.isNotEmpty()) runCatching { cfg.save(update) }
            return cfg
        }
    }
}


val FEATURE_MODEL_KEYS: List<String> = listOf("better_chat", "summary", "memory", "title", "suggestions", "subagent", "automation")
