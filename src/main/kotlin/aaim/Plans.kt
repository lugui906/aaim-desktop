package aaim

import kotlinx.serialization.json.*
import java.io.File

/**
 * 执行计划的持久化存储（~/.aaim/plans.json）。
 *
 * 原来计划只存在 Tools 的内存里：重启就没了，也没法跨对话汇总。
 * 现在按窗口 sid 持久化，首页待办列表可以直接汇总所有未完成的计划步骤。
 */
object Plans {
    data class Step(val text: String, val status: String, val note: String)
    data class Plan(val title: String, val steps: List<Step>)

    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val file = File(home, "plans.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val cache = LinkedHashMap<String, Plan>()
    private var loaded = false

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val obj = runCatching {
            if (file.isFile) json.parseToJsonElement(file.readText()) as? JsonObject else null
        }.getOrNull() ?: return
        obj.forEach { (sid, el) ->
            val po = el as? JsonObject ?: return@forEach
            val title = po["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val steps = (po["steps"] as? JsonArray)?.mapNotNull { se ->
                val so = se as? JsonObject ?: return@mapNotNull null
                val text = so["text"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                Step(
                    text,
                    so["status"]?.jsonPrimitive?.contentOrNull?.takeIf { it in setOf("todo", "doing", "done", "blocked") } ?: "todo",
                    so["note"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            }.orEmpty()
            if (steps.isNotEmpty()) cache[sid] = Plan(title, steps)
        }
    }

    private fun saveLocked() {
        val obj = buildJsonObject {
            cache.forEach { (sid, p) ->
                put(sid, buildJsonObject {
                    put("title", p.title)
                    put("steps", buildJsonArray {
                        p.steps.forEach { s ->
                            add(buildJsonObject {
                                put("text", s.text)
                                put("status", s.status)
                                put("note", s.note)
                            })
                        }
                    })
                })
            }
        }
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "plans.json.tmp-${System.nanoTime()}")
            tmp.writeText(obj.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(obj.toString())
                tmp.delete()
            }
        }
    }

    fun get(sid: String): Plan = synchronized(lock) {
        loadLocked()
        cache[sid] ?: Plan("", emptyList())
    }

    fun setPlan(sid: String, title: String, stepTexts: List<String>) {
        synchronized(lock) {
            loadLocked()
            cache[sid] = Plan(title, stepTexts.map { Step(it, "todo", "") })
            saveLocked()
        }
    }

    /** 更新某一步（index 为 0 基）；越界返回 false。 */
    fun updateStep(sid: String, index: Int, status: String?, note: String?): Boolean {
        synchronized(lock) {
            loadLocked()
            val p = cache[sid] ?: return false
            if (index !in p.steps.indices) return false
            val cur = p.steps[index]
            val next = Step(
                cur.text,
                status ?: cur.status,
                if (!note.isNullOrEmpty()) note else cur.note,
            )
            val steps = p.steps.toMutableList()
            steps[index] = next
            cache[sid] = p.copy(steps = steps)
            saveLocked()
            return true
        }
    }

    fun markDone(sid: String, index: Int): Boolean = updateStep(sid, index, "done", null)

    fun clear(sid: String?) {
        synchronized(lock) {
            loadLocked()
            if (sid == null) cache.clear() else cache.remove(sid)
            saveLocked()
        }
    }

    fun all(): Map<String, Plan> = synchronized(lock) {
        loadLocked()
        LinkedHashMap(cache)
    }

    fun snapshot(sid: String): JsonObject = synchronized(lock) {
        loadLocked()
        val p = cache[sid] ?: Plan("", emptyList())
        buildJsonObject {
            put("title", p.title)
            put("updated", System.currentTimeMillis())
            put("done", p.steps.count { it.status == "done" })
            put("total", p.steps.size)
            put("steps", buildJsonArray {
                p.steps.forEach { s ->
                    add(buildJsonObject {
                        put("text", s.text)
                        put("status", s.status)
                        put("note", s.note)
                    })
                }
            })
        }
    }
}
