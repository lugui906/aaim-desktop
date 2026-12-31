package aaim

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 常驻自动化执行器：不依赖浏览器窗口，后端直接跑 Agent 回合。
 *
 * 能力：
 *  - 持久化任务：复用 Store 的 schedule.json（/api/schedule 里已有的日程/唤醒都在这里）
 *  - 运行历史：~/.aaim/automation/runs.jsonl（每次运行追加一行，含状态/耗时/尝试次数/投递结果）
 *  - 失败重试：按任务的 max_retries（默认 1 次）重试
 *  - 投递：任务 deliver 指定 telegram / webhook 等，由 Channels 发送
 *  - 会话连续：同一任务/会话键的历史保存到 ~/.aaim/automation/sessions/<key>.json
 *  - 每次运行都写 transcript（Transcripts），可被 transcriptSearch 搜索
 *  - 心跳：Heartbeat 定时触发 Agent 回合，HEARTBEAT_OK 静默
 */
object Automation {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val root = File(home, "automation").apply { mkdirs() }
    private val runsFile = File(root, "runs.jsonl")
    private val sessionsDir = File(root, "sessions").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile private var storeRef: Store? = null
    @Volatile private var started = false
    private val runningJobs = ConcurrentHashMap.newKeySet<Long>()
    private val activeExecutions = AtomicInteger(0)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aaim-automation").apply { isDaemon = true }
    }

    data class RunOutcome(
        val ok: Boolean,
        val text: String,
        val error: String = "",
        val silent: Boolean = false,
        val transcriptId: String = "",
        val attempts: Int = 1,
        val ms: Long = 0,
        val delivered: List<JsonObject> = emptyList(),
        val status: String = "ok",
        val outcome: String = "",
        val completionStatus: String = "succeeded",
        val deliverySuppressedReason: String = "",
        val nextCheckSec: Long? = null,
    )

    /** Main 启动时调用：注入 Store（心跳任务由 Scheduler 统一调度，不再需要独立线程）。 */
    fun start(store: Store) {
        storeRef = store
        started = true
    }

    fun jobs(): JsonArray = storeRef?.schedule() ?: JsonArray(emptyList())

    fun enabled(): Boolean {
        val cfg = storeRef?.let { runCatching { Config.load() }.getOrNull() } ?: return false
        return cfg.root["automation_enabled"]?.jsonPrimitive?.booleanOrNull ?: true
    }

    /** 定时任务是否由后端直接执行（automation_enabled && automation_headless）。关掉则退回旧行为：投进 Lan 收件箱由界面执行。 */
    fun headless(): Boolean {
        if (!enabled()) return false
        val cfg = runCatching { Config.load() }.getOrNull() ?: return true
        return cfg.root["automation_headless"]?.jsonPrimitive?.booleanOrNull ?: true
    }

    // ------------------------------------------------------------ OpenClaw 风格任务字段 / 策略

    fun store(): Store? = storeRef

    fun busy(): Boolean = activeExecutions.get() > 0 || runningJobs.isNotEmpty()

    /** 任务是否启用（on/缺省视为启用；done/disabled/paused 不触发）。 */
    fun isActiveJob(job: JsonObject): Boolean {
        val st = job["status"]?.jsonPrimitive?.contentOrNull ?: return true
        return st == "on" || st == "active" || st == "enabled" || st.isBlank()
    }

    fun payloadMessage(job: JsonObject): String {
        val m = job["task_prompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (m.isNotBlank()) return m
        return (job["payload"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    }

    fun skipIfScratchEmpty(job: JsonObject): Boolean =
        (job["payload"] as? JsonObject)?.get("skipIfScratchEmpty")?.jsonPrimitive?.booleanOrNull
            ?: job["skip_if_scratch_empty"]?.jsonPrimitive?.booleanOrNull ?: false

    /** 任务私有 scratch：缺失/null 返回 null（仍然运行）；显式空白返回 ""（skipIfScratchEmpty 会跳过）。 */
    fun scratchOf(job: JsonObject): String? {
        if (!job.containsKey("scratch")) return null
        val el = job["scratch"] ?: return null
        if (el is JsonNull) return null
        return el.jsonPrimitive?.contentOrNull
    }

    fun scratchRevision(job: JsonObject): Long =
        job["scratchRevision"]?.jsonPrimitive?.longOrNull ?: 0L

    fun activeHours(job: JsonObject): JsonObject? =
        ((job["policies"] as? JsonObject)?.get("activeHours") as? JsonObject)
            ?: (job["activeHours"] as? JsonObject)
            ?: (job["active_hours"] as? JsonObject)

    fun idleOnly(job: JsonObject): Boolean =
        (job["policies"] as? JsonObject)?.get("idleOnly")?.jsonPrimitive?.booleanOrNull
            ?: job["idleOnly"]?.jsonPrimitive?.booleanOrNull ?: false

    fun pacingRaw(job: JsonObject): JsonObject? =
        ((job["policies"] as? JsonObject)?.get("pacing") as? JsonObject)
            ?: (job["pacing"] as? JsonObject)

    fun pacingSec(job: JsonObject): Pair<Long?, Long?>? {
        val p = pacingRaw(job) ?: return null
        fun dur(el: JsonElement?): Long? {
            val t = el?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (t.isBlank()) return null
            return Scheduler.parseDurationSec(t).takeIf { it > 0 }
        }
        val minS = dur(p["min"])
        val maxS = dur(p["max"])
        if (minS == null && maxS == null) return null
        return minS to maxS
    }

    fun deliveryMode(job: JsonObject): String =
        ((job["delivery"] as? JsonObject)?.get("mode")?.jsonPrimitive?.contentOrNull ?: "")
            .trim().lowercase().takeIf { it.isNotBlank() } ?: "announce"

    fun deliveryUrl(job: JsonObject): String {
        val d = job["delivery"] as? JsonObject
        return d?.get("url")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            ?: d?.get("webhook")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            ?: job["webhook_url"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
    }

    fun deliverTargets(job: JsonObject): List<String> {
        val mode = deliveryMode(job)
        if (mode == "none" || mode == "webhook") return emptyList()
        val d = job["delivery"] as? JsonObject
        if (d != null && d.containsKey("targets")) return parseDeliver(d["targets"])
        if (job.containsKey("deliver")) return parseDeliver(job["deliver"])
        return Channels.defaultTargets()
    }

    /** activeHours：start 包含、end 不包含；支持跨夜、时区、end=24:00；start==end 为空窗口（永不运行）。 */
    fun inActiveHours(job: JsonObject, nowMs: Long = System.currentTimeMillis()): Boolean {
        val ah = activeHours(job) ?: return true
        val start = ah["start"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val end = ah["end"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (start.isBlank() || end.isBlank()) return true
        fun toMin(t: String): Int? {
            if (t == "24:00") return 1440
            val m = Regex("^([01]?[0-9]|2[0-3]):([0-5][0-9])$").find(t) ?: return null
            return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
        }
        val sMin = toMin(start) ?: return true
        val eMin = toMin(end) ?: return true
        if (sMin == eMin) return false
        val tzName = ah["timezone"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val zone = when {
            tzName.isBlank() || tzName.equals("user", true) || tzName.equals("local", true) ->
                java.time.ZoneId.systemDefault()
            else -> runCatching { java.time.ZoneId.of(tzName) }.getOrDefault(java.time.ZoneId.systemDefault())
        }
        val zdt = java.time.Instant.ofEpochMilli(nowMs).atZone(zone)
        val cur = zdt.hour * 60 + zdt.minute
        return if (sMin < eMin) cur in sMin until eMin else (cur >= sMin || cur < eMin)
    }

    /** OpenClaw skipIfScratchEmpty：仅空白/注释/标题/代码围栏/空清单占位符时算显式空。 */
    fun scratchContentEmpty(content: String): Boolean {
        for (raw in content.lines()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            if (l.startsWith("#")) continue
            if (l.startsWith("//") || l.startsWith("<!--") || l.startsWith("-->")) continue
            if (l.startsWith("```") || l.startsWith("~~~")) continue
            if (l.equals("tasks:", ignoreCase = true) || l.equals("todo:", ignoreCase = true)) continue
            if (Regex("^[-*+]\\s*\\[[ xX]?\\]\\s*$").matches(l)) continue
            if (Regex("^[-*+]\\s*$").matches(l)) continue
            if (Regex("^\\d+[.)]\\s*$").matches(l)) continue
            return false
        }
        return true
    }

    fun isScratchExplicitlyEmpty(job: JsonObject): Boolean {
        if (!job.containsKey("scratch")) return false
        val el = job["scratch"] ?: return false
        if (el is JsonNull) return false
        return scratchContentEmpty(el.jsonPrimitive.contentOrNull ?: return false)
    }

    /**
     * 静默 token 处理（OpenClaw）：整个回复只有 NO_REPLY / HEARTBEAT_OK（或旧 silent_token）→ 静默；
     * 告警边缘带 HEARTBEAT_OK/NO_REPLY 时只去掉 token，不压平换行和缩进。
     */
    fun stripSilenceTokens(raw: String, legacyToken: String? = null): Pair<Boolean, String> {
        val tokens = LinkedHashSet<String>()
        if (!legacyToken.isNullOrBlank()) tokens.add(legacyToken.trim())
        tokens.add("HEARTBEAT_OK")
        tokens.add("NO_REPLY")
        // 防止模型把任务状态标记（或变形如 AAIM-TASK-DOWN）当成心跳公告发给用户。
        tokens.add("AIM_TASK_DONE")
        tokens.add("AIM_TASK_PENDING")
        tokens.add("AAIM-TASK-DOWN")
        val t = raw.trim()
        if (tokens.any { it.equals(t, ignoreCase = true) }) return true to ""
        var out = raw
        val alt = tokens.joinToString("|") { Regex.escape(it) }
        out = out.replace(Regex("(?i)^[ \\t]*(?:$alt)[ \\t]*(?:\\r?\\n)+"), "")
        out = out.replace(Regex("(?i)(?:\\r?\\n)+[ \\t]*(?:$alt)[ \\t]*$"), "")
        out = out.replace(Regex("(?i)^[ \\t]*(?:$alt)[ \\t]*[:：]?[ \\t]+"), "")
        out = out.replace(Regex("(?i)[ \\t]+(?:$alt)[ \\t]*$"), "")
        out = out.replace(Regex("(?im)^[ \\t]*A+IM[-_ ]?TASK[-_ ]?(?:DONE|PENDING|DOWN|UP)\\b[^\\n]*\\n?"), "")
        if (out.trim().isEmpty()) return true to ""
        if (tokens.any { it.equals(out.trim(), ignoreCase = true) }) return true to ""
        return false to out.trimEnd()
    }

    // ------------------------------------------------------------ 执行一个 Agent 回合

    /**
     * 直接在后端跑一个 Agent 回合（不经过浏览器）。
     * 会自动保存会话历史、写 transcript、记录运行历史，并按需投递结果。
     * ctx 非空时表示这是一个自动化/心跳任务运行：支持 OpenClaw 的 NO_REPLY/HEARTBEAT_OK 静默、
     * record_result 结果、delivery 抑制等语义。
     */
    fun execute(
        kind: String,
        title: String,
        sessionKey: String,
        prompt: String,
        deliver: List<String> = emptyList(),
        maxRetries: Int = 0,
        silentToken: String? = null,
        extra: JsonObject = JsonObject(emptyMap()),
        ctx: AutomationContext.Ctx? = null,
    ): RunOutcome {
        val startedAt = System.currentTimeMillis()
        activeExecutions.incrementAndGet()
        val tr = Transcripts.begin(kind, title, sessionKey)
        if (ctx != null) ctx.runId = tr.id
        val safeKey = safeSessionName(sessionKey)
        val prior = loadSession(safeKey)
        val total = 1 + maxRetries.coerceIn(0, 5)
        var attempts = 0
        var answer = ""
        var lastErr = ""
        var silent = false
        var ok = false
        var balanceBlocked = false
        var deliverySuppressedReason = ""
        val delivered = ArrayList<JsonObject>()

        try {
            while (attempts < total && !ok) {
                attempts++
                var errNotice = ""
                try {
                    val cfg = Config.load()
                    val agent = Agent(cfg)
                    val hist = ArrayList<HistMsg>(prior)
                    hist.add(HistMsg("user", prompt))
                    val turn = Agent.Turn(System.nanoTime(), "auto-$safeKey")
                    if (ctx != null) AutomationContext.register(turn.id, ctx)
                    val collected = StringBuilder()
                    var afterProto = false
                    try {
                        runBlocking {
                            agent.runTurn(hist, emptyList(), turn, voice = false) { line ->
                                tr.feed(line)
                                val t = line.trim()
                                if (t.startsWith("{\"aim_")) {
                                    afterProto = true
                                    val o = runCatching { json.parseToJsonElement(t) as? JsonObject }.getOrNull()
                                    val notice = o?.get("aim_notice") as? JsonObject
                                    if (notice != null) {
                                        val nk = notice["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        val nt = notice["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                                        if (nk == "error") {
                                            errNotice = nt
                                        } else if (nt.contains("停止线") || nt.contains("账户可用余额")) {
                                            // 余额停止线拦截：这是主动保护，不是错误，也不应重试。
                                            errNotice = nt
                                            balanceBlocked = true
                                        }
                                    }
                                    true
                                } else {
                                    if (afterProto && t.isEmpty()) {
                                        afterProto = false
                                        true
                                    } else {
                                        afterProto = false
                                        if (collected.length < 800_000) collected.append(line)
                                        true
                                    }
                                }
                            }
                        }
                    } finally {
                        if (ctx != null) AutomationContext.unregister(turn.id)
                    }
                    val text = collected.toString().trim()
                    if (errNotice.isNotBlank()) {
                        lastErr = errNotice.trim()
                        ok = false
                    } else if (text.isBlank()) {
                        lastErr = "模型返回空回复"
                        ok = false
                    } else {
                        answer = text
                        ok = true
                    }
                } catch (t: Throwable) {
                    lastErr = t.message ?: t.javaClass.simpleName
                    ok = false
                }
                if (balanceBlocked) break
                if (!ok && attempts < total) runCatching { Thread.sleep(2000) }
            }

            if (ok) {
                val outcomeName = ctx?.outcome
                val legacy = silentToken?.takeIf { it.isNotBlank() }
                if (ctx != null || legacy != null) {
                    val (tokenSilent, visible) = stripSilenceTokens(answer, legacy)
                    if (tokenSilent) {
                        silent = true
                        answer = ""
                        deliverySuppressedReason = "silent"
                    } else {
                        answer = visible
                        if (outcomeName == "no_change") deliverySuppressedReason = "no_change"
                    }
                }
                saveSession(safeKey, prior, prompt, if (silent) "NO_REPLY" else answer)
                if (!silent && answer.isNotBlank()) {
                    if (deliverySuppressedReason == "no_change") {
                        // record_result(no_change) 抑制自动投递
                    } else if (deliver.isNotEmpty()) {
                        val body = if (title.isBlank()) answer else "【$title】\n$answer"
                        delivered.addAll(Channels.deliver(body, deliver))
                    } else {
                        deliverySuppressedReason = "no_targets"
                    }
                }
            }
        } finally {
            activeExecutions.decrementAndGet()
            val endAt = System.currentTimeMillis()
            val status = when {
                balanceBlocked -> "skipped"
                !ok -> "error"
                silent -> "silent"
                else -> "ok"
            }
            val completion = when {
                balanceBlocked -> "skipped"
                ok -> "succeeded"
                else -> "failed"
            }
            val outcomeName = ctx?.outcome ?: ""
            val outcomeSummary = ctx?.outcomeSummary ?: ""
            val fullSummary = when {
                silent -> "NO_REPLY"
                !ok -> lastErr
                outcomeName in setOf("progress", "done", "blocked", "needs_attention") && outcomeSummary.isNotBlank() -> outcomeSummary
                else -> answer
            }
            val summary = fullSummary.take(4000)
            tr.finish(status, summary = summary, extra = buildJsonObject {
                extra.forEach { (k, v) -> put(k, v) }
                put("attempts", attempts)
                put("silent", silent)
                put("completionStatus", completion)
                if (outcomeName.isNotBlank()) put("outcome", outcomeName)
            })
            val record = buildJsonObject {
                put("runId", tr.id)
                put("jobId", extra["jobId"] ?: JsonPrimitive(""))
                put("kind", kind)
                put("title", title)
                put("session", sessionKey)
                put("ts", startedAt)
                put("time", tsFmt.format(Date(startedAt)))
                put("ms", endAt - startedAt)
                put("status", status)
                put("completionStatus", completion)
                put("attempts", attempts)
                put("answer", answer.take(200_000))
                put("summary", fullSummary.take(200_000))
                put("error", lastErr.take(4000))
                put("silent", silent)
                if (outcomeName.isNotBlank()) {
                    put("outcome", outcomeName)
                    put("outcomeSummary", outcomeSummary.take(200_000))
                }
                if (deliverySuppressedReason.isNotBlank()) put("deliverySuppressedReason", deliverySuppressedReason)
                put("transcript", tr.id)
                put("delivered", JsonArray(delivered))
                extra.forEach { (k, v) -> if (k != "jobId") put(k, v) }
            }
            synchronized(runsFile) { runCatching { runsFile.appendText(record.toString() + "\n") } }
            AimLog.info(
                "automation.run",
                "kind" to kind, "title" to title, "status" to status,
                "ms" to (endAt - startedAt), "attempts" to attempts,
                "outcome" to outcomeName, "suppressed" to deliverySuppressedReason,
            )
        }
        return RunOutcome(
            ok = ok, text = if (silent) "" else answer, error = if (ok) "" else lastErr,
            silent = silent, transcriptId = tr.id, attempts = attempts,
            ms = System.currentTimeMillis() - startedAt, delivered = delivered,
            status = if (!ok) "error" else if (silent) "silent" else "ok",
            outcome = ctx?.outcome ?: "",
            completionStatus = if (ok) "succeeded" else "failed",
            deliverySuppressedReason = deliverySuppressedReason,
            nextCheckSec = ctx?.nextCheckSec,
        )
    }

    /** 同步执行一段文本（给 Telegram / 微信等消息通道用），返回结果。 */
    fun runText(
        kind: String,
        title: String,
        sessionKey: String,
        prompt: String,
        deliver: List<String> = emptyList(),
        maxRetries: Int = 0,
    ): RunOutcome = execute(kind, title, sessionKey, prompt, deliver, maxRetries)

    // ------------------------------------------------------------ 任务调度执行

    /** Scheduler 触发任务时调用：异步执行，每个任务同一时刻只跑一份。 */
    fun enqueue(store: Store, id: Long, label: String = "") {
        if (!enabled()) {
            AimLog.warn("automation.disabled", "id" to id)
            return
        }
        val o = store.schedule().firstOrNull {
            it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id
        }?.jsonObject ?: return
        if (!runningJobs.add(id)) {
            AimLog.info("automation.skip.running", "id" to id)
            return
        }
        executor.submit {
            try {
                runJob(store, o, label)
            } catch (t: Throwable) {
                AimLog.error("automation.job.fail", "id" to id, "err" to t.message)
            } finally {
                runningJobs.remove(id)
            }
        }
    }

    private fun isHeartbeatJob(job: JsonObject): Boolean =
        job["source"]?.jsonPrimitive?.contentOrNull == "heartbeat" ||
            job["kind"]?.jsonPrimitive?.contentOrNull == "heartbeat" ||
            job["heartbeat"]?.jsonPrimitive?.booleanOrNull == true

    private fun updateJobAfterRun(
        store: Store, id: Long, label: String, lastRun: JsonObject, pacingNextMs: Long?,
    ) {
        store.updateSchedule(id) { cur ->
            val m = cur.toMutableMap()
            m["lastRun"] = lastRun
            val oc = lastRun["outcome"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val os = lastRun["outcomeSummary"]?.jsonPrimitive?.contentOrNull.orEmpty()
            // 有意义的结果（progress/done/blocked/needs_attention）带入下次提示词；no_change 不覆盖
            if (oc in setOf("progress", "done", "blocked", "needs_attention") && os.isNotBlank()) {
                m["lastOutcome"] = buildJsonObject {
                    put("outcome", oc)
                    put("summary", os)
                    put("ts", System.currentTimeMillis())
                    put("runId", lastRun["transcript"] ?: JsonPrimitive(""))
                }
            }
            if (pacingNextMs != null) m["pacingNextMs"] = JsonPrimitive(pacingNextMs)
            else m.remove("pacingNextMs")
            val okRun = lastRun["ok"]?.jsonPrimitive?.booleanOrNull == true
            m["result"] = JsonPrimitive((label.ifBlank { "已运行" }) + (if (okRun) " ✓" else " ✗"))
            JsonObject(m)
        }
    }

    private fun recordScratchEmptyRun(store: Store, id: Long, job: JsonObject, label: String, kind: String, title: String, session: String) {
        val now = System.currentTimeMillis()
        val runId = "skip-" + now.toString(36) + "-" + (1000..9999).random()
        val summary = "Automation scratch is explicitly empty"
        val rec = buildJsonObject {
            put("runId", runId)
            put("jobId", JsonPrimitive(id))
            put("kind", kind)
            put("title", title)
            put("session", session)
            put("ts", now); put("time", tsFmt.format(Date(now))); put("ms", 0)
            put("status", "ok"); put("completionStatus", "succeeded"); put("skippedModel", true)
            put("attempts", 0); put("answer", ""); put("summary", summary); put("error", "")
            put("silent", true); put("outcome", ""); put("outcomeSummary", "")
            put("deliverySuppressedReason", "scratch_empty")
            put("transcript", ""); put("delivered", JsonArray(emptyList()))
            job["source"]?.let { put("source", it) }
        }
        synchronized(runsFile) { runCatching { runsFile.appendText(rec.toString() + "\n") } }
        val lastRun = buildJsonObject {
            put("ts", now); put("time", tsFmt.format(Date(now))); put("status", "ok")
            put("completionStatus", "succeeded"); put("ok", true); put("silent", true)
            put("skippedModel", true); put("attempts", 0); put("ms", 0L)
            put("summary", summary); put("transcript", "")
            put("deliverySuppressedReason", "scratch_empty")
        }
        updateJobAfterRun(store, id, label, lastRun, null)
        AimLog.info("automation.skip.scratch_empty", "id" to id, "title" to title)
    }

    private fun runJob(store: Store, job: JsonObject, label: String) {
        val id = job["id"]?.jsonPrimitive?.longOrNull ?: 0L
        val title = job["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().ifBlank { "自动化任务" }
        val heartbeat = isHeartbeatJob(job)
        val kind = if (heartbeat) "heartbeat" else "automation"
        val session = job["session"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "job-$id"
        val promptBase = payloadMessage(job)
        if (promptBase.isBlank()) return
        val retries = job["max_retries"]?.jsonPrimitive?.intOrNull ?: 1

        // OpenClaw skipIfScratchEmpty：显式空白 checklist 跳过模型调用，记录 ok/succeeded + 固定摘要
        if (skipIfScratchEmpty(job) && isScratchExplicitlyEmpty(job)) {
            recordScratchEmptyRun(store, id, job, label, kind, title, session)
            return
        }

        // scratch + 上次有意义结果进入本次运行上下文
        val sb = StringBuilder(promptBase)
        val scratch = scratchOf(job)
        if (scratch != null) {
            sb.append("\n\n---\n[Automation scratch]\n")
            sb.append(scratch.ifBlank { "(scratch is explicitly empty)" })
        }
        val lastOutcome = job["lastOutcome"] as? JsonObject
        val loOutcome = lastOutcome?.get("outcome")?.jsonPrimitive?.contentOrNull.orEmpty()
        val loSummary = lastOutcome?.get("summary")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (loOutcome in setOf("progress", "done", "blocked", "needs_attention") && loSummary.isNotBlank()) {
            sb.append("\n\n[Previous recorded outcome: ").append(loOutcome).append("]\n").append(loSummary)
        }
        val prompt = sb.toString()

        val pacing = pacingSec(job)
        val ctx = AutomationContext.Ctx(
            jobId = id, sessionKey = session,
            scratch = scratch, scratchRevision = scratchRevision(job),
            pacingMinSec = pacing?.first, pacingMaxSec = pacing?.second,
        )
        val mode = deliveryMode(job)
        val targets = if (mode == "webhook" || mode == "none") emptyList() else deliverTargets(job)
        var outcome = execute(
            kind = kind, title = title, sessionKey = session, prompt = prompt,
            deliver = targets, maxRetries = retries, silentToken = null,
            extra = buildJsonObject {
                put("jobId", JsonPrimitive(id))
                job["source"]?.let { put("source", it) }
            },
            ctx = ctx,
        )

        // delivery.mode=webhook：POST 完成任务事件（成功但无可见摘要/静默/no_change 不发送）
        if (mode == "webhook") {
            val url = deliveryUrl(job)
            val summaryText = outcome.text.take(4000)
            val shouldSend = !(outcome.ok && (outcome.silent || summaryText.isBlank() || ctx.outcome == "no_change"))
            if (url.isBlank()) {
                if (outcome.deliverySuppressedReason.isBlank()) {
                    outcome = outcome.copy(deliverySuppressedReason = "webhook_url_missing")
                }
            } else if (shouldSend) {
                val event = buildJsonObject {
                    put("event", if (outcome.ok) "finished" else "error")
                    put("jobId", id)
                    put("name", title)
                    put("status", outcome.status)
                    put("completionStatus", outcome.completionStatus)
                    put("summary", if (outcome.ok) summaryText else outcome.error.take(4000))
                    put("error", outcome.error.take(1000))
                    put("runId", outcome.transcriptId)
                    put("runAtMs", System.currentTimeMillis())
                    put("outcome", ctx.outcome ?: "")
                }
                val (code, resp) = Channels.postJsonSimple(url, event.toString(), 20_000)
                val okDel = code in 200..299
                val dres = buildJsonObject {
                    put("target", "webhook:$url")
                    put("ok", okDel)
                    if (!okDel) put("error", "HTTP $code ${resp.take(120)}")
                }
                outcome = outcome.copy(delivered = outcome.delivered + dres)
            } else if (outcome.deliverySuppressedReason.isBlank()) {
                outcome = outcome.copy(deliverySuppressedReason = "empty")
            }
        }

        val now = System.currentTimeMillis()
        val summaryForRun = when {
            !outcome.ok -> outcome.error
            ctx.outcome in setOf("progress", "done", "blocked", "needs_attention") && ctx.outcomeSummary.isNotBlank() -> ctx.outcomeSummary
            outcome.silent -> ""
            else -> outcome.text
        }
        val lastRun = buildJsonObject {
            put("ts", now); put("time", tsFmt.format(Date(now)))
            put("status", outcome.status); put("ok", outcome.ok)
            put("completionStatus", outcome.completionStatus)
            put("outcome", ctx.outcome ?: ""); put("outcomeSummary", ctx.outcomeSummary.take(4000))
            put("silent", outcome.silent)
            put("attempts", outcome.attempts); put("ms", outcome.ms)
            put("summary", summaryForRun.take(4000))
            put("transcript", outcome.transcriptId)
            if (outcome.deliverySuppressedReason.isNotBlank()) put("deliverySuppressedReason", outcome.deliverySuppressedReason)
        }

        // pacing：成功完成时按 next_check 提议计算下次时间（裁剪到 min/max）；失败/静默丢弃提议
        var pacingNextMs: Long? = null
        val pMin = ctx.pacingMinSec
        val pMax = ctx.pacingMaxSec
        if ((pMin != null || pMax != null) && outcome.ok && ctx.nextCheckSec != null) {
            var sec = ctx.nextCheckSec!!.coerceAtLeast(1)
            if (pMin != null) sec = sec.coerceAtLeast(pMin)
            if (pMax != null) sec = sec.coerceAtMost(pMax)
            pacingNextMs = now + sec * 1000L
        }
        updateJobAfterRun(store, id, label, lastRun, pacingNextMs)
        if (outcome.delivered.any { it["ok"]?.jsonPrimitive?.booleanOrNull != true }) {
            AimLog.warn("automation.deliver.fail", "id" to id, "detail" to outcome.delivered.toString().take(300))
        }
        AimLog.info(
            "automation.job.done", "id" to id, "title" to title, "status" to outcome.status,
            "outcome" to (ctx.outcome ?: ""), "suppressed" to outcome.deliverySuppressedReason,
            "ms" to outcome.ms,
        )
    }

    private fun parseDeliver(el: JsonElement?): List<String> = when (el) {
        null, is JsonNull -> Channels.defaultTargets()
        is JsonArray -> el.mapNotNull { it.jsonPrimitive.contentOrNull?.trim() }.filter { it.isNotBlank() }
        is JsonPrimitive -> {
            val s = el.contentOrNull.orEmpty().trim()
            when {
                s.isBlank() -> emptyList()
                s == "default" -> Channels.defaultTargets()
                s == "none" || s == "off" -> emptyList()
                else -> s.split(Regex("[,，\\s]+")).filter { it.isNotBlank() }
            }
        }
        else -> emptyList()
    }

    // ------------------------------------------------------------ 任务内自省（自作用域，OpenClaw automations 工具对应）

    fun selfAction(
        turnId: Long,
        action: String,
        content: String? = null,
        expectedRevision: Int? = null,
        outcome: String = "",
        summary: String = "",
        inValue: String = "",
        clear: Boolean = false,
        offset: Int = 0,
        maxChars: Int = 600,
    ): String {
        val ctx = AutomationContext.forTurn(turnId)
            ?: return "ERROR: 只能在自动化/心跳任务运行中使用该工具（当前是普通对话）"
        val jobId = ctx.jobId
        val act = action.trim().lowercase()
        return when (act) {
            "scratch_get" -> {
                val store = storeRef
                val job = store?.schedule()?.firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == jobId }?.jsonObject
                val cur = if (job != null) scratchOf(job) else ctx.scratch
                val rev = if (job != null) scratchRevision(job) else ctx.scratchRevision
                ctx.scratch = cur
                ctx.scratchRevision = rev
                val contentStr = cur ?: ""
                val total = contentStr.length
                val off = offset.coerceAtLeast(0).coerceAtMost(total)
                val maxC = maxChars.coerceIn(1, 600)
                val page = if (off >= total) "" else contentStr.substring(off, (off + maxC).coerceAtMost(total))
                val next = off + page.length
                buildJsonObject {
                    put("content", if (cur == null) JsonNull else JsonPrimitive(page))
                    put("totalChars", total)
                    put("offset", off)
                    put("nextOffset", if (next < total) JsonPrimitive(next) else JsonNull)
                    put("revision", rev)
                    if (cur == null) put("unset", true)
                }.toString()
            }
            "scratch_set" -> {
                val store = storeRef ?: return "ERROR: 自动化服务未就绪"
                val job = store.schedule().firstOrNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == jobId }?.jsonObject
                    ?: return "ERROR: 找不到当前自动化任务"
                val curRev = scratchRevision(job)
                if (expectedRevision == null || expectedRevision < 0) {
                    return "ERROR: scratch_set 需要 expectedRevision（先用 scratch_get 读取当前 revision）"
                }
                if (expectedRevision.toLong() != curRev) {
                    return "ERROR: scratch 版本冲突：当前 revision=$curRev，请重新 scratch_get 后再写"
                }
                if (clear) {
                    store.updateSchedule(jobId) { jj ->
                        val m = jj.toMutableMap()
                        m.remove("scratch")
                        m["scratchRevision"] = JsonPrimitive(curRev + 1)
                        JsonObject(m)
                    }
                    ctx.scratch = null
                    ctx.scratchRevision = curRev + 1
                    return buildJsonObject { put("ok", true); put("revision", curRev + 1); put("cleared", true) }.toString()
                }
                val c = content ?: ""
                if (c.length > 262_144) return "ERROR: scratch 超过上限 256 KiB"
                store.updateSchedule(jobId) { jj ->
                    JsonObject(jj.toMutableMap() + mapOf(
                        "scratch" to JsonPrimitive(c),
                        "scratchRevision" to JsonPrimitive(curRev + 1),
                    ))
                }
                ctx.scratch = c
                ctx.scratchRevision = curRev + 1
                buildJsonObject { put("ok", true); put("revision", curRev + 1); put("chars", c.length) }.toString()
            }
            "record_result" -> {
                val oc = outcome.trim().lowercase()
                val allowed = listOf("no_change", "progress", "done", "blocked", "needs_attention")
                if (oc !in allowed) return "ERROR: outcome 只能是 ${allowed.joinToString(" / ")}"
                val sum = summary.trim()
                if (oc != "no_change" && (sum.isEmpty() || sum.length > 2000)) {
                    return "ERROR: outcome=$oc 需要 1–2000 字的 summary"
                }
                if (sum.length > 2000) return "ERROR: summary 不能超过 2000 字"
                val prev = ctx.outcome
                if (prev != null) {
                    if (prev == oc && ctx.outcomeSummary == sum) return "已记录（重复）：$oc"
                    return "ERROR: 本次运行已经记录过结果（$prev），不能改成第二个结果"
                }
                ctx.outcome = oc
                ctx.outcomeSummary = sum
                if (oc != "no_change") {
                    runCatching {
                        storeRef?.updateSchedule(jobId) { jj ->
                            JsonObject(jj.toMutableMap() + mapOf("lastOutcome" to buildJsonObject {
                                put("outcome", oc)
                                put("summary", sum)
                                put("ts", System.currentTimeMillis())
                                put("runId", ctx.runId)
                            }))
                        }
                    }
                }
                buildJsonObject {
                    put("ok", true); put("outcome", oc)
                    if (sum.isNotBlank()) put("summary", sum)
                }.toString()
            }
            "next_check" -> {
                val sec = Scheduler.parseDurationSec(inValue.trim())
                if (sec <= 0) return "ERROR: in 需要是 30s / 10m / 4h 这类时长"
                if (ctx.pacingMinSec == null && ctx.pacingMaxSec == null) {
                    return "ERROR: 当前任务没有配置 pacing（pacing.min / pacing.max），不能使用 next_check"
                }
                ctx.nextCheckSec = sec
                buildJsonObject { put("ok", true); put("proposed_sec", sec) }.toString()
            }
            else -> "ERROR: action 只能是 scratch_get / scratch_set / record_result / next_check"
        }
    }

    // ------------------------------------------------------------ 任务管理（工具 / API）

    fun addJob(
        title: String,
        trigger: String,
        whenValue: String,
        task: String,
        deliver: String = "",
        retries: Int = 1,
        session: String = "",
        heartbeat: Boolean = false,
    ): String {
        val store = storeRef ?: return "ERROR: 自动化还没启动，稍后再试"
        if (task.isBlank()) return "ERROR: task 不能为空"
        val t = trigger.trim().lowercase()
        val allowed = setOf("boot", "startup", "time", "cron", "proc", "script", "interval")
        if (t !in allowed) return "ERROR: trigger 只能是 ${allowed.joinToString(" / ")}"
        val w = whenValue.trim()
        when (t) {
            "boot", "startup", "interval" ->
                if (Scheduler.parseDurationSec(w) <= 0) return "ERROR: when 要写成秒数或 30s/5m/1h，收到「$w」"
            "time" -> if (!Regex("^[0-2]?[0-9]:[0-5][0-9]$").matches(w)) return "ERROR: when 要写成 HH:MM（例如 08:30）"
            "cron" -> if (w.split(Regex("\\s+")).size != 5) return "ERROR: cron 要 5 段：分 时 日 月 周"
            "proc" -> if (w.isBlank()) return "ERROR: when 要写进程名（例如 ffmpeg）"
            "script" -> if (w.isBlank()) return "ERROR: when 要写要执行的检测命令"
        }
        val rec = store.addSchedule(buildJsonObject {
            put("title", title.ifBlank { "自动化任务" })
            put("task_prompt", task)
            put("source", "ai")
            put("deliver", deliver)
            put("max_retries", retries.coerceIn(0, 5))
            put("session", session)
            put("heartbeat", heartbeat)
            put("condition", buildJsonObject {
                put("type", t)
                put("when", w)
            })
        })
        val id = rec["id"]?.jsonPrimitive?.longOrNull ?: 0L
        AimLog.info("automation.add", "id" to id, "title" to title, "trigger" to t, "when" to w)
        return "已创建自动化任务「${title.ifBlank { "自动化任务" }}」：$t $w（id=$id）"
    }

    fun removeJob(id: Long): Boolean {
        val store = storeRef ?: return false
        val exists = store.schedule().any { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id }
        if (!exists) return false
        store.deleteSchedule(id)
        return true
    }

    fun jobListText(): String {
        val list = jobs().mapNotNull { it as? JsonObject }
        if (list.isEmpty()) return "暂无自动化任务。"
        val runs = recentRuns("", 500).groupBy { it["jobId"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        return list.joinToString("\n") { o ->
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: o["id"]?.jsonPrimitive?.longOrNull?.toString().orEmpty()
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val c = o["condition"]?.jsonObject
            val type = c?.get("type")?.jsonPrimitive?.contentOrNull.orEmpty()
            val whenV = c?.get("when")?.jsonPrimitive?.contentOrNull.orEmpty()
            val status = o["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val last = runs[id]?.firstOrNull()
            val lastText = if (last == null) "" else "；最近：${last["status"]?.jsonPrimitive?.contentOrNull.orEmpty()} ${last["time"]?.jsonPrimitive?.contentOrNull.orEmpty()}"
            "- #$id $title [$type $whenV] $status$lastText"
        }
    }

    // ------------------------------------------------------------ 运行历史

    private fun readRuns(limit: Int): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        runCatching {
            if (!runsFile.isFile) return@runCatching
            val lines = runsFile.readLines(Charsets.UTF_8)
            lines.takeLast(limit.coerceAtLeast(limit).coerceAtMost(2000)).forEach { l ->
                runCatching { json.parseToJsonElement(l) as? JsonObject }.getOrNull()?.let { out.add(it) }
            }
        }
        return out
    }

    /** 最近的运行记录，新的在前。jobId 为空 = 全部。 */
    fun recentRuns(jobId: String, limit: Int = 20): List<JsonObject> {
        val all = readRuns(2000).filter {
            jobId.isBlank() || it["jobId"]?.jsonPrimitive?.contentOrNull == jobId ||
                it["jobId"]?.jsonPrimitive?.longOrNull?.toString() == jobId
        }
        return all.takeLast(limit.coerceIn(1, 200)).reversed()
    }

    fun runsJson(jobId: String = "", limit: Int = 20): JsonArray =
        JsonArray(recentRuns(jobId, limit))

    // ------------------------------------------------------------ 会话持久化

    private val sessionLock = Any()
    private val sessionMetaFile = File(root, "sessions-meta.json")

    private fun safeSessionName(key: String): String {
        val s = key.trim().replace(Regex("[^A-Za-z0-9._-]+"), "_").take(80)
        return s.ifBlank { "default" }
    }

    /** 对外暴露的会话键归一化（与实际落盘文件名一致）。 */
    fun sessionKeyOf(key: String): String = safeSessionName(key)

    private fun sessionFile(key: String) = File(sessionsDir, "$key.json")

    private fun readRawSession(key: String): JsonArray = runCatching {
        val f = sessionFile(safeSessionName(key))
        if (!f.isFile) return@runCatching JsonArray(emptyList())
        (json.parseToJsonElement(f.readText()) as? JsonArray) ?: JsonArray(emptyList())
    }.getOrDefault(JsonArray(emptyList()))

    private fun writeRawSession(key: String, msgs: List<JsonObject>) {
        runCatching {
            val f = sessionFile(safeSessionName(key))
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, f.name + ".tmp-" + System.nanoTime())
            tmp.writeText(JsonArray(msgs).toString())
            if (!tmp.renameTo(f)) {
                f.writeText(JsonArray(msgs).toString())
                tmp.delete()
            }
        }
    }

    private fun trimRawMessages(msgs: List<JsonObject>): List<JsonObject> {
        val out = ArrayList<JsonObject>()
        var chars = 0
        for (m in msgs.takeLast(40).reversed()) {
            val c = m["content"]?.jsonPrimitive?.contentOrNull.orEmpty().length
            if (out.isNotEmpty() && chars + c > 60_000) break
            out.add(m)
            chars += c
        }
        return out.reversed()
    }

    /** 记录渠道会话元信息（标题/类型/投递目标），供 conversationList / conversationSend 使用。 */
    fun rememberSession(key: String, kind: String, title: String, target: String = "") {
        val safe = safeSessionName(key)
        synchronized(sessionLock) {
            val cur = runCatching {
                if (sessionMetaFile.isFile) json.parseToJsonElement(sessionMetaFile.readText()) as? JsonObject else null
            }.getOrNull()?.toMutableMap() ?: mutableMapOf()
            cur[safe] = buildJsonObject {
                put("kind", kind); put("title", title); put("target", target)
                put("updated", System.currentTimeMillis())
            }
            runCatching {
                val tmp = File(root, "sessions-meta.json.tmp-" + System.nanoTime())
                tmp.writeText(JsonObject(cur).toString())
                if (!tmp.renameTo(sessionMetaFile)) {
                    sessionMetaFile.writeText(JsonObject(cur).toString())
                    tmp.delete()
                }
            }
        }
    }

    private fun readSessionMeta(): JsonObject = runCatching {
        if (sessionMetaFile.isFile) json.parseToJsonElement(sessionMetaFile.readText()) as? JsonObject else null
    }.getOrNull() ?: JsonObject(emptyMap())

    /** 推导会话种类/标题/目标；没有元信息的旧会话也能识别。 */
    fun sessionMeta(key: String): JsonObject {
        val safe = safeSessionName(key)
        val recorded = readSessionMeta()[safe] as? JsonObject ?: JsonObject(emptyMap())
        val kind = recorded["kind"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: when {
            safe == "heartbeat" -> "heartbeat"
            safe.startsWith("telegram-") -> "telegram"
            safe.startsWith("wechat-") -> "wechat"
            safe.startsWith("job-") -> "job"
            else -> "session"
        }
        val inferredTarget = when {
            safe.startsWith("telegram-") -> safe.removePrefix("telegram-")
            safe.startsWith("wechat-") -> safe.removePrefix("wechat-")
            else -> ""
        }
        val target = recorded["target"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: inferredTarget
        val inferredTitle = when (kind) {
            "heartbeat" -> "心跳巡检"
            "telegram" -> "Telegram $target"
            "wechat" -> "微信 $target"
            "job" -> {
                val jid = safe.removePrefix("job-").toLongOrNull()
                val jobTitle = jid?.let { id ->
                    storeRef?.schedule()?.firstOrNull {
                        it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id
                    }?.jsonObject?.get("title")?.jsonPrimitive?.contentOrNull
                }
                jobTitle?.takeIf { it.isNotBlank() } ?: "自动化任务 $target"
            }
            else -> safe
        }
        val title = recorded["title"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: inferredTitle
        return buildJsonObject {
            put("key", safe); put("kind", kind); put("title", title); put("target", target)
        }
    }

    fun sessionExists(key: String): Boolean = sessionFile(safeSessionName(key)).isFile

    /** 给任意渠道/自动化会话追加一条消息（不改动 transcript 与运行历史）。 */
    fun appendSessionMessage(key: String, role: String, content: String) {
        synchronized(sessionLock) {
            val arr = readRawSession(key)
            val list = ArrayList<JsonObject>(arr.size + 1)
            arr.forEach { (it as? JsonObject)?.let { o -> list.add(o) } }
            val msg = buildJsonObject {
                put("role", role); put("content", content)
                put("ts", System.currentTimeMillis())
            }
            list.add(msg)
            writeRawSession(key, trimRawMessages(list))
        }
    }

    /** 全部渠道/自动化会话摘要（用于 conversationList）。 */
    fun channelSessions(limit: Int = 20): List<JsonObject> {
        val files = sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return emptyList()
        val out = ArrayList<JsonObject>()
        for (f in files.sortedByDescending { it.lastModified() }) {
            val key = f.name.removeSuffix(".json")
            val arr = runCatching { json.parseToJsonElement(f.readText()) as? JsonArray }.getOrNull()
                ?: JsonArray(emptyList())
            val msgs = arr.mapNotNull { it as? JsonObject }
            if (msgs.isEmpty()) continue
            val meta = sessionMeta(key)
            val last = msgs.lastOrNull { it["role"]?.jsonPrimitive?.contentOrNull == "assistant" }
                ?: msgs.lastOrNull()
            val summary = last?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                .replace(Regex("\\s+"), " ").trim()
            val updatedMs = msgs.lastOrNull()?.get("ts")?.jsonPrimitive?.longOrNull ?: f.lastModified()
            out.add(buildJsonObject {
                put("id", key)
                put("kind", meta["kind"] ?: JsonPrimitive("session"))
                put("title", meta["title"] ?: JsonPrimitive(key))
                put("target", meta["target"] ?: JsonPrimitive(""))
                put("count", msgs.size)
                put("updated", updatedMs)
                put("time", tsFmt.format(Date(updatedMs)))
                put("summary", summary.take(240))
            })
            if (out.size >= limit) break
        }
        return out
    }

    /** 读取某个渠道会话的最近消息（用于 conversationSummary）。 */
    fun sessionSummary(key: String, limit: Int = 12): JsonObject? {
        val safe = safeSessionName(key)
        val f = sessionFile(safe)
        if (!f.isFile) return null
        val arr = runCatching { json.parseToJsonElement(f.readText()) as? JsonArray }.getOrNull() ?: return null
        val msgs = arr.mapNotNull { it as? JsonObject }
        val meta = sessionMeta(safe)
        val recent = msgs.takeLast(limit.coerceIn(1, 50)).map { m ->
            buildJsonObject {
                put("role", m["role"]?.jsonPrimitive?.contentOrNull ?: "user")
                put("content", m["content"]?.jsonPrimitive?.contentOrNull.orEmpty().take(2000))
            }
        }
        val ts = msgs.lastOrNull()?.get("ts")?.jsonPrimitive?.longOrNull ?: f.lastModified()
        return buildJsonObject {
            put("id", safe)
            put("kind", meta["kind"] ?: JsonPrimitive("session"))
            put("title", meta["title"] ?: JsonPrimitive(safe))
            put("target", meta["target"] ?: JsonPrimitive(""))
            put("count", msgs.size)
            put("updated", ts)
            put("time", tsFmt.format(Date(ts)))
            put("messages", JsonArray(recent))
        }
    }

    /** 渠道会话的历史消息（转成 HistMsg，给对话内继续跑 Agent 用）。 */
    fun sessionHistory(key: String): List<HistMsg> = synchronized(sessionLock) { loadSession(safeSessionName(key)) }

    private fun loadSession(key: String): List<HistMsg> {
        val f = sessionFile(key)
        if (!f.isFile) return emptyList()
        val arr = runCatching {
            json.parseToJsonElement(f.readText()) as? JsonArray
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<HistMsg>()
        arr.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val role = o["role"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (role == "user" || role == "assistant") out.add(HistMsg(role, content))
        }
        // 只保留最近 40 条、总长 60000 字符
        val trimmed = ArrayList<HistMsg>()
        var chars = 0
        for (m in out.takeLast(40).reversed()) {
            if (chars + m.content.length > 60_000) break
            trimmed.add(m)
            chars += m.content.length
        }
        return trimmed.reversed()
    }

    private fun saveSession(key: String, prior: List<HistMsg>, prompt: String, answer: String) {
        synchronized(sessionLock) {
            val msgs = ArrayList<HistMsg>(prior)
            msgs.add(HistMsg("user", prompt))
            msgs.add(HistMsg("assistant", answer))
            val arr = JsonArray(msgs.takeLast(40).map {
                buildJsonObject {
                    put("role", it.role)
                    put("content", it.content)
                }
            })
            runCatching {
                val f = sessionFile(key)
                val tmp = File(f.parentFile, f.name + ".tmp-" + System.nanoTime())
                tmp.writeText(JsonArray(arr).toString())
                if (!tmp.renameTo(f)) {
                    f.writeText(JsonArray(arr).toString())
                    tmp.delete()
                }
            }
        }
    }

    // ------------------------------------------------------------ 心跳触发

    /** 兼容旧调用：直接手动触发心跳任务（走 Scheduler.fireNow，仍遵守 activeHours）。 */
    fun enqueueHeartbeat(manual: Boolean = false): Boolean = Heartbeat.runNow()
}
