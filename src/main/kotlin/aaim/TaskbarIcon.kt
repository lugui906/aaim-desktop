package aaim

import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * 任务栏 / 托盘图标的两版切换与深浅主题自动适配：
 *  - v1：蓝色渐变圆角 A + 箭头（深色界面下更醒目）
 *  - v2：裁掉字标后的墨黑 A + 蓝色折线（浅色界面下使用）
 *  - auto（默认）：深色 → v1，浅色 → v2
 *
 * 切换结果写到用户目录，Linux 托盘进程 aaim-tray.py 与 Windows Shell.cs 轮询文件变化并即时换图标；
 * 同时在 ~/.local/share/icons/hicolor 生成用户级图标覆盖，桌面启动器/任务栏也会跟着变化。
 */
object TaskbarIcon {
    const val V1 = "v1"
    const val V2 = "v2"
    const val AUTO = "auto"
    private val HICOLOR_SIZES = listOf(16, 24, 32, 48, 64, 128, 256, 512)

    /** 前端上报的当前界面深浅色；未上报时用操作系统主题。 */
    @Volatile private var uiDark: Boolean? = null
    @Volatile private var appliedVersion: String = ""

    fun normalizeSetting(raw: String?): String = when (raw?.trim()?.lowercase()) {
        V1, "classic", "old", "1" -> V1
        V2, "new", "line", "2" -> V2
        else -> AUTO
    }

    fun normalizeVersion(raw: String?): String = when (normalizeSetting(raw)) {
        V1 -> V1
        V2 -> V2
        else -> if (isDark()) V1 else V2
    }

    fun label(version: String): String = when (normalizeSetting(version)) {
        V1 -> "蓝色渐变（深色界面）"
        V2 -> "线稿 A（浅色界面）"
        else -> "自动（跟随深浅色）"
    }

    private fun resource(name: String): ByteArray =
        TaskbarIcon::class.java.getResourceAsStream("/icons/$name")?.use { it.readBytes() }
            ?: error("missing icon resource: /icons/$name")

    fun png(version: String): ByteArray = resource("aaim-${normalizeVersion(version)}.png")
    fun ico(version: String): ByteArray = resource("aaim-${normalizeVersion(version)}.ico")

    fun setUiDark(dark: Boolean?) { uiDark = dark }

    /** Linux gsettings / GTK 与 Windows 注册表检测系统深浅主题。 */
    fun detectOsDark(): Boolean = runCatching {
        val os = System.getProperty("os.name").lowercase()
        if (os.contains("win")) {
            val p = ProcessBuilder(
                "reg", "query",
                "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                "/v", "AppsUseLightTheme",
            ).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            return out.contains("0x0", ignoreCase = true)
        }
        fun gsettings(key: String): String = runCatching {
            val p = ProcessBuilder("gsettings", "get", "org.gnome.desktop.interface", key)
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            out
        }.getOrDefault("")
        val scheme = gsettings("color-scheme")
        if (scheme.contains("dark", ignoreCase = true)) return true
        if (gsettings("gtk-theme").contains("dark", ignoreCase = true)) return true
        val gtk = File(System.getProperty("user.home"), ".config/gtk-3.0/settings.ini")
        if (gtk.isFile && gtk.readText().lineSequence().any {
                it.trim().startsWith("gtk-application-prefer-dark-theme") && it.contains("1")
            }) return true
        false
    }.getOrDefault(false)

    fun isDark(): Boolean = uiDark ?: detectOsDark()

    fun effective(cfg: Config): String = normalizeVersion(cfg.taskbarIcon)

    @Synchronized
    fun apply(rawVersion: String): String {
        val version = normalizeVersion(rawVersion)
        if (version == appliedVersion) return version
        val png = png(version)
        val home = File(System.getProperty("user.home"))
        val aaimDir = File(home, ".aaim").apply { mkdirs() }
        val trayPng = File(aaimDir, "taskbar-icon.png")
        val trayIco = File(aaimDir, "taskbar-icon.ico")
        trayPng.writeBytes(png)
        trayIco.writeBytes(ico(version))

        val src = ImageIO.read(ByteArrayInputStream(png)) ?: return version
        // 用户级 hicolor 覆盖，无需 root，桌面/任务栏图标优先级高于 /usr/share。
        val hicolor = File(home, ".local/share/icons/hicolor")
        for (size in HICOLOR_SIZES) {
            val dir = File(hicolor, "${size}x${size}/apps").apply { mkdirs() }
            val scaled = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
            val g: Graphics2D = scaled.createGraphics()
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, size, size, null)
            g.dispose()
            ImageIO.write(scaled, "png", File(dir, "aaim.png"))
        }
        runCatching {
            if (File("/usr/bin/gtk-update-icon-cache").isFile) {
                val p = ProcessBuilder("/usr/bin/gtk-update-icon-cache", "-f", "-t", hicolor.absolutePath)
                    .redirectErrorStream(true).start()
                p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        appliedVersion = version
        return version
    }

    @Synchronized
    fun applyConfigured(cfg: Config): String = apply(cfg.taskbarIcon)

    /** 托盘常驻（无窗口）时也能随系统深浅主题变化自动换图标。 */
    fun startThemeWatcher(cfg: Config) {
        Thread({
            while (true) {
                try {
                    if (uiDark == null && normalizeSetting(cfg.taskbarIcon) == AUTO) applyConfigured(cfg)
                    Thread.sleep(10_000)
                } catch (_: InterruptedException) { return@Thread } catch (_: Throwable) { }
            }
        }, "aaim-taskbar-theme").apply { isDaemon = true }.start()
    }

    fun syncFromConfig(cfg: Config) {
        runCatching { applyConfigured(cfg) }
    }
}
