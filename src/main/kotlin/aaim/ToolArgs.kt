package aaim

import dev.langchain4j.agent.tool.P
import dev.langchain4j.agent.tool.Tool
import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.service.tool.DefaultToolExecutor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.reflect.KParameter
import kotlin.reflect.jvm.kotlinFunction
import java.lang.reflect.Method
import java.lang.reflect.Parameter
import java.util.concurrent.ConcurrentHashMap

/**
 * 工具调用的容错层：在交给 LangChain4j 的 DefaultToolExecutor 之前，
 * 先把「模型写歪的工具名 / 参数名」纠正成真实签名。
 *
 * 为什么需要它：DefaultToolExecutor 按 `@P(name=...)` 去 argumentsMap 里取值，
 * 取不到就直接传 null，于是 Kotlin 的非空检查抛
 * `Parameter specified as non-null is null: method aaim.Tools.sh, parameter cmd`；
 * 工具名也只做精确匹配，模型写 `write_file` 就得到
 * `Method 'write_file' is not found in object 'aaim.Tools'`。
 * 两种错误的共同点：对模型毫无可操作性，它只会原地重试同一份坏参数。
 *
 * 这里做三件事：
 * 1. 参数名容错：大小写 / 下划线 / 短横线不计，另有别名表（command → cmd）；
 * 2. 数值、布尔类型的字符串值就地转成对应 JSON 类型（"30" → 30）；
 * 3. 缺必填参数时直接返回可读错误，列出该工具真实参数和本次传入的键，
 *    而不是让它掉进 Kotlin 的 null 检查里。
 *
 * 放在 aaim 自己的代码里（不 patch langchain4j 的 jar）：重装 MSI 不会丢，
 * 升级 langchain4j 也不受影响。
 */
object ToolArgs {

    /** 模型常写错的参数名 → 工具里真实的参数名（比较前双方都先 normalize）。 */
    private val ALIASES = mapOf(
        "command" to "cmd", "commandline" to "cmd", "cmdline" to "cmd",
        "shell" to "cmd", "script" to "cmd", "exec" to "cmd",
        "timeout" to "timeout_sec", "timeoutms" to "timeout_sec",
        "timeoutseconds" to "timeout_sec", "timeoutsecs" to "timeout_sec",
        "timelimit" to "timeout_sec", "seconds" to "timeout_sec",
        "body" to "content", "data" to "content", "patch" to "content",
        "file" to "path", "filename" to "path", "filepath" to "path",
        "dir" to "path", "directory" to "path", "folder" to "path",
        "oldstring" to "old_string", "oldtext" to "old_string", "oldcontent" to "old_string",
        "newstring" to "new_string", "newtext" to "new_string", "newcontent" to "new_string",
        "replaceall" to "replace_all",
        "automationid" to "automationId",
        "maxchars" to "max_chars",
        "messageid" to "id",
        "prompt" to "task",
        "subagents" to "agents", "agentlist" to "agents", "agentsjson" to "agents",
    )

    private val methodCache = ConcurrentHashMap<Class<*>, List<Method>>()
    private val optionalCache = ConcurrentHashMap<Method, Set<String>>()

    private fun norm(s: String?): String =
        (s ?: "").lowercase().replace("_", "").replace("-", "").replace(" ", "")

    private fun pName(p: Parameter): String =
        p.getAnnotation(P::class.java)?.name?.takeIf { it.isNotBlank() } ?: p.name

    /** 工具对象上所有 @Tool 方法，按名字排序（报错时列出来更稳定）。 */
    fun toolMethods(obj: Any): List<Method> = methodCache.computeIfAbsent(obj.javaClass) { cls ->
        cls.declaredMethods
            .filter { !it.isSynthetic && !it.isBridge && it.isAnnotationPresent(Tool::class.java) }
            .sortedBy { it.name }
    }

    /** 带默认值或可空的参数 = 可以不传。用 kotlin-reflect 读，Java 反射看不到。 */
    private fun optionalParams(m: Method): Set<String> = optionalCache.computeIfAbsent(m) {
        runCatching {
            val kps = m.kotlinFunction?.parameters
                ?.filter { it.kind == kotlin.reflect.KParameter.Kind.VALUE }
                .orEmpty()
            if (kps.isEmpty()) return@runCatching emptySet<String>()
            val out = HashSet<String>()
            m.parameters.forEachIndexed { i, p ->
                val kp = kps.getOrNull(i) ?: return@forEachIndexed
                if (kp.isOptional || kp.type.isMarkedNullable) out.add(pName(p))
            }
            out
        }.getOrElse { emptySet() }
    }

    private fun typeName(t: Class<*>): String = when (t) {
        java.lang.String::class.java, String::class.java -> "string"
        java.lang.Integer.TYPE, java.lang.Integer::class.java,
        java.lang.Long.TYPE, java.lang.Long::class.java,
        java.lang.Double.TYPE, java.lang.Double::class.java,
        java.lang.Float.TYPE, java.lang.Float::class.java -> "number"
        java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> "boolean"
        else -> t.simpleName
    }

    private fun typeOf(m: Method, name: String): Class<*> =
        m.parameters.firstOrNull { pName(it) == name }?.type ?: String::class.java

    /** 字符串形态的数字/布尔就地转换，省得模型写 "timeout_sec": "30" 时库里再报类型错。 */
    private fun coerce(value: JsonElement, target: Class<*>): JsonElement {
        // 模型把 JSON 数组/对象直接传给声明为 String 的参数（例如 spawnAgents.agents）时，
        // 序列化回 JSON 文本，避免库按 String 反序列化直接报类型错。
        if (target == String::class.java && value !is JsonPrimitive) return JsonPrimitive(value.toString())
        val prim = value as? JsonPrimitive ?: return value
        if (!prim.isString) return value
        val s = prim.contentOrNull?.trim() ?: return value
        return when (target) {
            java.lang.Integer.TYPE, java.lang.Integer::class.java,
            java.lang.Long.TYPE, java.lang.Long::class.java,
            java.lang.Double.TYPE, java.lang.Double::class.java,
            java.lang.Float.TYPE, java.lang.Float::class.java ->
                s.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: value
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java ->
                s.toBooleanStrictOrNull()?.let { JsonPrimitive(it) } ?: value
            else -> value
        }
    }

    private fun parseArgs(raw: String?): JsonObject? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text == "{}") return JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
    }

    /**
     * 兜底执行：用 kotlin.reflect 的 callBy 调用。
     *
     * LangChain4j 走的是 Java 反射，**看不到 Kotlin 的默认参数**——不传就用 null，
     * 于是 `limit: Int = 8` 这种可选参数一旦省略，会在库里抛 IllegalArgumentException: null。
     * callBy 会按 Kotlin 语义把缺的参数填成声明时的默认值。
     * 只在库那条路失败时用它，正常路径仍走 DefaultToolExecutor（图像结果转换在那边）。
     */
    private fun callViaKotlin(tools: Any, method: Method, args: Map<String, JsonElement>): String? {
        val kf = runCatching { method.kotlinFunction }.getOrNull() ?: return null
        val instance = kf.parameters.firstOrNull { it.kind == KParameter.Kind.INSTANCE }
        val values = kf.parameters.filter { it.kind == KParameter.Kind.VALUE }
        // @P 名（old_string）和 Kotlin 参数名（oldString）可能不同，只能按位置对齐。
        val byName = HashMap<String, KParameter>()
        method.parameters.forEachIndexed { i, p ->
            values.getOrNull(i)?.let { byName[pName(p)] = it }
        }
        val callArgs = HashMap<KParameter, Any?>()
        instance?.let { callArgs[it] = tools }
        for ((k, v) in args) {
            val kp = byName[k] ?: continue
            val cls = (kp.type.classifier as? kotlin.reflect.KClass<*>)?.java ?: return null
            callArgs[kp] = convert(v, cls) ?: return null
        }
        val result = runCatching { kf.callBy(callArgs) }.getOrElse {
            return "ERROR: ${it.javaClass.simpleName}: ${it.message}"
        }
        return when (result) {
            null -> ""
            is Unit -> ""
            else -> result.toString()
        }
    }

    private fun convert(v: JsonElement, cls: Class<*>): Any? {
        if (cls == String::class.java && v !is JsonPrimitive) return v.toString()
        val prim = v as? JsonPrimitive ?: return null
        val s = prim.contentOrNull
        return when (cls) {
            String::class.java -> s
            java.lang.Integer.TYPE, java.lang.Integer::class.java -> s?.trim()?.toIntOrNull()
            java.lang.Long.TYPE, java.lang.Long::class.java -> s?.trim()?.toLongOrNull()
            java.lang.Double.TYPE, java.lang.Double::class.java -> s?.trim()?.toDoubleOrNull()
            java.lang.Float.TYPE, java.lang.Float::class.java -> s?.trim()?.toFloatOrNull()
            java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> s?.trim()?.toBooleanStrictOrNull()
            else -> null
        }
    }

    /** 执行一次工具调用；任何参数问题都以文本返回，让模型能照着改。 */
    fun execute(tools: Any, req: ToolExecutionRequest): String {
        val requested = req.name().orEmpty()
        val methods = toolMethods(tools)
        if (methods.isEmpty()) {
            // 没有 Kotlin 工具方法时也先试一下插件 / MCP 工具。
            (tools as? Tools)?.executePlugin(requested, req.arguments())?.let { return it }
            // 兜底：拿不到注解信息就原样交给库里，至少不改变原有行为。
            return runCatching { DefaultToolExecutor(tools, req).execute(req, tools) }
                .getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }
        }

        val method = methods.firstOrNull { it.name == requested }
            ?: methods.firstOrNull { norm(it.name) == norm(requested) }
        if (method == null) {
            // 插件工具不是 Kotlin 方法，交给 Plugins 执行。
            (tools as? Tools)?.executePlugin(requested, req.arguments())?.let { return it }
            return "ERROR: 工具名 \"$requested\" 不存在。可用工具：" +
                methods.joinToString("、") { it.name } +
                "。请从这些名字里原样选一个重新发起调用。"
        }

        // 平台守卫：Windows 专用工具（hidden* / store*）在 Linux 上不下发 schema，
        // 但模型仍可能凭上下文里的历史直接点名字。统一在这里拦掉，
        // 回一句"平台不支持"，比让它调用了却毫无反应省一整轮。
        (tools as? Tools)?.availabilityError(method.name)?.let { return it }

        val args = parseArgs(req.arguments())
        if (args == null) {
            return "ERROR: 工具 ${method.name} 的参数不是合法 JSON 对象（收到：${req.arguments()?.take(200)}）。" +
                "请只发送一个扁平 JSON 对象，字符串里的换行写成 \\n。"
        }

        val spec = method.parameters.map { pName(it) }
        val byNorm = spec.associateBy { norm(it) }
        val out = LinkedHashMap<String, JsonElement>()
        val unknown = ArrayList<String>()
        for ((k, v) in args) {
            val target = spec.firstOrNull { it == k }
                ?: byNorm[norm(k)]
                ?: ALIASES[norm(k)]?.let { byNorm[norm(it)] }
            if (target != null) out[target] = coerce(v, typeOf(method, target)) else unknown.add(k)
        }

        val optional = optionalParams(method)
        val missing = spec.filter { it !in out.keys && it !in optional }
        if (missing.isNotEmpty()) {
            val accepted = spec.joinToString("、") { "$it(${typeName(typeOf(method, it))})" }
            val passed = if (args.keys.isEmpty()) "（空）" else args.keys.joinToString("、")
            return "ERROR: 缺少必填参数 " + missing.joinToString("、") { "\"$it\"" } +
                "。工具 ${method.name} 只接受这些参数：$accepted。" +
                "你这次传的是：$passed。请按上面的参数名原样重发。"
        }

        val fixed = ToolExecutionRequest.builder()
            .id(req.id())
            .name(method.name)
            .arguments(JsonObject(out).toString())
            .build()

        val text = runCatching { DefaultToolExecutor(tools, fixed).execute(fixed, tools) }
            .getOrElse { "ERROR: ${it.javaClass.simpleName}: ${it.message}" }

        // 省略了带默认值的参数时，Java 反射填的是 null（Kotlin 默认值不生效），
        // 库里会抛 IllegalArgumentException: null（库把异常文本直接返回，不一定以 ERROR 开头）。
        // 只要本次省略了可选参数且库返回的像是失败文本，就改走 callBy，让默认值真正生效。
        val looksFailed = text.startsWith("ERROR") ||
            text.contains("Parameter specified as non-null is null", ignoreCase = true) ||
            text.contains("is not found in object", ignoreCase = true) ||
            text.startsWith("Exception", ignoreCase = true) ||
            text.startsWith("java.", ignoreCase = true)
        if (looksFailed && spec.any { it !in out.keys && it in optional }) {
            callViaKotlin(tools, method, out)?.let { return it }
        }
        return humanize(text, method)
    }

    /** 万一还是漏进库里的 null 参数，也别把 Kotlin 的裸异常文本丢给模型。 */
    private fun humanize(text: String, method: Method): String {
        if (!text.contains("Parameter specified as non-null is null", ignoreCase = true) &&
            !text.contains("is not found in object", ignoreCase = true)
        ) {
            return text
        }
        val accepted = method.parameters.joinToString("、") { pName(it) }
        return "ERROR: 工具 ${method.name} 的参数没对上（$text）。" +
            "它只接受：$accepted。请按这些参数名重发。"
    }
}
