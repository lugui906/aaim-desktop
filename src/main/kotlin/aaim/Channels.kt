package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/**
 * 消息通道：把 Aaim 接到聊天软件里，同时作为自动化结果的投递出口。
 *
 * 目前实现：
 *  - Telegram Bot（长轮询 getUpdates，支持 /new /status /jobs /help，回复走 sendMessage）
 *  - 微信：
 *      · 个人微信 Gewechat 协议服务（回调 POST /api/channels/wechat/inbound，发送走
 *        {api_base}/v2/api/message/postText + X-GEWE-TOKEN）
 *      · 通用微信桥接（任何本地机器人/wechaty/WeChatFerry HTTP 桥）：入站同上回调/自定义 JSON，
 *        出站 POST send_url（JSON {to, text} + 可选 X-Aaim-Secret）
 *      · 企业微信群机器人 webhook（仅投递，目标 "wecom"）
 *  - 通用 Webhook（POST JSON {text,title,source}，可接飞书/钉钉/QQ 机器人等中转）
 *  - 系统通知（目标 "system"，按平台适配 Linux/Windows/macOS）
 *
 * 配置保存在 ~/.aaim/channels.json（也可通过 /api/channels/config 修改）。
 */
object Channels {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val file = File(home, "channels.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    @Volatile private var config: JsonObject = loadConfig()
    @Volatile private var tgThread: Thread? = null
    @Volatile private var tgTokenRunning: String = ""
    @Volatile private var tgOffset: Long = 0L
    @Volatile private var tgLastError: String = ""
    @Volatile private var tgLastPollAt: Long = 0L
    private val tgSessionsFile = File(home, "automation/telegram-sessions.json")
    private val wcSessionsFile = File(home, "automation/wechat-sessions.json")
    private val wcSeenIds = Collections.synchronizedSet(LinkedHashSet<String>())

    private fun loadConfig(): JsonObject = runCatching {
        if (file.isFile) json.parseToJsonElement(file.readText()) as? JsonObject ?: JsonObject(emptyMap())
        else JsonObject(emptyMap())
    }.getOrDefault(JsonObject(emptyMap()))

    fun config(): JsonObject = config

    fun reload() {
        config = loadConfig()
        restartTelegram()
    }

    fun save(newConfig: JsonObject) {
        config = newConfig
        runCatching { file.writeText(json.encodeToString(JsonObject.serializer(), newConfig)) }
        restartTelegram()
    }

    private fun tg(): JsonObject? = config["telegram"]?.let { it as? JsonObject }
    private fun webhook(): JsonObject? = config["webhook"]?.let { it as? JsonObject }
    private fun wc(): JsonObject? = config["wechat"]?.let { it as? JsonObject }
    private fun wecom(): JsonObject? = config["wecom"]?.let { it as? JsonObject }
    private fun systemCfg(): JsonObject? = config["system"]?.let { it as? JsonObject }

    private fun tgEnabled(): Boolean =
        (tg()?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: false) &&
            !(tg()?.get("token")?.jsonPrimitive?.contentOrNull.orEmpty().isBlank())

    private fun wcEnabled(): Boolean =
        wc()?.get("enabled")?.jsonPrimitive?.booleanOrNull == true

    private fun wcStr(key: String): String =
        wc()?.get(key)?.jsonPrimitive?.contentOrNull.orEmpty().trim()

    private fun wcList(key: String): MutableList<String> {
        val el = wc()?.get(key) ?: return mutableListOf()
        return when (el) {
            is JsonArray -> el.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }
                .filter { it.isNotBlank() }.toMutableList()
            is JsonPrimitive -> el.contentOrNull.orEmpty().split(Regex("[,，\\s]+"))
                .filter { it.isNotBlank() }.toMutableList()
            else -> mutableListOf()
        }
    }

    // ------------------------------------------------------------ HTTP 小工具

    private fun httpJson(
        method: String, url: String, body: String?, timeoutMs: Int = 35_000,
        headers: Map<String, String> = emptyMap(),
    ): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text: String = runCatching { stream?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull().orEmpty()
            code to text
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 给自动化任务 delivery.mode=webhook 之类使用的通用 JSON POST。 */
    fun postJsonSimple(url: String, body: String, timeoutMs: Int = 20_000, headers: Map<String, String> = emptyMap()): Pair<Int, String> =
        httpJson("POST", url, body, timeoutMs, headers)

    private fun tgBase(): String =
        tg()?.get("api_base")?.jsonPrimitive?.contentOrNull?.trim()?.trimEnd('/')?.ifBlank { null }
            ?: "https://api.telegram.org"

    private fun tgApi(token: String, method: String, payload: JsonObject?, timeoutMs: Int = 35_000): JsonObject? {
        val url = "${tgBase()}/bot$token/$method"
        val (code, text) = httpJson("POST", url, payload?.toString(), timeoutMs)
        if (code !in 200..299) {
            tgLastError = "HTTP $code: ${text.take(200)}"
            return null
        }
        return runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    // ------------------------------------------------------------ Telegram

    fun start() {
        restartTelegram()
    }

    @Synchronized
    private fun restartTelegram() {
        val t = tg()
        val token = t?.get("token")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        val want = tgEnabled() && token.isNotBlank()
        if (!want) {
            tgTokenRunning = ""
            return
        }
        if (tgTokenRunning == token && tgThread?.isAlive == true) return
        tgTokenRunning = token
        tgLastError = ""
        tgOffset = 0L
        val th = Thread({ telegramLoop(token) }, "aaim-telegram").apply { isDaemon = true }
        tgThread = th
        th.start()
    }

    private fun chatIdOf(msg: JsonObject): String =
        ((msg["chat"] as? JsonObject)?.get("id"))?.let {
            it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
        } ?: ""

    private fun tgAllowed(chatId: String): Boolean {
        val t = tg() ?: return false
        val allowed = (t["allowed_chat_ids"] as? JsonArray)?.mapNotNull {
            it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
        }?.toMutableList() ?: mutableListOf()
        if (allowed.contains(chatId)) return true
        val autoPair = t["auto_pair"]?.jsonPrimitive?.booleanOrNull ?: true
        if (allowed.isEmpty() && autoPair) {
            // 首次私聊自动绑定，并落盘，后续只认这个 chat。
            val updated = JsonObject(t.toMutableMap() + mapOf(
                "allowed_chat_ids" to JsonArray(listOf(JsonPrimitive(chatId))),
                "default_chat" to JsonPrimitive(chatId),
            ))
            save(JsonObject(config.toMutableMap() + mapOf("telegram" to updated)))
            AimLog.info("channels.telegram.pair", "chat" to chatId)
            return true
        }
        return false
    }

    private fun tgSession(chatId: String): String {
        val map = runCatching {
            if (tgSessionsFile.isFile) json.parseToJsonElement(tgSessionsFile.readText()) as? JsonObject
            else null
        }.getOrNull() ?: JsonObject(emptyMap())
        return map[chatId]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "telegram-$chatId"
    }

    private fun resetTgSession(chatId: String) {
        val map = runCatching {
            if (tgSessionsFile.isFile) json.parseToJsonElement(tgSessionsFile.readText()) as? JsonObject
            else null
        }.getOrNull()?.toMutableMap() ?: mutableMapOf()
        map[chatId] = JsonPrimitive("telegram-$chatId-${System.currentTimeMillis()}")
        runCatching {
            tgSessionsFile.parentFile?.mkdirs()
            tgSessionsFile.writeText(JsonObject(map).toString())
        }
    }

    private fun telegramLoop(token: String) {
        while (tgEnabled() && tgTokenRunning == token) {
            try {
                val url = "${tgBase()}/bot$token/getUpdates?timeout=25&offset=$tgOffset"
                val (code, text) = httpJson("GET", url, null, timeoutMs = 40_000)
                tgLastPollAt = System.currentTimeMillis()
                if (code !in 200..299) {
                    tgLastError = "poll HTTP $code: ${text.take(200)}"
                    Thread.sleep(5_000)
                    continue
                }
                tgLastError = ""
                val root = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    ?: continue
                val updates = root["result"] as? JsonArray ?: JsonArray(emptyList())
                for (u in updates) {
                    val o = u as? JsonObject ?: continue
                    o["update_id"]?.jsonPrimitive?.longOrNull?.let { if (it >= tgOffset) tgOffset = it + 1 }
                    val msg = o["message"] as? JsonObject ?: continue
                    val chatId = chatIdOf(msg)
                    if (chatId.isBlank()) continue
                    if (!tgAllowed(chatId)) {
                        tgSendTo(token, chatId, "未授权：请先在 Aaim 的 channels 配置里把 chat id $chatId 加入 allowed_chat_ids。")
                        continue
                    }
                    val textIn = (msg["text"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
                    if (textIn.isBlank()) {
                        tgSendTo(token, chatId, "目前只支持文本消息。")
                        continue
                    }
                    handleTgMessage(token, chatId, textIn)
                }
            } catch (t: Throwable) {
                tgLastError = t.message ?: t.javaClass.simpleName
                runCatching { Thread.sleep(3_000) }
            }
        }
    }

    private fun handleTgMessage(token: String, chatId: String, text: String) {
        // 放入后台线程，避免阻塞轮询；同一 chat 用锁串行（简单互斥）。
        Thread({
            runCatching {
                val sk0 = tgSession(chatId)
                Automation.rememberSession(sk0, "telegram", "Telegram $chatId", chatId)
            }
            val reply: String = when {
                text == "/start" || text == "/help" -> buildString {
                    append("Aaim 已接入。直接发消息即可交给 Agent 处理；\n")
                    append("/new 开始新对话\n")
                    append("/status 查看状态\n")
                    append("/jobs 查看自动化任务")
                }
                text == "/new" -> {
                    resetTgSession(chatId)
                    "已开始新对话。"
                }
                text == "/status" -> buildString {
                    val c = Config.load()
                    append("模型：").append(c.model).append('\n')
                    append("自动化：").append(if (c.root["automation_enabled"]?.jsonPrimitive?.booleanOrNull != false) "开" else "关").append('\n')
                    append("心跳：").append(if (Heartbeat.enabled()) "开" else "关").append('\n')
                    append("任务数：").append(Automation.jobs().size)
                }
                text == "/jobs" -> Automation.jobListText()
                else -> {
                    val sk = tgSession(chatId)
                    val r = Automation.runText(
                        kind = "telegram",
                        title = "Telegram $chatId",
                        sessionKey = sk,
                        prompt = text,
                        deliver = emptyList(),
                    )
                    if (r.ok) r.text.ifBlank { "（完成，没有文本回复）" } else "执行失败：${r.error}"
                }
            }
            tgSendTo(token, chatId, reply)
        }, "aaim-telegram-msg").apply { isDaemon = true }.start()
    }

    private fun tgSendTo(token: String, chatId: String, text: String): Boolean {
        val chunks = splitText(text, 4000)
        var ok = true
        for (chunk in chunks) {
            val r = tgApi(token, "sendMessage", buildJsonObject {
                put("chat_id", chatId)
                put("text", chunk)
                put("disable_web_page_preview", true)
            }, 20_000)
            if (r?.get("ok")?.jsonPrimitive?.booleanOrNull != true) ok = false
        }
        return ok
    }

    private fun splitText(text: String, max: Int): List<String> {
        val t = text.ifBlank { "（空）" }
        if (t.length <= max) return listOf(t)
        val out = ArrayList<String>()
        var i = 0
        while (i < t.length) {
            val end = (i + max).coerceAtMost(t.length)
            out.add(t.substring(i, end))
            i = end
        }
        return out
    }

    // ------------------------------------------------------------ 微信（Gewechat / 通用桥接 / 企业微信）

    private fun unwrapStr(el: JsonElement?): String = when (el) {
        null, is JsonNull -> ""
        is JsonPrimitive -> el.contentOrNull ?: el.toString()
        is JsonObject -> unwrapStr(el["string"] ?: el["value"] ?: el["text"])
        else -> ""
    }

    private fun firstNonblank(vararg els: JsonElement?): String {
        for (el in els) {
            val s = unwrapStr(el).trim()
            if (s.isNotBlank()) return s
        }
        return ""
    }

    private fun readSessions(f: File): JsonObject = runCatching {
        if (f.isFile) json.parseToJsonElement(f.readText()) as? JsonObject else null
    }.getOrNull() ?: JsonObject(emptyMap())

    private fun writeSessions(f: File, map: Map<String, JsonElement>) {
        runCatching {
            f.parentFile?.mkdirs()
            f.writeText(JsonObject(map).toString())
        }
    }

    private fun wcSession(chatId: String): String {
        val map = readSessions(wcSessionsFile)
        return map[chatId]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "wechat-$chatId"
    }

    private fun resetWcSession(chatId: String) {
        val map = readSessions(wcSessionsFile).toMutableMap()
        map[chatId] = JsonPrimitive("wechat-$chatId-${System.currentTimeMillis()}")
        writeSessions(wcSessionsFile, map)
    }

    /** 发送微信文本消息（自动按模式选择 Gewechat 或通用桥接）。 */
    private fun wechatSendTo(toWxid: String, text: String): Pair<Boolean, String> {
        val w = wc() ?: return false to "微信通道未配置"
        if (!wcEnabled()) return false to "微信通道未启用"
        if (toWxid.isBlank()) return false to "微信目标 wxid 为空"
        val chunks = splitText(text, 1800)
        var lastErr = ""
        for (chunk in chunks) {
            val mode = wcStr("mode").lowercase()
            val sendUrl = wcStr("send_url")
            val useBridge = mode == "bridge" || (mode != "gewechat" && sendUrl.isNotBlank())
            if (useBridge) {
                if (sendUrl.isBlank()) return false to "微信 bridge 模式需要配置 send_url"
                val body = buildJsonObject {
                    put("to", toWxid)
                    put("wxid", toWxid)
                    put("text", chunk)
                    put("content", chunk)
                    put("source", "aaim")
                }
                val headers = HashMap<String, String>()
                val sec = wcStr("send_secret")
                if (sec.isNotBlank()) headers["X-Aaim-Secret"] = sec
                val (code, resp) = httpJson("POST", sendUrl, body.toString(), 25_000, headers)
                if (code !in 200..299) {
                    lastErr = "bridge HTTP $code ${resp.take(160)}"
                    return false to lastErr
                }
            } else {
                val base = wcStr("api_base").trimEnd('/')
                val token = wcStr("token")
                val appId = wcStr("app_id")
                if (base.isBlank() || token.isBlank() || appId.isBlank()) {
                    return false to "Gewechat 需要 api_base / token / app_id（或改用 bridge 并配置 send_url）"
                }
                val path = wcStr("send_path").ifBlank { "/v2/api/message/postText" }
                    .let { if (it.startsWith("/")) it else "/$it" }
                val body = buildJsonObject {
                    put("appId", appId)
                    put("toWxid", toWxid)
                    put("content", chunk)
                }
                val (code, resp) = httpJson(
                    "POST", base + path, body.toString(), 25_000,
                    mapOf("X-GEWE-TOKEN" to token),
                )
                if (code !in 200..299) {
                    lastErr = "Gewechat HTTP $code ${resp.take(160)}"
                    return false to lastErr
                }
                val obj = runCatching { json.parseToJsonElement(resp) as? JsonObject }.getOrNull()
                val ret = obj?.get("ret")?.jsonPrimitive?.intOrNull
                    ?: obj?.get("ret")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                if (ret != null && ret != 200) {
                    lastErr = "Gewechat ret=$ret ${obj?.get("msg")?.jsonPrimitive?.contentOrNull.orEmpty().take(120)}"
                    return false to lastErr
                }
            }
        }
        return true to lastErr
    }

    private fun wecomSend(text: String): Pair<Boolean, String> {
        val w = wecom() ?: return false to "企业微信未配置"
        if (w["enabled"]?.jsonPrimitive?.booleanOrNull != true) return false to "企业微信通道未启用"
        val url = w["webhook"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
        if (url.isBlank()) return false to "企业微信 webhook 未配置"
        for (chunk in splitText(text, 2000)) {
            val body = buildJsonObject {
                put("msgtype", "text")
                put("text", buildJsonObject { put("content", chunk) })
            }
            val (code, resp) = httpJson("POST", url, body.toString(), 20_000)
            if (code !in 200..299) return false to "wecom HTTP $code ${resp.take(140)}"
            val obj = runCatching { json.parseToJsonElement(resp) as? JsonObject }.getOrNull()
            val errcode = obj?.get("errcode")?.jsonPrimitive?.intOrNull
            if (errcode != null && errcode != 0) {
                return false to "wecom errcode=$errcode ${obj["errmsg"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            }
        }
        return true to ""
    }

    /**
     * 微信入站消息（由 /api/channels/wechat/inbound 调用）。
     * 兼容两种 JSON：
     *  - Gewechat 回调：{TypeName:"AddMsg", Data:{MsgType, FromUserName, ToUserName, Content, MsgId...}}
     *  - 通用桥接：{from/from_user/wxid, text/content/message, id/msg_id?}
     */
    fun handleWechatInbound(payload: JsonObject, secretGiven: String?): JsonObject {
        fun ignored(reason: String): JsonObject = buildJsonObject {
            put("ok", true); put("ignored", true); put("reason", reason)
        }
        val w = wc()
        if (w == null || !wcEnabled()) return buildJsonObject {
            put("ok", false); put("ignored", true); put("reason", "wechat channel disabled")
        }
        val need = wcStr("inbound_secret")
        if (need.isNotBlank() && secretGiven.orEmpty() != need) {
            return buildJsonObject { put("ok", false); put("error", "invalid secret") }
        }

        var from = ""
        var text = ""
        var msgId = ""
        val typeName = payload["TypeName"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val data = payload["Data"] as? JsonObject
        if (data != null && (typeName == "AddMsg" || data.containsKey("FromUserName"))) {
            val fromRaw = unwrapStr(data["FromUserName"]).trim()
            val toRaw = unwrapStr(data["ToUserName"]).trim()
            val selfWxid = wcStr("self_wxid")
            if (selfWxid.isNotBlank() && fromRaw == selfWxid) return ignored("self message")
            if (fromRaw.isNotBlank() && fromRaw == toRaw) return ignored("system/self")
            val msgType = unwrapStr(data["MsgType"]).ifBlank {
                data["MsgType"]?.jsonPrimitive?.intOrNull?.toString().orEmpty()
            }
            if (msgType.isNotBlank() && msgType != "1") return ignored("non-text msgType=$msgType")
            from = fromRaw
            text = unwrapStr(data["Content"]).trim()
            msgId = firstNonblank(data["MsgId"], data["NewMsgId"])
            if (from.endsWith("@chatroom")) {
                // 群消息正文形如 "wxid_sender:\n真实内容"
                val nl = text.indexOf('\n')
                if (nl in 1 until 80) {
                    val head = text.substring(0, nl).trim().removeSuffix(":")
                    if (head.startsWith("wxid_")) text = text.substring(nl + 1).trim()
                }
            }
        } else {
            from = firstNonblank(
                payload["from"], payload["from_user"], payload["fromUser"], payload["wxid"],
                payload["sender"], payload["contact"], payload["from_wxid"],
            )
            text = firstNonblank(payload["text"], payload["content"], payload["message"], payload["msg"], payload["Content"])
            msgId = firstNonblank(payload["id"], payload["msg_id"], payload["msgId"], payload["MsgId"])
            val alt = firstNonblank(payload["chat_id"], payload["room"], payload["to"])
            if (from.isBlank() && alt.isNotBlank()) from = alt
        }
        if (from.isBlank() || text.isBlank()) return ignored("empty message")
        val isGroup = from.endsWith("@chatroom")
        if (isGroup && w["allow_groups"]?.jsonPrimitive?.booleanOrNull != true) return ignored("group message")

        // 去重（Gewechat 回调会重试）
        if (msgId.isNotBlank()) {
            synchronized(wcSeenIds) {
                if (!wcSeenIds.add(msgId)) return ignored("duplicate")
                if (wcSeenIds.size > 2000) {
                    val iter = wcSeenIds.iterator()
                    repeat(wcSeenIds.size - 2000) { if (iter.hasNext()) { iter.next(); iter.remove() } }
                }
            }
        }

        // 白名单 / 首次自动绑定
        val allowed = wcList("allowed_wxids")
        if (from !in allowed) {
            val autoPair = w["auto_pair"]?.jsonPrimitive?.booleanOrNull ?: true
            if (allowed.isEmpty() && autoPair) {
                val updated = JsonObject((wc() ?: JsonObject(emptyMap())).toMutableMap() + mapOf(
                    "allowed_wxids" to JsonArray(allowed.map { JsonPrimitive(it) } + JsonPrimitive(from)),
                    "default_wxid" to JsonPrimitive(wcStr("default_wxid").ifBlank { from }),
                ))
                update(buildJsonObject { put("wechat", updated) })
                AimLog.info("channels.wechat.pair", "wxid" to from)
            } else {
                AimLog.warn("channels.wechat.blocked", "wxid" to from)
                return ignored("not allowed")
            }
        }

        Thread({ handleWechatMessage(from, text) }, "aaim-wechat-msg").apply { isDaemon = true }.start()
        return buildJsonObject { put("ok", true); put("queued", true); put("from", from) }
    }

    private fun handleWechatMessage(from: String, text: String) {
        val reply: String = when {
            text == "/start" || text == "/help" -> buildString {
                append("Aaim 微信通道已接入。直接发消息即可交给 Agent 处理；\n")
                append("/new 开始新对话\n")
                append("/status 查看状态\n")
                append("/jobs 查看自动化任务")
            }
            text == "/new" -> {
                resetWcSession(from)
                "已开始新对话。"
            }
            text == "/status" -> buildString {
                val c = Config.load()
                append("模型：").append(c.model).append('\n')
                append("自动化：").append(if (c.root["automation_enabled"]?.jsonPrimitive?.booleanOrNull != false) "开" else "关").append('\n')
                append("心跳：").append(if (Heartbeat.enabled()) "开" else "关").append('\n')
                append("任务数：").append(Automation.jobs().size)
            }
            text == "/jobs" -> Automation.jobListText()
            else -> {
                val sk = wcSession(from)
                Automation.rememberSession(sk, "wechat", "微信 $from", from)
                val r = Automation.runText(
                    kind = "wechat",
                    title = "微信 $from",
                    sessionKey = sk,
                    prompt = text,
                    deliver = emptyList(),
                )
                if (r.ok) r.text.ifBlank { "（完成，没有文本回复）" } else "执行失败：${r.error}"
            }
        }
        val (ok, err) = wechatSendTo(from, reply)
        if (!ok) AimLog.warn("channels.wechat.reply.fail", "to" to from, "err" to err)
    }

    // ------------------------------------------------------------ 投递

    /** 默认投递目标：Telegram / 微信 / 企业微信 / Webhook / 系统通知。 */
    fun defaultTargets(): List<String> {
        val out = ArrayList<String>()
        val t = tg()
        if (t != null && tgEnabled()) {
            val def = t["default_chat"]?.let {
                it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
            } ?: (t["allowed_chat_ids"] as? JsonArray)?.firstOrNull()?.let {
                it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
            }
            if (!def.isNullOrBlank()) out.add("telegram:$def")
        }
        if (wcEnabled()) {
            val def = wcStr("default_wxid").ifBlank { wcList("allowed_wxids").firstOrNull().orEmpty() }
            if (def.isNotBlank()) out.add("wechat:$def")
            else {
                val ready = wcStr("send_url").isNotBlank() ||
                    (wcStr("api_base").isNotBlank() && wcStr("token").isNotBlank() && wcStr("app_id").isNotBlank())
                if (ready) out.add("wechat")
            }
        }
        if (wecom()?.get("enabled")?.jsonPrimitive?.booleanOrNull == true &&
            !(wecom()?.get("webhook")?.jsonPrimitive?.contentOrNull.orEmpty().isBlank())
        ) out.add("wecom")
        if (webhook()?.get("enabled")?.jsonPrimitive?.booleanOrNull == true &&
            !(webhook()?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty().isBlank())
        ) out.add("webhook")
        // 系统通知默认开启（channels.json 里 system.enabled=false 可关）
        if (systemCfg()?.get("enabled")?.jsonPrimitive?.booleanOrNull != false) out.add("system")
        return out
    }

    /** targets 形如 ["telegram", "telegram:12345", "webhook"]；返回每条投递结果。 */
    fun deliver(text: String, targets: List<String>): List<JsonObject> {
        val list = if (targets.isEmpty()) defaultTargets() else targets
        val out = ArrayList<JsonObject>()
        if (text.isBlank() || list.isEmpty()) return out
        for (tgt in list) {
            val raw = tgt.trim()
            if (raw.isEmpty()) continue
            val kind = raw.substringBefore(':')
            val arg = raw.substringAfter(':', "")
            val (ok, err) = when (kind) {
                "telegram", "tg" -> {
                    val t = tg()
                    val token = t?.get("token")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    val chat = arg.ifBlank {
                        t?.get("default_chat")?.let {
                            it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
                        }.orEmpty()
                    }.ifBlank {
                        (t?.get("allowed_chat_ids") as? JsonArray)?.firstOrNull()?.let {
                            it.jsonPrimitive.contentOrNull ?: it.jsonPrimitive.longOrNull?.toString()
                        }.orEmpty()
                    }
                    if (token.isBlank()) false to "telegram token 未配置"
                    else if (chat.isBlank()) false to "telegram chat id 未配置"
                    else tgSendTo(token, chat, text) to (if (tgLastError.isNotBlank()) tgLastError else "")
                }
                "webhook" -> {
                    val w = webhook()
                    val url = w?.get("url")?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                    if (url.isBlank()) false to "webhook url 未配置"
                    else {
                        val body = buildJsonObject {
                            put("source", "aaim")
                            put("text", text)
                            w?.get("secret")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                ?.let { put("secret", it) }
                        }
                        val (code, resp) = httpJson("POST", url, body.toString(), 20_000)
                        (code in 200..299) to (if (code in 200..299) "" else "HTTP $code ${resp.take(120)}")
                    }
                }
                "wechat", "wx" -> {
                    val to = arg.ifBlank {
                        wcStr("default_wxid").ifBlank { wcList("allowed_wxids").firstOrNull().orEmpty() }
                    }
                    when {
                        !wcEnabled() -> false to "微信通道未启用"
                        to.isBlank() -> false to "微信默认 wxid 未配置"
                        else -> wechatSendTo(to, text)
                    }
                }
                "wecom" -> wecomSend(text)
                "system", "notify", "notification" -> {
                    var title = "Aaim"
                    var body = text
                    if (text.startsWith("【")) {
                        val end = text.indexOf('】')
                        if (end in 1..40) {
                            title = text.substring(1, end)
                            body = text.substring(end + 1).trim().ifBlank { text }
                        }
                    }
                    val nr = SystemNotify.send(title, body)
                    nr.ok to nr.error
                }
                else -> false to "未知投递目标：$raw"
            }
            out.add(buildJsonObject {
                put("target", raw); put("ok", ok); if (!ok) put("error", err)
            })
        }
        return out
    }

    // ------------------------------------------------------------ 状态 / 配置

    fun status(): JsonObject = buildJsonObject {
        put("config", config)
        put("telegram_running", tgThread?.isAlive == true)
        put("telegram_last_poll", tgLastPollAt)
        put("telegram_error", tgLastError)
        put("default_targets", JsonArray(defaultTargets().map { JsonPrimitive(it) }))
    }

    /** 合并式更新配置：顶层键覆盖，telegram/webhook/wechat/wecom/system 内部也合并。 */
    fun update(patch: JsonObject): JsonObject {
        val merged = config.toMutableMap()
        val nested = setOf("telegram", "webhook", "wechat", "wecom", "system")
        for ((k, v) in patch) {
            if (k in nested && v is JsonObject && merged[k] is JsonObject) {
                val cur = (merged[k] as JsonObject).toMutableMap()
                v.forEach { (kk, vv) -> cur[kk] = vv }
                merged[k] = JsonObject(cur)
            } else merged[k] = v
        }
        val next = JsonObject(merged)
        save(next)
        return next
    }
}
