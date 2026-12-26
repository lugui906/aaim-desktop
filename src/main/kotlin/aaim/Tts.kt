package aaim

import java.util.concurrent.TimeUnit

/** 系统朗读兜底：优先 speech-dispatcher，其次 espeak-ng。 */
object Tts {
    private val isWin = System.getProperty("os.name").lowercase().contains("win")

    private fun has(cmd: String): Boolean = runCatching {
        val p = ProcessBuilder(if (isWin) "where" else "which", cmd)
            .redirectErrorStream(true).start()
        p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    /** 异步启动系统朗读；返回是否成功拉起进程。 */
    fun say(text: String): Boolean {
        val t = text.trim().take(8000)
        if (t.isEmpty()) return false
        val cmd = when {
            has("spd-say") -> arrayOf("spd-say", "-l", "zh", t)
            has("espeak-ng") -> arrayOf("espeak-ng", "-v", "zh", t)
            has("espeak") -> arrayOf("espeak", "-v", "zh", t)
            else -> return false
        }
        return runCatching {
            ProcessBuilder(*cmd).redirectErrorStream(true).start()
            true
        }.getOrDefault(false)
    }
}
