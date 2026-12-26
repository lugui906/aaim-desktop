param([string]$Query)
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'

try {
    Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class AaimAct {
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
    [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr h);
    [DllImport("user32.dll")] public static extern IntPtr SetFocus(IntPtr h);
    [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint a, uint b, bool attach);
    [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] public static extern bool AllowSetForegroundWindow(int pid);
    [DllImport("user32.dll")] public static extern void SwitchToThisWindow(IntPtr h, bool altTab);
    [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
}
'@
} catch {
    Write-Output ('ERROR: Add-Type failed: ' + $_.Exception.Message)
    exit 0
}

if ([string]::IsNullOrWhiteSpace($Query)) {
    Write-Output 'NOTFOUND'
    exit 0
}
$Query = $Query.Trim().Trim('"')
if ($Query.Contains(' [')) { $Query = $Query.Substring(0, $Query.IndexOf(' [')) }

$global:AAIM_CAND = New-Object System.Collections.Generic.List[object]
$global:AAIM_QUERY = $Query

$cb = [AaimAct+EnumProc]{
    param([IntPtr]$h, [IntPtr]$l)
    if (-not [AaimAct]::IsWindowVisible($h)) { return $true }
    $sb = New-Object System.Text.StringBuilder 512
    [void][AaimAct]::GetWindowText($h, $sb, 512)
    $title = $sb.ToString()
    if ([string]::IsNullOrWhiteSpace($title)) { return $true }

    $procId = [uint32]0
    [void][AaimAct]::GetWindowThreadProcessId($h, [ref]$procId)
    $pname = ''
    try { $pname = (Get-Process -Id $procId -ErrorAction Stop).ProcessName } catch { }

    $q = $global:AAIM_QUERY
    $score = 0
    if ($title.Equals($q, [System.StringComparison]::OrdinalIgnoreCase)) { $score = 100 }
    elseif ($pname.Equals($q, [System.StringComparison]::OrdinalIgnoreCase)) { $score = 90 }
    elseif ($title.StartsWith($q, [System.StringComparison]::OrdinalIgnoreCase)) { $score = 70 }
    elseif ($title.IndexOf($q, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) { $score = 50 }

    if ($score -gt 0) {
        $global:AAIM_CAND.Add([pscustomobject]@{ H = $h; T = $title; P = $pname; Score = $score })
    }
    return $true
}
[void][AaimAct]::EnumWindows($cb, [IntPtr]::Zero)

if ($global:AAIM_CAND.Count -eq 0) {
    Write-Output 'NOTFOUND'
    exit 0
}

$ranked = @($global:AAIM_CAND | Sort-Object Score -Descending)
$best = $ranked[0]
$same = @($ranked | Where-Object { [int]$_.Score -eq [int]$best.Score })
if ($same.Count -gt 1) {
    $list = ($same | Select-Object -First 8 | ForEach-Object { "「$($_.T)」[$($_.P)]" }) -join '；'
    Write-Output "AMBIGUOUS`t$list"
    exit 0
}

$h = [IntPtr]$best.H
if ([AaimAct]::IsIconic($h)) { [void][AaimAct]::ShowWindow($h, 9) } else { [void][AaimAct]::ShowWindow($h, 5) }
[void][AaimAct]::AllowSetForegroundWindow(-1)

# Windows 的前台锁：先按一下 Alt，再 SetForegroundWindow，通常能解锁
[AaimAct]::keybd_event(0x12, 0, 0, [UIntPtr]::Zero)
[void][AaimAct]::SetForegroundWindow($h)
[void][AaimAct]::BringWindowToTop($h)

$procId2 = [uint32]0
$tid = [AaimAct]::GetWindowThreadProcessId($h, [ref]$procId2)
$cur = [AaimAct]::GetCurrentThreadId()
[void][AaimAct]::AttachThreadInput($cur, $tid, $true)
[void][AaimAct]::SetForegroundWindow($h)
[void][AaimAct]::SetFocus($h)
[void][AaimAct]::AttachThreadInput($cur, $tid, $false)
[AaimAct]::keybd_event(0x12, 0, 2, [UIntPtr]::Zero)

Start-Sleep -Milliseconds 250
$now = [AaimAct]::GetForegroundWindow()
if ($now -ne $h) {
    [AaimAct]::SwitchToThisWindow($h, $true)
    Start-Sleep -Milliseconds 250
    $now = [AaimAct]::GetForegroundWindow()
}

if ($now -eq $h) {
    Write-Output "OK`t$($best.T)`t$($h.ToInt64())"
} else {
    $fsb = New-Object System.Text.StringBuilder 512
    [void][AaimAct]::GetWindowText($now, $fsb, 512)
    Write-Output "FAILED`t$($best.T)`t$($fsb.ToString())"
}
