package aaim

import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.model.chat.request.json.*
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP（Model Context Protocol）客户端：真正把 ~/.aaim/mcp.json 里配置的服务器
 * 通过 stdio JSON-RPC 连起来，发现它们的工具并注册给模型调用。
 *
 *  - 传输：stdio（启动 command + args 子进程，按行 JSON-RPC 2.0）
 *  - 握手：initialize → notifications/initialized → tools/list
 *  - 调用：tools/call，结果里的 text/image/resource 拼成文本返回
 *  - 配置：兼容 args 为字符串（按 shell 规则切分）或数组；支持 env / cwd / enabled
 *  - 容错：某个服务器启动失败只记录错误，不影响其它服务器和 Aaim 本身
 *
 * 工具暴露名：mcp_<server>_<tool>（清洗为字母数字下划线），由 Tools 加入 schema 并转发执行。
 */
object Mcp {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val mcpFile = File(home, "mcp.json")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    data class McpTool(
        val exposed: String,
        val server: String,
        val original: String,
        val description: String,
        val inputSchema: JsonObject,
    )

    private val lock = Any()
    private val clients = ConcurrentHashMap<String, Client>()
    @Volatile private var cachedTools: List<McpTool>? = null
    @Volatile private var cachedMtime: Long = -1L
    @Volatile private var lastError: String = ""
    @Volatile private var lastReloadAt: Long = 0L
    @Volatile private var hadFailure: Boolean = false

    init {
        runCatching {
            Runtime.getRuntime().addShutdownHook(Thread {
                clients.values.forEach { runCatching { it.stop() } }
            })
        }
    }

    // ------------------------------------------------------------ 配置读取

    private fun servers(): List<JsonObject> = runCatching {
        if (!mcpFile.isFile) return@runCatching emptyList()
        (json.parseToJsonElement(mcpFile.readText()) as? JsonArray)
            ?.mapNotNull { it as? JsonObject } ?: emptyList()
    }.getOrDefault(emptyList())

    private fun splitShell(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var esc = false
        for (c in s) {
            when {
                esc -> { cur.append(c); esc = false }
                quote != null -> {
                    if (c == quote) quote = null
                    else if (c == '\\' && quote == '"') esc = true
                    else cur.append(c)
                }
                c == '\'' || c == '"' -> quote = c
                c.isWhitespace() -> if (cur.isNotEmpty()) { out.add(cur.toString()); cur.setLength(0) }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun parseArgs(el: JsonElement?): List<String> = when (el) {
        is JsonArray -> el.mapNotNull { it.jsonPrimitive.contentOrNull }
        is JsonPrimitive -> splitShell(el.contentOrNull.orEmpty().trim())
        else -> emptyList()
    }

    private fun parseEnv(el: JsonElement?): Map<String, String> =
        (el as? JsonObject)?.mapNotNull { (k, v) ->
            val s = (v as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            k to s
        }?.toMap() ?: emptyMap()

    private fun slug(raw: String): String =
        raw.trim().replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').ifBlank { "x" }

    private fun schemaObject(el: JsonElement?): JsonObject =
        (el as? JsonObject) ?: buildJsonObject {
            put("type", "object")
            put("properties", JsonObject(emptyMap()))
        }

    // ------------------------------------------------------------ 加载 / 重载

    private fun ensureLoaded() {
        val mt = if (mcpFile.isFile) mcpFile.lastModified() else 0L
        if (cachedTools != null && cachedMtime == mt) return
        synchronized(lock) {
            val mt2 = if (mcpFile.isFile) mcpFile.lastModified() else 0L
            if (cachedTools != null && cachedMtime == mt2) return
            reloadLocked()
        }
    }

    /** 重载配置并连接所有启用的服务器（外部增删后调用）。 */
    fun reload(): String = synchronized(lock) { reloadLocked(); summaryText() }

    /** 仅让下次 specs()/call() 重新加载（不阻塞）。 */
    fun invalidate() {
        cachedMtime = -1L
        cachedTools = null
    }

    private fun reloadLocked() {
        val mt = if (mcpFile.isFile) mcpFile.lastModified() else 0L
        lastReloadAt = System.currentTimeMillis()
        val list = servers().filter {
            val enabled = it["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val command = it["command"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            enabled && command.isNotBlank() && it["name"]?.jsonPrimitive?.contentOrNull.orEmpty().isNotBlank()
        }
        val aliveNames = list.map { it["name"]!!.jsonPrimitive.content.trim() }.toSet()
        // 停掉已删除/禁用的服务器
        clients.keys.filter { it !in aliveNames }.forEach { n ->
            clients.remove(n)?.let { runCatching { it.stop() } }
        }
        val tools = ArrayList<McpTool>()
        val used = HashSet<String>()
        val errors = ArrayList<String>()
        for (s in list) {
            val name = s["name"]!!.jsonPrimitive.content.trim()
            val command = s["command"]!!.jsonPrimitive.content.trim()
            val args = parseArgs(s["args"])
            val env = parseEnv(s["env"])
            val cwd = s["cwd"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            try {
                val client = clients.computeIfAbsent(name) { Client(it) }
                client.configure(command, args, env, cwd)
                client.connectIfNeeded()
                val serverTools = client.listTools()
                for (t in serverTools) {
                    val original = t["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                    if (original.isBlank()) continue
                    var exp = "mcp_${slug(name).take(20)}_${slug(original).take(32)}"
                    if (!used.add(exp)) {
                        var n = 2
                        while (!used.add("${exp}_$n")) n++
                        exp = "${exp}_$n"
                    }
                    val desc = t["description"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
                        .ifBlank { original }
                    tools.add(McpTool(exp, name, original, desc, schemaObject(t["inputSchema"])))
                }
                AimLog.info("mcp.connect", "server" to name, "tools" to serverTools.size)
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                errors.add("$name: $msg")
                AimLog.warn("mcp.connect.fail", "server" to name, "err" to msg)
                clients.remove(name)?.let { runCatching { it.stop() } }
            }
        }
        cachedTools = tools
        cachedMtime = mt
        hadFailure = errors.isNotEmpty()
        lastError = errors.joinToString("; ")
    }

    fun reloadSummary(): String {
        ensureLoaded()
        return summaryText()
    }

    private fun summaryText(): String {
        val cfg = servers().filter {
            (it["enabled"]?.jsonPrimitive?.booleanOrNull ?: true) &&
                !it["command"]?.jsonPrimitive?.contentOrNull.orEmpty().isBlank()
        }
        val tools = cachedTools.orEmpty()
        if (cfg.isEmpty() && tools.isEmpty()) return "暂无启用的 MCP 服务器。"
        val sb = StringBuilder()
        if (tools.isNotEmpty()) {
            sb.append("MCP 工具（").append(tools.size).append("）：\n")
            tools.forEach { sb.append("- ").append(it.exposed).append("：").append(it.description.take(120)).append('\n') }
        }
        if (lastError.isNotBlank()) sb.append("连接错误：").append(lastError).append('\n')
        return sb.toString().trim()
    }

    // ------------------------------------------------------------ 给 Tools 用

    /** 把 MCP 的 JSON Schema 转成 LangChain4j 的 JsonObjectSchema（parameters 只接受这一种）。 */
    private fun toSchema(el: JsonElement?): JsonSchemaElement {
        val o = el as? JsonObject ?: return JsonStringSchema.builder().description("").build()
        val descRaw = o["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val enumVals = (o["enum"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val desc = if (enumVals.isNullOrEmpty()) descRaw
        else (descRaw + "（可选值：" + enumVals.joinToString("/") + "）").trim()
        return when (o["type"]?.jsonPrimitive?.contentOrNull?.lowercase()) {
            "integer" -> JsonIntegerSchema.builder().description(desc).build()
            "number" -> JsonNumberSchema.builder().description(desc).build()
            "boolean" -> JsonBooleanSchema.builder().description(desc).build()
            "array" -> JsonArraySchema.builder().description(desc)
                .items(toSchema(o["items"] ?: buildJsonObject { put("type", "string") })).build()
            "object" -> {
                val props = LinkedHashMap<String, JsonSchemaElement>()
                (o["properties"] as? JsonObject)?.forEach { (k, v) -> props[k] = toSchema(v) }
                val req = (o["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.filter { props.containsKey(it) }
                    .orEmpty()
                val b = JsonObjectSchema.builder().addProperties(props).additionalProperties(false)
                if (req.isNotEmpty()) b.required(req)
                if (desc.isNotBlank()) b.description(desc)
                b.build()
            }
            else -> JsonStringSchema.builder().description(desc).build()
        }
    }

    private fun rootSchema(el: JsonObject): JsonObjectSchema {
        val props = LinkedHashMap<String, JsonSchemaElement>()
        (el["properties"] as? JsonObject)?.forEach { (k, v) -> props[k] = toSchema(v) }
        val req = (el["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }?.filter { props.containsKey(it) }
            .orEmpty()
        val b = JsonObjectSchema.builder().addProperties(props).additionalProperties(false)
        if (req.isNotEmpty()) b.required(req)
        return b.build()
    }

    /** 所有启用服务器的工具对应的 ToolSpecification。 */
    fun specs(): List<ToolSpecification> {
        ensureLoaded()
        val tools = cachedTools.orEmpty()
        if (tools.isEmpty()) return emptyList()
        return tools.mapNotNull { t ->
            runCatching {
                ToolSpecification.builder()
                    .name(t.exposed)
                    .description("[MCP ${t.server}] ${t.description}".take(900))
                    .parameters(rootSchema(t.inputSchema))
                    .build()
            }.getOrNull()
        }
    }

    fun exposedNames(): Set<String> {
        ensureLoaded()
        return cachedTools.orEmpty().map { it.exposed }.toSet()
    }

    /** 执行一个 MCP 工具；不是 MCP 工具返回 null。 */
    fun call(exposed: String, rawArgs: String?): String? {
        ensureLoaded()
        val tool = cachedTools.orEmpty().firstOrNull { it.exposed == exposed } ?: return null
        val args: JsonObject = if (rawArgs.isNullOrBlank() || rawArgs.trim() == "{}") {
            JsonObject(emptyMap())
        } else {
            runCatching { json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull()
                ?: return "ERROR: MCP 工具 $exposed 的参数不是合法 JSON 对象：${rawArgs?.take(200)}"
        }
        val client = clients[tool.server] ?: return "ERROR: MCP 服务器 ${tool.server} 未连接，请先重新加载 MCP。"
        return try {
            client.connectIfNeeded()
            val result = client.callTool(tool.original, args)
            formatResult(result)
        } catch (t: Throwable) {
            "ERROR: MCP ${tool.server}/${tool.original} 调用失败：${t.message ?: t.javaClass.simpleName}"
        }
    }

    private fun formatResult(result: JsonObject): String {
        val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
        val content = result["content"] as? JsonArray
        val parts = ArrayList<String>()
        content?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            when (o["type"]?.jsonPrimitive?.contentOrNull) {
                "text" -> o["text"]?.jsonPrimitive?.contentOrNull?.let { parts.add(it) }
                "image" -> {
                    val mime = o["mimeType"]?.jsonPrimitive?.contentOrNull ?: "image"
                    val data = o["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    parts.add("[图片 $mime，base64 ${data.length} 字符]")
                }
                "resource" -> {
                    val r = o["resource"] as? JsonObject
                    val txt = r?.get("text")?.jsonPrimitive?.contentOrNull
                    val uri = r?.get("uri")?.jsonPrimitive?.contentOrNull
                    if (txt != null) parts.add(txt) else if (uri != null) parts.add("[资源 $uri]")
                }
                "resource_link" -> {
                    val uri = o["uri"]?.jsonPrimitive?.contentOrNull
                    val name = o["name"]?.jsonPrimitive?.contentOrNull
                    parts.add("[资源链接 ${name ?: ""} ${uri ?: ""}]".trim())
                }
                else -> parts.add(o.toString())
            }
        }
        if (parts.isEmpty()) {
            val fallback = listOf("structuredContent", "toolResult").mapNotNull { result[it]?.toString() }.firstOrNull()
            if (fallback != null) parts.add(fallback)
        }
        var text = parts.joinToString("\n").trim()
        if (text.length > 30_000) text = text.take(30_000) + "\n…(截断)"
        if (text.isBlank()) text = "（MCP 工具没有返回文本内容）"
        return if (isError) "ERROR: $text" else text
    }

    fun status(): JsonObject {
        ensureLoaded()
        val tools = cachedTools.orEmpty()
        val rows = servers().map { s ->
            val name = s["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val enabled = s["enabled"]?.jsonPrimitive?.booleanOrNull ?: true
            val client = clients[name]
            buildJsonObject {
                put("name", name)
                put("command", s["command"]?.jsonPrimitive?.contentOrNull.orEmpty())
                put("args", s["args"]?.let { if (it is JsonPrimitive) it else JsonPrimitive(it.toString()) } ?: JsonPrimitive(""))
                put("enabled", enabled)
                put("connected", client?.alive == true)
                put("tools", tools.count { it.server == name })
                if (client?.lastErr?.isNotBlank() == true) put("error", client?.lastErr)
            }
        }
        return buildJsonObject {
            put("servers", JsonArray(rows))
            put("tools", JsonArray(tools.map { buildJsonObject {
                put("name", it.exposed); put("server", it.server); put("original", it.original)
                put("description", it.description.take(300))
            } }))
            put("lastError", lastError)
            put("config_file", mcpFile.absolutePath)
        }
    }

    // ------------------------------------------------------------ 单个服务器的 JSON-RPC 客户端

    private class Client(val serverName: String) {
        private var command: String = ""
        private var args: List<String> = emptyList()
        private var env: Map<String, String> = emptyMap()
        private var cwd: String = ""

        @Volatile var proc: Process? = null
        @Volatile var alive: Boolean = false
        @Volatile var lastErr: String = ""
        @Volatile private var initialized: Boolean = false
        private var reader: Thread? = null
        private var errReader: Thread? = null

        private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
        private val idGen = AtomicLong(1)
        private val writeLock = Any()

        fun configure(cmd: String, a: List<String>, e: Map<String, String>, c: String) {
            val changed = cmd != command || a != args || e != env || c != cwd
            if (changed) {
                if (proc != null) stop()
                command = cmd; args = a; env = e; cwd = c
            }
        }

        @Synchronized
        fun connectIfNeeded() {
            val p = proc
            if (alive && initialized && p != null && p.isAlive) return
            stop()
            val pb = ProcessBuilder(listOf(command) + args)
            if (cwd.isNotBlank()) {
                val d = File(cwd)
                pb.directory(if (d.isAbsolute) d else File(System.getProperty("user.home"), cwd))
            }
            pb.environment().putAll(env)
            pb.redirectErrorStream(false)
            val np = try {
                pb.start()
            } catch (t: Throwable) {
                lastErr = "启动失败：${t.message ?: t.javaClass.simpleName}"
                throw RuntimeException(lastErr)
            }
            proc = np
            alive = true
            initialized = false
            lastErr = ""
            reader = Thread({ readLoop(np) }, "aaim-mcp-$serverName-out").apply { isDaemon = true; start() }
            errReader = Thread({
                runCatching {
                    np.errorStream.bufferedReader(Charsets.UTF_8).use { r ->
                        var n = 0
                        while (true) {
                            val line = r.readLine() ?: break
                            if (line.isNotBlank() && n++ < 50) lastErr = line.take(400)
                        }
                    }
                }
            }, "aaim-mcp-$serverName-err").apply { isDaemon = true; start() }
            try {
                request(
                    "initialize",
                    buildJsonObject {
                        put("protocolVersion", "2024-11-05")
                        put("capabilities", JsonObject(emptyMap()))
                        put("clientInfo", buildJsonObject {
                            put("name", "aaim")
                            put("version", "1.5")
                        })
                    },
                    25_000,
                )
                initialized = true
                notify("notifications/initialized", JsonObject(emptyMap()))
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                lastErr = msg
                stop()
                throw RuntimeException(msg)
            }
        }

        @Synchronized
        fun stop() {
            initialized = false
            alive = false
            val p = proc
            proc = null
            if (p != null) {
                runCatching { p.descendants().forEach { it.destroyForcibly() } }
                runCatching { p.destroyForcibly() }
            }
            failPending("MCP $serverName 已断开")
            reader = null
            errReader = null
        }

        private fun failPending(reason: String) {
            val keys = pending.keys.toList()
            for (k in keys) pending.remove(k)?.completeExceptionally(RuntimeException(reason))
        }

        private fun readLoop(p: Process) {
            try {
                p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        val t = line.trim()
                        if (t.isEmpty()) continue
                        val o = runCatching { Json.parseToJsonElement(t) as? JsonObject }.getOrNull() ?: continue
                        val idEl = o["id"]
                        if (idEl != null && idEl !is JsonNull && idEl is JsonPrimitive) {
                            val id = idEl.longOrNull ?: idEl.contentOrNull?.toLongOrNull() ?: continue
                            pending.remove(id)?.complete(o)
                        }
                    }
                }
            } catch (_: Throwable) {
                // 读结束/关闭
            } finally {
                if (proc === p) {
                    alive = false
                    initialized = false
                    if (lastErr.isBlank()) lastErr = "MCP $serverName 进程已退出"
                    failPending("MCP $serverName 进程已退出")
                }
            }
        }

        private fun writeLine(p: Process, line: String) {
            synchronized(writeLock) {
                val w = p.outputStream
                w.write((line + "\n").toByteArray(Charsets.UTF_8))
                w.flush()
            }
        }

        private fun request(method: String, params: JsonObject, timeoutMs: Int): JsonObject {
            val p = proc
            if (p == null || !p.isAlive) throw RuntimeException("MCP $serverName 未连接")
            val id = idGen.getAndIncrement()
            val fut = CompletableFuture<JsonObject>()
            pending[id] = fut
            val msg = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            }
            try {
                writeLine(p, msg.toString())
            } catch (t: Throwable) {
                pending.remove(id)
                throw RuntimeException("MCP $serverName 写入失败：${t.message ?: t.javaClass.simpleName}")
            }
            val resp = try {
                fut.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                throw RuntimeException("MCP $serverName 请求超时（$method，${timeoutMs}ms）")
            } catch (e: ExecutionException) {
                throw RuntimeException(e.cause?.message ?: e.message ?: "MCP 请求失败")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw RuntimeException("MCP 请求被中断")
            } finally {
                pending.remove(id)
            }
            val err = resp["error"] as? JsonObject
            if (err != null) {
                throw RuntimeException("MCP $serverName 返回错误：${err["message"]?.jsonPrimitive?.contentOrNull ?: err.toString().take(200)}")
            }
            return (resp["result"] as? JsonObject) ?: JsonObject(emptyMap())
        }

        private fun notify(method: String, params: JsonObject) {
            val p = proc ?: return
            runCatching {
                writeLine(p, buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", method)
                    put("params", params)
                }.toString())
            }
        }

        fun listTools(): List<JsonObject> {
            val result = request("tools/list", JsonObject(emptyMap()), 25_000)
            return (result["tools"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        }

        fun callTool(originalName: String, arguments: JsonObject): JsonObject {
            return request(
                "tools/call",
                buildJsonObject {
                    put("name", originalName)
                    put("arguments", arguments)
                },
                180_000,
            )
        }
    }
}
