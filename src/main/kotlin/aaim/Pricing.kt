package aaim

import java.time.Instant
import java.time.ZoneId
import java.util.Locale

/**
 * 按 token 估算人民币费用。
 *
 * DeepSeek 使用官方价格页的“高峰/空闲”两档价格：
 * 北京时间周一至周五 09:00-12:00、14:00-18:00 为高峰，其余为空闲；
 * 周末和中国法定节假日全天为空闲。
 *
 * 其它厂商仍是近似公开牌价，统一显示“≈¥”，不是财务账单。
 * DeepSeek Search API（文本/图片搜索）按成功且非空请求计费：¥5 / 1000 次，见 CostLab.SEARCH_COST_PER_CALL。
 * 价格按 1M token 计，缓存命中价只对支持前缀缓存的模型生效（命中量是本地估算）。
 */
object Pricing {

    data class Rate(
        val input: Double,
        val output: Double,
        val cached: Double = input,
    )

    /** 美元计价厂商统一按这个近似汇率折算；DeepSeek 直接用人民币官方价。 */
    const val USD_CNY = 7.2

    private fun usd(i: Double, o: Double, c: Double = i) = Rate(i * USD_CNY, o * USD_CNY, c * USD_CNY)

    /**
     * 2026 年中国法定节假日。官方规则是“周一至周五（不含法定节假日）”才可能算高峰；
     * 周末即使调休上班也按空闲处理。日期表只覆盖当前版本年份，后续年份需更新。
     */
    private val CN_HOLIDAYS_2026: Set<String> = buildSet {
        addAll(listOf("2026-01-01", "2026-01-02", "2026-01-03"))
        addAll(listOf(
            "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18", "2026-02-19",
            "2026-02-20", "2026-02-21", "2026-02-22", "2026-02-23",
        ))
        addAll(listOf("2026-04-04", "2026-04-05", "2026-04-06"))
        addAll(listOf("2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05"))
        addAll(listOf("2026-06-19", "2026-06-20", "2026-06-21"))
        addAll(listOf("2026-09-25", "2026-09-26", "2026-09-27"))
        addAll(listOf(
            "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
            "2026-10-05", "2026-10-06", "2026-10-07",
        ))
    }

    fun isDeepSeek(model: String): Boolean =
        model.lowercase(Locale.ROOT).contains("deepseek")

    /** 当前是否 DeepSeek 高峰时段（北京时间）。 */
    fun isPeakNow(now: Instant = Instant.now()): Boolean {
        val t = now.atZone(ZoneId.of("Asia/Shanghai"))
        if (t.dayOfWeek.value > 5) return false
        if (t.toLocalDate().toString() in CN_HOLIDAYS_2026) return false
        val minute = t.hour * 60 + t.minute
        return (minute in (9 * 60) until (12 * 60)) || (minute in (14 * 60) until (18 * 60))
    }

    /** DeepSeek 官方人民币价格，单位：元 / 1M token。 */
    private fun deepSeekRate(model: String, peak: Boolean): Rate? {
        val m = model.lowercase(Locale.ROOT)
        if (!m.contains("deepseek")) return null
        // V4-Pro；旧别名 deepseek-pro 也按 Pro 价。flash/chat/reasoner/旧 flash 别名按 Flash 价。
        val pro = m.contains("v4-pro") || (m.contains("pro") && !m.contains("flash"))
        return if (pro) {
            if (peak) Rate(9.0, 27.0, 0.30) else Rate(4.5, 13.5, 0.15)
        } else {
            if (peak) Rate(2.0, 8.0, 0.04) else Rate(1.0, 4.0, 0.02)
        }
    }

    /** 输入/输出/缓存命中，单位：人民币元 / 1M token。 */
    fun rate(model: String, peak: Boolean = isPeakNow()): Rate? {
        deepSeekRate(model, peak)?.let { return it }
        val m = model.lowercase(Locale.ROOT)
        return when {
            // 通义千问：人民币 / 1M
            m.contains("qwen-max") -> Rate(2.4, 9.6)
            m.contains("qwen-plus") -> Rate(0.8, 2.0)
            m.contains("qwen-turbo") -> Rate(0.3, 0.6)
            m.contains("qwen-vl-max") -> Rate(3.0, 9.0)
            m.contains("qwen") -> Rate(2.0, 6.0)

            // Kimi / Moonshot：人民币 / 1M（按公开牌价近似）
            m.contains("kimi-k2") -> Rate(4.0, 16.0)
            m.contains("moonshot-v1-128k") -> Rate(60.0, 60.0)
            m.contains("moonshot-v1-32k") -> Rate(24.0, 24.0)
            m.contains("moonshot-v1-8k") -> Rate(12.0, 12.0)
            m.contains("moonshot") || m.contains("kimi") -> Rate(12.0, 12.0)

            // 智谱 GLM
            m.contains("glm-4.5-air") -> Rate(0.8, 2.0)
            m.contains("glm-4.5") -> Rate(4.0, 16.0)
            m.contains("glm-4-flash") -> Rate(0.0, 0.0)
            m.contains("glm-4-plus") -> Rate(50.0, 50.0)
            m.contains("glm") -> Rate(4.0, 16.0)

            // MiniMax / 百度 / 腾讯 / 讯飞 / 零一 / 百川：近似公开价
            m.contains("minimax") -> Rate(1.0, 8.0)
            m.contains("ernie-speed") -> Rate(0.0, 0.0)
            m.contains("ernie") -> Rate(4.0, 16.0)
            m.contains("hunyuan-turbos") -> Rate(0.8, 2.0)
            m.contains("hunyuan") -> Rate(4.0, 16.0)
            m.contains("spark") -> Rate(0.5, 2.0)
            m.contains("yi-") -> Rate(3.0, 9.0)
            m.contains("baichuan") -> Rate(8.0, 8.0)

            // 常见海外模型：美元牌价 × 7.2
            m.contains("gpt-4o-mini") -> usd(0.15, 0.60)
            m.contains("gpt-4.1-mini") -> usd(0.40, 1.60)
            m.contains("gpt-4o") -> usd(2.50, 10.0)
            m.contains("o4-mini") -> usd(1.10, 4.40)
            m.contains("claude") -> usd(3.0, 15.0)
            m.contains("gemini-2.0-flash") -> usd(0.10, 0.40)
            m.contains("gemini-2.5-pro") -> usd(1.25, 10.0)
            m.contains("gemini") -> usd(0.30, 2.50)
            else -> null
        }
    }

    /** 返回本次调用的人民币估算；不认识的厂商返回 null（界面不显示）。 */
    fun costCny(
        model: String,
        input: Long,
        output: Long,
        cached: Long = 0L,
        peak: Boolean = isPeakNow(),
    ): Double? {
        val r = rate(model, peak) ?: return null
        if (input < 0 || output < 0) return null
        val c = cached.coerceIn(0L, input)
        val uncached = input - c
        return (uncached * r.input + c * r.cached + output * r.output) / 1_000_000.0
    }

    /** 官方价格来源说明；DeepSeek 为当前官方定价页，其它厂商为公开牌价近似。 */
    fun source(model: String): String = when {
        isDeepSeek(model) -> "DeepSeek 官方定价（api-docs.deepseek.com）"
        else -> "公开牌价估算，非实时账单"
    }

    /** 官方单价格式化：1 / 0.02 / 4，不出现多余小数零。 */
    fun fmtRate(v: Double): String = if (v == v.toLong().toDouble()) v.toLong().toString()
        else v.toString().trimEnd('0').trimEnd('.')

    fun fmt(n: Double): String = when {
        n <= 0.0 -> "0"
        n < 0.01 -> "%.4f".format(Locale.US, n)
        n < 1.0 -> "%.3f".format(Locale.US, n)
        else -> "%.2f".format(Locale.US, n)
    }
}
