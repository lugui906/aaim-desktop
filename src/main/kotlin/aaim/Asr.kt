package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 语音输入（ASR）：
 *   1) 用系统工具录音（Linux: arecord / ffmpeg；Windows: ffmpeg）；
 *   2) 识别依次尝试：faster-whisper → whisper CLI → OpenAI 兼容的 /audio/transcriptions。
 *
 * 没有录音工具或识别后端时返回可读错误，不会静默失败。
 */
object Asr {

    @Volatile private var proc: Process? = null
    @Volatile private var wav: File? = null
    @Volatile private var startError: String? = null
    @Volatile private var lastAsrError: String? = null

    private val isWin: Boolean = System.getProperty("os.name").lowercase().contains("win")

    private fun has(cmd: String): Boolean = runCatching {
        val p = (if (isWin) ProcessBuilder("where", cmd) else ProcessBuilder("which", cmd))
            .redirectErrorStream(true).start()
        p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    fun start(): String? {
        if (proc != null) return "已经在录音"
        val f = File.createTempFile("aaim-rec", ".wav")
        val cmd = when {
            isWin -> if (has("ffmpeg")) {
                arrayOf(
                    "ffmpeg", "-y", "-f", "dshow", "-i", "audio=default",
                    "-ar", "16000", "-ac", "1", f.absolutePath,
                )
            } else {
                return "Windows 语音输入需要 ffmpeg（并确保系统有麦克风），或改用支持 /audio/transcriptions 的接口"
            }
            has("arecord") -> arrayOf(
                "arecord", "-q", "-f", "S16_LE", "-r", "16000", "-c", "1", "-t", "wav", f.absolutePath,
            )
            has("ffmpeg") -> arrayOf(
                "ffmpeg", "-y", "-f", "pulse", "-i", "default",
                "-ar", "16000", "-ac", "1", f.absolutePath,
            )
            else -> return "没有录音工具（装 alsa-utils 的 arecord，或 ffmpeg）"
        }
        return runCatching {
            startError = null
            val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            val log = StringBuilder()
            // 吞掉输出，避免管道写满把进程卡住；同时留一份用于启动失败诊断
            Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        if (log.length < 2000) log.appendLine(it)
                    }
                }
            }.apply { isDaemon = true }.start()

            // 有些环境有 arecord 但没有声卡：进程会立刻退出，这里提前暴露。
            Thread.sleep(350)
            if (!p.isAlive) {
                val err = log.toString().trim()
                startError = err
                f.delete()
                return "录音进程启动失败：${err.ifBlank { "没有可用的录音设备" }}"
            }
            proc = p
            wav = f
            null
        }.getOrElse {
            "启动录音失败：${it.message}"
        }
    }


    /** 通话中静音：SIGSTOP/SIGCONT 暂停/恢复录音进程。 */
    fun setMuted(muted: Boolean): String? {
        val p = proc ?: return null
        if (isWin) return "Windows 暂不支持通话中静音录音"
        return runCatching {
            val cmd = if (muted) arrayOf("kill", "-STOP", p.pid().toString())
            else arrayOf("kill", "-CONT", p.pid().toString())
            val c = ProcessBuilder(*cmd).redirectErrorStream(true).start()
            if (!c.waitFor(3, TimeUnit.SECONDS) || c.exitValue() != 0) "静音操作失败" else null
        }.getOrElse { "静音失败：${it.message}" }
    }

    /** 挂断：丢弃当前录音，不识别、不发送。 */
    fun cancel(): String? {
        val p = proc
        val f = wav
        proc = null
        wav = null
        runCatching {
            if (p != null) {
                if (!isWin) runCatching {
                    ProcessBuilder("kill", "-CONT", p.pid().toString()).start().waitFor(1, TimeUnit.SECONDS)
                }
                p.destroyForcibly()
            }
            f?.delete()
        }
        return null
    }

    /** 停止录音并识别。返回 (text, error)。 */
    fun stop(cfg: Config): Pair<String?, String?> {
        val p = proc
        val f = wav
        if (p == null || f == null) return null to "还没有开始录音"
        return runCatching {
            if (!isWin) runCatching {
                ProcessBuilder("kill", "-CONT", p.pid().toString()).start().waitFor(1, TimeUnit.SECONDS)
            }
            p.destroy() // SIGTERM 让 ffmpeg/arecord 正常收尾写 WAV
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                p.waitFor(3, TimeUnit.SECONDS)
            }
            proc = null
            wav = null
            if (!f.isFile || f.length() < 1000) {
                f.delete()
                return null to (startError ?: "没有录到声音")
            }
            val use = normalize(f) ?: f
            val text = transcribe(use, cfg)
            if (use != f) use.delete()
            f.delete()
            if (text.isNullOrBlank()) {
                null to (lastAsrError ?: "没有识别到语音，请靠近麦克风、说完整一句再结束")
            } else text to null
        }.getOrElse {
            f.delete()
            null to "识别失败：${it.message}"
        }
    }

    private fun transcribe(file: File, cfg: Config): String? {
        lastAsrError = null
        // 0) DeepSeek 官方语音识别：整段 WAV，优先于本地方案。
        DeepSeekVoice.asr(cfg, file)?.let { (text, err) ->
            if (!text.isNullOrBlank()) return text
            if (!err.isNullOrBlank()) lastAsrError = err
        }
        // 1) faster-whisper（python3）
        if (!isWin || has("python")) {
            val py = if (isWin) "python" else "python3"
            val script = """
import sys
from faster_whisper import WhisperModel
m = WhisperModel("small", device="cpu", compute_type="int8")
segs, _ = m.transcribe(sys.argv[1], language="zh")
print("".join(s.text for s in segs).strip())
""".trimIndent()
            runCatching {
                val p = ProcessBuilder(py, "-c", script, file.absolutePath)
                    .redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(180, TimeUnit.SECONDS)) {
                    p.destroyForcibly(); return@runCatching null
                }
                if (p.exitValue() == 0 && out.isNotBlank()) out.trim() else null
            }.getOrNull()?.let { return it }
        }

        // 2) openai-whisper CLI
        if (has("whisper")) {
            runCatching {
                val dir = File.createTempFile("aaim-asr", "").apply { delete(); mkdirs() }
                val p = ProcessBuilder(
                    "whisper", file.absolutePath, "--model", "small", "--language", "zh",
                    "--output_format", "txt", "--output_dir", dir.absolutePath,
                ).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(300, TimeUnit.SECONDS)) {
                    p.destroyForcibly(); return@runCatching null
                }
                val txt = File(dir, file.nameWithoutExtension + ".txt")
                val text = if (txt.isFile) txt.readText().trim() else ""
                txt.delete(); dir.delete()
                if (text.isNotBlank()) text else null
            }.getOrNull()?.let { return it }
        }

        // 3) OpenAI 兼容接口
        if (cfg.baseUrl.isNotBlank() && cfg.apiKey.isNotBlank()) {
            runCatching { remoteTranscribe(file, cfg) }.getOrNull()?.let { return it }
        }
        return null
    }

    /** 给“插话”上传的音频做识别：转好的 WAV 直接走同一套 ASR。 */
    fun transcribeFile(cfg: Config, src: File): Pair<String?, String?> {
        if (!src.isFile || src.length() < 1000) return null to "没有录到声音"
        val use = normalize(src) ?: src
        return try {
            val text = transcribe(use, cfg)
            if (text.isNullOrBlank()) null to (lastAsrError ?: "没有识别到语音")
            else text to null
        } finally {
            if (use != src) use.delete()
        }
    }

    /**
     * 通话自动断句：把当前录音的最后 seconds 秒做一次 ASR 试探。
     * 返回 null 表示还没听清；有文本说明最近这段时间有人在说话。
     * 这样不需要浏览器麦克风权限，也不依赖本地 VAD 模型。
     */
    fun peek(cfg: Config, seconds: Double = 2.2): String? {
        val f = wav ?: return null
        if (!f.isFile) return null
        val len = f.length()
        val head = wavDataOffset(f)
        if (len <= head + 1600) return null
        val rate = 16000
        val want = (rate * 2L * seconds).toLong().coerceAtLeast(3200)
        var start = (len - want).coerceAtLeast(head)
        if ((start - head) % 2 != 0L) start++
        val size = (len - start).toInt().coerceAtMost(want.toInt())
        if (size < 1600) return null
        val pcm = ByteArray(size)
        runCatching {
            RandomAccessFile(f, "r").use { it.seek(start); it.readFully(pcm) }
        }.getOrElse { return null }
        val wavBytes = pcmToWav(pcm, rate, 1, 16)
        return DeepSeekVoice.asrBytes(cfg, wavBytes, "peek.wav")?.first?.trim()?.ifBlank { null }
    }

    /** 找 WAV 的 data 块起点；ffmpeg 可能插入 LIST 等块，不能写死 44。 */
    private fun wavDataOffset(f: File): Long = runCatching {
        RandomAccessFile(f, "r").use { raf ->
            if (raf.length() < 44) return@use 44L
            val head = ByteArray(4096.coerceAtMost(raf.length().toInt()))
            raf.seek(0); raf.readFully(head)
            if (String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(head, 8, 4, Charsets.US_ASCII) != "WAVE") return@use 44L
            var i = 12
            while (i + 8 <= head.size) {
                val id = String(head, i, 4, Charsets.US_ASCII)
                val sz = (head[i + 4].toInt() and 0xff) or
                    ((head[i + 5].toInt() and 0xff) shl 8) or
                    ((head[i + 6].toInt() and 0xff) shl 16) or
                    ((head[i + 7].toInt() and 0xff) shl 24)
                if (id == "data") return@use (i + 8).toLong()
                if (sz < 0) break
                i += 8 + sz + (sz and 1)
            }
            44L
        }
    }.getOrDefault(44L)

    /** 把裸 PCM 包成 44 字节头的 WAV，给 ASR 试探用。 */
    private fun pcmToWav(pcm: ByteArray, rate: Int, channels: Int, bits: Int): ByteArray {
        val block = channels * bits / 8
        val out = ByteArray(44 + pcm.size)
        fun str(off: Int, s: String) { for (i in s.indices) out[off + i] = s[i].code.toByte() }
        fun i32(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
            out[off + 2] = ((v ushr 16) and 0xff).toByte()
            out[off + 3] = ((v ushr 24) and 0xff).toByte()
        }
        fun i16(off: Int, v: Int) {
            out[off] = (v and 0xff).toByte()
            out[off + 1] = ((v ushr 8) and 0xff).toByte()
        }
        str(0, "RIFF"); i32(4, 36 + pcm.size); str(8, "WAVE")
        str(12, "fmt "); i32(16, 16); i16(20, 1); i16(22, channels)
        i32(24, rate); i32(28, rate * block); i16(32, block); i16(34, bits)
        str(36, "data"); i32(40, pcm.size)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    /**
     * 录音预处理：去掉首尾静音、压掉低频噪声、响度归一化。
     * 手机/笔记本麦克风经常录得很轻或带底噪，DeepSeek ASR 会直接返回空文本。
     * 没有 ffmpeg 时返回 null，继续用原始 WAV。
     */
    private fun normalize(src: File): File? {
        if (!has("ffmpeg")) return null
        val out = File.createTempFile("aaim-asr-norm", ".wav")
        val filter = "highpass=f=70,loudnorm=I=-16:TP=-1.5:LRA=11"
        return runCatching {
            val p = ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-i", src.absolutePath, "-af", filter, "-ar", "16000", "-ac", "1",
                out.absolutePath,
            ).redirectErrorStream(true).start()
            val log = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                out.delete()
                return null
            }
            if (p.exitValue() != 0 || !out.isFile || out.length() < 1000) {
                out.delete()
                return null
            }
            out
        }.getOrNull()
    }

    /** multipart/form-data 调 {base_url}/audio/transcriptions。 */
    private fun remoteTranscribe(file: File, cfg: Config): String? {
        val boundary = "----Aaim" + System.currentTimeMillis()
        val url = URL(cfg.baseUrl.trimEnd('/') + "/audio/transcriptions")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        conn.outputStream.use { out ->
            fun field(name: String, value: String) {
                out.write("--$boundary\r\n".toByteArray())
                out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
                out.write(value.toByteArray())
                out.write("\r\n".toByteArray())
            }
            field("model", "whisper-1")
            field("language", "zh")
            out.write("--$boundary\r\n".toByteArray())
            out.write("Content-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n".toByteArray())
            out.write("Content-Type: audio/wav\r\n\r\n".toByteArray())
            out.write(file.readBytes())
            out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        if (conn.responseCode !in 200..299) {
            val err = conn.errorStream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
            if (err.isNotBlank()) throw IllegalStateException("HTTP ${conn.responseCode}: ${err.take(200)}")
            return null
        }
        val body = conn.inputStream.readBytes().toString(Charsets.UTF_8)
        val o = runCatching { Json.parseToJsonElement(body) as JsonObject }.getOrNull() ?: return null
        return o["text"]?.jsonPrimitive?.contentOrNull?.trim()?.ifBlank { null }
    }
}
