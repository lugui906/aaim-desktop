package aaim

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * tine —— GNOME Wayland 桌面驱动（https://github.com/smythp/tine）。
 *
 * 它用 D-Bus 上的 GNOME Shell 扩展截图/列窗口，用 evdev(uinput) 注入输入，
 * 用 AT-SPI2 读控件树，因此不受 Wayland 对 xdotool 的限制。
 *
 * 输出约定：
 *   tree        -> 控件树，节点带 [ref_N]（可直接 click）
 *   screenshot --ocr -> ref_tN: '文字' at (x,y) WxH（同一套 ref 缓存）
 *   windows     -> 标题 [App] WxH at (x,y) (focused)
 */
object Tine {

    /** 解析到的可执行文件路径；空串表示没装。 */
    val bin: String by lazy {
        val fromPath = runCatching {
            val p = ProcessBuilder("bash", "-lc", "command -v tine")
                .redirectErrorStream(true).start()
            if (p.waitFor(4, TimeUnit.SECONDS) && p.exitValue() == 0) {
                p.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull().orEmpty()
            } else ""
        }.getOrDefault("")
        if (fromPath.isNotBlank() && File(fromPath).canExecute()) fromPath
        else listOf("/usr/local/bin/tine", "/usr/bin/tine")
            .firstOrNull { File(it).canExecute() }
            .orEmpty()
    }

    fun available(): Boolean = bin.isNotBlank()

    private val ansi = Regex("\u001B\\[[0-9;]*m")
    private val noise = listOf(
        "RapidOCR", "onnxruntime", "download_file.py", "base.py:", "main.py:",
        "[INFO]", "Using engine_name", "File exists and is valid",
    )

    fun run(vararg args: String, timeoutMs: Long = 60_000): String = runCatching {
        val p = ProcessBuilder(listOf(bin) + args).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().forEachLine { raw ->
                    val line = raw.replace(ansi, "")
                    if (noise.none { line.contains(it) }) out.appendLine(line)
                }
            }
        }.apply { isDaemon = true; start() }

        if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            p.destroyForcibly()
            return "ERROR: tine 超时（${args.joinToString(" ").take(80)}）"
        }
        reader.join(800)
        val text = out.toString().trim()
        if (p.exitValue() != 0 && !text.startsWith("ERROR:")) {
            "ERROR: ${text.ifBlank { "tine 退出码 ${p.exitValue()}" }}"
        } else {
            text
        }
    }.getOrDefault("ERROR: tine 调用失败")

    @Volatile private var extChecked = false
    @Volatile private var extOk = false

    /**
     * GNOME Shell 扩展 org.gnome.OCRScreenshot 是否可用。
     * 没有它时 tine focus 会等 D-Bus 超时（15s+），必须先探测再决定。
     */
    fun extensionAvailable(): Boolean {
        if (extChecked) return extOk
        synchronized(this) {
            if (extChecked) return extOk
            val out = runCatching {
                val p = ProcessBuilder(
                    "gdbus", "call", "--session", "--dest", "org.gnome.Shell",
                    "--object-path", "/org/gnome/OCRScreenshot",
                    "--method", "org.gnome.OCRScreenshot.ListWindows",
                ).redirectErrorStream(true).start()
                val text = p.inputStream.bufferedReader().readText()
                p.waitFor(4, TimeUnit.SECONDS)
                text
            }.getOrDefault("")
            extOk = out.isNotBlank() &&
                !out.contains("UnknownMethod") &&
                !out.contains("Error") &&
                !out.contains("错误")
            extChecked = true
            return extOk
        }
    }

    /** 启动持久输入 daemon：点击/输入不用每次新建 uinput 设备，快很多。 */
    fun ensureDaemon() {
        if (!available()) return
        val st = run("inputd", "status", timeoutMs = 5_000)
        if (!st.contains("running", ignoreCase = true)) {
            run("inputd", "start", timeoutMs = 15_000)
        }
    }

    fun windows(): String = run("windows", timeoutMs = 20_000)

    fun focusedLine(): String? =
        windows().lineSequence().firstOrNull { it.trimEnd().endsWith("(focused)") }

    /** 活动窗口标题：focused 行去掉末尾 " [App] WxH at (x,y) (focused)"。 */
    fun focusedTitle(): String {
        val line = focusedLine() ?: return ""
        return line.replace(Regex("""\s*\[[^\]]*\]\s*-?\d+x-?\d+ at \(-?\d+,-?\d+\)\s*(\(focused\))?$"""), "").trim()
    }

    /** 活动窗口的 wm_class（tine focus 用它匹配最可靠）。 */
    fun focusedApp(): String {
        val line = focusedLine() ?: return ""
        val m = Regex("""\[([^\]]*)\]\s*-?\d+x-?\d+ at \(""").find(line) ?: return ""
        return m.groupValues[1].trim()
    }

    fun tree(app: String? = null): String =
        if (app.isNullOrBlank()) run("tree", timeoutMs = 30_000)
        else run("tree", "--app", app, timeoutMs = 30_000)

    /** 整个桌面（所有应用）的控件树，比较慢（10–30s）。 */
    fun allTree(app: String? = null): String =
        if (app.isNullOrBlank()) run("tree", timeoutMs = 60_000)
        else run("tree", "--app", app, timeoutMs = 60_000)

    fun screenshot(path: File): Boolean {
        val out = run("screenshot", "-o", path.absolutePath, timeoutMs = 25_000)
        return !out.startsWith("ERROR") && path.isFile && path.length() > 0
    }

    /** 截图 + OCR，返回 ref_tN 行（同时写入 tine 的 ref 缓存）。 */
    fun screenshotOcr(path: File): String =
        run("screenshot", "--ocr", "-o", path.absolutePath, timeoutMs = 90_000)

    fun click(target: String, double: Boolean = false, right: Boolean = false): String {
        val args = mutableListOf("click")
        if (double) args += "--double"
        if (right) { args += "--button"; args += "right" }
        args += target
        return run(*args.toTypedArray(), timeoutMs = 20_000)
    }

    fun key(combo: String): String = run("key", combo, timeoutMs = 20_000)

    fun type(text: String): String = run("type", text, timeoutMs = 30_000)

    fun focus(app: String): String {
        if (!extensionAvailable()) {
            return "ERROR: GNOME 扩展 org.gnome.OCRScreenshot 未安装，无法直接聚焦窗口"
        }
        return run("focus", app, timeoutMs = 6_000)
    }
}
