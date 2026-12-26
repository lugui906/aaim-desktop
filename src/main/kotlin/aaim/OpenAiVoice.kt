package aaim

import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL

/** OpenAI 官方 TTS：POST /v1/audio/speech，返回 WAV。 */
object OpenAiVoice {
    private fun base(cfg: Config): String = (cfg.webApiBase.ifBlank { cfg.baseUrl }).trim().trimEnd('/')

    private fun key(cfg: Config): String = cfg.webApiKey.ifBlank { cfg.apiKey }.trim()

    fun available(cfg: Config): Boolean {
        if (key(cfg).isBlank()) return false
        val b = base(cfg).lowercase()
        return cfg.provider.equals("openai", true) || b.contains("api.openai.com")
    }

    fun tts(cfg: Config, text: String, voice: String = "alloy"): Pair<ByteArray?, String?>? {
        if (!available(cfg)) return null
        val body = buildJsonObject {
            put("model", "gpt-4o-mini-tts")
            put("input", text.take(4000))
            put("voice", if (voice in setOf("alloy", "nova", "shimmer", "echo", "fable", "onyx")) voice else "alloy")
            put("response_format", "wav")
        }
        return runCatching {
            val c = (URL(base(cfg) + "/audio/speech").openConnection() as HttpURLConnection).apply {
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
                return null to "OpenAI TTS HTTP $code：${err.take(300)}"
            }
            val bytes = c.inputStream.use { it.readBytes() }
            c.disconnect()
            if (bytes.isEmpty()) null to "OpenAI TTS 没有返回音频" else bytes to null
        }.getOrElse { null to "OpenAI TTS 失败：${it.message}" }
    }
}
