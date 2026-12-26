package aaim

import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicLong

/**
 * 外部注入（选中文本 / 右键菜单 / 快捷键）——与桌面版 Chinai3 的
 * `/api/inject*` 同一套字段：label / prompt / files / target。
 *
 * 注入不直接执行，而是等下一次 /api/chat 时前置到最后一条用户消息；
 * 这样刷新、切会话都不会丢。
 */
object Inject {

    private val seq = AtomicLong(0)
    @Volatile private var payload: JsonObject? = null
    private val lock = Any()

    fun set(o: JsonObject) {
        synchronized(lock) {
            payload = o
            seq.incrementAndGet()
        }
    }

    fun clear() {
        synchronized(lock) { payload = null }
    }

    fun status(): JsonObject = synchronized(lock) {
        val p = payload
        val files = p?.get("files") as? JsonArray ?: JsonArray(emptyList())
        buildJsonObject {
            put("pending", p != null)
            put("seq", seq.get())
            put("label", p?.get("label")?.jsonPrimitive?.contentOrNull ?: "")
            put("target", p?.get("target")?.jsonPrimitive?.contentOrNull ?: "")
            put("files", files)
            put("count", files.size)
        }
    }

    /** 取走一次（消费后清空，避免每条消息都重复带上）。 */
    fun take(): JsonObject? = synchronized(lock) {
        val p = payload
        payload = null
        p
    }

    /** 把注入内容拼成要前置给模型的文本。 */
    fun render(p: JsonObject): String {
        val label = p["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val prompt = p["prompt"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val files = (p["files"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        if (label.isBlank() && prompt.isBlank() && files.isEmpty()) return ""
        val sb = StringBuilder()
        if (label.isNotBlank()) sb.append("【").append(label).append("】\n")
        if (prompt.isNotBlank()) sb.append(prompt).append("\n")
        if (files.isNotEmpty()) sb.append("附件：").append(files.joinToString("、")).append("\n")
        return sb.toString()
    }
}
