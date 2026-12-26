package aaim

import kotlinx.serialization.json.*

/**
 * 多个模型 / 多个 API 账户。
 *
 * 以前配置只有一个 model + api_key；切换模型时旧 Key 被覆盖，用户没法同时保留
 * DeepSeek、OpenAI、通义等账户。现在把账户独立存进 model_accounts：
 * 每条账户绑定「厂商 + 接口地址 + 模型 + Key」，切换账户时只改当前活动字段。
 */
object Accounts {
    private const val KEY = "model_accounts"

    private fun read(cfg: Config): JsonArray = cfg.root[KEY] as? JsonArray ?: JsonArray(emptyList())

    private fun write(cfg: Config, arr: JsonArray) {
        val models = arr.mapNotNull {
            (it as? JsonObject)?.get("model")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)
        }.distinct()
        cfg.save(mapOf(
            KEY to arr,
            "enabled_models" to JsonArray(models.map { JsonPrimitive(it) }),
        ))
    }

    /** 首次使用旧配置时，把当前单 Key 迁移成一条账户，避免设置页空着。 */
    fun ensure(cfg: Config) {
        if (read(cfg).isNotEmpty()) return
        if (cfg.model.isBlank() && cfg.apiKey.isBlank()) return
        val arr = buildJsonArray {
            add(buildJsonObject {
                put("id", "default")
                put("label", cfg.provider.ifBlank { "默认账户" })
                put("provider", cfg.provider)
                put("base_url", cfg.baseUrl)
                put("model", cfg.model)
                put("api_key", cfg.apiKey)
            })
        }
        write(cfg, arr)
        cfg.save(mapOf("active_account_id" to JsonPrimitive("default")))
    }

    fun list(cfg: Config): List<JsonObject> {
        ensure(cfg)
        return read(cfg).mapNotNull { it as? JsonObject }
    }

    fun models(cfg: Config): List<String> {
        val out = LinkedHashSet<String>()
        list(cfg).forEach { a -> a["model"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotBlank)?.let(out::add) }
        cfg.model.trim().takeIf(String::isNotBlank)?.let(out::add)
        return out.toList()
    }

    /** 给设置页的脱敏快照，绝不把完整 Key 发回浏览器。 */
    fun masked(cfg: Config): JsonArray = buildJsonArray {
        list(cfg).forEach { a ->
            val key = a["api_key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            add(buildJsonObject {
                a["id"]?.let { put("id", it) }
                put("label", a["label"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("provider", a["provider"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("base_url", a["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("model", a["model"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("masked", if (key.length >= 8) key.take(4) + "…" + key.takeLast(4) else if (key.isBlank()) "" else "已保存")
                val activeId = cfg.root["active_account_id"]?.jsonPrimitive?.contentOrNull
                put("active", if (activeId.isNullOrBlank()) {
                    cfg.model == a["model"]?.jsonPrimitive?.contentOrNull &&
                        cfg.baseUrl == a["base_url"]?.jsonPrimitive?.contentOrNull
                } else activeId == a["id"]?.jsonPrimitive?.contentOrNull)
            })
        }
    }

    fun add(cfg: Config, label: String, provider: String, baseUrl: String, model: String, apiKey: String, activate: Boolean = true): String {
        val m = model.trim()
        if (m.isBlank()) return "ERROR: 模型名不能为空"
        if (apiKey.isBlank()) return "ERROR: API Key 不能为空"
        val id = "acct-" + System.currentTimeMillis()
        val arr = read(cfg).toMutableList()
        val obj = buildJsonObject {
            put("id", id)
            put("label", label.trim().ifBlank { provider.ifBlank { m } })
            put("provider", provider.trim())
            put("base_url", baseUrl.trim().trimEnd('/'))
            put("model", m)
            put("api_key", apiKey.trim())
        }
        // 同一个模型也可以配不同账户（例如两个 DeepSeek Key）；不要按模型覆盖。
        arr.add(obj)
        write(cfg, JsonArray(arr))
        if (activate || cfg.model.isBlank()) activate(cfg, id)
        return id
    }

    fun activate(cfg: Config, id: String): Boolean {
        val a = read(cfg).mapNotNull { it as? JsonObject }.firstOrNull {
            it["id"]?.jsonPrimitive?.contentOrNull == id
        } ?: return false
        cfg.save(mapOf(
            "model" to JsonPrimitive(a["model"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "provider" to JsonPrimitive(a["provider"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "base_url" to JsonPrimitive(a["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "api_key" to JsonPrimitive(a["api_key"]?.jsonPrimitive?.contentOrNull.orEmpty()),
            "active_account_id" to JsonPrimitive(id),
        ))
        return true
    }

    fun remove(cfg: Config, id: String): Boolean {
        val wasActive = cfg.root["active_account_id"]?.jsonPrimitive?.contentOrNull == id
        val arr = read(cfg).mapNotNull { it as? JsonObject }.filterNot {
            it["id"]?.jsonPrimitive?.contentOrNull == id
        }
        write(cfg, JsonArray(arr))
        if (wasActive) {
            val next = arr.firstOrNull()?.get("id")?.jsonPrimitive?.contentOrNull
            if (next != null) activate(cfg, next)
            else cfg.save(mapOf("active_account_id" to JsonPrimitive("")))
        }
        return true
    }
}
