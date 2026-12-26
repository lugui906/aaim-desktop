package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 统一的运行日志：JSONL 追加到 ~/.aaim/aaim.log。
 *
 * 为什么要它：出问题时（接口报错、命令卡住、工具没返回）光看界面上的
 * "错误: Load failed" 什么都查不出来。这里把模型调用、工具执行、异常
 * 逐条落盘，界面的「设置 → 日志」能直接看到最近若干条。
 *
 * 单行 JSON，超 2MB 自动切到 aaim.log.1，不会无限长。
 */
object AimLog {

    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val KEEP = 400          // 内存里保留最近多少条
    private val file = File(System.getProperty("user.home"), ".aaim/aaim.log")
    private val lock = Any()
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
    private val json = Json { encodeDefaults = true }
    private val recent = ArrayDeque<String>()

    fun info(event: String, vararg kv: Pair<String, Any?>) = write("INFO", event, kv)
    fun warn(event: String, vararg kv: Pair<String, Any?>) = write("WARN", event, kv)
    fun error(event: String, vararg kv: Pair<String, Any?>) = write("ERROR", event, kv)

    private fun write(level: String, event: String, kv: Array<out Pair<String, Any?>>) {
        val line = runCatching {
            buildJsonObject {
                put("t", fmt.format(Date()))
                put("ts", System.currentTimeMillis())
                put("level", level)
                put("event", event)
                kv.forEach { (k, v) ->
                    when (v) {
                        null -> put(k, JsonNull)
                        is Int -> put(k, v)
                        is Long -> put(k, v)
                        is Boolean -> put(k, v)
                        is Number -> put(k, v.toDouble())
                        else -> put(k, clip(v.toString()))
                    }
                }
            }.toString()
        }.getOrNull() ?: return

        synchronized(lock) {
            recent.addLast(line)
            while (recent.size > KEEP) recent.removeFirst()
            runCatching {
                file.parentFile?.mkdirs()
                if (file.isFile && file.length() > MAX_BYTES) {
                    val bak = File(file.parentFile, "aaim.log.1")
                    bak.delete()
                    file.renameTo(bak)
                }
                file.appendText(line + "\n")
            }
        }
    }

    /** 单条字段最长 800 字：日志是给人看线索的，不是存全文。 */
    private fun clip(s: String): String {
        val one = s.replace("\n", "⏎").replace("\r", "")
        return if (one.length > 800) one.take(800) + "…" else one
    }

    /** 最近 n 条（新的在后）。 */
    fun tail(n: Int = 200): List<String> = synchronized(lock) {
        recent.toList().takeLast(n.coerceIn(1, KEEP))
    }

    fun readFromFile(n: Int = 200): List<String> = runCatching {
        if (!file.isFile) return emptyList()
        file.readLines().filter { it.isNotBlank() }.takeLast(n)
    }.getOrElse { emptyList() }

    fun clear(): Boolean = synchronized(lock) {
        recent.clear()
        runCatching { file.writeText("") }.isSuccess
    }

    fun path(): String = file.absolutePath
}
