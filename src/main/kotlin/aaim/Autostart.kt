package aaim

import java.io.File

/**
 * 开机自启。
 *
 * 为什么需要它：Scheduler 的 boot（开机后 N 秒）/ proc（等进程跑完）/
 * script（检测脚本）这些触发条件都要求 Aaim 本身正在运行。不开机自启的话，
 * 关掉窗口就等于关掉了整个唤醒系统，AI 排的唤醒永远不会到点执行。
 *
 * Linux  : ~/.config/autostart/aaim.desktop（XDG 标准，GNOME/KDE 都认）
 * Windows: HKCU\Software\Microsoft\Windows\CurrentVersion\Run
 */
object Autostart {

    private val isWin =
        System.getProperty("os.name").lowercase().contains("win")

    private fun home() = System.getProperty("user.home")

    /** Linux 的 autostart 文件路径。 */
    private fun linuxFile() = File(home(), ".config/autostart/aaim.desktop")

    /** 当前可执行入口：安装版是 /opt/aaim/aaim，源码版是仓库里的 aaim。 */
    private fun entryPoint(): String {
        // AAIM_HOME 由启动器设置（deb 版指向 /opt/aaim）
        System.getenv("AAIM_HOME")?.let { h ->
            val p = File(h, "aaim")
            if (p.isFile) return p.absolutePath
        }
        // 其次看常见的安装位置
        listOf("/opt/aaim/aaim", "/usr/bin/aaim").forEach { p ->
            if (File(p).isFile) return p
        }
        // 最后用仓库里的启动器
        return File(home(), "aaim/aaim").absolutePath
    }

    fun enabled(): Boolean = if (isWin) winEnabled() else linuxFile().isFile

    fun set(on: Boolean, openWindow: Boolean = false): String = runCatching {
        if (isWin) setWindows(on, openWindow) else setLinux(on, openWindow)
    }.getOrElse { "ERROR: ${it.message}" }

    // ---------------------------------------------------------------- Linux

    private fun setLinux(on: Boolean, openWindow: Boolean): String {
        val f = linuxFile()
        if (!on) {
            if (f.exists()) f.delete()
            return "已关闭开机自启"
        }
        f.parentFile?.mkdirs()
        val exec = entryPoint()
        // 无窗口时先只跑托盘/后台；Linux 托盘由 shell 的 --tray 处理，失败也不会阻塞服务。
        val launch = if (openWindow) exec else "$exec --tray"
        val body = """[Desktop Entry]
Type=Application
Name=Aaim
Comment=跨平台自主 agent（开机自启，保证 AI 到点能唤醒）
Exec=$launch
Icon=aaim
Terminal=false
X-GNOME-Autostart-enabled=true
X-GNOME-Autostart-Delay=8
NoDisplay=false
"""
        f.writeText(body)
        return if (openWindow)
            "已开启开机自启：$exec\n（登录桌面约 8 秒后自动启动并打开窗口）"
        else
            "已开启开机自启：$exec --tray\n（登录桌面约 8 秒后只驻留托盘，不弹窗口）"
    }

    // -------------------------------------------------------------- Windows

    private fun winEnabled(): Boolean = runCatching {
        val p = ProcessBuilder(
            "reg", "query",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", "Aaim"
        ).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(6, java.util.concurrent.TimeUnit.SECONDS)
        out.contains("Aaim")
    }.getOrDefault(false)

    /**
     * Windows 安装版的 Aaim.exe 位置。
     *
     * 不能靠 user.dir：从快捷方式启动时工作目录不一定是安装目录。
     * 安装版结构是 <安装目录>\Aaim.exe + runtime\ + app\lib\，而 java.home
     * 正好指向 <安装目录>\runtime，取父目录即可。
     */
    private fun winExe(): File {
        val javaHome = File(System.getProperty("java.home"))
        val install = javaHome.parentFile
        if (install != null) {
            val f = File(install, "Aaim.exe")
            if (f.isFile) return f
        }
        // 退路：工作目录、以及 MSI 的默认安装位置
        File(System.getProperty("user.dir"), "Aaim.exe").let { if (it.isFile) return it }
        listOf(
            System.getenv("ProgramFiles") ?: "C:\\Program Files",
            System.getenv("ProgramFiles(x86)") ?: "C:\\Program Files (x86)",
        ).forEach { base ->
            val f = File(File(base, "Aaim"), "Aaim.exe")
            if (f.isFile) return f
        }
        return File(install ?: File("."), "Aaim.exe")
    }

    private fun setWindows(on: Boolean, openWindow: Boolean): String {
        val exe = winExe().absolutePath
        val args = if (on) arrayOf(
            "reg", "add",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
            "/v", "Aaim", "/t", "REG_SZ", "/d", "\"$exe\" --no-browser", "/f"
        ) else arrayOf(
            "reg", "delete",
            "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run",
            "/v", "Aaim", "/f"
        )
        val p = ProcessBuilder(*args).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val ok = p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        return if (ok && p.exitValue() == 0) {
            if (on) {
                if (openWindow) "已开启开机自启：启动时打开窗口"
                else "已开启开机自启：启动时只驻留托盘"
            } else "已关闭开机自启"
        } else "ERROR: ${out.trim().take(200)}"
    }
}
