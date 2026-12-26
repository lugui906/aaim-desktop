package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 会话转录与可搜索索引。
 *
 * 每次 Agent 回合（网页对话、自动化任务、心跳、渠道消息）都落一份 JSONL 转录到
 *   ~/.aaim/transcripts/yyyyMMdd/<runId>.jsonl
 * 并在 ~/.aaim/transcripts-index.jsonl 追加一行元数据（id/kind/title/session/时间/摘要）。
 * search() 同时搜索转录、长期记忆 memory.md 和历史会话文件，给模型 / API 用。
 */
object Transcripts {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val root = File(home, "transcripts").apply { mkdirs() }
    private val indexFile = File(home, "transcripts-index.jsonl")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val tsFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    class Recorder internal constructor(
        val id: String,
        val kind: String,
        val title: String,
        val session: String,
        val file: File,
        private val startedAt: Long,
    ) {
        private val lock = Any()
        private val visible = StringBuilder()
        @Volatile private var closed = false

        /** 记录一行原始输出（包含 aim_ 协议行或正文）。 */
        fun feed(line: String) {
            if (closed || line.isEmpty()) return
            val t = line.trim()
            val entry = buildJsonObject {
                put("ts", System.currentTimeMillis())
                put("line", line)
                if (t.startsWith("{\"aim_")) {
                    val ev = runCatching { json.parseToJsonElement(t) as? JsonObject }.getOrNull()
                    ev?.keys?.firstOrNull()?.let { put("event", it.removePrefix("aim_")) }
                }
            }
            synchronized(lock) { runCatching { file.appendText(entry.toString() + "\n") } }
            if (!t.startsWith("{\"aim_") && t != "\n") collectText(line)
        }

        /** 累积给摘要/搜索用的可见文本（不含协议事件）。 */
        fun collectText(line: String) {
            synchronized(lock) {
                if (visible.length < 500_000) visible.append(line)
            }
        }

        fun finish(status: String, summary: String = "", extra: JsonObject = JsonObject(emptyMap())) {
            if (closed) return
            closed = true
            val end = System.currentTimeMillis()
            val text = synchronized(lock) { visible.toString() }
            val meta = buildJsonObject {
                put("id", id); put("kind", kind); put("title", title); put("session", session)
                put("started", tsFmt.format(Date(startedAt)))
                put("ts", startedAt); put("ms", end - startedAt)
                put("status", status); put("summary", summary.take(4000))
                put("chars", text.length); put("path", file.absolutePath)
                extra.forEach { (k, v) -> put(k, v) }
            }
            runCatching { indexFile.appendText(meta.toString() + "\n") }
            runCatching { File(file.parentFile, "$id.meta.json").writeText(meta.toString()) }
        }
    }

    fun begin(kind: String, title: String, session: String = ""): Recorder {
        val now = Date()
        val day = dayFmt.format(now)
        val id = "$day-${UUID.randomUUID().toString().take(8)}"
        val dir = File(root, day).apply { mkdirs() }
        val f = File(dir, "$id.jsonl")
        val started = System.currentTimeMillis()
        runCatching {
            File(dir, "$id.meta.json").writeText(buildJsonObject {
                put("id", id); put("kind", kind); put("title", title); put("session", session)
                put("started", tsFmt.format(now)); put("ts", started); put("status", "running")
                put("path", f.absolutePath)
            }.toString())
        }
        return Recorder(id, kind, title, session, f, started)
    }

    /** 最近转录记录（读索引，新的在前）。 */
    fun recent(limit: Int = 50): JsonArray {
        val rows = ArrayList<JsonObject>()
        runCatching {
            if (indexFile.isFile) {
                indexFile.readLines(Charsets.UTF_8).takeLast(2000).forEach { l ->
                    runCatching { json.parseToJsonElement(l) as? JsonObject }.getOrNull()?.let { rows.add(it) }
                }
            }
        }
        // 也把尚未写入索引的 ".meta.json" 补上
        if (rows.size < limit) {
            val seen = rows.mapNotNull { it["id"]?.jsonPrimitive?.contentOrNull }.toHashSet()
            runCatching {
                root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.take(7)
                    ?.forEach { d ->
                        d.listFiles()?.filter { it.name.endsWith(".meta.json") }?.forEach { f ->
                            val o = runCatching {
                                json.parseToJsonElement(f.readText()) as? JsonObject
                            }.getOrNull() ?: return@forEach
                            val id = o["id"]?.jsonPrimitive?.contentOrNull
                            if (id != null && seen.add(id)) rows.add(o)
                        }
                    }
            }
        }
        return JsonArray(rows.sortedByDescending {
            it["ts"]?.jsonPrimitive?.longOrNull ?: 0L
        }.take(limit.coerceIn(1, 500)))
    }

    /** 取某一 run 的元数据 + 原始转录行。 */
    fun get(id: String): JsonObject? {
        if (id.isBlank() || id.contains("..") || id.contains("/") || id.contains("\\")) return null
        val day = id.substringBefore('-')
        val dir = File(root, day)
        val metaFile = File(dir, "$id.meta.json")
        val jsonl = File(dir, "$id.jsonl")
        if (!metaFile.isFile && !jsonl.isFile) return null
        val meta = runCatching {
            json.parseToJsonElement(metaFile.readText()) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap())
        val lines = runCatching {
            if (jsonl.isFile) jsonl.readLines(Charsets.UTF_8).takeLast(2000) else emptyList()
        }.getOrDefault(emptyList())
        return buildJsonObject {
            meta.forEach { (k, v) -> put(k, v) }
            put("lines", JsonArray(lines.mapNotNull { l ->
                runCatching { json.parseToJsonElement(l) }.getOrNull()
            }))
        }
    }

    private fun snippet(text: String, at: Int, q: String): String {
        val a = (at - 60).coerceAtLeast(0)
        val b = (at + q.length + 100).coerceAtMost(text.length)
        return (if (a > 0) "…" else "") + text.substring(a, b).replace("\n", " ") + (if (b < text.length) "…" else "")
    }

    /** 把转录里的一行原始记录转成给人/搜索看的文本（去掉协议 JSON 噪音）。 */
    private fun readableTranscriptLine(raw: String): String {
        val t = raw.trim()
        if (t.isEmpty()) return ""
        if (!t.startsWith("{\"aim_")) return raw.replace("\n", " ")
        val o = runCatching { json.parseToJsonElement(t) as? JsonObject }.getOrNull() ?: return ""
        (o["aim_tool"] as? JsonObject)?.let { tool ->
            val name = tool["tool"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val out = tool["output"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return "$name → ${out.take(800)}"
        }
        (o["aim_tool_start"] as? JsonObject)?.let { return "" }
        (o["aim_notice"] as? JsonObject)?.let {
            return it["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        (o["aim_think"] as? JsonPrimitive)?.let { return it.contentOrNull.orEmpty() }
        (o["aim_suggest"] as? JsonObject)?.let {
            return it["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        return ""
    }

    /**
     * 搜索：转录（最近 300 个文件）、长期记忆 memory.md、历史会话（最近 150 个）。
     * 返回 [{kind,id,title,time,snippet,path}]。
     */
    fun search(q: String, limit: Int = 20): JsonArray {
        val query = q.trim()
        if (query.isEmpty()) return JsonArray(emptyList())
        val ql = query.lowercase(Locale.ROOT)
        val out = ArrayList<JsonObject>()
        val cap = limit.coerceIn(1, 100)

        // 1) transcripts
        runCatching {
            val files = ArrayList<File>()
            root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.forEach { d ->
                d.listFiles()?.filter { it.isFile && it.name.endsWith(".jsonl") }
                    ?.sortedByDescending { it.lastModified() }?.forEach { files.add(it) }
            }
            for (f in files.take(300)) {
                if (out.size >= cap) break
                if (f.length() > 8_000_000) continue
                // 逐行解析成可读文本再找，避免片段里全是 JSON 转义噪音。
                val matched = runCatching {
                    var found: String? = null
                    f.bufferedReader(Charsets.UTF_8).use { br ->
                        while (true) {
                            val raw = br.readLine() ?: break
                            val entry = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                            val line = entry?.get("line")?.jsonPrimitive?.contentOrNull ?: raw
                            val text = readableTranscriptLine(line)
                            if (text.isBlank()) continue
                            val at = text.lowercase(Locale.ROOT).indexOf(ql)
                            if (at >= 0) {
                                found = snippet(text, at, query)
                                break
                            }
                        }
                    }
                    found
                }.getOrNull()
                if (matched != null) {
                    val id = f.name.removeSuffix(".jsonl")
                    val meta = runCatching {
                        json.parseToJsonElement(File(f.parentFile, "$id.meta.json").readText()) as? JsonObject
                    }.getOrNull()
                    out.add(buildJsonObject {
                        put("kind", "transcript"); put("id", id)
                        put("title", meta?.get("title")?.jsonPrimitive?.contentOrNull ?: "")
                        put("runKind", meta?.get("kind")?.jsonPrimitive?.contentOrNull ?: "")
                        put("time", meta?.get("started")?.jsonPrimitive?.contentOrNull ?: tsFmt.format(Date(f.lastModified())))
                        put("snippet", matched)
                        put("path", f.absolutePath)
                    })
                }
            }
        }

        // 2) 长期记忆
        runCatching {
            val mf = File(home, "memory.md")
            if (mf.isFile && out.size < cap) {
                mf.readLines(Charsets.UTF_8).forEachIndexed { i, line ->
                    if (out.size < cap && line.lowercase(Locale.ROOT).contains(ql)) {
                        out.add(buildJsonObject {
                            put("kind", "memory"); put("id", "memory.md:$i")
                            put("title", "长期记忆")
                            put("time", tsFmt.format(Date(mf.lastModified())))
                            put("snippet", line.trim().take(300))
                            put("path", mf.absolutePath)
                        })
                    }
                }
            }
        }

        // 3) 历史会话
        runCatching {
            val sdir = File(home, "history/sessions")
            val files = sdir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
                ?.sortedByDescending { it.lastModified() }?.take(150) ?: emptyList()
            for (f in files) {
                if (out.size >= cap) break
                if (f.length() > 8_000_000) continue
                val text = runCatching { f.readText(Charsets.UTF_8) }.getOrNull() ?: continue
                val at = text.lowercase(Locale.ROOT).indexOf(ql)
                if (at >= 0) {
                    val title = runCatching {
                        (json.parseToJsonElement(text) as? JsonObject)
                            ?.get("title")?.jsonPrimitive?.contentOrNull
                    }.getOrNull().orEmpty()
                    out.add(buildJsonObject {
                        put("kind", "history"); put("id", f.name.removeSuffix(".json"))
                        put("title", title)
                        put("time", tsFmt.format(Date(f.lastModified())))
                        put("snippet", snippet(text, at, query))
                        put("path", f.absolutePath)
                    })
                }
            }
        }
        return JsonArray(out)
    }
}
