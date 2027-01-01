package aaim

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.toByteArray
import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

/**
 * 正在跑的回合，按「窗口会话 id」分开存。
 *
 * 以前是一个全局 activeTurn + Agent 上的一个全局 stopped：多窗口时互相踩——
 * 窗口 A 一轮结束或关页面就会把 Agent 的 stopped 置 true（还顺手杀掉正在跑的 shell），
 * 于是窗口 B 的对话在下一轮循环直接「（已停止）」退出。
 */
private val turnsBySid = java.util.concurrent.ConcurrentHashMap<String, Agent.Turn>()
private val jobsBySid = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()
/** 页面关闭时由 sendBeacon 写入；宽限 2.5s 后还没 hello 就退出进程。 */
private val uiByeAt = java.util.concurrent.atomic.AtomicLong(0L)
private val uiSession = java.util.concurrent.atomic.AtomicReference("")

/** 请求里携带的窗口会话 id；老前端不带就退回到单一默认值（行为与以前一致）。 */
private fun sidOf(raw: String?): String = raw?.trim()?.takeIf { it.isNotBlank() } ?: "default"

private fun stripThinkPlaceholders(s: String): String = s
    .replace("（历史思考已省略）", "")
    .replace("（历史消息未记录思考内容）", "")
    .replace(Regex("^\\s*\\n+"), "")
/** 界面预览里的 read/readFile 结果携带完整输出文件路径，回放给模型时按路径恢复全文（不截断）。 */
private fun restoreFullReadOutput(raw: String, toolName: String?): String? {
    if (toolName != "read" && toolName != "readFile") return null
    val m = Regex("完整\\s*\\d+\\s*字符：([^\\s）)\\n]+)").find(raw) ?: return null
    val f = runCatching { java.io.File(m.groupValues[1]).canonicalFile }.getOrNull() ?: return null
    val allowed = java.io.File(System.getProperty("user.home"), ".aaim/tool-output").canonicalFile
    if (!f.path.startsWith(allowed.path + java.io.File.separator) || !f.isFile) return null
    if (f.length() > 10L * 1024 * 1024) return null
    return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
}


fun Application.module(agent: Agent, store: Store) {
    install(ContentNegotiation) { json() }
    TaskbarIcon.syncFromConfig(agent.cfg)
    TaskbarIcon.startThemeWatcher(agent.cfg)
    routing {
        // ---- 首次运行标记（用文件，不占启动时间；前端空闲时再查） ----
        get("/api/onboarded") {
            val f = java.io.File(java.io.File(System.getProperty("user.home"), ".aaim"), "onboarded")
            call.respond(buildJsonObject { put("onboarded", f.isFile) })
        }
        post("/api/onboarded") {
            val dir = java.io.File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
            runCatching { java.io.File(dir, "onboarded").writeText("1") }
            call.respond(buildJsonObject { put("ok", true) })
        }


        // ---- 新版本检查（后台异步访问 aaim-up 仓库；这里只返回缓存） ----
        get("/api/update") {
            call.respond(UpdateChecker.status())
        }
        post("/api/open-url") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val url = o["url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val ok = UpdateChecker.openExternal(url)
            call.respond(buildJsonObject {
                put("ok", ok)
                if (!ok) put("error", "下载链接无效或无法打开")
            })
        }

        // ---- 任务栏图标两版切换 + 深浅主题自动适配 ----
        get("/api/icon") {
            val setting = agent.cfg.taskbarIcon
            val dark = TaskbarIcon.isDark()
            val applied = TaskbarIcon.applyConfigured(agent.cfg)
            call.respond(buildJsonObject {
                put("version", applied)
                put("setting", setting)
                put("design", applied.substringBefore('-'))
                put("theme", if (dark) "dark" else "light")
                put("dark", dark)
                put("variants", buildJsonArray {
                    listOf("v1-dark", "v1-light", "v2-dark", "v2-light").forEach { add(it) }
                })
                put("versions", buildJsonArray {
                    add(buildJsonObject { put("id", TaskbarIcon.AUTO); put("label", "自动（跟随深浅色）") })
                    add(buildJsonObject { put("id", TaskbarIcon.V1); put("label", "蓝色渐变（深/浅双配色）") })
                    add(buildJsonObject { put("id", TaskbarIcon.V2); put("label", "线稿 A（深/浅双配色）") })
                })
            })
        }
        get("/api/icon/png") {
            val key = TaskbarIcon.resolveKey(call.request.queryParameters["v"], agent.cfg)
            call.response.header("Cache-Control", "no-store")
            call.respondBytes(TaskbarIcon.png(key), ContentType.Image.PNG)
        }
        post("/api/icon") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val raw = o["version"]?.jsonPrimitive?.contentOrNull
                ?: o["v"]?.jsonPrimitive?.contentOrNull
                ?: TaskbarIcon.AUTO
            val setting = TaskbarIcon.normalizeSetting(raw)
            agent.cfg.save(mapOf("taskbar_icon" to JsonPrimitive(setting)))
            val applied = TaskbarIcon.applyConfigured(agent.cfg)
            call.respond(buildJsonObject {
                put("ok", true); put("setting", setting); put("version", applied)
                put("dark", TaskbarIcon.isDark())
            })
        }
        post("/api/icon/theme") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            o["dark"]?.jsonPrimitive?.booleanOrNull?.let { TaskbarIcon.setUiDark(it) }
            val applied = TaskbarIcon.applyConfigured(agent.cfg)
            call.respond(buildJsonObject {
                put("ok", true); put("version", applied); put("dark", TaskbarIcon.isDark())
            })
        }

        // ---- 最小兼容层：让复用过来的 GUI 能启动 ----
        get("/api/config") {
            call.respond(buildJsonObject {
                put("enabled_models", agent.cfg.root["enabled_models"] as? JsonArray ?: JsonArray(emptyList()))
                put("aim_model", agent.cfg.model)
                put("model", agent.cfg.model)
                put("provider", agent.cfg.provider)
                put("provider_effective", Providers.resolve(
                    agent.cfg.baseUrl, agent.cfg.model, agent.cfg.provider
                )?.id ?: "")
                put("base_url", agent.cfg.baseUrl)
                put("apikey_set", agent.cfg.apiKey.isNotBlank())
                put("configured", agent.cfg.problem() == null)
                put("config_problem", agent.cfg.problem() ?: "")
                put("backend", "aaim")
                put("deep_think", agent.cfg.thinkLevel != "off")
                put("think_level", agent.cfg.thinkLevel)
                put("max_tokens", agent.cfg.maxTokens)
                put("balance_stop", agent.cfg.balanceStop)
                put("stream", agent.cfg.stream)
                put("better_chat_enabled", agent.cfg.betterChatEnabled)
                put("chat_mode", agent.cfg.root["chat_mode"]?.jsonPrimitive?.booleanOrNull ?: false)
                put("tts_engine", agent.cfg.root["tts_engine"]?.jsonPrimitive?.contentOrNull ?: "system")
                put("linux_virtual_desktop", agent.cfg.root["linux_virtual_desktop"]?.jsonPrimitive?.booleanOrNull ?: true)
                put("ctx_compress", agent.cfg.root["ctx_compress"]?.jsonPrimitive?.booleanOrNull ?: true)
                put("costlab_enabled", agent.cfg.root["costlab_enabled"]?.jsonPrimitive?.booleanOrNull ?: false)
                put("costlab_cache", agent.cfg.root["costlab_cache"]?.jsonPrimitive?.booleanOrNull ?: false)
                put("costlab_prune", agent.cfg.root["costlab_prune"]?.jsonPrimitive?.booleanOrNull ?: false)
                put("costlab_reconstruct", agent.cfg.root["costlab_reconstruct"]?.jsonPrimitive?.booleanOrNull ?: false)
                put("costlab_budget", agent.cfg.root["costlab_budget"]?.jsonPrimitive?.intOrNull ?: 0)
                put("costlab_idle", agent.cfg.root["costlab_idle"]?.jsonPrimitive?.intOrNull ?: 30)
                put("costlab_sub_budget", agent.cfg.root["costlab_sub_budget"]?.jsonPrimitive?.intOrNull ?: 2_400_000)
                put("price_decimals", agent.cfg.priceDecimals)
                put("cost_currency", agent.cfg.costCurrency)
                put("usd_cny_rate", agent.cfg.usdCnyRate)
                put("ui_lang", agent.cfg.uiLang)
                put("taskbar_icon", agent.cfg.taskbarIcon)
                put("relay_thinking_supported", !Providers.is4sApi(agent.cfg.baseUrl))
                put("unlimited_mode", agent.cfg.unlimitedMode)
                put("unlimited_consent_at", agent.cfg.unlimitedConsentAt)
                put("feature_models", JsonObject(agent.cfg.featureModels.mapValues { JsonPrimitive(it.value) }))
                put("ui_tool_preview_chars", agent.cfg.uiToolPreviewChars)
                put("compact_old_reads", agent.cfg.compactOldReads)
                put("compact_old_reads_chars", agent.cfg.compactOldReadsChars)
                put("thin_old_tools", agent.cfg.thinOldTools)
                put("thin_full_turns", agent.cfg.thinFullTurns)
                put("thin_compact_turns", agent.cfg.thinCompactTurns)
                put("costlab_compress_ratio", agent.cfg.root["costlab_compress_ratio"]?.jsonPrimitive?.intOrNull ?: 65)
                put("costlab_compress_target", agent.cfg.root["costlab_compress_target"]?.jsonPrimitive?.intOrNull ?: 45)
                // 摘要先压（45K → 28K），账本更晚（120K）；账本阈值必须高于摘要触发线。
                put("costlab_compress_tokens", agent.cfg.root["costlab_compress_tokens"]?.jsonPrimitive?.intOrNull ?: 4_500_000)
                put("costlab_compress_target_tokens", agent.cfg.root["costlab_compress_target_tokens"]?.jsonPrimitive?.intOrNull ?: 28_000)
                put("costlab_reconstruct_tokens", agent.cfg.root["costlab_reconstruct_tokens"]?.jsonPrimitive?.intOrNull ?: 6_000_000)
                // 最大上下文：用户填了就用它，没填显示自动判断出来的值。
                // 两个都给出去，界面才能显示"自动：131072"并允许用户改。
                put("context_window", agent.cfg.contextWindow)
                put("context_window_effective",
                    agent.cfg.contextWindow.takeIf { it > 0 }
                        ?: Providers.contextWindow(agent.cfg.model, agent.cfg.provider))
                put("voice_realtime", false)
                put("expand_steps", false)   // 思考过程默认收起
                put("expand_tools", false)   // 工具调用默认收起（执行中也遵循）
                put("fold_every", 0)
                put("auto_collapse", true)
                put("pinned_apps", agent.cfg.root["pinned_apps"] ?: buildJsonArray { add("aaim") })
                put("sidebar_open", true)
                put("ai_apps_collapsed", false)
                put("bg_style", agent.cfg.root["bg_style"] ?: JsonPrimitive("color"))
                put("web_mode", agent.cfg.webMode)
                put("web_api_style", agent.cfg.webApiStyle)
                put("web_api_base", agent.cfg.webApiBase)
                put("web_api_key_set", agent.cfg.webApiKey.isNotBlank())
                put("image_gen_base", agent.cfg.imageGenBase)
                put("image_gen_key_set", agent.cfg.imageGenKey.isNotBlank())
                put("image_gen_model", agent.cfg.imageGenModel)
                put("image_gen_size", agent.cfg.imageGenSize)
                listOf(
                    "expand_steps", "expand_tools", "fold_every", "auto_collapse", "ctx_minutes", "ctx_share",
                    "memory_interval", "sidebar_open", "web_mode", "enabled_models",
                    "stream", "voice_realtime", "web_api_style", "web_api_base", "web_api_key",
                    "think_level",
                ).forEach { k -> agent.cfg.root[k]?.let { put(k, it) } }
            })
        }
        get("/api/resources") {
            call.respond(buildJsonObject {
                put("skills", Resources.skills())
                put("mcp", Resources.mcp())
            })
        }
        post("/api/skill/install") {
            val path = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["path"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            val r = Resources.installSkill(path)
            call.respond(buildJsonObject {
                put("ok", !r.startsWith("ERROR")); put("message", r); put("skills", Resources.skills())
            })
        }
        post("/api/skill/delete") {
            val name = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["name"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            val r = Resources.removeSkill(name)
            call.respond(buildJsonObject {
                put("ok", !r.startsWith("ERROR")); put("message", r); put("skills", Resources.skills())
            })
        }
        post("/api/mcp") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val r = Resources.addMcp(
                o["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                o["command"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                o["args"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
            if (!r.startsWith("ERROR")) Mcp.invalidate()
            call.respond(buildJsonObject {
                put("ok", !r.startsWith("ERROR")); put("message", r); put("mcp", Resources.mcp())
            })
        }
        post("/api/mcp/delete") {
            val name = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["name"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            val r = Resources.removeMcp(name)
            if (!r.startsWith("ERROR")) Mcp.invalidate()
            call.respond(buildJsonObject {
                put("ok", !r.startsWith("ERROR")); put("message", r); put("mcp", Resources.mcp())
            })
        }
        get("/api/mcp/status") { call.respond(Mcp.status()) }
        post("/api/mcp/reload") {
            Mcp.invalidate()
            val msg = Mcp.reload()
            call.respond(buildJsonObject {
                put("ok", true); put("message", msg); put("status", Mcp.status())
            })
        }
        get("/api/providers") {
            call.respond(buildJsonObject {
                put("providers", Json.encodeToJsonElement(Providers.all))
            })
        }
        get("/api/models") {
            call.respond(buildJsonObject {
                put("models", buildJsonArray { Accounts.models(agent.cfg).forEach { add(it) } })
            })
        }
        // 列表只回摘要（id/标题/时间/条数），不带正文。
        // 原来这里返回整包 8 MB 的 messages+segs，而前端每说完一轮都要刷新一次列表，
        // 每次都是 8 MB 的序列化 + 传输 + 解析 —— 这是内存吃满的主因之一。
        // 要看某个会话的完整内容，走下面的 /api/history/{id}。
        get("/api/history") {
            val q = call.request.queryParameters["q"].orEmpty()
            call.respond(store.historySummary(q))
        }
        // 全库搜正文：只回命中片段，前端不再需要把整包历史握在手里
        // 崩溃/强制退出恢复后的待续跑会话。前端启动时取一次，发完「继续」后清掉。
        get("/api/resume") {
            call.respond(buildJsonObject {
                put("ids", buildJsonArray { store.pendingResume().forEach { add(it) } })
            })
        }
        post("/api/resume/done") {
            val id = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["id"]?.jsonPrimitive?.longOrNull
            }.getOrNull()
            if (id != null) store.clearResume(id)
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/history/search") {
            val q = call.request.queryParameters["q"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 120
            call.respond(buildJsonObject {
                put("ok", true)
                put("hits", store.searchMessages(q, limit.coerceIn(1, 500)))
            })
        }
        get("/api/history/archived") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 100
            call.respond(buildJsonObject { put("items", store.archived(limit)) })
        }
        get("/api/history/{id}") {
            val id = call.parameters["id"]?.toLongOrNull()
            val rec = if (id == null) null else store.conversation(id)
            if (rec == null) call.respond(buildJsonObject { put("ok", false); put("error", "找不到该会话") })
            else call.respond(buildJsonObject { put("ok", true); put("record", rec) })
        }
        post("/api/history/clear") {
            // 走 Store：绕过它直接写文件的话，Store 的解析缓存不会失效，
            // 界面会显示"清空了但列表还在"。
            runCatching { store.clearHistory(); store.clearDrafts() }
                .onFailure { call.respond(buildJsonObject { put("ok", false); put("error", it.message ?: "清空失败") }); return@post }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/history/delete") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val ids = LinkedHashSet<Long>()
            o["id"]?.jsonPrimitive?.longOrNull?.let { ids.add(it) }
            (o["ids"] as? JsonArray)?.forEach { el ->
                el.jsonPrimitive.longOrNull?.let { ids.add(it) }
                    ?: el.jsonPrimitive.contentOrNull?.trim()?.toLongOrNull()?.let { ids.add(it) }
            }
            // 兼容旧的单 id 参数（query/路径）。
            call.request.queryParameters["id"]?.toLongOrNull()?.let { ids.add(it) }
            if (ids.isNotEmpty()) {
                store.deleteConversations(ids)
                ids.forEach { store.deleteDraft(it) }
            }
            call.respond(buildJsonObject { put("ok", true); put("deleted", ids.size) })
        }
        post("/api/history/add") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val msgs = o["messages"] ?: JsonArray(emptyList())
            if (msgs is JsonArray && msgs.isEmpty()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "空对话") })
                return@post
            }
            val id = o["id"]?.jsonPrimitive?.longOrNull
            val title = o["title"]?.jsonPrimitive?.contentOrNull ?: "对话"
            val baseRev = o["rev"]?.jsonPrimitive?.longOrNull
            val deleted = (o["deleted_mids"] as? JsonArray)?.mapNotNull {
                it.jsonPrimitive.contentOrNull?.trim()?.takeIf { x -> x.isNotEmpty() }
            }?.toSet() ?: emptySet()
            val out = store.saveConversationDetailed(id, title, msgs, baseRev, deleted)
            call.respond(buildJsonObject {
                put("ok", true)
                put("id", out.id)
                put("rev", out.rev)
                put("created", out.created)
                put("changed", out.changed)
            })
        }
        // 前端流式过程中定期保存带 segs/usage 的富草稿。
        // 只存当前这一轮，不复制整份历史；崩溃恢复时能还原工具卡片和思考块。
        post("/api/history/draft") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.longOrNull
            val assistant = o["assistant"] as? JsonObject
            if (id != null && assistant != null) {
                val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val user = o["user"]?.jsonPrimitive?.contentOrNull.orEmpty()
                runCatching { store.saveDraftMessage(id, title, user, assistant) }
            }
            call.respond(buildJsonObject { put("ok", true) })
        }

        // 前端/CLI 已经成功把完整历史写入后，通知服务端删掉这一轮的崩溃草稿。
        post("/api/history/draft/delete") {
            val id = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["id"]?.jsonPrimitive?.longOrNull
            }.getOrNull()
            if (id != null) store.deleteDraft(id)
            call.respond(buildJsonObject { put("ok", true) })
        }
        delete("/api/history/{id}") {
            call.parameters["id"]?.toLongOrNull()?.let { store.deleteConversation(it); store.deleteDraft(it) }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/history/{id}/rename") {
            val id = call.parameters["id"]?.toLongOrNull()
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val ok = id != null && title.isNotBlank() && store.renameConversation(id, title)
            call.respond(buildJsonObject { put("ok", ok) })
        }
        post("/api/history/{id}/pin") {
            val id = call.parameters["id"]?.toLongOrNull()
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val pinned = o["pinned"]?.jsonPrimitive?.booleanOrNull ?: false
            val ok = id != null && store.setPinned(id, pinned)
            call.respond(buildJsonObject { put("ok", ok) })
        }
        // ---- 会话列表 / 切换（GUI 的会话管理面板） ----
        get("/api/conversations") {
            // 只读索引摘要，不把所有会话正文装进内存。
            val summaries = store.historySummary()
            call.respond(buildJsonObject {
                put("items", summaries)
                // 兼容 app.js 的旧字段：conversations[].num 即历史记录 id
                put("conversations", buildJsonArray {
                    summaries.forEach { el ->
                        val o = el.jsonObject
                        val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@forEach
                        add(buildJsonObject {
                            put("num", id)
                            put("id", id)
                            put("time", o["time"] ?: JsonPrimitive(""))
                            put("engine", "aaim")
                            put("mode", "")
                            put("prompt", o["title"] ?: JsonPrimitive(""))
                        })
                    }
                })
            })
        }
        post("/api/conversation/switch") {
            agent.resetPlan()
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o.idFrom("id", "num", "session")
            val rec = id?.let { store.conversation(it) }
            if (rec == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "找不到该会话") })
            } else {
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("id", id)
                    put("rev", rec["rev"] ?: JsonPrimitive(0L))
                    put("messages", rec["messages"] ?: JsonArray(emptyList()))
                })
            }
        }
        post("/api/conversation/switch-session") {
            agent.resetPlan()
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o.idFrom("session", "id", "num")
            val rec = id?.let { store.conversation(it) }
            if (rec == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "找不到该会话") })
            } else {
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("id", id)
                    put("rev", rec["rev"] ?: JsonPrimitive(0L))
                    put("messages", rec["messages"] ?: JsonArray(emptyList()))
                })
            }
        }
        post("/api/reset") {
            agent.resetPlan()
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/favorites") { call.respond(store.favorites()) }
        post("/api/favorites") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            store.addFavorite(o)
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/favorites/delete") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val ids = o["ids"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }?.toSet().orEmpty()
            store.deleteFavorites(ids)
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/turn/state") { call.respond(agent.state()) }
        // 实时执行计划：工具线程只改内存里的步骤，前端每秒拉一次。
        // 执行计划按窗口隔离：每个窗口只拉自己那份，不传 sid 就是 default
        get("/api/plan") {
            val q = call.request.queryParameters["sid"]
            call.respond(agent.planState(q.orEmpty()))
        }
        get("/api/live/transcript") {
            call.respond(buildJsonObject { put("entries", JsonArray(emptyList())); put("last", 0) })
        }
        get("/api/inject/status") { call.respond(Inject.status()) }
        post("/api/inject") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            if ((o["prompt"]?.jsonPrimitive?.contentOrNull ?: "").isBlank() &&
                (o["files"] as? JsonArray)?.isEmpty() != false
            ) {
                call.respond(buildJsonObject { put("ok", false); put("error", "注入内容为空") })
                return@post
            }
            Inject.set(o)
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/ctx-tine") {
            val text = runCatching { agent.platform.readScreenText() }.getOrDefault("")
            val ok = text.isNotBlank() && !text.startsWith("ERROR")
            call.respond(buildJsonObject {
                put("ok", ok)
                put("preview", text.take(1500))
                put("len", text.length)
                if (!ok) put("error", text.take(300))
            })
        }
        get("/api/ctx-tine") {
            val text = runCatching { agent.platform.readScreenText() }.getOrDefault("")
            val ok = text.isNotBlank() && !text.startsWith("ERROR")
            call.respond(buildJsonObject {
                put("ok", ok); put("preview", text.take(1500)); put("len", text.length)
            })
        }
        post("/api/ctx-tine/peek") { call.respond(buildJsonObject { put("ok", false) }) }
        get("/api/ctx-tine/peek") { call.respond(buildJsonObject { put("ok", false) }) }
        post("/api/ctx_share") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val on = o["on"]?.jsonPrimitive?.booleanOrNull
                ?: o["ctx_share"]?.jsonPrimitive?.booleanOrNull
                ?: o["enabled"]?.jsonPrimitive?.booleanOrNull
            if (on != null) {
                agent.cfg.save(mapOf("ctx_share" to JsonPrimitive(on)))
                agent.reload()
            }
            call.respond(buildJsonObject { put("ok", true); put("ctx_share", on ?: false) })
        }
        get("/api/ctx_share") {
            call.respond(buildJsonObject {
                put("ctx_share", agent.cfg.root["ctx_share"]?.jsonPrimitive?.booleanOrNull ?: false)
            })
        }
        post("/api/inject/clear") {
            Inject.clear()
            call.respond(buildJsonObject { put("ok", true) })
        }
        // 开机自启：AI 的自动触发（开机/等进程/检测脚本）要求 Aaim 一直在跑，
        // 否则关掉窗口就等于关掉了整套唤醒。
        get("/api/autostart") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("enabled", Autostart.enabled())
                put("open_window", agent.cfg.root["autostart_open_window"]?.jsonPrimitive?.booleanOrNull ?: false)
            })
        }
        post("/api/autostart") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val on = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: Autostart.enabled()
            val openWindow = o["open_window"]?.jsonPrimitive?.booleanOrNull
                ?: (agent.cfg.root["autostart_open_window"]?.jsonPrimitive?.booleanOrNull ?: false)
            val msg = Autostart.set(on, openWindow)
            val ok = !msg.startsWith("ERROR")
            if (ok) {
                agent.cfg.save(JsonObject(mapOf("autostart_open_window" to JsonPrimitive(openWindow))))
                AimLog.info("autostart.set", "enabled" to on, "open_window" to openWindow)
            }
            call.respond(buildJsonObject {
                put("ok", ok)
                put("enabled", Autostart.enabled())
                put("open_window", openWindow)
                if (ok) put("message", msg) else put("error", msg.removePrefix("ERROR: "))
            })
        }
        post("/api/launch") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val cmdElem = o["cmd"]
            val cmd = when (cmdElem) {
                is JsonArray -> cmdElem.mapNotNull { it.jsonPrimitive.contentOrNull }.joinToString(" ")
                is JsonPrimitive -> cmdElem.contentOrNull.orEmpty()
                else -> o["app"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }.trim()
            if (cmd.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺少 app 或 cmd") })
            } else {
                agent.platform.launch(cmd)
                call.respond(buildJsonObject { put("ok", true) })
            }
        }
        post("/api/upload") {
            val maxBytes = 50L * 1024 * 1024
            val dir = java.io.File(System.getProperty("user.home"), ".aaim/uploads").apply { mkdirs() }
            val saved = mutableListOf<JsonObject>()
            var error: String? = null
            try {
                // Ktor 默认的 multipart 扫描上限是 50MB，和业务上限一样；
                // 这里略放宽一点，让 50MB 出头的文件能走到下面的检查并返回友好错误。
                call.receiveMultipart(formFieldLimit = 64L * 1024 * 1024).forEachPart { part ->
                    try {
                        if (part is PartData.FileItem) {
                            val field = part.name
                            if (field == null || field == "file" || field == "files") {
                                val original = part.originalFileName ?: "file"
                                val name = sanitizeFileName(original)
                                val bytes = part.provider().toByteArray()
                                if (bytes.size > maxBytes) {
                                    error = "文件超过 50MB 限制"
                                } else {
                                    val stamp = System.currentTimeMillis()
                                    var f = java.io.File(dir, "$stamp-$name")
                                    var n = 1
                                    while (f.exists()) { f = java.io.File(dir, "$stamp-${n++}-$name") }
                                    f.writeBytes(bytes)
                                    saved += buildJsonObject {
                                        put("name", name)
                                        put("path", f.absolutePath)
                                    }
                                }
                            }
                        }
                    } catch (e: Exception) {
                        error = e.message ?: "上传失败"
                    } finally {
                        part.release()
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "上传失败"
            }
            if (saved.isEmpty()) {
                call.respond(buildJsonObject { put("ok", false); put("error", error ?: "没有收到文件") })
            } else {
                val first = saved.first()
                call.respond(buildJsonObject {
                    put("ok", true)
                    put("path", first["path"] ?: JsonPrimitive(""))
                    put("name", first["name"] ?: JsonPrimitive(""))
                    put("files", JsonArray(saved))
                })
            }
        }
        post("/api/paste-image") {
            val bytes = agent.platform.clipboardImage()
            if (bytes == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "剪贴板里没有图片") })
                return@post
            }
            val dir = java.io.File(System.getProperty("user.home"), ".aaim/uploads").apply { mkdirs() }
            val f = java.io.File(dir, "paste-" + System.currentTimeMillis() + ".png")
            f.writeBytes(bytes)
            call.respond(buildJsonObject {
                put("ok", true); put("path", f.absolutePath); put("name", f.name)
            })
        }
        post("/api/embed") {
            call.respond(buildJsonObject { put("ok", false); put("error", "桌面版不支持") })
        }
        post("/api/launch-sys") { call.respond(buildJsonObject { put("ok", false); put("error", "桌面版不支持") }) }
        get("/api/title") { call.respond(buildJsonObject { put("title", "") }) }
        post("/api/title") {
            // 用模型给对话起一个短标题；失败就返回空，前端继续用首条消息兜底。
            val body = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull()
            val text = body?.get("text")?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(800)
            if (text.isBlank()) {
                call.respond(buildJsonObject { put("title", "") })
                return@post
            }
            val title = try {
                agent.complete(
                    "你负责给对话起标题。只输出一个 4-12 个字的简短中文标题；" +
                        "不要引号、标点、解释或前缀。",
                    "给下面这段用户消息起标题：\n\n$text",
                    "title",
                ).lineSequence().firstOrNull().orEmpty()
                    .trim()
                    .trim('"', '“', '”', '\'', '‘', '’', '`')
                    .trimEnd('。', '.', '！', '!', '？', '?', '：', ':')
                    .take(24)
            } catch (e: Exception) {
                AimLog.error("title.error", "msg" to (e.message ?: ""))
                ""
            }
            call.respond(buildJsonObject { put("title", title) })
        }
        get("/api/suggestions") {
            // 首页推荐问题：AI 每 6 小时生成一批，缓存到 ~/.aaim/suggestions.json。
            // 模型不可用 / 未配置时退回上一次缓存，前端再退回静态推荐。
            val cache = File(System.getProperty("user.home"), ".aaim/suggestions.json")
            val force = call.request.queryParameters["refresh"] == "1"
            val cached = runCatching {
                Json.parseToJsonElement(cache.readText()) as JsonObject
            }.getOrNull()
            val ts = cached?.get("ts")?.jsonPrimitive?.longOrNull ?: 0L
            if (!force && cached != null && System.currentTimeMillis() - ts < 6 * 3600_000L) {
                call.respond(cached)
                return@get
            }
            val recent = runCatching {
                store.historySummary().take(6).mapNotNull {
                    it.jsonObject["title"]?.jsonPrimitive?.contentOrNull
                }
            }.getOrDefault(emptyList())
            val raw = try {
                agent.complete(
                    "你是 Aaim 的首页推荐生成器。Aaim 是能读写文件、操作浏览器和桌面的本地 AI agent。" +
                        "生成 4 条用户可能会点的任务，每条 6-16 个中文字符，口语化、具体可执行；" +
                        "覆盖文件/文档、编码/调试、搜索/资料、可视化/图表/成绩分析等不同能力；" +
                        "不要编号、引号、解释，每行一条。",
                    if (recent.isEmpty()) "生成 4 条推荐任务。"
                    else "用户最近聊过：" + recent.joinToString("、") +
                        "\n据此生成 4 条新的推荐任务，不要重复这些标题。",
                    "suggestions",
                )
            } catch (e: Exception) {
                AimLog.error("suggestions.error", "msg" to (e.message ?: ""))
                ""
            }
            val items = raw.lineSequence()
                .map {
                    it.trim()
                        .replace(Regex("^[-*•]\\s*"), "")
                        .replace(Regex("^\\d+[.、)]\\s*"), "")
                        .trim().trim('"', '“', '”')
                }
                .filter { it.length in 4..30 }
                .distinct().take(4).toList()
            if (items.isEmpty()) {
                if (cached != null) call.respond(cached)
                else call.respond(buildJsonObject {
                    put("ok", false)
                    put("items", JsonArray(emptyList()))
                })
                return@get
            }
            val obj = buildJsonObject {
                put("ok", true)
                put("ts", System.currentTimeMillis())
                put("items", JsonArray(items.map { JsonPrimitive(it) }))
            }
            runCatching {
                cache.parentFile?.mkdirs()
                cache.writeText(obj.toString())
            }
            call.respond(obj)
        }
        get("/api/costlab") {
            val sid = call.request.queryParameters["sid"]
            call.respond(CostLab.summary(sid, agent.cfg.model, agent.cfg.usdCnyRate))
        }
        post("/api/costlab/reset") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val sid = o["sid"]?.jsonPrimitive?.contentOrNull
            CostLab.reset(sid)
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/quota") {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                Quota.fetch(agent.cfg)
            }
            call.respond(buildJsonObject {
                put("ok", r.ok)
                put("provider", r.provider)
                put("message", r.message)
                put("items", buildJsonArray {
                    r.items.forEach { item ->
                        add(buildJsonObject {
                            put("label", item.label)
                            put("value", item.value)
                        })
                    }
                })
                if (r.raw.isNotBlank()) put("raw", r.raw)
            })
        }
        // ---- 本地插件 ----
        get("/api/plugins") { call.respond(pluginJson()) }
        post("/api/plugins/reload") {
            Plugins.reload()
            call.respond(pluginJson())
        }
        post("/api/plugins/toggle") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val enabled = o["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val ok = Plugins.setEnabled(id, enabled)
            Plugins.reload()
            call.respond(buildJsonObject { put("ok", ok); put("plugins", pluginJson()["plugins"]!!) })
        }
        post("/api/plugins/delete") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ok = Plugins.delete(id)
            Plugins.reload()
            call.respond(buildJsonObject { put("ok", ok); put("plugins", pluginJson()["plugins"]!!) })
        }
        post("/api/plugins/example") {
            val msg = Plugins.installExample()
            Plugins.reload()
            call.respond(buildJsonObject {
                put("ok", true)
                put("message", msg)
                put("plugins", pluginJson()["plugins"]!!)
            })
        }
        post("/api/plugins/install") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val raw = o["path"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val path = if (raw.startsWith("~/")) {
                File(System.getProperty("user.home"), raw.removePrefix("~/")).absolutePath
            } else raw
            val msg = if (path.isBlank()) "请填写插件文件夹路径" else Plugins.install(File(path))
            Plugins.reload()
            call.respond(buildJsonObject {
                put("ok", msg.startsWith("已安装"))
                put("message", msg)
                put("plugins", pluginJson()["plugins"]!!)
            })
        }
        post("/api/plugins/open-dir") {
            call.respond(buildJsonObject { put("ok", true); put("message", Plugins.openDir()) })
        }
        get("/api/plugins/ui") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("plugins", Plugins.uiJson(""))
            })
        }
        get("/api/plugins/asset") {
            val id = call.request.queryParameters["id"].orEmpty()
            val file = call.request.queryParameters["file"].orEmpty()
            val a = Plugins.asset(id, file)
            if (a == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.response.header("Cache-Control", "no-store")
            call.respondBytes(a.bytes, ContentType.parse(a.type))
        }
        post("/api/pick-files") {
            // 浏览器拿不到 <input type=file> 的原路径，所以走系统文件选择器：
            // 选中的文件只返回原路径，不复制、不上传（粘贴图片仍走 /api/paste-image）。
            val os = System.getProperty("os.name").lowercase()
            val paths = mutableListOf<String>()
            try {
                if (os.contains("linux")) {
                    val p = ProcessBuilder(
                        "zenity", "--file-selection", "--multiple", "--separator=\n",
                        "--title=选择要发送给 Aaim 的文件"
                    ).redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText()
                    val code = p.waitFor()
                    if (code != 0) {
                        call.respond(buildJsonObject { put("ok", true); put("canceled", true) })
                        return@post
                    }
                    paths += out.split("\n").map { it.trim() }.filter { it.isNotBlank() }
                }
            } catch (e: Exception) {
                AimLog.error("pick-files.error", "msg" to (e.message ?: ""))
            }
            if (paths.isEmpty()) {
                call.respond(buildJsonObject {
                    put("ok", false)
                    put("error", "系统文件选择器不可用")
                })
                return@post
            }
            val arr = JsonArray(paths.map { path ->
                buildJsonObject {
                    put("name", File(path).name)
                    put("path", path)
                }
            })
            call.respond(buildJsonObject { put("ok", true); put("files", arr) })
        }
        get("/api/turns") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("active", turnsBySid.size)
                put("sids", JsonArray(turnsBySid.keys.map { JsonPrimitive(it) }))
            })
        }
        post("/api/stop") {
            // 只停调用方自己那个窗口的回合；body 里带 sid（sendBeacon 用 Blob 发 JSON）。
            val body = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull()
            val sid = body?.get("sid")?.jsonPrimitive?.contentOrNull
                ?: call.request.queryParameters["sid"]
            if (sid != null) {
                val key = sidOf(sid)
                turnsBySid.remove(key)?.let { agent.stop(it) }
                jobsBySid.remove(key)?.cancel()
            } else {
                // 老前端不带 sid：退回到「停掉所有在跑的回合」，
                // 但**不能**再无条件清 Agent 的全局状态（那正是多窗口互相停的根源）。
                turnsBySid.values.toList().forEach { agent.stop(it) }
                turnsBySid.clear()
                jobsBySid.values.toList().forEach { it.cancel() }
                jobsBySid.clear()
            }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/ui/hello") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val s = o["session"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (s.isNotBlank()) uiSession.set(s)
            uiByeAt.set(0L)
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/ui/bye") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            TaskbarIcon.setUiDark(null)
            val s = o["session"]?.jsonPrimitive?.contentOrNull.orEmpty()
            // 只接受当前页面的 bye；旧页面重启时的残留 beacon 不能杀死新进程
            if (s.isNotBlank() && s == uiSession.get()) {
                uiByeAt.set(System.currentTimeMillis())
            }
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/shutdown") {
            call.respond(buildJsonObject { put("ok", true) })
            Thread {
                runCatching { Thread.sleep(150) }
                runCatching { WinHelper.stop() }
                runCatching { Browser.stop() }
                runCatching { HiddenDesktop.shutdown() }
                Runtime.getRuntime().halt(0)
            }.apply { isDaemon = true }.start()
        }

        // UAC 提权（/api/restart-admin）已移除：Linux 没有这个概念，也不需要

        // ---- 配置（GUI 的设置面板要能写） ----
        post("/api/config") {
            var o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val allowed = setOf(
                "base_url", "apikey", "api_key", "model", "aim_model", "max_tokens", "deep_think",
                "provider", "context_window", "balance_stop",
                "expand_steps", "expand_tools", "fold_every", "auto_collapse", "ctx_minutes", "ctx_share",
                "memory_interval", "sidebar_open", "bg_style", "pinned_apps", "web_mode",
                "ctx_compress",
                "costlab_enabled", "costlab_cache", "costlab_prune", "costlab_reconstruct",
                "costlab_budget", "costlab_idle", "costlab_sub_budget",
                "costlab_compress_ratio", "costlab_compress_target", "costlab_reconstruct_tokens",
                "costlab_compress_tokens", "costlab_compress_target_tokens",
                "enabled_models", "stream", "voice_realtime", "linux_virtual_desktop", "web_api_style", "web_api_base",
                "web_api_key", "image_gen_base", "image_gen_key", "image_gen_model", "image_gen_size",
                "think_level", "better_chat_enabled", "chat_mode", "tts_engine",
                "req_log", "tool_out_chars", "strip_hist_thinking", "price_decimals",
                "cost_currency", "usd_cny_rate", "ui_lang", "taskbar_icon",
                "ui_tool_preview_chars",
                "unlimited_mode", "feature_models",
                "compact_old_reads", "compact_old_reads_chars",
                "thin_old_tools", "thin_full_turns", "thin_compact_turns",
            )
            val update = LinkedHashMap<String, JsonElement>()
            o["cost_currency"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase()?.takeIf { it in setOf("CNY", "USD") }
                ?.let { o = JsonObject(o.toMutableMap() + mapOf("cost_currency" to JsonPrimitive(it))) }
            o.forEach { (k, v) ->
                if (k !in allowed) return@forEach
                val key = when (k) {
                    "apikey", "api_key" -> "api_key"
                    "aim_model" -> "model"
                    else -> k
                }
                update[key] = v
            }
            // 各功能模型：只接受白名单 key，值去空白，空串表示跟随主模型。
            update["feature_models"]?.let { el ->
                val obj = el as? JsonObject
                if (obj == null) {
                    update.remove("feature_models")
                } else {
                    val clean = LinkedHashMap<String, JsonElement>()
                    obj.forEach { (k, v) ->
                        if (k in FEATURE_MODEL_KEYS) {
                            val m = v.jsonPrimitive.contentOrNull?.trim().orEmpty()
                            if (m.isNotBlank()) clean[k] = JsonPrimitive(m.take(120))
                        }
                    }
                    update["feature_models"] = JsonObject(clean)
                }
            }
            // 价格小数位数：规整到 0–8 的整数
            update["price_decimals"]?.let { el ->
                val v = el.jsonPrimitive.intOrNull ?: el.jsonPrimitive.contentOrNull?.trim()?.toIntOrNull()
                if (v != null) update["price_decimals"] = JsonPrimitive(v.coerceIn(0, 8))
                else update.remove("price_decimals")
            }
            // 旧客户端只发 deep_think 布尔值时，映射成 high/off。
            if (update["think_level"] == null) {
                update["deep_think"]?.jsonPrimitive?.booleanOrNull?.let { on ->
                    update["think_level"] = JsonPrimitive(if (on) "high" else "off")
                }
            }
            // 思考程度改了以后同步旧的布尔字段，旧客户端/旧配置也能读。
            update["think_level"]?.jsonPrimitive?.contentOrNull?.lowercase()?.let { lvl ->
                if (lvl in setOf("off", "low", "medium", "high")) {
                    update["think_level"] = JsonPrimitive(lvl)
                    update["deep_think"] = JsonPrimitive(lvl != "off")
                } else {
                    update.remove("think_level")
                }
            }
            // 无限模式：首次开启必须由用户点击责任声明（/api/unlimited/consent）；这里只允许关闭或有 consent 时保持开启。
            if (update["unlimited_mode"]?.jsonPrimitive?.booleanOrNull == true && agent.cfg.unlimitedConsentAt.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "请先点击同意责任声明") })
                return@post
            }
            if (update.isNotEmpty()) {
                agent.cfg.save(update)
                if (update.containsKey("taskbar_icon")) TaskbarIcon.applyConfigured(agent.cfg)
                agent.reload()
                if (agent.cfg.balanceStop > 0.0) Quota.refreshAsync(agent.cfg)
            }
            call.respond(buildJsonObject { put("ok", true) })
        }

        // ---- 生图 API（OpenAI 兼容 /images/generations） ----
        post("/api/image/generate") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val prompt = o["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val size = o["size"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val model = o["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                ImageGen.generate(agent.cfg, prompt, size, model)
            }
            call.respond(buildJsonObject {
                put("ok", r.ok)
                put("path", r.path)
                put("model", r.model)
                put("message", r.message)
                if (!r.ok) put("error", r.message)
            })
        }

        // ---- 无限模式（必须点击同意责任声明） ----
        get("/api/unlimited") {
            call.respond(buildJsonObject {
                put("ok", true)
                put("enabled", agent.cfg.unlimitedMode)
                put("consent_at", agent.cfg.unlimitedConsentAt)
                put("version", 1)
                put("disclaimer", UnlimitedMode.DISCLAIMER_ZH)
                put("disclaimer_en", UnlimitedMode.DISCLAIMER_EN)
            })
        }
        post("/api/unlimited/consent") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val agree = o["agree"]?.jsonPrimitive?.booleanOrNull == true
            if (agree) {
                val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
                agent.cfg.save(mapOf(
                    "unlimited_mode" to JsonPrimitive(true),
                    "unlimited_consent_at" to JsonPrimitive(ts),
                    "unlimited_consent_version" to JsonPrimitive(1),
                ))
                agent.reload()
                AimLog.info("unlimited.consent", "enabled" to true, "at" to ts)
                call.respond(buildJsonObject { put("ok", true); put("enabled", true); put("consent_at", ts) })
            } else {
                agent.cfg.save(mapOf("unlimited_mode" to JsonPrimitive(false)))
                agent.reload()
                AimLog.info("unlimited.consent", "enabled" to false)
                call.respond(buildJsonObject { put("ok", true); put("enabled", false); put("consent_at", agent.cfg.unlimitedConsentAt) })
            }
        }

        // ---- 模型 / API Key（GUI 的模型管理面板） ----
        get("/api/aim/models") {
            call.respond(buildJsonObject {
                put("models", buildJsonArray { Accounts.models(agent.cfg).forEach { add(it) } })
                put("current", agent.cfg.model)
                put("enabled", buildJsonArray { Accounts.models(agent.cfg).forEach { add(it) } })
                put("accounts", Accounts.masked(agent.cfg))
            })
        }
        get("/api/aim/accounts") {
            call.respond(buildJsonObject { put("accounts", Accounts.masked(agent.cfg)) })
        }
        post("/api/aim/account") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val model = o["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val key = o["api_key"]?.jsonPrimitive?.contentOrNull
                ?: o["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val id = Accounts.add(
                agent.cfg,
                label = o["label"]?.jsonPrimitive?.contentOrNull
                    ?: o["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                provider = o["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                baseUrl = o["base_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                model = model,
                apiKey = key,
                activate = o["activate"]?.jsonPrimitive?.booleanOrNull ?: true,
            )
            if (id.startsWith("ERROR:")) {
                call.respond(buildJsonObject { put("ok", false); put("error", id.removePrefix("ERROR: ")) })
                return@post
            }
            agent.reload()
            call.respond(buildJsonObject {
                put("ok", true); put("id", id); put("accounts", Accounts.masked(agent.cfg))
            })
        }
        delete("/api/aim/account/{id}") {
            val id = call.parameters["id"].orEmpty()
            if (id.isNotBlank()) {
                Accounts.remove(agent.cfg, id)
                agent.reload()
            }
            call.respond(buildJsonObject { put("ok", true); put("accounts", Accounts.masked(agent.cfg)) })
        }
        post("/api/aim/model/switch") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val m = o["model"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ok = if (id.isNotBlank()) Accounts.activate(agent.cfg, id)
            else {
                val account = Accounts.list(agent.cfg).firstOrNull {
                    it["model"]?.jsonPrimitive?.contentOrNull == m
                }
                if (account != null) Accounts.activate(agent.cfg, account["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
                else if (m.isNotBlank()) { agent.cfg.save(mapOf("model" to JsonPrimitive(m))); true } else false
            }
            if (ok) agent.reload()
            call.respond(buildJsonObject { put("ok", ok); if (!ok) put("error", "找不到该模型账户") })
        }
        get("/api/aim/models/enabled") {
            val arr = buildJsonArray { Accounts.models(agent.cfg).forEach { add(it) } }
            call.respond(buildJsonObject { put("models", arr); put("enabled_models", arr) })
        }
        post("/api/aim/models/enabled") {
            // 兼容旧接口；现在模型列表由账户自动维护。
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/aim/apikeys") {
            call.respond(buildJsonObject { put("keys", Accounts.masked(agent.cfg)) })
        }
        post("/api/aim/apikey") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val key = o["key"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val id = Accounts.add(
                agent.cfg,
                label = o["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                provider = o["provider"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                baseUrl = agent.cfg.baseUrl,
                model = agent.cfg.model,
                apiKey = key,
                activate = true,
            )
            if (id.startsWith("ERROR:")) {
                call.respond(buildJsonObject { put("ok", false); put("error", id.removePrefix("ERROR: ")) })
                return@post
            }
            agent.reload()
            call.respond(buildJsonObject { put("ok", true); put("keys", Accounts.masked(agent.cfg)) })
        }
        delete("/api/aim/apikey/{provider}") {
            val id = call.parameters["provider"].orEmpty()
            Accounts.remove(agent.cfg, id)
            agent.reload()
            call.respond(buildJsonObject { put("ok", true); put("keys", Accounts.masked(agent.cfg)) })
        }

        post("/api/window/minimize") {
            call.respond(buildJsonObject { put("ok", true); put("msg", agent.platform.minimizeUi()) })
        }
        post("/api/window/restore") {
            call.respond(buildJsonObject { put("ok", true); put("msg", agent.platform.restoreUi()) })
        }

        // ---- 局域网 ----
        post("/api/lan/password") {
            val pw = runCatching {
                (Json.parseToJsonElement(call.receiveText()) as JsonObject)["password"]?.jsonPrimitive?.contentOrNull
            }.getOrNull().orEmpty()
            agent.cfg.save(mapOf("lan_password" to JsonPrimitive(pw)))
            agent.reload()
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/lan/self") {
            call.respond(buildJsonObject {
                put("id", Lan.selfId()); put("name", Lan.selfName())
                put("password_set", (agent.cfg.root["lan_password"]?.jsonPrimitive?.contentOrNull ?: "").isNotBlank())
            })
        }
        post("/api/lan/peers") {
            val pairs = Lan.pairs()
            val peers = Lan.scan().map { p ->
                val host = p["host"]?.jsonPrimitive?.contentOrNull.orEmpty()
                JsonObject(p.toMutableMap() + mapOf("paired" to JsonPrimitive(host in pairs)))
            }
            call.respond(buildJsonObject { put("peers", JsonArray(peers)) })
        }
        post("/api/lan/send") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val host = o["host"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val typed = o["password"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val pw = typed.ifBlank { Lan.pairs()[host].orEmpty() }
            val port = o["port"]?.jsonPrimitive?.intOrNull ?: 8732
            if (host.isBlank() || text.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺 host/text") })
                return@post
            }
            if (pw.isBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "还没有对方密码") })
                return@post
            }
            val err = Lan.send(host, port, pw, text, Lan.selfName())
            if (err == null) Lan.savePair(host, pw)
            call.respond(buildJsonObject {
                if (err == null) { put("ok", true) } else { put("ok", false); put("error", err) }
            })
        }
        // ---- 日程 ----
        get("/api/schedule") {
            call.respond(buildJsonObject { put("items", store.schedule()) })
        }
        post("/api/schedule") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            if (o["task_prompt"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()) {
                call.respond(buildJsonObject { put("ok", false); put("error", "缺任务描述") })
                return@post
            }
            val rec = store.addSchedule(o)
            call.respond(buildJsonObject { put("ok", true); put("item", rec) })
        }
        post("/api/schedule/{id}/run") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            val ok = Scheduler.fireNow(store, id)
            call.respond(buildJsonObject { put("ok", ok) })
        }
        post("/api/schedule/{id}/toggle") {
            val id = call.parameters["id"]?.toLongOrNull() ?: 0L
            store.updateSchedule(id) { cur ->
                // 心跳默认任务是 "disabled"，不能只看 "done"：任何非活跃状态都应一键启用。
                val active = Automation.isActiveJob(cur)
                JsonObject(cur.toMutableMap() + mapOf("status" to JsonPrimitive(if (active) "disabled" else "on")))
            }
            call.respond(buildJsonObject { put("ok", true) })
        }
        delete("/api/schedule/{id}") {
            call.parameters["id"]?.toLongOrNull()?.let { store.deleteSchedule(it) }
            call.respond(buildJsonObject { put("ok", true) })
        }

        // ---- 转录 / 搜索 ----
        get("/api/tasks/interrupted") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            call.respond(buildJsonObject {
                put("ok", true)
                put("done_marker", TaskMarker.DONE)
                put("pending_marker", TaskMarker.PENDING)
                put("items", TaskMarker.interrupted(store, limit))
            })
        }
        get("/api/transcripts") {
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 50
            call.respond(buildJsonObject { put("items", Transcripts.recent(limit)) })
        }
        get("/api/transcripts/search") {
            val q = call.request.queryParameters["q"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            call.respond(buildJsonObject {
                put("ok", true); put("query", q); put("matches", Transcripts.search(q, limit))
            })
        }
        get("/api/transcripts/{id}") {
            val id = call.parameters["id"].orEmpty()
            val o = Transcripts.get(id)
            if (o == null) call.respond(buildJsonObject { put("ok", false); put("error", "not found") })
            else call.respond(buildJsonObject { put("ok", true); put("transcript", o) })
        }

        // ---- 自动化 / 心跳 ----
        get("/api/automation/runs") {
            val job = call.request.queryParameters["job"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            call.respond(buildJsonObject {
                put("ok", true)
                put("runs", Automation.runsJson(job, limit))
                put("heartbeat", Heartbeat.status())
            })
        }
        post("/api/automation/run") {
            val body = runCatching {
                Json.parseToJsonElement(call.receiveText()) as? JsonObject
            }.getOrNull()
            if (body == null) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject {
                    put("ok", false)
                    put("error", "请求体必须是 JSON 对象")
                })
                return@post
            }
            val id = body["id"]?.jsonPrimitive?.longOrNull
            if (id == null || id <= 0L) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject {
                    put("ok", false)
                    put("error", "需要有效的自动化任务 id")
                })
                return@post
            }
            val ok = Scheduler.fireNow(store, id)
            call.respond(
                if (ok) HttpStatusCode.Accepted else HttpStatusCode.Conflict,
                buildJsonObject {
                    put("ok", ok)
                    if (ok) {
                        put("id", id)
                        put("queued", Automation.headless())
                        put("message", if (Automation.headless()) "任务已加入后台执行队列" else "任务已发送到界面收件箱")
                    } else {
                        val exists = store.schedule().any {
                            it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id
                        }
                        put("error", if (!exists) "未找到自动化任务" else "任务当前不在活跃时段或无法触发")
                    }
                },
            )
        }
        get("/api/heartbeat") { call.respond(Heartbeat.status()) }
        post("/api/heartbeat") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val patch = LinkedHashMap<String, JsonElement>()
            listOf(
                "enabled", "interval_sec", "prompt", "deliver", "session", "delivery_mode", "webhook_url",
                "scratch", "scratch_revision", "clear_scratch", "skip_if_scratch_empty", "idle_only",
                "active_hours_start", "active_hours_end", "active_hours_timezone", "clear_active_hours",
                "pacing_min", "pacing_max", "clear_pacing",
            ).forEach { k -> o[k]?.let { patch[k] = it } }
            Heartbeat.save(JsonObject(patch))
            val err = Heartbeat.lastError
            call.respond(buildJsonObject {
                put("ok", err.isBlank())
                if (err.isNotBlank()) put("error", err)
                put("status", Heartbeat.status())
            })
        }
        post("/api/heartbeat/run") {
            val ok = Heartbeat.runNow()
            call.respond(buildJsonObject { put("ok", ok) })
        }

        // ---- 消息通道 ----
        get("/api/channels/status") { call.respond(Channels.status()) }
        post("/api/channels/config") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            Channels.update(o)
            call.respond(buildJsonObject { put("ok", true); put("status", Channels.status()) })
        }
        post("/api/channels/test") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val text = o["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: "Aaim 通道测试消息：连接正常。"
            val target = o["target"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val results = Channels.deliver(text, if (target.isBlank()) emptyList() else listOf(target))
            call.respond(buildJsonObject {
                put("ok", results.isNotEmpty() &&
                    results.all { it["ok"]?.jsonPrimitive?.booleanOrNull == true })
                put("results", JsonArray(results))
                if (results.isEmpty()) put("message", "没有配置投递目标（先配置 Telegram 或 Webhook）")
            })
        }

        // ---- 微信回调（Gewechat / 通用微信桥接） ----
        post("/api/channels/wechat/inbound") {
            val raw = call.receiveText()
            val payload = runCatching {
                Json.parseToJsonElement(raw) as? JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val secret = call.request.headers["X-Aaim-Secret"]
                ?: call.request.queryParameters["secret"]
                ?: payload["secret"]?.jsonPrimitive?.contentOrNull
            call.respond(Channels.handleWechatInbound(payload, secret))
        }

        // ---- 对话概要 / 给对话发消息 / 创建新对话 ----
        get("/api/chat-conversations") {
            val q = call.request.queryParameters["q"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 20
            call.respond(buildJsonObject {
                put("ok", true)
                put("items", JsonArray(Conversations.list(q, limit)))
            })
        }
        get("/api/chat-conversations/summary") {
            val id = call.request.queryParameters["id"].orEmpty()
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 12
            val s = Conversations.summary(id, limit)
            if (s == null) call.respond(buildJsonObject { put("ok", false); put("error", "找不到对话") })
            else call.respond(buildJsonObject { put("ok", true); put("summary", s) })
        }
        post("/api/chat-conversations/send") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val r = Conversations.send(
                id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                role = o["role"]?.jsonPrimitive?.contentOrNull ?: "assistant",
                runAgent = o["run_agent"]?.jsonPrimitive?.booleanOrNull ?: false,
                notify = o["notify"]?.jsonPrimitive?.booleanOrNull ?: true,
            )
            call.respond(buildJsonObject {
                put("ok", r.ok); put("message", r.message)
                r.extra.forEach { (k, v) -> put(k, v) }
            })
        }
        post("/api/chat-conversations/create") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val r = Conversations.create(
                title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                firstMessage = o["first_message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                role = o["role"]?.jsonPrimitive?.contentOrNull ?: "assistant",
                kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: "local",
                target = o["target"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                notify = o["notify"]?.jsonPrimitive?.booleanOrNull ?: false,
            )
            call.respond(buildJsonObject {
                put("ok", r.ok); put("message", r.message)
                r.extra.forEach { (k, v) -> put(k, v) }
            })
        }
        post("/api/notify") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val title = o["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Aaim"
            val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val nr = SystemNotify.send(title, text)
            call.respond(buildJsonObject {
                put("ok", nr.ok); put("backend", nr.backend)
                if (nr.ok) put("message", nr.text()) else put("error", nr.error)
            })
        }

        // ---- 常驻服务（systemd 用户服务） ----
        get("/api/service") { call.respond(UserService.status()) }
        post("/api/service/install") {
            val r = UserService.installUnit()
            call.respond(buildJsonObject {
                put("ok", r["ok"]?.jsonPrimitive?.booleanOrNull == true)
                r["error"]?.let { put("error", it) }
                put("unit", r["unit"] ?: JsonPrimitive(""))
                put("note", "已写入并启用 aaim.service；立即接管当前实例请运行：aaim --install-service")
                put("status", UserService.status())
            })
        }
        post("/api/service/uninstall") { call.respond(UserService.uninstall()) }

        // ---- 截图 / 剪贴板 / TTS ----
        get("/api/screenshot") {
            val png = agent.platform.screenshotPng()
            if (png == null) call.respondText("截图失败", status = HttpStatusCode.InternalServerError)
            else call.respondBytes(png, ContentType.Image.PNG)
        }
        post("/api/screenshot") {
            val png = agent.platform.screenshotPng()
            if (png == null) {
                call.respond(buildJsonObject { put("ok", false); put("error", "截图失败") })
                return@post
            }
            val dir = java.io.File(System.getProperty("user.home"), ".aaim/shots").apply { mkdirs() }
            val f = java.io.File(dir, "shot-" + System.currentTimeMillis() + ".png")
            f.writeBytes(png)
            // 选区截图不需要先 OCR 全屏，等裁完再识别选中的那块。
            val wantOcr = call.request.queryParameters["ocr"]?.lowercase() !in setOf("0", "false", "no")
            val ocr = if (wantOcr) runCatching { ScreenOcr.ocr(png) }.getOrDefault("") else ""
            call.respond(buildJsonObject {
                put("ok", true)
                put("path", f.absolutePath)
                put("name", f.name)
                put("ocr", ocr.take(4000))
            })
        }
        get("/api/clipboard/text") {
            call.respond(buildJsonObject { put("text", agent.platform.clipboard()) })
        }
        post("/api/clipboard/text") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (text.isNotBlank()) agent.platform.setClipboard(text)
            call.respond(buildJsonObject { put("ok", true) })
        }
        post("/api/clipboard/set") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val res = if (text.isBlank()) "ERROR: 空文本" else agent.platform.setClipboard(text)
            call.respond(buildJsonObject {
                put("ok", !res.startsWith("ERROR"))
                if (res.startsWith("ERROR")) put("error", res)
            })
        }
        post("/api/asr/start") {
            val err = Asr.start()
            call.respond(buildJsonObject {
                put("ok", err == null)
                if (err != null) put("error", err)
            })
        }

        // DeepSeek 官方语音合成：返回 audio/wav，供对话模式朗读使用。


        post("/api/open") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val path = o["path"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val f = java.io.File(path)
            if (path.isBlank() || !f.exists()) {
                call.respond(buildJsonObject {
                    put("ok", false)
                    put("error", "文件不存在：$path")
                })
                return@post
            }
            val os = System.getProperty("os.name").lowercase()
            val cmd = when {
                os.contains("win") -> arrayOf("cmd", "/c", "start", "", f.absolutePath)
                os.contains("mac") -> arrayOf("open", f.absolutePath)
                else -> arrayOf("xdg-open", f.absolutePath)
            }
            val ok = runCatching {
                ProcessBuilder(*cmd).start()
                true
            }.getOrDefault(false)
            call.respond(buildJsonObject {
                put("ok", ok)
                if (!ok) put("error", "无法打开：$path")
            })
        }

        post("/api/html-image") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val html = o["html"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (html.isBlank() || html.length > 3_000_000) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject {
                    put("ok", false)
                    put("error", "HTML 为空或超过 3MB")
                })
                return@post
            }
            val (bytes, err) = HtmlImage.render(html)
            if (bytes != null) {
                call.respondBytes(bytes, ContentType.Image.PNG)
            } else {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject {
                    put("ok", false)
                    put("error", err ?: "渲染失败")
                })
            }
        }

        post("/api/tts") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val text = o["text"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val voice = o["voice"]?.jsonPrimitive?.contentOrNull ?: "stella"
            val engine = agent.cfg.root["tts_engine"]?.jsonPrimitive?.contentOrNull ?: "system"
            if (text.isBlank()) {
                call.respond(HttpStatusCode.BadRequest, buildJsonObject {
                    put("ok", false); put("error", "没有可朗读的文本")
                })
                return@post
            }
            if (engine != "deepseek") {
                // 默认系统朗读：Linux 用 spd-say/espeak；没有时交给浏览器 speechSynthesis。
                if (Tts.say(text)) {
                    call.respond(buildJsonObject {
                        put("ok", true)
                        put("result", "system")
                    })
                } else {
                    call.respond(buildJsonObject {
                        put("ok", true)
                        put("system", true)
                    })
                }
                return@post
            }
            val result = DeepSeekVoice.tts(agent.cfg, text, voice) ?: OpenAiVoice.tts(agent.cfg, text)
            if (result == null) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject {
                    put("ok", false); put("error", "当前接口不是 DeepSeek，无法使用官方语音合成")
                })
                return@post
            }
            val (bytes, err) = result
            if (bytes == null) {
                call.respond(HttpStatusCode.BadGateway, buildJsonObject {
                    put("ok", false); put("error", err ?: "语音合成失败")
                })
            } else {
                call.respondBytes(bytes, ContentType.parse("audio/wav"))
            }
        }

        post("/api/asr/stop") {
            val (text, err) = Asr.stop(agent.cfg)
            call.respond(buildJsonObject {
                put("ok", err == null)
                if (text != null) put("text", text)
                if (err != null) put("error", err)
            })
        }



        post("/api/asr/transcribe") {
            val dir = java.io.File(System.getProperty("user.home"), ".aaim/uploads").apply { mkdirs() }
            var src: java.io.File? = null
            var error: String? = null
            try {
                call.receiveMultipart(formFieldLimit = 32L * 1024 * 1024).forEachPart { part ->
                    try {
                        if (part is PartData.FileItem && src == null) {
                            val bytes = part.provider().toByteArray()
                            if (bytes.size < 200) {
                                error = "没有录到声音"
                            } else {
                                val f = java.io.File(dir, "barge-${System.currentTimeMillis()}.webm")
                                f.writeBytes(bytes)
                                src = f
                            }
                        }
                    } catch (e: Exception) {
                        error = e.message ?: "读取插话音频失败"
                    } finally {
                        part.release()
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: "读取插话音频失败"
            }
            val f = src
            if (f == null) {
                call.respond(buildJsonObject {
                    put("ok", false)
                    put("error", error ?: "没有收到音频")
                })
                return@post
            }
            val wav = java.io.File(f.parentFile, f.nameWithoutExtension + ".wav")
            try {
                val p = ProcessBuilder(
                    "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                    "-i", f.absolutePath, "-ar", "16000", "-ac", "1", wav.absolutePath,
                ).redirectErrorStream(true).start()
                val log = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) ||
                    p.exitValue() != 0 || !wav.isFile || wav.length() < 1000
                ) {
                    call.respond(buildJsonObject {
                        put("ok", false)
                        put("error", "插话音频转换失败：" + log.take(200).ifBlank { "ffmpeg 不可用" })
                    })
                    return@post
                }
                val (text, err) = Asr.transcribeFile(agent.cfg, wav)
                call.respond(buildJsonObject {
                    put("ok", err == null)
                    if (text != null) put("text", text)
                    if (err != null) put("error", err)
                })
            } catch (e: Exception) {
                call.respond(buildJsonObject {
                    put("ok", false)
                    put("error", "插话识别失败：${e.message}")
                })
            } finally {
                f.delete()
                wav.delete()
            }
        }

        post("/api/asr/peek") {
            val text = Asr.peek(agent.cfg)
            call.respond(buildJsonObject {
                put("ok", true)
                put("supported", DeepSeekVoice.available(agent.cfg))
                put("text", text ?: "")
            })
        }

        post("/api/asr/mute") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val err = Asr.setMuted(o["muted"]?.jsonPrimitive?.booleanOrNull == true)
            call.respond(buildJsonObject {
                put("ok", err == null)
                if (err != null) put("error", err)
            })
        }
        post("/api/asr/cancel") {
            Asr.cancel()
            call.respond(buildJsonObject { put("ok", true) })
        }

        // ---- 运行日志（设置 → 日志）----
        get("/api/logs") {
            val n = call.request.queryParameters["n"]?.toIntOrNull() ?: 200
            val lines = runCatching { AimLog.readFromFile(n) }.getOrDefault(emptyList())
            call.respond(buildJsonObject {
                put("ok", true)
                put("path", AimLog.path())
                put("lines", buildJsonArray { lines.forEach { add(it) } })
            })
        }
        post("/api/logs/clear") {
            call.respond(buildJsonObject { put("ok", AimLog.clear()) })
        }
        post("/api/logs/client") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            AimLog.error(
                "client.error",
                "msg" to (o["msg"]?.jsonPrimitive?.contentOrNull ?: ""),
                "where" to (o["where"]?.jsonPrimitive?.contentOrNull ?: ""),
            )
            call.respond(buildJsonObject { put("ok", true) })
        }

        get("/api/memory") {
            val f = java.io.File(System.getProperty("user.home"), ".aaim/memory.md")
            // 只返回最近预算内的条目；文件可能很大，不能把最旧的 8000 字当作全部记忆。
            val text = Memory.recentText(12_000)
            val updated = if (f.isFile) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date(f.lastModified())) else ""
            call.respond(buildJsonObject {
                put("memory", text)
                put("updated_at", updated)
                put("interval", agent.cfg.root["memory_interval"]?.jsonPrimitive?.contentOrNull ?: "off")
                put("ctx_minutes", agent.cfg.root["ctx_minutes"]?.jsonPrimitive?.intOrNull ?: 10)
            })
        }
        post("/api/memory/interval") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            o["interval"]?.let { agent.cfg.save(mapOf("memory_interval" to it)); agent.reload() }
            call.respond(buildJsonObject { put("ok", true) })
        }
        get("/api/activity") {
            call.respond(buildJsonObject {
                put("items", JsonArray(emptyList()))
                put("running", agent.running.get())
                put("event_count", agent.state()["seq"]?.jsonPrimitive?.intOrNull ?: 0)
                put("last_ts", "")
                put("ctx_share", agent.cfg.root["ctx_share"]?.jsonPrimitive?.booleanOrNull ?: false)
            })
        }
        get("/api/context") {
            val title = runCatching { agent.platform.activeWindow() }.getOrDefault("")
            val mins = call.request.queryParameters["minutes"] ?: "10"
            val brief = buildString {
                appendLine("活动窗口: " + title.ifBlank { "（未知）" })
                appendLine("时间: " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date()))
                appendLine("最近 $mins 分钟没有单独的事件记录（桌面版直接读当前窗口）。")
            }.trim()
            call.respond(buildJsonObject {
                put("brief", brief); put("context", brief); put("minutes", mins)
            })
        }
        post("/api/memory/update") {
            val o = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            val memFile = java.io.File(System.getProperty("user.home"), ".aaim/memory.md")
            memFile.parentFile?.mkdirs()

            // 手动写入一段
            val explicit = o["text"]?.jsonPrimitive?.contentOrNull
            if (!explicit.isNullOrBlank()) {
                Memory.remember(explicit)
                markMemoryUpdated()
                call.respond(buildJsonObject { put("ok", true); put("saved", true) })
                return@post
            }

            val minutes = o["minutes"]?.jsonPrimitive?.intOrNull ?: (60 * 24 * 7)
            if (agent.cfg.problem() != null) {
                call.respond(buildJsonObject { put("ok", true); put("stubbed", true); put("minutes", minutes) })
                return@post
            }

            // 从最近的对话里提取值得长期记住的内容
            val sb = StringBuilder()
            store.recentConversations(5).forEach { rec ->
                (rec.jsonObject["messages"] as? JsonArray)?.forEach { m ->
                    val mo = m as? JsonObject ?: return@forEach
                    val role = mo["role"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val c = mo["content"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    if (c.isBlank()) return@forEach
                    if (sb.length < 24_000) sb.append(role).append(": ").append(c.take(2000)).append("\n")
                }
            }
            if (sb.isBlank()) {
                call.respond(buildJsonObject { put("ok", true); put("saved", false) })
                return@post
            }

            val summary = runCatching {
                agent.complete(
                    "你负责维护用户的长期记忆。只输出最多 5 条 Markdown 列表，每条不超过 80 字；只记长期稳定的用户偏好、环境事实、正在做的项目状态。不要复述对话、命令输出、文件全文或临时任务；没有值得记的就输出空。",
                    "最近的对话（最近 $minutes 分钟范围内优先）：\n" + sb.toString(),
                    "memory",
                )
            }.getOrElse {
                call.respond(buildJsonObject { put("ok", false); put("error", it.message ?: "模型调用失败") })
                return@post
            }.trim()

            if (summary.isBlank()) {
                markMemoryUpdated()
                call.respond(buildJsonObject { put("ok", true); put("saved", false) })
                return@post
            }
            val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                .format(java.util.Date())
            memFile.appendText("\n\n## 记忆更新 $stamp\n" + summary + "\n")
            markMemoryUpdated()
            call.respond(buildJsonObject {
                put("ok", true); put("saved", true); put("minutes", minutes); put("memory", summary)
            })
        }

        get("/api/lan/inbox") {
            val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0L
            call.respond(buildJsonObject { put("entries", JsonArray(Lan.since(since))) })
        }

        // ---- 对话：流式 ----
        post("/api/chat") {
            val body = runCatching {
                Json.parseToJsonElement(call.receiveText()) as JsonObject
            }.getOrNull() ?: JsonObject(emptyMap())
            // chat = 独立对话模式，直接用内置 BetterChat，不走 Agent 工具循环。
            val chatMode = body["mode"]?.jsonPrimitive?.contentOrNull == "chat"
            // 语音通话：回答压短、关闭深度思考；Agent 模式也会拿到这个标记。
            val voice = body["voice"]?.jsonPrimitive?.booleanOrNull == true
            // 外调默认不落历史；网页端不传，保持 true。
            val saveHistory = body["save_history"]?.jsonPrimitive?.booleanOrNull ?: true

            // 历史里 assistant 的 tool_calls 和对应的 tool 结果要一起还原，
            // 否则模型跨轮看不到自己调过什么、拿到了什么。
            val turns = ArrayList<HistMsg>()
            body["messages"]?.jsonArray?.forEach { m ->
                val o = m as? JsonObject ?: return@forEach
                val text = o["content"]?.let { c ->
                    c as? JsonPrimitive
                }?.takeIf { it.isString }?.content
                    ?: o["content"]?.takeIf { it !is JsonNull && it.toString() != "null" }?.toString().orEmpty()
                when (o["role"]?.jsonPrimitive?.contentOrNull) {
                    "user" -> turns.add(HistMsg("user", text))
                    "assistant" -> {
                        val calls = (o["tool_calls"] as? JsonArray)?.mapNotNull { c ->
                            val co = c as? JsonObject ?: return@mapNotNull null
                            val fn = co["function"] as? JsonObject ?: return@mapNotNull null
                            val name = fn["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                            val args = fn["arguments"]?.let { a ->
                                if (a is JsonPrimitive && a.isString) a.content else a.toString()
                            } ?: "{}"
                            HistToolCall(
                                id = co["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                                name = name,
                                arguments = args,
                            )
                        }.orEmpty()
                        // 旧历史里可能残留「（历史思考已省略）」回显，展示/回放前清掉这些占位噪音。
                        val reasoning = stripThinkPlaceholders(
                            o["reasoning_content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        )
                        turns.add(HistMsg("assistant", text, calls, thinking = reasoning))
                    }
                    "tool" -> {
                        val id = o["tool_call_id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val raw = o["content"]?.let { c ->
                            if (c is JsonPrimitive && c.isString) c.content else c.toString()
                        }.orEmpty()
                        // 历史里的工具结果要截断：前端会把完整的工具输出一并发上来，
                        // 一条大输出（读大文件 / 长命令）可能上万字，留在历史里会
                        // 长期吃上下文，而且让上下文压缩「丢多少条都降不下来」。
                        // Better-chat 的完整研究报告必须保留证据和来源，不能按普通工具历史截断。
                        val betterReport = (raw.contains("## 检索计划与过程") || raw.contains("## 思考与检索") || raw.contains("## 检索词")) && raw.contains("## 来源")
                        var i = turns.indexOfLast { it.role == "assistant" && it.toolCalls.any { c -> c.id == id } }
                        if (i < 0) i = turns.indexOfLast { it.role == "assistant" && it.toolCalls.isNotEmpty() }
                        if (i >= 0) {
                            val t = turns[i]
                            val key = id.ifBlank { t.toolCalls.first().id }
                            val tc = t.toolCalls.firstOrNull { it.id == key }
                            // read/readFile 界面只存预览+路径：回放给模型时从落盘文件恢复完整内容。
                            val restored = restoreFullReadOutput(raw, tc?.name)
                            val out = restored ?: (if (raw.length > 60000 && !betterReport) raw.take(60000) + "\n…(历史已截断)" else raw)
                            turns[i] = t.copy(results = t.results + (key to out))
                        }
                    }
                }
            }

            // 对话模式用用户原问题；OCR 文本只作为补充，不并入问题本身。
            val chatQuestion = turns.lastOrNull { it.role == "user" }?.content.orEmpty()

            // 图片附件：先 OCR，把文字并进最后一条用户消息（视觉模型看不到时也能用）。
            val attached = body["files"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                .orEmpty()
                .filter { p ->
                    p.substringAfterLast('.', "").lowercase() in
                        setOf("png", "jpg", "jpeg", "webp", "bmp")
                }
                .take(3)
            if (attached.isNotEmpty()) {
                val notes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    attached.mapNotNull { p ->
                        val f = java.io.File(p)
                        if (!f.isFile || f.length() > 20_000_000) return@mapNotNull null
                        val text = ScreenOcr.ocr(f.readBytes()).take(3000)
                        "【图片 ${f.name} 的 OCR】\n$text"
                    }
                }
                if (notes.isNotEmpty()) {
                    val block = notes.joinToString("\n\n")
                    val i = turns.indexOfLast { it.role == "user" }
                    if (i >= 0) turns[i] = turns[i].copy(content = turns[i].content + "\n\n" + block)
                    else turns.add(HistMsg("user", block))
                }
            }

            // 外部注入：前置到最后一条用户消息，只消费一次。
            Inject.take()?.let { inj ->
                val prefix = Inject.render(inj)
                if (prefix.isNotBlank()) {
                    val i = turns.indexOfLast { it.role == "user" }
                    if (i >= 0) turns[i] = turns[i].copy(content = prefix + "\n" + turns[i].content)
                    else turns.add(HistMsg("user", prefix))
                }
            }

            // 默认整张图直接给模型，直接批改。只有用户明确要“切块/放大/局部”
            // 或说“看不清”时才裁块；不要把切图变成每次作业的固定流程。
            val lastUserText = turns.lastOrNull { it.role == "user" }?.content.orEmpty()
            val wantsTiles = listOf("切块", "分块", "放大", "局部", "特写", "看不清", "读不清").any { lastUserText.contains(it) }
            // 用户可能不是“附件”，而是把图片路径直接写在消息里（拖入/粘贴/引用）。
            // 这种路径也要当图片送进去；否则主 agent 只能把路径塞给 Better，而
            // Better 没有读文件能力，就会回答“我看不到图片”。
            val textImagePaths = Regex(
                """(?:file://)?(/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif))""",
                RegexOption.IGNORE_CASE,
            ).findAll(lastUserText).map { it.groupValues[1] }
                .filter { java.io.File(it).isFile }
                .toList()
            // Chat 追问时也要记得历史消息里的图片：只把图片路径写进历史，或只是早期附件，
            // 都不能让模型“看过就忘”。历史图片排在当前图片之后，当前图片优先占用 8 张额度。
            val historyImagePaths = turns.dropLast(1)
                .filter { it.role == "user" }
                .flatMap { u ->
                    Regex(
                        """(?:file://)?(/[^\s，。；、）)]+\.(?:png|jpg|jpeg|webp|gif|bmp|heic|heif|avif))""",
                        RegexOption.IGNORE_CASE,
                    ).findAll(u.content).map { it.groupValues[1] }.toList()
                }
                .filter { java.io.File(it).isFile }
            val imageCandidates = LinkedHashSet<String>().apply {
                addAll(attached)
                addAll(textImagePaths)
                addAll(historyImagePaths)
            }
            val imageParts = ArrayList<Pair<String, String>>()
            for (p in imageCandidates) {
                if (imageParts.size >= 8) break
                val f = java.io.File(p)
                if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
                val mime = when (p.substringAfterLast('.', "").lowercase()) {
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    else -> continue
                }
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
                if (wantsTiles) {
                    imageParts.addAll(ImageTiles.tiles(bytes, mime, maxTiles = 8 - imageParts.size))
                } else {
                    imageParts.add(java.util.Base64.getEncoder().encodeToString(bytes) to mime)
                }
            }

            // 对话模式要把本轮和之前对话里附带的文档都交给 BetterChat；
            // 否则追问时只看到文件名，不知道文档里具体写了什么。
            val docPaths = LinkedHashSet<String>()
            if (chatMode) {
                body["files"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .orEmpty()
                    .filter { p ->
                        p.substringAfterLast('.', "").lowercase() !in
                            setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")
                    }
                    .forEach { docPaths.add(it) }
                val docPathRe = Regex(
                    """(?:file://)?(/[^\s，。；、）)\]]+\.(?:docx|pptx|xlsx|pdf|txt|md|markdown|csv|tsv|json|xml|ya?ml|ini|conf|cfg|properties|html?|log|kt|kts|java|py|js|ts|tsx|jsx|sh|bash|zsh|c|h|cc|cpp|cxx|hpp|hh|hxx|cs|rs|go|rb|php|sql|gradle|toml|srt|vtt|vue|svelte|dart|lua|pl|r|swift|scala|m|mm|asm|tex|rst|adoc))""",
                    RegexOption.IGNORE_CASE,
                )
                turns.filter { it.role == "user" }.forEach { u ->
                    docPathRe.findAll(u.content).forEach { docPaths.add(it.groupValues[1]) }
                }
            }
            val documentPaths = docPaths.toList().takeLast(8)

            // UNLIMITED 而不是 BUFFERED(64)：长思考一次会流式吐出十几万字符、切成上千个事件，
            // 前端渲染慢一点就会把 64 的缓冲塞满 → trySend 失败被当成"用户已停止"（（已停止））。
            // 容量无上限后只有客户端真正断开时 trySend 才会失败。
            val ch = Channel<String>(Channel.UNLIMITED)
            // 这是哪个窗口的对话：每个窗口自己带 sid，回合状态按 sid 隔离。
            val sid = sidOf(body["sid"]?.jsonPrimitive?.contentOrNull)

            // ---- 崩溃恢复：当前回合的草稿 ----
            // 前端只在收到完整回答后才保存 assistant；如果这时电脑断电/进程被杀，
            // 本轮的回答就永久消失了。这里在服务端另存一份很小的草稿：
            // 用户消息 + 已生成的正文，每 1~2 秒 fsync 一次；正常结束再并回 history。
            val convId = body["id"]?.jsonPrimitive?.longOrNull
                ?: sid.removePrefix("cli-").toLongOrNull()
                ?: System.currentTimeMillis()
            val incomingTitle = body["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val draftUser = turns.lastOrNull { it.role == "user" }?.content.orEmpty()
            // 按 run 落一份转录（可被 transcriptSearch / /api/transcripts/search 搜索）
            val transcriptTitle = incomingTitle.ifBlank {
                draftUser.lineSequence().firstOrNull()?.trim()?.take(40).orEmpty()
            }
            val tr = Transcripts.begin("chat", transcriptTitle, sid)
            val trErrorSeen = java.util.concurrent.atomic.AtomicBoolean(false)
            fun feedTranscript(line: String) {
                if (line.isEmpty()) return
                val t = line.trim()
                if (t.startsWith("{\"aim_")) {
                    if (t.contains("\"aim_notice\"") && t.contains("\"error\"")) trErrorSeen.set(true)
                    if (t.contains("\"aim_ping\"")) return
                }
                tr.feed(line)
            }
            val draftAssistant = StringBuilder()
            var lastDraftAt = 0L
            var lastDraftLen = 0
            fun persistDraft(force: Boolean = false) {
                if (!saveHistory) return
                val now = System.currentTimeMillis()
                if (!force && now - lastDraftAt < 1_200 && draftAssistant.length - lastDraftLen < 4_096) return
                lastDraftAt = now
                lastDraftLen = draftAssistant.length
                runCatching { store.saveDraft(convId, incomingTitle, draftUser, draftAssistant.toString()) }
            }
            // 用户消息先落盘；之后即使模型还没吐第一个字就崩溃，也至少留下问题。
            persistDraft(true)
            val turn = Agent.Turn(System.nanoTime(), sid)
            turnsBySid[sid] = turn
            // 正文字流有没有"停在句子中间"：心跳只在行首发，免得把正在流式输出的
            // 正文从中间切断（切断后前端会当成两段文本，重放历史时多出空行）。
            val atLineStart = java.util.concurrent.atomic.AtomicBoolean(true)
            AaimActivity.chatStarted()
            val job = launch {
                try {
                    if (chatMode) {
                        fun emitLine(line: String) {
                            if (line.isNotEmpty()) atLineStart.set(line.endsWith("\n"))
                            feedTranscript(line)
                            if (line.isNotEmpty() && !line.trim().startsWith("{\"aim_") &&
                                draftAssistant.length < 200_000) draftAssistant.append(line)
                            persistDraft()
                            ch.trySend(line)
                        }
                        // 协议 JSON 必须独占一行；正文刚输出到一半时先补换行，
                        // 否则前端会把 {"aim_..."} 当成正文显示出来。
                        fun sendChatEvent(line: String) {
                            if (!atLineStart.get()) emitLine("\n")
                            feedTranscript(line)
                            ch.trySend(line)
                        }
                        val docs = agent.loadChatDocuments(documentPaths.joinToString("\n"))
                        // 对话模式保留上下文：把之前几轮压成简短材料，避免一问一答就失忆。
                        // 对话模式不再人为截断历史/记忆；上下文由模型窗口自然约束。
                        val chatHistory = turns.dropLast(1).joinToString("\n\n") { h ->
                            (if (h.role == "user") "用户：" else "助手：") + h.content
                        }
                        val memoryText = runCatching { Memory.promptBlock(1_000_000) }.getOrDefault("")
                        val chatContext = listOf(
                            if (memoryText.isBlank()) "" else "以下是用户的长期记忆与偏好，回答时必须优先遵守：\n$memoryText",
                            chatHistory,
                            docs,
                        ).filter { it.isNotBlank() }.joinToString("\n\n")
                        val chatTitle = chatQuestion.replace("\n", " ").trim().take(20)
                        if (chatTitle.isNotBlank()) {
                            sendChatEvent(Json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_title", chatTitle)
                            }) + "\n")
                        }
                        val deepThink = !voice && listOf(
                            "深度分析", "深入分析", "详细分析", "全面分析", "深度研究",
                            "深度思考", "帮我研究", "认真分析",
                        ).any { chatQuestion.contains(it) }
                        // 对话模式没有 remember 工具；用户明确说“记住……”时直接落盘。
                        Regex("""(?:请)?记住[：:，,\s]*(.{1,200})""").find(chatQuestion)?.let {
                            runCatching { Memory.remember(it.groupValues[1]) }
                        }
                        var thinkStreamed = false
                        var thinkEnded = false
                        var answerStreamed = false
                        val streamedAnswer = StringBuilder()
                        // Chat 先思考；如果判断必须实际操作用户电脑，输出标记，改由 Agent 执行本轮。
                        val switchMarker = "__AIM_SWITCH_AGENT__"
                        var switchToAgent = false
                        val switchPending = StringBuilder()
                        val chatAnswer = StringBuilder()
                        val thinkStart = System.currentTimeMillis()
                        fun closeThink() {
                            if (!thinkStreamed || thinkEnded) return
                            thinkEnded = true
                            sendChatEvent(buildJsonObject {
                                put("aim_think", "")
                                put("ms", System.currentTimeMillis() - thinkStart)
                                put("end", true)
                                put("open", true)
                            }.toString() + "\n")
                        }
                        fun emitAnswerText(text: String) {
                            if (text.isEmpty()) return
                            answerStreamed = true
                            closeThink()
                            streamedAnswer.append(text)
                            chatAnswer.append(text)
                            emitLine(text)
                        }
                        // Chat 可以边回答边决定；标记可能出现在开头（纯操作），
                        // 也可能出现在末尾（先生成答案/内容，再让 Agent 写入）。
                        fun drainSwitchPending(force: Boolean) {
                            while (true) {
                                val idx = switchPending.indexOf(switchMarker)
                                if (idx >= 0) {
                                    if (idx > 0) emitAnswerText(switchPending.substring(0, idx))
                                    switchPending.delete(0, idx + switchMarker.length)
                                    switchToAgent = true
                                    continue
                                }
                                if (force) {
                                    if (switchPending.isNotEmpty()) {
                                        emitAnswerText(switchPending.toString())
                                        switchPending.clear()
                                    }
                                    return
                                }
                                // 保留末尾可能是标记前缀的部分，避免把标记漏给用户。
                                var keep = 0
                                val max = minOf(switchPending.length, switchMarker.length - 1)
                                for (k in max downTo 1) {
                                    if (switchMarker.startsWith(switchPending.substring(switchPending.length - k))) {
                                        keep = k
                                        break
                                    }
                                }
                                val emitLen = switchPending.length - keep
                                if (emitLen > 0) {
                                    emitAnswerText(switchPending.substring(0, emitLen))
                                    switchPending.delete(0, emitLen)
                                }
                                return
                            }
                        }
                        fun feedSwitchText(delta: String) {
                            if (delta.isEmpty()) return
                            switchPending.append(delta)
                            drainSwitchPending(false)
                        }
                        val report = runCatching {
                            BetterChat.run(
                                agent.cfg, chatQuestion, chatContext, deepThink, imageParts,
                                voice = voice,
                                thinking = { delta ->
                                    // 语音对话不展示/朗读思考过程，避免“深度思考”的观感。
                                    if (!voice && delta.isNotEmpty()) {
                                        thinkStreamed = true
                                        sendChatEvent(buildJsonObject {
                                            put("aim_think", delta)
                                            put("stream", true)
                                            put("open", true)
                                            put("ts", System.currentTimeMillis())
                                        }.toString() + "\n")
                                    }
                                },
                                answerDelta = { delta ->
                                    feedSwitchText(delta)
                                },
                            ) { text ->
                                runCatching {
                                    sendChatEvent(Json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                        put("aim_plugin_progress", buildJsonObject {
                                            put("tool", "chat")
                                            put("text", text.take(2000))
                                            put("ts", System.currentTimeMillis())
                                        })
                                    }) + "\n")
                                }
                            }
                        }.getOrElse { "**执行失败**：" + (it.message ?: it.javaClass.simpleName) }
                        // 过程只进思考通道；正文只发答案和来源，避免内心独白泄漏。
                        val (process, answer) = BetterChat.splitReport(report)
                        drainSwitchPending(true)
                        fun stripSwitch(text: String): Pair<String, Boolean> {
                            if (!text.contains(switchMarker)) return text to false
                            return text.replace(switchMarker, "") to true
                        }
                        val (answerNoMarker, answerHadMarker) = stripSwitch(answer)
                        // 只认「正文」里的切换标记，不认思考/检索过程。
                        // 以前 report.contains(...) 会把思考里解释“这次不用切 Agent”
                        // 的那句话也当成切换信号，导致 Chat 永远跳到 Agent。
                        val switchNow = switchToAgent || answerHadMarker
                        val chatContent = chatAnswer.toString().ifBlank { answerNoMarker }
                        if (switchNow) {
                            closeThink()
                            if (chatContent.isNotBlank() && !answerStreamed) emitAnswerText(chatContent)
                            sendChatEvent(Json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_plugin_progress", buildJsonObject {
                                    put("tool", "chat")
                                    put("text", "需要实际操作，切换到 Agent 模式…")
                                    put("ts", System.currentTimeMillis())
                                })
                            }) + "\n")
                            // 把 Chat 已经生成的内容交给 Agent；例如按图片参考答案写文件。
                            if (chatContent.isNotBlank()) {
                                turns.add(HistMsg("user",
                                    "【Chat 已生成以下内容】\n$chatContent\n\n" +
                                    "【现在请你实际操作】请按用户上面的请求执行电脑操作；" +
                                    "如果要求写入文件，必须把以上内容按用户指定格式写入，不要重复解释。"))
                            }
                            agent.runTurn(turns, imageParts, turn, voice = voice, emit = { line ->
                                if (line.isNotEmpty()) atLineStart.set(line.endsWith("\n"))
                                feedTranscript(line)
                                if (line.isNotEmpty() && !line.trim().startsWith("{\"aim_")) {
                                    if (draftAssistant.length < 200_000) draftAssistant.append(line)
                                }
                                persistDraft()
                                ch.trySend(line).isSuccess
                            })
                            return@launch
                        }
                        if (thinkStreamed) {
                            closeThink()
                        } else if (!voice && process.isNotBlank()) {
                            // 语音对话不把思考过程塞进时间线。
                            sendChatEvent(buildJsonObject {
                                put("aim_think", process)
                                put("open", true)
                                put("ts", System.currentTimeMillis())
                            }.toString() + "\n")
                        }
                        if (answerStreamed) {
                            // 正文已经边生成边发出；这里只补来源/末尾差异，避免重复。
                            val already = streamedAnswer.toString()
                            val tail = if (answer.startsWith(already)) answer.removePrefix(already) else ""
                            if (tail.isNotBlank()) emitLine(tail.trimEnd() + "\n")
                            else if (!already.endsWith("\n")) emitLine("\n")
                        } else {
                            emitLine(answer.trimEnd() + "\n")
                        }
                        BetterChat.autoNextActions(answer).forEach { (label, msg) ->
                            sendChatEvent(Json.encodeToString(JsonObject.serializer(), buildJsonObject {
                                put("aim_suggest", buildJsonObject {
                                    put("label", label)
                                    put("message", msg)
                                    put("ts", System.currentTimeMillis())
                                })
                            }) + "\n")
                        }
                    } else {
                        agent.runTurn(turns, imageParts, turn, voice = voice) { line ->
                            if (line.isNotEmpty()) atLineStart.set(line.endsWith("\n"))
                            feedTranscript(line)
                            // 协议事件（aim_think/tool/usage/ping…）不进草稿；普通正文原样累积。
                            if (line.isNotEmpty() && !line.trim().startsWith("{\"aim_")) {
                                if (draftAssistant.length < 200_000) draftAssistant.append(line)
                            }
                            persistDraft()
                            ch.trySend(line).isSuccess
                        }
                    }
                } finally {
                    ch.close()
                }
            }
            jobsBySid[sid] = job

            // 心跳：空闲时每 2 秒写一行 {"aim_ping":1}。客户端刷新/断线后 write 会抛异常，
            // finally 里就能及时取消还在跑的 sh/点击，避免“什么都没发却在执行”。
            // 以前发的是单个空格：空格混进正文流后前端 flushText 只去尾部空白，行首空格
            // 全部留下（历史里那句 "    \n（上下文占用" 就是它）。
            // 现在发一整行协议事件，前端解析时按"未识别的 aim_ 事件"丢掉，既保活又不污染正文。
            val heartbeat = launch {
                while (isActive) {
                    delay(2_000)
                    if (!atLineStart.get()) continue
                    ch.trySend("{\"aim_ping\":1}\n")
                }
            }

            // 正常跑完与中途断流要分开：只有断流才需要清理这一轮。
            //
            // 以前不管正常结束还是断流，finally 里都无条件调 agent.stop(turn)，
            // 而 stop() 里会动 Platform 上那个唯一的 proc（xdotool / grim / 截图 / OCR），
            // 于是「窗口 A 正常答完」也会去掐一次 proc —— 而那一刻 proc 很可能指向
            // **窗口 B 正在跑的命令**。表现就是「两个窗口开着，其中一个答完，另一个莫名终止」。
            var completedNormally = false
            try {
                call.respondTextWriter(ContentType.Text.Plain) {
                    for (line in ch) { write(line); flush() }
                }
                completedNormally = true
            } finally {
                heartbeat.cancel()
                if (!completedNormally) {
                    // 界面崩溃/刷新导致断连时不要杀掉正在执行的长任务：后端继续跑完并把结果落盘，
                    // 避免「崩一次，整轮历史与工具进度全丢」。真正的用户点停走 /api/stop。
                    AimLog.info("chat.detached", "sid" to sid, "reason" to "client-disconnected")
                    launch {
                        for (ignored in ch) { /* 排空已断开的响应流，避免 Channel 积压 */ }
                        job.join()
                        AaimActivity.chatEnded()
                        runCatching {
                            store.finishDraftIfNeeded(convId, incomingTitle, draftUser, draftAssistant.toString())
                        }.onFailure { AimLog.error("draft.finish.fail", "id" to convId, "err" to it.message) }
                        tr.finish(if (trErrorSeen.get()) "error" else "ok", summary = draftAssistant.toString().take(1000))
                        turnsBySid.remove(sid, turn)
                        jobsBySid.remove(sid, job)
                    }
                } else {
                    AaimActivity.chatEnded()
                    runCatching {
                        tr.finish(if (trErrorSeen.get()) "error" else "ok", summary = draftAssistant.toString().take(1000))
                    }
                    val finalDraft = draftAssistant.toString()
                    if (!saveHistory) {
                        // 外调默认不留历史；只有显式 save_history=true 才保存
                    } else {
                        launch {
                            delay(8_000)
                            runCatching {
                                store.finishDraftIfNeeded(convId, incomingTitle, draftUser, finalDraft)
                            }.onFailure { AimLog.error("draft.finish.fail", "id" to convId, "err" to it.message) }
                        }
                    }
                    turnsBySid.remove(sid, turn)
                    jobsBySid.remove(sid, job)
                    job.cancel()
                }
            }
        }

        // 本地图片/文件预览（输入框缩略图用）
        get("/api/file") {
            val p = call.request.queryParameters["path"].orEmpty()
            val f = java.io.File(p)
            if (!f.isFile || f.length() > 20_000_000) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            val type = when (f.extension.lowercase()) {
                "png" -> ContentType.Image.PNG
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "webp" -> ContentType.parse("image/webp")
                "gif" -> ContentType.Image.GIF
                "bmp" -> ContentType.parse("image/bmp")
                else -> null
            }
            if (type == null) {
                call.respond(HttpStatusCode.NotFound)
                return@get
            }
            call.response.header("Cache-Control", "no-store")
            call.respondBytes(f.readBytes(), type)
        }

        // ---- 静态资源（复用 Chinai3 的 Web GUI） ----
        get("/") { call.serve("web/index.html") }
        get("/fonts/{file}") {
            val name = call.parameters["file"].orEmpty()
            if (name.isEmpty() || name.contains("..")) {
                call.respondText("not found", status = HttpStatusCode.NotFound)
                return@get
            }
            call.serve("web/fonts/$name")
        }
        get("/{file}") { call.serve("web/" + call.parameters["file"]) }

        get("/health") { call.respondText("ok") }
    }
    AimLog.info("server.start", "platform" to System.getProperty("os.name"))
    startMemoryLoop(agent, store)
    // 成本实验：空闲压缩调度（只在 costlab_enabled 且 costlab_idle>0 时生效）
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
        while (isActive) {
            delay(60_000)
            runCatching { agent.idleCompressTick() }
        }
    }
    // 余额停止线：后台刷新缓存，用户发送消息时只读缓存，不等待余额接口。
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        while (isActive) {
            runCatching { Quota.refreshAsync(agent.cfg) }
            delay(60_000)
        }
    }
    // Linux 由 aaim-shell.py 管理生命周期；自动退出只给 Windows 的 Edge 壳用，
    // 避免页面 reload/旧 beacon 把本机 Aaim 误杀。
    if (System.getProperty("os.name").lowercase().contains("win")) {
        startUiWatchdog(agent)
    }
}

private fun startUiWatchdog(agent: Agent) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
        while (isActive) {
            delay(500)
            val bye = uiByeAt.get()
            if (bye > 0L && System.currentTimeMillis() - bye > 2_500L) {
                runCatching { agent.stop() }
                runCatching { WinHelper.stop() }
                runCatching { Browser.stop() }
                runCatching { HiddenDesktop.shutdown() }
                Runtime.getRuntime().halt(0)
            }
        }
    }
}

private fun memoryStampFile() = java.io.File(System.getProperty("user.home"), ".aaim/memory_last.txt")

private fun markMemoryUpdated() {
    runCatching {
        val f = memoryStampFile()
        f.parentFile?.mkdirs()
        f.writeText(System.currentTimeMillis().toString())
    }
}

private fun memoryIntervalMs(raw: String): Long? = when (raw) {
    "daily" -> 24L * 60 * 60 * 1000
    "weekly" -> 7L * 24 * 60 * 60 * 1000
    "monthly" -> 30L * 24 * 60 * 60 * 1000
    "quarterly" -> 90L * 24 * 60 * 60 * 1000
    else -> null
}

/** 自动循环更新用：从最近对话提炼长期记忆，成功写入返回 true。 */
private suspend fun summarizeHistoryMemory(agent: Agent, store: Store, minutes: Int): Boolean {
    val sb = StringBuilder()
    store.recentConversations(5).forEach { rec ->
        (rec.jsonObject["messages"] as? JsonArray)?.forEach { m ->
            val mo = m as? JsonObject ?: return@forEach
            val role = mo["role"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val c = mo["content"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            if (c.isBlank()) return@forEach
            if (sb.length < 24_000) sb.append(role).append(": ").append(c.take(2000)).append("\n")
        }
    }
    if (sb.isBlank()) return false
    val summary = agent.complete(
        "你负责维护用户的长期记忆。只输出 3–8 条 Markdown 列表，记录对话里值得长期保留的用户偏好、环境事实、正在做的项目；没有就输出空。不要复述整段对话。",
        "最近的对话（最近 $minutes 分钟范围内优先）：\n" + sb.toString(),
        "memory",
    ).trim()
    if (summary.isBlank()) return false
    Memory.appendSummary(summary)
    return true
}

private fun startMemoryLoop(agent: Agent, store: Store) {
    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
        delay(90_000)
        while (isActive) {
            runCatching {
                val raw = agent.cfg.root["memory_interval"]?.jsonPrimitive?.contentOrNull ?: "off"
                val interval = memoryIntervalMs(raw) ?: return@runCatching
                if (agent.cfg.problem() != null) return@runCatching
                if (agent.running.get()) return@runCatching
                val stamp = memoryStampFile()
                val now = System.currentTimeMillis()
                if (!stamp.isFile) {
                    stamp.writeText(now.toString())
                    return@runCatching
                }
                val last = stamp.readText().trim().toLongOrNull() ?: 0L
                if (now - last < interval) return@runCatching
                val result = runCatching {
                    summarizeHistoryMemory(agent, store, (interval / 60_000L).toInt())
                }
                if (result.isSuccess) {
                    markMemoryUpdated()
                    System.err.println("[memory] auto update: saved=${result.getOrDefault(false)}")
                }
            }
            delay(30L * 60 * 1000)
        }
    }
}

private fun historyRecord(history: JsonArray, id: Long): JsonObject? =
    history.firstNotNullOfOrNull { rec ->
        (rec as? JsonObject)?.takeIf {
            (it["id"] as? JsonPrimitive)?.longOrNull == id
        }
    }

private fun JsonObject.idFrom(vararg keys: String): Long? {
    for (k in keys) {
        val p = this[k] as? JsonPrimitive ?: continue
        p.longOrNull?.let { return it }
        p.contentOrNull?.trim()?.toLongOrNull()?.let { return it }
    }
    return null
}

/** 上传文件名只保留最后一段，去掉路径分隔符与控制字符。 */
private fun sanitizeFileName(raw: String): String {
    val base = raw.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base
        .replace(Regex("[\\u0000-\\u001f\\u007f]"), "")
        .replace(Regex("""[<>:"/\\|?*]"""), "_")
        .trim()
        .trim('.')
        .take(180)
    return cleaned.ifBlank { "file" }
}

private suspend fun ApplicationCall.serve(path: String) {
    // WebKit 会缓存静态资源；不设 no-store 的话改完 app.js 重启也看不到
    response.header("Cache-Control", "no-store, must-revalidate")
    val bytes = runCatching {
        this@serve::class.java.classLoader.getResourceAsStream(path)?.use { it.readBytes() }
    }.getOrNull()
    if (bytes == null) { respondText("not found: $path", status = HttpStatusCode.NotFound); return }
    val type = when (path.substringAfterLast('.', "")) {
        "html" -> ContentType.Text.Html
        "js" -> ContentType.Text.JavaScript
        "css" -> ContentType.Text.CSS
        "svg" -> ContentType.Image.SVG
        "png" -> ContentType.Image.PNG
        "json" -> ContentType.Application.Json
        "webmanifest" -> ContentType.parse("application/manifest+json")
        "woff2" -> ContentType.parse("font/woff2")
        "woff" -> ContentType.parse("font/woff")
        "ttf" -> ContentType.parse("font/ttf")
        else -> ContentType.Application.OctetStream
    }
    respondBytes(bytes, type)
}




/** 给设置页/接口用的插件快照。 */
private fun pluginJson(): JsonObject = buildJsonObject {
    put("ok", true)
    put("dir", Plugins.dir().absolutePath)
    put("plugins", buildJsonArray {
        Plugins.infos().forEach { p ->
            add(buildJsonObject {
                put("id", p.id)
                put("name", p.name)
                put("version", p.version)
                put("description", p.description)
                put("enabled", p.enabled)
                put("error", p.error)
                put("dir", p.dir.absolutePath)
                put("tools", buildJsonArray {
                    p.tools.forEach { t ->
                        add(buildJsonObject {
                            put("name", t.name)
                            put("exposed", t.exposedName)
                            put("description", t.description)
                        })
                    }
                })
            })
        }
    })
}
