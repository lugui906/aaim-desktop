package aaim

import java.io.File
import java.util.concurrent.TimeUnit

/** 用本机 Edge/Chrome 的 headless 模式把可视化 HTML 渲染成 PNG。 */
object HtmlImage {
    private val isWin = System.getProperty("os.name").lowercase().contains("win")
    private val isMac = System.getProperty("os.name").lowercase().contains("mac")
    private const val MAX_H = 16000

    fun render(html: String, width: Int = 1400, height: Int = 900): Pair<ByteArray?, String?> {
        val browser = findBrowser() ?: return null to "没有找到可用的 Edge/Chrome"
        val w = width.coerceIn(320, 3000)
        val baseH = height.coerceIn(240, 4000)
        val dir = File(System.getProperty("user.home"), ".aaim/html-image").apply { mkdirs() }
        val stamp = System.currentTimeMillis()
        val htmlFile = File(dir, "h-$stamp.html")
        val png = File(dir, "p-$stamp.png")
        val profile = File(dir, "profile-$stamp").apply { mkdirs() }
        try {
            // 先量出真实页面高度，避免 --screenshot 只截当前视口（长图被截断）。
            val measured = measureHeight(browser, html, w, dir, stamp)
            val h = if (measured > 0) (measured + 48).coerceAtMost(MAX_H) else baseH
            htmlFile.writeText(html)
            fun run(flag: String): String {
                val cmd = mutableListOf(
                    browser, flag, "--disable-gpu", "--hide-scrollbars", "--no-first-run",
                    "--disable-extensions", "--disable-background-networking",
                    "--no-sandbox", "--force-device-scale-factor=1",
                    "--user-data-dir=${profile.absolutePath}",
                    "--window-size=$w,$h", "--virtual-time-budget=3500",
                    "--screenshot=${png.absolutePath}", htmlFile.toURI().toString(),
                )
                val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val log = p.inputStream.bufferedReader().readText()
                if (!p.waitFor(35, TimeUnit.SECONDS)) {
                    p.destroyForcibly()
                    return "渲染超时"
                }
                if (!png.isFile || png.length() < 1000) return log.take(400).ifBlank { "没有生成图片" }
                return ""
            }
            var err = run("--headless=new")
            if (err.isNotBlank()) {
                png.delete()
                err = run("--headless")
            }
            if (err.isNotBlank()) return null to "渲染失败：$err"
            return png.readBytes() to null
        } catch (e: Exception) {
            return null to "渲染失败：${e.message}"
        } finally {
            htmlFile.delete()
            png.delete()
            profile.deleteRecursively()
        }
    }

    /** 用 --dump-dom 执行页面脚本，拿到 documentElement.scrollHeight。 */
    private fun measureHeight(browser: String, html: String, width: Int, dir: File, stamp: Long): Int {
        val marker = "AIMHEIGHT:"
        val script = "<script>(function(){function m(){try{document.title='$marker'+Math.ceil(document.documentElement.scrollHeight)}catch(e){}}if(document.readyState==='complete')setTimeout(m,350);else addEventListener('load',function(){setTimeout(m,350)});})();</script>"
        val probe = if (html.contains("</body>", ignoreCase = true)) {
            html.replace(Regex("</body>", RegexOption.IGNORE_CASE), script + "</body>")
        } else {
            html + script
        }
        val f = File(dir, "m-$stamp.html")
        val profile = File(dir, "mprofile-$stamp").apply { mkdirs() }
        f.writeText(probe)
        return try {
            val cmd = listOf(
                browser, "--headless=new", "--disable-gpu", "--no-first-run", "--no-sandbox",
                "--disable-extensions", "--disable-background-networking",
                "--user-data-dir=${profile.absolutePath}", "--window-size=$width,900",
                "--virtual-time-budget=3000", "--dump-dom", f.toURI().toString(),
            )
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(30, TimeUnit.SECONDS)) p.destroyForcibly()
            Regex(Regex.escape(marker) + "(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            f.delete()
            profile.deleteRecursively()
        }
    }

    private fun has(cmd: String): String? {
        return runCatching {
            val p = ProcessBuilder(if (isWin) "where" else "which", cmd)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().lineSequence()
                .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            if (p.waitFor(3, TimeUnit.SECONDS) && p.exitValue() == 0 &&
                out.isNotBlank() && File(out).isFile) out else null
        }.getOrNull()
    }

    private fun findBrowser(): String? {
        val candidates = mutableListOf<String>()
        if (isMac) {
            candidates += "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"
            candidates += "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"
            candidates += "/Applications/Chromium.app/Contents/MacOS/Chromium"
        }
        if (isWin) {
            candidates += "msedge.exe"
            candidates += "chrome.exe"
            val pf = System.getenv("ProgramFiles") ?: "C:\\Program Files"
            val pf86 = System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)"
            candidates += "$pf\\Microsoft\\Edge\\Application\\msedge.exe"
            candidates += "$pf86\\Microsoft\\Edge\\Application\\msedge.exe"
            candidates += "$pf\\Google\\Chrome\\Application\\chrome.exe"
            candidates += "$pf86\\Google\\Chrome\\Application\\chrome.exe"
        } else {
            candidates += "microsoft-edge"
            candidates += "google-chrome"
            candidates += "google-chrome-stable"
            candidates += "chromium"
            candidates += "chromium-browser"
        }
        for (c in candidates) {
            if (File(c).isFile) return c
            has(c)?.let { return it }
        }
        return null
    }
}
