package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 心跳巡检 —— 按 OpenClaw 2026.12 的详细方案实现：心跳不再是独立配置，
 * 而是一个普通的持久化自动化任务（"Proactive check"），拥有自己的：
 *   - 调度（默认每 30 分钟，首次安装创建为 disabled，删除后不会自动重建）
 *   - 会话（默认 session=heartbeat，持久保留上下文）
 *   - payload：agentTurn 的 message + skipIfScratchEmpty（scratch 显式为空白/注释/标题/代码围栏/空清单时跳过模型调用）
 *   - 私有 scratch（版本号保护，模型可通过 automationSelf 工具 scratch_get/scratch_set 读写，上限 256 KiB）
 *   - 监控策略 policies：activeHours（活跃时段，支持跨夜/时区/24:00）、idleOnly（全 agent 空闲才跑，含其它任务和前台对话）
 *   - pacing.min / pacing.max（模型用 automationSelf next_check 提议下次时间并裁剪到范围）
 *   - 回复契约：NO_REPLY / HEARTBEAT_OK 静默；带边缘 HEARTBEAT_OK 的告警只去掉 token、保留换行缩进
 *   - record_result（no_change/progress/done/blocked/needs_attention；no_change 抑制投递；有意义结果带入下次提示词）
 *   - delivery.mode：announce / webhook / none；运行历史带 completionStatus / outcome / deliverySuppressedReason
 *
 * 旧版 ~/.aaim/HEARTBEAT.md 和 ~/.aaim/automation/heartbeat.json 在首次启动时迁移进任务 scratch/调度，
 * 原文件归档到 ~/.aaim/backups/heartbeat-migration/ 后移除。
 */
object Heartbeat {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val automationDir = File(home, "automation").apply { mkdirs() }
    private val receiptFile = File(automationDir, "heartbeat-provisioned")
    private val legacyJson = File(automationDir, "heartbeat.json")
    private val legacyMd = File(home, "HEARTBEAT.md")
    private val backupDir = File(home, "backups/heartbeat-migration")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** 直接照抄 OpenClaw default-proactive-job 的默认提示词。 */
    const val DEFAULT_PROACTIVE_PROMPT: String =
        "Review your automation scratch checklist and relevant session context. Do not infer or repeat old tasks from prior conversations. Check /api/tasks/interrupted (or recent sessions for missing AIM_TASK_DONE / AIM_TASK_PENDING markers) for interrupted tasks and report them concisely. Also execute any dated notes or reminders left in the scratch checklist when due, and report/record the result. Take useful action only when needed. Use NO_REPLY or HEARTBEAT_OK when there is nothing to tell the user."

    const val DEFAULT_INTERVAL_SEC: Long = 1800L
    private const val MAX_SCRATCH_CHARS = 262_144

    @Volatile private var storeRef: Store? = null

    @Volatile var lastError: String = ""
        private set

    // ------------------------------------------------------------ 任务查找 / 首次创建 / 迁移

    private fun isHeartbeatJob(o: JsonObject): Boolean =
        o["source"]?.jsonPrimitive?.contentOrNull == "heartbeat" ||
            o["kind"]?.jsonPrimitive?.contentOrNull == "heartbeat" ||
            o["heartbeat"]?.jsonPrimitive?.booleanOrNull == true

    fun findJob(store: Store? = storeRef): JsonObject? =
        store?.schedule()?.firstOrNull { isHeartbeatJob(it.jsonObject) }?.jsonObject

    /**
     * 首次安装创建默认 "心跳巡检" 任务（disabled、每 30 分钟、idleOnly、skipIfScratchEmpty、message 用 OpenClaw 默认提示词）。
     * 一次性：创建成功后写 receipt；用户删除任务后重启不会重建。
     * 旧版 HEARTBEAT.md / heartbeat.json 在这里迁移。
     */
    @Synchronized
    fun ensureJob(store: Store) {
        storeRef = store
        if (findJob(store) != null) {
            runCatching { if (!receiptFile.isFile) { receiptFile.parentFile?.mkdirs(); receiptFile.writeText("1") } }
            return
        }
        if (receiptFile.isFile) return // 用户已删除：保持删除

        val legacy = runCatching {
            if (legacyJson.isFile) json.parseToJsonElement(legacyJson.readText()) as? JsonObject else null
        }.getOrNull()
        val mdContent = runCatching {
            if (legacyMd.isFile) legacyMd.readText(Charsets.UTF_8) else null
        }.getOrNull()

        val legacyPrompt = legacy?.get("prompt")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val intervalSec = (legacy?.get("interval_sec")?.let {
            it.jsonPrimitive.longOrNull ?: it.jsonPrimitive.contentOrNull?.toLongOrNull()
        } ?: DEFAULT_INTERVAL_SEC).coerceAtLeast(30L)
        val wasEnabled = legacy?.get("enabled")?.jsonPrimitive?.booleanOrNull ?: false
        val session = legacy?.get("session")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "heartbeat"
        val legacyDeliver = legacy?.get("deliver")?.takeIf { el ->
            when (el) {
                is JsonNull -> false
                is JsonArray -> el.isNotEmpty()
                is JsonPrimitive -> !el.contentOrNull.isNullOrBlank()
                else -> false
            }
        }
        // HEARTBEAT.md 正文 → 任务 scratch；没有文件但有旧自定义 prompt 时也放进 scratch
        val scratch: String? = when {
            mdContent != null -> mdContent
            legacyPrompt.isNotBlank() -> legacyPrompt
            else -> null
        }
        val now = System.currentTimeMillis()

        val rec = store.addSchedule(buildJsonObject {
            put("title", "心跳巡检")
            put("name", "Proactive check")
            put("task_prompt", DEFAULT_PROACTIVE_PROMPT)
            put("source", "heartbeat")
            put("kind", "heartbeat")
            put("status", if (wasEnabled) "on" else "disabled")
            put("session", session)
            put("condition", buildJsonObject {
                put("type", "interval")
                put("when", "${intervalSec}s")
            })
            // 启动时已过期的槽位不补跑：锚点从创建/迁移时刻开始
            put("lastFiredMs", now)
            legacyDeliver?.let { put("deliver", it) }
            put("payload", buildJsonObject {
                put("kind", "agentTurn")
                put("message", DEFAULT_PROACTIVE_PROMPT)
                put("skipIfScratchEmpty", true)
            })
            put("policies", buildJsonObject { put("idleOnly", true) })
            put("delivery", buildJsonObject { put("mode", "announce") })
            if (scratch != null) {
                put("scratch", scratch)
                put("scratchRevision", 1L)
            } else {
                put("scratchRevision", 0L)
            }
            put("max_retries", 1)
        })

        // 归档并移除旧输入（与 OpenClaw Doctor 一致：运行时不再读 HEARTBEAT.md / heartbeat.json）
        runCatching {
            if (legacyMd.isFile || legacyJson.isFile) {
                backupDir.mkdirs()
                val ts = System.currentTimeMillis()
                if (legacyMd.isFile) {
                    File(backupDir, "HEARTBEAT.md.$ts").writeText(legacyMd.readText(Charsets.UTF_8))
                    legacyMd.delete()
                }
                if (legacyJson.isFile) {
                    File(backupDir, "heartbeat.json.$ts").writeText(legacyJson.readText(Charsets.UTF_8))
                    legacyJson.delete()
                }
            }
        }
        runCatching {
            receiptFile.parentFile?.mkdirs()
            receiptFile.writeText("1")
        }
        AimLog.info(
            "heartbeat.provision",
            "id" to (rec["id"]?.jsonPrimitive?.longOrNull ?: 0L),
            "enabled" to wasEnabled, "interval" to intervalSec,
            "importedScratch" to (mdContent != null), "importedLegacy" to (legacy != null),
        )
    }

    fun enabled(): Boolean {
        val j = findJob() ?: return false
        return Automation.isActiveJob(j)
    }

    // ------------------------------------------------------------ 状态 / 保存

    fun status(): JsonObject {
        val store = storeRef
        val j = findJob(store)
        if (j == null) {
            return buildJsonObject {
                put("exists", false)
                put("enabled", false)
                put("interval_sec", DEFAULT_INTERVAL_SEC)
                put("session", "heartbeat")
                put("prompt", DEFAULT_PROACTIVE_PROMPT)
                put("prompt_file", "")
                put("deliver", JsonArray(emptyList()))
                put("scratch", JsonNull)
                put("scratch_revision", 0)
                put("skip_if_scratch_empty", true)
                put("idle_only", true)
                put("active_hours", JsonNull)
                put("pacing", JsonNull)
                put("note", "心跳任务已被删除或尚未创建（删除后不会自动重建）")
            }
        }
        val cond = j["condition"] as? JsonObject
        val intervalSec = if (cond?.get("type")?.jsonPrimitive?.contentOrNull == "interval") {
            Scheduler.parseDurationSec(cond["when"]?.jsonPrimitive?.contentOrNull.orEmpty()).takeIf { it > 0 }
                ?: DEFAULT_INTERVAL_SEC
        } else DEFAULT_INTERVAL_SEC
        val prompt = Automation.payloadMessage(j).ifBlank { DEFAULT_PROACTIVE_PROMPT }
        val scratch = Automation.scratchOf(j)
        val policies = j["policies"] as? JsonObject
        val activeHours = Automation.activeHours(j)
        val pacing = Automation.pacingRaw(j)
        val lastRun = j["lastRun"] as? JsonObject
        val lastRunMs = lastRun?.get("ts")?.jsonPrimitive?.longOrNull
            ?: j["lastRunMs"]?.jsonPrimitive?.longOrNull
            ?: j["lastFiredMs"]?.jsonPrimitive?.longOrNull ?: 0L
        return buildJsonObject {
            put("exists", true)
            put("jobId", j["id"] ?: JsonPrimitive(0L))
            put("enabled", Automation.isActiveJob(j))
            put("interval_sec", intervalSec)
            put("session", j["session"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "heartbeat")
            put("prompt", prompt)
            put("prompt_file", "")
            put("deliver", JsonArray(Automation.deliverTargets(j).map { JsonPrimitive(it) }))
            put("delivery_mode", Automation.deliveryMode(j))
            if (scratch != null) put("scratch", JsonPrimitive(scratch)) else put("scratch", JsonNull)
            put("scratch_revision", Automation.scratchRevision(j))
            put("skip_if_scratch_empty", Automation.skipIfScratchEmpty(j))
            put("idle_only", Automation.idleOnly(j))
            if (activeHours != null) put("active_hours", activeHours) else put("active_hours", JsonNull)
            if (pacing != null) put("pacing", pacing) else put("pacing", JsonNull)
            j["lastOutcome"]?.let { put("last_outcome", it) }
            if (lastRun != null) put("last_run", lastRun)
            if (lastRunMs > 0) {
                put("lastRunMs", lastRunMs)
                put("lastRunAt", fmt.format(Date(lastRunMs)))
            }
            if (!Automation.inActiveHours(j)) put("outside_active_hours", true)
        }
    }

    /**
     * 合并式更新心跳任务。支持字段：
     * enabled, interval_sec, prompt, deliver, session, delivery_mode, webhook_url,
     * scratch + scratch_revision（或 clear_scratch）, skip_if_scratch_empty, idle_only,
     * active_hours_start/active_hours_end/active_hours_timezone（或 clear_active_hours）,
     * pacing_min/pacing_max（或 clear_pacing）。
     * 版本冲突/非法值写入 lastError 并返回当前状态。
     */
    fun save(patch: JsonObject): JsonObject {
        lastError = ""
        val store = storeRef
        if (store == null) {
            lastError = "心跳服务未初始化"
            return status()
        }
        val j = findJob(store)
        if (j == null) {
            lastError = "心跳任务不存在（删除后不会自动重建）"
            return status()
        }
        val id = j["id"]?.jsonPrimitive?.longOrNull ?: 0L
        val cur = j.toMutableMap()
        val payload = ((cur["payload"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
        val policies = ((cur["policies"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
        val now = System.currentTimeMillis()

        // enabled
        patch["enabled"]?.jsonPrimitive?.booleanOrNull?.let { on ->
            val was = Automation.isActiveJob(j)
            cur["status"] = JsonPrimitive(if (on) "on" else "disabled")
            if (on && !was && !cur.containsKey("pacingNextMs")) {
                cur["lastFiredMs"] = JsonPrimitive(now)
            }
        }

        // interval_sec
        val newInterval = patch["interval_sec"]?.let {
            it.jsonPrimitive.longOrNull ?: it.jsonPrimitive.contentOrNull?.toLongOrNull()
        }
        if (newInterval != null) {
            val sec = newInterval.coerceAtLeast(30L)
            val condOld = (cur["condition"] as? JsonObject)
            val cond = (condOld ?: JsonObject(emptyMap())).toMutableMap()
            cond["type"] = JsonPrimitive("interval")
            cond["when"] = JsonPrimitive("${sec}s")
            if (cond != condOld) {
                cur["condition"] = JsonObject(cond)
                cur["lastFiredMs"] = JsonPrimitive(now)
                cur.remove("pacingNextMs")
            }
        }

        // prompt / message
        patch["prompt"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let { msg ->
            payload["kind"] = JsonPrimitive("agentTurn")
            payload["message"] = JsonPrimitive(msg)
            cur["task_prompt"] = JsonPrimitive(msg)
        }

        // deliver targets / delivery mode
        patch["deliver"]?.let { el ->
            val empty = when (el) {
                is JsonNull -> true
                is JsonArray -> el.isEmpty()
                is JsonPrimitive -> el.contentOrNull.isNullOrBlank() || el.contentOrNull == "default"
                else -> false
            }
            if (empty) cur.remove("deliver") else cur["deliver"] = el
        }
        val deliverMode = patch["delivery_mode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
        if (!deliverMode.isNullOrBlank()) {
            if (deliverMode !in setOf("announce", "webhook", "none")) {
                lastError = "delivery_mode 只能是 announce / webhook / none"
            } else {
                val d = ((cur["delivery"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
                d["mode"] = JsonPrimitive(deliverMode)
                cur["delivery"] = JsonObject(d)
            }
        }
        patch["webhook_url"]?.jsonPrimitive?.contentOrNull?.trim()?.let { url ->
            val d = ((cur["delivery"] as? JsonObject) ?: JsonObject(emptyMap())).toMutableMap()
            if (url.isBlank()) d.remove("url") else d["url"] = JsonPrimitive(url)
            cur["delivery"] = JsonObject(d)
        }

        // session
        patch["session"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }?.let { cur["session"] = JsonPrimitive(it) }

        // scratch（revision-guarded）：后台心跳会自己更新 scratch/revision，
        // 前端只改间隔/提示等字段时仍会带回旧 scratch；内容没变就绝不能因 revision 过期而拒绝保存。
        if (patch.containsKey("scratch") || patch["clear_scratch"]?.jsonPrimitive?.booleanOrNull == true) {
            val currentRev = Automation.scratchRevision(j)
            val currentContent = Automation.scratchOf(j) ?: ""
            val expected = patch["scratch_revision"]?.jsonPrimitive?.intOrNull
                ?: patch["expectedRevision"]?.jsonPrimitive?.intOrNull
            val clear = patch["clear_scratch"]?.jsonPrimitive?.booleanOrNull == true || patch["scratch"] is JsonNull
            val content = if (clear) "" else patch["scratch"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (expected != null && expected.toLong() != currentRev && content != currentContent) {
                lastError = "scratch 版本冲突：后台心跳已更新留言（当前 revision=$currentRev），请重新读取后再保存"
            } else if (content.length > MAX_SCRATCH_CHARS) {
                lastError = "scratch 超过上限（256 KiB = $MAX_SCRATCH_CHARS 字符）"
            } else if (content != currentContent) {
                if (clear) cur.remove("scratch") else cur["scratch"] = JsonPrimitive(content)
                cur["scratchRevision"] = JsonPrimitive(currentRev + 1)
            }
            // 内容一致：保持原 scratch 与 revision 不变，其它字段照常保存。
        }

        // skipIfScratchEmpty
        patch["skip_if_scratch_empty"]?.jsonPrimitive?.booleanOrNull?.let {
            payload["skipIfScratchEmpty"] = JsonPrimitive(it)
        }

        // idleOnly
        patch["idle_only"]?.jsonPrimitive?.booleanOrNull?.let {
            policies["idleOnly"] = JsonPrimitive(it)
        }

        // activeHours
        if (patch["clear_active_hours"]?.jsonPrimitive?.booleanOrNull == true) {
            policies.remove("activeHours")
        } else if (patch.containsKey("active_hours_start") || patch.containsKey("active_hours_end") || patch.containsKey("active_hours_timezone")) {
            val old = policies["activeHours"] as? JsonObject
            val start = (patch["active_hours_start"] ?: old?.get("start"))?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val end = (patch["active_hours_end"] ?: old?.get("end"))?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val tz = (patch["active_hours_timezone"] ?: old?.get("timezone"))?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (start.isBlank() && end.isBlank()) {
                policies.remove("activeHours")
            } else if (!validClock(start, allow24 = false) || !validClock(end, allow24 = true)) {
                lastError = "活跃时段格式应为 HH:MM（结束可为 24:00）"
            } else {
                val h = LinkedHashMap<String, JsonElement>()
                h["start"] = JsonPrimitive(start)
                h["end"] = JsonPrimitive(end)
                if (tz.isNotBlank()) h["timezone"] = JsonPrimitive(tz)
                policies["activeHours"] = JsonObject(h)
            }
        }

        // pacing
        if (patch["clear_pacing"]?.jsonPrimitive?.booleanOrNull == true) {
            policies.remove("pacing")
            cur.remove("pacingNextMs")
        } else if (patch.containsKey("pacing_min") || patch.containsKey("pacing_max")) {
            val old = policies["pacing"] as? JsonObject
            val minS = (patch["pacing_min"] ?: old?.get("min"))?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val maxS = (patch["pacing_max"] ?: old?.get("max"))?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (minS.isBlank() && maxS.isBlank()) {
                policies.remove("pacing")
                cur.remove("pacingNextMs")
            } else {
                val minV = if (minS.isBlank()) null else Scheduler.parseDurationSec(minS)
                val maxV = if (maxS.isBlank()) null else Scheduler.parseDurationSec(maxS)
                if ((minS.isNotBlank() && (minV == null || minV <= 0)) ||
                    (maxS.isNotBlank() && (maxV == null || maxV <= 0))
                ) {
                    lastError = "pacing 时间格式应为 30s / 10m / 4h 这类时长"
                } else if (minV != null && maxV != null && minV > maxV) {
                    lastError = "pacing.min 不能大于 pacing.max"
                } else {
                    val h = LinkedHashMap<String, JsonElement>()
                    if (minS.isNotBlank()) h["min"] = JsonPrimitive(minS)
                    if (maxS.isNotBlank()) h["max"] = JsonPrimitive(maxS)
                    policies["pacing"] = JsonObject(h)
                }
            }
        }

        cur["payload"] = JsonObject(payload)
        cur["policies"] = JsonObject(policies)

        if (lastError.isBlank()) {
            store.updateSchedule(id) { JsonObject(cur) }
            AimLog.info("heartbeat.save", "id" to id, "enabled" to (cur["status"]?.jsonPrimitive?.contentOrNull == "on"))
        }
        return status()
    }

    private fun validClock(s: String, allow24: Boolean): Boolean {
        if (allow24 && s == "24:00") return true
        val m = Regex("^([01]?[0-9]|2[0-3]):([0-5][0-9])$").find(s) ?: return false
        return true
    }

    /** 手动立即运行心跳任务（仍遵守 activeHours，OpenClaw 的 force-run 语义）。 */
    fun runNow(): Boolean {
        val store = storeRef ?: return false
        val id = findJob(store)?.get("id")?.jsonPrimitive?.longOrNull ?: return false
        return Scheduler.fireNow(store, id)
    }

    /** 兼容旧调用：现在由 Scheduler 统一调度，不需要独立心跳线程。 */
    fun tick() {}
}
