package aaim

import kotlinx.serialization.json.*
import java.io.File

/**
 * 零外部依赖的核心逻辑自测（./gradlew selfTest，离线可跑）。
 * 覆盖历史精简、上下文压缩、会话保存、计价、工具输出和配置默认值。
 */
object CoreTests {
    private var passed = 0

    private fun check(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError("FAIL: $msg")
        passed++
    }

    private fun histMsg(turn: Int, tool: String, content: String): HistMsg {
        val id = "call_$turn"
        return HistMsg(
            role = "assistant",
            content = "",
            toolCalls = listOf(
                HistToolCall(id = id, name = tool, arguments = """{"path":"/tmp/f$turn.txt","content":"$content"}""")
            ),
            results = mapOf(id to "X".repeat(900)),
        )
    }

    fun runAll() {
        val tmp = File(System.getProperty("java.io.tmpdir"), "aaim-core-tests-${System.nanoTime()}")
        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", tmp.absolutePath)
        try {
            testHistoryThinner()
            testContextPlan()
            testConversationSave(File(tmp, "store"))
            testPricing()
            testToolOutput()
            testConfig()
            testSilenceTokens()
            testTaskMarker()
        } finally {
            System.setProperty("user.home", oldHome)
            tmp.deleteRecursively()
        }
        println("CoreTests: $passed assertions passed")
    }

    private fun testHistoryThinner() {
        fun history(turns: Int): List<HistMsg> {
            val list = ArrayList<HistMsg>()
            for (t in 1..turns) {
                list.add(HistMsg(role = "user", content = "第${t}轮"))
                list.add(histMsg(t, if (t % 2 == 0) "read" else "writeFile", "A".repeat(900)))
            }
            return list
        }
        val h12 = history(12)
        val thin12 = HistoryThinner.thin(h12, keepFullTurns = 2, compactUntilTurns = 5)
        val calls = thin12.flatMap { it.toolCalls }
        check(calls.none { it.id == "call_1" }, "最早纪元应整组删除工具调用与结果")
        val mid = calls.firstOrNull { it.id == "call_4" }
        check(mid != null && mid.arguments.contains("_note") && mid.arguments.contains("/tmp/f4.txt"),
            "刚封存纪元的 writeFile 参数应折成路径占位")
        val fresh = calls.firstOrNull { it.id == "call_11" }
        check(fresh != null && fresh.arguments.length > 800, "未封存纪元工具参数应完整")
        check(thin12 == HistoryThinner.thin(h12, 2, 5), "同一历史精简必须确定性（保前缀缓存）")
        // 纪元内新增轮次不改变任何旧消息，只在纪元切换那一轮改一个纪元
        val thin13 = HistoryThinner.thin(history(13), 2, 5)
        check(thin13.take(thin12.size) == thin12, "纪元内新增一轮时旧前缀必须逐字不变")
    }

    private fun testContextPlan() {
        val history = List(12) { HistMsg("user", "context message $it") }
        val headTokens = ContextCompress.countTokens(history.take(3))
        val prior = ContextCompress.CompressState(3, headTokens, "旧摘要")
        val plan = ContextCompress.plan(history, prior, 1000, fixedTokens = 10, triggerTokens = -1)
        check(plan.base == 3 && plan.summary == prior.summary && !plan.needsSummary,
            "关闭自动压缩时仍应复用已有摘要")
        check(plan.used == 10 + ContextCompress.countTokens(history.drop(3)) +
            ContextCompress.countText(prior.summary), "复用摘要后只统计剩余历史和摘要")
        val compressed = ContextCompress.plan(history, null, 100, keepRecent = 3)
        // 保留条数取决于分词器估算；核心约束是确实压缩且尾部至少留 3 条原文。
        check(compressed.dropFrom == 0 && compressed.dropTo in 1..9 && 12 - compressed.dropTo >= 3,
            "超过预算时应从尾部保留至少三条消息")
        check(ContextCompress.fingerprint(history, 20) == "20:${ContextCompress.countTokens(history)}",
            "指纹前缀长度超过历史条数时应只统计已有消息")
    }

    private fun testConversationSave(dir: File) {
        val store = Store(dir)
        val title = "长标题".repeat(20)
        val full = buildJsonObject {
            put("mid", "reply")
            put("role", "assistant")
            put("content", "完整回答")
            putJsonArray("segs") { add(JsonPrimitive("完整片段")) }
            putJsonObject("usage") { put("output", 10) }
        }
        fun snapshot(vararg messages: JsonObject) = JsonArray(messages.toList())
        val created = store.saveConversationDetailed(null, title, snapshot(full), null, emptySet())
        check(created.created && created.changed && created.rev == 1L, "首次保存应建立会话")
        val retry = store.saveConversationDetailed(created.id, title,
            snapshot(JsonObject(full.entries.reversed().associate { it.key to it.value })), created.rev, emptySet())
        check(!retry.changed && retry.rev == created.rev, "长标题和仅改变 JSON 字段顺序的重试不应写盘")
        val lessComplete = listOf(
            JsonObject(full + ("content" to JsonPrimitive("完整"))),
            JsonObject(full + ("segs" to JsonArray(emptyList()))),
            JsonObject(full - "usage"),
        )
        for (msg in lessComplete) {
            val stale = store.saveConversationDetailed(created.id, title, snapshot(msg), created.rev, emptySet())
            check(!stale.changed && stale.messages == snapshot(full), "旧快照不应覆盖更完整的回答")
        }
        val updated = JsonObject(full + ("content" to JsonPrimitive("修订回答")))
        val tied = store.saveConversationDetailed(created.id, title, snapshot(updated), created.rev, emptySet())
        check(tied.changed && tied.rev == created.rev + 1 && tied.messages == snapshot(updated),
            "完整度相同但内容不同的更新应保存")
        val deleted = store.saveConversationDetailed(created.id, title, snapshot(updated), tied.rev, setOf("reply"))
        check(deleted.changed && deleted.messages.isEmpty(), "显式删除应清除消息")
        val replay = store.saveConversationDetailed(created.id, title, snapshot(full), created.rev, emptySet())
        check(!replay.changed && replay.rev == deleted.rev && replay.messages.isEmpty(), "重放旧快照不应恢复已删除消息")
    }

    private fun testPricing() {
        val flashOff = Pricing.rate("deepseek-flash", peak = false)!!
        val flashPeak = Pricing.rate("deepseek-flash", peak = true)!!
        check(flashOff.input == 1.0 && flashOff.cached == 0.02 && flashOff.output == 4.0, "deepseek-flash 空闲官方价")
        check(flashPeak.input == 2.0 && flashPeak.cached == 0.04 && flashPeak.output == 8.0, "deepseek-flash 高峰官方价")
        val proOff = Pricing.rate("deepseek-v4-pro", peak = false)!!
        check(proOff.input == 4.5 && proOff.cached == 0.15 && proOff.output == 13.5, "deepseek-v4-pro 空闲官方价")
        check(!Pricing.isPeakNow(java.time.Instant.parse("2026-12-26T02:00:00Z")), "北京时间周六上午应为空闲")
        check(Pricing.isPeakNow(java.time.Instant.parse("2026-12-25T02:00:00Z")), "北京时间周五 10:00 应为高峰")
        val cny = Pricing.costCny("deepseek-flash", 2_000_000, 0, 1_000_000, peak = false)
        check(cny != null && kotlin.math.abs(cny - 1.02) < 1e-6, "200 万输入（其中 100 万缓存命中）= 1.02 元")
    }

    private fun testToolOutput() {
        val big = "L".repeat(12_000)
        val capped = ContextCompress.capToolOutputForModel(big, "sh", 800)
        check(capped.startsWith("[完整输出：") && capped.contains(".log"), "超长工具输出应落盘并只回路径")
        val path = capped.removePrefix("[完整输出：").removeSuffix("]")
        check(File(path).readText() == big, "落盘文件应保留完整输出")
        val uiFull = ContextCompress.displayToolOutput(big, "sh")
        check(uiFull == big, "界面默认应显示完整工具结果")
        val uiCap = ContextCompress.displayToolOutput(big, "sh", 1800)
        check(uiCap.length <= 2100 && uiCap.contains("完整 12000 字符"), "配置限幅时应截断并指向完整文件")
    }

    private fun testSilenceTokens() {
        val a = Automation.stripSilenceTokens("AAIM-TASK-DOWN")
        check(a.first && a.second.isEmpty(), "变形状态标记应触发静默，不投递给用户")
        val b = Automation.stripSilenceTokens("发现 2 个中断任务：磁盘清理\nAIM_TASK_DONE")
        check(!b.first && b.second == "发现 2 个中断任务：磁盘清理", "标记行应从可见内容中清除")
    }

    private fun testTaskMarker() {
        check(TaskMarker.detect("正文里提到 AIM_TASK_DONE 但不是结尾") == null,
            "正文引用完成标记不能误判任务完成")
        check(TaskMarker.detect("已处理。\n\nAIM_TASK_DONE") == "done",
            "末行独立完成标记应生效")
        check(TaskMarker.detect("正在等待确认\nAIM_TASK_PENDING: 请确认后继续") == "pending",
            "末行带说明的待办标记应生效")
        check(TaskMarker.detect("AIM_TASK_PENDING") == null,
            "缺少待办说明的标记不能当作有效状态")
        check(TaskMarker.detect("最后以 AIM_TASK_DONE 作为标记说明") == null,
            "正文中引用协议标记不应误判为已完成")
        check(TaskMarker.detect("结果已验证\nAIM_TASK_DONE") == "done",
            "结尾独立完成标记应识别为完成")
        check(TaskMarker.detect("结果待确认\nAIM_TASK_PENDING: 等待用户确认") == "pending",
            "结尾独立待办标记应识别为待处理")
    }

    private fun testConfig() {
        val f = File(System.getProperty("user.home"), ".aaim/test-config.json")
        val cfg = Config(f.path, JsonObject(emptyMap()))
        check(!cfg.compactOldReads, "compact_old_reads 默认 false（read 完整发送）")
        check(cfg.thinOldTools && cfg.thinFullTurns == 2 && cfg.thinCompactTurns == 5, "历史渐进精简默认值")
        check(cfg.costCurrency == "CNY" && cfg.usdCnyRate == 7.2, "成本默认人民币显示、汇率 7.2")
        cfg.save(mapOf("cost_currency" to JsonPrimitive("USD"), "usd_cny_rate" to JsonPrimitive(8.0)))
        check(cfg.costCurrency == "USD" && cfg.usdCnyRate == 8.0, "配置可切换美元与自定义汇率")
    }
}

fun main() = CoreTests.runAll()
