package aaim

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 对话（会话）操作：查看历史对话概要、给某个对话发消息、创建新对话。
 *
 * 覆盖两类对话：
 *  - 本机历史对话：~/.aaim/history/sessions/<id>.json（id 为数字）
 *  - 渠道/自动化会话：~/.aaim/automation/sessions/<key>.json（key 如 wechat-<wxid>、
 *    telegram-<chatid>、heartbeat、job-<id>）
 *
 * 供心跳/自动化/主 Agent 的工具使用，也通过 /api/chat-conversations* 暴露给前端/外部。
 */
object Conversations {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile private var storeRef: Store? = null

    data class SendResult(val ok: Boolean, val message: String, val extra: JsonObject = JsonObject(emptyMap()))

    fun start(store: Store) {
        storeRef = store
    }

    private fun newMid(): String =
        "m_" + UUID.randomUUID().toString().replace("-", "").take(22)

    private fun parseTime(s: String): Long = runCatching {
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        f.parse(s)?.time ?: 0L
    }.getOrDefault(0L)

    private fun snippet(s: String, max: Int = 240): String =
        s.replace(Regex("\\s+"), " ").trim().take(max)

    // ------------------------------------------------------------ 列表 / 概要

    /** 最近对话列表（本机历史 + 渠道/自动化会话），可按关键词过滤。 */
    fun list(keyword: String = "", limit: Int = 10): List<JsonObject> {
        val store = storeRef ?: return emptyList()
        val kw = keyword.trim().lowercase()
        val cap = limit.coerceIn(1, 50)
        val rows = ArrayList<JsonObject>()

        // ---- 本机历史对话 ----
        val summaries = runCatching { store.historySummary("") }.getOrDefault(JsonArray(emptyList()))
            .mapNotNull { it as? JsonObject }
        // 关键词匹配：标题/正文命中都算
        val matchingIds: Set<Long>? = if (kw.isEmpty()) null else {
            val ids = LinkedHashSet<Long>()
            summaries.forEach { e ->
                if (e["title"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase().contains(kw)) {
                    e["id"]?.jsonPrimitive?.longOrNull?.let { ids.add(it) }
                }
            }
            runCatching { store.searchMessages(kw, 200) }.getOrDefault(JsonArray(emptyList()))
                .forEach { h ->
                    (h as? JsonObject)?.get("id")?.jsonPrimitive?.longOrNull?.let { ids.add(it) }
                }
            ids
        }
        for (e in summaries) {
            if (rows.count { it["kind"]?.jsonPrimitive?.contentOrNull == "local" } >= cap + 5) break
            val id = e["id"]?.jsonPrimitive?.longOrNull ?: continue
            if (matchingIds != null && id !in matchingIds) continue
            val rec = store.conversation(id) ?: continue
            val msgs = rec["messages"] as? JsonArray ?: JsonArray(emptyList())
            val lastA = msgs.lastOrNull {
                (it as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNull == "assistant"
            } as? JsonObject
            val lastAny = msgs.lastOrNull() as? JsonObject
            val summaryText = snippet(
                lastA?.get("content")?.jsonPrimitive?.contentOrNull
                    ?: lastAny?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            )
            val title = rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (kw.isNotEmpty() && matchingIds == null &&
                !title.lowercase().contains(kw) && !summaryText.lowercase().contains(kw)
            ) continue
            val time = rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
            rows.add(buildJsonObject {
                put("id", id.toString())
                put("kind", "local")
                put("title", title)
                put("time", time)
                put("updated", parseTime(time))
                put("count", msgs.size)
                put("summary", summaryText)
            })
        }

        // ---- 渠道 / 自动化会话 ----
        runCatching { Automation.channelSessions(cap + 10) }.getOrDefault(emptyList()).forEach { s ->
            val title = s["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val summary = s["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (kw.isNotEmpty() &&
                !title.lowercase().contains(kw) && !summary.lowercase().contains(kw) &&
                !(s["id"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase().contains(kw))
            ) return@forEach
            rows.add(s)
        }

        return rows.sortedByDescending { it["updated"]?.jsonPrimitive?.longOrNull ?: 0L }.take(cap)
    }

    /** 某个对话的概要（最近若干条消息）。id 可以是本机对话数字 id，也可以是渠道会话 key。 */
    fun summary(id: String, limit: Int = 12): JsonObject? {
        val key = id.trim()
        if (key.isEmpty()) return null
        val localId = key.removePrefix("local:").toLongOrNull()
        if (localId != null) {
            val store = storeRef ?: return null
            val rec = store.conversation(localId) ?: return null
            val msgs = rec["messages"] as? JsonArray ?: JsonArray(emptyList())
            val recent = msgs.takeLast(limit.coerceIn(1, 50)).mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                buildJsonObject {
                    put("role", o["role"]?.jsonPrimitive?.contentOrNull ?: "user")
                    put("content", o["content"]?.jsonPrimitive?.contentOrNull.orEmpty().take(2000))
                }
            }
            return buildJsonObject {
                put("id", localId.toString())
                put("kind", "local")
                put("title", rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("time", rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("count", msgs.size)
                put("messages", JsonArray(recent))
            }
        }
        val shortKey = key.removePrefix("session:").removePrefix("channel:")
        return Automation.sessionSummary(shortKey, limit)
    }

    // ------------------------------------------------------------ 发送消息

    /**
     * 给某个对话发消息。
     *  - 本机对话（数字 id）：把消息追加到该对话历史（默认 assistant 身份，即主动发出的消息）；
     *    runAgent=true 时先把 text 当用户消息跑一轮 Agent，再把回复追加进去。
     *  - 渠道会话（wechat-... / telegram-... / heartbeat / job-...）：追加到会话历史，
     *    对应渠道有 target 的会用 Channels 真正发出；runAgent=true 时由 Agent 生成回复再发出。
     */
    fun send(
        id: String,
        text: String,
        role: String = "assistant",
        runAgent: Boolean = false,
        notify: Boolean = true,
    ): SendResult {
        val key = id.trim()
        if (key.isEmpty()) return SendResult(false, "ERROR: id 不能为空")
        if (text.isBlank()) return SendResult(false, "ERROR: text 不能为空")
        val store = storeRef ?: return SendResult(false, "ERROR: 对话服务还没就绪")
        val r = role.trim().lowercase().let { if (it == "user" || it == "assistant") it else "assistant" }

        // ---- 本机历史对话 ----
        val localId = key.removePrefix("local:").toLongOrNull()
        if (localId != null) {
            val rec = store.conversation(localId)
                ?: return SendResult(false, "ERROR: 找不到对话 $localId（可先用 conversationList 查看）")
            val title = rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "对话" }
            val oldMsgs = (rec["messages"] as? JsonArray)?.toMutableList() ?: mutableListOf()
            if (runAgent) {
                val prior = ArrayList<HistMsg>()
                oldMsgs.forEach { el ->
                    val o = el as? JsonObject ?: return@forEach
                    val rr = o["role"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if ((rr == "user" || rr == "assistant") && c.isNotBlank()) prior.add(HistMsg(rr, c))
                }
                val userMsg = buildJsonObject {
                    put("mid", newMid()); put("role", "user"); put("content", text)
                    put("ts", System.currentTimeMillis())
                }
                val outcome = runAgentText(
                    kind = "conversation",
                    title = title,
                    sessionKey = "chat-$localId",
                    prior = prior,
                    prompt = text,
                )
                if (!outcome.first) return SendResult(false, "ERROR: ${outcome.second}")
                val reply = outcome.second
                oldMsgs.add(userMsg)
                oldMsgs.add(buildJsonObject {
                    put("mid", newMid()); put("role", "assistant"); put("content", reply)
                    put("ts", System.currentTimeMillis()); put("proactive", true)
                })
                store.saveConversationDetailed(localId, title, JsonArray(oldMsgs), null, emptySet())
                var notifyText = ""
                if (notify) {
                    val nr = SystemNotify.send("Aaim · $title", reply.take(600))
                    notifyText = if (nr.ok) "；已发系统通知" else "；系统通知失败：${nr.error}"
                }
                return SendResult(true, "已在对话 #$localId「$title」中运行并回复：$reply$notifyText")
            }
            oldMsgs.add(buildJsonObject {
                put("mid", newMid()); put("role", r); put("content", text)
                put("ts", System.currentTimeMillis()); put("proactive", true)
            })
            store.saveConversationDetailed(localId, title, JsonArray(oldMsgs), null, emptySet())
            var notifyText = ""
            if (notify) {
                val nr = SystemNotify.send("Aaim · $title", text.take(600))
                notifyText = if (nr.ok) "；已发系统通知" else "；系统通知失败：${nr.error}"
            }
            return SendResult(true, "已发送到对话 #$localId「$title」$notifyText")
        }

        // ---- 渠道 / 自动化会话 ----
        val shortKey = Automation.sessionKeyOf(key.removePrefix("session:").removePrefix("channel:"))
        val meta = Automation.sessionMeta(shortKey)
        val kind = meta["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val target = meta["target"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val title = meta["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { shortKey }
        val channelTarget = when (kind) {
            "telegram" -> if (target.isNotBlank()) "telegram:$target" else ""
            "wechat" -> if (target.isNotBlank()) "wechat:$target" else ""
            else -> ""
        }
        val knownChannel = kind == "telegram" || kind == "wechat"
        if (!Automation.sessionExists(shortKey) && !knownChannel) {
            return SendResult(false, "ERROR: 找不到对话「$key」（可先用 conversationList 查看）")
        }
        if (runAgent) {
            if (knownChannel && target.isBlank()) return SendResult(false, "ERROR: 会话 $shortKey 缺少目标 chat id / wxid")
            val outcome = Automation.runText(
                kind = kind.ifBlank { "automation" }, title = title,
                sessionKey = shortKey, prompt = text, deliver = emptyList(), maxRetries = 0,
            )
            if (!outcome.ok) return SendResult(false, "ERROR: ${outcome.error.ifBlank { "运行失败" }}")
            val reply = outcome.text.ifBlank { "（空回复）" }
            val delivered = if (channelTarget.isNotBlank()) Channels.deliver(reply, listOf(channelTarget)) else emptyList()
            val deliverNote = when {
                channelTarget.isBlank() -> if (notify) {
                    val nr = SystemNotify.send("Aaim · $title", reply.take(600))
                    if (nr.ok) "；已发系统通知" else "；系统通知失败：${nr.error}"
                } else ""
                delivered.all { it["ok"]?.jsonPrimitive?.booleanOrNull == true } -> "；已通过 ${channelTarget.substringBefore(':')} 发出"
                else -> "；渠道发送失败：${delivered.toString().take(160)}"
            }
            return SendResult(true, "已在对话「$title」中运行并回复：$reply$deliverNote")
        }
        Automation.appendSessionMessage(shortKey, r, text)
        val delivered = if (channelTarget.isNotBlank() && r != "user") {
            Channels.deliver(text, listOf(channelTarget))
        } else emptyList()
        val deliverNote = when {
            channelTarget.isBlank() -> if (notify && r != "user") {
                val nr = SystemNotify.send("Aaim · $title", text.take(600))
                if (nr.ok) "；已发系统通知" else "；系统通知失败：${nr.error}"
            } else ""
            delivered.all { it["ok"]?.jsonPrimitive?.booleanOrNull == true } -> "；已通过 ${channelTarget.substringBefore(':')} 发出"
            else -> "；渠道发送失败：${delivered.toString().take(160)}"
        }
        return SendResult(true, "已发送到对话「$title」$deliverNote")
    }

    // ------------------------------------------------------------ 创建新对话

    /**
     * 创建新对话。kind=local 创建本机历史对话；kind=wechat/telegram 创建渠道会话（target 为 wxid / chat id）。
     */
    fun create(
        title: String = "",
        firstMessage: String = "",
        role: String = "assistant",
        kind: String = "local",
        target: String = "",
        notify: Boolean = false,
    ): SendResult {
        val store = storeRef ?: return SendResult(false, "ERROR: 对话服务还没就绪")
        val k = kind.trim().lowercase().ifBlank { "local" }
        val r = role.trim().lowercase().let { if (it == "user" || it == "assistant") it else "assistant" }
        val t = title.trim().take(40)
        if (k == "local") {
            val msgs = ArrayList<JsonElement>()
            if (firstMessage.isNotBlank()) {
                msgs.add(buildJsonObject {
                    put("mid", newMid()); put("role", r); put("content", firstMessage)
                    put("ts", System.currentTimeMillis()); put("proactive", true)
                })
            }
            val finalTitle = t.ifBlank { if (firstMessage.isNotBlank()) firstMessage.lineSequence().first().trim().take(30) else "新对话" }
            val id = store.saveConversation(null, finalTitle, JsonArray(msgs))
            var note = ""
            if (notify && firstMessage.isNotBlank() && r == "assistant") {
                val nr = SystemNotify.send("Aaim · $finalTitle", firstMessage.take(600))
                note = if (nr.ok) "；已发系统通知" else "；系统通知失败：${nr.error}"
            }
            return SendResult(
                true, "已创建对话 #$id「$finalTitle」$note",
                buildJsonObject { put("id", id.toString()); put("kind", "local"); put("title", finalTitle) },
            )
        }
        if (k == "wechat" || k == "telegram") {
            val tgt = target.trim()
            if (tgt.isBlank()) return SendResult(false, "ERROR: 创建 $k 会话必须提供 target（wxid 或 chat id）")
            val key = Automation.sessionKeyOf(if (k == "wechat") "wechat-$tgt" else "telegram-$tgt")
            val finalTitle = t.ifBlank { if (k == "wechat") "微信 $tgt" else "Telegram $tgt" }
            Automation.rememberSession(key, k, finalTitle, tgt)
            var note = ""
            if (firstMessage.isNotBlank()) {
                val sr = send(key, firstMessage, r, runAgent = false, notify = notify)
                if (!sr.ok) return sr
                note = "；" + sr.message
            }
            return SendResult(
                true, "已创建 ${if (k == "wechat") "微信" else "Telegram"} 会话 $key「$finalTitle」$note",
                buildJsonObject { put("id", key); put("kind", k); put("title", finalTitle); put("target", tgt) },
            )
        }
        return SendResult(false, "ERROR: kind 只能是 local / wechat / telegram")
    }

    // ------------------------------------------------------------ 本机对话里跑 Agent

    private fun runAgentText(
        kind: String,
        title: String,
        sessionKey: String,
        prior: List<HistMsg>,
        prompt: String,
    ): Pair<Boolean, String> {
        val tr = Transcripts.begin(kind, title, sessionKey)
        val started = System.currentTimeMillis()
        var errNotice = ""
        val collected = StringBuilder()
        var ok = false
        var lastErr = ""
        try {
            val cfg = Config.load()
            val agent = Agent(cfg)
            val hist = ArrayList<HistMsg>(prior)
            hist.add(HistMsg("user", prompt))
            val turn = Agent.Turn(System.nanoTime(), "conv-${sessionKey.take(40)}")
            var afterProto = false
            runBlocking {
                agent.runTurn(hist, emptyList(), turn, voice = false) { line ->
                    tr.feed(line)
                    val t = line.trim()
                    if (t.startsWith("{\"aim_")) {
                        afterProto = true
                        val o = runCatching { json.parseToJsonElement(t) as? JsonObject }.getOrNull()
                        val notice = o?.get("aim_notice") as? JsonObject
                        if (notice != null && notice["kind"]?.jsonPrimitive?.contentOrNull == "error") {
                            errNotice = notice["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        }
                        true
                    } else if (afterProto && t.isEmpty()) {
                        afterProto = false
                        true
                    } else {
                        afterProto = false
                        if (collected.length < 500_000) collected.append(line)
                        true
                    }
                }
            }
            val text = collected.toString().trim()
            if (errNotice.isNotBlank()) lastErr = errNotice.trim()
            else if (text.isBlank()) lastErr = "模型返回空回复"
            else {
                ok = true
                tr.finish("ok", summary = text.take(1000))
                return true to text
            }
        } catch (t: Throwable) {
            lastErr = t.message ?: t.javaClass.simpleName
        } finally {
            if (!ok) tr.finish("error", summary = lastErr.take(1000))
            AimLog.info("conversation.run", "kind" to kind, "title" to title, "ok" to ok, "ms" to (System.currentTimeMillis() - started))
        }
        return false to lastErr
    }
}
