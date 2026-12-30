package aaim

import kotlinx.serialization.json.*
import dev.langchain4j.agent.tool.P
import dev.langchain4j.agent.tool.Tool
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.agent.tool.ToolSpecifications
import dev.langchain4j.data.image.Image
import dev.langchain4j.data.message.ImageContent
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * Aaim 的工具集：既包含 opencode 那类"动手能力"（shell / 文件 / 网页），
 * 也包含 Chinai3 的"看屏幕 + 点屏幕"。
 *
 * 所有工具都是同步阻塞的；Agent 在 IO 线程里调用。
 */
class Tools(@Volatile var cfg: Config, private val platform: Platform) {

    /**
     * 截图/图片按「回合」分桶存放。
     *
     * 以前是一个全局 ArrayList：两个窗口同时对话时，A 窗口 readFile 读到的图
     * 会被 B 窗口这一轮的 takeImages 当成"刚才的截图"塞进 B 的上下文。
     */
    private val imagesByTurn = java.util.concurrent.ConcurrentHashMap<Long, MutableList<ImageContent>>()

    /** 子 agent 管理器；由 Agent 在构造后注入（两者互相引用，只能晚绑定）。 */
    @Volatile var subAgents: SubAgents? = null

    // ---- 前台 GUI 硬拦截：桌面任务必须先 hiddenStart ----
    @Volatile private var backgroundTask = false
    @Volatile private var userDesktopAllowed = false
    private val progressSinks = ThreadLocal<((String) -> Unit)?>()
    // 按回合存，不用 ThreadLocal：工具执行器可能换线程，ThreadLocal 会丢图片。
    private val turnImagesByTurn = java.util.concurrent.ConcurrentHashMap<Long, List<Pair<String, String>>>()

    fun setTurnImages(turnId: Long, images: List<Pair<String, String>>) {
        if (images.isEmpty()) turnImagesByTurn.remove(turnId)
        else turnImagesByTurn[turnId] = images
    }
    fun clearTurnImages(turnId: Long) { turnImagesByTurn.remove(turnId) }

    // 任务完成后的「下一步」按钮，也按回合存；点击动作由前端发回一条消息。
    private val suggestSinksByTurn = java.util.concurrent.ConcurrentHashMap<Long, (String, String) -> Unit>()
    fun setSuggestSink(turnId: Long, sink: ((String, String) -> Unit)?) {
        if (sink == null) suggestSinksByTurn.remove(turnId) else suggestSinksByTurn[turnId] = sink
    }

    /**
     * 当前平台用得了的工具清单（给模型看的 schema）。
     *
     * 为什么需要：`@Tool` 注解会把**所有**方法都注册进去，包括 hiddenStart /
     * storeStart 这一整套只在 Windows 有实现的隐藏桌面工具。Linux 上它们必然
     * 返回 "ERROR: 隐藏桌面只支持 Windows"，却仍然占着 29 个工具的 schema、
     * 约 2.4K token —— 既白烧钱，又让模型在一堆用不了的工具里做选择，容易误调用。
     *
     * 这里按平台过滤，两个调用方（Agent.runTurn 和 SubAgents.loop）都用它，
     * 避免子 agent 又看到一整套废工具。
     */
    // 新对话默认开启的必要工具；没有“基础/高级”分层，只有开/关。
    private val defaultOnTools = setOf(
        // 默认开启全部工具：成本优化放到「发送」环节做，不再靠隐藏能力省 token。
        "sh", "shell", "parallelSh", "read", "readFile", "read", "write", "writeFile", "edit", "editFile",
        "appendFile", "deleteFile", "renameFile", "copyFile", "listDir", "glob", "grep", "patch",
        "nameConversation", "suggestNext",
        "fetchUrl", "webSearch", "imageSearch",
        "browserOpen", "browserText", "browserClick", "browserType",
        "browserEval", "browserScreenshot", "browserClose",
        "remember", "recall", "betterChat", "designWithChat",
        "planSet", "planUpdate", "planStatus", "planClear",
        "enableGuiTools", "disableGuiTools",
        "listTools", "enableTool", "disableTool",
        "automationAdd", "automationList", "automationRuns", "automationRemove",
        "heartbeatSet", "heartbeatStatus", "heartbeatNote",
        "transcriptSearch", "mcpRefresh", "mcpList",
        "conversationList", "conversationSummary", "conversationSend", "conversationCreate",
        "systemNotify", "automationSelf",
    )
    private val alwaysTools = setOf(
        "listTools", "enableTool", "disableTool",
        "planSet", "planUpdate", "planStatus", "planClear",
    )
    private val sessionEnabled = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val sessionDisabled = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    @Volatile var policyVersion: Int = 0
        private set

    private fun enabledTools(sid: String?): Set<String> {
        val key = planKey(sid)
        // opencode/Code Mode 思路：默认只下发核心工具，GUI/插件/桌面工具通过
        // listTools + enableTool 按需加载，避免每轮固定携带 78 个 schema（尤其是
        // 4557 token 的插件工具）。allToolSpecs 已按平台过滤，不可用工具不会出现。
        val out = LinkedHashSet<String>(defaultOnTools)
        // MCP 服务器通过 tools/list 暴露出来的工具默认开启（可在会话里 disableTool）。
        out.addAll(Mcp.exposedNames())
        sessionEnabled[key]?.let { out.addAll(it) }
        sessionDisabled[key]?.let { out.removeAll(it) }
        out.addAll(alwaysTools)
        return out
    }

    private fun allToolSpecs(): List<dev.langchain4j.agent.tool.ToolSpecification> {
        val all = dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom(this)
        val windows = isWindowsHost()
        val linuxVirtualOn = !windows &&
            (cfg.root["linux_virtual_desktop"]?.jsonPrimitive?.booleanOrNull ?: true) &&
            LinuxDesk.ready && !LinuxDesk.failed &&
            Plugins.enabledInfo().flatMap { it.tools }.any { it.name == "screen_windows" }
        val base = if (!windows) all.filter { spec ->
            spec.name() !in WINDOWS_ONLY_TOOLS &&
                !(linuxVirtualOn && spec.name() in LEGACY_LINUX_GUI_TOOLS)
        } else all
        val pluginSpecs = Plugins.specs()
        val mcpSpecs = Mcp.specs()
        return if (windows) base + pluginSpecs + mcpSpecs
        else if (linuxVirtualOn) base + pluginSpecs + mcpSpecs
        else base + pluginSpecs.filter { it.name() !in Plugins.enabledInfo().flatMap { p -> p.tools }
            .filter { it.name.startsWith("screen_") }.map { it.exposedName }.toSet() } + mcpSpecs
    }

    /**
     * 工具 schema 交给模型前只做轻量整理：保留完整工具说明和参数说明，
     * 只把超长说明截到 800 字符。早期版本把说明砍到第一句、并删掉所有参数
     * description，模型因此不知道 read 的 offset/limit、patch 的格式，
     * 结果只会用 readFile / sh，编解码工具形同虚设。
     */
    private fun shortenToolDesc(raw: String, max: Int): String {
        val t = raw.trim().replace(Regex("\\s+"), " ")
        return if (t.length <= max) t else t.take(max - 1).trimEnd() + "…"
    }

    /** 压缩参数 JSON Schema：去掉参数级 description / additionalProperties 等冗余字段，保留参数名/类型/required/enum。 */
    private fun compactSchema(el: JsonElement): JsonElement = when (el) {
        is JsonObject -> {
            val out = LinkedHashMap<String, JsonElement>()
            for ((k, v) in el) {
                when (k) {
                    "additionalProperties", "\$schema", "definitions", "description" -> {}
                    else -> out[k] = compactSchema(v)
                }
            }
            JsonObject(out)
        }
        is JsonArray -> JsonArray(el.map { compactSchema(it) })
        else -> el
    }

    private fun simplifySpec(spec: dev.langchain4j.agent.tool.ToolSpecification): dev.langchain4j.agent.tool.ToolSpecification {
        // 压缩工具 schema：主描述压到 220 字内，参数描述去掉（工具主描述仍保留完整用法要点）。
        val desc = shortenToolDesc(spec.description(), 220).ifBlank { spec.name() }
        return runCatching {
            val raw = Json.parseToJsonElement(spec.toJson()).jsonObject.toMutableMap()
            raw["description"] = JsonPrimitive(desc)
            val params = raw["parameters"]
            if (params is JsonObject) raw["parameters"] = compactSchema(params)
            dev.langchain4j.agent.tool.ToolSpecification.fromJson(JsonObject(raw).toString())
        }.getOrDefault(spec)
    }

    fun availableSpecs(sid: String? = null): List<dev.langchain4j.agent.tool.ToolSpecification> {
        // 先算 allToolSpecs：MCP 工具懒加载后，enabledTools 里才能看到它们的名字。
        val list = allToolSpecs()
        val enabled = enabledTools(sid)
        return list.filter { it.name() in enabled }.map(::simplifySpec)
    }

    @Tool("列出全部工具及开/关状态。需要更多能力时看这里，再 enableTool。")
    fun listTools(): String {
        val all = allToolSpecs()
        val enabled = enabledTools(currentSid())
        return all.map { "${it.name()}  [${if (it.name() in enabled) "开" else "关"}]" }
            .sorted().joinToString("\n")
    }

    @Tool("一次性开启多个工具，names 用逗号/空格/换行分隔。")
    fun enableTool(@P(name = "names") names: String): String {
        val requested = names.split(Regex("[,，\\s]+")).filter { it.isNotBlank() }.distinct()
        if (requested.isEmpty()) return "ERROR: names 不能为空"
        val all = allToolSpecs().map { it.name() }.toSet()
        val bad = requested.filter { it !in all }
        if (bad.isNotEmpty()) return "ERROR: 没有这些工具：${bad.joinToString(", ")}"
        val key = planKey(currentSid())
        val set = sessionEnabled.computeIfAbsent(key) { java.util.Collections.synchronizedSet(LinkedHashSet()) }
        val off = sessionDisabled[key]
        requested.forEach { set.add(it); off?.remove(it) }
        policyVersion++
        return "opened: ${requested.joinToString(", ")}"
    }

    @Tool("一次性关闭多个工具，names 用逗号/空格/换行分隔；管理工具不能关闭。")
    fun disableTool(@P(name = "names") names: String): String {
        val requested = names.split(Regex("[,，\\s]+")).filter { it.isNotBlank() }.distinct()
        if (requested.isEmpty()) return "ERROR: names 不能为空"
        val all = allToolSpecs().map { it.name() }.toSet()
        val bad = requested.filter { it !in all }
        if (bad.isNotEmpty()) return "ERROR: 没有这些工具：${bad.joinToString(", ")}"
        val blocked = requested.filter { it in alwaysTools }
        val key = planKey(currentSid())
        val off = sessionDisabled.computeIfAbsent(key) { java.util.Collections.synchronizedSet(LinkedHashSet()) }
        val on = sessionEnabled[key]
        requested.filter { it !in alwaysTools }.forEach { off.add(it); on?.remove(it) }
        policyVersion++
        return "closed: ${requested.filter { it !in alwaysTools }.joinToString(", ")}" +
            if (blocked.isNotEmpty()) "（管理工具保持开启：${blocked.joinToString(", ")}）" else ""
    }

    /** ToolArgs 找不到内置方法时调用；不是插件工具则返回 null。 */
    fun setProgressSink(fn: ((String) -> Unit)?) {
        progressSinks.set(fn)
    }

    fun executePlugin(name: String, rawArgs: String?): String? {
        // MCP 工具（mcp_<server>_<tool>）走 JSON-RPC 子进程；不是 MCP 名字时返回 null。
        if (name.startsWith("mcp_")) {
            Mcp.call(name, rawArgs)?.let { return it }
        }
        val t = Plugins.find(name) ?: return null
        val turnId = currentTurnId()
        val sink = progressSinks.get()
        val out = Plugins.run(
            t, rawArgs,
            onStart = { p -> registerProc(turnId, p) },
            onDone = { p -> unregisterProc(turnId, p) },
            onProgress = { line -> runCatching { sink?.invoke(line) } },
        )
        if (!isWindowsHost() && t.name.startsWith("screen_")) {
            val bad = out.contains("[出错]") || out.contains("启动失败") ||
                out.contains("extension_unavailable") || out.contains("deskwright 没回话") ||
                out.contains("缺少 deskwright") || out.contains("虚拟屏启动失败")
            LinuxDesk.failed = bad
        }
        return out
    }

    @Tool("重新扫描 ~/.aaim/plugins，安装/修改插件后调用；返回当前插件和工具数量。")
    fun reloadPlugins(): String {
        LinuxDesk.failed = false
        return Plugins.reload().let { Plugins.summary() }
    }

    /** 只在 Windows 上有实现的工具；Linux 下不进 schema。 */
    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    // ---- 会话内执行计划（不落盘，切换对话即失效） ----
    //
    // **按窗口隔离**。原来只有一份全局 planTitle/planSteps，于是两个窗口
    // 共用同一个清单：A 窗口 planSet 会把 B 窗口正在看的计划整个覆盖掉，
    // B 的前端还在每秒轮询，看到的就是"计划表自己变了"。
    // key 用窗口 sid（和 /api/chat 的 sid 一致），主 agent 的每个回合
    // 通过 asTurn(turnId, sid) 把 sid 放进 ThreadLocal，工具里就能取到。
    /** 便于测试/排查：某个 sid 当前的计划条数（持久化在 Plans）。 */
    fun planSizeOf(sid: String): Int = Plans.get(planKey(sid)).steps.size

    /** 空 sid 归一到一个固定键，避免出现 "" 和 "default" 两份。 */
    private fun planKey(sid: String?): String = sid?.trim()?.takeIf { it.isNotBlank() } ?: "default"

    /** 当前线程正在服务的窗口 sid（由 asTurn 设置）。 */
    private val sidOfThread = ThreadLocal<String>()

    fun currentSid(): String = runCatching { sidOfThread.get() }.getOrNull().orEmpty()

    fun resetPlan(sid: String? = null) {
        // 持久化的计划不因切换对话被清空（首页待办要汇总所有未完成步骤）；只清指定 sid。
        if (sid != null) Plans.clear(planKey(sid))
    }

    /**
     * 给 Web UI 的实时计划面板用的快照（来自持久化 Plans）。
     *
     * 工具是阻塞执行的，planSet/planUpdate 没法直接往流里写事件；前端每秒拉一次
     * /api/plan，比给每个工具加 emit 回调更简单，也不会把计划写进对话历史。
     */
    fun planSnapshot(sid: String? = null): JsonObject {
        val key = planKey(if (sid.isNullOrBlank()) currentSid() else sid)
        return Plans.snapshot(key)
    }

    private fun renderPlan(): String {
        val p = Plans.get(planKey(currentSid()))
        val steps = p.steps
        val title = p.title
        if (steps.isEmpty()) return "当前没有任务拆解。多步任务先用 planSet 拆解。"
        val head = if (title.isBlank()) "任务拆解" else "任务拆解：$title"
        val body = steps.mapIndexed { i, s ->
            val mark = when (s.status) {
                "done" -> "[x]"; "doing" -> "[>]"; "blocked" -> "[!]"; else -> "[ ]"
            }
            val note = if (s.note.isBlank()) "" else " — ${s.note}"
            "$mark ${i + 1}. ${s.text}$note"
        }.joinToString("\n")
        val done = steps.count { it.status == "done" }
        return "$head（$done/${steps.size}）\n$body"
    }

    /**
     * 前台 GUI 的放行条件。
     *
     * Windows 有"隐藏桌面"，所以要求先 hiddenStart，避免在用户桌面上乱点。
     * **Linux 没有隐藏桌面这个机制**（HiddenDesktop.available() = isWindows()），
     * 天生就是直接在用户桌面上用 AT-SPI / tine 操作，因此不需要这道前置。
     *
     * 这里必须显式放行 Linux：放行标志 backgroundTask 只有 hidden* 工具会设，
     * 而它们全是 Windows 专属、Linux 下不进 schema，不放行的话
     * readScreen / look / tap / clickElement 在 Linux 上会被全部拒绝 ——
     * 等于把 Linux 的屏幕能力整个废掉。
     */
    private fun guardForeground(what: String): String? {
        if (cfg.unlimitedMode) return null
        if (!isWindowsHost()) return null
        if (backgroundTask || userDesktopAllowed) return null
        return "拒绝执行 $what：桌面程序任务必须先用 hiddenStart(exe, args) 在隐藏桌面里做，不要在用户桌面上" +
            "截图/激活/挪窗口。只有用户明确要求查看或操作他自己的桌面时，才调用 allowUserDesktop(\"原因\") 放行。" +
            "网页任务请用 browserOpen / browserText。"
    }

    /** 由 nameConversation 工具设置，Agent 会在工具执行后发出 aim_title。 */
    @Volatile private var pendingTitle: String? = null

    fun takeTitle(): String? {
        val t = pendingTitle
        pendingTitle = null
        return t
    }

    /**
     * 当前回合 id（**线程内**有效）。sh 启动的进程、readFile 读到的图片都按回合归属，
     * 于是「某个窗口点停止」只会停掉自己那一轮，不会顺手杀掉另一个窗口正在跑的命令。
     *
     * 用 ThreadLocal 而不是共享字段：两个窗口的回合可能同时在不同线程上跑工具，
     * 共享字段一定会互相覆盖。工具都是同步阻塞调用，所以「设好 → 调用 → 清掉」
     * 这一小段窗口期足够覆盖一次工具执行。
     */
    private val turnOfThread = ThreadLocal<Long>()

    /** 回合 id → 该回合起过的子进程；按回合登记，停止时只杀自己那批。 */
    private val procsByTurn = java.util.concurrent.ConcurrentHashMap<Long, MutableSet<Process>>()

    fun currentTurnId(): Long = runCatching { turnOfThread.get() }.getOrNull() ?: 0L

    /**
     * 在这段代码里执行的一切工具调用都归属于 turnId 和 sid。
     *
     * sid 决定「执行计划面板显示哪一份」：两个窗口各跑各的，计划不能互相覆盖。
     */
    fun <T> asTurn(turnId: Long, sid: String = "", block: () -> T): T {
        val prevTurn = runCatching { turnOfThread.get() }.getOrNull()
        val prevSid = runCatching { sidOfThread.get() }.getOrNull()
        turnOfThread.set(turnId)
        sidOfThread.set(sid)
        try {
            return block()
        } finally {
            if (prevTurn == null) turnOfThread.remove() else turnOfThread.set(prevTurn)
            if (prevSid == null) sidOfThread.remove() else sidOfThread.set(prevSid)
        }
    }

    private fun registerProc(turnId: Long, p: Process) {
        procsByTurn.computeIfAbsent(turnId) { java.util.concurrent.ConcurrentHashMap.newKeySet() }.add(p)
    }

    private fun unregisterProc(turnId: Long, p: Process) {
        procsByTurn[turnId]?.remove(p)
        if (procsByTurn[turnId]?.isEmpty() == true) procsByTurn.remove(turnId)
    }

    /** 读屏短缓存：模型经常连续调两次，避免每次都 3–4 秒。任何输入操作都会清掉。 */
    @Volatile private var screenAt = 0L
    @Volatile private var screenText = ""

    private fun invalidateScreen() { screenAt = 0L; screenText = "" }

    /**
     * 杀掉正在跑的命令。turnId 为 null 时杀所有回合的（进程退出用）；
     * 指定 turnId 时只杀那一轮的，避免 A 窗口点停止把 B 窗口的命令杀断。
     */
    fun killCurrent(turnId: Long? = null): String {
        val targets: List<Process> = if (turnId == null) {
            procsByTurn.values.flatMap { it.toList() }
        } else {
            procsByTurn[turnId]?.toList().orEmpty()
        }
        if (targets.isEmpty()) return "noop"
        var killed = 0
        targets.forEach { p ->
            runCatching {
                runCatching { p.descendants().forEach { it.destroyForcibly() } }
                p.destroyForcibly()
                killed++
            }
        }
        return "killed $killed"
    }

    private fun addImage(turnId: Long, img: ImageContent) {
        imagesByTurn.computeIfAbsent(turnId) { java.util.Collections.synchronizedList(ArrayList()) }.add(img)
    }

    /** 取走本回合的图片（只取自己的，别的窗口的不动）。 */
    fun takeImages(turnId: Long = 0L): List<ImageContent> {
        val list = imagesByTurn.remove(turnId) ?: return emptyList()
        return synchronized(list) { ArrayList(list) }
    }

    // ---------------------------------------------------------------- shell

    @Tool(
        "执行 shell 命令，返回 exit code + stdout/stderr。输出控制已放宽：默认也会保留较多输出并把完整内容落盘；" +
            "需要整段大输出时按本次调用传 full_output=true 临时允许无限输出（跳过全部行数/字节/字符上限，完整回传）。" +
            "支持 workdir 和 background。必须给 timeout_sec（普通 30–120，编译/下载 300–600），超时会杀掉整棵进程树并返回已产生的输出。"
    )
    fun sh(
        @P(name = "cmd", description = "要执行的命令") cmd: String,
        @P(name = "timeout_sec", description = "超时秒数（1–3600），由你根据任务判断") timeoutSec: Int,
        @P(name = "full_output", description = "true = 本次临时允许无限输出（不受行数/字节/字符限制，完整回传给模型）；默认返回预览 + 完整输出文件", required = false) fullOutput: Boolean = false,
        @P(name = "workdir", description = "工作目录，默认用户主目录", required = false) workdir: String = "",
        @P(name = "background", description = "true = 后台运行，立即返回 pid 和日志路径", required = false) background: Boolean = false,
    ): String = runShell(cmd, timeoutSec, fullOutput, workdir, background)

    /** sh 的实际实现，供 sh / shell / parallelSh 复用。 */
    private fun runShell(
        cmd: String,
        timeoutSec: Int,
        fullOutput: Boolean,
        workdir: String,
        background: Boolean,
    ): String = runCatching {
        val timeout = timeoutSec.coerceIn(1, 3600)
        val wd = File(expand(workdir.ifBlank { System.getProperty("user.home") }))
        if (!wd.isDirectory) return "ERROR: workdir 不存在：${wd.absolutePath}"
        val isWin = platform.name == "windows"
        // 非登录 shell：不读 ~/.bashrc，输出里不会混进用户配置的噪声。
        // Windows 先切 UTF-8 代码页（cmd 自己输出的中文才不会变成 GBK 乱码）。
        // /d 跳过 AutoRun 注册表项（有些机器上 AutoRun 会把代码页改回去）；
        // /s 保证命令里的引号原样传给 cmd，不被提前吞掉。
        val pb = if (isWin) ProcessBuilder("cmd", "/d", "/s", "/c", "chcp 65001>nul & $cmd")
        else ProcessBuilder("bash", "-c", cmd)
        pb.directory(wd)
        if (isWin) {
            // 光切代码页不够：解释器类工具会自己按"系统区域设置"决定输出编码。
            // 把常见的几个都钉成 UTF-8，Python/Node 类命令才不会吐 GBK。
            val env = pb.environment()
            env["PYTHONIOENCODING"] = "utf-8"
            env["PYTHONUTF8"] = "1"
            env["PYTHONLEGACYWINDOWSSTDIO"] = "0"
            env["JAVA_TOOL_OPTIONS"] = ""
        }
        val turnId = currentTurnId()
        if (background) {
            val log = newToolOutput("sh")
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.to(log))
            val p = pb.start()
            registerProc(turnId, p)
            runCatching { p.onExit().thenRun { unregisterProc(turnId, p) } }
            return "started pid=${p.pid()} workdir=${wd.absolutePath}\nlog=${log.absolutePath}"
        }
        val p = pb.redirectErrorStream(true).start()
        registerProc(turnId, p)

        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                // 不直接用 bufferedReader()：默认字符集会随 JVM 变，
                // 中文 Windows 上读 GBK 输出会整段乱码（AI 就读不懂了）。
                readLinesAuto(p.inputStream) { line ->
                    out.append(line).append('\n')
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = p.waitFor(timeout.toLong(), java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            runCatching { p.descendants().forEach { it.destroyForcibly() } }
            p.destroyForcibly()
            unregisterProc(turnId, p)
            reader.join(300)
            val partial = out.toString()
            return "ERROR: 命令超时（${timeout}s），已终止：${cmd.take(120)}\n" +
                if (partial.isBlank()) "" else "--- 已产生的输出 ---\n$partial"
        }
        unregisterProc(turnId, p)
        reader.join(500)
        val text = out.toString()
        val log = newToolOutput("sh")
        runCatching { log.writeText(text) }
        val body = if (fullOutput) text else previewToolOutput(text)
        "exit=${p.exitValue()}\n$body" +
            if (!fullOutput && text.isNotBlank()) "\n\n[完整输出：${log.absolutePath}]" else ""
    }.getOrElse { "ERROR: ${it.message}" }

    /** OpenCode 兼容别名；与 sh 完全相同。 */
    @Tool("执行 shell 命令（OpenCode 兼容别名，等同 sh）。适合一条命令批量读取/测试/构建。")
    fun shell(
        @P(name = "cmd", description = "要执行的命令") cmd: String,
        @P(name = "timeout_sec", description = "超时秒数（1–3600）") timeoutSec: Int,
        @P(name = "full_output", description = "true = 本次临时允许无限输出（完整回传）", required = false) fullOutput: Boolean = false,
        @P(name = "workdir", description = "工作目录", required = false) workdir: String = "",
        @P(name = "background", description = "true = 后台运行", required = false) background: Boolean = false,
    ): String = sh(cmd, timeoutSec, fullOutput, workdir, background)

    /**
     * 并行命令行：一次调用并发跑多条独立命令，把「N 条命令 = N 轮模型请求」压成 1 轮。
     * 长任务里每多一轮就把完整历史重发一次，所以这个工具直接省发送量。
     */
    @Tool(
        "并行执行多条互相独立的 shell 命令：一次调用并发跑完，按输入顺序返回每条的 exit 与输出。" +
            "仅当命令之间没有先后依赖、也不写同一文件时使用；有依赖/需要交互用 sh。" +
            "commands 是 JSON 数组，元素可以是命令字符串，也可以是 {\"cmd\":...,\"workdir\":...,\"timeout_sec\":...} 对象。" +
            "最多 16 条，默认并发 4。需要完整输出时传 full_output=true（或在某条命令对象里设 full_output=true）临时允许无限输出。"
    )
    fun parallelSh(
        @P(name = "commands", description = "JSON 数组，如 [\"cmd1\",\"cmd2\"] 或 [{\"cmd\":\"...\",\"timeout_sec\":60,\"full_output\":true}]") commands: String,
        @P(name = "timeout_sec", description = "每条命令默认超时秒数", required = false) timeoutSec: Int = 60,
        @P(name = "max_parallel", description = "最大并发数 1–8，默认 4", required = false) maxParallel: Int = 4,
        @P(name = "full_output", description = "true = 本次临时允许无限输出（跳过每条/总输出预算，全部结果完整回传）", required = false) fullOutput: Boolean = false,
    ): String {
        val turnId = currentTurnId()
        val sid = currentSid()
        data class CmdItem(val cmd: String, val workdir: String, val timeout: Int, val fullOutput: Boolean)
        val items = runCatching {
            val el = Json.parseToJsonElement(commands)
            if (el !is JsonArray) return "ERROR: commands 必须是 JSON 数组"
            el.map { e ->
                when (e) {
                    is JsonPrimitive -> CmdItem(e.content, "", timeoutSec, fullOutput)
                    is JsonObject -> CmdItem(
                        e["cmd"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        e["workdir"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        e["timeout_sec"]?.jsonPrimitive?.intOrNull ?: timeoutSec,
                        e["full_output"]?.jsonPrimitive?.booleanOrNull == true || fullOutput,
                    )
                    else -> CmdItem("", "", timeoutSec, fullOutput)
                }
            }
        }.getOrElse { return "ERROR: commands 解析失败：${it.message}" }
        if (items.isEmpty() || items.size > 16) return "ERROR: commands 数量必须 1–16"
        if (items.any { it.cmd.isBlank() }) return "ERROR: 每条命令都要有非空 cmd"

        val pool = java.util.concurrent.Executors.newFixedThreadPool(
            minOf(maxParallel.coerceIn(1, 8), items.size)
        )
        return try {
            val futures = items.mapIndexed { idx, item ->
                pool.submit<Pair<Int, String>> {
                    // ThreadLocal 的回合/sid 不会跨线程继承，每条线程都要重新绑定，
                    // 否则停止按钮杀不到这些子进程、截图也会串到别的窗口。
                    val out = asTurn(turnId, sid) {
                        runShell(item.cmd, item.timeout, item.fullOutput, item.workdir, false)
                    }
                    idx to out
                }
            }
            val results = futures.map { it.get() }.sortedBy { it.first }
            val sb = StringBuilder("并行执行 ${items.size} 条命令：\n")
            val unlimited = items.any { it.fullOutput }
            var budget = PARALLEL_TOTAL_CHARS
            results.forEach { (idx, out) ->
                val cmdLine = items[idx].cmd.replace('\n', ' ').take(120)
                if (!unlimited) {
                    if (budget <= 0) return@forEach
                    val room = minOf(budget, PARALLEL_ITEM_CHARS)
                    val shown = if (out.length <= room) out
                    else out.take(room) + "\n…(本条输出已截断，完整路径见上面)"
                    sb.append("\n--- [$idx] ").append(cmdLine).append(" ---\n").append(shown).append('\n')
                    budget -= shown.length
                } else {
                    sb.append("\n--- [$idx] ").append(cmdLine).append(" ---\n").append(out).append('\n')
                }
            }
            if (!unlimited && budget <= 0) sb.append("\n[达到并行输出总预算，剩余结果略；完整输出均在 ~/.aaim/tool-output/]")
            sb.toString()
        } catch (t: Exception) {
            "ERROR: 并行命令执行失败：${t.message}"
        } finally {
            pool.shutdownNow()
        }
    }

    private val PARALLEL_ITEM_CHARS: Int get() = 2_000
    private val PARALLEL_TOTAL_CHARS: Int get() = 12_000

    /** 工具输出统一放 ~/.aaim/tool-output，避免 /tmp 被清理。 */
    private fun newToolOutput(prefix: String): File {
        val dir = File(System.getProperty("user.home"), ".aaim/tool-output").apply { mkdirs() }
        return File(dir, "$prefix-${System.currentTimeMillis()}-${(1000..9999).random()}.log")
    }

    /** 大输出只回预览，完整内容留在文件里。 */
    private fun previewToolOutput(text: String): String {
        val lines = text.split("\n")
        val sb = StringBuilder()
        var bytes = 0
        var shown = 0
        for (line in lines) {
            val piece = line + "\n"
            val add = piece.toByteArray(Charsets.UTF_8).size
            if (shown >= 6000 || bytes + add > 256 * 1024) {
                sb.append("[预览已截断：前 $shown 行 / ${bytes} 字节；完整输出见下方文件]")
                break
            }
            sb.append(piece)
            bytes += add
            shown++
        }
        return sb.toString().trimEnd()
    }

    /**
     * 逐行解码子进程输出：先按 UTF-8 严格解，失败再按 GBK 解。
     * Windows 上即使 chcp 65001，仍有程序（systeminfo、部分国产工具）直接吐 GBK 字节，
     * 只按一种编码解一定有一边是乱码。按 \n 切行不会切断多字节字符。
     */
    private fun readLinesAuto(input: java.io.InputStream, onLine: (String) -> Unit) {
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val n = try { input.read(chunk) } catch (e: Exception) { -1 }
            if (n < 0) break
            var start = 0
            for (i in 0 until n) {
                if (chunk[i] == '\n'.code.toByte()) {
                    buf.write(chunk, start, i - start)
                    onLine(decodeAuto(buf.toByteArray()))
                    buf.reset()
                    start = i + 1
                }
            }
            if (start < n) buf.write(chunk, start, n - start)
        }
        if (buf.size() > 0) onLine(decodeAuto(buf.toByteArray()))
    }

    private fun decodeAuto(raw: ByteArray): String {
        var len = raw.size
        while (len > 0 && (raw[len - 1] == '\r'.code.toByte() || raw[len - 1] == 0.toByte())) len--
        if (len <= 0) return ""
        val bytes = if (len == raw.size) raw else raw.copyOf(len)
        // 按字节游标分段解码（MixedDecode）：能解成合法 UTF-8 的连续字节走 UTF-8，
        // 解不动的连续字节走 GB18030，最后 ISO-8859-1 兜底。
        // 整行「先试 UTF-8、失败就整行按 GBK 解」会把混排行里的 UTF-8 中文也解坏
        // （curl / python 写 UTF-8，cmd 内建命令 dir / type / findstr 写 GBK，同一条命令里就会混）。
        return MixedDecode.decode(bytes)
    }

    // ------------------------------------------------------------------- fs

    /** 图片扩展名 -> MIME；read 和 readFile 共用，避免两种读法支持的格式不一致。 */
    private fun imageMime(ext: String): String? = when (ext.lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        else -> null
    }

    @Tool("读文件（不限制行数；建议按需传 offset/limit 分段读取，例如 offset=1 limit=60，避免一次把大文件全塞进上下文）。文本按行号返回：offset 起始行（1-based，默认 1），limit 可选行数（不传或 <=0 则读至文件末尾，无硬性行数/token/字节/行长上限）。图片（png/jpg/webp/gif/bmp）作为图像发送，PDF 先抽取文本。")
    fun readFile(
        @P(name = "path") path: String,
        @P(name = "offset", description = "起始行，1-based，默认 1", required = false) offset: Int = 1,
        @P(name = "limit", description = "按需读取行数（可选；不传或 <=0 读到末尾，无上限）", required = false) limit: Int = 0,
    ): String = readSlice(path, offset, limit)

    @Tool("读文件（不限制行数；建议按需传 offset/limit 分段读取，例如 offset=1 limit=60，避免一次把大文件全塞进上下文）。文本按行号返回：offset 起始行（1-based，默认 1），limit 可选行数（不传或 <=0 则读至文件末尾，无硬性行数/token/字节/行长上限）。图片（png/jpg/webp/gif/bmp）作为图像发送，PDF 先抽取文本。")
    fun read(
        @P(name = "path") path: String,
        @P(name = "offset", description = "起始行，1-based，默认 1", required = false) offset: Int = 1,
        @P(name = "limit", description = "按需读取行数（可选；不传或 <=0 读到末尾，无上限）", required = false) limit: Int = 0,
    ): String = readSlice(path, offset, limit)

    /** read / readFile 共用：行数完全按 AI 需要，不设硬上限/token/字节/行长截断。 */
    private fun readSlice(path: String, offset: Int, limit: Int): String = runCatching {
        val f = File(expand(path))
        if (!f.isFile) return "ERROR: 文件不存在：$path"
        val ext = f.extension.lowercase()
        val mime = imageMime(ext)
        if (mime != null) {
            if (f.length() > 20_000_000) return "ERROR: 图片超过 20MB"
            addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(f.readBytes()), mime))
            return "已读取图片 ${f.name}（${f.length() / 1024} KB），图像随下一轮发给你。"
        }
        val text = when {
            ext == "pdf" -> pdfText(f).orEmpty()
            looksLikeText(f) -> f.readText()
            else -> return "ERROR: 不是可读文本：${f.absolutePath}（二进制文件请用对应工具/命令读取）"
        }
        if (text.isEmpty()) return "（空文件）${f.absolutePath}"
        val lines = text.split("\n")
        val start = (offset.coerceAtLeast(1) - 1).coerceAtMost(lines.size)
        val end = if (limit > 0) (start + limit).coerceAtMost(lines.size) else lines.size
        if (start >= lines.size) return "（offset=$offset 超出文件末尾，共 ${lines.size} 行）${f.absolutePath}"
        val sb = StringBuilder()
        for (i in start until end) {
            sb.append("%6d\t%s".format(i + 1, lines[i])).append('\n')
        }
        if (end < lines.size) {
            sb.append("\n[已显示第 ${start + 1}-${end} 行，共 ${lines.size} 行；下一页 offset=${end + 1}（按需用 limit 控制行数）]")
        }
        sb.toString()
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("按 glob 模式查找文件。默认最多 100 个、30 秒超时；返回绝对路径。")
    fun glob(
        @P(name = "pattern", description = "glob 模式，例如 **/*.kt") pattern: String,
        @P(name = "path", description = "搜索目录，默认当前目录", required = false) path: String = "",
        @P(name = "hidden", description = "包含隐藏文件/目录", required = false) hidden: Boolean = false,
        @P(name = "limit", description = "最多返回数量，默认 100", required = false) limit: Int = 100,
    ): String = runCatching {
        val root = File(expand(path.ifBlank { "." }))
        if (!root.isDirectory) return "ERROR: 不是目录：${root.absolutePath}"
        val matcher = java.nio.file.FileSystems.getDefault().getPathMatcher("glob:$pattern")
        val skip = setOf(".git", "node_modules", "build", "dist", "target", ".gradle", "__pycache__", ".idea")
        val started = System.currentTimeMillis()
        val out = ArrayList<String>()
        for (f in root.walkTopDown().onEnter { d ->
            d == root || ((hidden || !d.name.startsWith(".")) && d.name !in skip)
        }) {
            if (out.size >= limit.coerceIn(1, 500) || System.currentTimeMillis() - started > 30_000) break
            if (!f.isFile) continue
            val rel = root.toPath().relativize(f.toPath())
            if (matcher.matches(rel) || matcher.matches(f.toPath().fileName)) out.add(f.absolutePath)
        }
        if (out.isEmpty()) "（没有匹配：$pattern）" else out.joinToString("\n")
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("按正则或字面量搜索文件内容。返回 路径:行号: 预览；默认最多 100 行、30 秒超时。")
    fun grep(
        @P(name = "pattern", description = "搜索文本；literal=true 时按字面量") pattern: String,
        @P(name = "path", description = "文件或目录，默认当前目录", required = false) path: String = "",
        @P(name = "include", description = "只搜索匹配的文件 glob，例如 **/*.kt", required = false) include: String = "",
        @P(name = "literal", description = "按字面量而不是正则", required = false) literal: Boolean = false,
        @P(name = "case_sensitive", description = "区分大小写，默认 true", required = false) caseSensitive: Boolean = true,
        @P(name = "limit", description = "最多返回行数，默认 100", required = false) limit: Int = 100,
    ): String = runCatching {
        val root = File(expand(path.ifBlank { "." }))
        if (!root.exists()) return "ERROR: 路径不存在：${root.absolutePath}"
        val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
        val rx = try {
            Regex(if (literal) Regex.escape(pattern) else pattern, opts)
        } catch (e: Exception) {
            return "ERROR: 正则不合法：${e.message}"
        }
        val inc = if (include.isBlank()) null
        else java.nio.file.FileSystems.getDefault().getPathMatcher("glob:$include")
        val skip = setOf(".git", "node_modules", "build", "dist", "target", ".gradle", "__pycache__", ".idea")
        val files = if (root.isFile) sequenceOf(root)
        else root.walkTopDown().onEnter { d -> d == root || (!d.name.startsWith(".") && d.name !in skip) }.filter { it.isFile }
        val started = System.currentTimeMillis()
        val out = ArrayList<String>()
        for (f in files) {
            if (out.size >= limit.coerceIn(1, 500) || System.currentTimeMillis() - started > 30_000) break
            if (f.length() > 20_000_000 || !looksLikeText(f)) continue
            val rel = root.toPath().relativize(f.toPath())
            if (inc != null && !inc.matches(rel) && !inc.matches(f.toPath().fileName)) continue
            val text = runCatching { f.readText() }.getOrNull() ?: continue
            text.lineSequence().forEachIndexed { idx, line ->
                if (out.size < limit.coerceIn(1, 500) && rx.containsMatchIn(line)) {
                    out.add("${f.absolutePath}:${idx + 1}: ${line.trim().take(240)}")
                }
            }
        }
        if (out.isEmpty()) "（没有匹配：$pattern）" else out.joinToString("\n")
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("应用多文件补丁。支持 *** Add File / *** Update File / *** Delete File / *** Move File + *** To。Update 用 @@ 分隔 hunk，行前缀 + / - / 空格。")
    fun patch(
        @P(name = "patch_text", description = "*** Begin Patch ... *** End Patch 格式的补丁") patchText: String,
    ): String = runCatching {
        val raw = patchText.lines()
        if (!raw.any { it.trim() == "*** Begin Patch" }) return "ERROR: 缺少 *** Begin Patch"
        var i = 0
        val done = ArrayList<String>()
        fun pathOf(line: String, prefix: String): String =
            expand(line.removePrefix(prefix).trim())
        while (i < raw.size) {
            val line = raw[i].trim()
            when {
                line == "*** Begin Patch" || line == "*** End Patch" || line.isBlank() -> i++
                line.startsWith("*** Add File:") -> {
                    val f = File(pathOf(line, "*** Add File:"))
                    if (f.exists()) return "ERROR: Add File 目标已存在：${f.absolutePath}"
                    i++
                    val content = ArrayList<String>()
                    while (i < raw.size && !raw[i].trim().startsWith("***")) {
                        val l = raw[i]
                        content.add(if (l.startsWith("+")) l.drop(1) else l)
                        i++
                    }
                    f.parentFile?.mkdirs()
                    f.writeText(content.joinToString("\n"))
                    done.add("add ${f.absolutePath}")
                }
                line.startsWith("*** Delete File:") -> {
                    val f = File(pathOf(line, "*** Delete File:"))
                    if (!f.isFile) return "ERROR: Delete File 不存在：${f.absolutePath}"
                    if (!f.delete()) return "ERROR: 删除失败：${f.absolutePath}"
                    done.add("delete ${f.absolutePath}")
                    i++
                }
                line.startsWith("*** Move File:") -> {
                    val from = File(pathOf(line, "*** Move File:"))
                    i++
                    if (i >= raw.size || !raw[i].trim().startsWith("*** To:")) return "ERROR: Move File 缺少 *** To"
                    val to = File(pathOf(raw[i], "*** To:"))
                    if (!from.exists()) return "ERROR: Move File 不存在：${from.absolutePath}"
                    to.parentFile?.mkdirs()
                    if (!from.renameTo(to)) return "ERROR: 移动失败：${from.absolutePath} -> ${to.absolutePath}"
                    done.add("move ${from.absolutePath} -> ${to.absolutePath}")
                    i++
                }
                line.startsWith("*** Update File:") -> {
                    val f = File(pathOf(line, "*** Update File:"))
                    if (!f.isFile) return "ERROR: Update File 不存在：${f.absolutePath}"
                    val original = f.readText()
                    val trailing = original.endsWith("\n")
                    val lines = original.removeSuffix("\n").split("\n").toMutableList()
                    i++
                    var moveTo: File? = null
                    val hunks = ArrayList<Pair<List<String>, List<String>>>()
                    var old = ArrayList<String>(); var neo = ArrayList<String>(); var any = false
                    fun flush() {
                        if (any) hunks.add(old to neo)
                        old = ArrayList(); neo = ArrayList(); any = false
                    }
                    while (i < raw.size && (!raw[i].trim().startsWith("***") || raw[i].trim().startsWith("*** Move to:"))) {
                        val l = raw[i]
                        if (l.startsWith("*** Move to:")) { moveTo = File(pathOf(l, "*** Move to:")); i++; continue }
                        if (l.startsWith("@@")) { flush(); any = true; i++; continue }
                        when {
                            l.startsWith("+") -> { neo.add(l.drop(1)); any = true }
                            l.startsWith("-") -> { old.add(l.drop(1)); any = true }
                            l.startsWith(" ") -> { old.add(l.drop(1)); neo.add(l.drop(1)); any = true }
                            l.startsWith("\\") -> { }
                            l.isBlank() -> { old.add(""); neo.add(""); any = true }
                            else -> { old.add(l); neo.add(l); any = true }
                        }
                        i++
                    }
                    flush()
                    if (hunks.isEmpty()) return "ERROR: Update File 没有 hunk：${f.absolutePath}"
                    var cursor = 0
                    for ((o, n) in hunks) {
                        if (o.isEmpty()) { lines.addAll(n); continue }
                        var at = -1
                        for (k in cursor..lines.size - o.size) {
                            if (lines.subList(k, k + o.size) == o) { at = k; break }
                        }
                        if (at < 0) return "ERROR: hunk 没有匹配：${f.absolutePath}\n期望：${o.take(3).joinToString("\\n")}"
                        lines.subList(at, at + o.size).clear()
                        lines.addAll(at, n)
                        cursor = at + n.size
                    }
                    f.writeText(lines.joinToString("\n") + if (trailing) "\n" else "")
                    done.add("update ${f.absolutePath}")
                    if (moveTo != null) {
                        moveTo!!.parentFile?.mkdirs()
                        if (!f.renameTo(moveTo!!)) return "ERROR: Update 后移动失败：${f.absolutePath} -> ${moveTo!!.absolutePath}"
                        done.add("move ${f.absolutePath} -> ${moveTo!!.absolutePath}")
                    }
                }
                else -> i++
            }
        }
        if (done.isEmpty()) "ERROR: 补丁没有产生任何改动" else "已应用：\n" + done.joinToString("\n")
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("写文本文件（覆盖）。父目录不存在会自动创建。工具本身不限制内容长度。")
    fun writeFile(
        @P(name = "path") path: String,
        @P(name = "content", description = "完整文件内容，不限长度") content: String,
    ): String = runCatching {
        val f = File(expand(path))
        f.parentFile?.mkdirs()
        f.writeText(content)
        "wrote ${f.length()} bytes -> ${f.absolutePath}"
    }.getOrElse { "ERROR: ${it.message}" }

    /** OpenCode 兼容别名；与 writeFile 完全相同。 */
    @Tool("写入/覆盖完整文件（OpenCode 兼容别名，等同 writeFile）。")
    fun write(
        @P(name = "path") path: String,
        @P(name = "content", description = "完整文件内容") content: String,
    ): String = writeFile(path, content)

    @Tool(
        "精确替换文件内容。old_string 必须与原文逐字一致（含缩进换行）；找不到会报错并列出相近行。多处替换置 replace_all=true。"
    )
    fun editFile(
        @P(name = "path") path: String,
        @P(name = "old_string", description = "要被替换的原文本，必须与文件内容逐字一致（含缩进、换行）") oldString: String,
        @P(name = "new_string", description = "替换成的文本；留空 = 删掉这段") newString: String,
        @P(name = "replace_all", description = "true = 替换所有出现", required = false) replaceAll: Boolean = false,
    ): String = runCatching {
        val f = File(expand(path))
        if (!f.isFile) return "ERROR: 文件不存在：$path"
        if (oldString.isEmpty()) return "ERROR: old_string 不能为空（整篇覆盖请用 writeFile）"
        val text = f.readText()
        var count = 0
        var at = text.indexOf(oldString)
        while (at >= 0) { count++; at = text.indexOf(oldString, at + oldString.length) }
        if (count == 0) return "ERROR: 没找到 old_string（缩进/换行可能不一致）。文件 ${text.length} 字符、" +
            "${text.count { it == '\n' } + 1} 行。\n" + closestLines(text, oldString)
        if (count > 1 && !replaceAll) {
            return "ERROR: old_string 在文件里出现 $count 次，不唯一。给更长的上下文，或置 replace_all=true。\n" +
                closestLines(text, oldString)
        }
        val out = if (replaceAll) text.replace(oldString, newString) else text.replaceFirst(oldString, newString)
        f.writeText(out)
        if (out == text) return "NOTE: 文本没有变化（new_string 与原文相同）：${f.absolutePath}"
        "edited ${f.absolutePath}：替换 $count 处，${text.length} -> ${out.length} 字符"
    }.getOrElse { "ERROR: ${it.message}" }

    /** OpenCode 兼容别名；与 editFile 完全相同，要求 oldString 唯一匹配。 */
    @Tool("精确替换文件内容（OpenCode 兼容别名，等同 editFile）。old_string 必须唯一匹配；单点修改优先用它，不要用 patch。")
    fun edit(
        @P(name = "path") path: String,
        @P(name = "old_string", description = "要被替换的原文本，必须与文件内容逐字一致") oldString: String,
        @P(name = "new_string", description = "替换成的文本；留空 = 删除") newString: String,
        @P(name = "replace_all", description = "true = 替换所有出现", required = false) replaceAll: Boolean = false,
    ): String = editFile(path, oldString, newString, replaceAll)

    /** old_string 没命中时，给几行“长得像”的内容，省得模型反复猜缩进。 */
    private fun closestLines(text: String, needle: String): String {
        val key = needle.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        if (key.isBlank()) return ""
        val probe = key.take(24)
        val hits = text.lineSequence().withIndex()
            .filter { it.value.contains(probe) }
            .take(3)
            .map { "  第 ${it.index + 1} 行：${it.value.trim().take(120)}" }
            .toList()
        return if (hits.isEmpty()) "（也没有相近的行）" else "相近的行：\n" + hits.joinToString("\n")
    }

    @Tool("删除文件或目录（文件编码/普通任务）。recursive=true 删除非空目录。不需要二次确认，直接执行并返回结果。")
    fun deleteFile(
        @P(name = "path") path: String,
        @P(name = "recursive", description = "true = 递归删除目录") recursive: Boolean = false,
    ): String = runCatching {
        val f = File(expand(path))
        if (!f.exists()) return "ERROR: 不存在：${f.absolutePath}"
        if (f.isDirectory) {
            if (!recursive) return "ERROR: 是目录，删除请传 recursive=true：${f.absolutePath}"
            if (!f.deleteRecursively()) return "ERROR: 删除目录失败：${f.absolutePath}"
        } else if (!f.delete()) return "ERROR: 删除文件失败：${f.absolutePath}"
        "deleted ${f.absolutePath}"
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("在文本文件末尾追加内容（文件不存在则新建）。内容不限长度；只用于纯文本，docx/xlsx/pptx 不要用 appendFile。")
    fun appendFile(@P(name = "path") path: String, @P(name = "content") content: String): String = runCatching {
        val f = File(expand(path))
        f.parentFile?.mkdirs()
        f.appendText(content)
        "appended -> ${f.absolutePath}（${f.length()} 字节）"
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("重命名或移动文件/目录（目标已存在会覆盖；跨分区自动复制后删除）。")
    fun renameFile(
        @P(name = "from") from: String,
        @P(name = "to") to: String,
    ): String = runCatching {
        val src = File(expand(from))
        val dst = File(expand(to))
        if (!src.exists()) return "ERROR: 不存在：$from"
        dst.parentFile?.mkdirs()
        if (src.renameTo(dst)) "moved ${src.absolutePath} -> ${dst.absolutePath}"
        else {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
            "moved (copy+delete) ${src.absolutePath} -> ${dst.absolutePath}"
        }
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("复制文件或目录（overwrite=false 时目标已存在会报错，避免误覆盖）。")
    fun copyFile(
        @P(name = "from") from: String,
        @P(name = "to") to: String,
        @P(name = "overwrite", description = "true = 覆盖已存在的目标") overwrite: Boolean = false,
    ): String = runCatching {
        val src = File(expand(from))
        val dst = File(expand(to))
        if (!src.exists()) return "ERROR: 不存在：$from"
        if (dst.exists() && !overwrite) return "ERROR: 目标已存在：$to（覆盖请传 overwrite=true）"
        dst.parentFile?.mkdirs()
        if (src.isDirectory) src.copyRecursively(dst, overwrite = overwrite)
        else src.copyTo(dst, overwrite = overwrite)
        "copied -> ${dst.absolutePath}"
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("列目录。path 为空 = 用户主目录。")
    fun listDir(@P(name = "path") path: String = ""): String = runCatching {
        val d = File(expand(path.ifBlank { "~" }))
        if (!d.isDirectory) return "ERROR: 不是目录：$path"
        d.listFiles()?.sortedBy { it.name.lowercase() }?.take(300)?.joinToString("\n") { f ->
            (if (f.isDirectory) "[d] " else "[f] ") + f.name + if (f.isFile) "  (${f.length()} B)" else ""
        } ?: "（空）"
    }.getOrElse { "ERROR: ${it.message}" }

    // ------------------------------------------------------------------ web

    @Tool("抓取网页正文（会去掉脚本/标签，返回纯文本）。编码时读技术文档/API、已知具体 URL、临时性查证可以直接用。同一 URL 已有正文后不要重复抓取。")
    fun fetchUrl(
        @P(name = "url") url: String,
        @P(name = "timeout_sec", description = "超时秒数，默认 30") timeoutSec: Int = 30,
    ): String = runCatching {
        val timeout = timeoutSec.coerceIn(1, 300) * 1000
        val p = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)
        if (cfg.webMode != "device" && Providers.isDeepSeek(p, cfg.baseUrl)) {
            fetchViaApi(url, timeoutSec)?.let { return it }
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = minOf(timeout, 15000)
            readTimeout = timeout
            setRequestProperty("User-Agent", "Mozilla/5.0 Aaim")
            setRequestProperty("Accept-Encoding", "gzip")
        }
        if (conn.responseCode !in 200..299) return "ERROR: HTTP ${conn.responseCode}"
        val stream = conn.inputStream.let {
            if (conn.contentEncoding?.contains("gzip", true) == true) GZIPInputStream(it) else it
        }
        val html = stream.use { it.readBytes().toString(Charsets.UTF_8) }
        val text = html
            .replace(Regex("(?is)<script.*?</script>"), " ")
            .replace(Regex("(?is)<style.*?</style>"), " ")
            .replace(Regex("(?s)<[^>]+>"), " ")
            .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace(Regex("\\s+"), " ").trim()
        if (text.length > 20_000) text.take(20_000) + "\n…(截断)" else text
    }.getOrElse { "ERROR: ${it.message}" }

    private fun providerKey(): String = cfg.webApiKey.ifBlank { cfg.apiKey }

    private fun providerUrl(path: String): String {
        val b = cfg.webApiBase.ifBlank { cfg.baseUrl }.trim().trimEnd('/')
        val root = if (b.endsWith("/v1")) b else "$b/v1"
        return root + path
    }

    private fun httpPostJson(url: String, body: String, timeoutMs: Int): String? = runCatching {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = minOf(timeoutMs, 15_000)
            readTimeout = timeoutMs
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${providerKey()}")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        if (code !in 200..299) null else text
    }.getOrNull()

    /** 服务商搜索（DeepSeek /v1/tools/search），结果比 Bing RSS 干净、相关。 */
    private fun searchViaApi(query: String, limit: Int, timeoutSec: Int): String? {
        if ((cfg.webApiBase.ifBlank { cfg.baseUrl }).isBlank() || providerKey().isBlank()) return null
        val body = buildJsonObject {
            put("type", "text")
            put("query", query)
            put("count", limit.coerceIn(1, 50))
            put("need_content", true)
        }.toString()
        val raw = httpPostJson(providerUrl("/tools/search"), body, timeoutSec.coerceIn(5, 120) * 1000)
            ?: return null
        val root = runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return null
        val arr = root["results"] as? JsonArray ?: return null
        val sb = StringBuilder()
        var n = 0
        for (el in arr) {
            if (n >= limit) break
            val o = el as? JsonObject ?: continue
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val link = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val desc = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            val content = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (title.isBlank() && link.isBlank()) continue
            n++
            sb.append(n).append(". ").append(title).append('\n')
            if (link.isNotBlank()) sb.append("   ").append(link).append('\n')
            if (desc.isNotBlank()) {
                sb.append("   ").append(unescapeMd(desc.replace(Regex("\\s+"), " ")).take(300)).append('\n')
            }
            if (content.isNotBlank() && n <= 2) {
                sb.append("   正文：").append(unescapeMd(content.replace(Regex("\\s+"), " ")).take(800)).append('\n')
            }
            sb.append('\n')
        }
        if (n > 0) CostLab.recordSearch(currentSid(), 1)
        return if (n == 0) null else sb.toString().trim()
    }

    /** DeepSeek Search API 图片搜索：text_to_image（以文搜图）/ image_to_image（以图搜图，可附带文字与区域）。 */
    private fun imageSearchViaApi(
        mode: String,
        query: String,
        imagePath: String,
        imageUrl: String,
        regionJson: String,
        count: Int,
        timeoutSec: Int,
    ): String {
        val p = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)
        if (cfg.webMode == "device" || !Providers.isDeepSeek(p, cfg.baseUrl)) {
            return "ERROR: 图片搜索需要 DeepSeek Search API（把接口地址设为 api.deepseek.com，且联网方式=api）"
        }
        if (providerKey().isBlank()) return "ERROR: 缺少 DeepSeek API Key"
        if (mode != "text_to_image" && mode != "image_to_image") return "ERROR: mode 只能是 text_to_image 或 image_to_image"
        val body = buildJsonObject {
            put("type", mode)
            if (query.isNotBlank()) put("query", query.take(10_000))
            put("count", count.coerceIn(1, 50))
            put("need_content", false)
            if (mode == "text_to_image") {
                if (query.isBlank()) return "ERROR: 以文搜图必须提供 query"
            } else {
                val hasPath = imagePath.isNotBlank()
                val hasUrl = imageUrl.isNotBlank()
                if (hasPath == hasUrl) return "ERROR: 以图搜图必须且只能传 image_path 或 image_url 之一"
                val img = buildJsonObject {
                    if (hasUrl) {
                        if (!imageUrl.startsWith("http://", true) && !imageUrl.startsWith("https://", true))
                            return "ERROR: image_url 必须是 HTTP/HTTPS 地址"
                        put("url", imageUrl.take(8192))
                    } else {
                        val f = File(expand(imagePath))
                        if (!f.isFile) return "ERROR: 图片不存在：$imagePath"
                        if (f.length() > 32L * 1024 * 1024) return "ERROR: 查询图片不能超过 32 MiB"
                        if (f.extension.lowercase() !in setOf("jpg", "jpeg", "png", "gif", "webp"))
                            return "ERROR: 查询图片仅支持 JPEG / PNG / GIF / WebP"
                        put("base64", java.util.Base64.getEncoder().encodeToString(f.readBytes()))
                    }
                    if (regionJson.isNotBlank()) {
                        val r = runCatching { Json.parseToJsonElement(regionJson) as? JsonObject }.getOrNull()
                            ?: return "ERROR: region 必须是 JSON 对象（x_min / y_min / x_max / y_max）"
                        val x0 = r["x_min"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val y0 = r["y_min"]?.jsonPrimitive?.doubleOrNull ?: 0.0
                        val x1 = r["x_max"]?.jsonPrimitive?.doubleOrNull ?: 1.0
                        val y1 = r["y_max"]?.jsonPrimitive?.doubleOrNull ?: 1.0
                        if (listOf(x0, y0, x1, y1).any { it < 0.0 || it > 1.0 })
                            return "ERROR: region 坐标必须在 0–1 之间"
                        if (x1 <= x0 || y1 <= y0)
                            return "ERROR: region 要求 x_max>x_min 且 y_max>y_min"
                        put("region", buildJsonObject {
                            put("x_min", x0); put("y_min", y0); put("x_max", x1); put("y_max", y1)
                        })
                    }
                }
                put("image", img)
            }
        }.toString()
        val raw = httpPostJson(providerUrl("/tools/search"), body, timeoutSec.coerceIn(5, 120) * 1000)
            ?: return "ERROR: DeepSeek Search API 请求失败（检查网络/余额/429）"
        val root = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            ?: return "ERROR: 搜索响应不是合法 JSON"
        val arr = root["results"] as? JsonArray ?: return "（无匹配图片）"
        val sb = StringBuilder("图片搜索（${if (mode == "text_to_image") "以文搜图" else "以图搜图"}，${arr.size} 条；临时图片链接 7 天有效）：\n")
        var n = 0
        for (el in arr) {
            if (n >= count.coerceIn(1, 50)) break
            val o = el as? JsonObject ?: continue
            val img = o["image"] as? JsonObject
            fun imgField(k: String): String = img?.get(k)?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val link = o["url"]?.jsonPrimitive?.contentOrNull.orEmpty().trim()
            val desc = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            val pic = imgField("url").ifBlank { imgField("originurl") }
            val alt = imgField("image_alt")
            if (pic.isBlank() && title.isBlank() && link.isBlank()) continue
            n++
            sb.append(n).append(". ").append(title.ifBlank { alt }).append('\n')
            if (pic.isNotBlank()) sb.append("   图片：").append(pic).append('\n')
            if (alt.isNotBlank() && title.isNotBlank()) sb.append("   替代文字：").append(alt).append('\n')
            if (link.isNotBlank()) sb.append("   来源：").append(link).append('\n')
            if (desc.isNotBlank()) sb.append("   摘要：").append(unescapeMd(desc.replace(Regex("\\s+"), " ")).take(300)).append('\n')
            sb.append('\n')
        }
        if (n == 0) return "（无匹配图片）"
        CostLab.recordSearch(currentSid(), 1)
        return sb.toString().trim() + "\n\n[Search API 文本/图片搜索同价：¥5 / 1000 次成功请求；仅 HTTP 200 且结果非空计费]"
    }

    /** 服务商抓取（DeepSeek /v1/tools/fetch），返回 Markdown/正文。 */
    private fun fetchViaApi(url: String, timeoutSec: Int): String? {
        if ((cfg.webApiBase.ifBlank { cfg.baseUrl }).isBlank() || providerKey().isBlank()) return null
        val body = buildJsonObject { put("url", url) }.toString()
        val raw = httpPostJson(providerUrl("/tools/fetch"), body, timeoutSec.coerceIn(5, 120) * 1000)
            ?: return null
        val o = runCatching { Json.parseToJsonElement(raw) as JsonObject }.getOrNull() ?: return null
        val text = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (text.isBlank()) return null
        return (if (title.isBlank()) "" else "$title\n") + unescapeMd(text).take(20_000)
    }

    /** 服务商 fetch 返回的 Markdown 里每个标点都被反斜杠转义，读起来很脏。 */
    private fun unescapeMd(s: String): String =
        s.replace(Regex("""\\([^\w\s])"""), "$1")

    private fun cleanText(s: String): String = s
        .replace(Regex("(?is)<script.*?</script>"), " ")
        .replace(Regex("(?is)<style.*?</style>"), " ")
        .replace(Regex("(?s)<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'")
        .replace(Regex("\\s+"), " ").trim()

    @Tool(
        "DeepSeek 图片搜索（Search API，支持以文搜图与以图搜图，计费与文本搜索一致）。" +
            "mode=text_to_image 时只需 query；mode=image_to_image 时传本地 image_path 或网络 image_url（二选一），" +
            "可附 query 辅助描述，也可用 region={\"x_min\":0.1,\"y_min\":0.1,\"x_max\":0.9,\"y_max\":0.9} 只搜图片指定区域。" +
            "返回图片临时链接（7 天有效）、来源页与文字摘要。本地图片 ≤32MiB，支持 JPEG/PNG/GIF/WebP。"
    )
    fun imageSearch(
        @P(name = "mode", description = "text_to_image（以文搜图）或 image_to_image（以图搜图）", required = false) mode: String = "text_to_image",
        @P(name = "query", description = "搜索词；以文搜图必填，以图搜图可选（辅助描述）", required = false) query: String = "",
        @P(name = "image_path", description = "以图搜图的本地图片路径（与 image_url 二选一）", required = false) imagePath: String = "",
        @P(name = "image_url", description = "以图搜图的图片 HTTP/HTTPS 地址（与 image_path 二选一）", required = false) imageUrl: String = "",
        @P(name = "region", description = "可选区域相对坐标 JSON，如 {\"x_min\":0.1,\"y_min\":0.1,\"x_max\":0.9,\"y_max\":0.9}", required = false) region: String = "",
        @P(name = "count", description = "返回条数 1–50，默认 10", required = false) count: Int = 10,
        @P(name = "timeout_sec", description = "超时秒数，默认 30", required = false) timeoutSec: Int = 30,
    ): String = runCatching {
        imageSearchViaApi(mode.trim().lowercase(), query.trim(), imagePath.trim(), imageUrl.trim(), region.trim(), count, timeoutSec)
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("搜索网页，返回标题/网址/摘要。编码时查技术文档/API、临时性快速查证可以直接用。同一查询已有结果后不要重复搜。")
    fun webSearch(
        @P(name = "query") query: String,
        @P(name = "limit", required = false) limit: Int = 8,
        @P(name = "timeout_sec", description = "超时秒数，默认 25") timeoutSec: Int = 25,
    ): String = runCatching {
        val timeout = timeoutSec.coerceIn(1, 120) * 1000
        val p = Providers.resolve(cfg.baseUrl, cfg.model, cfg.provider)
        if (cfg.webMode != "device" && Providers.isDeepSeek(p, cfg.baseUrl)) {
            searchViaApi(query, limit, timeoutSec)?.let { return it }
        }
        val q = java.net.URLEncoder.encode(query, "UTF-8")
        val conn = (URL("https://cn.bing.com/search?q=$q&format=rss&count=${limit * 2}")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = minOf(timeout, 15000)
            readTimeout = timeout
            setRequestProperty("User-Agent", "Mozilla/5.0 Aaim")
        }
        if (conn.responseCode !in 200..299) return "ERROR: HTTP ${conn.responseCode}"
        val xml = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml).take(limit)
            .mapIndexed { i, m ->
                val body = m.groupValues[1]
                fun tag(n: String) = cleanText(
                    Regex("<$n>(.*?)</$n>", RegexOption.DOT_MATCHES_ALL)
                        .find(body)?.groupValues?.get(1)?.trim().orEmpty()
                )
                "${i + 1}. ${tag("title")}\n   ${tag("link")}\n   ${tag("description")}"
            }.joinToString("\n\n")
    }.getOrElse { "ERROR: ${it.message}" }

    // --------------------------------------------------------------- screen

    @Tool("（GUI 模式）列出当前打开的窗口标题；默认不要用。")
    fun listWindows(): String = platform.windows().ifBlank { "（没有可见窗口）" }

    @Tool("（GUI 模式）当前活动窗口标题。")
    fun activeWindow(): String = platform.activeWindow().ifBlank { "（未知）" }

    @Tool(
        "（GUI 模式）读取当前活动窗口（Linux 有 tine 时走 tine tree/OCR，否则 AT-SPI；Windows 走 UIAutomation；" +
            "都读不到才退回截图 OCR）。编号形如 e12 / ref_12 / ref_t3，点它用 clickElement(\"ref_12\")。"
    )
    fun readScreen(): String {
        guardForeground("readScreen（读用户桌面）")?.let { return it }
        val now = System.currentTimeMillis()
        if (screenText.isNotBlank() && now - screenAt < 1_500) {
            return "[读屏 缓存]" + (if (screenText.contains("[ref_")) " · ref_N 可直接 clickElement" else "") +
                "\n" + screenText
        }
        val t0 = System.currentTimeMillis()
        val text = runCatching { platform.readScreenText() }
            .getOrElse { "ERROR: 读屏失败：${it.message}" }
        val ms = System.currentTimeMillis() - t0
        val body = if (text.length > 8000) {
            text.take(8000) + "\n…(截断：原文 ${text.length} 字符，仅显示前 8000)"
        } else text
        if (!text.startsWith("ERROR")) { screenText = body; screenAt = System.currentTimeMillis() }
        val hint = if (body.contains("[ref_")) " · ref_N 可直接 clickElement" else " · eN 可直接 clickElement"
        return "[读屏 ${ms}ms · ${if (text.startsWith("ERROR")) "失败" else "成功"}$hint]\n" + body
    }

    @Tool(
        "（GUI 模式）整个桌面的控件树，较慢（10–30 秒）。ref_N 可直接 clickElement；传 app 只看一个应用。"
    )
    fun readAllA11y(
        @P(name = "app", description = "可选：只读这个应用（标题/app 名）；留空 = 整个桌面") app: String = "",
        @P(name = "max_chars", description = "最多返回多少字符，默认 20000") maxChars: Int = 20_000,
    ): String {
        val t0 = System.currentTimeMillis()
        val text = runCatching { platform.readAllA11y(app.ifBlank { null }) }
            .getOrElse { "ERROR: 读取失败：${it.message}" }
        val ms = System.currentTimeMillis() - t0
        val limit = maxChars.coerceIn(1000, 60_000)
        val body = if (text.length > limit) {
            text.take(limit) + "\n…(截断：原文 ${text.length} 字符)"
        } else text
        return "[全桌面 AT-SPI ${ms}ms · ${if (text.startsWith("ERROR")) "失败" else "成功"}]\n" + body
    }

    @Tool("（GUI 模式）按编号点击（编号来自最近一次 readScreen()，例如 e12 / ref_12 / ref_t3）。")
    fun clickElement(@P(name = "id") id: String): String {
        guardForeground("clickElement（在前台界面点元素）")?.let { return it }
        invalidateScreen()
        return platform.clickElement(id)
    }

    @Tool("（GUI 模式）截屏后做 OCR，返回屏幕上的文字（带大致位置）。同一画面不要连续重复 OCR。")
    fun screenshotOcr(@P(name = "lang") lang: String = "chi_sim+eng"): String {
        guardForeground("screenshotOcr（OCR 用户桌面）")?.let { return it }
        val t0 = System.currentTimeMillis()
        val text = platform.screenOcr()
        val ms = System.currentTimeMillis() - t0
        val ok = !text.startsWith("ERROR") && !text.contains("没识别到文字")
        return "[OCR ${ms}ms · ${if (ok) "成功" else "失败"}]\n" + text.take(15_000)
    }

    @Tool("给当前会话起一个 2–10 字的标题。只在本会话第一次回答结束时调用一次，不要解释，也不要在正文里重复。")
    fun nameConversation(@P(name = "title") title: String): String {
        val t = title.trim().replace("\n", " ").take(20)
        if (t.isBlank()) return "ERROR: 标题为空"
        pendingTitle = t
        return "已命名：$t"
    }

    @Tool(
        "给未来的自己排一次任务，条件满足时自动跑一轮。用法与 trigger 取值见系统提示「自我唤醒」一节。"
    )
    fun wakeLater(
        @P(name = "title", description = "给这次唤醒起个短名字，便于用户识别") title: String,
        @P(name = "trigger", description = "boot / startup / time / cron / proc / script / interval") trigger: String,
        @P(name = "when", description = "按 trigger 解释的条件，见工具说明") whenValue: String,
        @P(name = "task", description = "唤醒时要做什么；要自包含，不依赖当前上下文") task: String,
    ): String = Scheduler.createWake(title, trigger, whenValue, task)

    // ------------------------------------------------------------ 子 agent

    @Tool(
        "一次同时派出至少 2 个子 agent 并行执行，全部完成后汇总返回。agents 是 JSON 数组字符串，每项 " +
            "{\"name\":\"唯一短名\",\"role\":\"角色与职责边界\",\"task\":\"自包含的具体任务\"}；" +
            "少于 2 个会返回 ERROR（任务不中断），需重新一次派发 2 个以上。"
    )
    fun spawnAgents(
        @P(name = "agents", description = "至少 2 个子 agent 的 JSON 数组字符串，每项含 name/role/task") agents: String,
    ): String = subAgents?.spawnMany(agents) ?: "ERROR: 子 agent 还没就绪"

    @Tool(
        "单发子 agent 已停用：调用只会返回错误提示且任务不中断。必须改用 spawnAgents 一次同时派出至少 2 个。"
    )
    fun spawnAgent(
        @P(name = "name", description = "唯一短名字") name: String,
        @P(name = "role", description = "角色与职责边界") role: String,
        @P(name = "task", description = "要它做的具体事情") task: String,
    ): String = subAgents?.spawn(name, role, task) ?: "ERROR: 子 agent 还没就绪"

    @Tool(
        "给已存在的子 agent 追加任务（保留它之前的上下文），返回回复。name 必须是 listAgents 里有的。"
    )
    fun askAgent(
        @P(name = "name", description = "目标子 agent 的名字") name: String,
        @P(name = "message", description = "要对它说什么 / 让它做什么") message: String,
    ): String = subAgents?.ask(name, message) ?: "ERROR: 子 agent 还没就绪"

    @Tool("列出当前所有子 agent（名字、角色、深度、轮次、是否有未读消息）。")
    fun listAgents(): String = subAgents?.roster() ?: "ERROR: 子 agent 还没就绪"

    @Tool("结束一个子 agent 并释放名额。任务收尾时调用，避免占满上限。")
    fun closeAgent(@P(name = "name") name: String): String =
        subAgents?.close(name) ?: "ERROR: 子 agent 还没就绪"

    private fun guiNames(): Set<String> {
        val fixed = setOf(
            "listWindows", "activeWindow", "readScreen", "readAllA11y", "clickElement",
            "screenshotOcr", "look", "screenshot", "tap", "typeText", "key",
            "activateWindow", "allowUserDesktop",
        )
        return allToolSpecs().map { it.name() }.filter { n ->
            n in fixed || n.contains("screen_") || n.startsWith("hidden") || n.startsWith("store")
        }.toSet()
    }

    private fun enableNames(names: Collection<String>): List<String> {
        val valid = names.distinct().filter { n -> allToolSpecs().any { it.name() == n } }
        val key = planKey(currentSid())
        val on = sessionEnabled.computeIfAbsent(key) { java.util.Collections.synchronizedSet(LinkedHashSet()) }
        val off = sessionDisabled[key]
        valid.forEach { on.add(it); off?.remove(it) }
        policyVersion++
        return valid
    }

    @Tool("需要操作界面时调用，开启 GUI 工具。")
    fun enableGuiTools(): String {
        val names = guiNames()
        if (names.isEmpty()) return "ERROR: 当前平台没有可用的 GUI 工具"
        val opened = enableNames(names)
        return "GUI opened: ${opened.sorted().joinToString(", ")}"
    }

    @Tool("关闭 GUI 工具，回到纯命令行/文件模式。")
    fun disableGuiTools(): String = disableTool(guiNames().sorted().joinToString(","))

    @Tool("保存一条长期记忆。只写一句 ≤80 字的稳定偏好/环境事实/项目状态；不要写临时任务、命令输出或整段回答。")
    fun remember(@P(name = "text") text: String): String = runCatching {
        Memory.remember(text)
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool("查看最近的长期记忆。")
    fun recall(): String = runCatching {
        val t = Memory.recentText(8000)
        if (t.isBlank()) "（还没有记忆）" else t
    }.getOrElse { "ERROR: ${it.message}" }

    @Tool(
        "查看成本控制参数和本会话用量。只在用户问成本、上下文快满、或你怀疑参数不合适时调用；" +
            "普通任务不要反复查。"
    )
    fun costStats(): String {
        val sid = currentSid()
        val s = CostLab.summary(sid.ifBlank { null })
        fun n(k: String) = cfg.root[k]?.jsonPrimitive?.contentOrNull ?: "（未设置）"
        return buildString {
            appendLine("成本控制：${if (cfg.root["costlab_enabled"]?.jsonPrimitive?.booleanOrNull == true) "开" else "关"}")
            val triggerText = cfg.root["costlab_compress_tokens"]?.jsonPrimitive?.intOrNull
                ?.let { if (it < 0) "关闭（无限）" else "$it token" } ?: "（未设置）"
            appendLine("摘要触发：$triggerText；目标：${n("costlab_compress_target_tokens")} token")
            appendLine("账本触发：${n("costlab_reconstruct_tokens")} token（应高于摘要触发）")
            appendLine("会话预算：${n("costlab_budget")}（0=仅统计，不阻断）")
            appendLine("空闲压缩：${n("costlab_idle")} 分钟；子 Agent 预算：${n("costlab_sub_budget")} token")
            appendLine("本会话：调用 ${s["calls"]} 次，输入 ${s["input"]}，输出 ${s["output"]}，缓存前缀 ${s["anchor"]}")
            if (Pricing.isDeepSeek(cfg.model)) {
                appendLine("计费时段：${if (Pricing.isPeakNow()) "高峰" else "空闲"}（北京时间）")
            }
            val cnyVal = s["cost_cny"]?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                ?: s["cost_cny"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val dec = cfg.priceDecimals
            val rate = cfg.usdCnyRate
            val cnyText = "%.${dec}f".format(Locale.US, cnyVal)
            val usdText = "%.${dec}f".format(Locale.US, cnyVal / rate)
            val line = if (cfg.costCurrency == "USD") {
                "本会话费用：约 $$usdText（≈¥$cnyText，汇率 1 USD=$rate CNY）"
            } else {
                "本会话费用：约 ¥$cnyText（≈$$usdText，汇率 1 USD=$rate CNY）"
            }
            appendLine("$line（DeepSeek 按官方峰谷价估算，实际以账单为准）")
            append("估算节省：${s["saved_pct"]}%")
        }
    }

    @Tool(
        "调整成本控制参数。只在确实发现配置不合适时调用（例如上下文总被过早摘要、余额快用完、长任务成本失控）。" +
            "只传要改的字段；不传的保持原值。" +
            "注意：账本触发必须高于摘要触发；会话预算只统计不阻断。"
    )
    fun tuneCostControl(
        @P(name = "enabled", description = "总开关：true 开启新成本优化，false 回到旧策略")
        enabled: Boolean? = null,
        @P(name = "cache", description = "缓存锚定")
        cache: Boolean? = null,
        @P(name = "prune", description = "缓冲修剪（旧工具输出只留头尾）")
        prune: Boolean? = null,
        @P(name = "reconstruct", description = "历史账本重建")
        reconstruct: Boolean? = null,
        @P(name = "compress_tokens", description = "摘要触发 token；-1 = 关闭自动压缩，0 = 按窗口比例")
        compressTokens: Int? = null,
        @P(name = "compress_target_tokens", description = "摘要目标 token；0 = 用窗口比例")
        compressTargetTokens: Int? = null,
        @P(name = "reconstruct_tokens", description = "账本触发 token；必须大于摘要触发，0 = 关闭")
        reconstructTokens: Int? = null,
        @P(name = "budget", description = "会话参考预算 token；0 = 不限，不会阻断发送")
        budget: Int? = null,
        @P(name = "idle_minutes", description = "空闲压缩分钟数；0 = 关")
        idleMinutes: Int? = null,
        @P(name = "sub_budget", description = "子 Agent 上下文预算 token")
        subBudget: Int? = null,
        @P(name = "reason", description = "为什么调整，一句话，便于用户理解")
        reason: String = "",
    ): String {
        val update = LinkedHashMap<String, JsonElement>()
        fun int(key: String, v: Int?, lo: Int, hi: Int): String? {
            if (v == null) return null
            if (v !in lo..hi) return "$key 必须在 $lo..$hi 之间（收到 $v）"
            update[key] = JsonPrimitive(v)
            return null
        }
        val errors = mutableListOf<String>()
        if (enabled != null) update["costlab_enabled"] = JsonPrimitive(enabled)
        if (cache != null) update["costlab_cache"] = JsonPrimitive(cache)
        if (prune != null) update["costlab_prune"] = JsonPrimitive(prune)
        if (reconstruct != null) update["costlab_reconstruct"] = JsonPrimitive(reconstruct)
        int("costlab_compress_tokens", compressTokens, -1, 20_000_000)?.let { errors += it }
        int("costlab_compress_target_tokens", compressTargetTokens, 0, 2_000_000)?.let { errors += it }
        int("costlab_reconstruct_tokens", reconstructTokens, 0, 20_000_000)?.let { errors += it }
        int("costlab_budget", budget, 0, 50_000_000)?.let { errors += it }
        int("costlab_idle", idleMinutes, 0, 1440)?.let { errors += it }
        int("costlab_sub_budget", subBudget, 4_000, 20_000_000)?.let { errors += it }

        val trigger = (update["costlab_compress_tokens"]?.jsonPrimitive?.intOrNull)
            ?: cfg.root["costlab_compress_tokens"]?.jsonPrimitive?.intOrNull ?: 4_500_000
        val ledger = (update["costlab_reconstruct_tokens"]?.jsonPrimitive?.intOrNull)
            ?: cfg.root["costlab_reconstruct_tokens"]?.jsonPrimitive?.intOrNull ?: 6_000_000
        if (trigger > 0 && ledger > 0 && ledger <= trigger) {
            errors += "账本触发（$ledger）必须高于摘要触发（$trigger）"
        }
        val target = (update["costlab_compress_target_tokens"]?.jsonPrimitive?.intOrNull)
            ?: cfg.root["costlab_compress_target_tokens"]?.jsonPrimitive?.intOrNull ?: 28_000
        if (trigger > 0 && target > 0 && target >= trigger) {
            errors += "摘要目标（$target）必须低于摘要触发（$trigger）"
        }
        if (errors.isNotEmpty()) return "ERROR: " + errors.joinToString("；") + "。未写入任何修改。"
        if (update.isEmpty()) return costStats()
        cfg.save(update)
        AimLog.info("costlab.ai.tune", "reason" to reason.take(120), "keys" to update.keys.joinToString(","))
        return "已调整成本控制。\n" + costStats()
    }

    @Tool(
        "查询当前 API Key 的余额 / 额度。只在用户明确问余额、额度，或连续请求失败疑似额度不足时调用。" +
            "有的厂商不提供余额接口，会返回明确提示。"
    )
    fun apiQuota(): String {
        val r = Quota.fetch(cfg)
        if (!r.ok) return "查询失败：${r.message}"
        val lines = r.items.joinToString("\n") { "- ${it.label}：${it.value}" }
        return "厂商：${r.provider.ifBlank { "自定义" }}\n$lines"
    }

    @Tool(
        "（GUI 模式）看一眼当前屏幕：截图 + OCR，并把识别到的目标画上 [eN] 编号，图像随下一轮发给你。" +
            "图标/布局/颜色判断用它；看到编号后直接 clickElement(\"e12\")，不用自己算坐标。"
    )
    fun look(): String {
        guardForeground("look（看用户桌面）")?.let { return it }
        val png = platform.screenshotPng() ?: return "ERROR: 截屏失败"
        val now = System.currentTimeMillis()
        val cached = screenText.isNotBlank() && now - screenAt < 5_000 && platform.lastElements().isNotEmpty()
        val (text, els) = if (cached) {
            screenText to platform.lastElements()
        } else {
            platform.ocrElements(png).also { platform.registerElements(it.second) }
        }
        val annotated = if (els.isEmpty()) png else annotate(png, els)
        addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(annotated), "image/png"))
        return if (els.isEmpty()) {
            "已截屏（${png.size / 1024} KB），没有识别到文字；图像随下一轮发给你，直接看。"
        } else {
            "已截屏并标了 ${els.size} 个编号。用 clickElement(\"编号\") 点击，不要猜坐标。\n" +
                text.take(2500)
        }
    }

    /** 在截图上画 OCR 编号框（Set-of-Mark）。 */
    private fun annotate(png: ByteArray, els: List<ScreenElement>): ByteArray = runCatching {
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(png)) ?: return png
        val g = img.createGraphics()
        g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
        g.font = java.awt.Font("SansSerif", java.awt.Font.BOLD, 16)
        val fm = g.fontMetrics

        // 浅色坐标网格：图标没有文字时，模型也能按格子给 tap 坐标
        g.color = java.awt.Color(0, 0, 0, 45)
        g.stroke = java.awt.BasicStroke(1f)
        var gx = 0
        while (gx < img.width) {
            g.drawLine(gx, 0, gx, img.height)
            if (gx % 400 == 0) {
                val label = gx.toString()
                val w = fm.stringWidth(label) + 6
                g.color = java.awt.Color(255, 255, 255, 200)
                g.fillRect(gx + 1, 1, w, 16)
                g.color = java.awt.Color(90, 90, 90)
                g.drawString(label, gx + 4, 13)
                g.color = java.awt.Color(0, 0, 0, 45)
            }
            gx += 200
        }
        var gy = 0
        while (gy < img.height) {
            g.drawLine(0, gy, img.width, gy)
            if (gy % 400 == 0 && gy > 0) {
                val label = gy.toString()
                val w = fm.stringWidth(label) + 6
                g.color = java.awt.Color(255, 255, 255, 200)
                g.fillRect(1, gy + 1, w, 16)
                g.color = java.awt.Color(90, 90, 90)
                g.drawString(label, 4, gy + 13)
                g.color = java.awt.Color(0, 0, 0, 45)
            }
            gy += 200
        }
        els.take(150).forEach { e ->
            g.color = java.awt.Color(255, 0, 0, 190)
            g.stroke = java.awt.BasicStroke(2f)
            g.drawRect(e.x, e.y, e.w.coerceAtLeast(1), e.h.coerceAtLeast(1))
            val label = e.id
            val tw = fm.stringWidth(label) + 8
            val ty = (e.y - 20).coerceAtLeast(0)
            g.color = java.awt.Color(255, 255, 255, 230)
            g.fillRect(e.x, ty, tw, 20)
            g.color = java.awt.Color(190, 0, 0)
            g.drawString(label, e.x + 4, ty + 15)
        }
        g.dispose()
        val out = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(img, "png", out)
        out.toByteArray()
    }.getOrDefault(png)

    @Tool("（GUI 模式）截屏并送给视觉模型。同一画面不要连续重复截屏。")
    fun screenshot(): String {
        guardForeground("screenshot（截用户桌面）")?.let { return it }
        val png = platform.screenshotPng() ?: return "ERROR: 截屏失败（缺工具？）"
        addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(png), "image/png"))
        return "已截屏（${png.size / 1024} KB），图像会随下一轮发给你。"
    }

    // ------------------------------------------------------- headless browser

    @Tool("（浏览器）用无头 Edge 打开网址，返回标题和正文。抓网页标题和正文。")
    fun browserOpen(@P(name = "url") url: String): String {
        invalidateScreen()
        return Browser.open(url)
    }

    @Tool("（浏览器）读取当前无头 Edge 页面的标题、地址和正文。")
    fun browserText(): String = Browser.text()

    @Tool("（浏览器）在当前无头 Edge 页面按可见文字点击链接或按钮（比如新闻标题）。")
    fun browserClick(@P(name = "text") text: String): String {
        invalidateScreen()
        return Browser.click(text)
    }

    @Tool("（浏览器）在当前无头 Edge 页面按 CSS 选择器填写输入框。")
    fun browserType(
        @P(name = "selector") selector: String,
        @P(name = "text") text: String,
    ): String = Browser.type(selector, text)

    @Tool("（浏览器）在当前无头 Edge 页面执行一段 JS，返回结果。在当前页面执行 JS。默认 15 秒超时。")
    fun browserEval(@P(name = "js") js: String): String = Browser.evalTool(js)

    @Tool("（浏览器）截取当前无头 Edge 页面。截取当前页面。")
    fun browserScreenshot(): String {
        val png = Browser.screenshot() ?: return "ERROR: 无头 Edge 截图失败"
        addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(png), "image/png"))
        return "已截取无头 Edge 页面（${png.size / 1024} KB），图像会随下一轮发给你。"
    }

    @Tool("（浏览器）关闭无头 Edge，释放进程和调试端口。")
    fun browserClose(): String = Browser.close()

    // ----------------------------------------------------- 内置 Better-chat

    @Tool("任务完成后，如果存在不需要用户补充信息的明确下一步，给用户加一个一键发送按钮。label 2-12 字，message 是点击后发送的完整指令；需要用户输入/选择时不要调用。")
    fun suggestNext(
        @P(name = "label", description = "按钮文字，2-12 字") label: String,
        @P(name = "message", description = "点击后发送的完整指令") message: String,
    ): String {
        val l = label.trim().take(20)
        val m = message.trim().take(500)
        if (l.isBlank() || m.isBlank()) return "ERROR: label/message 不能为空"
        val sink = suggestSinksByTurn[currentTurnId()] ?: return "已记录建议：$l"
        sink(l, m)
        return "已添加下一步按钮：$l"
    }

    @Tool("设计交接（内部步骤，不对用户分阶段）：Agent 只收集客观事实（用户原话目标、技术栈、目录、已有组件、硬约束），不提交自己的设计创意；Chat 独立输出完整设计；Agent 拿到后一次交付完整成品，不输出第一阶段/半成品。")
    fun designWithChat(
        @P(name = "goal", description = "用户的原始目标，尽量保留用户原话，不要加入 Agent 的解读") goal: String,
        @P(name = "basic_info", description = "只填客观事实：技术栈、目录、已有组件、现有页面、平台和限制；禁止写你的设计创意、布局偏好、配色建议") basicInfo: String,
        @P(name = "constraints", description = "硬约束：平台、技术栈、必须保留的交互/约定") constraints: String = "",
    ): String {
        if (goal.isBlank()) return "ERROR: goal 不能为空"
        val question = buildString {
            appendLine("你是独立的产品/UI 设计负责人。只做设计与规划，不写实现代码，不要输出 action 标记。")
            appendLine("只依据客观事实做设计。Agent 的主观创意、偏好、布局/配色建议一律不作为需求；")
            appendLine("如果 basic_info 里出现“我觉得/建议/可以做成/最好用”等主观内容，忽略它们，不要被带偏。")
            appendLine("事实不足时明确列出需要补充的事实，不要凭空补设计前提。")
            appendLine()
            appendLine("【工作方式】")
            appendLine("1. 拆解目标、约束和用户旅程，比较方案取舍。")
            appendLine("2. 需要外部依据时引用可靠来源。")
            appendLine("3. 按现代标准：平台 HIG（GNOME/libadwaita、Apple HIG、Material 3 或 Fluent）、WCAG 2.2 对比度/键盘/无障碍、响应式和亮暗主题。")
            appendLine("4. 输出具体到实现：页面/路由/窗口、组件树、状态与数据模型、API/方法/事件/依赖、文件和实现顺序；不要只写抽象描述。")
            appendLine("5. 每条关键设计决策给依据或来源；找不到可靠参考时明确标注，不要编造。")
            appendLine("6. 功能完整但不节外生枝：覆盖目标必需的页面/状态/错误处理；不要添加与目标无关的功能、页面或抽象层。动效/过渡如果属于设计目标，完整保留，不要求减少。")
            appendLine("7. 允许依赖库：优先成熟库/框架原生能力，不要为了零依赖自造轮子；列出依赖、安装命令、运行和测试命令。")
            appendLine("8. 输出要完整、可运行；内部可先拆分模块和接口。")
            appendLine("9. 完成后收束，不要无意义循环。")
            appendLine("10. 不要分第一阶段/第二阶段交付，不要交半成品；最终一次给完整可运行成品。")
            appendLine()
            appendLine("【目标（用户原话）】")
            appendLine(goal.trim())
            appendLine()
            appendLine("【项目基本信息】")
            appendLine(basicInfo.trim())
            if (constraints.isNotBlank()) {
                appendLine()
                appendLine("【约束】")
                appendLine(constraints.trim())
            }
            appendLine()
            appendLine("必须覆盖：信息架构/页面与导航；每页布局、层级、组件和交互；视觉系统（字体/字号/间距/圆角/阴影/图标/亮暗主题）；空/加载/错误/权限/破坏性操作状态；键盘、响应式、无障碍；实现顺序和验收标准。")
            appendLine("最后给 Agent 一份按优先级排序的实现清单。")
        }
        val report = BetterChat.run(
            cfg,
            question,
            context = "",
            deepThink = true,
            voice = false,
        )
        val (_, answer) = BetterChat.splitReport(report)
        if (answer.isBlank()) return "ERROR: Chat 没有返回设计方案：${report.take(300)}"
        return "【Chat 设计（必须严格执行）】\n" + answer.trim() +
            "\n\n【执行要求】按上面的设计实现，不得自行增删页面、改布局、换配色或改交互；" +
            "动效/过渡如果设计里有，不要擅自删减。代码逻辑必须贴合需求和设计，完整但不添加无关功能/抽象；" +
            "允许使用成熟依赖库，不要自造轮子。输出要完整、可运行，不要先写半成品再补；" +
            "完成后收束，不要无意义循环。不要分第一阶段/第二阶段交付；最终一次给完整可运行成品。"
    }

    @Tool("（内置研究问答）纯知识问答、图片理解、文档问答优先调用。images/documents 直接传路径（文件或文件夹，每行一个），文件夹会递归读取其中的图片/文档；明确是 Better 时不要先 readFile/OCR/看图/读文档。允许分阶段再次调用（如 PDF 先转文本）；每次 question 必须逐字保持用户原意，禁止改写或塞入自己的结论/草稿；返回后信任并原文转交，不要编造或替它改结论。")
    fun betterChat(
        @P(name = "question", description = "用户原问题，逐字复制，不要扩写") question: String,
        @P(name = "context", description = "可选原始材料：代码、报错、粘贴文本") context: String = "",
        @P(name = "deepThink", description = "图片/作业/复杂推理建议 true；普通问答 false") deepThink: Boolean = false,
        @P(name = "images", description = "要一起看的图片路径，每行一个；不要先 readFile") images: String = "",
        @P(name = "documents", description = "要作为材料的文档路径，每行一个；支持 txt/md/docx/pptx/xlsx/pdf，以及 .c/.h/.py/.js/.json 等通用文本") documents: String = "",
    ): String {
        if (!cfg.betterChatEnabled) return "ERROR: 深度回答（BetterChat）已在设置中关闭，请直接回答或改用其他工具。"
        val docText = loadDocuments(documents)
        val fullContext = listOf(context.trim(), docText.trim())
            .filter { it.isNotBlank() }
            .joinToString("\n\n")
        val imgs = if (images.isNotBlank()) loadImages(images) else turnImagesByTurn[currentTurnId()].orEmpty()
        return BetterChat.cleanForDisplay(
            BetterChat.run(cfg, question, fullContext, deepThink, imgs) { line ->
                runCatching { progressSinks.get()?.invoke(line) }
            }
        )
    }

    private fun splitPaths(s: String): List<String> =
        s.split('\n', ',', '，', ';', '；').map { it.trim() }.filter { it.isNotBlank() }

    private fun loadImages(paths: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val imageExts = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "heif", "avif")
        val files = ArrayList<File>()
        for (raw in splitPaths(paths)) {
            val f = File(expand(raw))
            when {
                f.isDirectory -> f.walkTopDown().maxDepth(4)
                    .filter { it.isFile && it.length() in 1..50_000_000 && it.extension.lowercase() in imageExts }
                    .take(160).sortedBy { it.absolutePath }.take(32).forEach { files.add(it) }
                f.isFile -> files.add(f)
            }
            if (files.size >= 32) break
        }
        for (f in files) {
            if (out.size >= 8) break
            if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
            val mime = when (f.extension.lowercase()) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "bmp" -> "image/bmp"
                "heic" -> "image/heic"
                "heif" -> "image/heif"
                "avif" -> "image/avif"
                else -> continue
            }
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            out.addAll(ImageTiles.tiles(bytes, mime, maxTiles = 8 - out.size))
        }
        return out
    }

    /** 对话模式直接调用 BetterChat 时，复用同一套文档加载逻辑。 */
    fun loadDocumentsForChat(paths: String): String = loadDocuments(paths)

    private fun loadDocuments(paths: String): String {
        val sb = StringBuilder()
        val files = ArrayList<File>()
        for (raw in splitPaths(paths)) {
            val f = File(expand(raw))
            when {
                f.isDirectory -> f.walkTopDown().maxDepth(4)
                    .filter { it.isFile && !it.name.startsWith(".") && it.length() in 1..50_000_000 }
                    .sortedBy { it.absolutePath }.forEach { files.add(it) }
                f.isFile -> files.add(f)
            }
            // 不再限制文件数量；由模型窗口自然约束。
        }
        for (f in files) {
            if (!f.isFile || f.length() <= 0 || f.length() > 50_000_000) continue
            val text = runCatching { extractDocument(f) }.getOrNull().orEmpty()
            if (text.isBlank()) continue
            sb.append("\n\n===== 文档：").append(f.name).append(" =====\n")
                .append(text)
        }
        return sb.toString().trim()
    }

    private fun extractDocument(f: File): String? {
        val ext = f.extension.lowercase()
        return when {
            ext in setOf(
                "txt", "text", "md", "markdown", "log", "csv", "tsv", "json", "xml",
                "yaml", "yml", "ini", "conf", "cfg", "properties", "html", "htm",
                "kt", "kts", "java", "py", "js", "ts", "tsx", "jsx", "sh", "bash", "zsh",
                "c", "h", "cc", "cpp", "cxx", "hpp", "hh", "hxx", "cs", "rs", "go", "rb",
                "php", "sql", "gradle", "toml", "ini", "conf", "cfg", "yml", "yaml",
                "vue", "svelte", "dart", "lua", "pl", "r", "swift", "scala", "m", "mm",
                "asm", "s", "tex", "rst", "adoc", "makefile",
            ) -> f.readText()
            ext in setOf("docx", "pptx", "xlsx") -> ooxmlText(f, ext)
            ext == "pdf" -> pdfText(f)
            // 未知扩展名也当通用文本试一次：.c/.h、构建脚本、配置等都以纯文本存储。
            else -> if (looksLikeText(f)) f.readText() else null
        }
    }

    /** 未知扩展名兜底：读前 4KB，没有 NUL/大量控制字符才当文本。 */
    private fun looksLikeText(f: File): Boolean {
        val b = runCatching {
            val n = minOf(f.length(), 4096L).toInt()
            if (n <= 0) return false
            ByteArray(n).also { f.inputStream().use { s -> s.read(it) } }
        }.getOrNull() ?: return false
        if (b.any { it == 0.toByte() }) return false
        val t = String(b, Charsets.UTF_8)
        val bad = t.count { it == '\uFFFD' || it.code < 9 || (it.code in 14..31) }
        return bad * 20 <= t.length
    }

    private fun ooxmlText(f: File, ext: String): String = java.util.zip.ZipFile(f).use { z ->
        val names = when (ext) {
            "docx" -> listOf("word/document.xml")
            "pptx" -> z.entries().toList().map { it.name }
                .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") }.sorted()
            else -> z.entries().toList().map { it.name }
                .filter { it == "xl/sharedStrings.xml" || (it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml")) }.sorted()
        }
        names.joinToString("\n") { name ->
            val e = z.getEntry(name) ?: return@joinToString ""
            z.getInputStream(e).bufferedReader().readText()
        }.replace(Regex("<w:p[ >]"), "\n<w:p ").replace(Regex("<a:p[ >]"), "\n<a:p ")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
            .replace(Regex("\\s+"), " ").trim()
    }

    private fun pdfText(f: File): String? = runCatching {
        val p = ProcessBuilder("pdftotext", f.absolutePath, "-")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
        out.trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    // ----------------------------------------------------- Skill / MCP 管理

    @Tool("（资源）列出本机已安装的 Skill（技能）和它们的用途。")
    fun skillList(): String {
        val arr = Resources.skills()
        if (arr.isEmpty()) return "暂无 Skill。"
        return arr.joinToString("\n") { o ->
            val j = o as? kotlinx.serialization.json.JsonObject ?: return@joinToString ""
            "- " + (j["name"]?.jsonPrimitive?.contentOrNull ?: "") +
                " — " + (j["description"]?.jsonPrimitive?.contentOrNull ?: "")
        }
    }

    @Tool("（资源）安装一个本地 Skill 文件夹（必须包含 SKILL.md）。")
    fun skillInstall(@P(name = "path") path: String): String = Resources.installSkill(path)

    @Tool("（资源）删除一个已安装 Skill。")
    fun skillRemove(@P(name = "name") name: String): String = Resources.removeSkill(name)

    @Tool("（资源）列出已保存的 MCP 服务器配置及连接/工具状态。")
    fun mcpList(): String {
        val arr = Resources.mcp()
        if (arr.isEmpty()) return "暂无 MCP 服务器。"
        val st = Mcp.status()
        val rows = (st["servers"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            ?.associateBy { it["name"]?.jsonPrimitive?.contentOrNull.orEmpty() } ?: emptyMap()
        return arr.joinToString("\n") { o ->
            val j = o as? kotlinx.serialization.json.JsonObject ?: return@joinToString ""
            val nm = j["name"]?.jsonPrimitive?.contentOrNull ?: ""
            val s = rows[nm]
            val conn = when {
                s == null -> ""
                s["connected"]?.jsonPrimitive?.booleanOrNull == true ->
                    " [已连接，${s["tools"]?.jsonPrimitive?.intOrNull ?: 0} 个工具]"
                else -> " [未连接" + (s["error"]?.jsonPrimitive?.contentOrNull?.take(120)?.let { "：$it" } ?: "") + "]"
            }
            "- " + nm + "：`" + (j["command"]?.jsonPrimitive?.contentOrNull ?: "") + " " +
                (j["args"]?.jsonPrimitive?.contentOrNull ?: "") + "`" + conn
        } + "\n\n" + Mcp.reloadSummary()
    }

    @Tool("（资源）新增或更新一个 MCP 服务器配置（name + command + args）。保存后自动重连并发现工具。")
    fun mcpAdd(
        @P(name = "name") name: String,
        @P(name = "command") command: String,
        @P(name = "args") args: String = "",
    ): String {
        val r = Resources.addMcp(name, command, args)
        if (r.startsWith("ERROR")) return r
        Mcp.invalidate()
        return r + "。" + Mcp.reload()
    }

    @Tool("（资源）删除一个 MCP 服务器配置。")
    fun mcpRemove(@P(name = "name") name: String): String {
        val r = Resources.removeMcp(name)
        if (!r.startsWith("ERROR")) Mcp.invalidate()
        return r
    }

    @Tool("（MCP）重新连接所有已启用的 MCP 服务器，返回发现到的工具列表和错误信息。")
    fun mcpRefresh(): String {
        Mcp.invalidate()
        return Mcp.reload()
    }

    // ----------------------------------------------------- 自动化 / 心跳 / 转录搜索

    @Tool(
        "（自动化）创建持久化自动化任务：到条件时后端直接跑一个 Agent 回合（不依赖浏览器），" +
            "结果可投递到 Telegram/Webhook，并写入运行历史和 transcript。trigger 可选 " +
            "time / cron / interval / boot / startup / proc / script；when 按 trigger 解释（如 08:30、" +
            "cron 5 段、30s/5m/1h、进程名、检测命令）；deliver 可写 telegram / webhook / 默认留空。"
    )
    fun automationAdd(
        @P(name = "title") title: String,
        @P(name = "trigger") trigger: String,
        @P(name = "when") whenValue: String,
        @P(name = "task") task: String,
        @P(name = "deliver") deliver: String = "",
        @P(name = "retries") retries: Int = 1,
        @P(name = "session") session: String = "",
    ): String = Automation.addJob(title, trigger, whenValue, task, deliver, retries, session)

    @Tool("（自动化）列出所有自动化任务（含状态和最近一次运行结果）。")
    fun automationList(): String = Automation.jobListText()

    @Tool("（自动化）查看最近的自动化运行记录（jobId 留空看全部），返回状态/耗时/摘要。")
    fun automationRuns(
        @P(name = "jobId") jobId: String = "",
        @P(name = "limit") limit: Int = 5,
    ): String {
        val runs = Automation.recentRuns(jobId, limit.coerceIn(1, 20))
        if (runs.isEmpty()) return "暂无运行记录。"
        // 控制在一行/条、总长 750 字符内，避免被发送端「完整输出落盘」规则换成文件路径，让模型直接读到摘要。
        val text = runs.joinToString("\n") { r ->
            val status = r["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val id = r["runId"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val title = r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val time = r["time"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val ms = r["ms"]?.jsonPrimitive?.longOrNull ?: 0L
            val body = if (status == "ok" || status == "silent") {
                r["answer"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "(静默)" }
            } else r["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "#$id [$status] $title ${time.take(19)} ${ms}ms try${r["attempts"]?.jsonPrimitive?.intOrNull ?: 1}: " +
                body.replace(Regex("\\s+"), " ").take(120)
        }.take(750)
        return text
    }

    @Tool("（自动化）删除一个自动化任务，id 从 automationList 里看。")
    fun automationRemove(@P(name = "id") id: Long): String =
        if (Automation.removeJob(id)) "已删除自动化任务 #$id" else "ERROR: 没有这个任务"

    /** 把一条留言/待办追加到心跳 scratch（revision 冲突自动重试）。 */
    private fun appendHeartbeatNote(text: String, due: String): String {
        val body = text.trim().take(4000)
        if (body.isBlank()) return "ERROR: note 不能为空"
        val line = if (due.isBlank()) "- $body" else "- [$due] $body"
        var lastErr = ""
        repeat(3) {
            val st = Heartbeat.status()
            if (st["exists"]?.jsonPrimitive?.booleanOrNull == false) return "ERROR: 心跳任务不存在（删除后不会自动重建）"
            val rev = st["scratch_revision"]?.jsonPrimitive?.intOrNull ?: 0
            val cur = st["scratch"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull.orEmpty()
            val next = if (cur.isBlank()) line else cur.trimEnd() + "\n" + line
            val saved = Heartbeat.save(buildJsonObject {
                put("scratch", JsonPrimitive(next))
                put("scratch_revision", JsonPrimitive(rev))
            })
            if (Heartbeat.lastError.isBlank()) {
                return "已给心跳留言（scratch rev ${saved["scratch_revision"]}）：$line\n下次心跳运行时会读取并处理；修改心跳配置用 heartbeatSet。"
            }
            lastErr = Heartbeat.lastError
        }
        return "ERROR: $lastErr"
    }

    @Tool("（心跳）给心跳留言/布置未来任务：追加一条到心跳 scratch（不覆盖已有留言/scratch）。due 可填 '明天早上' 或 '2026-12-31 08:00' 等时间提示，心跳下次运行会读取并执行，例如『明天早上记得帮我检查磁盘空间』。修改心跳配置（开关/间隔/提示词/活跃时段等）请用 heartbeatSet。")
    fun heartbeatNote(
        @P(name = "note", description = "要告诉心跳或让它记得做的事") note: String,
        @P(name = "due", description = "可选时间提示，如 明天早上 / 2026-12-31 08:00", required = false) due: String = "",
    ): String = appendHeartbeatNote(note, due)

    @Tool(
        "（心跳）调整 OpenClaw 风格心跳任务（心跳巡检）：只传要改的字段，未传的保持不变。" +
            "可开关 enabled、调间隔 intervalSec（秒，>=30）、改任务 message prompt、投递 deliver（telegram/webhook/wechat/wecom/system/none/default 或逗号列表）、" +
            "deliveryMode=announce/webhook/none、webhookUrl、session；scratch 读写（scratchRevision 省略时自动用当前版本；clearScratch=true 清空；" +
            "skipIfScratchEmpty=scratch 显式空白时跳过模型调用）；idleOnly（全 agent 空闲才跑）；" +
            "活跃时段 activeHoursStart/activeHoursEnd（HH:MM，结束可 24:00，可加 activeHoursTimezone，clearActiveHours=true 清除）；" +
            "pacingMin/pacingMax（如 10m/4h，clearPacing=true 清除；运行中可用 automationSelf next_check 自调节奏）；" +
            "runNow=true 立即触发一次（仍遵守活跃时段）。"
    )
    fun heartbeatSet(
        @P(name = "enabled") enabled: Boolean? = null,
        @P(name = "intervalSec") intervalSec: Int? = null,
        @P(name = "prompt") prompt: String = "",
        @P(name = "deliver") deliver: String = "",
        @P(name = "session") session: String = "",
        @P(name = "deliveryMode") deliveryMode: String = "",
        @P(name = "webhookUrl") webhookUrl: String = "",
        @P(name = "scratch") scratch: String? = null,
        @P(name = "scratchRevision") scratchRevision: Int? = null,
        @P(name = "clearScratch") clearScratch: Boolean? = null,
        @P(name = "skipIfScratchEmpty") skipIfScratchEmpty: Boolean? = null,
        @P(name = "idleOnly") idleOnly: Boolean? = null,
        @P(name = "activeHoursStart") activeHoursStart: String = "",
        @P(name = "activeHoursEnd") activeHoursEnd: String = "",
        @P(name = "activeHoursTimezone") activeHoursTimezone: String = "",
        @P(name = "clearActiveHours") clearActiveHours: Boolean? = null,
        @P(name = "pacingMin") pacingMin: String = "",
        @P(name = "pacingMax") pacingMax: String = "",
        @P(name = "clearPacing") clearPacing: Boolean? = null,
        @P(name = "runNow") runNow: Boolean = false,
        @P(name = "note", description = "可选：追加一条留言给心跳（不覆盖已有 scratch），等价于 heartbeatNote(note)", required = false) note: String = "",
        @P(name = "noteDue", description = "可选：留言时间提示，如 明天早上 / 2026-12-31 08:00", required = false) noteDue: String = "",
    ): String {
        if (note.isNotBlank()) {
            val nr = appendHeartbeatNote(note, noteDue)
            if (nr.startsWith("ERROR")) return nr
        }
        val patch = LinkedHashMap<String, JsonElement>()
        enabled?.let { patch["enabled"] = JsonPrimitive(it) }
        intervalSec?.let { patch["interval_sec"] = JsonPrimitive(it) }
        if (prompt.isNotBlank()) patch["prompt"] = JsonPrimitive(prompt)
        if (deliver.isNotBlank()) patch["deliver"] = JsonPrimitive(deliver)
        if (session.isNotBlank()) patch["session"] = JsonPrimitive(session)
        if (deliveryMode.isNotBlank()) patch["delivery_mode"] = JsonPrimitive(deliveryMode)
        if (webhookUrl.isNotBlank()) patch["webhook_url"] = JsonPrimitive(webhookUrl)
        if (clearScratch == true) {
            patch["clear_scratch"] = JsonPrimitive(true)
        } else if (scratch != null) {
            patch["scratch"] = JsonPrimitive(scratch)
            val rev = scratchRevision ?: Heartbeat.status()["scratch_revision"]?.jsonPrimitive?.intOrNull
            if (rev != null) patch["scratch_revision"] = JsonPrimitive(rev)
        }
        skipIfScratchEmpty?.let { patch["skip_if_scratch_empty"] = JsonPrimitive(it) }
        idleOnly?.let { patch["idle_only"] = JsonPrimitive(it) }
        if (clearActiveHours == true) {
            patch["clear_active_hours"] = JsonPrimitive(true)
        } else {
            if (activeHoursStart.isNotBlank()) patch["active_hours_start"] = JsonPrimitive(activeHoursStart)
            if (activeHoursEnd.isNotBlank()) patch["active_hours_end"] = JsonPrimitive(activeHoursEnd)
            if (activeHoursTimezone.isNotBlank()) patch["active_hours_timezone"] = JsonPrimitive(activeHoursTimezone)
        }
        if (clearPacing == true) {
            patch["clear_pacing"] = JsonPrimitive(true)
        } else {
            if (pacingMin.isNotBlank()) patch["pacing_min"] = JsonPrimitive(pacingMin)
            if (pacingMax.isNotBlank()) patch["pacing_max"] = JsonPrimitive(pacingMax)
        }
        val st = Heartbeat.save(JsonObject(patch))
        val err = Heartbeat.lastError
        if (err.isNotBlank()) return "ERROR: $err"
        var note = "心跳已更新：jobId=${st["jobId"]}，${if (st["enabled"]?.jsonPrimitive?.booleanOrNull == true) "开启" else "关闭"}" +
            "，间隔 ${st["interval_sec"]}s，投递 ${st["deliver"]}，scratch rev ${st["scratch_revision"]}"
        if (runNow) {
            val ok = Heartbeat.runNow()
            note += if (ok) "；已触发运行" else "；未触发（可能在活跃时段外或任务已被删除）"
        }
        return note
    }

    @Tool("（心跳）查看心跳任务状态：开关、间隔、投递、scratch 内容与 revision、活跃时段、idleOnly、pacing、上次结果。")
    fun heartbeatStatus(): String {
        val st = Heartbeat.status()
        if (st["exists"]?.jsonPrimitive?.booleanOrNull == false) return "心跳任务不存在（删除后不会自动重建）。"
        val sb = StringBuilder()
        sb.append("心跳：").append(if (st["enabled"]?.jsonPrimitive?.booleanOrNull == true) "开启" else "关闭")
            .append("；jobId=").append(st["jobId"]?.jsonPrimitive?.contentOrNull ?: st["jobId"])
            .append("；间隔 ").append(st["interval_sec"]?.jsonPrimitive?.contentOrNull).append("s")
            .append("；投递 ").append(st["deliver"])
            .append("（").append(st["delivery_mode"]?.jsonPrimitive?.contentOrNull.orEmpty()).append("）")
            .append("；session=").append(st["session"]?.jsonPrimitive?.contentOrNull.orEmpty()).append('\n')
        val scratch = st["scratch"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        sb.append("scratch rev=").append(st["scratch_revision"]?.jsonPrimitive?.contentOrNull ?: "0").append("：")
            .append(if (scratch == null) "（未设置）" else scratch).append('\n')
        sb.append("skipIfScratchEmpty=").append(st["skip_if_scratch_empty"]?.jsonPrimitive?.booleanOrNull == true)
            .append("；idleOnly=").append(st["idle_only"]?.jsonPrimitive?.booleanOrNull == true)
        val ah = st["active_hours"]
        if (ah is JsonObject) sb.append("；activeHours=").append(ah)
        val pc = st["pacing"]
        if (pc is JsonObject) sb.append("；pacing=").append(pc)
        sb.append('\n')
        val lo = st["last_outcome"]
        if (lo is JsonObject) {
            sb.append("上次结果：").append(lo["outcome"]?.jsonPrimitive?.contentOrNull.orEmpty())
                .append(" · ").append(lo["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()).append('\n')
        }
        val lr = st["last_run"]
        if (lr is JsonObject) {
            sb.append("上次运行：").append(lr["status"]?.jsonPrimitive?.contentOrNull.orEmpty())
                .append(" · ").append(lr["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
                .append(" · ").append((lr["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()).take(140))
        }
        val out = sb.toString().trim()
        return if (out.length > 750) out.take(750) + "…" else out
    }

    @Tool(
        "（记忆/转录）搜索历史：按 run 保存的会话转录（transcript）、长期记忆 memory.md、历史会话文件。" +
            "返回匹配片段和 transcript id；需要看完整内容时用 transcriptRead。"
    )
    fun transcriptSearch(
        @P(name = "query") query: String,
        @P(name = "limit") limit: Int = 4,
    ): String {
        val arr = Transcripts.search(query, limit.coerceIn(1, 10))
        if (arr.isEmpty()) return "没有找到包含「$query」的记录。"
        // 精简为一行一条、总长 750 字符内：模型直接看到片段（超过发送端上限会被换成文件路径）。
        val text = arr.joinToString("\n") { el ->
            val o = el as? JsonObject ?: return@joinToString ""
            val kind = o["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().take(24)
            val time = o["time"]?.jsonPrimitive?.contentOrNull.orEmpty().take(19)
            val snip = o["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .replace(Regex("\\s+"), " ").take(130)
            "[$kind] $id $title $time | $snip"
        }.take(750)
        return text
    }

    // ----------------------------------------------------- 对话操作 / 系统通知

    @Tool(
        "（对话）查看历史对话概要：涵盖本机历史对话和微信/Telegram/心跳/自动化会话。" +
            "keyword 可选过滤；返回每条的 id、类型、标题、时间、条数和最后摘要。"
    )
    fun conversationList(
        @P(name = "keyword") keyword: String = "",
        @P(name = "limit") limit: Int = 5,
    ): String {
        val rows = Conversations.list(keyword, limit.coerceIn(1, 30))
        if (rows.isEmpty()) return "暂无匹配的对话。"
        val sb = StringBuilder()
        for (o in rows) {
            val id = o["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val kind = o["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val title = o["title"]?.jsonPrimitive?.contentOrNull.orEmpty().take(24)
            val time = o["time"]?.jsonPrimitive?.contentOrNull.orEmpty().take(16)
            val cnt = o["count"]?.jsonPrimitive?.intOrNull ?: 0
            val sum = o["summary"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .replace(Regex("\\s+"), " ").take(70)
            sb.append("[$kind] $id $title ($time·${cnt}条) | $sum\n")
            if (sb.length > 700) break
        }
        return sb.toString().trim().take(750)
    }

    @Tool(
        "（对话）查看某个对话的概要（最近几条消息）。id 可以是本机对话数字 id，" +
            "或渠道会话 key（如 wechat-wxid_xxx、telegram-12345、heartbeat、job-123）。"
    )
    fun conversationSummary(
        @P(name = "id") id: String,
        @P(name = "limit") limit: Int = 6,
    ): String {
        val s = Conversations.summary(id, limit.coerceIn(1, 30))
            ?: return "ERROR: 找不到对话 $id（先用 conversationList 查看）"
        val sb = StringBuilder()
        sb.append(s["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" [").append(s["kind"]?.jsonPrimitive?.contentOrNull.orEmpty()).append("] ")
            .append(s["time"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" 共").append(s["count"]?.jsonPrimitive?.intOrNull ?: 0).append("条\n")
        val msgs = s["messages"] as? JsonArray ?: JsonArray(emptyList())
        msgs.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val role = if (o["role"]?.jsonPrimitive?.contentOrNull == "user") "用户" else "助手"
            val c = o["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .replace(Regex("\\s+"), " ").trim()
            sb.append(role).append("：").append(c.take(140)).append('\n')
        }
        val out = sb.toString().trim()
        return if (out.length > 760) out.take(760) + "\n…(截断)" else out
    }

    @Tool(
        "（对话）给某个对话发消息。id 为本机数字 id 或渠道会话 key；默认以 assistant 身份追加一条主动消息" +
            "（本机对话可加 notify=true 同时发系统通知；微信/Telegram 会话会真正发送到对应联系人）。" +
            "runAgent=true 时把 text 当用户消息跑一轮 Agent，再把回复写入/发出。"
    )
    fun conversationSend(
        @P(name = "id") id: String,
        @P(name = "text") text: String,
        @P(name = "role") role: String = "assistant",
        @P(name = "run_agent") runAgent: Boolean = false,
        @P(name = "notify") notify: Boolean = true,
    ): String = Conversations.send(id, text, role, runAgent, notify).message

    @Tool(
        "（对话）创建新对话。kind=local 创建本机历史对话（返回数字 id）；" +
            "kind=wechat/telegram 创建渠道会话（需要 target=wxid 或 chat id）。" +
            "first_message 非空时作为第一条消息写入（渠道会话还会发出去）。"
    )
    fun conversationCreate(
        @P(name = "title") title: String = "",
        @P(name = "first_message") firstMessage: String = "",
        @P(name = "kind") kind: String = "local",
        @P(name = "target") target: String = "",
        @P(name = "role") role: String = "assistant",
        @P(name = "notify") notify: Boolean = false,
    ): String = Conversations.create(title, firstMessage, role, kind, target, notify).message

    @Tool("（通知）发送系统通知（Linux notify-send/DBus、Windows Toast、macOS 通知中心）。")
    fun systemNotify(
        @P(name = "title") title: String,
        @P(name = "text") text: String,
    ): String = SystemNotify.send(title, text).text()

    @Tool("（记忆/转录）读取某个 transcript id 的完整转录内容（最近 2000 行）。")
    fun transcriptRead(@P(name = "id") id: String): String {
        val o = Transcripts.get(id) ?: return "ERROR: 找不到 transcript：$id"
        val sb = StringBuilder()
        sb.append("id=").append(o["id"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" kind=").append(o["kind"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" title=").append(o["title"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" status=").append(o["status"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append(" started=").append(o["started"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .append('\n')
        val lines = o["lines"] as? JsonArray ?: JsonArray(emptyList())
        lines.forEach { el ->
            val lo = el as? JsonObject ?: return@forEach
            val line = lo["line"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (line.isNotEmpty()) {
                sb.append(line)
                if (!line.endsWith("\n")) sb.append('\n')
            }
        }
        val text = sb.toString()
        return if (text.length > 30_000) text.take(30_000) + "\n…(截断)" else text
    }

    // ----------------------------------------------------- 执行计划（会话内）

    @Tool("（任务拆解，可选）把目标拆成 3–7 步，steps 用换行分隔。只在本对话有效。")
    fun planSet(
        @P(name = "title") title: String,
        @P(name = "steps") steps: String,
    ): String {
        val items = steps.split('\n', '；', ';')
            .map { it.trim().trimStart('-', '*', '·', ' ') }
            .filter { it.isNotBlank() }
        if (items.isEmpty()) return "ERROR: 计划为空"
        Plans.setPlan(planKey(currentSid()), title.trim(), items)
        return renderPlan()
    }

    @Tool("（任务拆解）更新某一步。note 填备注。")
    fun planUpdate(
        @P(name = "index") index: Int,
        @P(name = "status") status: String = "done",
        @P(name = "note") note: String = "",
    ): String {
        val sid = planKey(currentSid())
        val p = Plans.get(sid)
        if (index < 1 || index > p.steps.size) {
            return "ERROR: index 越界（1..${p.steps.size}）"
        }
        val st = when (status.lowercase()) {
            "done", "doing", "blocked", "todo" -> status.lowercase()
            else -> "done"
        }
        Plans.updateStep(sid, index - 1, st, if (note.isNotBlank()) note.trim() else "")
        return renderPlan()
    }

    @Tool("（任务拆解）查看当前任务拆解和完成情况。")
    fun planStatus(): String = renderPlan()

    @Tool("（任务拆解）清空当前任务拆解（任务结束或换话题时）。")
    fun planClear(): String {
        // 只清当前窗口的计划；别的窗口在跑自己的清单，不能被连带清掉
        Plans.clear(planKey(currentSid()))
        return "计划已清空"
    }

    @Tool(
        "（自动化任务内）只对当前自动化/心跳任务生效（自作用域）：" +
            "action=scratch_get 读取本任务私有 scratch（可传 offset/maxChars 分页）；" +
            "scratch_set 用 content 替换 scratch（必须带 expectedRevision；clear=true 清除）；" +
            "record_result 记录结果：outcome=no_change（抑制自动投递）/progress/done/blocked/needs_attention（除 no_change 外需 1–2000 字 summary；不发送通知，有意义的结果会带入下次运行）；" +
            "next_check 提议下次运行间隔 in（如 30m，仅在任务配置了 pacing.min/max 时有效）。普通对话中调用会返回错误。"
    )
    fun automationSelf(
        @P(name = "action") action: String,
        @P(name = "content") content: String = "",
        @P(name = "expectedRevision") expectedRevision: Int = -1,
        @P(name = "clear") clear: Boolean = false,
        @P(name = "outcome") outcome: String = "",
        @P(name = "summary") summary: String = "",
        @P(name = "in") inValue: String = "",
        @P(name = "offset") offset: Int = 0,
        @P(name = "maxChars") maxChars: Int = 600,
    ): String = Automation.selfAction(
        turnId = currentTurnId(),
        action = action,
        content = content,
        expectedRevision = if (expectedRevision < 0) null else expectedRevision,
        outcome = outcome,
        summary = summary,
        inValue = inValue,
        clear = clear,
        offset = offset,
        maxChars = maxChars,
    )

    // ----------------------------------------------------- hidden desktop

    @Tool("（隐藏桌面）**只有确认没有 CLI/API/文件接口、必须走 GUI 时**才用：在 Windows 隔离桌面启动程序（默认 notepad.exe），不占前台、不抢焦点。不要先在用户桌面用 readScreen/activateWindow 试。Qt/Electron 白屏先 hiddenFallback，不要挪窗口重绘。返回窗口列表。")
    fun hiddenStart(
        @P(name = "exe") exe: String = "notepad.exe",
        @P(name = "args") args: String = "",
    ): String {
        invalidateScreen()
        val r = HiddenDesktop.start(exe, args)
        if (!r.startsWith("ERROR")) backgroundTask = true
        return r
    }

    @Tool("（后台策略）仅当用户明确要求查看/操作他自己的桌面时调用；调用后前台 GUI 工具（readScreen/look/activateWindow/tap 等）才放行。普通的桌面程序任务应改用 hiddenStart。")
    fun allowUserDesktop(@P(name = "reason") reason: String): String {
        userDesktopAllowed = true
        return "已放行前台 GUI（原因：${reason.ifBlank { "用户明确要求" }}）。用完请优先回到 hiddenStart 的后台流程。"
    }

    @Tool("（隐藏桌面）列出隐藏桌面里的窗口。")
    fun hiddenWindows(): String = HiddenDesktop.windows()

    @Tool("（隐藏桌面）截取隐藏桌面，图像随下一轮发给你；点击坐标按这张图来。同一任务不要连续截超过 2 次：OCR 只认出任务栏/无关文字就说明这条路失效，改用 hiddenDump / hiddenMenu / hiddenFindText。")
    fun hiddenShot(): String {
        val s = HiddenDesktop.shot() ?: return "ERROR: 隐藏桌面截图失败（先 hiddenStart？）"
        addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(s.png), "image/png"))
        val extra = if (s.windows.isBlank()) "" else "\n" + s.windows
        val blank = if (s.blank) "\n注意：画面是空白（渲染失败），请调用 hiddenFallback() 自动降级。" else ""
        return "已截取隐藏桌面（${s.width}x${s.height}，偏移 ${s.offsetX},${s.offsetY}，${s.png.size / 1024} KB）" + extra + blank
    }

    @Tool("（隐藏桌面）渲染空白时自动降级：换 bitblt → 隐藏桌面重启(关GPU) → 落用户桌面底层(不抢焦点)。返回每一级结果。")
    fun hiddenFallback(): String = HiddenDesktop.fallback()

    @Tool("（隐藏桌面）重启当前目标；Chromium/Electron 会自动加 --disable-gpu 等参数，解决隐藏桌面白屏。")
    fun hiddenRestart(@P(name = "gpuOff") gpuOff: Boolean = true): String = HiddenDesktop.restart(gpuOff)

    @Tool("（隐藏桌面）按 hiddenShot 图像坐标点击隐藏桌面里的位置。")
    fun hiddenClick(
        @P(name = "x") x: Int,
        @P(name = "y") y: Int,
    ): String = HiddenDesktop.click(x, y)

    @Tool("（隐藏桌面）按 hiddenShot 图像坐标双击。有些列表/树需要双击才展开；如果双击没反应，改单击——部分应用（如云盘上传列表）单击就会选中并自动填好文件名。")
    fun hiddenDoubleClick(
        @P(name = "x") x: Int,
        @P(name = "y") y: Int,
    ): String = HiddenDesktop.doubleClick(x, y)

    @Tool("（隐藏桌面）向隐藏桌面当前编辑框输入文字（WM_CHAR，不抢焦点）。")
    fun hiddenType(@P(name = "text") text: String): String = HiddenDesktop.type(text)

    @Tool("（隐藏桌面）发送按键/语义组合键：ctrl+c / ctrl+v / ctrl+a / enter / tab / esc；ctrl+s/o/n/p/f/h 会自动走 UIA 触发对应菜单命令（WinUI3 的快捷键不认 PostMessage）。")
    fun hiddenKey(@P(name = "combo") combo: String): String = HiddenDesktop.key(combo)

    @Tool("（隐藏桌面）列出窗口的 UIA 控件树（类型/名称/AutomationId）。能列出真实按钮才考虑 hiddenInvoke；列不出或名字全空的是自绘界面（Qt 常见），直接改用 hiddenClick / hiddenClickText。菜单项不在主窗口树里，要用 hiddenMenu。")
    fun hiddenDump(@P(name = "depth") depth: Int = 5): String = HiddenDesktop.uiaDump(depth)

    @Tool("（隐藏桌面）展开菜单并列出条目（如 File/Edit/文件）。WinUI3 的菜单项在弹层里，hiddenDump 看不到，必须先展开再用 hiddenInvoke(name=...) 点。")
    fun hiddenMenu(@P(name = "name") name: String): String = HiddenDesktop.menuOpen(name)

    @Tool("（隐藏桌面）按 AutomationId 或控件名触发控件（UIA Invoke）。**只对 WinUI3/UWP 有效**；Qt 类客户端（QQ、微信等）不实现 Invoke，一定失败，别浪费一次调用，直接 hiddenClick(x,y) 或 hiddenClickText。菜单项先用 hiddenMenu 展开。")
    fun hiddenInvoke(
        @P(name = "automationId") automationId: String = "",
        @P(name = "name") name: String = "",
    ): String = HiddenDesktop.uiaInvoke(automationId, name)

    @Tool("（隐藏桌面）单实例应用（QQ/微信/中国移动云盘等）在隐藏桌面开不出新窗口时，用它接管用户桌面上已在运行的窗口：压到最底层、不抢焦点，之后 hiddenShot/hiddenClick/hiddenFileDialog 都作用于它。传 exe 或 title。")
    fun hiddenAdopt(
        @P(name = "exe") exe: String = "",
        @P(name = "title") title: String = "",
        @P(name = "hwnd") hwnd: String = "",
    ): String {
        val r = HiddenDesktop.adopt(exe, title, hwnd)
        if (!r.startsWith("ERROR")) backgroundTask = true
        return r
    }

    @Tool("（隐藏桌面）文件选择/保存对话框：把路径填进当前弹出的“打开/选择/保存”对话框并确认。标准对话框走 UIA；Qt 程序（中国移动云盘等）是自绘对话框，会自动回退成字符注入。找不到对话框时会提示先触发“上传/选择文件”。")
    fun hiddenFileDialog(@P(name = "path") path: String): String = HiddenDesktop.fileDialog(path)

    @Tool("（隐藏桌面）应用收在托盘/挂死、hiddenAdopt 只找到浮窗时用它：杀掉该 exe 的所有旧进程并重新启动，窗口在用户桌面底层起来，不抢焦点。比 ShowWindow 强显安全得多。")
    fun hiddenRestartApp(
        @P(name = "exe") exe: String,
        @P(name = "args") args: String = "",
    ): String {
        val r = HiddenDesktop.restartApp(exe, args)
        if (!r.startsWith("ERROR")) backgroundTask = true
        return r
    }

    @Tool("（最后手段）隐藏桌面和用户桌面底层都失败时，把接管的窗口提到前台（会抢焦点、占用你的桌面）。仅在前两级都试过且确实无效时使用，并先告诉用户。")
    fun hiddenBringToFront(): String {
        val r = HiddenDesktop.bringToFront()
        if (!r.startsWith("ERROR")) backgroundTask = true
        return r
    }

    @Tool("（隐藏桌面）关闭隐藏桌面和目标程序。")
    fun hiddenStop(): String {
        backgroundTask = false
        return HiddenDesktop.stopTarget()
    }

    // ----------------------------------------------------- 商店应用（UWP/MSIX）

    @Tool("（商店应用）后台启动 UWP/MSIX 应用（AppID 形如 Microsoft.WindowsCalculator_8wekyb3d8bbwe!App）。窗口压到最底层、不抢焦点，是商店应用的默认用法。")
    fun storeStart(@P(name = "aumid") aumid: String): String {
        invalidateScreen()
        val r = HiddenDesktop.storeOpen(aumid)
        if (!r.startsWith("ERROR")) backgroundTask = true
        return r
    }

    @Tool("（商店应用）列出 UIA 控件树（类型/名称/AutomationId），用来找要操作的按钮。")
    fun storeDump(@P(name = "depth") depth: Int = 4): String = HiddenDesktop.storeDump(depth)

    @Tool("（商店应用）按 AutomationId 或控件名触发控件（UIAutomation Invoke，不依赖焦点）。可传 stateId 读状态。")
    fun storeInvoke(
        @P(name = "automationId") automationId: String = "",
        @P(name = "name") name: String = "",
        @P(name = "stateId") stateId: String = "",
    ): String = HiddenDesktop.storeInvoke(automationId, name, stateId)

    @Tool("（商店应用）读取状态元素文本，例如计算器的 CalculatorResults。")
    fun storeState(@P(name = "id") id: String): String = HiddenDesktop.storeState(id)

    @Tool("（商店应用）截取商店应用窗口，图像随下一轮发给你。")
    fun storeShot(): String {
        val s = HiddenDesktop.storeShot() ?: return "ERROR: 截图失败（先 storeStart）"
        addImage(currentTurnId(), ImageContent.from(Base64.getEncoder().encodeToString(s.png), "image/png"))
        return "已截取商店应用窗口（${s.width}x${s.height}，${s.png.size / 1024} KB）"
    }

    @Tool("（商店应用）关闭商店应用窗口。")
    fun storeStop(): String {
        backgroundTask = false
        return HiddenDesktop.storeStop()
    }

    @Tool("（商店应用）仅在必须让用户亲自操作时（扫码/验证码/确认）把窗口提到最前；用户完成后立刻 storeHide。默认不要用。")
    fun storeShow(): String = HiddenDesktop.storeShow()

    @Tool("（商店应用）把商店应用窗口压回最底层。")
    fun storeHide(): String = HiddenDesktop.storeHide()

    // ----------------------------------------------------- 前后台切换 / OCR 兜底

    @Tool("（隐藏桌面）仅在必须让用户亲自操作时（扫码/验证码/确认框）把隐藏桌面切到前台；用户完成后立刻 hiddenHide。默认不要用，切前台会整屏占用用户桌面。")
    fun hiddenShow(): String = HiddenDesktop.show()

    @Tool("（隐藏桌面）从「提到前台」切回用户原来的桌面。")
    fun hiddenHide(): String = HiddenDesktop.hide()

    @Tool("（隐藏桌面）OCR 兜底：按屏幕上的文字定位并点击（适合没有 UIA/标准控件的自绘界面）。")
    fun hiddenClickText(@P(name = "text") text: String): String {
        val s = HiddenDesktop.shot() ?: return "ERROR: 隐藏桌面截图失败（先 hiddenStart）"
        val (msg, els) = platform.ocrElements(s.png)
        if (els.isEmpty()) return msg
        val hit = els.firstOrNull { it.name.contains(text, true) } ?: return "OCR 没找到「$text」"
        val cx = hit.x + hit.w / 2
        val cy = hit.y + hit.h / 2
        return "OCR 命中「${hit.name}」($cx,$cy)；" + HiddenDesktop.click(cx, cy)
    }

    @Tool("（隐藏桌面）OCR 兜底：只列出匹配文字的位置，不点击。")
    fun hiddenFindText(@P(name = "text") text: String): String {
        val s = HiddenDesktop.shot() ?: return "ERROR: 隐藏桌面截图失败（先 hiddenStart）"
        val (msg, els) = platform.ocrElements(s.png)
        if (els.isEmpty()) return msg
        val hits = if (text.isBlank()) els else els.filter { it.name.contains(text, true) }
        if (hits.isEmpty()) {
            return "OCR 没找到「$text」。识别到：" + els.take(15).joinToString(" | ") { it.name }
        }
        return hits.take(8).joinToString("\n") {
            "「${it.name}」中心 (${it.x + it.w / 2},${it.y + it.h / 2}) 大小 ${it.w}x${it.h}"
        }
    }

    @Tool("（GUI 模式）把窗口激活到前台。优先用 listWindows 里的完整标题或进程名；返回 ERROR 时不要继续输入。")
    fun activateWindow(@P(name = "title") title: String): String {
        if (!userDesktopAllowed) {
            return "拒绝执行 activateWindow：桌面任务不能用“把窗口拉到前台”的办法，会抢走用户焦点。" +
                "需要目标窗口时用 hiddenStart / hiddenAdopt / hiddenShow（后者仅限用户亲自操作）。"
        }
        invalidateScreen()
        return platform.activate(title)
    }

    @Tool("（GUI 模式）最小化 Aaim 自己的窗口，避免全屏挡住目标应用；操作完用 restoreSelf 恢复。")
    fun minimizeSelf(): String {
        guardForeground("minimizeSelf（为看用户桌面而最小化自己）")?.let { return it }
        invalidateScreen()
        return platform.minimizeUi()
    }

    @Tool("（GUI 模式）恢复 Aaim 自己的窗口。")
    fun restoreSelf(): String {
        invalidateScreen()
        return platform.restoreUi()
    }

    @Tool("（GUI 模式）屏幕分辨率（宽 高）。")
    fun screenSize(): String = platform.size()

    @Tool("（GUI 模式）当前鼠标坐标。")
    fun mousePos(): String = platform.pos()

    @Tool("（GUI 模式）移动鼠标到 (x,y)。")
    fun moveMouse(@P(name = "x") x: Int, @P(name = "y") y: Int): String = platform.move(x, y)

    @Tool("（GUI 模式）双击 (x,y)。")
    fun doubleClick(@P(name = "x") x: Int, @P(name = "y") y: Int): String {
        invalidateScreen()
        return platform.doubleClick(x, y)
    }

    @Tool("（GUI 模式）右键点击 (x,y)。")
    fun rightClick(@P(name = "x") x: Int, @P(name = "y") y: Int): String {
        invalidateScreen()
        return platform.rightClick(x, y)
    }

    @Tool("（GUI 模式）滚动（正数向上，负数向下）。")
    fun scroll(@P(name = "amount") amount: Int): String {
        invalidateScreen()
        return platform.scroll(amount)
    }

    @Tool("粘贴一段文字到当前焦点（走剪贴板，支持中文）。打中文一律用它，不要用 typeText。")
    fun pasteText(@P(name = "text") text: String): String {
        invalidateScreen()
        return platform.paste(text)
    }

    @Tool("读取系统剪贴板。")
    fun clipboardGet(): String = platform.clipboard()

    @Tool("设置系统剪贴板。")
    fun clipboardSet(@P(name = "text") text: String): String = platform.setClipboard(text)

    @Tool("（GUI 模式）在屏幕坐标 (x,y) 点击左键。")
    fun tap(@P(name = "x") x: Int, @P(name = "y") y: Int): String {
        guardForeground("tap（点用户桌面）")?.let { return it }
        invalidateScreen()
        return platform.tap(x, y)
    }

    @Tool("（GUI 模式）输入文字（当前焦点窗口）。")
    fun typeText(@P(name = "text") text: String): String {
        guardForeground("typeText（向前台窗口输入）")?.let { return it }
        invalidateScreen()
        return platform.typeText(text)
    }

    @Tool("（GUI 模式）发送按键组合，例如 'ctrl+s'。")
    fun key(@P(name = "combo") combo: String): String {
        invalidateScreen()
        return platform.key(combo)
    }

    @Tool("启动一个程序或打开 URL/文件（shell 命令 / 路径）。")
    fun launch(@P(name = "cmd") cmd: String): String {
        invalidateScreen()
        return platform.launch(cmd)
    }

    @Tool("打开产物文件。按扩展名/MIME 选择正确软件（PDF/图片/文本/Office/视频/压缩包），自动启动并返回所用程序。" +
        "点击产物时优先调用一次；只有它失败时才再用最多两条命令重试。不要反复打开或修改文件。")
    fun openArtifact(@P(name = "path") path: String): String {
        val f = File(expand(path)).absoluteFile
        if (!f.exists()) return "ERROR: 文件不存在：${f.absolutePath}"
        if (f.isDirectory) {
            return runCatching {
                ProcessBuilder("xdg-open", f.absolutePath).start()
                "opened folder：${f.absolutePath}"
            }.getOrDefault("ERROR: 无法打开目录：${f.absolutePath}")
        }
        val abs = f.absolutePath
        val ext = f.extension.lowercase()
        if (isWindowsHost()) {
            val r = platform.launch("cmd /c start \"\" \"$abs\"")
            return if (r.startsWith("ERROR")) r else "opened：${f.name}（系统默认）"
        }
        if (System.getProperty("os.name").lowercase().contains("mac")) {
            return runCatching {
                ProcessBuilder("open", abs).start()
                "opened：${f.name}（系统默认）"
            }.getOrDefault("ERROR: 无法打开：$abs")
        }
        fun which(name: String): Boolean = runCatching {
            ProcessBuilder("bash", "-lc", "command -v " + name).start().waitFor() == 0
        }.getOrDefault(false)
        val cands = mutableListOf<Pair<String, List<String>>>()
        fun add(label: String, vararg cmd: String) { cands.add(label to cmd.toList()) }
        val textExt = setOf(
            "txt", "md", "markdown", "log", "json", "xml", "yaml", "yml", "toml", "ini", "conf", "cfg",
            "properties", "kt", "kts", "java", "py", "js", "mjs", "ts", "tsx", "jsx", "sh", "bash", "zsh",
            "c", "h", "cc", "cpp", "cxx", "hpp", "cs", "rs", "go", "rb", "php", "sql", "gradle",
            "css", "scss", "less", "vue", "svelte", "dart", "lua", "pl", "r", "swift", "scala", "tex", "rst",
        )
        when {
            ext == "pdf" -> {
                add("Papers", "gtk-launch", "org.gnome.Papers.desktop", abs)
                add("Evince", "evince", abs)
                add("Okular", "okular", abs)
            }
            ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "heic", "heif", "avif", "tif", "tiff") -> {
                add("Loupe", "gtk-launch", "org.gnome.Loupe.desktop", abs)
                add("Eye of GNOME", "eog", abs)
                add("Gwenview", "gwenview", abs)
                add("Feh", "feh", abs)
            }
            ext in setOf("doc", "docx", "odt", "rtf") -> {
                add("LibreOffice Writer", "libreoffice", "--writer", abs)
                add("WPS Writer", "wps", abs)
                add("AbiWord", "abiword", abs)
            }
            ext in setOf("xls", "xlsx", "ods", "csv", "tsv") -> {
                add("LibreOffice Calc", "libreoffice", "--calc", abs)
                add("WPS Spreadsheets", "et", abs)
                add("Gnumeric", "gnumeric", abs)
            }
            ext in setOf("ppt", "pptx", "odp") -> {
                add("LibreOffice Impress", "libreoffice", "--impress", abs)
                add("WPS Presentation", "wpp", abs)
            }
            ext in setOf("mp4", "mkv", "webm", "avi", "mov", "flv", "wmv", "mp3", "wav", "flac", "m4a", "ogg", "opus") -> {
                add("VLC", "vlc", abs)
                add("mpv", "mpv", abs)
            }
            ext in setOf("zip", "tar", "gz", "bz2", "xz", "7z", "rar", "zst") -> {
                add("File Roller", "file-roller", abs)
                add("Ark", "ark", abs)
            }
            ext in setOf("html", "htm") -> {
                add("系统默认浏览器", "xdg-open", abs)
                add("Firefox", "firefox", abs)
                add("Chromium", "chromium", abs)
                add("Edge", "microsoft-edge", abs)
            }
            ext in textExt -> {
                add("Text Editor", "gtk-launch", "org.gnome.TextEditor.desktop", abs)
                add("gedit", "gedit", abs)
                add("Kate", "kate", abs)
                add("VS Code", "code", abs)
            }
        }
        add("系统默认", "xdg-open", abs)
        for ((label, cmd) in cands) {
            val exe = cmd.firstOrNull() ?: continue
            if (exe == "gtk-launch") {
                val desktop = cmd.getOrNull(1).orEmpty()
                if (!File("/usr/share/applications/$desktop").isFile || !which("gtk-launch")) continue
            } else if (!which(exe)) continue
            val ok = runCatching { ProcessBuilder(cmd).start(); true }.getOrDefault(false)
            if (ok) return "opened：${f.name}（$label）\n程序：${cmd.joinToString(" ")}"
        }
        return "ERROR: 没找到能打开 ${f.name} 的软件；用 sh 检查 `file` / `xdg-mime` 后最多再试两次。"
    }

    private fun expand(path: String): String =
        if (path.startsWith("~")) System.getProperty("user.home") + path.drop(1) else path

    /**
     * 执行期守卫：schema 里已经没有这些工具了，但模型仍可能凭上下文里的历史
     * 调用名字。与其让它"调用了但没反应"，不如直接告诉它平台不支持。
     *
     * @return null 表示可以执行；否则是要回给模型的错误文本。
     */
    fun availabilityError(toolName: String): String? {
        if (toolName !in WINDOWS_ONLY_TOOLS) return null
        if (isWindowsHost()) return null
        return "ERROR: `" + toolName + "` 只在 Windows 上可用，当前系统是 " +
            platform.name + "。请改用 `sh` / 文件工具，或 Linux 的 " +
            "`readScreen` / `clickElement` / `screenshotOcr`。"
    }

}


/**
 * 这些工具的实现依赖 Windows（隐藏桌面 / UWP 商店 / UIAutomation）。
 * Linux 上调用只会返回 "只支持 Windows"，所以干脆不给模型看。
 */


/** Linux 虚拟屏运行时探测：缺 GNOME/AT-SPI/Python 时自动回退旧版真实桌面工具。 */
object LinuxDesk {
    @Volatile var failed: Boolean = false

    val ready: Boolean by lazy {
        val cmds = listOf("gnome-shell", "gdbus", "dconf", "gsettings", "dbus-daemon", "python3")
        val path = System.getenv("PATH").orEmpty()
        val commands = cmds.all { c -> path.split(File.pathSeparator).any { File(it, c).canExecute() } }
        if (!commands) return@lazy false
        runCatching {
            val p = ProcessBuilder(
                "python3", "-c",
                "import sys; raise SystemExit(0 if sys.version_info >= (3, 11) else 1)",
            ).redirectErrorStream(true).start()
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
        }.getOrDefault(false)
    }
}

/**
 * 旧版 Linux 真实桌面工具。装了虚拟屏插件时默认隐藏，避免模型去抢用户焦点。
 * 用户把 linux_virtual_desktop 关掉，或插件不可用时，这些工具自动回来。
 */
private val LEGACY_LINUX_GUI_TOOLS: Set<String> = setOf(
    "listWindows", "activeWindow", "activateWindow", "launch",
    "readScreen", "readAllA11y", "look", "screenshot", "screenshotOcr",
    "clickElement", "tap", "doubleClick", "rightClick",
    "moveMouse", "mousePos", "screenSize",
    "typeText", "pasteText", "key", "scroll",
    "minimizeSelf", "restoreSelf", "allowUserDesktop",
)

private val WINDOWS_ONLY_TOOLS: Set<String> = setOf(
    "hiddenStart", "hiddenFallback", "hiddenRestart", "hiddenRestartApp", "hiddenBringToFront",
    "hiddenShot", "hiddenClick", "hiddenDoubleClick", "hiddenType", "hiddenKey",
    "hiddenDump", "hiddenMenu", "hiddenInvoke", "hiddenAdopt", "hiddenFileDialog",
    "hiddenFindText", "hiddenClickText", "hiddenWindows",
    "hiddenStop", "hiddenShow", "hiddenHide",
    "storeStart", "storeDump", "storeInvoke", "storeState", "storeShot",
    "storeStop", "storeShow", "storeHide",
    "allowUserDesktop",
)
