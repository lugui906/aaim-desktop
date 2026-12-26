package aaim

import kotlinx.serialization.json.*
import java.io.File
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.time.Duration
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 无头 Edge / Chromium 浏览器控制。
 *
 * 走 CDP（Chrome DevTools Protocol），不依赖 UIA、不抢桌面焦点，也不受网页
 * 渲染在 Chromium 内部导致 readScreen 看不到链接的影响。
 */
object Browser {

    private val json = Json { ignoreUnknownKeys = true }
    private var proc: Process? = null
    private var ws: WebSocket? = null
    private var port = 0
    private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
    private val nextId = AtomicInteger(1)

    private fun isWindows(): Boolean =
        System.getProperty("os.name").lowercase().contains("win")

    private fun edgeExe(): String? {
        val pf = System.getenv("ProgramFiles") ?: ""
        val pf86 = System.getenv("ProgramFiles(x86)") ?: ""
        val local = System.getenv("LOCALAPPDATA") ?: ""
        val candidates = listOf(
            "$pf86\\Microsoft\\Edge\\Application\\msedge.exe",
            "$pf\\Microsoft\\Edge\\Application\\msedge.exe",
            "$local\\Microsoft\\Edge\\Application\\msedge.exe",
            "/usr/bin/microsoft-edge",
            "/usr/bin/chromium",
            "/usr/bin/chromium-browser",
            "/usr/bin/google-chrome",
        )
        return candidates.firstOrNull { it.isNotBlank() && File(it).isFile }
    }

    fun available(): Boolean = edgeExe() != null

    private fun httpJson(url: String): JsonElement? = runCatching {
        val c = (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            connectTimeout = 800
            readTimeout = 1500
            requestMethod = "GET"
        }
        val text = c.inputStream.bufferedReader().readText()
        c.disconnect()
        json.parseToJsonElement(text)
    }.getOrNull()

    @Synchronized
    private fun stopInner() {
        runCatching { ws?.sendClose(WebSocket.NORMAL_CLOSURE, "bye") }
        ws = null
        runCatching {
            proc?.descendants()?.forEach { runCatching { it.destroyForcibly() } }
        }
        runCatching { proc?.destroyForcibly() }
        proc = null
        pending.values.forEach { runCatching { it.cancel(true) } }
        pending.clear()
    }

    @Synchronized
    fun close(): String {
        stopInner()
        return "无头 Edge 已关闭"
    }

    @Synchronized
    private fun ensureStarted(): String? {
        if (proc?.isAlive == true && ws != null) return null
        stopInner()
        val exe = edgeExe() ?: return "ERROR: 没找到 Edge/Chromium（msedge.exe）"
        val profile = File(System.getProperty("user.home"), ".aaim/edge-profile").apply { mkdirs() }

        var chosen = 0
        for (p in 9223..9240) {
            if (httpJson("http://127.0.0.1:$p/json/version") == null) { chosen = p; break }
        }
        if (chosen == 0) return "ERROR: 没有空闲的 Edge 调试端口（9223–9240）"

        val args = mutableListOf(
            exe, "--headless=new", "--disable-gpu", "--no-first-run",
            "--no-default-browser-check", "--remote-allow-origins=*",
            "--remote-debugging-port=$chosen",
            "--user-data-dir=${profile.absolutePath}",
            "--window-size=1440,900", "about:blank",
        )
        if (!isWindows()) args.add(2, "--no-sandbox")

        val p = runCatching { ProcessBuilder(args).redirectErrorStream(true).start() }
            .getOrElse { return "ERROR: 启动无头 Edge 失败：${it.message}" }
        proc = p
        port = chosen
        Thread {
            runCatching { p.inputStream.bufferedReader().forEachLine { } }
        }.apply { isDaemon = true }.start()

        var wsUrl = ""
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) return "ERROR: 无头 Edge 启动后立即退出"
            val arr = httpJson("http://127.0.0.1:$port/json/list") as? JsonArray
            val page = arr?.firstOrNull {
                (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "page"
            } as? JsonObject
            wsUrl = page?.get("webSocketDebuggerUrl")?.jsonPrimitive?.contentOrNull.orEmpty()
            if (wsUrl.isNotBlank()) break
            Thread.sleep(200)
        }
        if (wsUrl.isBlank()) {
            stopInner()
            return "ERROR: 无头 Edge 调试端口未就绪"
        }

        ws = runCatching {
            HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(URI.create(wsUrl), Listener())
                .get(15, TimeUnit.SECONDS)
        }.getOrElse {
            stopInner()
            return "ERROR: 连接无头 Edge CDP 失败：${it.message}"
        }
        return runCatching {
            send("Page.enable")
            send("Runtime.enable")
            null
        }.getOrElse {
            stopInner()
            "ERROR: 初始化无头 Edge CDP 失败：${it.message}"
        }
    }

    private class Listener : WebSocket.Listener {
        private val buf = StringBuilder()
        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buf.append(data)
            if (last) {
                val text = buf.toString()
                buf.setLength(0)
                runCatching {
                    val o = Browser.json.parseToJsonElement(text) as? JsonObject ?: return@runCatching
                    val id = o["id"]?.jsonPrimitive?.intOrNull ?: return@runCatching
                    Browser.pending.remove(id)?.complete(o)
                }
            }
            webSocket.request(1)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            Browser.pending.values.forEach { runCatching { it.completeExceptionally(error) } }
            Browser.pending.clear()
            Browser.ws = null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            Browser.pending.values.forEach { runCatching { it.completeExceptionally(RuntimeException("CDP closed: $reason")) } }
            Browser.pending.clear()
            Browser.ws = null
            return null
        }
    }

    @Synchronized
    private fun send(method: String, params: JsonObject = JsonObject(emptyMap())): JsonObject {
        val sock = ws ?: throw IllegalStateException("无头 Edge 未启动")
        val id = nextId.getAndIncrement()
        val fut = CompletableFuture<JsonObject>()
        pending[id] = fut
        val msg = buildJsonObject {
            put("id", id)
            put("method", method)
            put("params", params)
        }
        sock.sendText(msg.toString(), true).get(10, TimeUnit.SECONDS)
        // 页面轮询/长等待很容易把一次 browserEval 拖到 30 秒，整轮任务被
        // 验证循环吃掉。15 秒足够一次正常评估；超时就让模型换测试/静态检查。
        val res = fut.get(15, TimeUnit.SECONDS)
        val err = res["error"]
        if (err != null) {
            val msg = (err as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: err.toString()
            throw RuntimeException(msg)
        }
        return res["result"] as? JsonObject ?: JsonObject(emptyMap())
    }

    private fun q(s: String): String = json.encodeToString(JsonPrimitive(s))

    private fun eval(expr: String): JsonElement? {
        val res = send("Runtime.evaluate", buildJsonObject {
            put("expression", expr)
            put("returnByValue", true)
            put("awaitPromise", true)
            put("userGesture", true)
        })
        if (res["exceptionDetails"] != null) {
            val m = res["exceptionDetails"]?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            throw RuntimeException(m ?: "页面 JS 异常")
        }
        return res["result"]?.jsonObject?.get("value")
    }

    private fun str(expr: String): String =
        eval(expr)?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun waitReady(timeoutMs: Long = 10_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { str("document.readyState") }.getOrDefault("")
            if (state == "complete") return
            Thread.sleep(200)
        }
    }

    fun open(urlRaw: String): String {
        val url = when {
            urlRaw.isBlank() -> return "ERROR: URL 为空"
            urlRaw.startsWith("http://") || urlRaw.startsWith("https://") -> urlRaw
            else -> "https://$urlRaw"
        }
        ensureStarted()?.let { return it }
        return runCatching {
            send("Page.navigate", buildJsonObject { put("url", url) })
            waitReady(12_000)
            text()
        }.getOrElse { "ERROR: 无头 Edge 打开失败：${it.message}" }
    }

    fun text(): String {
        ensureStarted()?.let { return it }
        return runCatching {
            val title = str("document.title")
            val href = str("location.href")
            val body = str("(document.body ? document.body.innerText : (document.documentElement ? document.documentElement.innerText : '')).slice(0,20000)")
            "标题: $title\n地址: $href\n\n$body"
        }.getOrElse { "ERROR: 读取页面失败：${it.message}" }
    }

    fun click(target: String): String {
        if (target.isBlank()) return "ERROR: 要点击的文字为空"
        ensureStarted()?.let { return it }
        return runCatching {
            val js = """(() => {
              const q = ${q(target)};
              const norm = s => (s || '').replace(/\s+/g, ' ').trim();
              const nodes = Array.from(document.querySelectorAll('a,button,[role="button"],[role="link"],input[type="submit"],input[type="button"]'));
              let el = nodes.find(n => norm(n.innerText || n.textContent || n.value) === q);
              if (!el) el = nodes.find(n => norm(n.innerText || n.textContent || n.value).includes(q));
              if (!el) return {ok:false, error:'not found', sample: nodes.slice(0,15).map(n => norm(n.innerText || n.textContent || n.value).slice(0,60))};
              el.scrollIntoView({block:'center'});
              const href = el.href || (el.closest && el.closest('a') ? el.closest('a').href : '');
              el.click();
              return {ok:true, tag:el.tagName, text:norm(el.innerText || el.textContent || el.value).slice(0,120), href};
            })()"""
            val r = eval(js) as? JsonObject ?: return "ERROR: 点击没有返回结果"
            if (r["ok"]?.jsonPrimitive?.booleanOrNull != true) {
                return "ERROR: 没找到链接/按钮「$target」；页面有：${r["sample"]}"
            }
            val href = r["href"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (href.startsWith("http://") || href.startsWith("https://")) {
                send("Page.navigate", buildJsonObject { put("url", href) })
            }
            waitReady(8_000)
            "已点击：${r["text"]?.jsonPrimitive?.contentOrNull.orEmpty()}\n\n" + text()
        }.getOrElse { "ERROR: 点击失败：${it.message}" }
    }

    fun type(selector: String, value: String): String {
        if (selector.isBlank()) return "ERROR: CSS 选择器为空"
        ensureStarted()?.let { return it }
        return runCatching {
            val js = """(() => {
              const el = document.querySelector(${q(selector)});
              if (!el) return {ok:false, error:'selector not found'};
              el.focus();
              const v = ${q(value)};
              if (el.isContentEditable) {
                el.textContent = v;
              } else {
                const proto = el instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
                const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
                if (setter) setter.call(el, v); else el.value = v;
              }
              el.dispatchEvent(new Event('input', {bubbles:true}));
              el.dispatchEvent(new Event('change', {bubbles:true}));
              return {ok:true, tag:el.tagName};
            })()"""
            val r = eval(js) as? JsonObject ?: return "ERROR: 填写没有返回结果"
            if (r["ok"]?.jsonPrimitive?.booleanOrNull == true) "已填写 $selector"
            else "ERROR: 没找到输入框 $selector"
        }.getOrElse { "ERROR: 填写失败：${it.message}" }
    }

    fun evalTool(js: String): String {
        if (js.isBlank()) return "ERROR: JS 为空"
        ensureStarted()?.let { return it }
        return runCatching {
            val v = eval(js)
            (v?.toString() ?: "undefined").take(15_000)
        }.getOrElse { "ERROR: JS 执行失败：${it.message}" }
    }

    fun screenshot(): ByteArray? {
        if (ensureStarted() != null) return null
        return runCatching {
            val r = send("Page.captureScreenshot", buildJsonObject { put("format", "png") })
            val b64 = r["data"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (b64.isBlank()) null else Base64.getDecoder().decode(b64)
        }.getOrNull()
    }

    /** 应用退出时调用。 */
    fun stop() {
        runCatching { close() }
    }
}
