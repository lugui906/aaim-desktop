package aaim

import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * 任务栏 / 托盘图标：两种图稿 × 深/浅两套配色，共 4 个变体。
 *  - v1-dark / v1-light：蓝色渐变圆角 A + 箭头（深色用更亮的蓝）
 *  - v2-dark / v2-light：裁掉字标后的 A 轮廓 + 蓝色折线（深色白线、浅色墨黑线，无底板）
 *
 * 设置 `taskbar_icon`：
 *  - auto（默认）：深色 → v1-dark，浅色 → v2-light
 *  - v1 / v2：固定图稿，但仍随深/浅界面自动选用对应配色
 *
 * 结果写到用户目录，Linux 托盘 aaim-tray.py 与 Windows Shell.cs 轮询文件变化即时换图标；
 * 同时在 ~/.local/share/icons/hicolor 生成用户级图标覆盖。
 */
object TaskbarIcon {
    const val V1 = "v1"
    const val V2 = "v2"
    const val AUTO = "auto"
    private val HICOLOR_SIZES = listOf(16, 24, 32, 48, 64, 128, 256, 512)
    private val KEY_RE = Regex("^(v1|v2)-(dark|light)$")

    @Volatile private var uiDark: Boolean? = null
    @Volatile private var appliedKey: String = ""

    fun normalizeSetting(raw: String?): String = when (raw?.trim()?.lowercase()) {
        V1, "classic", "old", "1" -> V1
        V2, "new", "line", "2" -> V2
        else -> AUTO
    }

    fun label(version: String): String = when (normalizeSetting(version)) {
        V1 -> "蓝色渐变（深/浅双配色）"
        V2 -> "线稿 A（深/浅双配色）"
        else -> "自动（深色渐变 / 浅色线稿）"
    }

    private fun resource(name: String): ByteArray =
        TaskbarIcon::class.java.getResourceAsStream("/icons/$name")?.use { it.readBytes() }
            ?: error("missing icon resource: /icons/$name")

    fun isDark(): Boolean = uiDark ?: detectOsDark()

    /** 当前设置与深浅色下生效的图标键，如 v1-dark / v2-light。 */
    fun effectiveKey(cfg: Config, dark: Boolean = isDark()): String {
        val design = when (normalizeSetting(cfg.taskbarIcon)) {
            V1 -> V1
            V2 -> V2
            else -> if (dark) V1 else V2
        }
        return "$design-${if (dark) "dark" else "light"}"
    }

    /** 把 API 传入的 setting（auto/v1/v2）或具体变体键（v1-dark 等）解析为资源键。 */
    fun resolveKey(raw: String?, cfg: Config? = null): String {
        val v = raw?.trim()?.lowercase().orEmpty()
        if (KEY_RE.matches(v)) return v
        val dark = isDark()
        if (cfg != null) return effectiveKey(cfg, dark)
        val suffix = if (dark) "dark" else "light"
        return when (v) {
            V1, "classic", "old" -> "$V1-$suffix"
            V2, "new", "line" -> "$V2-$suffix"
            else -> "$V2-$suffix"
        }
    }

    fun png(key: String): ByteArray = resource("aaim-${resolveKey(key)}.png")
    fun ico(key: String): ByteArray = resource("aaim-${resolveKey(key)}.ico")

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
        if (gsettings("color-scheme").contains("dark", ignoreCase = true)) return true
        if (gsettings("gtk-theme").contains("dark", ignoreCase = true)) return true
        val gtk = File(System.getProperty("user.home"), ".config/gtk-3.0/settings.ini")
        if (gtk.isFile && gtk.readText().lineSequence().any {
                it.trim().startsWith("gtk-application-prefer-dark-theme") && it.contains("1")
            }) return true
        false
    }.getOrDefault(false)

    @Synchronized
    fun apply(raw: String): String {
        val key = resolveKey(raw)
        if (key == appliedKey) return key
        val png = png(key)
        val home = File(System.getProperty("user.home"))
        val aaimDir = File(home, ".aaim").apply { mkdirs() }
        File(aaimDir, "taskbar-icon.png").writeBytes(png)
        File(aaimDir, "taskbar-icon.ico").writeBytes(ico(key))

        val src = ImageIO.read(ByteArrayInputStream(png)) ?: return key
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
        appliedKey = key
        return key
    }

    @Synchronized
    fun applyConfigured(cfg: Config): String = apply(effectiveKey(cfg))

    /** 托盘常驻（无窗口）时也能随系统深浅主题变化自动换图标。 */
    fun startThemeWatcher(cfg: Config) {
        Thread({
            while (true) {
                try {
                    if (uiDark == null) applyConfigured(cfg)
                    Thread.sleep(10_000)
                } catch (_: InterruptedException) { return@Thread } catch (_: Throwable) { }
            }
        }, "aaim-taskbar-theme").apply { isDaemon = true }.start()
    }

    fun syncFromConfig(cfg: Config) { runCatching { applyConfigured(cfg) } }
}
