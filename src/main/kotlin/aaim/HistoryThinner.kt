package aaim

import kotlinx.serialization.json.*

/**
 * read/write 内容的渐进式精简（缓存友好）。
 *
 * 规则按「用户轮次桶」计算，而不是每次全量改写历史：
 *  - 最近 [keepFullTurns] 轮：read/write 参数与结果完整保留；
 *  - 之后到 [compactUntilTurns] 轮：write/edit 参数折成路径占位，read 结果折成长度占位（不删消息，配对不变）；
 *  - 更早轮次：整组删除 read/write 工具调用与对应结果（若该 assistant 有正文，保留正文）。
 *
 * 每个历史桶越过阈值时只变化一次，之后固定不变；更早的历史消息逐字保持，
 * 因此前缀缓存命中率稳定（只在少数跨阈值的桶处失效），同时随着轮数增大逐渐删除旧内容。
 */
object HistoryThinner {
    private val CONTENT_TOOLS = setOf(
        "read", "readFile", "write", "writeFile", "edit", "editFile", "patch", "appendFile",
    )

    private fun pathOf(args: String): String = runCatching {
        (Json.parseToJsonElement(args) as? JsonObject)?.get("path")?.jsonPrimitive?.contentOrNull?.take(160).orEmpty()
    }.getOrDefault("")

    private fun compactArgs(tool: String, args: String): String {
        if (args.length <= 200) return args
        val p = pathOf(args).replace("\\", "\\\\").replace("\"", "\\\"")
        return if (p.isNotBlank()) {
            """{"path":"$p","_note":"历史 $tool 参数已省略，完整内容见该路径"}"""
        } else {
            """{"_note":"历史 $tool 参数已省略（原 ${args.length} 字符）"}"""
        }
    }

    private fun compactResult(tool: String, text: String): String {
        if (text.length <= 400) return text
        return "[历史 $tool 结果已省略：原 ${text.length} 字符；需要内容请重新调用 read（按需用 offset/limit）]"
    }

    fun thin(
        list: List<HistMsg>,
        keepFullTurns: Int = 2,
        compactUntilTurns: Int = 5,
    ): List<HistMsg> {
        if (list.size < 8) return list
        val full = keepFullTurns.coerceAtLeast(0)
        val compact = compactUntilTurns.coerceAtLeast(full)
        if (compact <= 0) return list
        val totalUserTurns = list.count { it.role == "user" }
        if (totalUserTurns <= full) return list
        val out = ArrayList<HistMsg>(list.size)
        var bucket = 0
        for (m in list) {
            if (m.role == "user") bucket++
            val age = totalUserTurns - bucket
            if (m.role != "assistant" || m.toolCalls.isEmpty()) {
                out.add(m)
                continue
            }
            if (m.toolCalls.none { it.name in CONTENT_TOOLS }) {
                out.add(m)
                continue
            }
            when {
                age <= full -> out.add(m)
                age <= compact -> {
                    val newCalls = m.toolCalls.map { c ->
                        if (c.name in CONTENT_TOOLS) c.copy(arguments = compactArgs(c.name, c.arguments)) else c
                    }
                    val idToName = newCalls.associate { it.id to it.name }
                    val newResults = m.results.mapValues { (id, text) ->
                        val name = idToName[id] ?: ""
                        if (name in CONTENT_TOOLS) compactResult(name, text) else text
                    }
                    out.add(m.copy(toolCalls = newCalls, results = newResults))
                }
                else -> {
                    // 更早轮次整组删除工具调用与结果；有正文则保留正文。
                    if (m.content.isNotBlank()) out.add(m.copy(toolCalls = emptyList(), results = emptyMap()))
                }
            }
        }
        return out
    }
}
