package aaim

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 跨平台系统通知：心跳/自动化结果、主动消息等需要提醒用户时调用。
 *
 *  - Linux  ：notify-send（libnotify）→ gdbus 调用 org.freedesktop.Notifications → zenity 兜底
 *  - Windows：PowerShell WinRT Toast（Win10/11 通知中心），失败退回 NotifyIcon 气泡
 *  - macOS  ：osascript display notification
 *
 * 作为 systemd 用户服务运行时，环境里可能缺 DBUS_SESSION_BUS_ADDRESS，
 * 这里会自动补上 /run/user/<uid>/bus。
 */
object SystemNotify {
    data class Result(val ok: Boolean, val backend: String, val error: String = "") {
        fun text(): String = if (ok) "已发送系统通知（$backend）" else "发送系统通知失败（$backend）：$error"
    }

    fun send(title: String, text: String): Result {
        val os = System.getProperty("os.name").lowercase()
        val t = title.trim().ifBlank { "Aaim" }.take(120)
        val m = text.trim().ifBlank { " " }.take(1500)
        return when {
            os.contains("win") -> windows(t, m)
            os.contains("mac") -> mac(t, m)
            else -> linux(t, m)
        }
    }

    // ------------------------------------------------------------ 工具

    private fun runCmd(cmd: List<String>, envExtra: Map<String, String> = emptyMap(), timeoutSec: Long = 8): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment().putAll(envExtra)
            val p = pb.start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        while (true) {
                            val line = r.readLine() ?: break
                            if (out.length < 8000) out.appendLine(line)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                runCatching { p.descendants().forEach { it.destroyForcibly() } }
                runCatching { p.destroyForcibly() }
                return -1 to "超时：${cmd.firstOrNull()}"
            }
            reader.join(400)
            p.exitValue() to out.toString().trim()
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun which(name: String): String? {
        val path = System.getenv("PATH").orEmpty()
        for (d in path.split(File.pathSeparator)) {
            if (d.isBlank()) continue
            val f = File(d, name)
            if (f.isFile && f.canExecute()) return f.absolutePath
        }
        return null
    }

    private fun linuxEnv(): MutableMap<String, String> {
        val env = HashMap<String, String>()
        val existing = System.getenv("DBUS_SESSION_BUS_ADDRESS").orEmpty()
        if (existing.isBlank()) {
            val uid = runCatching {
                File("/proc/self").let { java.nio.file.Files.readSymbolicLink(it.toPath()).fileName.toString().toIntOrNull() }
            }.getOrNull() ?: 0
            val bus = when {
                uid > 0 && File("/run/user/$uid/bus").exists() -> "unix:path=/run/user/$uid/bus"
                File("/run/user/1000/bus").exists() -> "unix:path=/run/user/1000/bus"
                else -> ""
            }
            if (bus.isNotBlank()) env["DBUS_SESSION_BUS_ADDRESS"] = bus
        }
        return env
    }

    private fun linux(title: String, text: String): Result {
        val env = linuxEnv()
        val icon = listOf(
            "/opt/aaim/installer/aaim.png",
            File(System.getProperty("user.home"), ".aaim/aaim.png").absolutePath,
        ).firstOrNull { File(it).isFile }
        val errors = ArrayList<String>()

        which("notify-send")?.let { bin ->
            val cmd = mutableListOf(bin, "-a", "Aaim", "-u", "normal", "-t", "8000")
            if (icon != null) { cmd.add("-i"); cmd.add(icon) }
            cmd.add(title); cmd.add(text)
            val (rc, out) = runCmd(cmd, env, 6)
            if (rc == 0) return Result(true, "notify-send")
            errors.add("notify-send rc=$rc ${out.take(120)}")
        }

        which("gdbus")?.let { bin ->
            val cmd = listOf(
                bin, "call", "--session",
                "--dest", "org.freedesktop.Notifications",
                "--object-path", "/org/freedesktop/Notifications",
                "--method", "org.freedesktop.Notifications.Notify",
                "Aaim", "0", icon ?: "", title, text, "[]", "{}", "8000",
            )
            val (rc, out) = runCmd(cmd, env, 6)
            if (rc == 0 && !out.contains("Error", ignoreCase = true)) return Result(true, "gdbus")
            errors.add("gdbus rc=$rc ${out.take(120)}")
        }

        // 最后兜底：zenity 通知气泡（部分桌面有）。用 timeout 防止阻塞。
        which("zenity")?.let { bin ->
            val cmd = listOf(bin, "--notification", "--title=Aaim", "--text=$title\n$text")
            val (rc, out) = runCmd(cmd, env, 3)
            if (rc == 0) return Result(true, "zenity")
            errors.add("zenity rc=$rc ${out.take(80)}")
        }
        return Result(false, "linux", errors.joinToString("；").ifBlank { "没有可用的通知程序（notify-send/gdbus/zenity）" })
    }

    private fun windows(title: String, text: String): Result {
        val b64 = Base64.getEncoder()
        val t64 = b64.encodeToString(title.toByteArray(Charsets.UTF_8))
        val m64 = b64.encodeToString(text.toByteArray(Charsets.UTF_8))
        val script = """
${'$'}ErrorActionPreference = 'Stop'
${'$'}title = [System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String(${'$'}args[0]))
${'$'}text  = [System.Text.Encoding]::UTF8.GetString([System.Convert]::FromBase64String(${'$'}args[1]))
try {
  [Windows.UI.Notifications.ToastNotificationManager, Windows.UI.Notifications, ContentType = WindowsRuntime] | Out-Null
  [Windows.Data.Xml.Dom.XmlDocument, Windows.Data.Xml.Dom.XmlDocument, ContentType = WindowsRuntime] | Out-Null
  ${'$'}xml = New-Object Windows.Data.Xml.Dom.XmlDocument
  function Esc([string]${'$'}s) { return [System.Security.SecurityElement]::Escape(${'$'}s) }
  ${'$'}xml.LoadXml("<toast><visual><binding template='ToastGeneric'><text>$(Esc ${'$'}title)</text><text>$(Esc ${'$'}text)</text></binding></visual></toast>")
  ${'$'}toast = New-Object Windows.UI.Notifications.ToastNotification ${'$'}xml
  ${'$'}appId = '{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\WindowsPowerShell\v1.0\powershell.exe'
  [Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier(${'$'}appId).Show(${'$'}toast)
  exit 0
} catch {
  try {
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -AssemblyName System.Drawing
    ${'$'}n = New-Object System.Windows.Forms.NotifyIcon
    ${'$'}n.Icon = [System.Drawing.SystemIcons]::Information
    ${'$'}n.BalloonTipTitle = ${'$'}title
    ${'$'}n.BalloonTipText = ${'$'}text
    ${'$'}n.Visible = ${'$'}true
    ${'$'}n.ShowBalloonTip(6000)
    Start-Sleep -Seconds 6
    ${'$'}n.Dispose()
    exit 0
  } catch { exit 2 }
}
""".trimIndent()
        val f = runCatching { File.createTempFile("aaim-notify-", ".ps1").apply { writeText(script, Charsets.UTF_8) } }.getOrNull()
            ?: return Result(false, "windows", "无法创建临时脚本")
        return try {
            val (rc, out) = runCmd(
                listOf(
                    "powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                    "-File", f.absolutePath, t64, m64,
                ),
                timeoutSec = 10,
            )
            if (rc == 0) Result(true, "powershell-toast")
            else Result(false, "windows", "powershell rc=$rc ${out.take(200)}")
        } finally {
            runCatching { f.delete() }
        }
    }

    private fun mac(title: String, text: String): Result {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
        val script = "display notification \"${esc(text)}\" with title \"${esc(title)}\""
        val (rc, out) = runCmd(listOf("osascript", "-e", script), timeoutSec = 6)
        return if (rc == 0) Result(true, "osascript") else Result(false, "macos", "osascript rc=$rc ${out.take(160)}")
    }
}
