package aaim

import kotlinx.serialization.json.*
import java.io.File

/**
 * 零外部依赖的核心逻辑自测（./gradlew selfTest，离线可跑）。
 * 覆盖：渐进式历史精简与前缀缓存稳定性、官方峰谷定价、输出落盘与界面预览、配置默认值。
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
            testPricing()
            testToolOutput()
            testConfig()
            testSilenceTokens()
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
