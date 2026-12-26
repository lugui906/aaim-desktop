package aaim

import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.model.chat.request.json.*
import kotlinx.serialization.json.*
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * 本地插件系统。
 *
 * 目录：~/.aaim/plugins/<任意目录名>/
 * 清单：plugin.json
 *
 * 插件只增加“工具”，不修改 Aaim 本体。工具通过子进程执行：
 *   - 参数以 JSON 写入 stdin
 *   - stdout 作为工具结果
 *   - 退出码非 0 或超时返回 ERROR
 *
 * 插件代码以当前用户权限运行，安装前应确认来源可信。
 */
object Plugins {

    data class Tool(
        val pluginId: String,
        val pluginName: String,
        val name: String,
        val exposedName: String,
        val description: String,
        val command: List<String>,
        val timeoutSec: Int,
        val parameters: JsonObject,
        val required: List<String>,
        val dir: File,
    )

    data class Hook(
        val command: List<String>,
        val timeoutSec: Int,
    )

    data class Ui(
        val css: String? = null,
        val js: String? = null,
        val html: String? = null,
        /** 自动挂载位置：sidebar/topbar/chat/messages/composer/settings/body 或 CSS 选择器。 */
        val slot: String? = null,
        /** CSS 变量主题；键名见 app.js 的 applyPluginTheme。 */
        val theme: JsonObject? = null,
        val themeDark: JsonObject? = null,
    )

    data class Asset(val bytes: ByteArray, val type: String)

    data class Info(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val enabled: Boolean,
        val tools: List<Tool>,
        val dir: File,
        val error: String = "",
        val instructions: String = "",
        val beforeTurn: List<Hook> = emptyList(),
        val afterTurn: List<Hook> = emptyList(),
        val ui: Ui? = null,
    )

    /** 插件根目录；首次使用时自动创建。 */
    fun dir(): File =
        File(File(System.getProperty("user.home"), ".aaim"), "plugins").apply { mkdirs() }

    @Volatile
    private var cache: List<Info>? = null

    /**
     * 把安装包自带的 Linux 虚拟屏插件复制到 ~/.aaim/plugins。
     * 用户已经装过同名插件时绝不覆盖。
     */
    fun ensureBundled() {
        val home = listOfNotNull(
            System.getenv("AAIM_HOME")?.trim()?.takeIf { it.isNotBlank() },
            "/opt/aaim",
        ).firstOrNull { File(it, "deskwright/plugin/plugin.json").isFile } ?: return
        val src = File(home, "deskwright/plugin")
        val dest = File(dir(), "deskwright")
        if (dest.exists()) return
        runCatching {
            src.copyRecursively(dest, overwrite = false)
            AimLog.info("plugins.bundled", "id" to "deskwright", "dest" to dest.absolutePath)
            reload()
        }.onFailure { AimLog.warn("plugins.bundled.fail", "err" to it.message) }
    }

    /** 重新扫描插件目录。清单写错只影响该插件，不会让其他插件消失。 */
    fun reload(): List<Info> {
        val root = dir()
        val list = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            ?.map { loadOne(it) }
            ?: emptyList()
        cache = list
        AimLog.info("plugins.reload", "count" to list.size, "tools" to list.sumOf { it.tools.size })
        return list
    }

    fun infos(): List<Info> = cache ?: reload()

    fun enabledInfo(): List<Info> = infos().filter { it.enabled }

    fun specs(): List<ToolSpecification> =
        enabledInfo().flatMap { it.tools }.mapNotNull { runCatching { spec(it) }.getOrNull() }

    fun find(exposedName: String): Tool? =
        enabledInfo().flatMap { it.tools }.firstOrNull { it.exposedName == exposedName }

    /** 插件注入给模型的常驻说明。 */
    fun instructionsBlock(): String =
        enabledInfo().mapNotNull { p ->
            p.instructions.takeIf { it.isNotBlank() }?.let {
                "\n\n# 插件：${p.name}\n$it"
            }
        }.joinToString("")

    /** 每轮开始前运行 before_turn 钩子，返回追加到 system prompt 的文本。 */
    fun beforeTurn(sid: String, userText: String, history: List<HistMsg>): String {
        val plugins = enabledInfo().filter { it.beforeTurn.isNotEmpty() }
        if (plugins.isEmpty()) return ""
        val payload = buildJsonObject {
            put("event", "before_turn")
            put("sid", sid)
            put("user", userText.take(8000))
            put("history", buildJsonArray {
                history.takeLast(20).forEach { h ->
                    add(buildJsonObject {
                        put("role", h.role)
                        put("content", h.content.take(2000))
                    })
                }
            })
        }.toString()
        val extra = StringBuilder()
        plugins.forEach { p ->
            p.beforeTurn.forEach { hook ->
                val t = Tool(
                    pluginId = p.id, pluginName = p.name, name = "before_turn",
                    exposedName = "before_turn", description = "", command = hook.command,
                    timeoutSec = hook.timeoutSec, parameters = JsonObject(emptyMap()),
                    required = emptyList(), dir = p.dir,
                )
                val out = run(t, payload)
                if (out.startsWith("ERROR:")) {
                    AimLog.warn("plugins.hook.fail", "plugin" to p.id, "hook" to "before_turn",
                        "out" to out.take(200))
                } else {
                    val text = hookText(out)
                    if (text.isNotBlank()) {
                        if (extra.isNotEmpty()) extra.append("\n")
                        extra.append(text)
                    }
                }
            }
        }
        return if (extra.isBlank()) "" else "\n\n# 插件本轮补充\n" + extra.toString()
    }

    /** after_turn 只做通知/副作用；返回给界面的可选提示文本。 */
    fun afterTurn(sid: String, answer: String, ok: Boolean): String {
        val plugins = enabledInfo().filter { it.afterTurn.isNotEmpty() }
        if (plugins.isEmpty()) return ""
        val payload = buildJsonObject {
            put("event", "after_turn")
            put("sid", sid)
            put("ok", ok)
            put("answer", answer.take(8000))
        }.toString()
        val notes = StringBuilder()
        plugins.forEach { p ->
            p.afterTurn.forEach { hook ->
                val t = Tool(
                    pluginId = p.id, pluginName = p.name, name = "after_turn",
                    exposedName = "after_turn", description = "", command = hook.command,
                    timeoutSec = hook.timeoutSec, parameters = JsonObject(emptyMap()),
                    required = emptyList(), dir = p.dir,
                )
                val out = run(t, payload)
                if (out.startsWith("ERROR:")) {
                    AimLog.warn("plugins.hook.fail", "plugin" to p.id, "hook" to "after_turn",
                        "out" to out.take(200))
                } else {
                    val text = hookText(out)
                    if (text.isNotBlank()) {
                        if (notes.isNotEmpty()) notes.append("\n")
                        notes.append(text)
                    }
                }
            }
        }
        return notes.toString()
    }

    private fun hookText(raw: String): String {
        val t = raw.trim()
        if (t.isBlank() || t == "（插件没有输出）") return ""
        if (!t.startsWith("{")) return t
        val o = runCatching { Json.parseToJsonElement(t) as? JsonObject }.getOrNull() ?: return t
        return sequenceOf("system_append", "append", "message", "text")
            .mapNotNull { o[it]?.jsonPrimitive?.contentOrNull }
            .firstOrNull { it.isNotBlank() }
            ?: ""
    }

    /** 给 UI 用的启用插件清单；只暴露资产 URL，不暴露脚本内容。 */
    fun uiJson(base: String): JsonArray = buildJsonArray {
        enabledInfo().forEach { p ->
            val ui = p.ui ?: return@forEach
            add(buildJsonObject {
                put("id", p.id)
                put("name", p.name)
                val q = java.net.URLEncoder.encode(p.id, "UTF-8")
                ui.css?.let { put("css", "$base/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
                ui.js?.let { put("js", "$base/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
                ui.html?.let { put("html", "$base/api/plugins/asset?id=$q&file=" + java.net.URLEncoder.encode(it, "UTF-8")) }
                ui.slot?.let { put("slot", it) }
                ui.theme?.let { put("theme", it) }
                ui.themeDark?.let { put("theme_dark", it) }
            })
        }
    }

    /** 读取插件目录内的资产；阻止 ../ 越界。 */
    fun asset(id: String, rel: String): Asset? {
        val p = enabledInfo().firstOrNull { it.id == id } ?: return null
        if (rel.isBlank() || rel.contains("..") || rel.startsWith("/") || rel.startsWith("\\")) return null
        val root = p.dir.canonicalFile
        val f = File(root, rel).canonicalFile
        if (!f.path.startsWith(root.path + File.separator) || !f.isFile) return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        val type = when (f.extension.lowercase()) {
            "js", "mjs" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "html", "htm" -> "text/html; charset=utf-8"
            "json" -> "application/json; charset=utf-8"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            "woff2" -> "font/woff2"
            else -> "text/plain; charset=utf-8"
        }
        return Asset(bytes, type)
    }

    fun summary(): String {
        val list = infos()
        if (list.isEmpty()) return "当前没有插件。插件目录：${dir().absolutePath}"
        val lines = list.map { p ->
            val state = if (p.enabled) "启用" else "停用"
            val err = if (p.error.isBlank()) "" else "（${p.error}）"
            "- ${p.name} ${p.version} [$state]：${p.tools.size} 个工具$err"
        }
        return "插件目录：${dir().absolutePath}\n" + lines.joinToString("\n")
    }

    /** 启用/停用：用目录里的 .disabled 标记，不修改用户的 plugin.json。 */
    fun setEnabled(id: String, enabled: Boolean): Boolean {
        val p = infos().firstOrNull { it.id == id } ?: return false
        return runCatching {
            val marker = File(p.dir, ".disabled")
            if (enabled) marker.delete() else marker.writeText("1")
            cache = null
            true
        }.getOrDefault(false)
    }

    /** 删除插件目录。只允许删除 plugins 根目录下的子目录。 */
    fun delete(id: String): Boolean {
        val p = infos().firstOrNull { it.id == id } ?: return false
        val pluginDir = p.dir
        if (!pluginDir.canonicalPath.startsWith(dir().canonicalPath + File.separator)) return false
        return runCatching {
            pluginDir.deleteRecursively()
            cache = null
            true
        }.getOrDefault(false)
    }

    /** 从任意文件夹安装：目标目录名使用源文件夹名。 */
    fun install(source: File): String {
        if (!source.isDirectory) return "安装失败：不是文件夹"
        val manifest = File(source, "plugin.json")
        if (!manifest.isFile) return "安装失败：文件夹里没有 plugin.json"
        val root = dir()
        val name = source.name.ifBlank { "plugin" }
        val dest = File(root, name)
        if (dest.exists()) return "安装失败：${dest.name} 已存在"
        return runCatching {
            source.copyRecursively(dest, overwrite = false)
            cache = null
            "已安装到 ${dest.absolutePath}"
        }.getOrElse { "安装失败：${it.message}" }
    }

    /** 安装一个最小示例，方便直接看到效果。需要系统有 python3。 */
    fun installExample(): String {
        val dest = File(dir(), "hello")
        if (dest.exists()) return "示例插件已存在：${dest.absolutePath}"
        dest.mkdirs()
        File(dest, "plugin.json").writeText(
            """
            {
              "name": "你好插件",
              "version": "1.0.0",
              "description": "最小示例：向指定名字问好。",
              "tools": [
                {
                  "name": "hello",
                  "description": "向一个人问好。",
                  "command": ["python3", "main.py"],
                  "timeout_sec": 20,
                  "parameters": {
                    "name": {
                      "type": "string",
                      "description": "要问候的名字",
                      "required": true
                    }
                  }
                }
              ]
            }
            """.trimIndent()
        )
        File(dest, "main.py").writeText(
            """
            import json
            import sys

            args = json.load(sys.stdin)
            print("你好，" + args.get("name", "世界") + "！")
            """.trimIndent()
        )
        cache = null
        return "示例已安装：${dest.absolutePath}"
    }

    fun openDir(): String = runCatching {
        val os = System.getProperty("os.name").lowercase()
        val cmd = when {
            os.contains("win") -> listOf("explorer.exe", dir().absolutePath)
            os.contains("mac") -> listOf("open", dir().absolutePath)
            else -> listOf("xdg-open", dir().absolutePath)
        }
        ProcessBuilder(cmd).start()
        "已打开插件目录：${dir().absolutePath}"
    }.getOrElse { "打开目录失败：${it.message}" }

    // ------------------------------------------------------------ 清单解析

    private fun loadOne(d: File): Info {
        val id = d.name
        val pluginKey = slug(d.name)
        val manifest = File(d, "plugin.json")
        if (!manifest.isFile) {
            return Info(id, d.name, "", "", false, emptyList(), d, "缺少 plugin.json")
        }
        val root = runCatching {
            Json.parseToJsonElement(manifest.readText()) as? JsonObject
        }.getOrNull() ?: return Info(id, d.name, "", "", false, emptyList(), d, "plugin.json 不是合法对象")

        val name = root["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: d.name
        val version = root["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val description = root["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val disabled = File(d, ".disabled").isFile ||
            // 内置 BetterChat 已支持图片；旧的 better_chat 插件没有图片输入，
            // 且会抢同名工具，留着只会让模型选错。
            d.name == "better_chat"
        // 启用/停用由目录里的 .disabled 标记控制；manifest 里的 enabled 只作文档提示，
        // 这样设置页的“启用”按钮对任何插件都有效。
        val enabled = true
        val errors = mutableListOf<String>()
        val used = HashSet<String>()
        val tools = (root["tools"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { raw ->
            val o = raw as? JsonObject ?: return@mapNotNull null
            val toolName = o["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (toolName.isBlank()) {
                errors += "有一个工具缺少 name"
                return@mapNotNull null
            }
            val command = when (val c = o["command"]) {
                is JsonArray -> c.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
                is JsonPrimitive -> listOfNotNull(c.contentOrNull?.takeIf(String::isNotBlank))
                else -> emptyList()
            }
            if (command.isEmpty()) {
                errors += "$toolName 缺少 command"
                return@mapNotNull null
            }
            val params = o["parameters"] as? JsonObject ?: JsonObject(emptyMap())
            val req = LinkedHashSet<String>()
            (o["required"] as? JsonArray)?.forEach {
                it.jsonPrimitive.contentOrNull?.let(req::add)
            }
            params.forEach { (k, v) ->
                if ((v as? JsonObject)?.get("required")?.jsonPrimitive?.booleanOrNull == true) req += k
            }
            val nameBase = "plugin_${pluginKey}_${slug(toolName)}".take(55)
            var exposed = nameBase
            var n = 2
            while (!used.add(exposed)) {
                exposed = (nameBase.take(52) + "_" + (n++)).take(60)
            }
            Tool(
                pluginId = pluginKey,
                pluginName = name,
                name = toolName,
                exposedName = exposed,
                description = o["description"]?.jsonPrimitive?.contentOrNull
                    ?: "插件 $name 提供的工具 $toolName",
                command = command,
                timeoutSec = (o["timeout_sec"]?.jsonPrimitive?.intOrNull ?: 60).coerceIn(1, 600),
                parameters = params,
                required = req.filter { params.containsKey(it) },
                dir = d,
            )
        }
        // 行为与界面扩展
        val agent = root["agent"] as? JsonObject
        val instructions = (
            agent?.get("instructions")?.jsonPrimitive?.contentOrNull
                ?: root["instructions"]?.jsonPrimitive?.contentOrNull
                ?: ""
            ).trim()
        fun hook(key: String): List<Hook> {
            val raw = agent?.get(key) ?: root[key] ?: return emptyList()
            // 两种写法都支持：
            //   "before_turn": ["python3", "before.py"]            // 单条命令
            //   "before_turn": [["python3","a.py"], {"command":[...]}] // 多条钩子
            val items = when {
                raw is JsonArray && raw.isNotEmpty() && raw.all { it is JsonPrimitive } -> listOf(raw)
                raw is JsonArray -> raw.toList()
                else -> listOf(raw)
            }
            return items.mapNotNull { e ->
                val o = e as? JsonObject
                val cmd = when (val c = o?.get("command") ?: e) {
                    is JsonArray -> c.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
                    is JsonPrimitive -> listOfNotNull(c.contentOrNull?.takeIf(String::isNotBlank))
                    else -> emptyList()
                }
                if (cmd.isEmpty()) null else Hook(cmd, (o?.get("timeout_sec")?.jsonPrimitive?.intOrNull ?: 20).coerceIn(1, 600))
            }
        }
        val beforeTurn = hook("before_turn")
        val afterTurn = hook("after_turn")
        val uiObj = root["ui"] as? JsonObject
        fun uiFile(key: String): String? {
            val v = uiObj?.get(key)?.jsonPrimitive?.contentOrNull?.trim() ?: return null
            if (v.isBlank()) return null
            if (v.contains("..") || v.startsWith("/") || v.startsWith("\\")) {
                errors += "ui.$key 路径非法"
                return null
            }
            if (!File(d, v).isFile) {
                errors += "ui.$key 文件不存在：$v"
                return null
            }
            return v
        }
        val uiSlot = uiObj?.get("slot")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
        val uiTheme = uiObj?.get("theme") as? JsonObject
        val uiThemeDark = (uiObj?.get("theme_dark") ?: uiObj?.get("dark")) as? JsonObject
        val ui = Ui(
            uiFile("css"), uiFile("js"), uiFile("html"),
            slot = uiSlot,
            theme = uiTheme,
            themeDark = uiThemeDark,
        ).takeIf {
            it.css != null || it.js != null || it.html != null ||
                it.theme != null || it.themeDark != null
        }
        return Info(
            id, name, version, description,
            enabled = enabled && !disabled,
            tools = tools,
            dir = d,
            error = errors.joinToString("；"),
            instructions = instructions,
            beforeTurn = beforeTurn,
            afterTurn = afterTurn,
            ui = ui,
        )
    }

    private fun spec(t: Tool): ToolSpecification {
        val props = LinkedHashMap<String, JsonSchemaElement>()
        t.parameters.forEach { (key, raw) ->
            val o = raw as? JsonObject
            val type = o?.get("type")?.jsonPrimitive?.contentOrNull?.lowercase() ?: "string"
            val desc = o?.get("description")?.jsonPrimitive?.contentOrNull ?: ""
            val el: JsonSchemaElement = when (type) {
                "integer" -> JsonIntegerSchema.builder().description(desc).build()
                "number" -> JsonNumberSchema.builder().description(desc).build()
                "boolean" -> JsonBooleanSchema.builder().description(desc).build()
                "array" -> JsonArraySchema.builder().description(desc)
                    .items(JsonStringSchema.builder().description("数组元素").build()).build()
                "object" -> JsonObjectSchema.builder().description(desc).build()
                else -> {
                    val enum = (o?.get("enum") as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?.takeIf { it.isNotEmpty() }
                    val fullDesc = if (enum == null) desc
                        else (desc + "（可选值：" + enum.joinToString("/") + "）").trim()
                    JsonStringSchema.builder().description(fullDesc).build()
                }
            }
            props[key] = el
        }
        val schema = JsonObjectSchema.builder()
            .addProperties(props)
            .required(t.required.filter { props.containsKey(it) })
            .additionalProperties(false)
            .build()
        return ToolSpecification.builder()
            .name(t.exposedName)
            .description("[插件 ${t.pluginName}] ${t.description}")
            .parameters(schema)
            .build()
    }

    // ------------------------------------------------------------ 执行

    /**
     * 执行插件工具。onStart/onDone 由 Tools 用来登记进程，
     * 这样用户在界面上点“停止”时也能杀掉插件子进程。
     */
    fun run(
        t: Tool,
        rawArgs: String?,
        onStart: (Process) -> Unit = {},
        onDone: (Process) -> Unit = {},
        onProgress: (String) -> Unit = {},
    ): String {
        val args = if (rawArgs.isNullOrBlank() || rawArgs.trim() == "{}") {
            JsonObject(emptyMap())
        } else {
            runCatching { Json.parseToJsonElement(rawArgs) as? JsonObject }.getOrNull()
                ?: return "ERROR: 插件参数不是合法 JSON 对象：${rawArgs.take(200)}"
        }
        val missing = t.required.filter { !args.containsKey(it) }
        if (missing.isNotEmpty()) return "ERROR: 插件 ${t.name} 缺少参数：${missing.joinToString("、")}"

        val isWin = System.getProperty("os.name").lowercase().contains("win")
        // Windows 安装包的 Python 只提供 python.exe，没有 python3 别名。
        // 插件统一写 python3，在 Windows 上自动降级到 python，其他平台不变。
        val command = if (isWin && t.command.isNotEmpty() &&
            t.command.first().equals("python3", ignoreCase = true)
        ) listOf("python") + t.command.drop(1) else t.command
        val pb = if (command.size == 1) {
            if (isWin) ProcessBuilder("cmd", "/d", "/s", "/c", command[0])
            else ProcessBuilder("bash", "-lc", command[0])
        } else {
            ProcessBuilder(command)
        }
        pb.directory(t.dir)
        pb.redirectErrorStream(true)
        pb.environment().apply {
            put("AAIM_PLUGIN_ID", t.pluginId)
            put("AAIM_PLUGIN_TOOL", t.name)
            put("AAIM_PLUGIN_DIR", t.dir.absolutePath)
            if (isWin) {
                put("PYTHONIOENCODING", "utf-8")
                put("PYTHONUTF8", "1")
            }
        }

        val p = runCatching { pb.start() }.getOrElse {
            return "ERROR: 插件启动失败：${it.message}"
        }
        onStart(p)
        val out = StringBuilder()
        val maxOut = if (t.pluginId == "better_chat") 2_000_000 else 60_000
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader(StandardCharsets.UTF_8).use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("@@PROGRESS@@")) {
                            runCatching { onProgress(line.removePrefix("@@PROGRESS@@").trim()) }
                        } else if (out.length < maxOut) {
                            out.append(line).append('\n')
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        return try {
            runCatching {
                p.outputStream.use { it.write(args.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val finished = p.waitFor(t.timeoutSec.toLong(), TimeUnit.SECONDS)
            if (!finished) {
                runCatching { p.descendants().forEach { it.destroyForcibly() } }
                p.destroyForcibly()
                reader.join(300)
                val partial = out.toString().trim().take(4000)
                "ERROR: 插件 ${t.name} 超时（${t.timeoutSec}s），已终止" +
                    if (partial.isBlank()) "" else "\n--- 已产生的输出 ---\n$partial"
            } else {
                reader.join(500)
                val body = out.toString().trim()
                if (p.exitValue() != 0) {
                    "ERROR: 插件 ${t.name} 退出码 ${p.exitValue()}" +
                        if (body.isBlank()) "" else "\n$body"
                } else if (body.isBlank()) {
                    "（插件没有输出）"
                } else {
                    // Better-chat 是问答答案，不能按普通插件日志截断；其他插件仍保留 20K 保护。
                    if (body.length > 20_000 && t.pluginId != "better_chat") body.take(20_000) + "\n…(截断)" else body
                }
            }
        } finally {
            runCatching { onDone(p) }
        }
    }

    private fun slug(raw: String): String {
        val s = raw.trim().replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_')
        return s.ifBlank { "plugin" }.take(48)
    }
}
