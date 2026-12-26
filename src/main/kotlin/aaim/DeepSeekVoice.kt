package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * DeepSeek 官方语音接口：
 *  - ASR: POST /v1/tools/asr（multipart，WAV/Ogg Opus）
 *  - TTS: POST /v1/tools/tts（整段返回 WAV）
 *
 * 只在使用 DeepSeek 接口时启用；其它厂商返回 null，让原有本地识别兜底。
 */
object DeepSeekVoice {
    private fun base(cfg: Config): String {
        var b = (cfg.webApiBase.ifBlank { cfg.baseUrl }).trim().trimEnd('/')
        if (b.endsWith("/v1")) b = b.dropLast(3)
        return b
    }

    private fun key(cfg: Config): String = cfg.webApiKey.ifBlank { cfg.apiKey }.trim()

    fun available(cfg: Config): Boolean {
        if (key(cfg).isBlank()) return false
        return cfg.provider.contains("deepseek", true) || base(cfg).contains("deepseek", true)
    }

    /** 返回 (文本, 错误)；null 表示当前不是 DeepSeek，不应尝试。 */
    fun asr(cfg: Config, file: File): Pair<String?, String?>? {
        val bytes = runCatching { file.readBytes() }.getOrElse {
            return null to "读取录音失败：${it.message}"
        }
        return asrBytes(cfg, bytes, file.name)
    }

    /**
     * 直接在内存里发一段 WAV。通话中每 ~0.8s 用最后 3 秒做一次“试探识别”，
     * 既当 VAD 又当实时字幕，不需要浏览器麦克风权限。
     */
    fun asrBytes(cfg: Config, audio: ByteArray, filename: String = "a.wav"): Pair<String?, String?>? {
        if (!available(cfg)) return null
        val boundary = "----Aaim" + UUID.randomUUID().toString().replace("-", "")
        return runCatching {
            val c = (URL(base(cfg) + "/v1/tools/asr").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer " + key(cfg))
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }
            c.outputStream.use { out ->
                out.write(("--$boundary\r\n" +
                    "Content-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n" +
                    "Content-Type: audio/wav\r\n\r\n").toByteArray(Charsets.UTF_8))
                out.write(audio)
                out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            c.disconnect()
            if (code !in 200..299) return null to "DeepSeek ASR HTTP $code：${text.take(300)}"
            val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
            val t = obj?.get("text")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (t.isBlank()) null to "没有识别到语音" else t to null
        }.getOrElse { null to "DeepSeek ASR 失败：${it.message}" }
    }


    /** DeepSeek 流式 WAV 的长度字段是 0xFFFFFFFF；缓冲完必须补回真实长度。 */
    private fun fixWavHeader(src: ByteArray): ByteArray {
        if (src.size < 44 || String(src, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(src, 8, 4, Charsets.US_ASCII) != "WAVE") return src
        val out = src.copyOf()
        fun put32(off: Int, v: Int) {
            if (off + 4 > out.size) return
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
            out[off + 2] = ((v ushr 16) and 0xff).toByte()
            out[off + 3] = ((v ushr 24) and 0xff).toByte()
        }
        put32(4, out.size - 8)
        var i = 12
        while (i + 8 <= out.size) {
            if (out[i] == 'd'.code.toByte() && out[i + 1] == 'a'.code.toByte() &&
                out[i + 2] == 't'.code.toByte() && out[i + 3] == 'a'.code.toByte()) {
                put32(i + 4, out.size - (i + 8))
                break
            }
            if (i + 8 > out.size) break
            val sz = (out[i + 4].toInt() and 0xff) or
                ((out[i + 5].toInt() and 0xff) shl 8) or
                ((out[i + 6].toInt() and 0xff) shl 16) or
                ((out[i + 7].toInt() and 0xff) shl 24)
            if (sz <= 0) break
            i += 8 + sz + (sz and 1)
        }
        return out
    }

    /** 返回 (音频, 错误)；null 表示当前不是 DeepSeek。 */
    fun tts(cfg: Config, text: String, voice: String = "stella"): Pair<ByteArray?, String?>? {
        if (!available(cfg)) return null
        val body = buildJsonObject {
            put("text", text.take(10_000))
            put("voice_id", if (voice == "tide") "tide" else "stella")
            put("format", "wav")
            put("filter_markdown", true)
        }
        return runCatching {
            val c = (URL(base(cfg) + "/v1/tools/tts").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer " + key(cfg))
                setRequestProperty("Content-Type", "application/json")
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            if (code !in 200..299) {
                val err = c.errorStream?.bufferedReader()?.readText().orEmpty()
                c.disconnect()
                return null to "DeepSeek TTS HTTP $code：${err.take(300)}"
            }
            val bytes = fixWavHeader(c.inputStream.use { it.readBytes() })
            c.disconnect()
            if (bytes.isEmpty()) null to "DeepSeek TTS 没有返回音频" else bytes to null
        }.getOrElse { null to "DeepSeek TTS 失败：${it.message}" }
    }
}
