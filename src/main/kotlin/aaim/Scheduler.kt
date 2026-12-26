package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 触发 / 日程系统：命中条件就把任务投进收件箱——GUI 本来就是"收到消息就跑一轮"，
 * 所以日程、局域网、AI 自我唤醒共用同一条执行路径。
 *
 * 支持的条件类型（condition.type）：
 *   time     HH:MM          每天这个时刻（一次）
 *   cron     分 时 日 月 周  按 cron 表达式
 *   event    窗口标题        切到该窗口时（同一窗口只触发一次）
 *   boot     N（秒）         系统开机后第 N 秒（进程重启不影响）
 *   startup  N（秒）         本进程启动后 N 秒
 *   proc     进程名          该进程"从存在变为不存在"时（等它跑完）
 *   script   shell 命令      定期执行，退出码 0 时触发（AI 自定义检测）
 *   interval 30s / 5m / 1h   每隔这么久触发一次
 */
object Scheduler {

    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val json = Json { ignoreUnknownKeys = true }

    /** Main 启动时注入，供 AI 的 wakeLater 工具创建任务。 */
    @Volatile private var storeRef: Store? = null
    @Volatile private var platformRef: Platform? = null

    /** 本进程启动时刻，给 startup 条件用。 */
    private val startedAt = System.currentTimeMillis()

    /** 触发后回填到 record 里的时间戳（毫秒），用于 interval / 去重。 */
    private const val KEY_LAST_MS = "lastFiredMs"

    fun start(store: Store, platform: Platform) {
        storeRef = store
        platformRef = platform
        Thread({
            while (true) {
                runCatching { tick(store, platform) }
                    .onFailure { AimLog.error("scheduler.tick", "err" to it.message) }
                Thread.sleep(20_000)
            }
        }, "aaim-scheduler").apply { isDaemon = true }.start()
    }

    // ---------------------------------------------------------------- 主循环

    private fun tick(store: Store, platform: Platform) {
        val nowMs = System.currentTimeMillis()
        val now = fmt.format(Date(nowMs))
        val hhmm = now.substringAfter(' ')
        val cal = java.util.Calendar.getInstance()
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK) - 1
        val dom = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val mon = cal.get(java.util.Calendar.MONTH) + 1

        store.schedule().forEach { el ->
            val o = el.jsonObject
            if (!Automation.isActiveJob(o)) return@forEach
            val cond = o["condition"]?.jsonObject ?: return@forEach
            val type = cond["type"]?.jsonPrimitive?.contentOrNull ?: "time"
            val whenStr = cond["when"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val last = o["lastFired"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val lastMs = o[KEY_LAST_MS]?.jsonPrimitive?.longOrNull ?: 0L

            var eventTag: String? = null
            var meta: Map<String, JsonElement> = emptyMap()

            val due = when (type) {
                // ---- 每天固定时刻：同一分钟只触发一次 ----
                "time" -> last != now && whenStr == hhmm

                // ---- cron ----
                "cron" -> last != now && cronMatch(whenStr, hhmm, dom, mon, dow)

                // ---- 切到某个窗口 ----
                "event" -> {
                    val target = whenStr.removePrefix("open_app:").trim().lowercase()
                    val active = runCatching { platform.activeWindow() }.getOrDefault("")
                        .lowercase().trim()
                    eventTag = "event:$active"
                    target.isNotBlank() && active.isNotBlank() &&
                        active.contains(target) && last != eventTag
                }

                // ---- 系统开机后第 N 秒（一次性）----
                "boot" -> {
                    val want = parseDurationSec(whenStr)
                    val up = systemUptimeSec()
                    want > 0 && up > 0 && up >= want && lastMs == 0L
                }

                // ---- 本进程启动后 N 秒（一次性）----
                "startup" -> {
                    val want = parseDurationSec(whenStr)
                    val elapsed = (nowMs - startedAt) / 1000
                    want > 0 && elapsed >= want && lastMs == 0L
                }

                // ---- 等某个进程跑完（从有到无）----
                "proc" -> {
                    if (whenStr.isBlank()) false else {
                        val alive = processAlive(whenStr)
                        val seen = o["seen"]?.jsonPrimitive?.booleanOrNull ?: false
                        if (alive && !seen) {
                            // 第一次看到它：记一笔，等它消失
                            meta = mapOf("seen" to JsonPrimitive(true))
                            false
                        } else if (!alive && seen) {
                            meta = mapOf("seen" to JsonPrimitive(false))
                            true
                        } else false
                    }
                }

                // ---- AI 自定义检测脚本：退出码 0 触发 ----
                "script" -> {
                    if (whenStr.isBlank()) false else {
                        // 同一秒内不重复跑，避免 tick 抖动导致脚本被连打
                        val minGapMs = (cond["min_gap_sec"]?.jsonPrimitive?.intOrNull ?: 20) * 1000L
                        if (nowMs - lastMs < minGapMs) false
                        else runScript(whenStr)
                    }
                }

                // ---- 每隔 N 时间触发（周期性）----
                "interval" -> {
                    val periodMs = parseDurationSec(whenStr) * 1000L
                    val pacingNext = o["pacingNextMs"]?.jsonPrimitive?.longOrNull ?: 0L
                    periodMs > 0 && (if (pacingNext > 0) nowMs >= pacingNext else (lastMs == 0L || nowMs - lastMs >= periodMs))
                }

                else -> false
            }
            if (!due) {
                // 只更新"状态类"字段（proc 的 seen），不算触发
                if (meta.isNotEmpty()) {
                    val id = o["id"]?.jsonPrimitive?.longOrNull
                    if (id != null) store.updateSchedule(id) { cur ->
                        JsonObject(cur.toMutableMap() + meta)
                    }
                }
                return@forEach
            }

            val id = o["id"]?.jsonPrimitive?.longOrNull ?: return@forEach
            // OpenClaw 监控策略：activeHours（活跃时段）与 idleOnly（全 agent 空闲才跑）
            if (!Automation.inActiveHours(o, nowMs)) {
                if (type == "interval" || type == "cron") {
                    // every/cron 在窗口外跳过本次槽位，不写运行历史；at/time 等一次性的任务等窗口打开
                    store.updateSchedule(id) { cur ->
                        JsonObject((cur.toMutableMap() + mapOf(
                            "lastFired" to JsonPrimitive(eventTag ?: now),
                            KEY_LAST_MS to JsonPrimitive(nowMs),
                            "result" to JsonPrimitive("已跳过：非活跃时段"),
                        ) + meta) - "pacingNextMs")
                    }
                    AimLog.info("scheduler.skip.active_hours", "id" to id, "type" to type)
                }
                return@forEach
            }
            if (Automation.idleOnly(o) && !AaimActivity.idle()) {
                AimLog.info("scheduler.defer.idle_only", "id" to id, "chats" to AaimActivity.chats())
                return@forEach
            }
            val title = o["title"]?.jsonPrimitive?.contentOrNull ?: "日程"
            val task = Automation.payloadMessage(o)
            if (task.isBlank()) return@forEach

            // 一次性条件：触发后置 done；周期性条件：只更新时间
            val once = type in setOf("time", "cron", "event", "boot", "startup", "proc", "script")
            val label = when (type) {
                "boot" -> "开机后 ${whenStr}s"
                "startup" -> "启动后 ${whenStr}s"
                "proc" -> "进程 ${whenStr} 已结束"
                "script" -> "检测脚本命中"
                "interval" -> "周期 ${whenStr}"
                else -> if (eventTag != null) "已触发：${eventTag.removePrefix("event:")}" else "已触发 $hhmm"
            }
            AimLog.info("scheduler.fire", "title" to title, "type" to type, "when" to whenStr)

            store.updateSchedule(id) { cur ->
                JsonObject((cur.toMutableMap() + mapOf(
                    "lastFired" to JsonPrimitive(eventTag ?: now),
                    KEY_LAST_MS to JsonPrimitive(nowMs),
                    "result" to JsonPrimitive(label),
                    "status" to JsonPrimitive(if (once) "done" else "on"),
                ) + meta) - "pacingNextMs")
            }
            if (Automation.headless()) {
                // 常驻执行：后端直接跑 Agent 回合（不依赖浏览器窗口），写运行历史/transcript 并投递。
                Automation.enqueue(store, id, label)
            } else {
                // 兼容旧行为：投进收件箱，由打开的前端执行。
                Lan.push(if (type == "time" || type == "cron" || type == "event") "日程" else "唤醒", "【$title】$task")
            }
        }
    }

    // ---------------------------------------------------------------- 辅助

    /** "90" / "90s" / "5m" / "2h" / "1d" → 秒。纯数字按秒。 */
    fun parseDurationSec(s: String): Long {
        val t = s.trim().lowercase()
        if (t.isEmpty()) return 0
        val m = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*([smhd]?)$").find(t) ?: return 0
        val n = m.groupValues[1].toDoubleOrNull() ?: return 0
        return when (m.groupValues[2]) {
            "m" -> (n * 60).toLong()
            "h" -> (n * 3600).toLong()
            "d" -> (n * 86400).toLong()
            else -> n.toLong()
        }
    }

    /** 系统开机至今的秒数；拿不到返回 0。 */
    private fun systemUptimeSec(): Long {
        // Linux：/proc/uptime 第一列就是秒
        runCatching {
            val f = File("/proc/uptime")
            if (f.isFile) {
                val s = f.readText().trim().substringBefore(' ').toDoubleOrNull()
                if (s != null && s > 0) return s.toLong()
            }
        }
        // Windows / 其它：用 PowerShell 算
        runCatching {
            val p = ProcessBuilder(
                "powershell", "-NoProfile", "-Command",
                "[int]((Get-Date) - (Get-CimInstance Win32_OperatingSystem).LastBootUpTime).TotalSeconds"
            ).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            if (p.waitFor(6, java.util.concurrent.TimeUnit.SECONDS)) {
                out.toLongOrNull()?.let { if (it > 0) return it }
            } else p.destroyForcibly()
        }
        return 0
    }

    /** 进程名是否在跑（不区分大小写，忽略 .exe 后缀差异）。 */
    private fun processAlive(name: String): Boolean {
        val want = name.trim().lowercase().removeSuffix(".exe")
        if (want.isEmpty()) return false
        return runCatching {
            ProcessHandle.allProcesses().anyMatch { ph ->
                val cmd = ph.info().command().orElse("")
                val cmdName = cmd.substringAfterLast('/').substringAfterLast('\\')
                    .lowercase().removeSuffix(".exe")
                cmdName == want || cmdName.startsWith(want)
            }
        }.getOrDefault(false)
    }

    /** 跑 AI 给的检测脚本，退出码 0 = 命中。超时 10 秒。 */
    private fun runScript(cmd: String): Boolean {
        val isWin = System.getProperty("os.name").lowercase().contains("win")
        val pb = if (isWin) ProcessBuilder("cmd", "/c", cmd)
        else ProcessBuilder("bash", "-c", cmd)
        pb.directory(File(System.getProperty("user.home")))
        val p = runCatching { pb.redirectErrorStream(true).start() }.getOrNull() ?: return false
        // 输出必须读掉，否则管道写满会把脚本卡死
        val sink = Thread {
            runCatching { p.inputStream.use { it.readBytes() } }
        }.apply { isDaemon = true; start() }
        val done = runCatching {
            p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        }.getOrDefault(false)
        if (!done) {
            runCatching { p.destroyForcibly() }
            AimLog.warn("scheduler.script.timeout", "cmd" to cmd.take(120))
            return false
        }
        sink.join(300)
        return runCatching { p.exitValue() == 0 }.getOrDefault(false)
    }

    // 极简 cron：支持 星号、步进、数字、逗号列表（分 时 日 月 周）。
    fun cronMatch(expr: String, hhmm: String, dom: Int, mon: Int, dow: Int): Boolean {
        val f = expr.trim().split(Regex("\\s+"))
        if (f.size != 5) return false
        val minute = hhmm.substringAfter(':').toIntOrNull() ?: return false
        val hour = hhmm.substringBefore(':').toIntOrNull() ?: return false
        return field(f[0], minute, 0, 59) && field(f[1], hour, 0, 23) &&
            field(f[2], dom, 1, 31) && field(f[3], mon, 1, 12) && field(f[4], dow, 0, 6)
    }

    private fun field(pat: String, v: Int, lo: Int, hi: Int): Boolean {
        if (pat == "*") return true
        pat.split(',').forEach { part ->
            if (part.startsWith("*/")) {
                val step = part.drop(2).toIntOrNull() ?: return@forEach
                if (step > 0 && (v - lo) % step == 0) return true
            } else {
                val n = part.toIntOrNull() ?: return@forEach
                if (n == v) return true
            }
        }
        return false
    }

    fun fireNow(store: Store, id: Long): Boolean {
        val o = store.schedule().firstOrNull {
            it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id
        }?.jsonObject ?: return false
        val title = o["title"]?.jsonPrimitive?.contentOrNull ?: "日程"
        val task = Automation.payloadMessage(o)
        if (task.isBlank()) return false
        // 手动 force-run 绕过调度节奏，但仍遵守 activeHours（OpenClaw 语义）
        if (!Automation.inActiveHours(o)) {
            store.updateSchedule(id) { cur ->
                JsonObject(cur.toMutableMap() + mapOf("result" to JsonPrimitive("未执行：非活跃时段")))
            }
            return false
        }
        store.updateSchedule(id) { cur ->
            JsonObject((cur.toMutableMap() + mapOf("result" to JsonPrimitive("手动触发"))) - "pacingNextMs")
        }
        if (Automation.headless()) {
            Automation.enqueue(store, id, "手动触发")
        } else {
            Lan.push("日程", "【$title】$task")
        }
        return true
    }

    // ------------------------------------------------------------ AI 自我唤醒

    /** 单次会话里 AI 最多能排多少条待触发（防止无限自我唤醒）。 */
    private const val MAX_PENDING = 8
    /** 链式唤醒的最大层数。 */
    private const val MAX_DEPTH = 3

    /**
     * AI 在回复最后调用：安排一次未来的自我唤醒。
     *
     * @param trigger boot / startup / time / cron / proc / script / interval
     * @param whenValue 按 trigger 解释：秒数、HH:MM、cron 表达式、进程名、shell 命令、30s/5m/1h
     * @param task    唤醒时要做什么（会当作一条用户消息投给 AI）
     * @param depth   内部用：链式深度，由服务端维护，AI 不需要传
     */
    fun createWake(
        title: String,
        trigger: String,
        whenValue: String,
        task: String,
        depth: Int = 0,
    ): String {
        val store = storeRef ?: return "ERROR: 调度器还没启动，稍后再试"
        if (task.isBlank()) return "ERROR: task 不能为空"
        val t = trigger.trim().lowercase()
        val allowed = setOf("boot", "startup", "time", "cron", "proc", "script", "interval")
        if (t !in allowed) {
            return "ERROR: trigger 只能是 ${allowed.joinToString(" / ")}"
        }
        if (depth > MAX_DEPTH) {
            return "ERROR: 唤醒链式层数已达上限（$MAX_DEPTH 层）。请让用户手动决定下一步，不要继续自我唤醒。"
        }
        // 条件格式校验：早报错比让它永远不触发好
        val w = whenValue.trim()
        when (t) {
            "boot", "startup", "interval" ->
                if (parseDurationSec(w) <= 0) return "ERROR: when 要写成秒数或 30s/5m/1h，收到「$w」"
            "time" ->
                if (!Regex("^[0-2]?[0-9]:[0-5][0-9]$").matches(w)) return "ERROR: when 要写成 HH:MM（例如 08:30）"
            "cron" ->
                if (w.split(Regex("\\s+")).size != 5) return "ERROR: cron 要 5 段：分 时 日 月 周"
            "proc" -> if (w.isBlank()) return "ERROR: when 要写进程名（例如 ffmpeg）"
            "script" -> if (w.isBlank()) return "ERROR: when 要写要执行的检测命令"
        }

        val pending = store.schedule().count {
            Automation.isActiveJob(it.jsonObject)
        }
        if (pending >= MAX_PENDING) {
            return "ERROR: 待触发的任务已有 $pending 条（上限 $MAX_PENDING）。先让用户清理，或等它们触发完。"
        }
        // 同一条不要重复排
        val dup = store.schedule().any { el ->
            val o = el.jsonObject
            Automation.isActiveJob(o) &&
                o["title"]?.jsonPrimitive?.contentOrNull == title &&
                o["condition"]?.jsonObject?.get("type")?.jsonPrimitive?.contentOrNull == t &&
                o["condition"]?.jsonObject?.get("when")?.jsonPrimitive?.contentOrNull == w
        }
        if (dup) return "正在等待中，没有重复创建：$title"

        // 深度信息跟着 task 走：唤醒时下一轮能读到，从而限制链式长度
        val tagged = if (depth > 0) "「唤醒深度 ${depth + 1}/$MAX_DEPTH」\n$task" else task
        val rec = store.addSchedule(buildJsonObject {
            put("title", title.ifBlank { "唤醒" })
            put("task_prompt", tagged)
            put("source", "ai")
            put("depth", depth + 1)
            put("condition", buildJsonObject {
                put("type", t)
                put("when", w)
            })
        })
        val id = rec["id"]?.jsonPrimitive?.longOrNull ?: 0L
        AimLog.info("wake.create", "title" to title, "trigger" to t, "when" to w, "depth" to (depth + 1))
        return "已安排唤醒「${title}」：$t $w（id=$id）"
    }

    /** 当前所有待触发的唤醒，给提示词用，让 AI 知道自己排了什么。 */
    fun pendingWakes(): String {
        val store = storeRef ?: return ""
        val list = store.schedule().filter {
            Automation.isActiveJob(it.jsonObject)
        }.mapNotNull { el ->
            val o = el.jsonObject
            val c = o["condition"]?.jsonObject ?: return@mapNotNull null
            val title = o["title"]?.jsonPrimitive?.contentOrNull ?: "?"
            val type = c["type"]?.jsonPrimitive?.contentOrNull ?: "?"
            val whenV = c["when"]?.jsonPrimitive?.contentOrNull ?: "?"
            "- $title（$type $whenV）"
        }
        return if (list.isEmpty()) "" else list.joinToString("\n")
    }
}
