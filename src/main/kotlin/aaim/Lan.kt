package aaim

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.*
import java.io.File
import java.net.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 局域网发现与投递（与 Chinai3 / 安卓同一协议）.
 *
 *   UDP 47823  chinai3? / chinai3!
 *   HTTP 8732  GET /lan/info   POST /lan/message
 */
object Lan {

    private const val UDP_PORT = 47823
    /** 实际监听端口：默认 8732；同机已有 Chinai3 占用时顺延。 */
    @Volatile private var httpPort = 8732

    private val idFile = File(System.getProperty("user.home"), ".aaim/lan_id")
    private val pairsFile = File(System.getProperty("user.home"), ".aaim/lan_peers.json")

    /** 设备 ID 要跨重启稳定，否则对端每次看到一台新设备。 */
    private var id: String = run {
        runCatching { if (idFile.isFile) idFile.readText().trim().ifBlank { null } else null }.getOrNull()
            ?: UUID.randomUUID().toString().also {
                runCatching { idFile.parentFile?.mkdirs(); idFile.writeText(it) }
            }
    }

    private fun platformName(): String {
        val os = System.getProperty("os.name").lowercase()
        return when {
            os.contains("win") -> "windows"
            os.contains("mac") -> "mac"
            else -> "linux"
        }
    }
    private var responder: DatagramSocket? = null
    val inbox = ArrayList<JsonObject>()
    private val seq = AtomicLong(0)
    private val lock = Any()

    fun selfId(): String = id

    // ---------------------------------------------------------- 配对表

    fun pairs(): Map<String, String> = runCatching {
        val o = Json.parseToJsonElement(pairsFile.readText()) as JsonObject
        o.mapValues { it.value.jsonPrimitive.contentOrNull.orEmpty() }
    }.getOrDefault(emptyMap())

    fun savePair(host: String, password: String) {
        runCatching {
            val updated = pairs().toMutableMap().apply { put(host, password) }
            pairsFile.parentFile?.mkdirs()
            pairsFile.writeText(JsonObject(updated.mapValues { JsonPrimitive(it.value) }).toString())
        }
    }
    fun selfName(): String = InetAddress.getLocalHost().hostName.ifBlank { "Aaim" }

    fun start(password: () -> String) {
        httpPort = (8732..8741).firstOrNull { p ->
            runCatching { java.net.ServerSocket(p).use { true } }.getOrDefault(false)
        } ?: 8732
        startResponder()
        Thread({
            runCatching {
                embeddedServer(CIO, port = httpPort, host = "0.0.0.0") {
                    routing {
                        get("/lan/info") {
                            call.respondText(buildJsonObject {
                                put("id", id); put("name", selfName())
                                put("platform", platformName()); put("port", httpPort)
                                put("requires_password", password().isNotBlank())
                            }.toString(), ContentType.Application.Json)
                        }
                        post("/lan/message") {
                            val o = runCatching {
                                Json.parseToJsonElement(call.receiveText()) as JsonObject
                            }.getOrNull() ?: JsonObject(emptyMap())
                            val expected = password().trim()
                            if (expected.isBlank()) {
                                call.respond(HttpStatusCode.Forbidden, "未设置局域网密码")
                                return@post
                            }
                            if ((o["password"]?.jsonPrimitive?.contentOrNull ?: "") != expected) {
                                call.respond(HttpStatusCode.Unauthorized, "密码不对")
                                return@post
                            }
                            val text = (o["text"]?.jsonPrimitive?.contentOrNull ?: "").trim()
                            if (text.isBlank()) {
                                call.respond(HttpStatusCode.BadRequest, "空消息")
                                return@post
                            }
                            val from = o["from"]?.jsonPrimitive?.contentOrNull?.ifBlank { "局域网" } ?: "局域网"
                            push(from, text)
                            call.respondText("""{"ok":true}""", ContentType.Application.Json)
                        }
                    }
                }.start(wait = true)
            }
        }, "lan-server").apply { isDaemon = true }.start()
    }

    fun push(from: String, text: String) {
        synchronized(lock) {
            inbox.add(buildJsonObject {
                put("seq", seq.incrementAndGet()); put("from", from); put("text", text)
            })
            while (inbox.size > 200) inbox.removeAt(0)
        }
    }

    fun since(s: Long): List<JsonObject> = synchronized(lock) {
        inbox.filter { (it["seq"]?.jsonPrimitive?.longOrNull ?: 0L) > s }
    }

    private fun startResponder() {
        if (responder != null) return
        Thread {
            runCatching {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(UDP_PORT))
                }
                responder = sock
                val buf = ByteArray(2048)
                while (true) {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val o = runCatching {
                        Json.parseToJsonElement(String(pkt.data, 0, pkt.length, Charsets.UTF_8)) as JsonObject
                    }.getOrNull() ?: continue
                    if (o["t"]?.jsonPrimitive?.contentOrNull != "chinai3?") continue
                    val reply = buildJsonObject {
                        put("t", "chinai3!"); put("v", 1); put("id", id)
                        put("name", selfName()); put("platform", platformName()); put("port", httpPort)
                    }.toString().toByteArray()
                    sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                }
            }
        }.apply { isDaemon = true }.start()
    }

    fun scan(timeoutMs: Int = 1500): List<JsonObject> {
        val out = LinkedHashMap<String, JsonObject>()
        val sock = runCatching { DatagramSocket().apply { broadcast = true; soTimeout = 300 } }.getOrNull()
            ?: return emptyList()
        val ask = """{"t":"chinai3?","v":1}""".toByteArray()
        for (addr in listOf("255.255.255.255", "127.0.0.1")) {
            runCatching {
                sock.send(DatagramPacket(ask, ask.size, InetAddress.getByName(addr), UDP_PORT))
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        val buf = ByteArray(2048)
        while (System.currentTimeMillis() < deadline) {
            val pkt = DatagramPacket(buf, buf.size)
            if (!runCatching { sock.receive(pkt); true }.getOrDefault(false)) continue
            val o = runCatching {
                Json.parseToJsonElement(String(pkt.data, 0, pkt.length, Charsets.UTF_8)) as JsonObject
            }.getOrNull() ?: continue
            if (o["t"]?.jsonPrimitive?.contentOrNull != "chinai3!") continue
            val pid = o["id"]?.jsonPrimitive?.contentOrNull
                ?: (pkt.address.hostAddress ?: continue)
            if (pid == id) continue
            out[pid] = buildJsonObject {
                put("id", pid)
                put("name", o["name"]?.jsonPrimitive?.contentOrNull ?: "ChinAI3")
                put("host", pkt.address.hostAddress ?: "")
                put("platform", o["platform"]?.jsonPrimitive?.contentOrNull ?: "?")
                put("port", o["port"]?.jsonPrimitive?.intOrNull ?: httpPort)
            }
        }
        sock.close()
        return out.values.sortedBy {
            it["name"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase()
        }
    }

    fun send(host: String, port: Int, password: String, text: String, from: String): String? = try {
        val conn = (URL("http://$host:$port/lan/message").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true
            connectTimeout = 3000; readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
        }
        val body = buildJsonObject {
            put("password", password); put("text", text); put("from", from)
        }.toString()
        conn.outputStream.use { it.write(body.toByteArray()) }
        if (conn.responseCode in 200..299) null else "HTTP ${conn.responseCode}（密码不对？）"
    } catch (t: Throwable) {
        "${t.javaClass.simpleName}: ${t.message}"
    }
}
