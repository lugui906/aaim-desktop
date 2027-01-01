package aaim

import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate

/**
 * API 额度 / 余额查询。
 *
 * 不同厂商没有统一协议，这里只做“能查就查，查不到如实说”：
 *  - DeepSeek: GET /user/balance
 *  - Moonshot: GET /v1/users/me/balance
 *  - OpenRouter: GET /api/v1/credits
 *  - OpenAI: 旧版 /v1/dashboard/billing/credit_grants（需要旧版 key 权限）
 *  - 其他: 尝试几个常见余额端点
 *
 * 只在本机发请求，Key 只发给用户自己配置的接口。
 */
object Quota {

    data class Item(val label: String, val value: String)
    data class Result(
        val ok: Boolean,
        val provider: String,
        val message: String,
        val items: List<Item> = emptyList(),
        val raw: String = "",

        /** 可直接和用户停止线比较的可用余额；解析不到时为 null。 */
        val available: Double? = null,
        val currency: String = "",
    )

    data class StopStatus(
        val blocked: Boolean,
        val amount: Double? = null,
        val threshold: Double = 0.0,
        val currency: String = "",
        val message: String = "",
    )

    private data class Cached(val at: Long, val ttlMs: Long, val result: Result)
    private val stopCache = java.util.concurrent.ConcurrentHashMap<String, Cached>()

    private data class Candidate(val url: String, val label: String)

    fun fetch(cfg: Config, timeoutMs: Int = 0): Result {
        if (cfg.apiKey.isBlank()) return Result(false, "", "还没有配置 API Key")
        val p = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)
        val provider = p?.id ?: inferProvider(cfg.baseUrl)
        val base = cfg.baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return Result(false, provider, "还没有配置接口地址")
        if (Providers.is4sApi(base)) {
            return Result(false, "4sapi",
                "4sAPI 中转站不提供统一余额查询接口，请以中转站后台为准；" +
                    "非 DeepSeek 接口不启用余额停止线，请求照常发送。")
        }

        val candidates = when (provider) {
            "deepseek" -> listOf(
                Candidate(endpoint(base, "/user/balance"), "DeepSeek 余额"),
                Candidate(endpoint(base, "/v1/user/balance"), "DeepSeek 余额"),
            )
            "moonshot" -> listOf(
                Candidate(endpoint(base, "/users/me/balance"), "Moonshot 余额"),
                Candidate(endpoint(base, "/v1/users/me/balance"), "Moonshot 余额"),
            )
            "openrouter" -> listOf(
                Candidate("https://openrouter.ai/api/v1/credits", "OpenRouter 额度"),
                Candidate(endpoint(base, "/credits"), "OpenRouter 额度"),
            )
            "openai" -> listOf(
                Candidate(endpoint(base, "/dashboard/billing/credit_grants"), "OpenAI 额度"),
                Candidate(endpoint(base, "/v1/dashboard/billing/credit_grants"), "OpenAI 额度"),
                Candidate(
                    endpoint(base, "/organization/costs?start_time=" +
                        LocalDate.now().minusDays(30).toString().replace("-", "")),
                    "OpenAI 近 30 天用量",
                ),
            )
            else -> listOf(
                Candidate(endpoint(base, "/user/balance"), "余额"),
                Candidate(endpoint(base, "/v1/user/balance"), "余额"),
                Candidate(endpoint(base, "/credits"), "额度"),
                Candidate(endpoint(base, "/dashboard/billing/credit_grants"), "额度"),
            )
        }.distinctBy { it.url }

        var lastError = ""
        for (c in candidates) {
            val r = runCatching { request(c.url, cfg.apiKey, timeoutMs) }.getOrElse {
                lastError = it.message ?: it.toString()
                continue
            }
            val (code, body) = r
            if (code !in 200..299) {
                lastError = "HTTP $code：" + body.replace("\n", " ").take(180)
                continue
            }
            val parsed = parse(provider, body)
            if (parsed.ok) return parsed.copy(provider = provider)
            lastError = parsed.message
        }
        return Result(
            false,
            provider,
            "没有取到额度。厂商可能不提供余额接口，或当前 Key 没有账单权限。" +
                if (lastError.isNotBlank()) "（$lastError）" else "",
        )
    }

    private fun inferProvider(base: String): String {
        val u = base.lowercase()
        return when {
            u.contains("deepseek") -> "deepseek"
            u.contains("moonshot") -> "moonshot"
            u.contains("openrouter") -> "openrouter"
            u.contains("openai") -> "openai"
            u.contains("siliconflow") -> "siliconflow"
            else -> ""
        }
    }

    /** 拼端点，避免 base 已经带 /v1 时拼成 /v1/v1。 */
    private fun endpoint(base: String, path: String): String {
        val b = base.trimEnd('/')
        val p = path.trimStart('/')
        return if (b.endsWith("/v1") && p.startsWith("v1/")) b + "/" + p.removePrefix("v1/") else b + "/" + p
    }

    private fun request(url: String, key: String, timeoutMs: Int = 0): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = if (timeoutMs > 0) timeoutMs else 8_000
            readTimeout = if (timeoutMs > 0) timeoutMs else 10_000
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "Aaim/1.1.6")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            code to body
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(provider: String, body: String): Result {
        val root = runCatching {
            Json.parseToJsonElement(body) as? JsonObject
        }.getOrNull() ?: return Result(false, provider, "返回内容不是 JSON")

        val items = mutableListOf<Item>()
        var available: Double? = null
        var currency = ""
        fun num(o: JsonObject, key: String): String? =
            o[key]?.jsonPrimitive?.contentOrNull
        fun add(label: String, value: String?) {
            if (!value.isNullOrBlank()) items.add(Item(label, value))
        }

        // DeepSeek: balance_infos[{currency,total_balance,granted_balance,topped_up_balance}]
        (root["balance_infos"] as? JsonArray)?.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            val cur = o["currency"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val suffix = if (cur.isBlank()) "" else " · $cur"
            add("总余额$suffix", num(o, "total_balance"))
            add("赠送余额$suffix", num(o, "granted_balance"))
            add("充值余额$suffix", num(o, "topped_up_balance"))
            if (available == null) {
                num(o, "total_balance")?.toDoubleOrNull()?.let {
                    available = it
                    currency = cur
                }
            }
        }

        // OpenRouter / 通用 data {...}
        (root["data"] as? JsonObject)?.let { d ->
            add("总额度", num(d, "total_credits") ?: num(d, "available_balance"))
            add("已用", num(d, "total_usage") ?: num(d, "used_balance"))
            add("可用余额", num(d, "available_balance") ?: num(d, "balance"))
            add("现金余额", num(d, "cash_balance"))
            add("赠送余额", num(d, "voucher_balance"))
            if (available == null) {
                (num(d, "available_balance") ?: num(d, "balance") ?: num(d, "cash_balance"))
                    ?.toDoubleOrNull()?.let { available = it }
                if (available == null) {
                    val total = num(d, "total_credits")?.toDoubleOrNull()
                    val used = num(d, "total_usage")?.toDoubleOrNull()
                    if (total != null && used != null) available = total - used
                }
            }
        }

        // OpenAI 旧版 credit_grants / 通用字段
        add("总额度", num(root, "total_granted") ?: num(root, "total_credits"))
        add("已用", num(root, "total_used") ?: num(root, "total_usage"))
        add("可用额度", num(root, "total_available") ?: num(root, "available_balance"))
        add("余额", num(root, "balance"))
        if (available == null) {
            (num(root, "total_available") ?: num(root, "available_balance") ?: num(root, "balance"))
                ?.toDoubleOrNull()?.let { available = it }
        }

        // 很多厂商把金额放在 result / data 的数组里，做一次浅层兜底
        if (items.isEmpty()) {
            val numbers = root.entries.filter { (_, v) ->
                v is JsonPrimitive && (v.isString || v.contentOrNull?.toDoubleOrNull() != null)
            }
            numbers.take(8).forEach { (k, v) ->
                val value = v.jsonPrimitive.contentOrNull ?: ""
                if (value.isNotBlank() && k !in setOf("code", "message", "msg", "success")) {
                    add(k, value)
                }
            }
        }

        if (items.isEmpty()) {
            val msg = num(root, "message") ?: num(root, "msg") ?: "接口返回了数据，但没有识别到余额字段"
            return Result(false, provider, msg, raw = body.take(800))
        }
        val unavailable = root["is_available"]?.jsonPrimitive?.booleanOrNull == false
        if (currency.isBlank()) {
            currency = when (provider) {
                "deepseek", "moonshot" -> "CNY"
                "openrouter", "openai" -> "USD"
                else -> ""
            }
        }
        return Result(
            true,
            provider,
            if (unavailable) "账户当前不可用" else "查询成功",
            items,
            body.take(800),
            available = available,
            currency = currency,
        )
    }

    /**
     * 余额停止线检查。
     *
     * **异步**：网络查询永远不放在用户发送消息的路径上。后台定时刷新缓存，
     * Agent / BetterChat 每次请求前只读缓存，达到线就停；没有缓存或缓存过期
     * 只触发后台刷新，不阻塞本轮模型请求。查不到余额时放行，由模型接口报错。
     */
    private val stopScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob(),
    )
    private val refreshing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun stopKey(cfg: Config, threshold: Double): String = listOf(
        cfg.baseUrl, cfg.model, cfg.provider,
        cfg.apiKey.length.toString(), cfg.apiKey.hashCode().toString(),
        threshold.toString(),
    ).joinToString("|")

    /**
     * 余额停止线只对 DeepSeek 官方接口生效。
     * 非 DeepSeek / 中转站经常没有可信余额接口或故意谎报额度不足，
     * 绝不能据此预先拦截请求——照常发送，让真实模型响应决定结果。
     */
    fun stopEnforced(cfg: Config): Boolean {
        val base = cfg.baseUrl.lowercase()
        if (base.contains("api.deepseek.com")) return true
        val provider = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)?.id
        return provider == "deepseek" && base.contains("deepseek")
    }

    private fun supportsStop(cfg: Config): Boolean = stopEnforced(cfg)

    private fun statusOf(r: Result, threshold: Double): StopStatus {
        val amount = r.available
        if (!r.ok || amount == null || amount > threshold) {
            return StopStatus(false, amount, threshold, r.currency)
        }
        val unit = if (r.currency.isBlank()) "" else " " + r.currency
        val fmt = { n: Double -> String.format(java.util.Locale.US, "%.2f", n) }
        return StopStatus(
            blocked = true,
            amount = amount,
            threshold = threshold,
            currency = r.currency,
            message = "账户可用余额 ${fmt(amount)}$unit 已达到停止线 ${fmt(threshold)}$unit。" +
                "已停止发起新的模型请求；充值或调低停止线后再继续。",
        )
    }

    /** 后台刷新一次余额；不阻塞调用方。 */
    fun refreshAsync(cfg: Config) {
        val threshold = cfg.balanceStop
        if (threshold <= 0.0 || !supportsStop(cfg)) return
        val key = stopKey(cfg, threshold)
        val c = stopCache[key]
        if (c != null && System.currentTimeMillis() - c.at < c.ttlMs) return
        if (!refreshing.add(key)) return
        stopScope.launch {
            try {
                refresh(cfg)
            } finally {
                refreshing.remove(key)
            }
        }
    }

    /** 同步查询并写入缓存。只给后台循环/诊断用，不放在聊天请求路径上。 */
    fun refresh(cfg: Config): StopStatus {
        val threshold = cfg.balanceStop
        if (threshold <= 0.0) return StopStatus(false)
        if (!supportsStop(cfg)) return StopStatus(false)

        val key = stopKey(cfg, threshold)
        val fresh = fetch(cfg, timeoutMs = 2_500)
        val ttl = if (fresh.ok && fresh.available != null) 30_000L else 300_000L
        stopCache[key] = Cached(System.currentTimeMillis(), ttl, fresh)
        return statusOf(fresh, threshold)
    }

    /** 聊天请求路径调用：只读缓存，必要时启动后台刷新，不等待网络。 */
    fun cachedStop(cfg: Config): StopStatus {
        val threshold = cfg.balanceStop
        if (threshold <= 0.0) return StopStatus(false)
        val key = stopKey(cfg, threshold)
        val c = stopCache[key]
        if (c == null || System.currentTimeMillis() - c.at >= c.ttlMs) refreshAsync(cfg)
        return if (c == null) StopStatus(false, null, threshold, "")
        else statusOf(c.result, threshold)
    }

    /** 兼容旧调用；force=true 会同步查询，正常聊天路径应使用 cachedStop。 */
    fun checkStop(cfg: Config, force: Boolean = false): StopStatus =
        if (force) refresh(cfg) else cachedStop(cfg)

}
