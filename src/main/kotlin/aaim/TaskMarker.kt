package aaim

import kotlinx.serialization.json.*
import java.io.File

/**
 * 任务完成标记协议：让心跳能可靠区分「已完成」与「被中断/待续」的会话。
 *
 * AI 完成本轮请求时在最终正文最后单独输出 AIM_TASK_DONE；
 * 中断/待确认/还有后续步骤时输出 AIM_TASK_PENDING: <进度与下一步>。
 * 随每回合注入一段简短协议说明（不修改系统提示），历史会话启动时一次性回填标记。
 */
object TaskMarker {
    const val DONE = "AIM_TASK_DONE"
    const val PENDING = "AIM_TASK_PENDING"

    fun detect(text: String?): String? {
        // 标记只在最终正文独立成行时生效；正文中讨论协议/引用示例不能误报完成。
        val lines = text.orEmpty().lineSequence().map { it.trim() }.toList()
        val marker = lines.lastOrNull { it.isNotEmpty() } ?: return null
        if (marker == DONE) return "done"
        if (marker.startsWith("$PENDING:") && marker.length > PENDING.length + 1) return "pending"
        return null
    }

    fun contract(): String = """
【任务状态协议（系统注入，不是用户新要求）】
当你完成用户本轮请求（含必要的执行与验证）时，在最终回复的最后单独一行输出：$DONE
若任务被中断、需要用户确认、或还有未完成的后续步骤，在最后单独一行输出：$PENDING: <一句话当前进度与下一步>。
只放在最终正文最后一行，不要写在思考或工具参数里。心跳巡检会据此定位中断任务。
""".trimIndent()

    /** 扫描历史会话，列出没有完成标记（可能被中断）的会话。 */
    fun interrupted(store: Store, limit: Int = 20): JsonArray {
        val items = ArrayList<JsonObject>()
        store.allSessionFiles().forEach { f ->
                val rec = store.loadSessionFile(f) ?: return@forEach
                val st = stateOf(rec)
                if (st == "done") return@forEach
                val msgs = rec["messages"] as? JsonArray
                val last = msgs?.lastOrNull() as? JsonObject
                val lastAssistant = msgs?.lastOrNull { m ->
                    val o = m as? JsonObject ?: return@lastOrNull false
                    o["role"]?.jsonPrimitive?.contentOrNull == "assistant"
                } as? JsonObject
                items.add(buildJsonObject {
                    put("id", rec["id"] ?: JsonPrimitive(f.name.removeSuffix(".json")))
                    put("title", rec["title"] ?: JsonPrimitive(""))
                    put("time", rec["time"] ?: JsonPrimitive(""))
                    put("state", st)
                    put("reason", when {
                        last?.get("role")?.jsonPrimitive?.contentOrNull == "user" -> "最后一条是用户消息，尚无回复"
                        st == "pending" -> "AI 明确标记任务未完成"
                        else -> "最后回复缺少 $DONE 标记"
                    })
                    put("preview", (lastAssistant?.get("content")?.jsonPrimitive?.contentOrNull ?: "").take(140))
                })
                if (items.size >= limit.coerceIn(1, 100)) return@forEach
        }
        return JsonArray(items)
    }

    /** 依据会话级标记或最后一条 assistant 正文判断状态。 */
    fun stateOf(rec: JsonObject): String {
        rec["task_marker"]?.jsonPrimitive?.contentOrNull?.let { return it }
        val msgs = rec["messages"] as? JsonArray ?: return "interrupted"
        val last = msgs.lastOrNull() as? JsonObject
        val lastAssistant = msgs.lastOrNull { m ->
            val o = m as? JsonObject ?: return@lastOrNull false
            o["role"]?.jsonPrimitive?.contentOrNull == "assistant" &&
                o["content"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() == false
        } as? JsonObject
        val mark = detect(lastAssistant?.get("content")?.jsonPrimitive?.contentOrNull)
        if (mark != null) return mark
        if (last?.get("role")?.jsonPrimitive?.contentOrNull == "user") return "interrupted"
        val complete = last != null && last["role"]?.jsonPrimitive?.contentOrNull == "assistant" &&
            !last["content"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() &&
            (last["tool_calls"] as? JsonArray).isNullOrEmpty()
        return if (complete) "done" else "interrupted"
    }

    /** 一次性回填已有会话：完成态追加 AIM_TASK_DONE，未完成态标为 interrupted。 */
    fun backfill(files: List<Pair<File, JsonObject>>): Int {
        var changed = 0
        files.forEach { (f, rec) ->
            if (rec["task_marker"] != null) return@forEach
            val msgs = rec["messages"] as? JsonArray ?: return@forEach
            if (msgs.isEmpty()) return@forEach
            val st = stateOf(rec)
            val newRec = rec.toMutableMap()
            val newMsgs = JsonArray(msgs.mapIndexed { i, el ->
                val o = el as? JsonObject ?: return@mapIndexed el
                val last = o["role"]?.jsonPrimitive?.contentOrNull == "assistant" &&
                    !o["content"]?.jsonPrimitive?.contentOrNull.isNullOrBlank() &&
                    (o["tool_calls"] as? JsonArray).isNullOrEmpty() && i == msgs.lastIndex
                if (!last) return@mapIndexed el
                val txt = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty().trimEnd()
                if (detect(txt) != null) return@mapIndexed el
                val mark = if (st == "done") DONE else "$PENDING: 任务可能已中断，请确认后续步骤"
                JsonObject(o.toMutableMap() + mapOf(
                    "content" to JsonPrimitive("$txt\n\n$mark"),
                    "task_marker" to JsonPrimitive(st),
                ))
            })
            newRec["messages"] = newMsgs
            newRec["task_marker"] = JsonPrimitive(st)
            runCatching { f.writeText(JsonObject(newRec).toString()) }
            changed++
        }
        return changed
    }
}
