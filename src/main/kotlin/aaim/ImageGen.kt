package aaim

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * 文生图（全平台共用，桌面 Linux / Windows）。
 *
 * 兼容 OpenAI Images API：POST {base}/v1/images/generations
 * 请求 {model, prompt, n:1, size?}，响应支持 data[0].b64_json 或 data[0].url。
 * 独立配置 image_gen_base / image_gen_key / image_gen_model / image_gen_size，
 * 地址和 Key 留空时沿用当前模型配置（但必须有独立的生图模型名）。
 * 图片保存到 ~/.aaim/generated/，/api/file 可直接读取，界面自动渲染预览。
 */
object ImageGen {
    data class Result(
        val ok: Boolean,
        val path: String = "",
        val message: String = "",
        val model: String = "",
    )

    private const val MAX_BYTES = 32 * 1024 * 1024

    fun generate(cfg: Config, prompt: String, size: String = "", modelOverride: String = ""): Result {
        val p = prompt.trim()
        if (p.isBlank()) return Result(false, message = "提示词不能为空")
        val base = cfg.imageGenBase.ifBlank { cfg.baseUrl }.trim().trimEnd('/')
        val key = cfg.imageGenKey.ifBlank { cfg.apiKey }.trim()
        val model = modelOverride.trim().ifBlank { cfg.imageGenModel }
        if (base.isBlank()) return Result(false, message = "还没有配置生图 API 地址（设置 → 接口与密钥 → 生图 API）")
        if (model.isBlank()) return Result(false, message = "还没有配置生图模型（设置 → 接口与密钥 → 生图 API，例如 gpt-image-1 / dall-e-3 / flux）")
        if (key.isBlank()) return Result(false, message = "还没有配置生图 API Key")
        val endpoint = when {
            base.endsWith("/images/generations") -> base
            base.endsWith("/v1") -> "$base/images/generations"
            else -> "$base/v1/images/generations"
        }
        val sz = size.trim().ifBlank { cfg.imageGenSize }
        val body = buildJsonObject {
            put("model", model)
            put("prompt", p.take(8000))
            put("n", 1)
            if (sz.isNotBlank()) put("size", sz)
        }.toString()
        val resp = try {
            val c = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 180_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("User-Agent", "Aaim/1.4.85")
            }
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val raw = (if (code in 200..299) c.inputStream else c.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            c.disconnect()
            if (code !in 200..299) {
                val em = runCatching {
                    val j = Json.parseToJsonElement(raw).jsonObject
                    j["error"]?.let { e ->
                        (e as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                            ?: e.jsonPrimitive.contentOrNull
                    } ?: j["message"]?.jsonPrimitive?.contentOrNull
                }.getOrNull().orEmpty()
                return Result(false, message = "生图接口 HTTP $code：${em.ifBlank { raw.replace("\n", " ").take(240) }}")
            }
            raw
        } catch (e: Exception) {
            return Result(false, message = "生图请求失败：${e.message ?: e.javaClass.simpleName}")
        }
        val root = runCatching { Json.parseToJsonElement(resp).jsonObject }.getOrNull()
            ?: return Result(false, message = "生图接口返回的不是 JSON：${resp.take(160)}")
        var b64 = ""
        var imageUrl = ""
        val arr = root["data"] as? kotlinx.serialization.json.JsonArray
            ?: root["images"] as? kotlinx.serialization.json.JsonArray
            ?: root["output"] as? kotlinx.serialization.json.JsonArray
        val first = arr?.firstOrNull() as? JsonObject
        if (first != null) {
            b64 = first["b64_json"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { first["image"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            imageUrl = first["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { first["image_url"]?.jsonPrimitive?.contentOrNull.orEmpty() }
        }
        if (b64.isBlank() && imageUrl.isBlank()) {
            b64 = root["b64_json"]?.jsonPrimitive?.contentOrNull.orEmpty()
                .ifBlank { root["image"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            imageUrl = root["url"]?.jsonPrimitive?.contentOrNull.orEmpty()
        }
        val bytes: ByteArray = when {
            b64.isNotBlank() -> runCatching {
                Base64.getDecoder().decode(b64.substringAfter("base64,"))
            }.getOrNull() ?: return Result(false, message = "生图返回的 base64 图片无法解码")
            imageUrl.isNotBlank() -> downloadImage(imageUrl, key)
                ?: return Result(false, message = "生图图片下载失败：${imageUrl.take(160)}")
            else -> return Result(false, message = "生图接口未返回图片数据（既没有 b64_json 也没有 url）")
        }
        if (bytes.isEmpty()) return Result(false, message = "生图返回了空图片")
        if (bytes.size > MAX_BYTES) return Result(false, message = "生成图片过大（超过 32 MB）")
        val ext = imageExt(bytes)
        val baseDir = File(cfg.path).parentFile ?: File(System.getProperty("user.home"), ".aaim")
        val dir = File(baseDir, "generated").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "aaim-$stamp-${(System.nanoTime() % 1000).toString().padStart(3, '0')}.$ext")
        return try {
            file.writeBytes(bytes)
            Result(ok = true, path = file.absolutePath, message = "已生成图片", model = model)
        } catch (e: Exception) {
            Result(false, message = "保存图片失败：${e.message}")
        }
    }

    private fun downloadImage(url: String, key: String): ByteArray? {
        fun get(auth: Boolean): Pair<Int, ByteArray>? = runCatching {
            val c = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                if (auth) setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("User-Agent", "Aaim/1.4.85")
            }
            val code = c.responseCode
            val bytes = if (code in 200..299) c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES + 64 * 1024) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            } else ByteArray(0)
            c.disconnect()
            code to bytes
        }.getOrNull()
        val first = get(false) ?: return null
        if (first.first in 200..299 && first.second.isNotEmpty()) return first.second
        if (first.first == 401 || first.first == 403) {
            val second = get(true) ?: return null
            if (second.first in 200..299 && second.second.isNotEmpty()) return second.second
        }
        return null
    }

    private fun imageExt(b: ByteArray): String {
        if (b.size >= 8 && (b[0].toInt() and 0xFF) == 0x89 &&
            b[1].toInt() == 0x50 && b[2].toInt() == 0x4E && b[3].toInt() == 0x47) return "png"
        if (b.size >= 3 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xFF) == 0xD8) return "jpg"
        if (b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP") return "webp"
        if (b.size >= 6 && String(b, 0, 3, Charsets.US_ASCII) == "GIF") return "gif"
        return "png"
    }
}
