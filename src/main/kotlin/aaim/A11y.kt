package aaim

import java.io.File
import java.util.concurrent.TimeUnit

/** 读屏拿到的一个可点击控件。id 形如 e12，坐标是屏幕绝对坐标。 */
data class ScreenElement(
    val id: String,
    val role: String,
    val name: String,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    /** AT-SPI action 名称；非空时 clickElement 会直接触发，不用鼠标。 */
    val actions: List<String> = emptyList(),
)

/** 把 "e12" 解析成 ScreenElement 的公共逻辑。 */
internal fun List<ScreenElement>.findElement(id: String): ScreenElement? {
    val want = id.trim().removePrefix("[").removeSuffix("]")
    return firstOrNull { it.id == want }
}

/** 去掉原始控件区块，只留给人/模型看的树文本。 */
internal fun stripElementBlock(text: String): String {
    val i = text.indexOf("AAIM_ELEM_BEGIN")
    return (if (i >= 0) text.substring(0, i) else text).trim()
}

/** 解析控件树末尾的 `AAIM_ELEM_BEGIN` 区块（制表符分隔）。 */
internal fun parseElementBlock(out: String): List<ScreenElement> {
    val i = out.indexOf("AAIM_ELEM_BEGIN")
    if (i < 0) return emptyList()
    return out.substring(i + "AAIM_ELEM_BEGIN".length)
        .lineSequence()
        .mapNotNull { line ->
            val p = line.trim().split('\t')
            if (p.size < 7) return@mapNotNull null
            val idx = p[0].trim().toIntOrNull() ?: return@mapNotNull null
            ScreenElement(
                id = "e$idx",
                role = p[1].trim(),
                name = p[2].trim(),
                x = p[3].trim().toIntOrNull() ?: 0,
                y = p[4].trim().toIntOrNull() ?: 0,
                w = p[5].trim().toIntOrNull() ?: 0,
                h = p[6].trim().toIntOrNull() ?: 0,
                actions = if (p.size >= 8) {
                    p[7].split(',').map { it.trim() }.filter { it.isNotBlank() }
                } else emptyList(),
            )
        }
        .toList()
}

/** gi/Atspi 快速窗口列表里的一行。 */
data class LinuxWindow(
    val app: String,
    val title: String,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val focused: Boolean,
    /** AT-SPI desktop 里的应用索引；直接定位应用，避免遍历时卡在坏应用上。 */
    val index: Int = -1,
)

/** 解析 AAIM_WIN_BEGIN 区块（app/title/x/y/w/h/focused）。 */
internal fun parseWindowBlock(out: String): List<LinuxWindow> {
    val i = out.indexOf("AAIM_WIN_BEGIN")
    if (i < 0) return emptyList()
    return out.substring(i + "AAIM_WIN_BEGIN".length)
        .lineSequence()
        .mapNotNull { line ->
            val p = line.trim().split('\t')
            if (p.size < 7) return@mapNotNull null
            LinuxWindow(
                app = p[0].trim(),
                title = p[1].trim(),
                x = p[2].toIntOrNull() ?: 0,
                y = p[3].toIntOrNull() ?: 0,
                w = p[4].toIntOrNull() ?: 0,
                h = p[5].toIntOrNull() ?: 0,
                focused = p[6].trim() == "1",
                index = if (p.size >= 8) p[7].trim().toIntOrNull() ?: -1 else -1,
            )
        }
        .toList()
}

object ScreenOcr {
    /**
     * 对 PNG 跑 tesseract。带超时，图片只落在临时文件里并会被删掉。
     * Tools.screenshotOcr、聊天图片附件、Platform.readScreenText 共用这一份实现。
     */
    fun ocr(png: ByteArray, lang: String = "chi_sim+eng"): String {
        val f = try {
            File.createTempFile("aaim-ocr", ".png").also { it.writeBytes(png) }
        } catch (e: Exception) {
            return "ERROR: 写临时图片失败（${e.message}）"
        }
        return try {
            val p = ProcessBuilder("tesseract", f.absolutePath, "stdout", "-l", lang)
                .redirectErrorStream(true).start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
            }.apply { isDaemon = true; start() }
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                "ERROR: tesseract 超时（30s）"
            } else {
                reader.join(500)
                val text = out.toString().lineSequence()
                    .filterNot { line ->
                        val t = line.trim()
                        t.startsWith("Estimating resolution") ||
                            (t.startsWith("Detected ") && t.contains(" diacritics")) ||
                            t.startsWith("Warning")
                    }
                    .joinToString("\n").trim()
                if (text.isBlank()) "（OCR 没识别到文字）" else text
            }
        } catch (e: Exception) {
            "ERROR: 没装 tesseract（${e.message}）"
        } finally {
            f.delete()
        }
    }

    /**
     * 带坐标的 OCR：按行合并单词，生成 e1、e2… 编号。
     * 返回 (给模型看的文本, 控件列表)；坐标是截图绝对坐标。
     */
    fun ocrElements(png: ByteArray, lang: String = "chi_sim+eng"): Pair<String, List<ScreenElement>> {
        val f = try {
            File.createTempFile("aaim-ocr", ".png").also { it.writeBytes(png) }
        } catch (e: Exception) {
            return "ERROR: 写临时图片失败（${e.message}）" to emptyList()
        }
        return try {
            val p = ProcessBuilder("tesseract", f.absolutePath, "stdout", "-l", lang, "tsv")
                .redirectErrorStream(false).start()
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(45, TimeUnit.SECONDS)) {
                p.destroyForcibly()
                return "ERROR: tesseract 超时（45s）" to emptyList()
            }
            if (p.exitValue() != 0) {
                return "ERROR: tesseract 失败（退出码 ${p.exitValue()}）" to emptyList()
            }

            data class Line(var text: String, var x: Int, var y: Int, var x2: Int, var y2: Int)

            val lines = LinkedHashMap<String, Line>()
            out.lineSequence().drop(1).forEach { row ->
                val c = row.split('\t', limit = 12)
                if (c.size < 12) return@forEach
                if (c[0] != "5") return@forEach
                val conf = c[10].toFloatOrNull() ?: 0f
                if (conf < 30f) return@forEach
                val text = c[11].trim()
                if (text.isEmpty()) return@forEach
                val x = c[6].toIntOrNull() ?: 0
                val y = c[7].toIntOrNull() ?: 0
                val w = c[8].toIntOrNull() ?: 0
                val h = c[9].toIntOrNull() ?: 0
                val key = c[1] + "/" + c[2] + "/" + c[4]
                val line = lines.getOrPut(key) { Line("", x, y, x + w, y + h) }
                val cjk = text.any { it.code in 0x4E00..0x9FFF }
                line.text = if (line.text.isEmpty()) text
                else if (cjk) line.text + text
                else line.text + " " + text
                line.x = minOf(line.x, x)
                line.y = minOf(line.y, y)
                line.x2 = maxOf(line.x2, x + w)
                line.y2 = maxOf(line.y2, y + h)
            }

            val elements = ArrayList<ScreenElement>()
            val sb = StringBuilder()
            lines.values.take(150).forEachIndexed { i, l ->
                if (l.text.isBlank()) return@forEachIndexed
                val id = "e${i + 1}"
                val w = (l.x2 - l.x).coerceAtLeast(1)
                val h = (l.y2 - l.y).coerceAtLeast(1)
                elements += ScreenElement(id, "text", l.text, l.x, l.y, w, h)
                sb.appendLine("[$id] ${l.text} (${l.x},${l.y} ${w}x$h)")
            }
            if (elements.isEmpty()) "（OCR 没识别到文字）" to emptyList()
            else sb.toString().trim() to elements
        } catch (e: Exception) {
            "ERROR: 没装 tesseract（${e.message}）" to emptyList()
        } finally {
            f.delete()
        }
    }
}

/** 控件树读不到时的统一降级：活动窗口标题 + 屏幕 OCR。 */
internal fun Platform.screenTextViaOcr(reason: String): String {
    val title = activeWindow().ifBlank { "（未知窗口）" }
    val png = screenshotPng()
        ?: return "ERROR: 读屏失败（活动窗口: $title）：$reason；截图也失败（缺 grim/import/gnome-screenshot/scrot？）"
    val text = ScreenOcr.ocr(png)
    return buildString {
        appendLine("（$reason；已退回截图 OCR）")
        appendLine("活动窗口: $title")
        appendLine("--- OCR ---")
        append(if (text.isBlank()) "（OCR 没识别到文字）" else text)
        appendLine()
        appendLine("提示：OCR 没有控件 ID，只能按坐标点击。")
    }.trim()
}

/**
 * Linux: pyatspi 遍历活动窗口。
 *
 * stdout 里可能混有 GTK 警告，所以用标记定位：
 *   AAIM_TREE_BEGIN
 *   [e3] push button 确定 (100,200 80x30)
 *   AAIM_ELEM_BEGIN
 *   3<TAB>push button<TAB>确定<TAB>100<TAB>200<TAB>80<TAB>30
 */
internal val LINUX_ATSPI_SCRIPT = """
import sys, time

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

try:
    import pyatspi
except Exception as e:
    print("AAIM_TREE_ERROR: 没有 pyatspi (%s)" % e)
    sys.exit(0)

LIMIT = 600
DEADLINE = time.time() + 8.0

def safe(fn, default=""):
    try:
        v = fn()
        return default if v is None else v
    except Exception:
        return default

def role_of(n):
    return safe(n.getRoleName, "")

def name_of(n):
    return (safe(lambda: n.name, "") or "").strip()

def text_of(n):
    try:
        t = n.queryText()
        return (t.getText(0, min(t.characterCount, 160)) or "").strip()
    except Exception:
        return ""

def extents(n):
    try:
        c = n.queryComponent()
        e = c.getExtents(pyatspi.DESKTOP_COORDS)
        return (int(e.x), int(e.y), int(e.width), int(e.height))
    except Exception:
        return (0, 0, 0, 0)

def has_state(n, st):
    try:
        return n.getState().contains(st)
    except Exception:
        return False

try:
    desk = pyatspi.Registry.getDesktop(0)
except Exception as e:
    print("AAIM_TREE_ERROR: AT-SPI 桌面不可用 (%s)" % e)
    sys.exit(0)

windows = []
try:
    napps = desk.childCount
except Exception:
    napps = 0
for i in range(napps):
    try:
        app = desk.getChildAtIndex(i)
    except Exception:
        continue
    if app is None:
        continue
    try:
        nwin = app.childCount
    except Exception:
        nwin = 0
    for j in range(nwin):
        try:
            w = app.getChildAtIndex(j)
        except Exception:
            continue
        if w is None:
            continue
        if role_of(w) in ("frame", "dialog", "window", "alert"):
            windows.append(w)

root = None
for w in windows:
    if has_state(w, pyatspi.STATE_ACTIVE):
        root = w
        break
if root is None:
    for w in windows:
        if has_state(w, pyatspi.STATE_SHOWING):
            root = w
            break
if root is None and windows:
    root = windows[0]
if root is None:
    print("AAIM_TREE_ERROR: AT-SPI 没找到窗口（应用未暴露无障碍树，或 Wayland 下未启用）")
    sys.exit(0)

lines = []
elems = []
title = name_of(root) or "(无标题)"
lines.append("[AT-SPI] 活动窗口: " + title)
count = [0]

def walk(n, d):
    if n is None or count[0] >= LIMIT or time.time() > DEADLINE:
        return
    count[0] += 1
    r = role_of(n)
    label = name_of(n) or text_of(n)
    label = " ".join(label.split())
    if label and r != "application":
        if len(label) > 160:
            label = label[:160] + "…"
        idx = count[0]
        x, y, w, h = extents(n)
        lines.append("  " * d + "[e%d] %s %s (%d,%d %dx%d)" % (idx, r or "?", label, x, y, w, h))
        elems.append("%d\t%s\t%s\t%d\t%d\t%d\t%d" % (idx, r or "?", label, x, y, w, h))
    try:
        nc = n.childCount
    except Exception:
        nc = 0
    for k in range(nc):
        if count[0] >= LIMIT or time.time() > DEADLINE:
            break
        try:
            c = n.getChildAtIndex(k)
        except Exception:
            continue
        walk(c, d + 1)

walk(root, 0)
if count[0] >= LIMIT:
    lines.append("…(AT-SPI 节点超过 %d，已截断)" % LIMIT)
elif time.time() > DEADLINE:
    lines.append("…(AT-SPI 遍历超时，已截断)")
print("AAIM_TREE_BEGIN")
print("\n".join(lines))
print("AAIM_ELEM_BEGIN")
for e in elems:
    print(e)
""".trimIndent()

/**
 * Windows: UIAutomation 从焦点控件向上找到顶层窗口，再向下枚举。
 * 每个节点输出 ControlType / Name / BoundingRectangle，并带 [e<idx>] 编号。
 */
internal val WINDOWS_UIA_SCRIPT = """
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
${'$'}OutputEncoding = [System.Text.Encoding]::UTF8
${'$'}ErrorActionPreference = 'Stop'
try {
    Add-Type -AssemblyName UIAutomationClient
    Add-Type -AssemblyName UIAutomationTypes
} catch {
    Write-Output ('AAIM_UIA_ERROR: 加载 UIAutomation 失败: ' + ${'$'}_.Exception.Message)
    exit 0
}
try {
    ${'$'}focused = [System.Windows.Automation.AutomationElement]::FocusedElement
    if (${'$'}null -eq ${'$'}focused) {
        try {
            Add-Type -MemberDefinition '[DllImport("user32.dll")] public static extern System.IntPtr GetForegroundWindow();' -Name Native -Namespace Aaim
            ${'$'}hwnd = [Aaim.Native]::GetForegroundWindow()
            if (${'$'}hwnd -ne [System.IntPtr]::Zero) {
                ${'$'}focused = [System.Windows.Automation.AutomationElement]::FromHandle(${'$'}hwnd)
            }
        } catch {}
    }
    if (${'$'}null -eq ${'$'}focused) {
        Write-Output 'AAIM_UIA_ERROR: 没有焦点控件，也拿不到前台窗口'
        exit 0
    }

    ${'$'}walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
    ${'$'}root = ${'$'}focused
    for (${'$'}i = 0; ${'$'}i -lt 32; ${'$'}i++) {
        ${'$'}parent = ${'$'}null
        try { ${'$'}parent = ${'$'}walker.GetParent(${'$'}root) } catch { break }
        if (${'$'}null -eq ${'$'}parent) { break }
        ${'$'}ptype = ''
        try { ${'$'}ptype = ${'$'}parent.Current.ControlType.ProgrammaticName } catch { break }
        if (${'$'}ptype -eq 'ControlType.Desktop') { break }
        ${'$'}root = ${'$'}parent
    }
    try {
        if (${'$'}root.Current.ControlType -eq [System.Windows.Automation.ControlType]::Desktop) {
            Write-Output 'AAIM_UIA_ERROR: 焦点在桌面上，没有可枚举的前台窗口'
            exit 0
        }
    } catch {}

    ${'$'}global:aaimLines = New-Object System.Collections.Generic.List[string]
    ${'$'}global:aaimElems = New-Object System.Collections.Generic.List[string]
    ${'$'}global:aaimCount = 0
    ${'$'}global:aaimSw = [System.Diagnostics.Stopwatch]::StartNew()
    function Walk-Uia(${'$'}el, ${'$'}d) {
        if (${'$'}null -eq ${'$'}el -or ${'$'}global:aaimCount -ge 600 -or ${'$'}d -gt 12 -or ${'$'}global:aaimSw.Elapsed.TotalSeconds -gt 5) { return }
        ${'$'}global:aaimCount++
        ${'$'}type = ''
        ${'$'}name = ''
        try {
            ${'$'}type = ${'$'}el.Current.ControlType.ProgrammaticName -replace '^ControlType\.', ''
            ${'$'}name = ${'$'}el.Current.Name
        } catch { return }
        if (${'$'}null -ne ${'$'}name) { ${'$'}name = (${'$'}name -replace '\s+', ' ').Trim() }
        if (${'$'}name) {
            if (${'$'}name.Length -gt 160) { ${'$'}name = ${'$'}name.Substring(0, 160) + '…' }
            ${'$'}x = 0; ${'$'}y = 0; ${'$'}w = 0; ${'$'}h = 0
            try {
                ${'$'}r = ${'$'}el.Current.BoundingRectangle
                if (-not ${'$'}r.IsEmpty) {
                    ${'$'}x = [int]${'$'}r.X; ${'$'}y = [int]${'$'}r.Y
                    ${'$'}w = [int]${'$'}r.Width; ${'$'}h = [int]${'$'}r.Height
                }
            } catch {}
            ${'$'}idx = ${'$'}global:aaimCount
            ${'$'}global:aaimLines.Add(('  ' * ${'$'}d) + '[e' + ${'$'}idx + '] ' + ${'$'}type + ' ' + ${'$'}name + ' (' + ${'$'}x + ',' + ${'$'}y + ' ' + ${'$'}w + 'x' + ${'$'}h + ')')
            ${'$'}global:aaimElems.Add(('' + ${'$'}idx + "`t" + ${'$'}type + "`t" + ${'$'}name + "`t" + ${'$'}x + "`t" + ${'$'}y + "`t" + ${'$'}w + "`t" + ${'$'}h))
        }
        ${'$'}child = ${'$'}null
        try { ${'$'}child = ${'$'}walker.GetFirstChild(${'$'}el) } catch { return }
        while (${'$'}null -ne ${'$'}child) {
            Walk-Uia ${'$'}child (${'$'}d + 1)
            if (${'$'}global:aaimCount -ge 600) { break }
            try { ${'$'}child = ${'$'}walker.GetNextSibling(${'$'}child) } catch { break }
        }
    }
    Walk-Uia ${'$'}root 0

    ${'$'}title = ''
    try { ${'$'}title = ${'$'}root.Current.Name } catch {}
    if (${'$'}null -eq ${'$'}title) { ${'$'}title = '' }
    Write-Output 'AAIM_UIA_BEGIN'
    Write-Output ('[UIA] 活动窗口: ' + ${'$'}title)
    foreach (${'$'}line in ${'$'}global:aaimLines) { Write-Output ${'$'}line }
    Write-Output 'AAIM_ELEM_BEGIN'
    foreach (${'$'}line in ${'$'}global:aaimElems) { Write-Output ${'$'}line }
} catch {
    Write-Output ('AAIM_UIA_ERROR: ' + ${'$'}_.Exception.Message)
}
""".trimIndent()

/**
 * Linux: 用 gi/Atspi 快速列出窗口（约 0.1s），并标记 focused。
 * 只遍历 application -> frame，不遍历整棵树，所以比 tine windows 的兜底快很多。
 */
internal val LINUX_GI_WINDOWS_SCRIPT = """
import sys
try:
    import gi
    gi.require_version('Atspi', '2.0')
    from gi.repository import Atspi
except Exception as e:
    print("AAIM_GI_ERROR: %s" % e)
    sys.exit(0)

Atspi.init()
desk = Atspi.get_desktop(0)
rows = []
for i in range(desk.get_child_count()):
    app = desk.get_child_at_index(i)
    if not app:
        continue
    aname = (app.get_name() or '').replace('	', ' ')
    for j in range(app.get_child_count()):
        w = app.get_child_at_index(j)
        if not w:
            continue
        role = (w.get_role_name() or '').lower()
        if role not in ('frame', 'dialog', 'window', 'alert'):
            continue
        try:
            focused = w.get_state_set().contains(Atspi.StateType.ACTIVE)
        except Exception:
            focused = False
        x = y = wd = ht = 0
        try:
            c = w.get_component_iface()
            if c:
                e = c.get_extents(Atspi.CoordType.SCREEN)
                x, y, wd, ht = int(e.x), int(e.y), int(e.width), int(e.height)
        except Exception:
            pass
        rows.append((aname, (w.get_name() or '').replace('	', ' '), x, y, wd, ht, 1 if focused else 0))

print("AAIM_WIN_BEGIN")
for r in rows:
    print("%s	%s	%d	%d	%d	%d	%d" % r)
""".trimIndent()

/**
 * Linux: 整个桌面的 AT-SPI 树（所有应用），带 eN 编号和坐标。
 * 与 tine tree 的全桌面模式相比，这里限制 1200 节点 / 8 秒，避免一次读 40 秒。
 */
internal val LINUX_ALL_A11Y_SCRIPT = """
import sys, time

try:
    import gi
    gi.require_version('Atspi', '2.0')
    from gi.repository import Atspi
except Exception as e:
    print("AAIM_GI_ERROR: %s" % e)
    sys.exit(0)

Atspi.init()
desk = Atspi.get_desktop(0)
deadline = time.time() + 8.0
MAX_TOTAL = 1400
MAX_PER_APP = 250
count = 0
lines = []
elems = []


def extents(n):
    try:
        c = n.get_component_iface()
        if not c:
            return (0, 0, 0, 0)
        e = c.get_extents(Atspi.CoordType.SCREEN)
        return (int(e.x), int(e.y), int(e.width), int(e.height))
    except Exception:
        return (0, 0, 0, 0)


def walk(n, depth, app_start):
    global count
    if n is None or count >= MAX_TOTAL or count - app_start >= MAX_PER_APP:
        return
    if time.time() > deadline or depth > 8:
        return
    count += 1
    try:
        role = (n.get_role_name() or '').lower()
        name = (n.get_name() or '').strip()
    except Exception:
        return
    if name:
        x, y, w, h = extents(n)
        idx = count
        label = " ".join(name.split())[:120]
        lines.append("%s[e%d] %s %s (%d,%d %dx%d)" % ("  " * depth, idx, role, label, x, y, w, h))
        elems.append("%d\t%s\t%s\t%d\t%d\t%d\t%d" % (idx, role or "?", label, x, y, w, h))
    try:
        nchild = n.get_child_count()
    except Exception:
        nchild = 0
    for i in range(nchild):
        if count >= MAX_TOTAL or time.time() > deadline:
            break
        try:
            c = n.get_child_at_index(i)
        except Exception:
            continue
        walk(c, depth + 1, app_start)


for i in range(desk.get_child_count()):
    if count >= MAX_TOTAL or time.time() > deadline:
        break
    try:
        app = desk.get_child_at_index(i)
    except Exception:
        continue
    if not app:
        continue
    try:
        aname = app.get_name() or ""
    except Exception:
        aname = ""
    if not aname:
        continue
    lines.append("")
    lines.append("[应用] " + aname)
    walk(app, 1, count)

print("AAIM_ALL_BEGIN")
print("\n".join(lines))
print("AAIM_ELEM_BEGIN")
for e in elems:
    print(e)
""".trimIndent()
