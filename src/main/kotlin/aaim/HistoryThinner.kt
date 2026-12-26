package aaim

import kotlinx.serialization.json.*

/**
 * read/write 历史内容的「按纪元封存」渐进精简（前缀缓存友好）。
 *
 * 为什么不按「距当前轮数」滑动降级：那样每来一轮都会让一批旧消息同时改写，
 * 前缀缓存频繁失效。这里把用户轮次按固定长度（epochSize = compactUntilTurns - keepFullTurns，
 * 默认 3 轮）切成纪元，每个纪元只经过 FULL → COMPACT → DROP 三次单调变化：
 *  - 未封存纪元（最近若干轮）：read/write 参数与结果完整保留；
 *  - 刚封存纪元：write/edit 参数折成路径占位、read 结果折成长度占位（消息与 tool_calls 配对保持）；
 *  - 更早纪元：整组删除工具调用与结果（若该 assistant 有正文，保留正文）。
 *
 * sealed 每 epochSize 轮才 +1，因此连续多轮里所有已封存历史逐字不变，
 * 只有跨纪元那一刻、靠近历史尾部的单个纪元变化一次，缓存命中率稳定。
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
        val keepFull = keepFullTurns.coerceAtLeast(0)
        val epochSize = (compactUntilTurns - keepFull).coerceIn(1, 30)
        val totalUserTurns = list.count { it.role == "user" }
        if (totalUserTurns <= keepFull + epochSize) return list
        val sealed = (totalUserTurns - keepFull) / epochSize
        val out = ArrayList<HistMsg>(list.size)
        var bucket = 0
        for (m in list) {
            if (m.role == "user") bucket++
            val epoch = (bucket - 1) / epochSize
            if (m.role != "assistant" || m.toolCalls.isEmpty()) {
                out.add(m)
                continue
            }
            if (m.toolCalls.none { it.name in CONTENT_TOOLS }) {
                out.add(m)
                continue
            }
            when {
                epoch >= sealed -> out.add(m)                 // 未封存：完整
                epoch >= sealed - 2 -> {                      // 刚封存：占位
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
                else -> {                                     // 更早纪元：整组删除工具调用与结果
                    if (m.content.isNotBlank()) out.add(m.copy(toolCalls = emptyList(), results = emptyMap()))
                }
            }
        }
        return out
    }
}
