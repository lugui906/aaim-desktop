package aaim

import kotlinx.serialization.json.*

/**
 * 独立工具 API（搜索 / 图片搜索 / 网页抓取）。
 *
 * 可独立于对话模型的 base_url / api_key 配置：
 *  - web_api_style = deepseek：DeepSeek Search API（/v1/tools/search、/v1/tools/fetch）
 *  - web_api_style = tavily：Tavily Search API（POST /search）
 *  - web_api_style = custom：通用 JSON 搜索接口（results/data/items 数组）
 * web_api_base 为空时沿用模型 base_url；web_api_key 为空时沿用模型 api_key。
 */
object SearchApi {
    data class Result(
        val title: String = "",
        val url: String = "",
        val snippet: String = "",
        val summary: String = "",
        val content: String = "",
        val date: String = "",
        val authority: Int? = null,
    )

    fun base(cfg: Config): String = cfg.webApiBase.ifBlank { cfg.baseUrl }.trim().trimEnd('/')
    fun key(cfg: Config): String = cfg.webApiKey.ifBlank { cfg.apiKey }.trim()
    fun style(cfg: Config): String = cfg.webApiStyle.trim().lowercase().ifBlank { "deepseek" }
    fun root(cfg: Config): String {
        val b = base(cfg)
        return if (b.endsWith("/v1")) b else "$b/v1"
    }

    fun configured(cfg: Config): Boolean = base(cfg).isNotBlank() && key(cfg).isNotBlank()

    private fun postJson(url: String, key: String, body: String, timeoutSec: Int, sid: String? = null): String? = runCatching {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = minOf(timeoutSec.coerceIn(5, 120) * 1000, 15_000)
            readTimeout = timeoutSec.coerceIn(5, 120) * 1000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        if (code !in 200..299) null else text
    }.getOrNull()

    /** 文本搜索；失败返回 null（调用方回退 Bing RSS），无结果返回空列表。 */
    fun search(cfg: Config, query: String, count: Int = 8, timeoutSec: Int = 25, sid: String? = null): List<Result>? {
        if (cfg.webMode == "device" || !configured(cfg)) return null
        val n = count.coerceIn(1, 50)
        return when (style(cfg)) {
            "tavily" -> searchTavily(cfg, query, n, timeoutSec, sid)
            "custom" -> searchCustom(cfg, query, n, timeoutSec, sid)
            else -> searchDeepSeek(cfg, query, n, timeoutSec, sid)
        }
    }

    private fun searchDeepSeek(cfg: Config, query: String, n: Int, timeoutSec: Int, sid: String?): List<Result>? {
        val body = buildJsonObject {
            put("type", "text")
            put("query", query)
            put("count", n)
            put("need_content", true)
        }.toString()
        val raw = postJson(root(cfg) + "/tools/search", key(cfg), body, timeoutSec, sid) ?: return null
        val rootObj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val arr = rootObj["results"] as? JsonArray ?: return null
        val out = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val url = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val snippet = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val summary = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val content = o["content"]?.let { c -> if (c is JsonPrimitive) c.contentOrNull.orEmpty() else "" }.orEmpty()
            if (title.isBlank() && url.isBlank()) return@mapNotNull null
            Result(title, url, snippet, summary, content,
                date = o["date"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                authority = o["authority"]?.jsonPrimitive?.intOrNull)
        }.take(n)
        if (out.isNotEmpty() && sid != null) CostLab.recordSearch(sid, 1)
        return out
    }

    private fun searchTavily(cfg: Config, query: String, n: Int, timeoutSec: Int, sid: String?): List<Result>? {
        val b = base(cfg)
        val url = when {
            b.isBlank() -> "https://api.tavily.com/search"
            b.endsWith("/search") -> b
            else -> b.trimEnd('/') + "/search"
        }
        val body = buildJsonObject {
            put("api_key", key(cfg))
            put("query", query)
            put("max_results", n)
            put("search_depth", "basic")
            put("include_answer", false)
        }.toString()
        val raw = postJson(url, key(cfg), body, timeoutSec, sid) ?: return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val arr = obj["results"] as? JsonArray ?: return null
        val out = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val u = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isBlank() && u.isBlank()) return@mapNotNull null
            Result(title, u, snippet = content, summary = content, content = content)
        }.take(n)
        if (out.isNotEmpty() && sid != null) CostLab.recordSearch(sid, 1)
        return out
    }

    private fun searchCustom(cfg: Config, query: String, n: Int, timeoutSec: Int, sid: String?): List<Result>? {
        val b = base(cfg)
        val url = when {
            b.endsWith("/search") || b.endsWith("/tools/search") -> b
            b.endsWith("/v1") -> "$b/search"
            else -> "$b/v1/search"
        }
        val body = buildJsonObject {
            put("query", query)
            put("count", n)
            put("max_results", n)
        }.toString()
        val raw = postJson(url, key(cfg), body, timeoutSec, sid) ?: return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val arr = (obj?.get("results") as? JsonArray)
            ?: (obj?.get("data") as? JsonArray)
            ?: (obj?.get("items") as? JsonArray)
            ?: return null
        val out = arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val u = (o["url"] ?: o["link"] ?: o["href"])?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val snippet = (o["snippet"] ?: o["description"])?.jsonPrimitive?.contentOrNull.orEmpty()
            val summary = (o["summary"] ?: o["content"] ?: o["text"])?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isBlank() && u.isBlank()) return@mapNotNull null
            Result(title, u, snippet, summary, summary)
        }.take(n)
        if (out.isNotEmpty() && sid != null) CostLab.recordSearch(sid, 1)
        return out
    }

    /** 服务商抓取（目前 DeepSeek /tools/fetch）；失败返回 null 由调用方直连抓取。 */
    fun fetch(cfg: Config, url: String, timeoutSec: Int = 25): String? {
        if (cfg.webMode == "device" || !configured(cfg) || style(cfg) != "deepseek") return null
        val body = buildJsonObject { put("url", url) }.toString()
        val raw = postJson(root(cfg) + "/tools/fetch", key(cfg), body, timeoutSec) ?: return null
        val o = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val text = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isBlank()) return null
        return (if (title.isBlank()) "" else "$title\n") + text.replace(Regex("""\\([^\w\s])"""), "$1").take(20_000)
    }
}
