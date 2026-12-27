package aaim

import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap

/**
 * 成本实验：把每次模型调用的真实/估算 token 记下来，给「实验」面板做对照。
 *
 * 说明：这里不是账单系统。不同厂商的缓存命中价不同，所以统一折算成
 * 「成本单位」：缓存锚定部分按 0.1 计，未缓存输入按 1，输出按 1。
 * 用来比较「关掉优化」和「打开优化」的相对差距，不用于财务结算。
 */
object CostLab {

    data class S(
        var calls: Int = 0,
        var input: Long = 0,
        var output: Long = 0,
        var anchor: Long = 0,
        var cachedTokens: Long = 0,
        var cost: Double = 0.0,
        var naiveCost: Double = 0.0,
        var costCny: Double = 0.0,
        var pruned: Long = 0,
        var summarySaved: Long = 0,
        var subCalls: Int = 0,
        var subTokens: Long = 0,
        var searchCalls: Int = 0,
        var searchCny: Double = 0.0,
        var lastAt: Long = 0,
    )

    private val bySid = ConcurrentHashMap<String, S>()
    private val global = S()
    /**
     * 上一次请求的消息内容和 token 数。必须按内容比较：新一回合的 ChatMessage
     * 都是重新构造的对象，引用比较会全部失配，导致每轮都把稳定前缀当成未命中。
     */
    private data class Prefix(val keys: List<String>, val tokens: List<Long>)
    private val lastPrefix = ConcurrentHashMap<String, Prefix>()

    fun touch(sid: String) {
        val now = System.currentTimeMillis()
        bySid.computeIfAbsent(sid) { S() }.lastAt = now
        global.lastAt = now
    }

    fun used(sid: String): Long = bySid[sid]?.let { it.input + it.output } ?: 0L
    fun output(sid: String): Long = bySid[sid]?.output ?: 0L

    /**
     * 估算这一轮可被服务商前缀缓存的 token：与上一次请求逐条比较，
     * 公共前缀的 token 之和。比只数 system+tools 更接近真实缓存命中。
     * @param extraTokens 工具 schema 等不在 messages 里的固定前缀。
     */
    fun prefixFor(sid: String, msgs: List<*>, extraTokens: Int = 0): Long {
        // 每次模型请求都会走到这里。历史很长时，原实现会对**每一条消息**
        // 调用 3 次 toString 并重新分词；80 步工具循环里会反复扫完整历史，
        // 用户看到的就是“每次模型请求先卡几秒”。
        // 现在只把每条消息 toString 一次，并复用上一条请求相同前缀的 token 数，
        // 只有新增/变化的消息才重新分词。
        val prev = lastPrefix[sid]
        val keys = ArrayList<String>(msgs.size)
        val tok = ArrayList<Long>(msgs.size)
        var common = 0L
        var prefixOpen = prev != null
        for (i in msgs.indices) {
            val msg = msgs[i]
            val content = msg?.toString().orEmpty()
            keys.add(content)
            if (prefixOpen && prev != null && i < prev.keys.size && content == prev.keys[i]) {
                val old = prev.tokens[i]
                tok.add(old)
                common += old
            } else {
                prefixOpen = false
                tok.add(ContextCompress.countText(content).toLong())
            }
        }
        lastPrefix[sid] = Prefix(keys, tok)
        // 只有第一条消息（稳定系统前缀）真正匹配时，才把工具 schema 算作命中。
        val stableHead = prev != null && msgs.isNotEmpty() && prev.keys.isNotEmpty() && keys[0] == prev.keys[0]
        return (common + if (stableHead) extraTokens.toLong() else 0L)
    }

    fun recordCall(
        sid: String,
        input: Long,
        output: Long,
        anchor: Long,
        naiveInput: Long,
        model: String = "",
        cachedTokens: Long? = null,
    ) {
        val s = bySid.computeIfAbsent(sid) { S() }
        val peak = Pricing.isPeakNow()
        val rate = if (model.isNotBlank()) Pricing.rate(model, peak) else null
        val deepSeek = rate != null && Pricing.isDeepSeek(model)
        // 成本单位统一以“缓存未命中的输入”为 1；DeepSeek 按官方价格折算缓存和输出。
        val inputUnit = if (deepSeek) rate!!.input else 1.0
        val cacheUnit = if (deepSeek) rate!!.cached / inputUnit else 0.1
        val outputUnit = if (deepSeek) rate!!.output / inputUnit else 1.0
        listOf(s, global).forEach { it ->
            // 厂商返回了真实缓存命中 token 就用真实值；否则退回本地稳定前缀估算（首次调用无缓存）。
            val cached = if (cachedTokens != null) cachedTokens.coerceIn(0L, input)
                else if (it.calls == 0) 0L else anchor.coerceAtMost(input)
            val uncached = (input - cached).coerceAtLeast(0L)
            it.calls++
            it.input += input
            it.output += output
            it.anchor += anchor
            it.cachedTokens += cached
            it.cost += cached * cacheUnit + uncached + output * outputUnit
            it.naiveCost += naiveInput.coerceAtLeast(input) + output * outputUnit
            it.lastAt = System.currentTimeMillis()
        }
    }

    /** 追加一轮模型调用的人民币估算。 */
    fun recordCny(sid: String, cost: Double) {
        if (cost <= 0.0) return
        listOf(bySid.computeIfAbsent(sid) { S() }, global).forEach { it.costCny += cost }
    }

    fun cny(sid: String): Double = bySid[sid]?.costCny ?: 0.0

    /** DeepSeek Search API：文本/图片搜索同价，每 1000 次成功且非空请求 ¥5。 */
    const val SEARCH_COST_PER_CALL: Double = 0.005
    fun recordSearch(sid: String, calls: Int = 1) {
        if (calls <= 0) return
        val add = calls * SEARCH_COST_PER_CALL
        listOf(bySid.computeIfAbsent(sid) { S() }, global).forEach {
            it.searchCalls += calls
            it.searchCny += add
            it.costCny += add
        }
    }

    fun recordPrune(sid: String, tokens: Long) {
        if (tokens <= 0) return
        listOf(bySid.computeIfAbsent(sid) { S() }, global).forEach {
            it.pruned += tokens
            it.lastAt = System.currentTimeMillis()
        }
    }

    fun recordSummary(sid: String, tokens: Long) {
        if (tokens <= 0) return
        listOf(bySid.computeIfAbsent(sid) { S() }, global).forEach {
            it.summarySaved += tokens
            it.lastAt = System.currentTimeMillis()
        }
    }

    fun recordSub(tokens: Long) {
        global.subCalls++
        global.subTokens += tokens.coerceAtLeast(0)
        global.lastAt = System.currentTimeMillis()
    }

    fun reset(sid: String? = null) {
        if (sid == null) {
            bySid.clear()
            lastPrefix.clear()
            val g = global
            g.calls = 0; g.input = 0; g.output = 0; g.anchor = 0
            g.cost = 0.0; g.naiveCost = 0.0; g.costCny = 0.0; g.pruned = 0; g.summarySaved = 0
            g.subCalls = 0; g.subTokens = 0; g.searchCalls = 0; g.searchCny = 0.0; g.lastAt = 0
        } else {
            bySid.remove(sid)
            lastPrefix.remove(sid)
        }
    }

    /** 粗略估算一组聊天消息的 token，用于子 agent 的上下文预算和实验对照。 */
    fun estimateChat(msgs: List<Any>): Long =
        msgs.sumOf { (it.toString().length / 4).toLong() }

    fun summary(sid: String? = null, model: String = "", usdRate: Double = 7.2): JsonObject {
        val fx = usdRate.coerceIn(1.0, 20.0)
        val s = if (sid.isNullOrBlank()) global else bySid[sid] ?: S()
        val savings = if (s.naiveCost > 0) ((1.0 - s.cost / s.naiveCost) * 100.0) else 0.0
        val peak = Pricing.isPeakNow()
        val rate = if (model.isNotBlank()) Pricing.rate(model, peak) else null
        val hitRate = if (s.input > 0) s.cachedTokens * 100.0 / s.input else 0.0
        return buildJsonObject {
            put("input_cached", s.cachedTokens)
            put("hit_rate", "%.1f".format(java.util.Locale.US, hitRate))
            if (rate != null) {
                put("price_currency", if (Pricing.isDeepSeek(model)) "CNY" else "CNY(估)")
                put("price_input", Pricing.fmtRate(rate.input))
                put("price_output", Pricing.fmtRate(rate.output))
                put("price_cached", Pricing.fmtRate(rate.cached))
                put("price_source", Pricing.source(model))
                put("price_input_usd", Pricing.fmtRate(rate.input / fx))
                put("price_cached_usd", Pricing.fmtRate(rate.cached / fx))
                put("price_output_usd", Pricing.fmtRate(rate.output / fx))
            }
            put("ok", true)
            put("calls", s.calls)
            put("input", s.input)
            put("output", s.output)
            put("anchor", s.anchor)
            put("pruned", s.pruned)
            put("summary_saved", s.summarySaved)
            put("sub_calls", global.subCalls)
            put("sub_tokens", global.subTokens)
            put("search_calls", s.searchCalls)
            put("search_cny", "%.6f".format(s.searchCny))
            put("cost_units", "%.1f".format(s.cost))
            put("naive_units", "%.1f".format(s.naiveCost))
            put("cost_cny", "%.6f".format(s.costCny))
            put("usd_rate", fx)
            put("cost_usd", "%.6f".format(s.costCny / fx))
            put("peak", peak)
            put("price_window", if (peak) "高峰" else "空闲")
            put("saved_pct", "%.1f".format(savings.coerceIn(0.0, 99.9)))
            put("last_at", s.lastAt)
        }
    }
}
