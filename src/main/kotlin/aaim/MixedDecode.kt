package aaim

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 混合编码解码器 —— 替换 `Tools.decodeAuto` 的实现。
 *
 * 背景：Windows 上一条 `sh` 命令的输出经常是**混排**的：
 *   - curl / python / git 之类的程序写 UTF-8
 *   - cmd 内建命令（dir / type / findstr）和一部分国产工具写 GBK
 * 原来的 decodeAuto 是「整行先试严格 UTF-8，失败就整行按 GBK 解」，
 * 只要行里混进一个 GBK 字节，整行的 UTF-8 部分就会被按 GBK 解成乱码，
 * 于是模型看到的是 `娌℃壘鍒?Edge/Chromium` 这种。
 *
 * 难点在于**两种编码的字节会互相冒充**：
 *   - GBK 的「目录」= C4 BF C2 BC，按 UTF-8 恰好是合法序列「Ŀ¼」；
 *   - UTF-8 的「中」= E4 B8 AD，前两个字节按 GBK 又是合法汉字「涓」。
 * 所以「先试 UTF-8 再试 GBK」和「按字节切段」都会在某些行上翻车。
 *
 * 这里走一条最短路径（动态规划）：从行首到行尾，每一步把当前字节解成
 * ASCII / 合法 UTF-8 序列 / 合法 GB18030 序列，各自带一个代价，取总代价最小的走法。
 * 代价规则就一句话——解出来的字像不像中文 Windows 的命令输出：
 * 汉字、全角、ASCII、假名、谚文不收钱；拉丁扩展 / 西里尔 / 私用区 / 控制字符收费。
 * 于是 E4 B8 AD 会走 UTF-8，C4 BF C2 BC 会走 GBK，混排行两边都对。
 */
object MixedDecode {

    private val GB: Charset = runCatching { Charset.forName("GB18030") }.getOrElse { Charset.forName("GBK") }

    /**
     * 走 GB 的那一步加一点点代价：两种解释都成立时（GBK「目录」也能解成「Ŀ¼」，
     * UTF-8「用」的前两字节也能解成 GBK 汉字）优先当 UTF-8——现代输出以 UTF-8 为主。
     */
    private const val GB_BIAS = 1

    /** 一步：从 start 吃掉到 end（不含）的字节，得到 text，代价 cost。 */
    private class Step(val start: Int, val end: Int, val text: String, val cost: Int)

    fun decode(raw: ByteArray): String {
        if (raw.isEmpty()) return ""

        // 1) BOM
        if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            return String(raw, 3, raw.size - 3, Charsets.UTF_8)
        }
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16LE)
        }
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) {
            return String(raw, 2, raw.size - 2, Charsets.UTF_16BE)
        }
        // 无 BOM 的 UTF-16LE：ASCII 文本会呈现为 b,0,b,0……
        if (raw.size >= 4 && looksLikeUtf16Le(raw)) {
            return String(raw, Charsets.UTF_16LE)
        }
        // 纯 ASCII 直接返回，省掉 DP
        if (raw.all { (it.toInt() and 0x80) == 0 }) return String(raw, Charsets.UTF_8)

        // 整行严格 UTF-8 快速路径：能整行按 UTF-8 解通、且不含 GBK 被误当 UTF-8 的典型乱码字
        // （拉丁扩展 Ŀ¼ / Õ½、西里尔、私用区等），就直接采用。否则 DP 会在单字节歧义上翻车：
        // UTF-8 的「·」(C2 B7) 按 GBK 会解成汉字「路」，DP 认为汉字更合理 → 网站标题变成「AI编程社 路 2026 成果展」。
        strictUtf8(raw)?.let { s ->
            if (!looksLikeGbkMojibake(s)) return s
        }

        return shortestPath(raw)
    }

    private fun strictUtf8(b: ByteArray): String? = try {
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        dec.decode(ByteBuffer.wrap(b)).toString()
    } catch (_: Exception) {
        null
    }

    /** 整行按 UTF-8 解出来是否像「GBK 字节被误读成 UTF-8」：出现拉丁扩展、西里尔、私用区等异常字符。 */
    private fun looksLikeGbkMojibake(s: String): Boolean {
        for (ch in s) {
            when (ch.code) {
                in 0x0100..0x02FF -> return true   // 拉丁扩展（Ŀ¼ Õ½ …）
                in 0x0370..0x04FF -> return true   // 希腊 / 西里尔
                in 0xE000..0xF8FF -> return true   // 私用区
            }
        }
        return false
    }

    private fun shortestPath(b: ByteArray): String {
        val n = b.size
        val best = IntArray(n + 1) { Int.MAX_VALUE }
        val picked = arrayOfNulls<Step>(n + 1)
        best[0] = 0
        for (i in 0 until n) {
            val base = best[i]
            if (base == Int.MAX_VALUE) continue
            for (step in steps(b, i)) {
                val c = base + step.cost
                if (c < best[step.end]) {
                    best[step.end] = c
                    picked[step.end] = step
                }
            }
        }
        if (best[n] == Int.MAX_VALUE) return String(b, Charsets.ISO_8859_1)

        val out = ArrayList<String>(n)
        var pos = n
        while (pos > 0) {
            val step = picked[pos] ?: return String(b, Charsets.ISO_8859_1)
            out.add(step.text)
            pos = step.start
        }
        val sb = StringBuilder(n)
        for (k in out.indices.reversed()) sb.append(out[k])
        return sb.toString()
    }

    private fun steps(b: ByteArray, i: Int): List<Step> {
        val out = ArrayList<Step>(4)
        val c = b[i].toInt() and 0xFF

        if (c < 0x80) {
            out.add(Step(i, i + 1, String(b, i, 1, Charsets.UTF_8), asciiCost(c)))
            return out
        }

        // UTF-8：合法就给它一次机会，代价按解出来的字判定
        val uLen = utf8SeqLen(b, i)
        if (uLen > 0) {
            val text = String(b, i, uLen, Charsets.UTF_8)
            out.add(Step(i, i + uLen, text, textCost(text)))
        }

        if (isGbLead(c)) {
            // GB18030 四字节：0x81-0xFE, 0x30-0x39, 0x81-0xFE, 0x30-0x39
            if (i + 3 < b.size && (b[i + 1].toInt() and 0xFF) in 0x30..0x39 &&
                (b[i + 2].toInt() and 0xFF) in 0x81..0xFE && (b[i + 3].toInt() and 0xFF) in 0x30..0x39
            ) {
                decodeStrict(b, i, 4, GB)?.let { out.add(Step(i, i + 4, it, textCost(it) + GB_BIAS)) }
            }
            // GB18030 双字节：0x81-0xFE, 0x40-0xFE 且不等于 0x7F
            if (i + 1 < b.size) {
                val c2 = b[i + 1].toInt() and 0xFF
                if (c2 in 0x40..0xFE && c2 != 0x7F) {
                    decodeStrict(b, i, 2, GB)?.let { out.add(Step(i, i + 2, it, textCost(it) + GB_BIAS)) }
                }
            }
        }

        // 兜底：单字节 latin1（代价高，只有前几种都走不通时才会被选中）
        out.add(Step(i, i + 1, String(b, i, 1, Charsets.ISO_8859_1), 8))
        return out
    }

    private fun isGbLead(c: Int): Boolean = c in 0x81..0xFE

    private fun asciiCost(c: Int): Int = when {
        c == 0x09 || c == 0x0A || c == 0x0D -> 0
        c < 0x20 || c == 0x7F -> 3
        else -> 0
    }

    /** 解出来的字像不像正常中文输出：越怪分越高。 */
    private fun textCost(s: String): Int {
        var cost = 0
        for (ch in s) {
            cost += when {
                ch.code < 0x80 -> 0
                ch in '\u4E00'..'\u9FFF' -> 0           // 汉字
                ch in '\u3000'..'\u303F' -> 0           // 中文标点
                ch in '\uFF00'..'\uFFEF' -> 0           // 全角
                ch in '\u3040'..'\u30FF' -> 0           // 假名
                ch in '\uAC00'..'\uD7AF' -> 0           // 谚文
                ch in '\u0080'..'\u024F' -> 3           // 拉丁扩展（Ŀ¼、Õ½ 这类典型误码）
                ch in '\u0370'..'\u04FF' -> 3           // 希腊 / 西里尔
                ch in '\uE000'..'\uF8FF' -> 5           // 私用区
                ch == '\uFFFD' -> 5                     // 替换符
                else -> 1
            }
        }
        return cost
    }

    private fun decodeStrict(b: ByteArray, off: Int, len: Int, cs: Charset): String? {
        return try {
            val dec = cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(b, off, len)).toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    /** 返回该位置合法 UTF-8 序列的长度（2–4），不合法返回 0 */
    private fun utf8SeqLen(b: ByteArray, i: Int): Int {
        val c = b[i].toInt() and 0xFF
        if (c < 0x80) return 1

        val n = when {
            c in 0xC2..0xDF -> 2
            c in 0xE0..0xEF -> 3
            c in 0xF0..0xF4 -> 4
            else -> return 0
        }
        if (i + n > b.size) return 0
        for (k in 1 until n) {
            if ((b[i + k].toInt() and 0xC0) != 0x80) return 0
        }
        when (n) {
            3 -> {
                val c1 = b[i + 1].toInt() and 0xFF
                if (c == 0xE0 && c1 < 0xA0) return 0
                if (c == 0xED && c1 >= 0xA0) return 0
            }
            4 -> {
                val c1 = b[i + 1].toInt() and 0xFF
                if (c == 0xF0 && c1 < 0x90) return 0
                if (c == 0xF4 && c1 >= 0x90) return 0
            }
        }
        return n
    }

    private fun looksLikeUtf16Le(b: ByteArray): Boolean {
        var zeros = 0
        var samples = 0
        var k = 1
        while (k < b.size && samples < 64) {
            samples++
            if (b[k] == 0.toByte()) zeros++
            k += 2
        }
        return samples >= 2 && zeros >= samples * 8 / 10
    }
}
