package aaim

import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

/**
 * 大图/整页作业的视觉预处理。
 *
 * 模型服务端会把整张图降采样到固定像素预算；一张 3120×4160 的作业页
 * 直接发过去，30 多行字会被压到每字几个像素，模型只能说“看不清”。
 * 这里按 2×4 / 4×2 切成带少量重叠的块，每块单独保持可读的字号。
 *
 * 只影响发给模型的那一份，原文件不动。
 */
object ImageTiles {

    private const val MAX_SIDE = 1800          // 小于这个尺寸不切
    private const val MAX_TILES = 8            // 与 BetterChat 的图片上限一致
    private const val OVERLAP = 0.06           // 6% 重叠，避免把一行字切两半

    fun tiles(bytes: ByteArray, mime: String, maxTiles: Int = MAX_TILES): List<Pair<String, String>> {
        if (maxTiles <= 0) return emptyList()
        val src = runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
            ?: return listOf(b64(bytes) to mime)
        val img = orient(src, exifOrientation(bytes))
        val w = img.width
        val h = img.height
        if (maxOf(w, h) <= MAX_SIDE) {
            return listOf(encode(img) to "image/jpeg")
        }

        // 竖页：2 列 × 4 行；横图：4 列 × 2 行。都是 8 块，单块长边约 1500px。
        val portrait = h >= w
        val cols = if (portrait) 2 else 4
        val rows = if (portrait) 4 else 2
        val tw = w / cols
        val th = h / rows
        val ox = (tw * OVERLAP).toInt().coerceAtLeast(1)
        val oy = (th * OVERLAP).toInt().coerceAtLeast(1)

        val out = ArrayList<Pair<String, String>>(cols * rows)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (out.size >= maxTiles) return out
                val x0 = (c * tw - if (c > 0) ox else 0).coerceAtLeast(0)
                val y0 = (r * th - if (r > 0) oy else 0).coerceAtLeast(0)
                val x1 = (x0 + tw + ox).coerceAtMost(w)
                val y1 = (y0 + th + oy).coerceAtMost(h)
                if (x1 - x0 < 8 || y1 - y0 < 8) continue
                val sub = img.getSubimage(x0, y0, x1 - x0, y1 - y0)
                out.add(encode(sub) to "image/jpeg")
            }
        }
        return out.ifEmpty { listOf(b64(bytes) to mime) }
    }

    private fun b64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun encode(img: BufferedImage): String {
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "jpg", out)
        return b64(out.toByteArray())
    }

    /** 只处理手机照片最常见的 1/3/6/8；镜像类 2/4/5/7 按原图发，避免转错。 */
    private fun orient(src: BufferedImage, orientation: Int): BufferedImage {
        if (orientation !in setOf(3, 6, 8)) return src
        val w = src.width
        val h = src.height
        val (nw, nh) = if (orientation in 6..8) h to w else w to h
        val dst = BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        val t = when (orientation) {
            3 -> AffineTransform.getTranslateInstance(w.toDouble(), h.toDouble())
                .apply { rotate(Math.PI) }
            6 -> AffineTransform.getTranslateInstance(h.toDouble(), 0.0)
                .apply { rotate(Math.PI / 2) }
            else -> AffineTransform.getTranslateInstance(0.0, w.toDouble())
                .apply { rotate(-Math.PI / 2) }
        }
        g.drawImage(src, t, null)
        g.dispose()
        return dst
    }

    /** 读 JPEG 的 EXIF Orientation（0x0112）；读不到就当 1。 */
    private fun exifOrientation(b: ByteArray): Int {
        if (b.size < 12 || (b[0].toInt() and 0xFF) != 0xFF || (b[1].toInt() and 0xFF) != 0xD8) return 1
        var i = 2
        while (i + 4 < b.size) {
            if ((b[i].toInt() and 0xFF) != 0xFF) { i++; continue }
            val marker = b[i + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            val len = ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)
            if (len < 2 || i + 2 + len > b.size) break
            if (marker == 0xE1) {
                val start = i + 4
                if (start + 6 <= b.size &&
                    String(b, start, 6, Charsets.US_ASCII) == "Exif\u0000\u0000"
                ) {
                    return parseTiffOrientation(b, start + 6, len - 8)
                }
            }
            i += 2 + len
        }
        return 1
    }

    private fun parseTiffOrientation(b: ByteArray, off: Int, len: Int): Int = runCatching {
        if (len < 8 || off + 8 > b.size) return 1
        val little = b[off] == 'I'.code.toByte()
        fun u16(p: Int): Int = if (little)
            (b[p].toInt() and 0xFF) or ((b[p + 1].toInt() and 0xFF) shl 8)
        else
            ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
        fun u32(p: Int): Int = if (little)
            u16(p) or (u16(p + 2) shl 16)
        else
            (u16(p) shl 16) or u16(p + 2)
        val ifd = off + u32(off + 4)
        if (ifd + 2 > b.size) return 1
        val count = u16(ifd)
        for (k in 0 until count.coerceAtMost(512)) {
            val e = ifd + 2 + k * 12
            if (e + 12 > b.size) break
            if (u16(e) == 0x0112) return u16(e + 8).coerceIn(1, 8)
        }
        1
    }.getOrDefault(1)
}
