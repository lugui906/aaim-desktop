package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.util.Base64

/**
 * 跨平台"屏幕控制". Windows 和 Linux 各一套实现，接口完全一致。
 *
 * 这一层就是 Android 版无障碍/手势的对应物：
 *  - 输入：Linux 用 xdotool；Windows 用 PowerShell + .NET SendInput 的简化版；
 *  - 观察：活动窗口标题/列表；截图用系统工具，返回 PNG 给视觉模型。
 */
interface Platform {
    val name: String
    fun windows(): String
    fun activeWindow(): String
    /** 读取当前活动窗口上的文字：优先无障碍控件树，读不到再截图 OCR。 */
    fun readScreenText(): String
    fun screenshotPng(): ByteArray?
    fun tap(x: Int, y: Int): String
    fun doubleClick(x: Int, y: Int): String = tap(x, y)
    fun rightClick(x: Int, y: Int): String = tap(x, y)
    fun move(x: Int, y: Int): String = tap(x, y)
    fun pos(): String = "?"
    fun size(): String = "?"
    fun scroll(amount: Int): String = "?"
    fun activate(title: String): String = "?"
    fun typeText(text: String): String
    /** 中文/特殊字符只能走剪贴板粘贴（Windows 的 SendKeys 打不了中文）。 */
    fun paste(text: String): String = typeText(text)
    fun clipboard(): String = ""
    fun setClipboard(text: String): String = "?"
    fun key(combo: String): String
    fun launch(cmd: String): String

    /** 停止按钮用：打断当前正在跑的外部命令。 */
    fun killCurrent(): String = "noop"

    /** 整个桌面的无障碍树（所有应用）；默认退回当前窗口。 */
    fun readAllA11y(app: String? = null): String = readScreenText()

    /** 最近一次 readScreen() 解析出的控件（带坐标）。 */
    fun lastElements(): List<ScreenElement> = emptyList()

    /** 让 clickElement 认识一批新编号（look() 标注后注册）。 */
    fun registerElements(els: List<ScreenElement>) {}

    /** 按控件 ID 点击中心点；ID 必须来自最近一次 readScreen()。 */
    fun clickElement(id: String): String {
        val e = lastElements().findElement(id)
            ?: return "ERROR: 没有控件 $id，请先调 readScreen() 重新读一遍"
        if (e.w <= 0 || e.h <= 0) return "ERROR: 控件 $id 没有有效坐标（可能不可见）"
        return tap(e.x + e.w / 2, e.y + e.h / 2)
    }

    /** 剪贴板里的图片（PNG 字节）；没有就返回 null。 */
    fun clipboardImage(): ByteArray? = null

    /** 带编号的 OCR（默认 tesseract；Windows 用随包 Python 的 RapidOCR）。 */
    fun ocrElements(png: ByteArray): Pair<String, List<ScreenElement>> = ScreenOcr.ocrElements(png)

    /** 截屏 + OCR（默认 tesseract；Windows 用随包 Python 的 RapidOCR）。 */
    fun screenOcr(): String {
        val png = screenshotPng() ?: return "ERROR: 截屏失败"
        return ScreenOcr.ocr(png)
    }

    /** 截图提问时最小化/恢复主窗口。 */
    fun minimizeUi(): String = "noop"
    fun restoreUi(): String = "noop"

    /** 环境自检（--doctor）。 */
    fun describe(): String = name

    companion object {
        fun detect(): Platform {
            val os = System.getProperty("os.name").lowercase()
            return when {
                os.contains("win") -> WindowsPlatform()
                else -> LinuxPlatform()
            }
        }
    }

    fun screenshotBase64(): String? = screenshotPng()?.let {
        Base64.getEncoder().encodeToString(it)
    }
}

class LinuxPlatform : Platform {
    override val name = "linux"

    @Volatile private var proc: Process? = null
    @Volatile private var elements: List<ScreenElement> = emptyList()

    private val wayland = !System.getenv("WAYLAND_DISPLAY").isNullOrBlank() ||
        System.getenv("XDG_SESSION_TYPE").equals("wayland", true)
    private val tineOn: Boolean by lazy { Tine.available() }
    private val hasYdotool: Boolean by lazy { has("ydotool") }

    /** 这些应用通常不暴露 AT-SPI 子控件，直接走 OCR，省掉一次 4 秒的等待。 */
    private val atspiSkip = listOf(
        "mutter-x11-frames", "virtualbox", "chrome", "chromium", "browseros",
        "code", "jetbrains", "electron", "java", "aaim-shell",
    )
    private fun shouldTryAtspi(app: String): Boolean =
        app.isNotBlank() && atspiSkip.none { app.contains(it, ignoreCase = true) }

    @Volatile private var winCacheAt = 0L
    @Volatile private var winCache: List<LinuxWindow> = emptyList()

    /** gi/Atspi 快速窗口列表（0.1s 级），失败返回空。 */
    private fun giWindows(force: Boolean = false): List<LinuxWindow> {
        val now = System.currentTimeMillis()
        if (!force && now - winCacheAt < 3_000 && winCache.isNotEmpty()) return winCache
        val script = File.createTempFile("aaim-win", ".py")
        val out = try {
            val res = javaClass.classLoader.getResourceAsStream("linux/gi_windows.py")
            if (res == null) {
                script.delete()
                return winCache
            }
            script.writeBytes(res.use { it.readBytes() })
            run("python3", script.absolutePath, timeoutMs = 2_500)
        } finally {
            script.delete()
        }
        val list = parseWindowBlock(out)
        if (list.isNotEmpty()) {
            winCache = list
            winCacheAt = now
            return list
        }
        // 超时/失败：用上一次的缓存，别让一次卡死的应用拖垮整个读屏
        return winCache
    }

    override fun lastElements(): List<ScreenElement> = elements

    override fun registerElements(els: List<ScreenElement>) { elements = els }

    private fun has(cmd: String): Boolean = sh("command -v $cmd").isNotBlank()

    override fun minimizeUi(): String =
        // GNOME 默认最小化快捷键是 Super+H（不是 Alt+F9）
        if (tineOn) Tine.key("super+h") else "noop"

    override fun restoreUi(): String {
        if (tineOn && Tine.extensionAvailable()) {
            val r = Tine.focus("Aaim")
            if (!r.startsWith("ERROR")) return r
        }
        return activate("Aaim")
    }

    override fun describe(): String = buildString {
        appendLine("platform=linux session=" + if (wayland) "wayland" else "x11")
        appendLine("tine=" + (if (tineOn) Tine.bin else "no"))
        if (tineOn) {
            appendLine("atspi-windows=" + if (giWindows().isNotEmpty()) "ok" else "unavailable")
        }
        appendLine("tools=" + listOf(
            "ydotool", "grim", "gnome-screenshot", "wl-copy", "tesseract", "xdotool", "wmctrl",
        ).joinToString(" ") { "$it=" + if (has(it)) "yes" else "no" })
    }

    override fun killCurrent(): String {
        val p = proc ?: return "noop"
        return runCatching {
            p.destroyForcibly()
            "killed ${p.pid()}"
        }.getOrDefault("kill failed")
    }

    /** 统一的外部命令执行：带超时，避免 xclip 之类的工具把请求线程挂死。 */
    private fun run(vararg cmd: String, timeoutMs: Long = 15_000): String = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        proc = p
        val out = StringBuilder()
        val reader = Thread {
            runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        proc = null
        if (!finished) {
            p.destroyForcibly()
            return "ERROR: 超时 ${cmd.joinToString(" ").take(80)}"
        }
        reader.join(500)
        out.toString().trim()
    }.getOrDefault("")

    private fun sh(script: String, timeoutMs: Long = 15_000): String =
        run("bash", "-lc", script, timeoutMs = timeoutMs)

    /** 常见应用的中文别名，方便模型/用户说“文件管理器”“浏览器”。 */
    private fun appAlias(app: String, title: String): String = when {
        app.contains("Nautilus", true) || title.contains("文件", true) -> "文件管理器"
        app.contains("Terminal", true) || app.contains("ptyxis", true) ||
            app.contains("console", true) || app.contains("terminal", true) -> "终端"
        app.contains("chrome", true) || app.contains("chromium", true) ||
            app.contains("BrowserOS", true) || app.contains("firefox", true) -> "浏览器"
        app.contains("code", true) || app.contains("text-editor", true) ||
            app.contains("gedit", true) -> "编辑器"
        app.contains("VirtualBox", true) -> "虚拟机"
        app.contains("settings", true) || app.contains("control-center", true) -> "设置"
        else -> ""
    }

    private fun winMatches(q: String, w: LinuxWindow): Boolean =
        w.title.contains(q, ignoreCase = true) ||
            w.app.contains(q, ignoreCase = true) ||
            appAlias(w.app, w.title).contains(q, ignoreCase = true)

    override fun windows(): String {
        val ws = giWindows()
        if (ws.isNotEmpty()) {
            return ws.joinToString("\n") { w ->
                val alias = appAlias(w.app, w.title)
                "${w.title} [${w.app}] ${w.w}x${w.h} at (${w.x},${w.y})" +
                    (if (alias.isNotBlank()) " ·$alias" else "") +
                    if (w.focused) " (focused)" else ""
            }
        }
        if (tineOn && Tine.extensionAvailable()) {
            val w = Tine.windows()
            if (w.isNotBlank() && !w.startsWith("ERROR")) return w
        }
        return run("wmctrl", "-l").ifBlank {
            run("xdotool", "search", "--name", ".").lines().filter { it.isNotBlank() }
                .mapNotNull { id ->
                    run("xdotool", "getwindowname", id).takeIf { it.isNotBlank() }?.let { "$id  $it" }
                }.joinToString("\n")
        }
    }

    override fun activeWindow(): String {
        giWindows().firstOrNull { it.focused }?.title?.takeIf { it.isNotBlank() }?.let { return it }
        if (tineOn && Tine.extensionAvailable()) {
            val t = Tine.focusedTitle()
            if (t.isNotBlank()) return t
        }
        return run("xdotool", "getactivewindow", "getwindowname")
    }

    override fun readScreenText(): String {
        // 没有图形会话时不要白跑截图/AT-SPI，直接给可读错误。
        if (System.getenv("DISPLAY").isNullOrBlank() && System.getenv("WAYLAND_DISPLAY").isNullOrBlank()) {
            return "ERROR: 没有图形会话（DISPLAY / WAYLAND_DISPLAY 均未设置），无法读屏"
        }

        // 1) 常驻 pyatspi 助手：找元素 + action
        val focused = giWindows().firstOrNull { it.focused }
        val app = focused?.app.orEmpty()
        var reason = "没有可用的焦点应用"
        if (app.isNotBlank() && atspiSkip.none { app.contains(it, ignoreCase = true) }) {
            val idx = focused?.index ?: -1
            val daemon = AtspiDaemon.tree(idx, focused?.x ?: 0, focused?.y ?: 0)
            if (daemon != null) {
                elements = daemon.second
                return daemon.first
            }
            // 助手不可用 → 退回一次性脚本
            val (tree, why) = atspiTree(app, idx)
            if (tree != null) {
                elements = parseElementBlock(tree)
                return stripElementBlock(tree)
            }
            reason = why
        } else if (app.isNotBlank()) {
            reason = "$app 不使用 AT-SPI"
        }

        // 2) AT-SPI 不可用：截屏 + OCR（eN 只能坐标点击）
        val png = screenshotPng()
        if (png != null) {
            val (text, els) = ScreenOcr.ocrElements(png)
            if (!text.startsWith("ERROR")) {
                elements = els
                return buildString {
                    appendLine("（AT-SPI 不可用：$reason；已退回 OCR）")
                    append(text)
                }
            }
        }
        elements = emptyList()
        return screenTextViaOcr(reason)
    }

    override fun screenOcr(): String {
        val png = screenshotPng() ?: return "ERROR: 截屏失败"
        return ScreenOcr.ocr(png)
    }

    override fun readAllA11y(app: String?): String {
        // 指定应用：tine tree --app 最准也快
        if (!app.isNullOrBlank() && tineOn) {
            val out = Tine.allTree(app)
            if (!out.startsWith("ERROR")) return out
        }
        // 整个桌面：自己 walk，限 1200 节点 / 8 秒，比 tine 全量快一个数量级
        if (app.isNullOrBlank()) {
            val script = File.createTempFile("aaim-all-a11y", ".py")
            val out = try {
                script.writeText(LINUX_ALL_A11Y_SCRIPT)
                run("python3", script.absolutePath, timeoutMs = 15_000)
            } finally {
                script.delete()
            }
            val begin = out.indexOf("AAIM_ALL_BEGIN")
            if (begin >= 0) {
                val els = parseElementBlock(out)
                if (els.isNotEmpty()) elements = els
                val body = out.substring(begin + "AAIM_ALL_BEGIN".length)
                    .substringBefore("AAIM_ELEM_BEGIN").trim()
                if (body.isNotBlank()) {
                    return body + "\n\n（桌面树已截断：最多 1200 节点 / 8 秒；[eN] 可直接 clickElement）"
                }
            }
        }
        if (tineOn) {
            val out = Tine.allTree(app)
            if (!out.startsWith("ERROR")) return out
        }
        return readScreenText()
    }

    override fun clickElement(id: String): String {
        val t = id.trim().removePrefix("[").removeSuffix("]")
        val el = elements.findElement(t)
        if (el != null) {
            if (el.role.lowercase() in setOf("frame", "window", "dialog", "alert", "application")) {
                return "ERROR: $t 是窗口/容器，不是可点击控件；请点里面的按钮"
            }
            // 1) 有 action → 直接激活（不移动鼠标）
            if (el.actions.isNotEmpty()) {
                val act = AtspiDaemon.action(t)
                if (act != null) {
                    return "activated (AT-SPI action${if (act.isBlank()) "" else ": $act"}): ${el.name}"
                }
                val r = atspiAction(t)
                if (r.startsWith("OK")) {
                    return "activated (AT-SPI action${r.removePrefix("OK").trim().let { if (it.isBlank()) "" else ": $it" }}): ${el.name}"
                }
            }
            // 2) 没 action（或 action 失败）→ ydotool 按坐标点
            if (el.w <= 0 || el.h <= 0) return "ERROR: 控件 $t 没有有效坐标"
            val cx = el.x + el.w / 2
            val cy = el.y + el.h / 2
            val rr = tap(cx, cy)
            return if (rr.startsWith("ERROR")) rr else "$rr · ${el.name}"
        }
        // 兼容旧的 tine ref
        if (tineOn && t.matches(Regex("""ref_(t)?\d+"""))) {
            val r = Tine.click(t)
            return if (r.startsWith("ERROR")) r else "clicked $t"
        }
        return "ERROR: 没有控件 $t，请先 readScreen() 重新读一遍"
    }

    /** 返回 控件树 to 空串，或 null to 降级原因。 */
    private fun atspiTree(app: String, appIndex: Int): Pair<String?, String> {
        val focusedApp = app
        val probe = run("python3", "-c", "import pyatspi; print('AAIM_PYATSPI_OK')", timeoutMs = 6_000)
        if (!probe.contains("AAIM_PYATSPI_OK")) {
            return null to "没有 pyatspi（sudo apt install python3-pyatspi）"
        }
        val res = runCatching {
            javaClass.classLoader.getResourceAsStream("linux/atspi_tree.py")
        }.getOrNull() ?: return null to "缺少 linux/atspi_tree.py"
        val script = File.createTempFile("aaim-atspi", ".py")
        val out = try {
            script.writeBytes(res.use { it.readBytes() })
            run("python3", script.absolutePath, appIndex.toString(), focusedApp, "0", "0", timeoutMs = 3_500)
        } finally {
            script.delete()
        }
        val errAt = out.indexOf("AAIM_TREE_ERROR:")
        if (errAt >= 0) {
            val msg = out.substring(errAt + "AAIM_TREE_ERROR:".length)
                .lineSequence().firstOrNull()?.trim().orEmpty()
            return null to msg.ifBlank { "AT-SPI 读取失败" }
        }
        val begin = out.indexOf("AAIM_TREE_BEGIN")
        if (begin < 0) {
            val why = out.lineSequence().firstOrNull()?.take(160).orEmpty()
            return null to "AT-SPI 脚本无输出${if (why.isBlank()) "" else "（$why）"}"
        }
        val body = out.substring(begin + "AAIM_TREE_BEGIN".length).trim()
        if (body.isBlank()) return null to "AT-SPI 控件树为空"
        if (!Regex("""\[e\d+\]""").containsMatchIn(body)) {
            return null to "该应用不暴露 AT-SPI 子控件"
        }
        return body to ""
    }

    /** 直接触发 ref 的 AT-SPI action（不移动鼠标）。 */
    private fun atspiAction(id: String): String {
        val res = runCatching {
            javaClass.classLoader.getResourceAsStream("linux/atspi_action.py")
        }.getOrNull() ?: return "ERROR: 缺少 linux/atspi_action.py"
        val script = File.createTempFile("aaim-atspi-act", ".py")
        return try {
            script.writeBytes(res.use { it.readBytes() })
            run("python3", script.absolutePath, id, timeoutMs = 4_000)
        } finally {
            script.delete()
        }
    }

    override fun screenshotPng(): ByteArray? {
        val tmp = File.createTempFile("aaim-shot", ".png")
        val path = tmp.absolutePath
        if (tineOn && Tine.screenshot(tmp)) {
            val b = tmp.readBytes()
            tmp.delete()
            return b
        }
        // 没有 tine 时：grim（wlroots）→ gnome-screenshot（GNOME）→ import → scrot
        val attempts = listOf(
            arrayOf("grim", path),
            arrayOf("gnome-screenshot", "-f", path),
            arrayOf("import", "-window", "root", path),
            arrayOf("scrot", path),
        )
        for (c in attempts) {
            run(*c, timeoutMs = 15_000)
            if (tmp.isFile && tmp.length() > 0) break
        }
        val b = if (tmp.isFile && tmp.length() > 0) tmp.readBytes() else null
        tmp.delete()
        return b
    }

    override fun tap(x: Int, y: Int): String {
        if (hasYdotool) {
            val m = run("ydotool", "mousemove", "--absolute", "$x", "$y")
            if (!m.startsWith("ERROR")) {
                val c = run("ydotool", "click", "0xC0")
                if (!c.startsWith("ERROR")) return "ydotool clicked ($x,$y)"
            }
        }
        if (tineOn) {
            val r = Tine.click("$x,$y")
            return if (r.startsWith("ERROR")) r else "clicked ($x,$y)"
        }
        val r = run("xdotool", "mousemove", "$x", "$y", "click", "1")
        return if (r.startsWith("ERROR")) r else "clicked ($x,$y)"
    }

    override fun doubleClick(x: Int, y: Int): String {
        if (hasYdotool) {
            run("ydotool", "mousemove", "--absolute", "$x", "$y")
            run("ydotool", "click", "0xC0")
            Thread.sleep(70)
            val c = run("ydotool", "click", "0xC0")
            if (!c.startsWith("ERROR")) return "ydotool double ($x,$y)"
        }
        if (tineOn) {
            val r = Tine.click("$x,$y", double = true)
            return if (r.startsWith("ERROR")) r else "double ($x,$y)"
        }
        val r = run("xdotool", "mousemove", "$x", "$y", "click", "--repeat", "2", "--delay", "80", "1")
        return if (r.startsWith("ERROR")) r else "double ($x,$y)"
    }

    override fun rightClick(x: Int, y: Int): String {
        if (hasYdotool) {
            run("ydotool", "mousemove", "--absolute", "$x", "$y")
            val c = run("ydotool", "click", "0xC1")
            if (!c.startsWith("ERROR")) return "ydotool right ($x,$y)"
        }
        if (tineOn) {
            val r = Tine.click("$x,$y", right = true)
            return if (r.startsWith("ERROR")) r else "right ($x,$y)"
        }
        val r = run("xdotool", "mousemove", "$x", "$y", "click", "3")
        return if (r.startsWith("ERROR")) r else "right ($x,$y)"
    }

    override fun move(x: Int, y: Int): String {
        if (hasYdotool) {
            val r = run("ydotool", "mousemove", "--absolute", "$x", "$y")
            if (!r.startsWith("ERROR")) return "ydotool moved ($x,$y)"
        }
        val r = run("xdotool", "mousemove", "$x", "$y")
        return if (r.startsWith("ERROR")) r else "moved ($x,$y)"
    }

    override fun pos(): String =
        run("xdotool", "getmouselocation").ifBlank { "?" }

    override fun size(): String =
        run("xdotool", "getdisplaygeometry").ifBlank { "?" }

    override fun scroll(amount: Int): String {
        val n = kotlin.math.abs(amount).coerceIn(1, 10)
        if (hasYdotool) {
            val code = if (amount >= 0) "104" else "109"  // PageUp / PageDown
            repeat(n) { run("ydotool", "key", "$code:1", "$code:0") }
            return "ydotool scrolled $amount"
        }
        if (tineOn) {
            val key = if (amount >= 0) "Page_Up" else "Page_Down"
            repeat(n) { Tine.key(key) }
            return "scrolled $amount"
        }
        val btn = if (amount >= 0) "4" else "5"
        val r = run("xdotool", "click", "--repeat", n.toString(), "--delay", "40", btn)
        return if (r.startsWith("ERROR")) r else "scrolled $amount"
    }

    override fun activate(title: String): String {
        val q = title.trim()
        if (q.isEmpty()) return "ERROR: 窗口名为空"

        // 0) 已经在前台
        giWindows(true).firstOrNull { it.focused }?.let { f ->
            if (winMatches(q, f)) return "already focused: ${f.title}"
        }

        // 1) 有 GNOME 扩展才用 tine focus（否则它会卡 15s 等 D-Bus）
        if (tineOn && Tine.extensionAvailable()) {
            val r = Tine.focus(q)
            if (!r.startsWith("ERROR")) return "activated: $q"
        }
        // 2) XWayland / X11 窗口：xdotool
        val ids = run("xdotool", "search", "--name", q, timeoutMs = 5_000)
            .lines().filter { it.isNotBlank() && it.trim().all(Char::isDigit) }
        val id = ids.firstOrNull()
        if (id != null) {
            val r = run("xdotool", "windowactivate", id, timeoutMs = 5_000)
            if (!r.startsWith("ERROR")) return "activated (X11): $q"
        }
        // 3) wmctrl 兜底
        val qq = "'" + q.replace("'", "'\\''") + "'"
        val w = run("bash", "-c", "wmctrl -a $qq 2>/dev/null && echo AAIM_OK", timeoutMs = 5_000)
        if (w.contains("AAIM_OK")) return "activated (wmctrl): $q"

        // 4) Wayland 原生窗口：用 alt+Tab 轮询，直到焦点落在目标上
        repeat(10) {
            if (tineOn) Tine.key("alt+Tab") else run("xdotool", "key", "alt+Tab", timeoutMs = 3_000)
            Thread.sleep(180)
            val f = giWindows(true).firstOrNull { it.focused }
            if (f != null && winMatches(q, f)) {
                return "activated (alt+Tab): ${f.title}"
            }
        }

        // 5) 原生 Wayland 窗口：用 gi 拿到的几何点标题栏中心（不改内容）
        val win = giWindows().firstOrNull { winMatches(q, it) }
        if (win != null && win.w > 80 && win.h > 60) {
            val cx = win.x + win.w / 2
            val cy = win.y + 12
            val r = tap(cx, cy)
            if (!r.startsWith("ERROR")) return "activated (click titlebar): $title"
        }

        return "ERROR: Wayland 下无法直接聚焦「$title」（GNOME 扩展未安装，且它不是 XWayland 窗口）。" +
            "用 key(\"alt+Tab\") 切换，或点击它的窗口/任务栏图标。"
    }

    override fun typeText(text: String): String {
        if (tineOn) {
            if (text.any { it.code > 127 }) {
                return "ERROR: tine type 只支持 ASCII，中文请用 pasteText()"
            }
            val r = Tine.type(text)
            return if (r.startsWith("ERROR")) r else "typed ${text.length} chars"
        }
        return runCatching {
            val p = ProcessBuilder("xdotool", "type", "--clearmodifiers", "-").start()
            p.outputStream.use { it.write(text.toByteArray()) }
            if (!p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly(); return "ERROR: xdotool type 超时"
            }
            "typed ${text.length} chars"
        }.getOrDefault("ERROR: xdotool type 失败")
    }

    override fun paste(text: String): String {
        val set = setClipboard(text)
        if (set.startsWith("ERROR")) return set
        if (hasYdotool) {
            val r = run("ydotool", "key", "29:1", "47:1", "47:0", "29:0")  // ctrl+v
            if (!r.startsWith("ERROR")) return "pasted ${text.length} chars"
        }
        if (tineOn) {
            val r = Tine.key("ctrl+v")
            return if (r.startsWith("ERROR")) r else "pasted ${text.length} chars"
        }
        run("xdotool", "key", "--clearmodifiers", "ctrl+v")
        return "pasted ${text.length} chars"
    }

    override fun clipboard(): String {
        val wl = run("wl-paste", "--no-newline", timeoutMs = 4_000)
        if (wl.isNotBlank() && !wl.startsWith("ERROR")) return wl
        val x = run("xclip", "-selection", "clipboard", "-o", timeoutMs = 4_000)
        if (x.isNotBlank() && !x.startsWith("ERROR")) return x
        val xs = run("xsel", "-b", "-o", timeoutMs = 4_000)
        return if (xs.startsWith("ERROR")) "" else xs
    }

    override fun setClipboard(text: String): String {
        val wl = runCatching {
            val p = ProcessBuilder("wl-copy").start()
            p.outputStream.use { it.write(text.toByteArray()) }
            if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return "ERROR: wl-copy 超时" }
            "ok"
        }.getOrNull()
        if (wl == "ok") return "clipboard set"

        val x = runCatching {
            val p = ProcessBuilder("xclip", "-selection", "clipboard").start()
            p.outputStream.use { it.write(text.toByteArray()) }
            if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return "ERROR: xclip 超时" }
            "ok"
        }.getOrNull()
        if (x == "ok") return "clipboard set"
        return "ERROR: 没有可用的剪贴板工具（wl-copy / xclip）"
    }

    override fun clipboardImage(): ByteArray? {
        // 注意顺序：不能先 readBytes() 再 waitFor()。
        // readBytes() 会一直阻塞到流结束，wl-paste 卡住（剪贴板里没有 image/png
        // 时它可能挂住等 owner 响应）就永远走不到超时判断，整个 /api/paste-image
        // 请求跟着一起挂——用户看到的就是"粘贴没反应"。
        // 这里改成：后台线程读，主线程限时 waitFor，超时直接杀进程。
        fun grab(cmd: List<String>, timeoutSec: Long = 4): ByteArray? {
            val p = runCatching { ProcessBuilder(cmd).start() }.getOrNull() ?: return null
            val buf = java.io.ByteArrayOutputStream()
            val reader = Thread {
                runCatching { p.inputStream.use { it.copyTo(buf) } }
            }.apply { isDaemon = true; start() }
            // stderr 也要读掉，否则管道写满会把子进程卡死
            val drain = Thread {
                runCatching { p.errorStream.use { it.readBytes() } }
            }.apply { isDaemon = true; start() }
            val done = runCatching {
                p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            }.getOrDefault(false)
            if (!done) {
                runCatching { p.destroyForcibly() }
                AimLog.warn("clipboard.image.timeout", "cmd" to cmd.joinToString(" "))
                return null
            }
            reader.join(800)
            drain.join(200)
            val bytes = buf.toByteArray()
            if (bytes.isEmpty()) {
                AimLog.info("clipboard.image.empty", "cmd" to cmd.joinToString(" "),
                    "exit" to runCatching { p.exitValue() }.getOrDefault(-1))
                return null
            }
            return bytes
        }

        grab(listOf("wl-paste", "--type", "image/png"))?.let { return it }
        grab(listOf("xclip", "-selection", "clipboard", "-t", "image/png", "-o"))?.let { return it }
        return null
    }

    override fun key(combo: String): String {
        if (tineOn) {
            val r = Tine.key(combo)
            return if (r.startsWith("ERROR")) r else "key $combo"
        }
        val r = run("xdotool", "key", "--clearmodifiers", combo)
        return if (r.startsWith("ERROR")) r else "key $combo"
    }

    override fun launch(cmd: String): String = runCatching {
        ProcessBuilder("bash", "-lc", cmd).start()
        "launched: $cmd"
    }.getOrDefault("ERROR: 启动失败")
}

class WindowsPlatform : Platform {
    override val name = "windows"

    @Volatile private var proc: Process? = null
    /** activateWindow 成功后的前台窗口句柄；输入前用来防止发到错误窗口。 */
    @Volatile private var targetHandle: Long = 0L
    @Volatile private var elements: List<ScreenElement> = emptyList()

    override fun killCurrent(): String {
        val p = proc ?: return "noop"
        return runCatching {
            p.destroyForcibly()
            "killed ${p.pid()}"
        }.getOrDefault("kill failed")
    }

    override fun lastElements(): List<ScreenElement> = elements

    override fun registerElements(els: List<ScreenElement>) { elements = els }

    private fun runProcess(cmd: List<String>, timeoutMs: Long, charset: java.nio.charset.Charset = java.nio.charset.StandardCharsets.UTF_8): String = runCatching {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        proc = p
        val out = StringBuilder()
        val reader = Thread {
            runCatching { p.inputStream.bufferedReader(charset).forEachLine { out.appendLine(it) } }
        }.apply { isDaemon = true; start() }
        val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        proc = null
        if (!finished) {
            p.destroyForcibly()
            return "ERROR: 命令超时"
        }
        reader.join(500)
        out.toString().trim()
    }.getOrDefault("ERROR: 命令执行失败")

    /** 运行 resources/win 下的 PowerShell 脚本（避免 Kotlin 里转义 $）。 */
    private fun psFile(resource: String, vararg args: String, timeoutMs: Long = 40_000): String {
        val f = File.createTempFile("aaim-", ".ps1")
        val bytes = javaClass.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: return "ERROR: 缺少资源 $resource"
        // PowerShell 5.1 只有 UTF-8 BOM 才按 UTF-8 读脚本，否则中文注释/字符串会乱码
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        f.writeBytes(if (bytes.size >= 3 && bytes[0] == bom[0] && bytes[1] == bom[1] && bytes[2] == bom[2]) bytes else bom + bytes)
        val cmd = mutableListOf(
            "powershell", "-NoProfile", "-NonInteractive", "-STA", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
            "-File", f.absolutePath,
        )
        cmd.addAll(args)
        return try { runProcess(cmd, timeoutMs) } finally { f.delete() }
    }

    private fun pythonExe(): String {
        val home = System.getenv("AAIM_HOME")
        if (!home.isNullOrBlank()) {
            val p = File(home, "python\\python.exe")
            if (p.isFile) return p.absolutePath
        }
        return "python"
    }

    private fun ocrWithPython(png: ByteArray): Pair<String, List<ScreenElement>> {
        val img = File.createTempFile("aaim-ocr", ".png")
        img.writeBytes(png)
        val script = File.createTempFile("aaim-ocr", ".py")
        val res = javaClass.classLoader.getResourceAsStream("win/ocr.py")?.use { script.writeBytes(it.readBytes()) }
        if (res == null) {
            img.delete(); script.delete()
            return "ERROR: 缺少 win/ocr.py" to emptyList()
        }
        val out = runProcess(listOf(pythonExe(), script.absolutePath, img.absolutePath), 90_000)
        img.delete(); script.delete()
        if (out.startsWith("ERROR:")) return out to emptyList()
        if (out.contains("AAIM_OCR_ERROR")) {
            val msg = out.substringAfter("AAIM_OCR_ERROR:").lineSequence().firstOrNull()?.trim().orEmpty()
            return "ERROR: OCR 失败（$msg）。MSI 内置 Python 应带 rapidocr/onnxruntime" to emptyList()
        }
        val els = parseElementBlock(out)
        if (els.isEmpty()) return "（OCR 没识别到文字）" to emptyList()
        val text = els.joinToString("\n") { e -> "[${e.id}] ${e.name} (${e.x},${e.y} ${e.w}x${e.h})" }
        return text to els
    }

    override fun ocrElements(png: ByteArray): Pair<String, List<ScreenElement>> {
        val r = ocrWithPython(png)
        if (r.second.isNotEmpty()) elements = r.second
        return r
    }

    override fun screenOcr(): String {
        val png = screenshotPng() ?: return "ERROR: 截屏失败"
        val (text, els) = ocrWithPython(png)
        if (els.isNotEmpty()) elements = els
        return text
    }

    private fun ps(
        script: String,
        timeoutMs: Long = 40_000,
        charset: java.nio.charset.Charset = java.nio.charset.Charset.defaultCharset(),
    ): String = runCatching {
        // 不要用 -Command 传内联脚本：Windows 的参数解析会把 C# 里的
        // [DllImport("user32.dll")] 双引号吃掉，Add-Type 直接编译失败。
        // 落成临时 .ps1 再用 -File 执行，引号原样保留。
        val f = java.io.File.createTempFile("aaim-ps-", ".ps1")
        // PowerShell 5.1 只有看到 UTF-8 BOM 才按 UTF-8 读脚本
        f.writeText("\uFEFF" + script, Charsets.UTF_8)
        try {
            val p = ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-STA", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
                "-File", f.absolutePath,
            ).redirectErrorStream(true).start()
            proc = p
            val out = StringBuilder()
            val reader = Thread {
                runCatching { p.inputStream.bufferedReader(charset).forEachLine { out.appendLine(it) } }
            }.apply { isDaemon = true; start() }
            val finished = p.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            proc = null
            if (!finished) {
                p.destroyForcibly()
                "ERROR: PowerShell 超时"
            } else {
                reader.join(500)
                out.toString().trim()
            }
        } finally {
            f.delete()
            proc = null
        }
    }.getOrDefault("")

    override fun windows(): String {
        WinHelper.text("windows")?.takeIf { it.isNotBlank() }?.let { return it }
        return psFile("win/enum_windows.ps1", timeoutMs = 20_000)
    }

    override fun activeWindow(): String {
        WinHelper.text("active")?.takeIf { it.isNotBlank() }?.let { return it }
        return ps(
        "Add-Type -MemberDefinition '[DllImport(\"user32.dll\")] public static extern System.IntPtr GetForegroundWindow(); " +
            "[DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(System.IntPtr h, System.Text.StringBuilder s, int n);' " +
            "-Name W -Namespace W; " +
            "\$h=[W.W]::GetForegroundWindow(); \$sb=New-Object System.Text.StringBuilder 512; " +
            "[void][W.W]::GetWindowText(\$h,\$sb,512); \$sb.ToString()"
        )
    }

    override fun minimizeUi(): String =
        if (WinHelper.ok("minimize")) "minimized" else "noop"

    override fun restoreUi(): String =
        if (WinHelper.ok("restore")) "restored" else "noop"

    override fun describe(): String = buildString {
        appendLine("platform=windows")
        appendLine("python=" + pythonExe())
        val (tree, why) = uiaTree()
        appendLine("uia=" + if (tree != null) "ok" else "fail（$why）")
        appendLine("screen=" + size())
    }

    override fun clickElement(id: String): String {
        val t = id.trim().removePrefix("[").removeSuffix("]")
        val el = elements.findElement(t)
        if (el != null && el.actions.isNotEmpty()) {
            WinHelper.invoke(t)?.let { act ->
                return "activated (UIA${if (act.isBlank()) "" else " $act"}): ${el.name}"
            }
        }
        return super.clickElement(id)
    }

    private fun selfWindowWarning(tree: String): String {
        val first = tree.lineSequence().firstOrNull().orEmpty()
        return if (first.contains("Aaim", ignoreCase = true)) {
            "\n\n[注意] 当前前台是 Aaim 自己的窗口，不是目标应用；先 activateWindow(...) 或 minimizeSelf() 再读屏/截图。"
        } else ""
    }

    override fun readScreenText(): String {
        val started = System.currentTimeMillis()
        WinHelper.tree()?.let { (tree, els) ->
            elements = els
            val ms = System.currentTimeMillis() - started
            if (ms > 1_500) System.err.println("[aaim] win uia tree ${ms}ms")
            // 浏览器网页正文有时不在 UIA 树里；如果没有 Hyperlink，补一层 OCR，
            // 让标题/链接也能拿到 eN 坐标，避免只能靠肉眼估坐标 tap。
            val proc = WinHelper.text("activeproc").orEmpty().lowercase()
            val browser = proc in setOf("msedge", "chrome", "brave", "firefox", "opera", "vivaldi")
            if (browser && els.none { it.role.contains("hyperlink", ignoreCase = true) }) {
                val png = screenshotPng()
                if (png != null) {
                    val t0 = System.currentTimeMillis()
                    val (_, ocrEls) = ocrWithPython(png)
                    if (ocrEls.isNotEmpty()) {
                        val maxId = els.mapNotNull { it.id.removePrefix("e").toIntOrNull() }.maxOrNull() ?: 0
                        val mapped = ocrEls.mapIndexed { i, e -> e.copy(id = "e${maxId + i + 1}") }
                        elements = els + mapped
                        System.err.println("[aaim] win browser OCR augment: ${mapped.size} elements, ${System.currentTimeMillis() - t0}ms")
                        val extra = mapped.joinToString("\n") {
                            "[${it.id}] ${it.role} ${it.name} (${it.x},${it.y} ${it.w}x${it.h})"
                        }
                        return tree + "\n\n[网页 OCR 文本]\n" + extra + selfWindowWarning(tree)
                    }
                }
            }
            return tree + selfWindowWarning(tree)
        }
        // 旧的“每次起一个 PowerShell 走完整 UIA”在卡住的窗口上能跑 15–20 秒；
        // 常驻助手失败时直接走 OCR（约 2–4 秒），别让读屏拖到 20 秒。
        elements = emptyList()
        val ms = System.currentTimeMillis() - started
        val why = WinHelper.lastTreeError.ifBlank { "UIA 常驻助手不可用或超时" }
        System.err.println("[aaim] win uia helper failed after ${ms}ms ($why) -> OCR")
        val title = runCatching { activeWindow() }.getOrDefault("")
        val png = screenshotPng()
        if (png == null) {
            return "ERROR: 读屏失败（活动窗口: ${title.ifBlank { "（未知）" }}）：UIA 助手不可用，截图也失败"
        }
        val t0 = System.currentTimeMillis()
        val (text, els) = ocrWithPython(png)
        if (els.isNotEmpty()) elements = els
        System.err.println("[aaim] win OCR fallback ${System.currentTimeMillis() - t0}ms, ${els.size} elements")
        return buildString {
            appendLine("（$why；已退回截图 OCR）")
            appendLine("活动窗口: ${title.ifBlank { "（未知窗口）" }}")
            appendLine("--- OCR ---")
            append(if (text.isBlank()) "（OCR 没识别到文字）" else text)
            appendLine()
            appendLine("提示：OCR 编号可直接 clickElement；没有编号时只能按坐标点。")
        }.trim() + if (title.contains("Aaim", ignoreCase = true)) {
            "\n\n[注意] 当前前台是 Aaim 自己的窗口，不是目标应用；先 activateWindow(...) 或 minimizeSelf() 再读屏/截图。"
        } else ""
    }

    override fun readAllA11y(app: String?): String {
        val out = psFile("win/uia_all.ps1", timeoutMs = 15_000)
        if (out.startsWith("ERROR:")) return readScreenText()
        val begin = out.indexOf("AAIM_UIA_ALL_BEGIN")
        if (begin >= 0) {
            val els = parseElementBlock(out)
            if (els.isNotEmpty()) elements = els
            val body = out.substring(begin + "AAIM_UIA_ALL_BEGIN".length)
                .substringBefore("AAIM_ELEM_BEGIN").trim()
            if (body.isNotBlank()) {
                return body + "\n\n（UIA 全桌面，最多 1200 节点 / 8 秒；[eN] 可直接 clickElement）"
            }
        }
        return readScreenText()
    }

    override fun clipboardImage(): ByteArray? {
        val tmp = File.createTempFile("aaim-clip", ".png")
        val out = ps(
            "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; " +
                "\$img=[System.Windows.Forms.Clipboard]::GetImage(); " +
                "if (\$null -eq \$img) { 'NOIMAGE' } else { " +
                "\$img.Save('${tmp.absolutePath.replace("\\", "\\\\")}',[System.Drawing.Imaging.ImageFormat]::Png); 'OK' }"
        )
        val bytes = if (out.contains("OK") && tmp.length() > 0) tmp.readBytes() else null
        tmp.delete()
        return bytes
    }

    /** 返回 控件树 to 空串，或 null to 降级原因。 */
    private fun uiaTree(): Pair<String?, String> {
        val out = ps(
            WINDOWS_UIA_SCRIPT,
            timeoutMs = 40_000,
            charset = java.nio.charset.StandardCharsets.UTF_8,
        )
        if (out.startsWith("ERROR:")) return null to out
        val errLine = out.lineSequence().firstOrNull { it.contains("AAIM_UIA_ERROR:") }
        if (errLine != null) {
            val msg = errLine.substringAfter("AAIM_UIA_ERROR:").trim()
            return null to msg.ifBlank { "UIAutomation 读取失败" }
        }
        val begin = out.indexOf("AAIM_UIA_BEGIN")
        if (begin < 0) {
            return null to if (out.isBlank()) {
                "PowerShell 无输出（UIAutomation 不可用？）"
            } else {
                "UIAutomation 没有返回控件树"
            }
        }
        val body = out.substring(begin + "AAIM_UIA_BEGIN".length).trim()
        if (body.isBlank()) return null to "UIAutomation 控件树为空"
        return body to ""
    }

    override fun screenshotPng(): ByteArray? {
        val tmp = File.createTempFile("aaim-shot", ".png")
        if (WinHelper.ok("screenshot", "path" to JsonPrimitive(tmp.absolutePath)) && tmp.length() > 0) {
            val b = tmp.readBytes(); tmp.delete(); return b
        }
        val ok = ps(
            "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; " +
                "\$b=[System.Windows.Forms.SystemInformation]::VirtualScreen; " +
                "\$bmp=New-Object System.Drawing.Bitmap \$b.Width,\$b.Height; " +
                "\$g=[System.Drawing.Graphics]::FromImage(\$bmp); " +
                "\$g.CopyFromScreen(\$b.Location,[System.Drawing.Point]::Empty,\$b.Size); " +
                "\$bmp.Save('${tmp.absolutePath.replace("\\", "\\\\")}',[System.Drawing.Imaging.ImageFormat]::Png)"
        )
        val b = if (tmp.isFile && tmp.length() > 0) tmp.readBytes() else null
        tmp.delete()
        return b
    }

    override fun tap(x: Int, y: Int): String {
        foregroundCheck()?.let { return it }
        if (WinHelper.ok("click", "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))) return "clicked ($x,$y)"
        val r = ps(
            "Add-Type -AssemblyName System.Windows.Forms; " +
                "[System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point($x,$y); " +
                "Add-Type -MemberDefinition '[DllImport(\"user32.dll\")] public static extern void mouse_event(int f,int x,int y,int d,int e);' -Name U -Namespace W; " +
                "[W.U]::mouse_event(2,0,0,0,0); [W.U]::mouse_event(4,0,0,0,0); 'ok'"
        )
        return if (r.contains("ok")) "clicked ($x,$y)" else "ERROR: 点击失败（$r）"
    }

    private fun escapeSendKeys(text: String): String = buildString {
        for (c in text) {
            when (c) {
                '+', '^', '%', '~', '(', ')' -> { append('{'); append(c); append('}') }
                '{' -> append("{{}")
                '}' -> append("{}}")
                else -> append(c)
            }
        }
    }

    private fun foregroundCheck(): String? {
        if (targetHandle == 0L) return null
        val h = WinHelper.text("foreground")?.trim()?.toLongOrNull() ?: return null
        if (h != targetHandle) {
            return "ERROR: 前台窗口已不是刚才激活的窗口（句柄 $h ≠ $targetHandle），未发送输入；请重新 activateWindow"
        }
        return null
    }

    override fun typeText(text: String): String {
        foregroundCheck()?.let { return it }
        if (text.any { it.code > 127 }) {
            return "ERROR: SendKeys 只能输入 ASCII，中文请用 pasteText()"
        }
        val payload = escapeSendKeys(text)
        if (WinHelper.ok("type", "keys" to JsonPrimitive(payload))) return "typed ${text.length} chars"
        val r = ps("Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('$payload'); 'ok'")
        return if (r.contains("ok")) "typed ${text.length} chars" else "ERROR: 输入失败（$r）"
    }

    /** 把 'ctrl+s' / 'enter' 这类写法翻译成 SendKeys 语法。 */
    private fun sendKeys(combo: String): String {
        val named = mutableMapOf(
            "enter" to "{ENTER}", "return" to "{ENTER}", "esc" to "{ESC}", "escape" to "{ESC}",
            "tab" to "{TAB}", "space" to " ", "backspace" to "{BACKSPACE}",
            "delete" to "{DEL}", "del" to "{DEL}", "insert" to "{INSERT}",
            "up" to "{UP}", "down" to "{DOWN}", "left" to "{LEFT}", "right" to "{RIGHT}",
            "home" to "{HOME}", "end" to "{END}", "pageup" to "{PGUP}", "pagedown" to "{PGDN}",
        )
        for (i in 1..12) named["f$i"] = "{F$i}"
        val parts = combo.split('+').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (parts.size == 1) return named[parts[0]] ?: parts[0]
        val mods = parts.dropLast(1).joinToString("") {
            when (it) {
                "ctrl" -> "^"; "alt" -> "%"; "shift" -> "+"
                else -> ""
            }
        }
        val key = parts.last()
        return mods + (named[key] ?: key)
    }

    override fun key(combo: String): String {
        foregroundCheck()?.let { return it }
        if (combo.contains("win", ignoreCase = true)) {
            return "ERROR: Windows 键无法用 SendKeys 发送，请改用其他快捷键"
        }
        val translated = sendKeys(combo)
        if (WinHelper.ok("key", "keys" to JsonPrimitive(translated))) return "key $combo"
        val r = ps("Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('$translated')")
        return if (r.startsWith("ERROR")) r else "key $combo"
    }

    override fun doubleClick(x: Int, y: Int): String {
        foregroundCheck()?.let { return it }
        if (WinHelper.ok("double", "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))) return "double ($x,$y)"
        val r = ps(
            "Add-Type -AssemblyName System.Windows.Forms; " +
                "[System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point($x,$y); " +
                "Add-Type -MemberDefinition '[DllImport(\"user32.dll\")] public static extern void mouse_event(int f,int x,int y,int d,int e);' -Name U2 -Namespace W2; " +
                "[W2.U2]::mouse_event(2,0,0,0,0);[W2.U2]::mouse_event(4,0,0,0,0);[W2.U2]::mouse_event(2,0,0,0,0);[W2.U2]::mouse_event(4,0,0,0,0);'ok'"
        )
        return if (r.contains("ok")) "double ($x,$y)" else "ERROR: 双击失败（$r）"
    }

    override fun rightClick(x: Int, y: Int): String {
        foregroundCheck()?.let { return it }
        if (WinHelper.ok("right", "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))) return "right ($x,$y)"
        val r = ps(
            "Add-Type -AssemblyName System.Windows.Forms; " +
                "[System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point($x,$y); " +
                "Add-Type -MemberDefinition '[DllImport(\"user32.dll\")] public static extern void mouse_event(int f,int x,int y,int d,int e);' -Name U3 -Namespace W3; " +
                "[W3.U3]::mouse_event(8,0,0,0,0);[W3.U3]::mouse_event(16,0,0,0,0);'ok'"
        )
        return if (r.contains("ok")) "right ($x,$y)" else "ERROR: 右键失败（$r）"
    }

    override fun move(x: Int, y: Int): String {
        if (WinHelper.ok("move", "x" to JsonPrimitive(x), "y" to JsonPrimitive(y))) return "moved ($x,$y)"
        val r = ps(
            "Add-Type -AssemblyName System.Windows.Forms; " +
                "[System.Windows.Forms.Cursor]::Position=New-Object System.Drawing.Point($x,$y); 'ok'"
        )
        return if (r.contains("ok")) "moved ($x,$y)" else "ERROR: 移动失败（$r）"
    }

    override fun pos(): String = ps(
        "Add-Type -AssemblyName System.Windows.Forms; " +
            "'{0},{1}' -f [System.Windows.Forms.Cursor]::Position.X,[System.Windows.Forms.Cursor]::Position.Y"
    )

    override fun size(): String = ps(
        "Add-Type -AssemblyName System.Windows.Forms; " +
            "\$b=[System.Windows.Forms.SystemInformation]::VirtualScreen; " +
            "'{0} {1}' -f \$b.Width,\$b.Height"
    )

    override fun scroll(amount: Int): String {
        foregroundCheck()?.let { return it }
        if (WinHelper.ok("scroll", "n" to JsonPrimitive(amount))) return "scrolled $amount"
        val d = if (amount >= 0) 120 else -120
        val n = kotlin.math.abs(amount).coerceIn(1, 20)
        val r = ps("Add-Type -AssemblyName System.Windows.Forms; " +
            "Add-Type -MemberDefinition '[DllImport(\"user32.dll\")] public static extern void mouse_event(int f,int x,int y,int d,int e);' -Name U4 -Namespace W4; " +
            "1..$n | ForEach-Object { [W4.U4]::mouse_event(0x0800,0,0,$d,0) }; 'ok'")
        return if (r.contains("ok")) "scrolled $amount" else "ERROR: 滚动失败（$r）"
    }

    override fun activate(title: String): String {
        val out = psFile("win/activate.ps1", title, timeoutMs = 15_000)
        val line = out.lineSequence().map { it.trim() }.firstOrNull {
            it.startsWith("OK") || it.startsWith("FAILED") || it.startsWith("AMBIGUOUS") ||
                it.startsWith("NOTFOUND") || it.startsWith("ERROR:")
        } ?: out.trim()
        return when {
            line.startsWith("OK") -> {
                val rest = line.substringAfter('\t')
                val parts = line.split('\t')
                targetHandle = parts.lastOrNull()?.trim()?.toLongOrNull() ?: 0L
                "activated: " + rest.substringBefore('\t').ifBlank { title }
            }
            line.startsWith("AMBIGUOUS") -> {
                targetHandle = 0L
                "ERROR: 「$title」匹配到多个窗口：" + line.substringAfter('\t').trim() +
                    "；请用更完整的标题或进程名"
            }
            line.startsWith("FAILED") -> {
                targetHandle = 0L
                val actual = line.split('\t').getOrNull(2).orEmpty()
                "ERROR: 无法把「$title」切到前台（当前前台：${actual.ifBlank { "未知" }}）。" +
                    "已停止，避免按键发到错误窗口"
            }
            line.startsWith("NOTFOUND") -> {
                targetHandle = 0L
                "ERROR: 没找到窗口「$title」（可用 listWindows 看准确标题/进程名）"
            }
            else -> {
                targetHandle = 0L
                "ERROR: 激活失败：$line"
            }
        }
    }
    override fun paste(text: String): String {
        foregroundCheck()?.let { return it }
        val set = setClipboard(text)
        if (set.startsWith("ERROR")) return set
        if (WinHelper.ok("key", "keys" to JsonPrimitive("^v"))) return "pasted ${text.length} chars"
        ps("Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('^v')")
        return "pasted ${text.length} chars"
    }

    override fun setClipboard(text: String): String {
        val f = File.createTempFile("aaim-clip", ".txt")
        return try {
            // 用 UTF-8 文件而不是 stdin：PowerShell 的 InputEncoding 在中文 Windows 上
            // 默认不是 UTF-8，直接写字节会把中文变成乱码。
            f.writeText(text, Charsets.UTF_8)
            val r = psFile("win/set_clipboard.ps1", f.absolutePath, timeoutMs = 10_000)
            if (r.startsWith("ERROR")) r else "clipboard set"
        } catch (e: Exception) {
            "ERROR: 设置剪贴板失败：${e.message}"
        } finally {
            f.delete()
        }
    }

    override fun clipboard(): String {
        val f = File.createTempFile("aaim-clip", ".txt")
        return try {
            val r = psFile("win/get_clipboard.ps1", f.absolutePath, timeoutMs = 10_000)
            if (r.startsWith("ERROR") || !f.isFile) "" else f.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        } finally {
            f.delete()
        }
    }

    override fun launch(cmd: String): String =
        runCatching { ProcessBuilder("cmd", "/c", "start", "", cmd).start(); "launched: $cmd" }
            .getOrDefault("ERROR: 启动失败")
}
