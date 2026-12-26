package aaim

import kotlinx.serialization.json.*
import java.io.File

/**
 * Skill / MCP 资源管理器。
 *
 * Skill 是本地文件夹（含 SKILL.md）；MCP 服务器先保存为可管理的配置清单，
 * 由 AI 通过工具或设置页增删。两侧都只读/改用户目录，不触碰安装目录。
 */
object Resources {
    private val root = File(System.getProperty("user.home"), ".aaim").apply { mkdirs() }
    private val skillsRoot = File(root, "skills").apply { mkdirs() }
    private val mcpFile = File(root, "mcp.json")
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    private fun readMcp(): MutableList<JsonObject> = runCatching {
        (json.parseToJsonElement(mcpFile.readText()) as? JsonArray)
            ?.mapNotNull { it as? JsonObject }?.toMutableList() ?: mutableListOf()
    }.getOrDefault(mutableListOf())

    private fun writeMcp(list: List<JsonObject>) = runCatching {
        mcpFile.parentFile?.mkdirs()
        mcpFile.writeText(JsonArray(list).toString())
    }.isSuccess

    private fun skillName(dir: File): String = dir.relativeTo(skillsRoot).invariantSeparatorsPath
    private fun skillDesc(dir: File): String = runCatching {
        val f = File(dir, "SKILL.md")
        if (!f.isFile) return@runCatching ""
        f.readLines().take(24).firstOrNull { it.trim().startsWith("#") }
            ?.trim()?.trimStart('#')?.trim().orEmpty()
    }.getOrDefault("")

    /** 安装包自带的按需技能；用户已修改过就不覆盖。 */
    fun ensureBundled() {
        val res = Resources::class.java.getResourceAsStream("/skills/windows-desktop/SKILL.md") ?: return
        val dest = File(skillsRoot, "windows-desktop/SKILL.md")
        if (dest.isFile) return
        runCatching {
            dest.parentFile?.mkdirs()
            res.use { input -> dest.outputStream().use { input.copyTo(it) } }
        }
    }

    fun skills(): JsonArray = buildJsonArray {
        skillsRoot.walkTopDown().filter { it.isDirectory && File(it, "SKILL.md").isFile }.forEach { d ->
            add(buildJsonObject {
                put("name", skillName(d))
                put("description", skillDesc(d))
                put("path", d.absolutePath)
            })
        }
    }

    fun installSkill(srcPath: String): String {
        val src = File(srcPath.replace("~", System.getProperty("user.home"))).absoluteFile
        if (!src.isDirectory) return "ERROR: 技能文件夹不存在：${src.absolutePath}"
        if (!File(src, "SKILL.md").isFile) return "ERROR: 文件夹里没有 SKILL.md"
        val target = File(skillsRoot, src.name).apply { mkdirs() }
        src.copyRecursively(target, overwrite = true)
        return "已安装技能：${target.absolutePath}"
    }

    fun removeSkill(name: String): String {
        val target = File(skillsRoot, name).canonicalFile
        if (!target.path.startsWith(skillsRoot.canonicalFile.path + File.separator)) return "ERROR: 非法技能名"
        if (!target.exists()) return "ERROR: 技能不存在"
        target.deleteRecursively()
        return "已删除技能：$name"
    }

    fun mcp(): JsonArray = buildJsonArray { readMcp().forEach { add(it) } }

    fun addMcp(name: String, command: String, args: String): String {
        val n = name.trim()
        if (n.isBlank() || command.isBlank()) return "ERROR: name 和 command 不能为空"
        val list = readMcp()
        val obj = buildJsonObject {
            put("name", n)
            put("command", command.trim())
            put("args", args.trim())
            put("enabled", true)
        }
        val i = list.indexOfFirst { it["name"]?.jsonPrimitive?.contentOrNull == n }
        if (i >= 0) list[i] = obj else list.add(obj)
        return if (writeMcp(list)) "已保存 MCP：$n" else "ERROR: 保存 MCP 失败"
    }

    fun removeMcp(name: String): String {
        val list = readMcp().filterNot { it["name"]?.jsonPrimitive?.contentOrNull == name }
        return if (writeMcp(list)) "已删除 MCP：$name" else "ERROR: 删除失败"
    }

    /** 把资源清单注入系统提示，让模型知道有哪些技能/MCP 可管理。 */
    fun promptBlock(): String {
        val skillRows = skills().mapNotNull { it as? JsonObject }
        val mcpRows = mcp().mapNotNull { it as? JsonObject }
        if (skillRows.isEmpty() && mcpRows.isEmpty()) return ""
        return buildString {
            append("\n# 技能 / MCP 资源（可管理）\n")
            skillRows.forEach {
                append("- Skill: ").append(it["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                append(" — ").append(it["description"]?.jsonPrimitive?.contentOrNull.orEmpty()).append('\n')
            }
            mcpRows.forEach {
                append("- MCP: ").append(it["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
                append(" — ").append(it["command"]?.jsonPrimitive?.contentOrNull.orEmpty()).append('\n')
            }
            append("需要新增/删除时调用 skillList/skillInstall/skillRemove 或 mcpList/mcpAdd/mcpRemove。\n")
        }
    }
}
