package aaim

import kotlinx.serialization.json.*
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 常驻 AT-SPI 助手：pyatspi 只初始化一次，之后通过 JSON 行收发。
 * 省掉每次调用都启动 Python 进程的开销，也让 AT-SPI 连接保持热状态。
 */
object AtspiDaemon {

    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private var script: File? = null
    private val lines = LinkedBlockingQueue<String>()

    @Synchronized
    private fun start(): Boolean {
        if (proc?.isAlive == true && writer != null) return true
        stop()
        val res = runCatching {
            AtspiDaemon::class.java.classLoader.getResourceAsStream("linux/atspi_daemon.py")
        }.getOrNull() ?: return false
        val f = File.createTempFile("aaim-atspid", ".py")
        f.writeBytes(res.use { it.readBytes() })
        script = f
        return runCatching {
            val p = ProcessBuilder("python3", f.absolutePath).redirectErrorStream(false).start()
            proc = p
            writer = p.outputStream.bufferedWriter()
            lines.clear()
            Thread {
                runCatching { p.inputStream.bufferedReader().forEachLine { lines.put(it) } }
            }.apply { isDaemon = true }.start()
            true
        }.getOrDefault(false)
    }

    @Synchronized
    fun call(cmd: String, vararg args: Pair<String, JsonElement>, timeoutMs: Long = 4_500): JsonObject? {
        if (!start()) return null
        val w = writer ?: return null
        val req = buildJsonObject {
            put("cmd", cmd)
            args.forEach { (k, v) -> put(k, v) }
        }
        return try {
            w.write(req.toString())
            w.newLine()
            w.flush()
            val line = lines.poll(timeoutMs, TimeUnit.MILLISECONDS)
            if (line == null) {
                stop()
                null
            } else {
                runCatching { Json.parseToJsonElement(line) as JsonObject }.getOrNull()
            }
        } catch (t: Throwable) {
            stop()
            null
        }
    }

    /** 读取某个 AT-SPI 应用索引的控件树；失败返回 null。 */
    fun tree(index: Int, ox: Int = 0, oy: Int = 0): Pair<String, List<ScreenElement>>? {
        val res = call(
            "tree",
            "index" to JsonPrimitive(index),
            "x" to JsonPrimitive(ox),
            "y" to JsonPrimitive(oy),
        ) ?: return null
        if (res["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
        val tree = res["tree"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val elems = parseElementBlock(res["elems"]?.jsonPrimitive?.contentOrNull.orEmpty())
        if (!tree.contains(Regex("""\[e\d+\]""")) || elems.isEmpty()) return null
        return tree to elems
    }

    /** 触发某个 ref 的 AT-SPI action；失败/无 action 返回 null。 */
    fun action(ref: String): String? {
        val res = call("action", "ref" to JsonPrimitive(ref)) ?: return null
        if (res["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
        return res["action"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }

    @Synchronized
    fun stop() {
        runCatching { writer?.close() }
        writer = null
        runCatching { proc?.destroyForcibly() }
        proc = null
        script?.delete()
        script = null
    }
}
