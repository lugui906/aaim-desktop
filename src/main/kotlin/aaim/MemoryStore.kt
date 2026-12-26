package aaim

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 长期记忆。
 *
 * 旧实现把 memory.md 原样截前 4000 字注入系统提示，结果文件越长，
 * 新追加在末尾的记忆越永远进不了新对话；同时 remember() 不限制长度，
 * 模型会把整段回答/命令输出写进去。
 *
 * 这里做三件事：
 *  1. 只保留最近、最有用的一批条目，注入时从**最新**往前取；
 *  2. 每条最多 240 字，写入时自动去重、限量；
 *  3. 文件超过预算时保留最新内容，并留一份 .bak。
 */
object Memory {
    private const val MAX_ENTRY = 240
    private const val MAX_ENTRIES = 120
    // 每回合都随系统提示下发，压到 4000 字符以内，避免长记忆固定吃 token。
    private const val MAX_CHARS = 4_000

    private val lock = Any()

    private fun file(): File =
        File(File(System.getProperty("user.home"), ".aaim"), "memory.md")

    fun readRaw(): String = synchronized(lock) {
        runCatching { file().takeIf { it.isFile }?.readText().orEmpty() }.getOrDefault("")
    }

    /** 把记忆文件里的 bullet / 普通行解析成条目。 */
    fun entries(raw: String = readRaw()): List<String> = raw.split('\n')
        .map { it.trim() }
        .map { it.removePrefix("- ").removePrefix("* ").trim() }
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { clean(it) }
        .filter { it.isNotBlank() }

    private val REQUIREMENT_HINTS = listOf(
        "要求", "必须", "不要", "禁止", "偏好", "习惯", "以后", "统一",
        "默认", "不能", "名字叫", "称呼", "别再", "不得", "优先", "自称",
    )

    /** 判断一条记忆是不是用户的长期硬性要求，而不只是项目背景。 */
    private fun isRequirement(e: String): Boolean =
        REQUIREMENT_HINTS.any { e.contains(it) }

    /** 从旧到新的顺序取最近的条目，超出预算就停。 */
    private fun takeRecent(list: List<String>, maxChars: Int): List<String> {
        if (maxChars <= 0) return emptyList()
        val picked = ArrayList<String>()
        var used = 0
        for (e in list.asReversed()) {
            if (used + e.length + 3 > maxChars && picked.isNotEmpty()) break
            picked.add(e)
            used += e.length + 3
        }
        return picked.asReversed()
    }

    /**
     * 把记忆拆成「用户长期要求」和「普通背景」。
     *
     * 以前的注入顺序只有“最近 12K 字”，混在大量项目事实里的硬性要求会被模型
     * 当成背景资料忽略。现在要求先占预算、单独成块，并明确写成硬约束。
     */
    fun promptSplit(maxChars: Int = MAX_CHARS): Pair<List<String>, List<String>> = synchronized(lock) {
        val all = entries()
        if (all.isEmpty()) return Pair(emptyList(), emptyList())
        val req = all.filter { isRequirement(it) }
        val bg = all.filterNot { isRequirement(it) }
        val reqBudget = minOf(6_000, maxChars * 2 / 3)
        val pickedReq = takeRecent(req, reqBudget)
        val used = pickedReq.sumOf { it.length + 3 }
        val pickedBg = takeRecent(bg, (maxChars - used).coerceAtLeast(0))
        Pair(pickedReq, pickedBg)
    }

    /** 给系统提示注入最新记忆；硬性要求优先保留，再放最近背景。 */
    fun promptBlock(maxChars: Int = MAX_CHARS): String = synchronized(lock) {
        val (req, bg) = promptSplit(maxChars)
        if (req.isEmpty() && bg.isEmpty()) return ""
        buildString {
            if (req.isNotEmpty()) {
                append("\n\n# 用户长期要求（硬约束，必须遵守；不是背景资料）\n")
                req.forEach { append("- ").append(it).append('\n') }
                append("（每次回答或调用工具前先对照；与你的默认习惯/通用最佳实践冲突时，以这些要求为准。只有用户本轮明确改口时才覆盖。同一事项有多条冲突时，以列表中更晚的一条为准。）\n")
            }
            if (bg.isNotEmpty()) {
                append("\n# 长期背景（仅参考，不要当成本轮指令）\n")
                bg.forEach { append("- ").append(it).append('\n') }
            }
            append("（需要补充时调用 remember()；不要复述整段记忆。）")
        }
    }

    /** 设置页/recall 用：给最近内容，不返回整份超大文件。 */
    fun recentText(maxChars: Int = 8_000): String = synchronized(lock) {
        val list = entries()
        if (list.isEmpty()) return ""
        val picked = ArrayList<String>()
        var used = 0
        for (e in list.asReversed()) {
            if (used + e.length + 3 > maxChars && picked.isNotEmpty()) break
            picked.add(e)
            used += e.length + 3
        }
        picked.asReversed().joinToString("\n") { "- $it" }
    }

    /**
     * 写入一条记忆。
     * 多行输入会被拆成最多 3 条短条目；超过 3 行只保留前 3 条，避免模型把整段回答塞进来。
     */
    fun remember(text: String): String = synchronized(lock) {
        val parts = text.split('\n')
            .map { clean(it) }
            .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") }
            .take(3)
        if (parts.isEmpty()) return "内容为空，未写入。"
        val all = entries().toMutableList()
        val before = all.size
        parts.forEach { p -> if (all.none { it.equals(p, ignoreCase = true) }) all.add(p) }
        val compacted = compact(all)
        write(compacted)
        val added = compacted.size - before
        "已记住 ${added.coerceAtLeast(0)} 条（当前 ${compacted.size} 条）。"
    }

    /** 自动摘要写入：最多 5 条，每条自动截断。 */
    fun appendSummary(summary: String): Int = synchronized(lock) {
        val parts = summary.split('\n')
            .map { clean(it) }
            .filter { it.isNotBlank() && !it.startsWith("#") && !it.startsWith("```") }
            .take(5)
        if (parts.isEmpty()) return 0
        val all = entries().toMutableList()
        parts.forEach { p -> if (all.none { it.equals(p, ignoreCase = true) }) all.add(p) }
        write(compact(all))
        parts.size
    }

    /** 手动整理：去重、限量并写回；返回整理后的条目数。 */
    fun compactInPlace(): Int = synchronized(lock) {
        val all = entries()
        if (all.isEmpty()) return 0
        val out = compact(all)
        if (out.size != all.size || out.joinToString("\n") != all.joinToString("\n")) write(out)
        out.size
    }

    private fun clean(raw: String): String {
        var s = raw.trim()
        s = s.removePrefix("- ").removePrefix("* ").trim()
        s = s.replace(Regex("\\s+"), " ")
        if (s.length > MAX_ENTRY) s = s.take(MAX_ENTRY) + "…"
        return s
    }

    private fun compact(list: List<String>): List<String> {
        val seen = HashSet<String>()
        val dedup = ArrayList<String>()
        list.forEach { e ->
            val k = e.lowercase(Locale.getDefault())
            if (seen.add(k)) dedup.add(e)
        }
        var out: List<String> = dedup
        if (out.size > MAX_ENTRIES) out = out.takeLast(MAX_ENTRIES)
        var total = out.sumOf { it.length + 3 }
        while (out.size > 1 && total > MAX_CHARS) {
            total -= out.first().length + 3
            out = out.drop(1)
        }
        return out
    }

    private fun write(lines: List<String>) {
        val f = file()
        f.parentFile?.mkdirs()
        runCatching {
            if (f.isFile && f.length() > 0) {
                f.copyTo(File(f.parentFile, f.name + ".bak"), overwrite = true)
            }
            val text = buildString {
                appendLine("# Memory（Aaim 长期记忆）")
                appendLine()
                lines.forEach { appendLine("- $it") }
            }
            f.writeText(text)
        }
    }

    fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
}
