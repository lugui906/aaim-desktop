package aaim

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random

/**
 * 异步检查是否有新版本。
 *
 * 远端文件在 GitHub 的 aaim-up 仓库里：windows.txt / linux.txt（Android 是 android.txt）。
 * 文件格式没有严格约定，可能是 `版本号 + 下载链接` 的两行/一行，也可能是
 * `version=...` / `url=...` 或简单 JSON；这里统一做宽松解析。
 *
 * 网络访问全部在后台守护线程里做，启动/聊天不会被拖慢；前端只读本地
 * `/api/update` 的缓存结果。
 */
object UpdateChecker {
    private const val FALLBACK_VERSION = "1.4.33"
    private const val REPO_OWNER = "lugui906"
    private const val REPO_NAME = "aaim-up"

    private const val SUCCESS_MIN_MS = 6L * 3600 * 1000
    private const val SUCCESS_JITTER_MS = 6L * 3600 * 1000
    private const val RETRY_MIN_MS = 30L * 60 * 1000
    private const val RETRY_JITTER_MS = 90L * 60 * 1000
    private const val TRIGGER_COOLDOWN_MS = 5L * 60 * 1000

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")
    private val platformName: String get() = if (isWindows) "windows" else "linux"

    private val versionFileNames: List<String>
        get() = if (isWindows) listOf("windows.txt") else listOf("linux.txt")

    @Volatile private var latestVersion: String = ""
    @Volatile private var downloadUrl: String = ""
    @Volatile private var checkedAtMs: Long = 0L
    @Volatile private var lastAttemptMs: Long = 0L
    @Volatile private var lastError: String = ""
    @Volatile private var lastSuccess: Boolean = false

    private val checking = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val versionRegex = Regex("(?i)(?<![0-9A-Za-z.])v?(\\d+(?:\\.\\d+){1,3})")
    private val urlRegex = Regex("https?://[^\\s<>\"']+")

    /** 当前版本：优先读安装目录里的 VERSION，取不到再用构建时的兜底值。 */
    fun currentVersion(): String {
        val candidates = ArrayList<String>()
        System.getenv("AAIM_HOME")?.takeIf { it.isNotBlank() }?.let {
            candidates += File(it, "VERSION").path
        }
        runCatching {
            val loc = UpdateChecker::class.java.protectionDomain?.codeSource?.location?.toURI()?.path
            if (!loc.isNullOrBlank()) {
                val f = File(loc)
                var d = if (f.isFile) f.parentFile else f
                repeat(4) {
                    if (d != null) {
                        candidates += File(d, "VERSION").path
                        d = d.parentFile
                    }
                }
            }
        }
        candidates += "/opt/aaim/VERSION"
        candidates += File(System.getProperty("user.dir") ?: ".", "VERSION").absolutePath
        for (p in candidates) {
            val v = runCatching {
                val f = File(p)
                if (!f.isFile) return@runCatching ""
                f.readText(Charsets.UTF_8).trim().removePrefix("\uFEFF").trim()
            }.getOrDefault("")
            val clean = v.removePrefix("v").removePrefix("V")
            if (clean.matches(Regex("\\d+(\\.\\d+)+.*"))) {
                return versionRegex.find(clean)?.groupValues?.get(1) ?: clean
            }
        }
        return FALLBACK_VERSION
    }

    /** 启动后台不定期检查（首次稍等几秒，避开启动高峰）。 */
    fun start() {
        if (!started.compareAndSet(false, true)) return
        Thread({
            try {
                Thread.sleep(3500)
            } catch (_: InterruptedException) {
                return@Thread
            }
            while (true) {
                val ok = if (checking.compareAndSet(false, true)) {
                    try { doCheck() } finally { checking.set(false) }
                } else true
                val base = if (ok) SUCCESS_MIN_MS else RETRY_MIN_MS
                val jitter = if (ok) SUCCESS_JITTER_MS else RETRY_JITTER_MS
                val wait = base + Random.nextLong(0, jitter + 1)
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "aaim-update-check").apply { isDaemon = true }.start()
    }

    /** 前端读取缓存结果；若很久没查过，顺手在后台触发一次，不阻塞响应。 */
    fun status(): JsonObject {
        triggerCheckIfStale()
        val cur = currentVersion()
        val has = latestVersion.isNotBlank() && isNewer(latestVersion, cur)
        return buildJsonObject {
            put("ok", lastSuccess || latestVersion.isNotBlank())
            put("platform", platformName)
            put("current", cur)
            put("latest", latestVersion)
            put("url", downloadUrl)
            put("has_update", has)
            put("checked_at", checkedAtMs)
            put("checking", checking.get())
            if (lastError.isNotBlank()) put("error", lastError)
        }
    }

    private fun triggerCheckIfStale() {
        val now = System.currentTimeMillis()
        if (now - lastAttemptMs < TRIGGER_COOLDOWN_MS) return
        if (now - checkedAtMs < SUCCESS_MIN_MS && lastSuccess) return
        if (!checking.compareAndSet(false, true)) return
        Thread({
            try { doCheck() } finally { checking.set(false) }
        }, "aaim-update-check-now").apply { isDaemon = true }.start()
    }

    private fun doCheck(): Boolean {
        lastAttemptMs = System.currentTimeMillis()
        var lastErr = ""
        var networkOk = false
        for (url in candidateUrls()) {
            val raw = try {
                fetch(url)
            } catch (e: Exception) {
                lastErr = e.message ?: e.javaClass.simpleName
                null
            }
            if (raw == null) continue
            networkOk = true
            val remote = parseRemote(raw)
            if (remote != null) {
                latestVersion = remote.first
                downloadUrl = remote.second
                checkedAtMs = System.currentTimeMillis()
                lastError = ""
                lastSuccess = true
                return true
            }
            lastErr = "版本文件格式无法识别"
        }
        lastError = when {
            networkOk -> lastErr.ifBlank { "版本文件格式无法识别" }
            else -> lastErr.ifBlank { "网络不可用" }
        }
        lastSuccess = false
        return false
    }

    private fun candidateUrls(): List<String> {
        val branches = listOf("main", "master")
        val out = ArrayList<String>()
        for (b in branches) {
            for (f in versionFileNames) {
                out += "https://raw.githubusercontent.com/$REPO_OWNER/$REPO_NAME/$b/$f"
            }
        }
        for (b in branches) {
            for (f in versionFileNames) {
                out += "https://github.com/$REPO_OWNER/$REPO_NAME/raw/$b/$f"
            }
        }
        // GitHub 直连不稳定时的 CDN 备用源（同一仓库同一文件）。
        for (b in branches) {
            for (f in versionFileNames) {
                out += "https://cdn.jsdelivr.net/gh/$REPO_OWNER/$REPO_NAME@$b/$f"
            }
        }
        return out
    }

    private fun fetch(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                requestMethod = "GET"
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Aaim-UpdateChecker/${currentVersion()}")
                setRequestProperty("Accept", "text/plain, application/json, */*")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                .takeIf { it.isNotBlank() }
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun parseRemote(raw: String): Pair<String, String>? {
        val text = raw.trim().removePrefix("\uFEFF").trim()
        if (text.isEmpty()) return null

        // 1) JSON：{"version":"1.4.19","url":"https://..."}
        runCatching {
            val obj = Json.parseToJsonElement(text).jsonObject
            val v = firstString(obj, "version", "latest", "ver", "name")
            val u = firstString(obj, "url", "download", "download_url", "link", "href")
            if (v != null && u != null) {
                val ver = extractVersion(v)
                val link = extractUrl(u)
                if (ver != null && link != null) return ver to link
            }
        }

        var ver: String? = null
        var link: String? = null
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (line in lines) {
            val l = line.lowercase().replace('：', ':')
            val isVersionKey = l.startsWith("version") || l.startsWith("ver") ||
                l.startsWith("版本") || l.startsWith("最新版本")
            val isUrlKey = l.startsWith("url") || l.startsWith("link") ||
                l.startsWith("download") || l.startsWith("下载") || l.startsWith("下载链接")
            if (isVersionKey && ver == null) {
                ver = extractVersion(line)
            }
            if (isUrlKey && link == null) {
                link = extractUrl(line)
            }
        }

        // 2) 普通文本：版本号一行、链接一行，或者 `1.4.19 https://...`
        if (ver == null) {
            val withoutUrls = text.replace(urlRegex, " ")
            ver = extractVersion(withoutUrls)
            if (ver == null) {
                // 第一行只有版本号时，即使第二行 URL 里带版本号也不会误取。
                ver = lines.firstOrNull { !it.contains("http://") && !it.contains("https://") }
                    ?.let { extractVersion(it) }
            }
        }
        if (link == null) {
            link = lines.asSequence().mapNotNull { extractUrl(it) }.firstOrNull()
                ?: extractUrl(text)
        }
        return if (ver != null && link != null) ver to link else null
    }

    private fun firstString(obj: JsonObject, vararg keys: String): String? {
        for (k in keys) {
            val v = runCatching { obj[k]?.jsonPrimitive?.contentOrNull }.getOrNull()
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun extractVersion(s: String): String? =
        versionRegex.find(s)?.groupValues?.get(1)

    private fun extractUrl(s: String): String? =
        urlRegex.find(s)?.value?.trimEnd('.', ',', ';', ')', ']', '}', '>', '，', '。', '、', '；')

    private fun versionParts(v: String): List<Int> {
        val clean = v.trim().removePrefix("v").removePrefix("V")
            .substringBefore('-').substringBefore('+')
        return clean.split('.').mapNotNull { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull()
        }
    }

    fun isNewer(remote: String, current: String): Boolean {
        val a = versionParts(remote)
        val b = versionParts(current)
        if (a.isEmpty() || b.isEmpty()) return false
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** 用系统默认浏览器打开外部链接；失败时调用 xdg-open / url.dll。 */
    fun openExternal(raw: String): Boolean {
        val url = raw.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        if (uri.host.isNullOrBlank()) return false
        val desktopOk = runCatching {
            if (java.awt.Desktop.isDesktopSupported()) {
                val d = java.awt.Desktop.getDesktop()
                if (d.isSupported(java.awt.Desktop.Action.BROWSE)) {
                    d.browse(uri)
                    true
                } else false
            } else false
        }.getOrDefault(false)
        if (desktopOk) return true
        return runCatching {
            val pb = if (isWindows) {
                ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url)
            } else {
                ProcessBuilder("xdg-open", url)
            }
            pb.start()
            true
        }.getOrDefault(false)
    }
}
