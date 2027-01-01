package aaim

import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * 任务栏 / 托盘图标的两版切换：
 *  - v1：蓝色渐变圆角 A + 箭头（上一版）
 *  - v2：裁掉字标后的墨黑 A + 蓝色短线，带浅色圆角底板（新版，默认）
 *
 * 切换结果写到用户目录，Linux 托盘进程 aaim-tray.py 与 Windows Shell.cs 会轮询文件变化并即时换图标；
 * 同时在 ~/.local/share/icons/hicolor 生成用户级图标覆盖，桌面启动器/任务栏也会跟着变化。
 */
object TaskbarIcon {
    const val V1 = "v1"
    const val V2 = "v2"
    private val HICOLOR_SIZES = listOf(16, 24, 32, 48, 64, 128, 256, 512)

    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "v1", "classic", "old", "1" -> V1
        "v2", "new", "line", "2" -> V2
        else -> V2
    }

    fun label(version: String): String = if (normalize(version) == V1) "蓝色渐变（旧版）" else "线稿 A（新版）"

    private fun resource(name: String): ByteArray =
        TaskbarIcon::class.java.getResourceAsStream("/icons/$name")?.use { it.readBytes() }
            ?: error("missing icon resource: /icons/$name")

    fun png(version: String): ByteArray = resource("aaim-${normalize(version)}.png")
    fun ico(version: String): ByteArray = resource("aaim-${normalize(version)}.ico")

    @Synchronized
    fun apply(rawVersion: String): String {
        val version = normalize(rawVersion)
        val png = png(version)
        val home = File(System.getProperty("user.home"))
        val aaimDir = File(home, ".aaim").apply { mkdirs() }
        val trayPng = File(aaimDir, "taskbar-icon.png")
        val trayIco = File(aaimDir, "taskbar-icon.ico")
        trayPng.writeBytes(png)
        trayIco.writeBytes(ico(version))

        val src = ImageIO.read(ByteArrayInputStream(png))
            ?: return version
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
        return version
    }

    fun syncFromConfig(cfg: Config) {
        runCatching { apply(cfg.taskbarIcon) }
    }
}
