package aaim

import kotlinx.serialization.json.*
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Windows 常驻 UIA 助手：一个 PowerShell 进程长期运行，UIAutomation 只加载一次。
 * 通过 JSON 行收发，避免每个动作都起一个 PowerShell（200–500ms）。
 */
object WinHelper {

    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private var script: File? = null
    private val lines = LinkedBlockingQueue<String>()
    private val lastErr = StringBuilder()
    @Volatile var lastTreeError = ""
    @Volatile private var nextStartTry = 0L

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    @Synchronized
    private fun start(): Boolean {
        if (!isWindows()) return false
        if (proc?.isAlive == true && writer != null) return true
        if (System.currentTimeMillis() < nextStartTry) return false
        stop()
        val res = runCatching {
            WinHelper::class.java.classLoader.getResourceAsStream("win/helper.ps1")
        }.getOrNull() ?: return false
        synchronized(lastErr) { lastErr.setLength(0) }
        val f = File.createTempFile("aaim-helper", ".ps1")
        val bytes = res.use { it.readBytes() }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        f.writeBytes(if (bytes.size >= 3 && bytes[0] == bom[0] && bytes[1] == bom[1] && bytes[2] == bom[2]) bytes else bom + bytes)
        script = f
        val ok = runCatching {
            val p = ProcessBuilder(
                "powershell", "-NoProfile", "-STA", "-WindowStyle", "Hidden",
                "-ExecutionPolicy", "Bypass", "-File", f.absolutePath,
            ).redirectErrorStream(false).start()
            proc = p
            writer = p.outputStream.bufferedWriter()
            lines.clear()
            Thread {
                runCatching { p.inputStream.bufferedReader().forEachLine { lines.put(it) } }
            }.apply { isDaemon = true }.start()
            Thread {
                runCatching {
                    p.errorStream.bufferedReader().forEachLine {
                        synchronized(lastErr) {
                            lastErr.appendLine(it)
                            if (lastErr.length > 4000) lastErr.delete(0, lastErr.length - 4000)
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
            // 等到真正的 ping JSON，忽略 PowerShell 可能打到 stdout 的警告行
            val req = buildJsonObject { put("cmd", "ping") }
            writer?.write(req.toString()); writer?.newLine(); writer?.flush()
            val ping = nextJson(12_000)
            ping?.get("ok")?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
        if (!ok) {
            val why = synchronized(lastErr) { lastErr.toString().trim().takeLast(1500) }
            System.err.println("[aaim] win helper start failed: ${why.ifBlank { "no stderr / ping timeout" }}")
            nextStartTry = System.currentTimeMillis() + 20_000
            stop()
        } else {
            nextStartTry = 0L
        }
        return ok
    }

    /** 启动时后台预热，别让第一次 readScreen 付 PowerShell/UIAutomation 的启动成本。 */
    fun warmUp() {
        runCatching { start() }
    }

    /** 只取下一条合法 JSON；PowerShell 的 warning/空行直接丢掉。 */
    private fun nextJson(timeoutMs: Long): JsonObject? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) return null
            val line = lines.poll(remain, TimeUnit.MILLISECONDS) ?: return null
            val clean = line.trim().removePrefix("\uFEFF")
            val obj = runCatching { Json.parseToJsonElement(clean) as? JsonObject }.getOrNull()
            if (obj != null) return obj
        }
    }

    @Synchronized
    fun call(
        cmd: String,
        vararg args: Pair<String, JsonElement>,
        timeoutMs: Long = 6_000,
    ): JsonObject? {
        if (!start()) return null
        val w = writer ?: return null
        val req = buildJsonObject {
            put("cmd", cmd)
            args.forEach { (k, v) -> put(k, v) }
        }
        return try {
            w.write(req.toString()); w.newLine(); w.flush()
            val res = nextJson(timeoutMs)
            if (res == null) {
                // 助手卡住（多半是某个 UIA 属性调用阻塞）：短时间别再重拉起。
                System.err.println("[aaim] win helper timeout: $cmd (${timeoutMs}ms)")
                nextStartTry = System.currentTimeMillis() + 30_000
                stop()
            }
            res
        } catch (t: Throwable) {
            stop(); null
        }
    }

    fun text(cmd: String, vararg args: Pair<String, JsonElement>): String? {
        val res = call(cmd, *args) ?: return null
        if (res["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
        return res["text"]?.jsonPrimitive?.contentOrNull
    }

    fun ok(cmd: String, vararg args: Pair<String, JsonElement>): Boolean {
        val res = call(cmd, *args) ?: return false
        return res["ok"]?.jsonPrimitive?.booleanOrNull == true
    }

    fun tree(): Pair<String, List<ScreenElement>>? {
        val res = call("tree", timeoutMs = 6_000)
        if (res == null) {
            lastTreeError = "helper 启动失败或 tree 超时"
            return null
        }
        if (res["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            lastTreeError = res["error"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { "helper 返回 ok=false" }
            System.err.println("[aaim] win helper tree failed: $lastTreeError")
            return null
        }
        val tree = res["tree"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val elems = parseElementBlock(res["elems"]?.jsonPrimitive?.contentOrNull.orEmpty())
        if (tree.isBlank() || elems.isEmpty()) {
            val head = tree.lineSequence().firstOrNull().orEmpty().take(120)
            lastTreeError = "tree 为空（$head）"
            return null
        }
        lastTreeError = ""
        return tree to elems
    }

    fun invoke(ref: String): String? {
        val res = call("invoke", "ref" to JsonPrimitive(ref)) ?: return null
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
