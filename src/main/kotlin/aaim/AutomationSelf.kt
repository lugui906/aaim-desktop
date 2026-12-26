package aaim

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 运行中的自动化任务上下文（OpenClaw 风格的 self-scoped automation 状态）。
 * 工具通过当前 turnId 找到对应的任务上下文，不依赖线程（协程可能切线程）。
 */
object AutomationContext {
    class Ctx(
        val jobId: Long,
        val sessionKey: String,
        var runId: String = "",
        var scratch: String? = null,          // null = 未设置/已清除；"" = 显式空（skipIfScratchEmpty 会跳过模型）
        var scratchRevision: Long = 0L,
        val pacingMinSec: Long? = null,
        val pacingMaxSec: Long? = null,
    ) {
        @Volatile var outcome: String? = null        // no_change / progress / done / blocked / needs_attention
        @Volatile var outcomeSummary: String = ""
        @Volatile var nextCheckSec: Long? = null
    }

    private val byTurn = ConcurrentHashMap<Long, Ctx>()

    fun register(turnId: Long, ctx: Ctx) { byTurn[turnId] = ctx }
    fun unregister(turnId: Long) { byTurn.remove(turnId) }
    fun forTurn(turnId: Long): Ctx? = byTurn[turnId]
}

/** 全局活动状态：idleOnly 任务要等所有前台对话和自动化运行都空闲。 */
object AaimActivity {
    private val activeChats = AtomicInteger(0)
    fun chatStarted() { activeChats.incrementAndGet() }
    fun chatEnded() { activeChats.updateAndGet { if (it > 0) it - 1 else 0 } }
    fun chats(): Int = activeChats.get()
    fun idle(): Boolean = activeChats.get() <= 0 && !Automation.busy()
}
