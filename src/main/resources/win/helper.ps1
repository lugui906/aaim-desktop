$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class AaimH {
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetClassName(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int x, int y);
    [DllImport("user32.dll")] public static extern void mouse_event(int f, int x, int y, int d, int e);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int Left, Top, Right, Bottom; }
}
'@

$global:AAIM_EL = @{}

function Emit($obj) {
    try { $obj | ConvertTo-Json -Compress -Depth 6 } catch { Write-Output '{"ok":false,"error":"json"}' }
}

function Get-WindowTexts() {
    $fg = [AaimH]::GetForegroundWindow()
    $global:AAIM_WIN = New-Object System.Collections.Generic.List[string]
    $cb = [AaimH+EnumProc]{
        param([IntPtr]$h, [IntPtr]$l)
        if ([AaimH]::IsWindowVisible($h)) {
            $sb = New-Object System.Text.StringBuilder 512
            [void][AaimH]::GetWindowText($h, $sb, 512)
            $title = $sb.ToString()
            if ($title) {
                $r = [AaimH+RECT]::new()
                [void][AaimH]::GetWindowRect($h, [ref]$r)
                $procId = [uint32]0
                [void][AaimH]::GetWindowThreadProcessId($h, [ref]$procId)
                $proc = ''
                try { $proc = (Get-Process -Id $procId -ErrorAction Stop).ProcessName } catch {}
                $foc = ''
                if ($h.ToInt64() -eq $fg.ToInt64()) { $foc = ' (focused)' }
                $global:AAIM_WIN.Add(("{0} [{1}] {2}x{3} at ({4},{5}){6}" -f $title, $proc, ($r.Right-$r.Left), ($r.Bottom-$r.Top), $r.Left, $r.Top, $foc))
            }
        }
        return $true
    }
    [void][AaimH]::EnumWindows($cb, [IntPtr]::Zero)
    return ($global:AAIM_WIN -join "`n")
}

function Click-At([int]$x, [int]$y, [string]$button) {
    [void][AaimH]::SetCursorPos($x, $y)
    if ($button -eq 'right') {
        [AaimH]::mouse_event(8, 0, 0, 0, 0)
        [AaimH]::mouse_event(16, 0, 0, 0, 0)
    } else {
        [AaimH]::mouse_event(2, 0, 0, 0, 0)
        [AaimH]::mouse_event(4, 0, 0, 0, 0)
    }
}

function Get-Actions($el) {
    $acts = @()
    $pairs = @(
        @('invoke', [System.Windows.Automation.InvokePattern]::Pattern),
        @('toggle', [System.Windows.Automation.TogglePattern]::Pattern),
        @('select', [System.Windows.Automation.SelectionItemPattern]::Pattern),
        @('expand', [System.Windows.Automation.ExpandCollapsePattern]::Pattern)
    )
    foreach ($pair in $pairs) {
        $p = $null
        try {
            if ($el.TryGetCurrentPattern($pair[1], [ref]$p)) { $acts += $pair[0] }
        } catch {}
    }
    return $acts
}

function Get-AaimWindow() {
    # 新版 Aaim 外壳进程名就是 Aaim（WinForms + WebView2）；老版本是 javaw
    foreach ($name in @('Aaim', 'javaw', 'java')) {
        $p = Get-Process -Name $name -ErrorAction SilentlyContinue |
             Where-Object { $_.MainWindowHandle -ne 0 } |
             Select-Object -First 1
        if ($p) { return [IntPtr]$p.MainWindowHandle }
    }
    return [IntPtr]::Zero
}

function Get-RootElement() {
    # 必须以前台窗口为准。FocusedElement 可能是上一个窗口（比如 Aaim 宿主）
    # 里残留的焦点；而 FromHandle 对部分 Explorer 窗口拿不到子控件，
    # 所以先用 RootElement 的顶层窗口按 NativeWindowHandle 匹配（uia_dump.ps1 同款做法）。
    $h = [AaimH]::GetForegroundWindow()
    if ($h -ne [IntPtr]::Zero) {
        try {
            $desktop = [System.Windows.Automation.AutomationElement]::RootElement
            $wins = $desktop.FindAll(
                [System.Windows.Automation.TreeScope]::Children,
                [System.Windows.Automation.Condition]::TrueCondition)
            $want = $h.ToInt64()
            foreach ($w in $wins) {
                $nh = 0L
                try { $nh = [int64]$w.Current.NativeWindowHandle } catch { continue }
                if ($nh -eq $want) { return $w }
            }
        } catch { }
        $el = $null
        try { $el = [System.Windows.Automation.AutomationElement]::FromHandle($h) } catch { }
        if ($null -ne $el) { return $el }
    }
    $el = [System.Windows.Automation.AutomationElement]::FocusedElement
    if ($null -ne $el) {
        $walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
        for ($i = 0; $i -lt 24; $i++) {
            $parent = $null
            try { $parent = $walker.GetParent($el) } catch { break }
            if ($null -eq $parent) { break }
            try {
                if ($parent.Current.ControlType -eq [System.Windows.Automation.ControlType]::Desktop) { break }
            } catch { break }
            $el = $parent
        }
        return $el
    }
    return $null
}

function Build-Tree() {
    $root = Get-RootElement
    if ($null -eq $root) { return @{ ok = $false; error = 'no foreground window' } }
    $walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
    $global:AAIM_EL = @{}
    $global:AAIM_N = 0
    $lines = New-Object System.Collections.Generic.List[string]
    $elems = New-Object System.Collections.Generic.List[string]
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $title = ''
    try { $title = $root.Current.Name } catch {}

    function Walk($el, $d) {
        if ($null -eq $el -or $global:AAIM_N -ge 600 -or $d -gt 8 -or $sw.Elapsed.TotalSeconds -gt 2.5) { return }
        $global:AAIM_N++
        $type = ''
        $name = ''
        try {
            $type = $el.Current.ControlType.ProgrammaticName -replace '^ControlType\.', ''
            $name = $el.Current.Name
        } catch { return }
        if ($null -ne $name) { $name = ($name -replace '\s+', ' ').Trim() }
        if ($name) {
            if ($name.Length -gt 120) { $name = $name.Substring(0, 120) + '…' }
            $x = 0; $y = 0; $w = 0; $h = 0
            try {
                $r = $el.Current.BoundingRectangle
                if (-not $r.IsEmpty) { $x = [int]$r.X; $y = [int]$r.Y; $w = [int]$r.Width; $h = [int]$r.Height }
            } catch {}
            $acts = @()
            $actionable = @('Button', 'CheckBox', 'RadioButton', 'MenuItem', 'ListItem', 'TabItem', 'Hyperlink', 'TreeItem', 'SplitButton')
            if ($global:AAIM_N -le 300 -and $type -in $actionable) { $acts = Get-Actions $el }
            $idx = $global:AAIM_N
            $rid = "e$idx"
            $global:AAIM_EL[$rid] = $el
            $actTxt = ''
            if ($acts.Count -gt 0) { $actTxt = '  {' + ($acts -join ',') + '}' }
            $lines.Add(('  ' * $d) + "[$rid] $type $name ($x,$y ${w}x$h)$actTxt")
            $elems.Add(("{0}`t{1}`t{2}`t{3}`t{4}`t{5}`t{6}`t{7}" -f $idx, $type, $name, $x, $y, $w, $h, ($acts -join ',')))
        }
        $child = $null
        try { $child = $walker.GetFirstChild($el) } catch { return }
        while ($null -ne $child) {
            Walk $child ($d + 1)
            if ($global:AAIM_N -ge 600) { break }
            try { $child = $walker.GetNextSibling($child) } catch { break }
        }
    }
    Walk $root 0

    # ControlViewWalker 在部分 Explorer 窗口上会返回空树；uia_dump.ps1 证明
    # FindAll(Descendants) 能读到。空树时用扁平枚举兜底（限 600 节点 / 2 秒）。
    if ($elems.Count -eq 0) {
        $global:AAIM_N = 0
        $global:AAIM_EL = @{}
        $flatSw = [System.Diagnostics.Stopwatch]::StartNew()
        try {
            $items = $root.FindAll(
                [System.Windows.Automation.TreeScope]::Descendants,
                [System.Windows.Automation.Condition]::TrueCondition)
            $flatActionable = @('Button', 'CheckBox', 'RadioButton', 'MenuItem', 'ListItem', 'DataItem', 'TabItem', 'Hyperlink', 'TreeItem', 'SplitButton')
            foreach ($e in $items) {
                if ($global:AAIM_N -ge 600 -or $flatSw.Elapsed.TotalSeconds -gt 2) { break }
                $t = ''
                $n = ''
                try {
                    $t = $e.Current.ControlType.ProgrammaticName -replace '^ControlType\.', ''
                    $n = $e.Current.Name
                } catch { continue }
                if ([string]::IsNullOrWhiteSpace($n)) { continue }
                $n = ($n -replace '\s+', ' ').Trim()
                if ($n.Length -gt 120) { $n = $n.Substring(0, 120) + '…' }
                $off = $false
                try { $off = $e.Current.IsOffscreen } catch { }
                if ($off) { continue }
                $x = 0; $y = 0; $w = 0; $hgt = 0
                try {
                    $r = $e.Current.BoundingRectangle
                    if (-not $r.IsEmpty) { $x = [int]$r.X; $y = [int]$r.Y; $w = [int]$r.Width; $hgt = [int]$r.Height }
                } catch { }
                $acts = @()
                if ($global:AAIM_N -le 300 -and $t -in $flatActionable) { $acts = Get-Actions $e }
                $global:AAIM_N++
                $rid = "e$($global:AAIM_N)"
                $global:AAIM_EL[$rid] = $e
                $actTxt = ''
                if ($acts.Count -gt 0) { $actTxt = '  {' + ($acts -join ',') + '}' }
                $lines.Add("  [$rid] $t $n ($x,$y ${w}x${hgt})$actTxt")
                $elems.Add(("{0}`t{1}`t{2}`t{3}`t{4}`t{5}`t{6}`t{7}" -f $global:AAIM_N, $t, $n, $x, $y, $w, $hgt, ($acts -join ',')))
            }
        } catch { }
    }

    $head = "[UIA] 活动窗口: $title"
    return @{ ok = $true; tree = ($head + "`n" + ($lines -join "`n")); elems = ($elems -join "`n") }
}

function Invoke-Ref([string]$rid) {
    $el = $global:AAIM_EL[$rid]
    if ($null -eq $el) { return @{ ok = $false; error = 'no such ref' } }
    $p = $null
    try {
        if ($el.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$p)) { $p.Invoke(); return @{ ok = $true; action = 'invoke' } }
        if ($el.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$p)) { $p.Toggle(); return @{ ok = $true; action = 'toggle' } }
        if ($el.TryGetCurrentPattern([System.Windows.Automation.SelectionItemPattern]::Pattern, [ref]$p)) { $p.Select(); return @{ ok = $true; action = 'select' } }
        if ($el.TryGetCurrentPattern([System.Windows.Automation.ExpandCollapsePattern]::Pattern, [ref]$p)) { $p.Expand(); return @{ ok = $true; action = 'expand' } }
        $r = $el.Current.BoundingRectangle
        if (-not $r.IsEmpty) {
            Click-At ([int]($r.X + $r.Width / 2)) ([int]($r.Y + $r.Height / 2)) 'left'
            return @{ ok = $true; action = 'click' }
        }
    } catch {
        return @{ ok = $false; error = $_.Exception.Message }
    }
    return @{ ok = $false; noaction = $true }
}

while ($true) {
    $line = [Console]::In.ReadLine()
    if ($null -eq $line) { break }
    $line = $line.Trim()
    if ($line -eq '') { continue }
    try {
        $req = $line | ConvertFrom-Json
        $cmd = [string]$req.cmd
        switch ($cmd) {
            'ping' { Emit @{ ok = $true } }
            'windows' { Emit @{ ok = $true; text = (Get-WindowTexts) } }
            'active' {
                $t = Get-WindowTexts
                $f = ($t -split "`n" | Where-Object { $_ -match '\(focused\)$' } | Select-Object -First 1)
                if ($f) { $f = $f -replace ' \[[^\]]*\] \d+x\d+ at \(-?\d+,-?\d+\) \(focused\)$', '' }
                Emit @{ ok = $true; text = $f }
            }
            'foreground' {
                Emit @{ ok = $true; text = ([AaimH]::GetForegroundWindow().ToInt64().ToString()) }
            }
            'activeproc' {
                $h = [AaimH]::GetForegroundWindow()
                $procId = [uint32]0
                [void][AaimH]::GetWindowThreadProcessId($h, [ref]$procId)
                $p = ''
                try { $p = (Get-Process -Id $procId -ErrorAction Stop).ProcessName } catch { }
                Emit @{ ok = $true; text = $p }
            }
            'tree' { Emit (Build-Tree) }
            'invoke' { Emit (Invoke-Ref ([string]$req.ref)) }
            'click' { Click-At ([int]$req.x) ([int]$req.y) 'left'; Emit @{ ok = $true } }
            'double' {
                Click-At ([int]$req.x) ([int]$req.y) 'left'
                Start-Sleep -Milliseconds 70
                Click-At ([int]$req.x) ([int]$req.y) 'left'
                Emit @{ ok = $true }
            }
            'right' { Click-At ([int]$req.x) ([int]$req.y) 'right'; Emit @{ ok = $true } }
            'move' { [void][AaimH]::SetCursorPos([int]$req.x, [int]$req.y); Emit @{ ok = $true } }
            'scroll' {
                $d = if ([int]$req.n -ge 0) { 120 } else { -120 }
                $k = [Math]::Min([Math]::Abs([int]$req.n), 20)
                1..$k | ForEach-Object { [AaimH]::mouse_event(0x0800, 0, 0, $d, 0) }
                Emit @{ ok = $true }
            }
            'type' {
                [System.Windows.Forms.SendKeys]::SendWait([string]$req.keys)
                Emit @{ ok = $true }
            }
            'key' {
                [System.Windows.Forms.SendKeys]::SendWait([string]$req.keys)
                Emit @{ ok = $true }
            }
            'screenshot' {
                $b = [System.Windows.Forms.SystemInformation]::VirtualScreen
                $bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
                $g = [System.Drawing.Graphics]::FromImage($bmp)
                $g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size)
                $bmp.Save([string]$req.path, [System.Drawing.Imaging.ImageFormat]::Png)
                $g.Dispose(); $bmp.Dispose()
                Emit @{ ok = $true }
            }
            'minimize' {
                $h = Get-AaimWindow
                if ($h -eq [IntPtr]::Zero) { Emit @{ ok = $false; error = 'no Aaim window' } }
                else { [void][AaimH]::ShowWindow($h, 6); Emit @{ ok = $true } }
            }
            'restore' {
                $h = Get-AaimWindow
                if ($h -eq [IntPtr]::Zero) { Emit @{ ok = $false; error = 'no Aaim window' } }
                else {
                    [void][AaimH]::ShowWindow($h, 9)
                    [void][AaimH]::SetForegroundWindow($h)
                    Emit @{ ok = $true }
                }
            }
            'focus' {
                $ws = New-Object -ComObject WScript.Shell
                $ok = $ws.AppActivate([string]$req.title)
                Emit @{ ok = [bool]$ok }
            }
            'quit' { Emit @{ ok = $true }; return }
            default { Emit @{ ok = $false; error = 'unknown cmd' } }
        }
    } catch {
        Emit @{ ok = $false; error = $_.Exception.Message }
    }
}
