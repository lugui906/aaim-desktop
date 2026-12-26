package aaim

import kotlinx.serialization.json.*
import java.io.BufferedWriter
import java.io.File
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Windows 隐藏桌面（后台点击）助手。
 *
 * CreateDesktopW + CreateProcessW 把目标程序放进隔离桌面；截图用 PrintWindow，
 * 输入用 PostMessage，不碰用户的前台桌面，也不使用 SendInput。
 */
object HiddenDesktop {

    private var proc: Process? = null
    private var writer: BufferedWriter? = null
    private var script: File? = null
    private var helperExe: File? = null
    private var tempDoc: File? = null
    private val lines = LinkedBlockingQueue<String>()
    private val lastErr = StringBuilder()
    @Volatile private var nextStartTry = 0L

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    fun available(): Boolean = isWindows()

    @Synchronized
    private fun startHelper(): Boolean {
        if (!isWindows()) return false
        if (proc?.isAlive == true && writer != null) return true
        if (System.currentTimeMillis() < nextStartTry) return false
        shutdown()
        synchronized(lastErr) { lastErr.setLength(0) }

        // 优先用编译好的 C# 助手（win/hdauto.exe）：更快，且支持 UIAutomation / 打包应用；
        // 资源不存在或启动失败时回退到 PowerShell 版 hidden_desktop.ps1。
        var ok = runCatching { startExeHelper() }.getOrDefault(false)
        if (!ok) {
            runCatching { stopProcessOnly() }
            ok = runCatching { startScriptHelper() }.getOrDefault(false)
        }
        if (!ok) {
            val why = synchronized(lastErr) { lastErr.toString().trim().takeLast(1200) }
            System.err.println("[aaim] hidden desktop helper start failed: ${why.ifBlank { "ping timeout" }}")
            nextStartTry = System.currentTimeMillis() + 20_000
            shutdown()
        } else {
            nextStartTry = 0L
        }
        return ok
    }

    /** 把 JSON 行协议接到一个已经启动的子进程上。 */
    private fun attach(p: Process) {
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
                        if (lastErr.length > 3000) lastErr.delete(0, lastErr.length - 3000)
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun pingHelper(): Boolean {
        val req = buildJsonObject { put("cmd", "ping") }
        writer?.write(req.toString()); writer?.newLine(); writer?.flush()
        return nextJson(15_000)?.get("ok")?.jsonPrimitive?.booleanOrNull == true
    }

    private fun startExeHelper(): Boolean {
        val res = HiddenDesktop::class.java.classLoader.getResourceAsStream("win/hdauto.exe") ?: return false
        val f = File.createTempFile("aaim-hdauto", ".exe")
        res.use { f.writeBytes(it.readBytes()) }
        runCatching { f.setExecutable(true) }
        helperExe = f
        attach(ProcessBuilder(f.absolutePath, "serve").redirectErrorStream(false).start())
        return pingHelper()
    }

    private fun startScriptHelper(): Boolean {
        val res = runCatching {
            HiddenDesktop::class.java.classLoader.getResourceAsStream("win/hidden_desktop.ps1")
        }.getOrNull() ?: return false
        val f = File.createTempFile("aaim-hidden", ".ps1")
        val bytes = res.use { it.readBytes() }
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        f.writeBytes(if (bytes.size >= 3 && bytes[0] == bom[0] && bytes[1] == bom[1] && bytes[2] == bom[2]) bytes else bom + bytes)
        script = f
        attach(
            ProcessBuilder(
                "powershell", "-NoProfile", "-NonInteractive", "-STA", "-WindowStyle", "Hidden",
                "-ExecutionPolicy", "Bypass", "-File", f.absolutePath,
            ).redirectErrorStream(false).start()
        )
        return pingHelper()
    }

    private fun stopProcessOnly() {
        runCatching { writer?.close() }
        writer = null
        runCatching { proc?.destroyForcibly() }
        proc = null
        lines.clear()
    }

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
    private fun call(cmd: String, vararg args: Pair<String, JsonElement>, timeoutMs: Long = 60_000): JsonObject? {
        if (!startHelper()) return null
        val w = writer ?: return null
        val req = buildJsonObject {
            put("cmd", cmd)
            args.forEach { (k, v) -> put(k, v) }
        }
        return try {
            w.write(req.toString()); w.newLine(); w.flush()
            val res = nextJson(timeoutMs)
            if (res == null) {
                System.err.println("[aaim] hidden desktop command timeout: $cmd")
                shutdown()
            }
            res
        } catch (t: Throwable) {
            shutdown()
            null
        }
    }

    private fun windowsText(o: JsonObject?): String {
        val arr = o?.get("windows") as? JsonArray ?: return ""
        return arr.mapNotNull { it as? JsonObject }.joinToString("\n") { w ->
            val title = w["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val cls = w["class"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val pid = w["pid"]?.jsonPrimitive?.intOrNull ?: 0
            val x = w["x"]?.jsonPrimitive?.intOrNull ?: 0
            val y = w["y"]?.jsonPrimitive?.intOrNull ?: 0
            val ww = w["w"]?.jsonPrimitive?.intOrNull ?: 0
            val hh = w["h"]?.jsonPrimitive?.intOrNull ?: 0
            "- $title [$cls] pid=$pid (${x},${y} ${ww}x${hh})"
        }
    }

    fun start(exe: String, args: String): String {
        if (!isWindows()) return "ERROR: 隐藏桌面只支持 Windows"
        val realExe = exe.ifBlank { "notepad.exe" }
        var realArgs = args
        // 记事本会恢复上次的标签页；给它一个专属文件，标题里带文件名，才能认准新窗口
        val isNotepad = realExe.equals("notepad", true) || realExe.equals("notepad.exe", true)
        if (isNotepad && realArgs.isBlank()) {
            val f = File.createTempFile("aaim-note-", ".txt")
            runCatching { tempDoc?.delete() }
            tempDoc = f
            realArgs = "\"" + f.absolutePath + "\""
        }
        val r = call(
            "start",
            "exe" to JsonPrimitive(realExe),
            "args" to JsonPrimitive(realArgs),
            timeoutMs = 30_000,
        ) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "启动失败")
        }
        val pid = r["pid"]?.jsonPrimitive?.intOrNull ?: 0
        val wins = windowsText(r)
        return "隐藏桌面已启动，pid=$pid\n" + (wins.ifBlank { "（还没有窗口）" }) +
            "\n用 hiddenShot 截图，坐标按截图来。"
    }

    fun windows(): String {
        if (!isWindows()) return "ERROR: 隐藏桌面只支持 Windows"
        val r = call("windows", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        val wins = windowsText(r)
        return if (wins.isBlank()) "（隐藏桌面没有窗口）" else wins
    }

    data class Shot(
        val png: ByteArray,
        val width: Int,
        val height: Int,
        val offsetX: Int,
        val offsetY: Int,
        val windows: String,
        val blank: Boolean = false,
    )

    fun shot(): Shot? {
        if (!isWindows()) return null
        val r = call("shot", timeoutMs = 60_000) ?: return null
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
        val b64 = r["png"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val png = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
        return Shot(
            png = png,
            width = r["width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = r["height"]?.jsonPrimitive?.intOrNull ?: 0,
            offsetX = r["offsetX"]?.jsonPrimitive?.intOrNull ?: 0,
            offsetY = r["offsetY"]?.jsonPrimitive?.intOrNull ?: 0,
            windows = windowsText(r),
            blank = r["blank"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    /** 渲染空白时的分级降级：换截图方式 → 隐藏桌面重启(关GPU) → 落用户桌面底层不抢焦点。 */
    fun fallback(): String {
        val r = call("fallback", timeoutMs = 90_000) ?: return "ERROR: 隐藏桌面助手不可用"
        val ok = r["ok"]?.jsonPrimitive?.booleanOrNull == true
        val level = r["level"]?.jsonPrimitive?.intOrNull ?: 0
        val method = r["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val mode = r["mode"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val focusKept = r["focusKept"]?.jsonPrimitive?.booleanOrNull
        val log = (r["log"] as? JsonArray)?.joinToString(" / ") { it.jsonPrimitive.contentOrNull.orEmpty() }.orEmpty()
        if (!ok) {
            val hint = r["hint"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return "渲染仍不可用（level=$level）。$hint\n过程：$log"
        }
        val what = when (level) {
            0 -> "当前截图方式可用，无需降级"
            1 -> "已切换到 bitblt 截图"
            2 -> "已在隐藏桌面重启（Chromium 已关 GPU）"
            3 -> "已落到用户桌面底层（未抢焦点）"
            else -> "level=$level"
        }
        return "渲染恢复：$what（method=$method, mode=$mode）" +
            (if (focusKept == false) "\n注意：检查到前台窗口变了，可能有抢焦点风险" else "") +
            "\n过程：$log"
    }

    /** 重启当前目标；Chromium/Electron 会自动加 --disable-gpu 等参数。 */
    fun restart(gpuOff: Boolean = true): String {
        val r = call("restart", "gpuOff" to JsonPrimitive(if (gpuOff) 1 else 0), timeoutMs = 45_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "重启后没有窗口")
        }
        val flags = r["gpuFlags"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val pid = r["pid"]?.jsonPrimitive?.intOrNull ?: 0
        return "已重启目标（pid=$pid）" + (if (flags.isBlank()) "" else "，附加参数：$flags")
    }

    private fun diffText(r: JsonObject): String {
        val d = r["diff"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        return String.format(java.util.Locale.US, "%.1f%%", d * 100.0)
    }

    fun click(x: Int, y: Int): String {
        if (!isWindows()) return "ERROR: 隐藏桌面只支持 Windows"
        val r = call(
            "click",
            "x" to JsonPrimitive(x),
            "y" to JsonPrimitive(y),
            timeoutMs = 30_000,
        ) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "点击失败")
        }
        val text = r["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return "已点击 ($x,$y)，画面变化 ${diffText(r)}" + if (text.isBlank()) "" else "，控件文本：$text"
    }

    fun type(text: String): String {
        if (!isWindows()) return "ERROR: 隐藏桌面只支持 Windows"
        val r = call("type", "text" to JsonPrimitive(text), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "输入失败")
        }
        val got = r["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return "已输入 ${text.length} 字，画面变化 ${diffText(r)}" +
            if (got.isBlank()) "" else "\n控件当前文本：$got"
    }

    fun key(combo: String): String {
        if (!isWindows()) return "ERROR: 隐藏桌面只支持 Windows"
        val r = call("key", "combo" to JsonPrimitive(combo), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "按键失败")
        }
        val got = r["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return "已发送 $combo，画面变化 ${diffText(r)}" +
            if (got.isBlank()) "" else "\n控件当前文本：$got"
    }

    fun stopTarget(): String {
        val r = call("stop", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        runCatching { tempDoc?.delete() }
        tempDoc = null
        return if (r["ok"]?.jsonPrimitive?.booleanOrNull == true) "隐藏桌面已关闭"
        else "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "关闭失败")
    }

    // ---------------------------------------------------------- Store / MSIX
    // UWP-only 应用没有 exe 入口、AUMID 激活会被系统拒绝，只能走兼容模式：
    // shell 激活 + 窗口压到 z 序底层（不抢焦点）+ PrintWindow 截图 + UIAutomation 操作。

    fun storeOpen(aumid: String): String {
        if (!isWindows()) return "ERROR: 只支持 Windows"
        val r = call("store_open", "aumid" to JsonPrimitive(aumid), timeoutMs = 45_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "启动失败")
        }
        val title = r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val hwnd = r["hwnd"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return "商店应用已启动：$title ($hwnd)\n窗口已压到 z 序底层，不抢前台焦点。用 storeDump 看控件，用 storeInvoke 操作。"
    }

    fun storeDump(depth: Int = 4): String {
        val r = call("store_dump", "depth" to JsonPrimitive(depth.coerceIn(1, 8)), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "读取控件树失败")
        }
        val arr = r["tree"] as? JsonArray ?: return "（没有控件）"
        return arr.joinToString("\n") { it.jsonPrimitive.contentOrNull.orEmpty() }
    }

    fun storeInvoke(automationId: String, name: String, stateId: String): String {
        if (automationId.isBlank() && name.isBlank()) return "ERROR: 需要 automationId 或 name"
        val args = ArrayList<Pair<String, JsonElement>>()
        if (automationId.isNotBlank()) args.add("automationId" to JsonPrimitive(automationId))
        if (name.isNotBlank()) args.add("name" to JsonPrimitive(name))
        if (stateId.isNotBlank()) args.add("stateId" to JsonPrimitive(stateId))
        val r = call("store_invoke", *args.toTypedArray(), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "操作失败")
        }
        val diff = (r["diff"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 100.0
        val state = r["state"]?.jsonPrimitive?.contentOrNull
        val pct = String.format(java.util.Locale.US, "%.1f", diff)
        return "已操作「${r["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}」，画面变化 ${pct}%" +
            (if (state.isNullOrBlank()) "" else "\n状态：$state")
    }

    fun storeState(id: String): String {
        val r = call("store_state", "id" to JsonPrimitive(id), timeoutMs = 20_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "读取失败")
        }
        return r["name"]?.jsonPrimitive?.contentOrNull ?: "(空)"
    }

    fun storeShot(): Shot? {
        val r = call("store_shot", timeoutMs = 60_000) ?: return null
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) return null
        val b64 = r["png"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val png = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
        return Shot(
            png = png,
            width = r["width"]?.jsonPrimitive?.intOrNull ?: 0,
            height = r["height"]?.jsonPrimitive?.intOrNull ?: 0,
            offsetX = 0,
            offsetY = 0,
            windows = "",
        )
    }

    fun storeStop(): String {
        val r = call("store_close", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        return if (r["ok"]?.jsonPrimitive?.booleanOrNull == true) "商店应用窗口已关闭" else "ERROR: 关闭失败"
    }

    // ---------------------------------------------------------- 前后台切换 / OCR

    /** 把隐藏桌面切到前台，让用户看到并操作（扫码等）；用完调 hide()。 */
    fun show(): String {
        val r = call("show", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "切换前台失败")
        }
        return "隐藏桌面已切到前台，用户现在能看到并操作。用完调 hiddenHide 切回去。"
    }

    fun hide(): String {
        val r = call("hide", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "切回失败")
        }
        return "已切回用户桌面"
    }

    data class OcrHit(val text: String, val x: Int, val y: Int, val w: Int, val h: Int)

    /** 列出隐藏桌面窗口的 UIA 控件树（用于找 PostMessage 点不到、快捷键也不生效的按钮/菜单）。 */
    fun uiaDump(depth: Int = 5): String {
        val r = call("uia_dump", "depth" to JsonPrimitive(depth.coerceIn(1, 8)), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "读取控件树失败")
        }
        val arr = r["tree"] as? JsonArray ?: return "（没有控件）"
        return arr.joinToString("\n") { it.jsonPrimitive.contentOrNull.orEmpty() }
    }

    /** 按 AutomationId 或控件名触发控件（UIA Invoke）。适合 PostMessage 快捷键不生效的 WinUI3 应用。 */
    fun uiaInvoke(automationId: String, name: String): String {
        if (automationId.isBlank() && name.isBlank()) return "ERROR: 需要 automationId 或 name"
        val args = ArrayList<Pair<String, JsonElement>>()
        if (automationId.isNotBlank()) args.add("automationId" to JsonPrimitive(automationId))
        if (name.isNotBlank()) args.add("name" to JsonPrimitive(name))
        val r = call("uia_invoke", *args.toTypedArray(), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val err = r["error"]?.jsonPrimitive?.contentOrNull ?: "触发失败"
            val hint = r["hint"]?.jsonPrimitive?.contentOrNull
            return if (r["status"]?.jsonPrimitive?.contentOrNull == "rejected")
                "拒绝执行：$err\n${hint.orEmpty()}"
            else "ERROR: $err"
        }
        val diff = (r["diff"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 100.0
        val pct = String.format(java.util.Locale.US, "%.1f", diff)
        return "已触发「${r["name"]?.jsonPrimitive?.contentOrNull.orEmpty()}」，画面变化 ${pct}%"
    }

    /** 单实例应用：接管用户桌面上已经在运行的窗口（压到底层、不抢焦点）。 */
    fun adopt(exe: String, title: String, hwnd: String): String {
        val args = ArrayList<Pair<String, JsonElement>>()
        if (exe.isNotBlank()) args.add("exe" to JsonPrimitive(exe))
        if (title.isNotBlank()) args.add("title" to JsonPrimitive(title))
        if (hwnd.isNotBlank()) args.add("hwnd" to JsonPrimitive(hwnd))
        if (args.isEmpty()) return "ERROR: 需要 exe 或 title"
        val r = call("adopt", *args.toTypedArray(), timeoutMs = 20_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "接管失败")
        }
        val t = r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val kept = r["focusKept"]?.jsonPrimitive?.booleanOrNull == true
        return "已接管「$t」（压到底层，焦点" + (if (kept) "未被打扰" else "被切换过，已尝试还原") + "）"
    }

    /** 彻底重启一个已在运行的应用（清掉托盘/挂死实例），在用户桌面底层起来，不抢焦点。 */
    fun restartApp(exe: String, args: String): String {
        val r = call(
            "restart_app",
            "exe" to JsonPrimitive(exe),
            "args" to JsonPrimitive(args),
            timeoutMs = 45_000,
        ) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "重启失败")
        }
        val title = r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val killed = r["killed"]?.jsonPrimitive?.intOrNull ?: 0
        val kept = r["focusKept"]?.jsonPrimitive?.booleanOrNull == true
        return "已重启（清掉 $killed 个旧进程），窗口「$title」在桌面底层，焦点" +
            (if (kept) "未被打扰" else "被切换过，已尝试还原")
    }

    /** 最后手段：把接管的窗口提到前台（会抢焦点）。 */
    fun bringToFront(): String {
        val r = call("bring_front", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "提前台失败")
        }
        val title = r["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val fg = r["foreground"]?.jsonPrimitive?.booleanOrNull == true
        return "已把「$title」提到前台" + (if (fg) "" else "（系统拦截了前台切换，可能仍在后台）")
    }

    /** 双击（有些列表/树需要）。 */
    fun doubleClick(x: Int, y: Int): String {
        val r = call("dblclick", "x" to JsonPrimitive(x), "y" to JsonPrimitive(y), timeoutMs = 15_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "双击失败")
        }
        val diff = (r["diff"]?.jsonPrimitive?.doubleOrNull ?: 0.0) * 100.0
        val pct = String.format(java.util.Locale.US, "%.1f", diff)
        return "已双击 ($x,$y)，画面变化 $pct%"
    }

    /** 文件选择/保存对话框：填路径并确认。标准 #32770 走 UIA，Qt 自绘对话框回退为字符注入。 */    fun fileDialog(path: String): String {
        val r = call("file_dialog", "path" to JsonPrimitive(path), timeoutMs = 30_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            val err = r["error"]?.jsonPrimitive?.contentOrNull ?: "文件选择失败"
            val hint = r["hint"]?.jsonPrimitive?.contentOrNull
            return if (r["status"]?.jsonPrimitive?.contentOrNull == "self_drawn")
                "hiddenFileDialog 不适用：$err\n${hint.orEmpty()}"
            else "ERROR: $err"
        }
        val win = r["window"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val method = r["method"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val clicked = r["clicked"]?.jsonPrimitive?.booleanOrNull == true
        val note = r["note"]?.jsonPrimitive?.contentOrNull.orEmpty()
        return "已在「$win」填入路径（$method），" + (if (clicked) "并点了确认" else "并发送了回车") +
            (if (note.isNotBlank()) "\n$note" else "")
    }

    /** 展开菜单并列出条目（WinUI3 的菜单项在弹层窗口里，uiaDump 看不到）。 */    fun menuOpen(name: String): String {
        val r = call("uia_menu", "name" to JsonPrimitive(name), timeoutMs = 20_000)
            ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "展开菜单失败")
        }
        val arr = r["items"] as? JsonArray ?: return "菜单「$name」已展开，没有条目"
        if (arr.isEmpty()) return "菜单「$name」已展开，没有找到条目"
        return "菜单「$name」条目（用 hiddenInvoke(name=...) 触发）：\n" +
            arr.joinToString("\n") { "  " + it.jsonPrimitive.contentOrNull.orEmpty() }
    }

    fun storeShow(): String {
        val r = call("store_show", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "置顶失败")
        }
        return "商店应用已提到前台（需要用户扫码/确认时用），用完调 storeHide。"
    }

    fun storeHide(): String {
        val r = call("store_hide", timeoutMs = 15_000) ?: return "ERROR: 隐藏桌面助手不可用"
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: " + (r["error"]?.jsonPrimitive?.contentOrNull ?: "隐藏失败")
        }
        return "商店应用已压回最底层"
    }

    @Synchronized
    fun shutdown() {
        // 先让 C# 侧 TerminateProcess/CloseDesktop，避免把目标程序留在隐藏桌面上。
        runCatching {
            val w = writer
            if (w != null && proc?.isAlive == true) {
                w.write("{\"cmd\":\"stop\"}"); w.newLine(); w.flush()
                nextJson(1500)
            }
        }
        runCatching { writer?.close() }
        writer = null
        runCatching { proc?.destroyForcibly() }
        proc = null
        runCatching { script?.delete() }
        script = null
        runCatching { helperExe?.delete() }
        helperExe = null
        runCatching { tempDoc?.delete() }
        tempDoc = null
        lines.clear()
    }
}
