package aaim

import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ChatMessage
import dev.langchain4j.data.message.ImageContent
import dev.langchain4j.data.message.SystemMessage
import dev.langchain4j.data.message.TextContent
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.data.message.UserMessage
import dev.langchain4j.model.chat.request.ChatRequest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * 请求留痕：把每一次真正发给模型的请求文本写成 JSONL。
 *
 * 用途是排查「上下文压缩看着很好，但账单/输入 token 很高」——只有把实际发出去的
 * messages 和工具 schema 完整落盘，才能确认是否有重复发送、历史思考回灌、工具
 * 结果重复等问题。
 *
 * 文件：~/.aaim/request-log/requests-yyyyMMdd.jsonl，一行一条，按天分文件。
 * 开关：config.json 的 `req_log`（默认 true）。图片 base64 不写全文，只记大小，
 * 否则一条带截图的请求就能把日志撑到几十 MB。
 */
object RequestLog {
    private val seq = AtomicLong(0)
    @Volatile private var rotated = false
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val json = Json { ignoreUnknownKeys = true }

    private fun enabled(): Boolean =
        Config.load().root["req_log"]?.jsonPrimitive?.booleanOrNull ?: true

    private fun file(): File {
        val dir = File(System.getProperty("user.home"), ".aaim/request-log").apply { mkdirs() }
        // 每次启动清理 7 天前的请求留痕，避免长任务+多天累积把磁盘撑满。
        if (!rotated) {
            rotated = true
            runCatching {
                val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                dir.listFiles { f ->
                    f.isFile && f.name.startsWith("requests-") && f.name.endsWith(".jsonl") && f.lastModified() < cutoff
                }?.forEach { runCatching { it.delete() } }
            }
        }
        return File(dir, "requests-${dayFmt.format(Date())}.jsonl")
    }

    /** 把一个消息转成可复查的结构；图片只记 mime 与 base64 长度。 */
    private fun messageJson(m: ChatMessage): JsonObject = buildJsonObject {
        when (m) {
            is SystemMessage -> {
                put("role", "system")
                put("text", m.text())
            }
            is UserMessage -> {
                put("role", "user")
                val texts = m.contents().filterIsInstance<TextContent>().joinToString("\n") { it.text() }
                put("text", texts)
                val imgs = m.contents().filterIsInstance<ImageContent>().map { img ->
                    buildJsonObject {
                        put("type", "image")
                        put("mime", img.image().mimeType() ?: "")
                        put("base64_chars", (img.image().base64Data()?.length ?: 0))
                    }
                }
                if (imgs.isNotEmpty()) put("images", JsonArray(imgs))
            }
            is AiMessage -> {
                put("role", "assistant")
                put("text", m.text().orEmpty())
                m.thinking()?.takeIf { it.isNotBlank() }?.let { put("thinking", it) }
                val calls = m.toolExecutionRequests().orEmpty().map { c ->
                    buildJsonObject {
                        put("id", c.id())
                        put("name", c.name())
                        put("arguments", c.arguments().orEmpty())
                    }
                }
                if (calls.isNotEmpty()) put("tool_calls", JsonArray(calls))
            }
            is ToolExecutionResultMessage -> {
                put("role", "tool")
                put("id", m.id())
                put("name", m.toolName())
                put("text", m.text())
            }
            else -> {
                put("role", m.type().name)
                put("text", m.toString())
            }
        }
    }

    /** 递归把 data:image base64 换成长度占位，避免日志被图片撑爆。 */
    private fun sanitize(e: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement =
        when (e) {
            is JsonObject -> JsonObject(e.mapValues { (k, v) ->
                if (k == "image_url" && v is kotlinx.serialization.json.JsonPrimitive &&
                    v.content.startsWith("data:")) {
                    val at = v.content.indexOf(";base64,")
                    if (at >= 0) kotlinx.serialization.json.JsonPrimitive(
                        v.content.take(at) + ";base64,<" + (v.content.length - at - 8) + " chars>"
                    ) else kotlinx.serialization.json.JsonPrimitive("data:<image>")
                } else sanitize(v)
            })
            is JsonArray -> JsonArray(e.map(::sanitize))
            else -> e
        }

    /** 记录不走 ChatRequest 的裸 HTTP 请求（BetterChat /responses 等）。 */
    fun logRaw(tag: String, body: JsonObject, sid: String = "", model: String = "") {
        if (!runCatching { enabled() }.getOrDefault(true)) return
        runCatching {
            val obj = buildJsonObject {
                put("seq", seq.incrementAndGet())
                put("ts", timeFmt.format(Date()))
                put("sid", sid)
                put("tag", tag)
                put("model", model)
                put("body", sanitize(body))
            }
            file().appendText(obj.toString() + "\n")
        }
    }

    /**
     * 记录一条请求。 [tag] 标明调用来源：agent / stream / summary / subagent / complete 等。
     */
    fun log(req: ChatRequest, sid: String, model: String, tag: String) {
        if (!runCatching { enabled() }.getOrDefault(true)) return
        runCatching {
            val messages = req.messages()
            val specs = req.toolSpecifications().orEmpty()
            val obj = buildJsonObject {
                put("seq", seq.incrementAndGet())
                put("ts", timeFmt.format(Date()))
                put("sid", sid)
                put("tag", tag)
                put("model", model)
                put("messages", JsonArray(messages.map(::messageJson)))
                put("tools", JsonArray(specs.map { s ->
                    runCatching {
                        Json.parseToJsonElement(s.toJson())
                    }.getOrDefault(buildJsonObject {
                        put("name", s.name())
                        put("description", s.description())
                    })
                }))
                // 文本字符数（不含图片 base64）：用来和厂商返回的 input token 对比。
                var chars = 0
                messages.forEach { m ->
                    chars += when (m) {
                        is SystemMessage -> m.text().length
                        is UserMessage -> m.contents().filterIsInstance<TextContent>().sumOf { it.text().length }
                        is AiMessage -> (m.text()?.length ?: 0) + (m.thinking()?.length ?: 0) +
                            m.toolExecutionRequests().orEmpty().sumOf { (it.arguments() ?: "").length }
                        is ToolExecutionResultMessage -> m.text().length
                        else -> m.toString().length
                    }
                }
                chars += specs.sumOf { it.name().length + it.description().length }
                put("text_chars", chars)
                put("message_count", messages.size)
                put("tool_count", specs.size)
            }
            file().appendText(obj.toString() + "\n")
        }
    }
}
