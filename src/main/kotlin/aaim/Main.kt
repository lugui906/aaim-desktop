package aaim

import io.ktor.server.engine.embeddedServer
import io.ktor.server.cio.CIO
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Desktop
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL

/**
 * Aaim — 跨平台桌面 agent（内核来自 Android 版 ChinAI3 的 Agent 循环）.
 *
 * Windows / Linux 共用同一个内核与同一个 Web GUI；屏幕控制按平台实现。
 */
fun main(args: Array<String>) {
    val port = System.getenv("AAIM_PORT")?.toIntOrNull() ?: 8731
    val cfg = Config.load()
    println("Aaim  http://127.0.0.1:$port   (config ${cfg.path})")

    if (args.firstOrNull() == "--doctor") {
        println(Platform.detect().describe())
        kotlin.system.exitProcess(0)
    }

    // 诊断：把当前的系统提示词原样打出来，用来核对设置有没有真的生效。
    // （思考强度这类参数光看代码看不出差别，必须看到最终提示词。）
    if (args.firstOrNull() == "--prompt") {
        println(Agent(cfg).systemPromptForDebug())
        kotlin.system.exitProcess(0)
    }

    if (args.firstOrNull() == "--selftest") {
        val platform = Platform.detect()
        val tools = Tools(cfg, platform)
        println("platform=${platform.name}")
        println("screen=${platform.activeWindow().take(120)}")
        val declared = tools.javaClass.declaredMethods
            .count { it.isAnnotationPresent(dev.langchain4j.agent.tool.Tool::class.java) }
        // declared = 源码里 @Tool 的总数；available = 实际下发给模型的（按平台过滤后）。
        // 两者的差就是被平台挡掉的隐藏桌面 / 商店应用那一套。
        println("tools=$declared")
        // 固定开销：系统提示 + 工具 schema。这两块每一轮请求都要重发，
        // 是"一句话也吃一万多 token"的来源，所以直接在自检里报出来。
        val specs = tools.availableSpecs()
        val sys = Agent(cfg).systemPromptForDebug()
        val sysTok = ContextCompress.countText(sys)
        val specTok = ContextCompress.countText(
            specs.joinToString("\n") { it.name() + it.description() + (it.parameters()?.toString() ?: "") },
        )
        println("tools_available=${specs.size}")
        println("system_prompt_chars=${sys.length} tokens=$sysTok")
        println("tool_specs=${specs.size} tokens=$specTok")
        println("fixed_overhead_tokens=${sysTok + specTok}")
        kotlin.system.exitProcess(0)
    }

    // 常驻服务管理（systemd 用户服务）：要在单实例检查之前处理——
    // 安装/接管时本来就有一个旧实例在跑。
    when (args.firstOrNull()) {
        "--install-service", "--service-handoff" -> {
            println(UserService.handoff())
            kotlin.system.exitProcess(0)
        }
        "--uninstall-service" -> {
            println(UserService.uninstall())
            kotlin.system.exitProcess(0)
        }
        "--service-status" -> {
            println(UserService.status())
            kotlin.system.exitProcess(0)
        }
    }

    // 单实例：已有 Aaim 在跑时不要再起第二个 JVM。
    // 第二个实例会和主实例抢 8731，日志里只剩 BindException，界面就会显示“连不上”。
    if (aaimRunning(port)) {
        println("Aaim 已在运行：http://127.0.0.1:$port")
        if (args.firstOrNull() != "--no-browser") openUi(port)
        return
    }

    if (System.getProperty("os.name").lowercase().contains("win")) {
        // 预热常驻 UIA 助手，第一次读屏不用再等 PowerShell/UIAutomation 初始化。
        Thread { WinHelper.warmUp() }.apply { isDaemon = true }.start()
    }

    if (args.firstOrNull() != "--no-browser") {
        Thread {
            Thread.sleep(700)
            openUi(port)
        }.apply { isDaemon = true }.start()
    }

    val store = Store()
    // Linux 安装包自带 deskwright 虚拟屏插件；用户装过就不覆盖。
    if (!System.getProperty("os.name").lowercase().contains("win")) {
        runCatching { Plugins.ensureBundled() }
    }
    runCatching { Resources.ensureBundled() }
    // 上次异常退出（断电/崩溃/被杀进程）时，正在生成的回合只存在于草稿里；
    // 启动先把草稿并回 history.json，避免用户看到"刚才聊的内容整段消失"。
    runCatching { store.recoverDrafts() }.onSuccess { n ->
        if (n > 0) AimLog.info("history.recover", "drafts" to n)
    }.onFailure { AimLog.error("history.recover.fail", "err" to it.message) }
    // 对话操作（概要/发消息/新建对话）与自动化共享同一个 Store
    runCatching { Conversations.start(store) }.onFailure { AimLog.error("conversations.start", "err" to it.message) }
    // 常驻自动化执行器 + 心跳巡检（不依赖浏览器窗口）；先注入 store，Scheduler 首轮 tick 才能走后端执行
    runCatching { Automation.start(store) }.onFailure { AimLog.error("automation.start", "err" to it.message) }
    // OpenClaw 风格心跳：首次安装创建 disabled 的「心跳巡检」自动化任务（并迁移旧 HEARTBEAT.md / heartbeat.json）
    runCatching { Heartbeat.ensureJob(store) }.onFailure { AimLog.error("heartbeat.ensure", "err" to it.message) }
    Scheduler.start(store, Platform.detect())
    // 消息通道（Telegram 长轮询 / Webhook 投递）
    runCatching { Channels.start() }.onFailure { AimLog.error("channels.start", "err" to it.message) }
    // MCP 服务器在后台预热连接，别让第一次对话等子进程启动
    Thread {
        runCatching { Thread.sleep(1500) }
        runCatching { Mcp.reload() }
    }.apply { isDaemon = true }.start()
    UpdateChecker.start()

    // 输入 daemon 只对 Linux 有意义
    if (!System.getProperty("os.name").lowercase().contains("win")) {
        Thread {
            runCatching { if (Tine.available()) Tine.ensureDaemon() }
        }.apply { isDaemon = true }.start()
    }

    Lan.start { Config.load().root["lan_password"]?.jsonPrimitive?.contentOrNull.orEmpty() }

    try {
        embeddedServer(CIO, port = port, host = "127.0.0.1") {
            module(Agent(cfg), store)
        }.start(wait = true)
    } catch (e: Throwable) {
        System.err.println("[aaim] 启动失败：${e.message ?: e.javaClass.simpleName}")
        System.err.println("[aaim] 如果是端口占用，请先关闭已有 Aaim 或换 AAIM_PORT。")
    }
};

/** 端口上是否已经有一个健康的 Aaim。用于单实例启动检查。 */
private fun aaimRunning(port: Int): Boolean {
    var conn: HttpURLConnection? = null
    return try {
        conn = (URL("http://127.0.0.1:" + port + "/health").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 800
            readTimeout = 800
            requestMethod = "GET"
        }
        conn.responseCode == 200 && conn.inputStream.bufferedReader().use { it.readText() }.trim() == "ok"
    } catch (_: Exception) {
        false
    } finally {
        runCatching { conn?.disconnect() }
    }
}

/** 打开界面：Windows 优先用 Edge/Chrome 的 app 模式（无地址栏），其余用默认浏览器。 */
private fun openUi(port: Int) {
    val url = "http://127.0.0.1:$port/"
    // Edge/Chrome 启动比 Ktor 绑定端口快；不等健康检查就打开会先看到“无法连接”，
    // 过一会儿刷新才好。这里先等 /health 返回 200，再开窗口。
    if (!waitForServer(port, 30_000)) {
        System.err.println("[aaim] server did not become ready in 30s; opening UI anyway")
    }
    if (System.getProperty("os.name").lowercase().contains("win")) {
        val candidates = listOf(
            System.getenv("ProgramFiles(x86)") + "\\Microsoft\\Edge\\Application\\msedge.exe",
            System.getenv("ProgramFiles") + "\\Microsoft\\Edge\\Application\\msedge.exe",
            System.getenv("ProgramFiles") + "\\Google\\Chrome\\Application\\chrome.exe",
            System.getenv("ProgramFiles(x86)") + "\\Google\\Chrome\\Application\\chrome.exe",
        )
        for (c in candidates) {
            if (c.isNotBlank() && java.io.File(c).isFile) {
                runCatching {
                    ProcessBuilder(c, "--app=$url", "--window-size=1320,860").start()
                    // 等窗口出来后把 Windows 标题栏改成和界面一致的浅色
                    Thread {
                        Thread.sleep(1600)
                        repeat(5) {
                            runWinScript("win/titlebar.ps1", "Aaim")
                            Thread.sleep(800)
                        }
                    }.apply { isDaemon = true }.start()
                    return
                }
            }
        }
    }
    runCatching {
        if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI(url))
    }
};

/** 启动早期轮询本机 /health，避免 UI 窗口先于服务端打开。 */
private fun waitForServer(port: Int, timeoutMs: Long): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://127.0.0.1:$port/health").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 500
                readTimeout = 500
                requestMethod = "GET"
            }
            if (conn.responseCode == 200) return true
        } catch (_: Exception) {
            // 端口还没监听：继续等
        } finally {
            runCatching { conn?.disconnect() }
        }
        runCatching { Thread.sleep(200) }
    }
    return false
}

/** 运行打包在 jar 里的 PowerShell 脚本（Windows 专用）。 */
private fun runWinScript(resource: String, vararg args: String) {
    runCatching {
        val bytes = object {}.javaClass.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: return
        val f = java.io.File.createTempFile("aaim-", ".ps1")
        f.writeBytes(bytes)
        val cmd = mutableListOf(
            "powershell", "-NoProfile", "-NonInteractive", "-STA", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
            "-File", f.absolutePath,
        )
        cmd.addAll(args)
        ProcessBuilder(cmd).redirectErrorStream(true).start()
        f.deleteOnExit()
    }
}
