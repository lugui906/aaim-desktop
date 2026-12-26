package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * 常驻服务：把 Aaim 后端安装成 systemd 用户服务（Linux）。
 *
 * 这样关掉窗口 / 不打开浏览器时，自动化任务、心跳巡检、消息通道仍然在跑；
 * 再次打开 Aaim 界面会直接连上已有后端（单实例检查会复用它）。
 * 服务单元：~/.config/systemd/user/aaim.service
 */
object UserService {
    private val home = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }

    private fun isLinux(): Boolean =
        !System.getProperty("os.name").lowercase().contains("win")

    fun unitFile(): File {
        val cfgDir = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
            ?.let { File(it, "systemd/user") }
            ?: File(System.getProperty("user.home"), ".config/systemd/user")
        return File(cfgDir, "aaim.service")
    }

    private fun launcher(): String? {
        val candidates = ArrayList<String>()
        System.getenv("AAIM_HOME")?.let { candidates.add(File(it, "aaim").absolutePath) }
        candidates.add("/opt/aaim/aaim")
        runCatching {
            val cp = System.getProperty("java.class.path").orEmpty().split(File.pathSeparator)
            cp.firstOrNull()?.let { e ->
                var p: File? = File(e).absoluteFile.parentFile
                var depth = 0
                while (p != null && depth++ < 5) {
                    val c = File(p, "aaim")
                    if (c.isFile) candidates.add(c.absolutePath)
                    p = p.parentFile
                }
            }
        }
        return candidates.firstOrNull { File(it).isFile }
    }

    private fun runCmd(cmd: List<String>, timeoutSec: Long = 20): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val p = pb.start()
            val out = StringBuilder()
            val t = Thread {
                runCatching { p.inputStream.bufferedReader().use { r -> r.forEachLine { out.appendLine(it) } } }
            }.apply { isDaemon = true; start() }
            val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) {
                p.destroyForcibly()
                return -1 to "超时：${cmd.joinToString(" ")}"
            }
            t.join(500)
            p.exitValue() to out.toString().trim()
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun systemctl(vararg args: String, timeoutSec: Long = 20): Pair<Int, String> =
        runCmd(listOf("systemctl", "--user") + args, timeoutSec)

    private fun unitText(launcherPath: String): String = """
[Unit]
Description=Aaim local agent server (automation / heartbeat / channels)
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStart=$launcherPath --no-browser
Restart=on-failure
RestartSec=3
Environment=AAIM_PORT=${System.getenv("AAIM_PORT") ?: "8731"}

[Install]
WantedBy=default.target
""".trimIndent() + "\n"

    private fun healthOk(port: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://127.0.0.1:$port/health").openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
                connectTimeout = 700
                readTimeout = 700
                requestMethod = "GET"
            }
            conn.responseCode == 200
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 写单元文件并 enable（不立即切换当前进程）。 */
    fun installUnit(): JsonObject {
        if (!isLinux()) return buildJsonObject {
            put("ok", false); put("error", "常驻服务目前只支持 Linux（systemd 用户服务）")
        }
        val lp = launcher() ?: return buildJsonObject {
            put("ok", false); put("error", "找不到 aaim 启动脚本（/opt/aaim/aaim 或 AAIM_HOME/aaim）")
        }
        return try {
            val f = unitFile()
            f.parentFile?.mkdirs()
            f.writeText(unitText(lp))
            val (rc1, out1) = systemctl("daemon-reload")
            val (rc2, out2) = systemctl("enable", "aaim.service")
            val ok = rc1 == 0 && rc2 == 0
            AimLog.info("service.install", "ok" to ok, "unit" to f.absolutePath, "launcher" to lp)
            buildJsonObject {
                put("ok", ok)
                put("unit", f.absolutePath)
                put("launcher", lp)
                if (!ok) put("error", "daemon-reload($rc1): $out1；enable($rc2): $out2")
            }
        } catch (t: Throwable) {
            buildJsonObject { put("ok", false); put("error", t.message ?: t.javaClass.simpleName) }
        }
    }

    private fun serviceMainPid(): Long {
        val (rc, out) = systemctl("show", "-p", "MainPID", "--value", "aaim.service")
        return if (rc == 0) out.trim().toLongOrNull() ?: 0L else 0L
    }

    /** 停掉不是由 systemd 服务管理的旧 Aaim 后端实例（保留当前进程及其祖先进程）。 */
    private fun stopManualInstances() {
        val selfPid = ProcessHandle.current().pid()
        val keep = HashSet<Long>()
        var cur: ProcessHandle? = ProcessHandle.current()
        var depth = 0
        while (cur != null && depth++ < 12) {
            keep.add(cur.pid())
            cur = cur.parent().orElse(null)
        }
        val mainPid = serviceMainPid()
        runCatching {
            ProcessHandle.allProcesses().toList().forEach { ph ->
                val pid = ph.pid()
                if (pid == selfPid || pid in keep || pid == mainPid) return@forEach
                val cmd = ph.info().commandLine().orElse("") + " " + ph.info().command().orElse("")
                val isAaim = (cmd.contains("/opt/aaim/") || cmd.contains("aaim.MainKt") || cmd.contains("aaim.jar"))
                if (!isAaim) return@forEach
                if (cmd.contains(".aaim-os") || cmd.contains("aaim-os") || cmd.contains("aaim-tray") ||
                    cmd.contains("aaim-shell") || cmd.contains("install-service")
                ) return@forEach
                AimLog.info("service.handoff.kill", "pid" to pid, "cmd" to cmd.take(120))
                runCatching { ph.destroy() }
            }
        }
        runCatching { Thread.sleep(1200) }
    }

    /** CLI 用：安装、接管当前实例并立即启动服务。 */
    fun handoff(): String {
        if (!isLinux()) return "ERROR: 常驻服务只支持 Linux"
        val r = installUnit()
        if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
            return "ERROR: ${r["error"]?.jsonPrimitive?.contentOrNull ?: "安装失败"}"
        }
        val port = System.getenv("AAIM_PORT")?.toIntOrNull() ?: 8731
        var lastOut = ""
        // 旧实例刚被杀时，托盘或其它启动器可能在几秒内抢到端口；
        // 若服务因此没抢到端口会正常退出（inactive）。这里重试几次，直到服务真正持有端口。
        for (attempt in 1..5) {
            val wasService = serviceMainPid() > 0L
            if (!wasService) stopManualInstances()
            val (rc, out) = systemctl("restart", "aaim.service", timeoutSec = 30)
            lastOut = out
            if (rc != 0) {
                runCatching { Thread.sleep(600) }
                continue
            }
            val deadline = System.currentTimeMillis() + 8_000
            var healthy = false
            while (System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(300) }
                if (healthOk(port)) { healthy = true; break }
            }
            // 给服务进程一点时间完成绑定/暴露失败（抢端口失败会很快退出）
            runCatching { Thread.sleep(900) }
            val active = systemctl("is-active", "aaim.service").first == 0
            val pid = serviceMainPid()
            if (healthy && active && pid > 0L) {
                return "已安装常驻服务并启动（systemd user: aaim.service），端口 $port 已就绪。"
            }
            AimLog.info("service.handoff.retry", "attempt" to attempt, "healthy" to healthy, "active" to active, "pid" to pid)
            runCatching { Thread.sleep(400) }
        }
        return "已安装并启用 aaim.service，但服务未能稳定接管端口 $port（$lastOut）。" +
            "请运行 systemctl --user restart aaim.service，并查看 journalctl --user -u aaim -n 50"
    }

    fun uninstall(now: Boolean = true): JsonObject {
        if (!isLinux()) return buildJsonObject { put("ok", false); put("error", "只支持 Linux") }
        val (_, out1) = systemctl("disable", "--now", "aaim.service")
        val f = unitFile()
        val existed = f.isFile
        runCatching { if (existed) f.delete() }
        val (rc2, out2) = systemctl("daemon-reload")
        AimLog.info("service.uninstall", "existed" to existed)
        return buildJsonObject {
            put("ok", rc2 == 0)
            put("message", (if (existed) "已停用并删除 aaim.service" else "aaim.service 未安装") +
                (if (out1.isNotBlank()) "（$out1）" else ""))
            if (rc2 != 0) put("error", out2)
        }
    }

    fun status(): JsonObject {
        if (!isLinux()) return buildJsonObject {
            put("supported", false); put("installed", false)
            put("note", "Windows 使用安装包自带的开机自启；常驻服务目前只支持 Linux systemd 用户服务")
        }
        val f = unitFile()
        val installed = f.isFile
        val (rcA, active) = systemctl("is-active", "aaim.service")
        val (rcE, enabled) = systemctl("is-enabled", "aaim.service")
        val pid = serviceMainPid()
        return buildJsonObject {
            put("supported", true)
            put("installed", installed)
            put("enabled", rcE == 0 || enabled.trim() == "enabled")
            put("active", rcA == 0 || active.trim() == "active")
            put("state", active.trim())
            put("main_pid", pid)
            put("launcher", launcher() ?: "")
            put("unit", f.absolutePath)
        }
    }
}
