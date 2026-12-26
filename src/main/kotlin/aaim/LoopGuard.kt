package aaim

/**
 * 重复调用检测。
 *
 * 默认 `allowRepeat = true`：同一工具/同一输出重复多少次都放行。
 * 严格模式只为以后需要时显式开启。
 *
 * 严格模式参考 OpenCode v1 的 DOOM_LOOP_THRESHOLD：同一 tool + 同一 input 连续
 * 重复 3 次警告，6 次停止；同时统计跨步骤总数和相同输出。
 */
class LoopGuard(
    private val allowRepeat: Boolean = true,
    private val warnAt: Int = 3,
    private val abortAt: Int = 6,
) {
    enum class Decision { PROCEED, WARN, ABORT }

    private var lastSignature: String? = null
    private var consecutiveValue = 0
    private val signatureCounts = HashMap<String, Int>()
    private val outputCounts = HashMap<String, Int>()

    private fun verificationTool(name: String): Boolean = name in setOf(
        "sh", "read", "readFile", "grep", "glob",
        "readScreen", "readAllA11y", "screen_tree", "screen_shot", "screen_windows",
        "screenshot", "screenshotOcr", "look", "browserText", "browserEval",
        "hiddenShot", "hiddenDump",
    )

    private fun decide(count: Int, repeated: Int): Decision = when {
        repeated >= abortAt || count >= abortAt + 2 -> Decision.ABORT
        repeated >= warnAt || count >= warnAt -> Decision.WARN
        else -> Decision.PROCEED
    }

    fun record(signature: String): Decision {
        if (allowRepeat) return Decision.PROCEED
        consecutiveValue = if (signature == lastSignature) consecutiveValue + 1 else 1
        lastSignature = signature
        val total = (signatureCounts[signature] ?: 0) + 1
        signatureCounts[signature] = total
        return decide(total, consecutiveValue)
    }

    /** 相同工具返回了同一份内容：常见于反复读文件/截图/跑同一条验证命令。 */
    fun recordOutput(tool: String, output: String): Decision {
        if (allowRepeat || !verificationTool(tool) || output.isBlank()) return Decision.PROCEED
        val key = tool + "|" + output.length + "|" + output.hashCode()
        val total = (outputCounts[key] ?: 0) + 1
        outputCounts[key] = total
        return decide(total, total)
    }

    val consecutiveCount: Int get() = consecutiveValue
    val consecutive: Int get() = consecutiveValue
}
