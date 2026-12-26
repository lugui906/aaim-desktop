[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes

$root = [System.Windows.Automation.AutomationElement]::RootElement
$walker = [System.Windows.Automation.TreeWalker]::ControlViewWalker
$global:AAIM_N = 0
$global:AAIM_LINES = New-Object System.Collections.Generic.List[string]
$global:AAIM_ELEMS = New-Object System.Collections.Generic.List[string]
$sw = [System.Diagnostics.Stopwatch]::StartNew()

function Walk-Uia($el, $d) {
    if ($null -eq $el -or $global:AAIM_N -ge 1200 -or $d -gt 8 -or $sw.Elapsed.TotalSeconds -gt 8) { return }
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
            if (-not $r.IsEmpty) {
                $x = [int]$r.X; $y = [int]$r.Y; $w = [int]$r.Width; $h = [int]$r.Height
            }
        } catch {}
        $idx = $global:AAIM_N
        $global:AAIM_LINES.Add(('  ' * $d) + "[e$idx] $type $name ($x,$y ${w}x$h)")
        $global:AAIM_ELEMS.Add(('' + $idx + "`t" + $type + "`t" + $name + "`t" + $x + "`t" + $y + "`t" + $w + "`t" + $h))
    }
    $child = $null
    try { $child = $walker.GetFirstChild($el) } catch { return }
    while ($null -ne $child) {
        Walk-Uia $child ($d + 1)
        if ($global:AAIM_N -ge 1200) { break }
        try { $child = $walker.GetNextSibling($child) } catch { break }
    }
}

Walk-Uia $root 0
Write-Output 'AAIM_UIA_ALL_BEGIN'
$global:AAIM_LINES | ForEach-Object { Write-Output $_ }
Write-Output 'AAIM_ELEM_BEGIN'
$global:AAIM_ELEMS | ForEach-Object { Write-Output $_ }
