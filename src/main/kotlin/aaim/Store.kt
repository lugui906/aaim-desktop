package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date

/** 历史对话（~/.aaim/history/ 下的会话文件 + 索引）与收藏，对外接口对齐 /api/history。 */
class Store(private val dir: File = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }) {

    private val favFile = File(dir, "favorites.json")
    private val schedFile = File(dir, "schedule.json")
    /** 正在生成的回合草稿；进程/电脑崩溃后启动时从这里恢复。 */
    private val draftDir = File(dir, "drafts").apply { mkdirs() }
    /** 崩溃恢复后需要自动发送「继续」的会话 id；前端取走后删除。 */
    private val resumeFile = File(dir, "resume.json")
    private val lock = Any()
    private val json = Json { prettyPrint = false; encodeDefaults = true }

    private fun readArray(f: File): JsonArray = runCatching {
        json.parseToJsonElement(f.readText()) as JsonArray
    }.getOrElse { JsonArray(emptyList()) }

    /**
     * 原子写 + fsync。临时文件名必须唯一：多窗口/多进程同时保存时，
     * 固定 `.tmp` 会互相踩文件，表现为历史突然变空或回退。
     */
    private fun writeTextAtomic(f: File, text: String) {
        val parent = f.parentFile ?: File(".")
        parent.mkdirs()
        val tmp = File(parent, ".${f.name}.${java.util.UUID.randomUUID()}.${tmpSeq.incrementAndGet()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), f.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                runCatching {
                    Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }.onFailure {
                    f.writeText(text, Charsets.UTF_8)
                }
            }
            // 目录 fsync 让 rename 本身也落盘；Windows 不支持打开目录，忽略。
            runCatching {
                FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    private fun writeArray(f: File, arr: JsonArray) {
        synchronized(lock) { writeTextAtomic(f, arr.toString()) }
    }

/**
 * 历史对话存储 v2（参考 OpenCode 的会话/消息分离模型）。
 *
 * 旧版把所有会话塞进同一个 `history.json`，每次保存都「读全量 → 覆盖整包」：
 *  - 两个页面/请求并发保存时，旧快照最后到达就会把新回答覆盖掉（意外丢失）；
 *  - 同一轮请求重试/乱序时，可能生成两条内容相同的会话；
 *  - 文件长达几十 MB 后每次保存都重写全文，慢且更容易受断电/崩溃影响。
 *
 * v2 拆成：
 *  - `history/index.json`：只放列表摘要和顺序（很小，原子写）；
 *  - `history/sessions/<id>.json`：每个会话一个独立文件，只改当前会话；
 *  - 每条消息带稳定的 `mid`，服务端合并时按 `mid` 对齐，重复/迟到的旧快照
 *    只做补全，不会删除已有消息；删除消息必须由前端明确传 `deleted_mids`；
 *  - 每个会话有递增 `rev`，保存接口返回它，前端带回下次请求便于诊断冲突。
 *
 * 首次启动会自动把旧 `history.json` 迁移进来，并保留 `.v1.bak` 备份。
 */
private val HISTORY_MAX = 1000

data class SaveOutcome(
    val id: Long,
    val rev: Long,
    val created: Boolean,
    val changed: Boolean,
    val messages: JsonArray,
)

private val historyDir = File(dir, "history")
private val sessionsDir = File(historyDir, "sessions")
private val archiveDir = File(historyDir, "archive").apply { mkdirs() }
private val indexFile = File(historyDir, "index.json")
private val legacyHistoryFile = File(dir, "history.json")
private var indexCache: JsonArray? = null
private var indexStamp: Pair<Long, Long>? = null
private val idSeq = java.util.concurrent.atomic.AtomicLong(0)
private val tmpSeq = java.util.concurrent.atomic.AtomicLong(0)

init {
    synchronized(lock) {
        runCatching { sessionsDir.mkdirs() }
        runCatching { migrateLegacyHistoryLocked() }
        runCatching { reconcileIndexLocked() }
        runCatching { importOldBackupsLocked() }
        runCatching { backfillTaskMarkersLocked() }
    }
}

private fun isPinned(o: JsonObject?): Boolean {
    if (o == null) return false
    val p = o["pinned"] ?: return false
    return p.jsonPrimitive.booleanOrNull ?: (p.jsonPrimitive.contentOrNull == "true")
}

private fun newMessageMid(): String =
    "m_" + java.util.UUID.randomUUID().toString().replace("-", "").take(22)

private fun nextHistoryIdLocked(taken: Set<Long>): Long {
    while (true) {
        val n = idSeq.incrementAndGet()
        val id = System.currentTimeMillis() * 1000L + (n % 1000L)
        if (id !in taken && !File(sessionsDir, "$id.json").exists()) return id
    }
}

private fun sessionFile(id: Long): File = File(sessionsDir, "$id.json")

/** 超出活跃列表上限时不删除会话，而是移入 history/archive 永久保留。 */
private fun archiveSession(id: Long) {
    val f = sessionFile(id)
    if (f.isFile) runCatching {
        archiveDir.mkdirs()
        val dest = File(archiveDir, "$id.json")
        if (!dest.exists()) java.nio.file.Files.move(f.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        else f.delete()
    }
    runCatching { draftFile(id).delete() }
    clearResume(id)
}

private fun readJsonObjectFile(f: File): JsonObject? = runCatching {
    json.parseToJsonElement(f.readText()) as? JsonObject
}.getOrNull()

private fun MessageMidOf(o: JsonObject): String =
    o["mid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()

private fun withMid(o: JsonObject, mid: String): JsonObject {
    if (o["mid"] == JsonPrimitive(mid)) return o
    return buildJsonObject {
        put("mid", mid)
        o.forEach { (k, v) -> if (k != "mid") put(k, v) }
    }
}

private fun withMids(input: JsonArray): JsonArray {
    val out = ArrayList<JsonElement>(input.size)
    input.forEach { el ->
        val o = el as? JsonObject ?: return@forEach
        val mid = MessageMidOf(o).ifBlank { newMessageMid() }
        out.add(withMid(o, mid))
    }
    return JsonArray(out)
}

/** 规范化前端快照：补稳定 mid，并去掉连续重复的 assistant。 */
private fun normalizeIncoming(incoming: JsonArray, oldMsgs: JsonArray): JsonArray {
    val old = oldMsgs.mapNotNull { it as? JsonObject }
    val usedOld = BooleanArray(old.size)
    val seen = HashSet<String>()
    val out = ArrayList<JsonElement>()
    var prevAssistant = ""
    incoming.forEachIndexed { idx, el ->
        val o = el as? JsonObject ?: return@forEachIndexed
        val role = o["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (role == "assistant" && content.isNotBlank() && content == prevAssistant) return@forEachIndexed
        if (role == "assistant") prevAssistant = content else prevAssistant = ""
        var mid = MessageMidOf(o)
        if (mid.isBlank()) {
            fun matches(oi: Int): Boolean {
                if (oi < 0 || oi >= old.size || usedOld[oi]) return false
                val om = old[oi]
                if (om["role"]?.jsonPrimitive?.contentOrNull != role) return false
                val oc = om["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                return if (role == "assistant") {
                    oc == content || oc.startsWith(content) || content.startsWith(oc)
                } else {
                    oc == content
                }
            }
            var match = if (idx < old.size && matches(idx)) idx else -1
            if (match < 0) {
                for (oi in old.indices) {
                    if (matches(oi)) { match = oi; break }
                }
            }
            if (match >= 0) {
                usedOld[match] = true
                mid = MessageMidOf(old[match]).ifBlank { newMessageMid() }
            } else {
                mid = newMessageMid()
            }
        }
        if (!seen.add(mid)) return@forEachIndexed
        out.add(withMid(o, mid))
    }
    return JsonArray(out)
}

/** 同一条 mid 的旧/新版本：保留更完整的一版，流式中的短快照不会覆盖最终回答。 */
private fun chooseMessage(old: JsonObject, incoming: JsonObject): JsonObject {
    if (old == incoming) return old
    val oldLen = old["content"]?.jsonPrimitive?.contentOrNull.orEmpty().length
    val newLen = incoming["content"]?.jsonPrimitive?.contentOrNull.orEmpty().length
    if (oldLen != newLen) return if (newLen > oldLen) incoming else old

    val oldSegs = old["segs"] as? JsonArray
    val newSegs = incoming["segs"] as? JsonArray
    if (oldSegs != newSegs) {
        val oldSegsLen = oldSegs?.toString()?.length ?: 0
        val newSegsLen = newSegs?.toString()?.length ?: 0
        if (oldSegsLen != newSegsLen) return if (newSegsLen > oldSegsLen) incoming else old
    }
    return if (old["usage"] is JsonObject && incoming["usage"] !is JsonObject) old else incoming
}

private fun mergeMessages(
    existing: JsonArray,
    incoming: JsonArray,
    deletedMids: Set<String>,
): JsonArray {
    val base = LinkedHashMap<String, JsonObject>()
    existing.forEach { el ->
        val o = el as? JsonObject ?: return@forEach
        val mid = MessageMidOf(o)
        if (mid.isNotBlank() && mid !in deletedMids) base[mid] = o
    }
    incoming.forEach { el ->
        val o = el as? JsonObject ?: return@forEach
        val mid = MessageMidOf(o)
        if (mid.isBlank() || mid in deletedMids) return@forEach
        val prior = base[mid]
        base[mid] = if (prior == null) o else chooseMessage(prior, o)
    }
    return JsonArray(base.values.toList())
}

private fun summaryOf(rec: JsonObject, file: File? = null): JsonObject = buildJsonObject {
    put("id", rec["id"] ?: JsonPrimitive(0L))
    put("title", rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
    put("time", rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
    put("count", (rec["messages"] as? JsonArray)?.size ?: 0)
    if (isPinned(rec)) put("pinned", true)
    if (file != null) {
        put("_mtime", file.lastModified())
        put("_size", file.length())
    }
}

private fun publicSummary(o: JsonObject): JsonObject = JsonObject(
    o.filterKeys { !it.startsWith("_") }
)

private fun loadSessionLocked(id: Long): JsonObject? =
    readJsonObjectFile(sessionFile(id))

private fun writeSessionLocked(rec: JsonObject): File {
    val id = rec["id"]?.jsonPrimitive?.longOrNull ?: error("session missing id")
    sessionsDir.mkdirs()
    val f = sessionFile(id)
    writeTextAtomic(f, rec.toString())
    return f
}

private fun readIndexRaw(f: File): JsonArray = runCatching {
    json.parseToJsonElement(f.readText()) as? JsonArray
}.getOrNull() ?: JsonArray(emptyList())

private fun indexEntriesLocked(): JsonArray {
    val stamp = indexFile.lastModified() to indexFile.length()
    val hit = indexCache
    if (hit != null && indexStamp == stamp) return hit
    val arr = if (indexFile.isFile) readIndexRaw(indexFile) else JsonArray(emptyList())
    indexCache = arr
    indexStamp = stamp
    return arr
}

private fun writeIndexLocked(arr: JsonArray) {
    historyDir.mkdirs()
    writeTextAtomic(indexFile, arr.toString())
    indexCache = arr
    indexStamp = indexFile.lastModified() to indexFile.length()
}


/** 一次性把旧备份（~/.aaim/backup 里的历史备份、~/.aaim/archive 目录）导入归档并回填索引，尽量找回已删历史。 */
private fun importOldBackupsLocked() {
    val marker = File(historyDir, ".legacy-imported")
    if (marker.isFile) return
    val home = File(System.getProperty("user.home"), ".aaim")
    val indexList = readIndexRaw(indexFile).toMutableList()
    val known = indexList.mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull }.toMutableSet()
    known.addAll(sessionsDir.listFiles()?.mapNotNull { it.name.removeSuffix(".json").toLongOrNull() }.orEmpty())
    known.addAll(archiveDir.listFiles()?.mapNotNull { it.name.removeSuffix(".json").toLongOrNull() }.orEmpty())
    fun add(o0: JsonObject, src: File) {
        val id = o0["id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: return
        if (id in known) return
        val msgs = o0["messages"] as? JsonArray ?: JsonArray(emptyList())
        val rec = JsonObject(o0.toMutableMap() + mapOf("messages" to withMids(msgs)))
        val dest = File(archiveDir, "$id.json")
        runCatching {
            archiveDir.mkdirs()
            dest.writeText(rec.toString())
        }
        val f = if (dest.isFile) dest else src
        known.add(id)
        indexList.add(summaryOf(rec, f))
    }
    runCatching {
        File(home, "backup").listFiles { f -> f.isFile && f.name.startsWith("history-") && f.name.endsWith(".json") }
            ?.forEach { f ->
                runCatching {
                    (json.parseToJsonElement(f.readText()) as? JsonArray)?.forEach { el ->
                        (el as? JsonObject)?.let { add(it, f) }
                    }
                }
            }
    }
    runCatching {
        File(home, "archive").listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.forEach { f -> runCatching { readJsonObjectFile(f)?.let { add(it, f) } } }
    }
    if (indexList.size > HISTORY_MAX) {
        val sorted = indexList.sortedByDescending { it.jsonObject["time"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        indexList.clear(); indexList.addAll(sorted.take(HISTORY_MAX))
    }
    writeIndexLocked(JsonArray(indexList))
    runCatching { marker.writeText("1") }
}


/** 启动时一次性为所有历史会话（含归档）补任务完成标记，供心跳定位中断任务。 */
private fun backfillTaskMarkersLocked() {
    val files = (sessionJsonFiles() + archiveJsonFiles()).mapNotNull { f -> readJsonObjectFile(f)?.let { f to it } }
    TaskMarker.backfill(files)
}

private fun sessionJsonFiles(): List<File> =
    sessionsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: emptyList()

private fun archiveJsonFiles(): List<File> =
    archiveDir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: emptyList()

fun allSessionFiles(): List<File> = synchronized(lock) {
    (sessionJsonFiles() + archiveJsonFiles()).sortedByDescending { it.lastModified() }
}

fun loadSessionFile(f: File): JsonObject? = synchronized(lock) { readJsonObjectFile(f) }

/** 启动时对齐索引与会话文件：崩溃在「写会话」和「写索引」之间也能自愈。 */
private fun reconcileIndexLocked() {
    sessionsDir.mkdirs()
    val old = if (indexFile.isFile) readIndexRaw(indexFile) else JsonArray(emptyList())
    val byId = LinkedHashMap<Long, JsonObject>()
    var changed = !indexFile.isFile
    for (el in old) {
        val o = el as? JsonObject ?: continue
        val id = o["id"]?.jsonPrimitive?.longOrNull ?: continue
        if (id in byId) { changed = true; continue }
        val f = sessionFile(id)
        if (!f.isFile) { changed = true; continue }
        val mtime = o["_mtime"]?.jsonPrimitive?.longOrNull
        val size = o["_size"]?.jsonPrimitive?.longOrNull
        if (mtime == f.lastModified() && size == f.length()) {
            byId[id] = o
        } else {
            val rec = loadSessionLocked(id)
            if (rec == null) { changed = true; continue }
            byId[id] = summaryOf(rec, f)
            changed = true
        }
    }
    val missing = (sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
        .mapNotNull { f -> f.name.removeSuffix(".json").toLongOrNull()?.let { it to f } }
        .filter { it.first !in byId }
        .sortedByDescending { it.second.lastModified() }
    val rebuilt = ArrayList<JsonObject>(byId.values)
    for ((id, f) in missing) {
        val rec = loadSessionLocked(id) ?: continue
        rebuilt.add(0, summaryOf(rec, f))
        changed = true
    }
    val trimmed = if (rebuilt.size > HISTORY_MAX) {
        rebuilt.take(HISTORY_MAX).also { kept ->
            val keepIds = kept.mapNotNull { it["id"]?.jsonPrimitive?.longOrNull }.toSet()
            rebuilt.drop(HISTORY_MAX).forEach { dropped ->
                dropped["id"]?.jsonPrimitive?.longOrNull?.takeIf { it !in keepIds }?.let {
                    archiveSession(it)
                }
            }
        }
    } else rebuilt
    if (changed || trimmed.size != old.size) writeIndexLocked(JsonArray(trimmed))
}

private fun migrateLegacyHistoryLocked() {
    if (indexFile.isFile || !legacyHistoryFile.isFile) return
    val arr = runCatching {
        json.parseToJsonElement(legacyHistoryFile.readText()) as? JsonArray
    }.getOrNull() ?: return
    val taken = HashSet<Long>()
    val records = ArrayList<JsonObject>()
    for (el in arr) {
        val o = el as? JsonObject ?: continue
        var id = o["id"]?.jsonPrimitive?.longOrNull
        if (id == null || id in taken) id = nextHistoryIdLocked(taken)
        taken.add(id)
        val msgs = withMids(o["messages"] as? JsonArray ?: JsonArray(emptyList()))
        val m = LinkedHashMap<String, JsonElement>()
        m["id"] = JsonPrimitive(id)
        m["title"] = JsonPrimitive(o["title"]?.jsonPrimitive?.contentOrNull ?: "对话")
        m["time"] = JsonPrimitive(o["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
        m["rev"] = JsonPrimitive(1L)
        if (isPinned(o)) m["pinned"] = JsonPrimitive(true)
        m["messages"] = msgs
        records.add(JsonObject(m))
    }
    // 迁移时顺手清掉完全相同的重复会话（同标题 + 完全相同的消息），保留第一条/最新的一条。
    val kept = ArrayList<JsonObject>()
    val fingerprintIndex = HashMap<String, Int>()
    val remap = HashMap<Long, Long>()
    for (rec in records) {
        val id = rec["id"]?.jsonPrimitive?.longOrNull ?: continue
        val cleanMsgs = JsonArray(((rec["messages"] as? JsonArray) ?: JsonArray(emptyList())).mapNotNull { el ->
            (el as? JsonObject)?.let { oo -> JsonObject(oo.filterKeys { k -> k != "mid" }) }
        })
        val fp = (rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty()) + "\u0000" +
            cleanMsgs.toString()
        val priorIdx = fingerprintIndex[fp]
        if (priorIdx != null && !draftFile(id).isFile) {
            val keepId = kept[priorIdx]["id"]?.jsonPrimitive?.longOrNull
            if (keepId != null) {
                remap[id] = keepId
                if (isPinned(rec) && !isPinned(kept[priorIdx])) {
                    val mm = kept[priorIdx].toMutableMap()
                    mm["pinned"] = JsonPrimitive(true)
                    kept[priorIdx] = JsonObject(mm)
                }
                continue
            }
        }
        fingerprintIndex[fp] = kept.size
        kept.add(rec)
    }
    val summaries = ArrayList<JsonObject>(kept.size)
    for (rec in kept.take(HISTORY_MAX)) {
        val f = writeSessionLocked(rec)
        summaries.add(summaryOf(rec, f))
    }
    writeIndexLocked(JsonArray(summaries))
    if (remap.isNotEmpty()) {
        val resume = readArray(resumeFile).mapNotNull { it.jsonPrimitive.longOrNull }
            .map { remap[it] ?: it }.distinct()
        writeResumeLocked(resume.toSet())
    }
    // 保留旧文件作备份，不删除用户原始数据。
    runCatching {
        val backup = File(dir, "history.json.v1.bak")
        Files.move(legacyHistoryFile.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/** 兼容旧调用：只返回会话 id。 */
fun saveConversation(id: Long?, title: String, messages: JsonElement): Long = synchronized(lock) {
    saveConversationDetailedLocked(id, title, messages, null, emptySet()).id
}

fun saveConversationDetailed(
    id: Long?,
    title: String,
    messages: JsonElement,
    baseRev: Long?,
    deletedMids: Set<String>,
): SaveOutcome = synchronized(lock) {
    saveConversationDetailedLocked(id, title, messages, baseRev, deletedMids)
}

private fun saveConversationDetailedLocked(
    id: Long?,
    title: String,
    messages: JsonElement,
    baseRev: Long?,
    deletedMids: Set<String>,
): SaveOutcome {
    val existing = id?.let { loadSessionLocked(it) }
    val realId = id ?: nextHistoryIdLocked(indexEntriesLocked().mapNotNull {
        it.jsonObject["id"]?.jsonPrimitive?.longOrNull
    }.toSet())
    val oldRaw = (existing?.get("messages") as? JsonArray) ?: JsonArray(emptyList())
    val oldMsgs = withMids(oldRaw)
    val oldDeleted = ((existing?.get("deleted_mids") as? JsonArray) ?: JsonArray(emptyList()))
        .mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { x -> x.isNotEmpty() } }
        .toMutableSet()
    val tombstones = oldDeleted + deletedMids
    val deletedChanged = tombstones != oldDeleted
    val incoming = normalizeIncoming(messages as? JsonArray ?: JsonArray(emptyList()), oldMsgs)
    val merged = mergeMessages(oldMsgs, incoming, tombstones)
    val oldTitle = existing?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
    val titleLocked = existing?.get("title_locked")?.jsonPrimitive?.booleanOrNull == true
    // 已经通过重命名接口定稿的标题，不允许迟到的旧消息快照覆盖。
    val incomingTitle = title.trim().take(40)
    val effectiveTitle = when {
        titleLocked && oldTitle.isNotBlank() -> oldTitle
        incomingTitle.isBlank() || incomingTitle == "对话" || incomingTitle == "新对话" ->
            oldTitle.ifBlank { incomingTitle.ifBlank { "对话" } }
        else -> incomingTitle
    }
    val oldRev = existing?.get("rev")?.jsonPrimitive?.longOrNull ?: 0L
    val oldRevForCompare = if (existing == null) 0L else oldRev
    val changed = existing == null ||
        oldMsgs != merged ||
        oldTitle != effectiveTitle ||
        deletedChanged
    if (existing != null && !changed) {
        // 完全幂等的重试：不刷新时间、不挪位置、不涨 rev。
        return SaveOutcome(realId, oldRev, created = false, changed = false, messages = merged)
    }
    val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(Date())
    val newRev = if (existing == null) 1L else oldRev + 1L
    val m = LinkedHashMap<String, JsonElement>()
    existing?.forEach { (k, v) -> if (k !in setOf("id", "title", "time", "rev", "messages")) m[k] = v }
    m["id"] = JsonPrimitive(realId)
    m["title"] = JsonPrimitive(effectiveTitle.take(40))
    m["time"] = JsonPrimitive(now)
    m["rev"] = JsonPrimitive(newRev)
    m["messages"] = merged
    if (tombstones.isNotEmpty()) {
        m["deleted_mids"] = JsonArray(tombstones.map { JsonPrimitive(it) })
    } else {
        m.remove("deleted_mids")
    }
    val rec = JsonObject(m)
    val f = writeSessionLocked(rec)
    val list = indexEntriesLocked().toMutableList()
    val i = list.indexOfFirst { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == realId }
    if (i >= 0) list.removeAt(i)
    list.add(0, summaryOf(rec, f))
    while (list.size > HISTORY_MAX) {
        val dropped = list.removeAt(list.size - 1)
        dropped.jsonObject["id"]?.jsonPrimitive?.longOrNull?.let { did ->
            archiveSession(did)
        }
    }
    writeIndexLocked(JsonArray(list))
    return SaveOutcome(realId, newRev, created = existing == null, changed = true, messages = merged)
}

fun recentConversations(limit: Int = 5): JsonArray = synchronized(lock) {
    val ids = indexEntriesLocked().take(limit.coerceAtLeast(0)).mapNotNull {
        it.jsonObject["id"]?.jsonPrimitive?.longOrNull
    }
    JsonArray(ids.mapNotNull { loadSessionLocked(it) })
}

fun history(): JsonArray = synchronized(lock) {
    val ids = indexEntriesLocked().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull }
    JsonArray(ids.mapNotNull { loadSessionLocked(it) })
}

/**
 * 只有元信息的历史列表（不带 messages/segs）。
 * 正文留在各会话文件里，列表刷新不触碰大 JSON。
 */
fun historySummary(q: String = ""): JsonArray = synchronized(lock) {
    val kw = q.trim().lowercase()
    val entries = indexEntriesLocked()
    val rows = ArrayList<JsonObject>()
    entries.forEach { el ->
        val e = el as? JsonObject ?: return@forEach
        val id = e["id"]?.jsonPrimitive?.longOrNull ?: return@forEach
        val title = e["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (kw.isEmpty()) {
            rows.add(publicSummary(e))
            return@forEach
        }
        var hit = title.lowercase().contains(kw)
        var count = e["count"]?.jsonPrimitive?.intOrNull ?: 0
        if (!hit) {
            val rec = loadSessionLocked(id) ?: return@forEach
            val msgs = rec["messages"] as? JsonArray ?: JsonArray(emptyList())
            count = msgs.size
            hit = msgs.any { m ->
                ((m as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull ?: "")
                    .lowercase().contains(kw)
            }
        }
        if (!hit) return@forEach
        rows.add(buildJsonObject {
            put("id", id)
            put("title", title)
            put("time", e["time"] ?: JsonPrimitive(""))
            put("count", count)
            if (e["pinned"]?.jsonPrimitive?.booleanOrNull == true) put("pinned", true)
        })
    }
    val pinned = rows.filter { it["pinned"]?.jsonPrimitive?.booleanOrNull == true }
    val rest = rows.filter { it["pinned"]?.jsonPrimitive?.booleanOrNull != true }
    JsonArray(pinned + rest)
}

/** 全库搜正文：只回命中片段（不是整包历史）。 */
fun searchMessages(q: String, limit: Int = 120): JsonArray = synchronized(lock) {
    val kw = q.trim().lowercase()
    if (kw.isEmpty()) return@synchronized JsonArray(emptyList())
    val hits = ArrayList<JsonObject>()
    outer@ for (e in indexEntriesLocked()) {
        val eo = e as? JsonObject ?: continue
        val id = eo["id"]?.jsonPrimitive?.longOrNull ?: continue
        val rec = loadSessionLocked(id) ?: continue
        val title = rec["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val time = rec["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val msgs = rec["messages"] as? JsonArray ?: continue
        for ((i, m) in msgs.withIndex()) {
            val mo = m as? JsonObject ?: continue
            val c = mo["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (!c.lowercase().contains(kw)) continue
            hits.add(buildJsonObject {
                put("id", id)
                put("title", title)
                put("time", time)
                put("index", i)
                put("role", mo["role"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("content", c.take(600))
            })
            if (hits.size >= limit) break@outer
        }
    }
    JsonArray(hits)
}

/** 单个会话的完整内容（点开某个历史时才拉）。 */
fun conversation(id: Long): JsonObject? = synchronized(lock) {
    loadSessionLocked(id) ?: runCatching { readJsonObjectFile(File(archiveDir, "$id.json")) }.getOrNull()
}

/** 已归档（超出活跃列表上限移入 archive）的会话列表，只读可查，不再删除。 */
fun archived(limit: Int = 100): JsonArray {
    val files = archiveDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
        ?.sortedByDescending { it.lastModified() }?.take(limit.coerceIn(1, 500)) ?: return JsonArray(emptyList())
    return buildJsonArray {
        files.forEach { f ->
            val rec = runCatching { readJsonObjectFile(f) }.getOrNull() ?: return@forEach
            add(buildJsonObject {
                put("id", rec["id"] ?: JsonPrimitive(f.name.removeSuffix(".json")))
                put("title", rec["title"] ?: JsonPrimitive(""))
                put("time", rec["time"] ?: JsonPrimitive(""))
                put("count", (rec["messages"] as? JsonArray)?.size ?: 0)
                put("archived", true)
            })
        }
    }
}

fun conversationExists(id: Long): Boolean = synchronized(lock) {
    sessionFile(id).isFile
}

fun clearHistory() = synchronized(lock) {
    sessionsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.forEach {
        runCatching { it.delete() }
    }
    writeIndexLocked(JsonArray(emptyList()))
    runCatching { resumeFile.delete() }
}

/** 批量删除（兼容旧接口只传单个 id）。 */
fun deleteConversations(ids: Set<Long>) {
    if (ids.isEmpty()) return
    synchronized(lock) {
        ids.forEach { id ->
            runCatching { sessionFile(id).delete() }
            runCatching { draftFile(id).delete() }
            clearResume(id)
        }
        val list = indexEntriesLocked().filterNot {
            it.jsonObject["id"]?.jsonPrimitive?.longOrNull in ids
        }
        writeIndexLocked(JsonArray(list))
    }
}

fun deleteConversation(id: Long) = deleteConversations(setOf(id))

/** 重命名对话。返回 false 表示 id 不存在；只改标题，保留位置/消息/置顶。 */
fun renameConversation(id: Long, title: String): Boolean = synchronized(lock) {
    val rec = loadSessionLocked(id) ?: return@synchronized false
    val m = rec.toMutableMap()
    m["title"] = JsonPrimitive(title.trim().take(40).ifBlank { "对话" })
    m["title_locked"] = JsonPrimitive(true)
    m["rev"] = JsonPrimitive((rec["rev"]?.jsonPrimitive?.longOrNull ?: 0L) + 1L)
    val updated = JsonObject(m)
    val f = writeSessionLocked(updated)
    val list = indexEntriesLocked().toMutableList()
    val i = list.indexOfFirst { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id }
    if (i >= 0) list[i] = summaryOf(updated, f) else list.add(0, summaryOf(updated, f))
    writeIndexLocked(JsonArray(list))
    true
}

/** 置顶 / 取消置顶。 */
fun setPinned(id: Long, pinned: Boolean): Boolean = synchronized(lock) {
    val rec = loadSessionLocked(id) ?: return@synchronized false
    val m = rec.toMutableMap()
    if (pinned) m["pinned"] = JsonPrimitive(true) else m.remove("pinned")
    m["rev"] = JsonPrimitive((rec["rev"]?.jsonPrimitive?.longOrNull ?: 0L) + 1L)
    val updated = JsonObject(m)
    val f = writeSessionLocked(updated)
    val list = indexEntriesLocked().toMutableList()
    val i = list.indexOfFirst { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id }
    if (i >= 0) list[i] = summaryOf(updated, f) else list.add(0, summaryOf(updated, f))
    writeIndexLocked(JsonArray(list))
    true
}

    // ------------------------------------------------------------ 崩溃恢复草稿

    private data class Draft(
        val id: Long,
        val title: String,
        val user: String,
        val assistant: String,
        /** 前端定期上传的 assistant 结构化消息（含 segs/usage）。 */
        val assistantMsg: JsonObject? = null,
    )

    private fun draftFile(id: Long): File = File(draftDir, "$id.json")

    private fun readDraft(id: Long): JsonObject? = runCatching {
        json.parseToJsonElement(draftFile(id).readText()) as? JsonObject
    }.getOrNull()


    private fun cleanDraft(s: String): String =
        s.replace("\r\n", "\n").replace(Regex("\\n{3,}"), "\n\n").trim()

    /**
     * 每 1~2 秒写一次正在生成的回合。
     * 只存当前这一轮，不复制整份历史，文件通常几 KB。
     */
    fun saveDraft(id: Long, title: String, user: String, assistant: String) {
        synchronized(lock) {
            val old = readDraft(id)
            // 前端已经写了带 segs 的富草稿：同一条用户消息的纯文本草稿不要覆盖它。
            if (old?.get("rich")?.jsonPrimitive?.booleanOrNull == true &&
                old?.get("user")?.jsonPrimitive?.contentOrNull.orEmpty() == user
            ) return@synchronized
            val obj = buildJsonObject {
                put("id", id)
                put("title", title.take(80))
                put("user", user.take(120_000))
                put("assistant", cleanDraft(assistant).take(200_000))
                put("updated", System.currentTimeMillis())
            }
            writeTextAtomic(draftFile(id), obj.toString())
        }
    }

    /** 前端在用：保存带 segs/usage 的富草稿，崩溃后能还原工具卡片和思考。 */
    fun saveDraftMessage(id: Long, title: String, user: String, assistant: JsonObject) {
        synchronized(lock) {
            val content = assistant["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val obj = buildJsonObject {
                put("id", id)
                put("title", title.take(80))
                put("user", user.take(120_000))
                put("assistant", cleanDraft(content).take(200_000))
                put("assistant_msg", assistant)
                put("rich", true)
                put("updated", System.currentTimeMillis())
            }
            writeTextAtomic(draftFile(id), obj.toString())
        }
    }

    fun deleteDraft(id: Long) {
        synchronized(lock) { runCatching { draftFile(id).delete() } }
    }

    fun clearDrafts() {
        synchronized(lock) {
            draftDir.listFiles()?.forEach { runCatching { it.delete() } }
            runCatching { resumeFile.delete() }
        }
    }

    /** 待自动续跑的会话 id；只保留仍存在于 history 的会话。 */
    fun pendingResume(): List<Long> = synchronized(lock) {
        val ids = readArray(resumeFile).mapNotNull { it.jsonPrimitive.longOrNull }.toMutableSet()
        if (ids.isEmpty()) return@synchronized emptyList()
        val existing = indexEntriesLocked().mapNotNull { it.jsonObject["id"]?.jsonPrimitive?.longOrNull }.toSet()
        val valid = ids.filter { it in existing }
        if (valid.size != ids.size) writeResumeLocked(valid.toSet())
        valid
    }

    /** 前端已经自动发送「继续」，或用户删除了会话：移除待续跑标记。 */
    fun clearResume(id: Long) {
        synchronized(lock) {
            val ids = readArray(resumeFile).mapNotNull { it.jsonPrimitive.longOrNull }.toMutableSet()
            if (ids.remove(id)) writeResumeLocked(ids)
        }
    }

    private fun writeResumeLocked(ids: Set<Long>) {
        if (ids.isEmpty()) {
            runCatching { resumeFile.delete() }
        } else {
            writeTextAtomic(resumeFile, JsonArray(ids.map { JsonPrimitive(it) }).toString())
        }
    }

    /** 正常结束：把草稿并进历史，成功后才删草稿。 */
    fun finishDraft(id: Long, title: String, user: String, assistant: String): Long? =
        synchronized(lock) {
            val d = Draft(id, title, user, assistant)
            val real = runCatching { mergeDraftLocked(d) }.getOrNull()
            if (real != null) runCatching { draftFile(id).delete() }
            real
        }

    /**
     * 延迟收尾：如果前端已经把完整回答写进历史，只删草稿，不再重写整份 history.json；
     * 否则把草稿并进去。frontend 通常在 1 秒内保存，服务端等 8 秒再判断。
     */
    fun finishDraftIfNeeded(id: Long, title: String, user: String, assistant: String): Long? =
        synchronized(lock) {
            val f = draftFile(id)
            if (!f.isFile) return@synchronized null
            val rich = readDraft(id)
            val richMsg = rich?.get("assistant_msg") as? JsonObject
            val d = if (richMsg != null) {
                Draft(
                    id = id,
                    title = rich["title"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { title },
                    user = rich["user"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { user },
                    assistant = rich["assistant"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    assistantMsg = richMsg,
                )
            } else {
                Draft(id, title, user, assistant)
            }
            val draftText = cleanDraft(d.assistant)
            val rec = loadSessionLocked(id)
            val last = ((rec?.get("messages") as? JsonArray)?.lastOrNull()) as? JsonObject
            val lastRole = last?.get("role")?.jsonPrimitive?.contentOrNull.orEmpty()
            val lastText = last?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (draftText.isNotBlank() && lastRole == "assistant" && lastText.contains(draftText)) {
                runCatching { f.delete() }
                return@synchronized null
            }
            val real = runCatching { mergeDraftLocked(d) }.getOrNull()
            if (real != null) runCatching { f.delete() }
            real
        }

    /**
     * 启动恢复：把上次异常退出时留下的草稿并进 history.json。
     * 返回恢复的会话数。
     */
    fun recoverDrafts(): Int = synchronized(lock) {
        val files = draftDir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return@synchronized 0
        val resume = readArray(resumeFile).mapNotNull { it.jsonPrimitive.longOrNull }.toMutableSet()
        var n = 0
        for (f in files) {
            val o = runCatching {
                json.parseToJsonElement(f.readText()) as? JsonObject
            }.getOrNull()
            val id = o?.get("id")?.jsonPrimitive?.longOrNull
            if (o == null || id == null) {
                runCatching { f.delete() }
                continue
            }
            val richMsg = o["assistant_msg"] as? JsonObject
            val d = Draft(
                id = id,
                title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                user = o["user"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                assistant = o["assistant"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                assistantMsg = richMsg,
            )
            if (d.user.isBlank() && cleanDraft(d.assistant).isBlank() && richMsg == null) {
                runCatching { f.delete() }
                continue
            }
            val real = runCatching { mergeDraftLocked(d) }.getOrNull()
            if (real != null) {
                runCatching { f.delete() }
                resume.add(real)
                n++
            }
        }
        if (resume.isNotEmpty()) writeResumeLocked(resume)
        n
    }

    /** 调用方必须已持有 [lock]。 */
    private fun mergeDraftLocked(d: Draft): Long {
        val old = loadSessionLocked(d.id)
        val msgs = ((old?.get("messages") as? JsonArray)?.toMutableList() ?: ArrayList<JsonElement>())
        val user = d.user.trim()
        val assistant = cleanDraft(
            d.assistantMsg?.get("content")?.jsonPrimitive?.contentOrNull ?: d.assistant
        )

        fun roleOf(el: JsonElement?): String =
            (el as? JsonObject)?.get("role")?.jsonPrimitive?.contentOrNull.orEmpty()
        fun contentOf(el: JsonElement?): String =
            (el as? JsonObject)?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()

        val lastBefore = msgs.lastOrNull()
        val lastRole = roleOf(lastBefore)
        val lastUserContent = msgs.lastOrNull { roleOf(it) == "user" }?.let { contentOf(it) }.orEmpty()
        // 这一轮的用户消息是否已经在历史里：
        //  - 前端先保存 user（lastRole=user，内容相同）
        //  - 前端已经保存了整轮（lastRole=assistant，前一条 user 内容相同）
        val userAlready = user.isNotBlank() && lastUserContent.trim() == user &&
            (lastRole == "user" || lastRole == "assistant")
        if (user.isNotBlank() && !userAlready) {
            msgs.add(buildJsonObject {
                put("role", "user")
                put("content", user)
            })
        }
        if (assistant.isNotBlank() || d.assistantMsg != null) {
            val last = msgs.lastOrNull()
            val tail = contentOf(last)
            val rich = d.assistantMsg?.let { msg ->
                JsonObject(msg.toMutableMap().apply {
                    put("role", JsonPrimitive("assistant"))
                    put("content", JsonPrimitive(
                        if (roleOf(last) == "assistant" && userAlready && tail.length > assistant.length) tail
                        else assistant
                    ))
                    put("recovered", JsonPrimitive(true))
                })
            }
            if (roleOf(last) == "assistant" && userAlready) {
                // 这一轮已经有 assistant：保留更完整的正文，绝不追加第二条。
                val hasSegs = ((last as? JsonObject)?.get("segs") as? JsonArray)?.isNotEmpty() == true
                if (rich != null) {
                    val richSegs = (rich["segs"] as? JsonArray)?.isNotEmpty() == true
                    // 草稿正文更长，或历史只有纯文本而草稿带 segs：用富消息替换。
                    if (assistant.length > tail.length || (!hasSegs && richSegs)) {
                        msgs[msgs.lastIndex] = rich
                    }
                } else if (assistant.contains(tail) && assistant.length > tail.length) {
                    val m = (last as JsonObject).toMutableMap()
                    m["content"] = JsonPrimitive(assistant)
                    m["recovered"] = JsonPrimitive(true)
                    msgs[msgs.lastIndex] = JsonObject(m)
                }
            } else {
                msgs.add(rich ?: buildJsonObject {
                    put("role", JsonPrimitive("assistant"))
                    put("content", assistant)
                    put("recovered", JsonPrimitive(true))
                })
            }
        }
        val title = d.title.trim().ifBlank {
            user.lineSequence().firstOrNull()?.trim()?.take(40).orEmpty()
        }
        return saveConversationDetailedLocked(d.id, title, JsonArray(msgs), null, emptySet()).id
    }

    // ------------------------------------------------------------ 日程

    fun schedule(): JsonArray = synchronized(lock) { readArray(schedFile) }

    fun saveSchedule(arr: JsonArray) = writeArray(schedFile, arr)

    fun addSchedule(o: JsonObject): JsonObject {
        synchronized(lock) {
            val list = readArray(schedFile).toMutableList()
            // 允许调用方指定 status（例如心跳默认任务创建为 disabled）；id 如未指定则用时间戳。
            val base = o.toMutableMap()
            if (!base.containsKey("id")) base["id"] = JsonPrimitive(System.currentTimeMillis())
            if (!base.containsKey("status")) base["status"] = JsonPrimitive("on")
            if (!base.containsKey("result")) base["result"] = JsonPrimitive("")
            val rec = JsonObject(base)
            list.add(rec)
            writeArray(schedFile, JsonArray(list))
            return rec
        }
    }

    fun updateSchedule(id: Long, f: (JsonObject) -> JsonObject): JsonObject? {
        synchronized(lock) {
            val list = readArray(schedFile).toMutableList()
            val i = list.indexOfFirst { it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id }
            if (i < 0) return null
            val updated = f(list[i].jsonObject)
            list[i] = updated
            writeArray(schedFile, JsonArray(list))
            return updated
        }
    }

    fun deleteSchedule(id: Long) {
        synchronized(lock) {
            val list = readArray(schedFile).filterNot {
                it.jsonObject["id"]?.jsonPrimitive?.longOrNull == id
            }
            writeArray(schedFile, JsonArray(list))
        }
    }

    fun favorites(): JsonArray = synchronized(lock) { readArray(favFile) }
    fun addFavorite(o: JsonObject) {
        synchronized(lock) {
            val list = readArray(favFile).toMutableList()
            val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return
            list.removeAll { it.jsonObject["id"]?.jsonPrimitive?.contentOrNull == id }
            list.add(0, o)
            writeArray(favFile, JsonArray(list))
        }
    }

    fun deleteFavorites(ids: Set<String>) {
        synchronized(lock) {
            val list = readArray(favFile).filterNot {
                it.jsonObject["id"]?.jsonPrimitive?.contentOrNull in ids
            }
            writeArray(favFile, JsonArray(list))
        }
    }
}
