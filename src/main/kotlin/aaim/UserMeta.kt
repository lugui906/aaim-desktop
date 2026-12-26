package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.net.InetAddress
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 自动注入给 Agent / Chat 的用户与本机元数据。
 *
 * 这里只收集对回答有帮助、且用户明确要求发送的内容：系统/桌面/语言/时区、
 * 当前模型账户（不含 Key）、屏幕与机器规模。DeepSeek 等外部侧如果提供了
 * 用户元数据，可写到 ~/.aaim/user_meta.json（对象），会和本机信息合并。
 */
object UserMeta {
    private fun osPretty(): String = runCatching {
        File("/etc/os-release").readLines().firstOrNull { it.startsWith("PRETTY_NAME=") }
            ?.substringAfter('=')?.trim()?.trim('"')
    }.getOrNull().orEmpty()

    private fun screenSize(): String = runCatching {
        val d = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode
        "${d.width}x${d.height}"
    }.getOrNull().orEmpty()

    private var extraMtime = Long.MIN_VALUE
    private var extraCache: Map<String, String> = emptyMap()

    private fun extra(): Map<String, String> {
        val f = File(System.getProperty("user.home"), ".aaim/user_meta.json")
        val mtime = if (f.isFile) f.lastModified() else 0L
        if (mtime == extraMtime) return extraCache
        extraCache = runCatching {
            if (!f.isFile) return emptyMap()
            val o = kotlinx.serialization.json.Json.parseToJsonElement(f.readText()) as? kotlinx.serialization.json.JsonObject
                ?: return emptyMap()
            o.entries.mapNotNull { (k, v) ->
                (v as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.let { k to it }
            }.toMap()
        }.getOrDefault(emptyMap())
        extraMtime = mtime
        return extraCache
    }

    /**
     * 系统/桌面/主机信息在一轮对话里不会变，但旧实现每次模型请求都会
     * 读 /etc/os-release、初始化 AWT 屏幕、做一次主机名解析。首次解析或
     * AWT 初始化可能卡住几秒；现在只算一次。
     */
    private val staticPairs: LinkedHashMap<String, String> by lazy {
        LinkedHashMap<String, String>().apply {
            put("系统", listOf(
                System.getProperty("os.name").orEmpty(),
                System.getProperty("os.version").orEmpty(),
                System.getProperty("os.arch").orEmpty(),
            ).filter { it.isNotBlank() }.joinToString(" "))
            osPretty().takeIf { it.isNotBlank() }?.let { put("发行版", it) }
            put("用户", System.getProperty("user.name").orEmpty())
            put("主目录", System.getProperty("user.home").orEmpty())
            put("Shell", System.getenv("SHELL").orEmpty())
            put("语言", System.getenv("LANG").orEmpty())
            put("桌面", System.getenv("XDG_CURRENT_DESKTOP").orEmpty())
            put("会话类型", System.getenv("XDG_SESSION_TYPE").orEmpty())
            put("主机名", runCatching { InetAddress.getLocalHost().hostName }
                .getOrDefault(System.getenv("HOSTNAME").orEmpty()))
            put("CPU 核心", Runtime.getRuntime().availableProcessors().toString())
            put("JVM 最大内存", (Runtime.getRuntime().maxMemory() / 1024 / 1024).toString() + " MB")
            screenSize().takeIf { it.isNotBlank() }?.let { put("屏幕", it) }
        }
    }

    fun block(cfg: Config? = null): String {
        val pairs = LinkedHashMap<String, String>()
        pairs["当前日期"] = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        pairs.putAll(staticPairs)
        if (cfg != null) {
            cfg.model.takeIf { it.isNotBlank() }?.let { pairs["当前模型"] = it }
            cfg.provider.takeIf { it.isNotBlank() }?.let { pairs["厂商"] = it }
            cfg.baseUrl.takeIf { it.isNotBlank() }?.let { pairs["接口"] = it }
            cfg.thinkLevel.takeIf { it.isNotBlank() }?.let { pairs["思考强度"] = it }
            val ctx = Providers.contextWindow(cfg.model, cfg.provider)
            if (ctx > 0) pairs["模型上下文窗口"] = "$ctx token"
            if (cfg.maxTokens > 0) pairs["最大输出"] = "${cfg.maxTokens} token"
        }
        // 外部/DeepSeek 侧提供的元数据优先采用，允许覆盖同名项。
        extra().forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) pairs[k] = v }
        return buildString {
            append("\n# 用户与本机元数据（自动注入，不是用户本轮新要求）\n")
            pairs.forEach { (k, v) -> if (v.isNotBlank()) append("- ").append(k).append("：").append(v).append('\n') }
            append("- 这些信息用于选择正确的路径、命令和界面；不要主动复述给用户。\n")
        }
    }
}
