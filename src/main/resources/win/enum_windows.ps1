[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class AaimWin {
    public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("user32.dll")]
    public static extern bool EnumWindows(EnumWindowsProc cb, IntPtr lParam);

    [DllImport("user32.dll")]
    public static extern bool IsWindowVisible(IntPtr hWnd);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);

    [DllImport("user32.dll")]
    public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);

    [DllImport("user32.dll")]
    public static extern bool GetWindowRect(IntPtr hWnd, out RECT rect);

    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();

    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left; public int Top; public int Right; public int Bottom; }
}
'@

$fg = [AaimWin]::GetForegroundWindow()
$global:AAIM_WIN_LINES = New-Object System.Collections.Generic.List[string]

$cb = [AaimWin+EnumWindowsProc]{
    param([IntPtr]$h, [IntPtr]$l)
    if ([AaimWin]::IsWindowVisible($h)) {
        $sb = New-Object System.Text.StringBuilder 512
        [void][AaimWin]::GetWindowText($h, $sb, 512)
        $title = $sb.ToString()
        if ($title) {
            $r = [AaimWin+RECT]::new()
            [void][AaimWin]::GetWindowRect($h, [ref]$r)
            $procId = [uint32]0
            [void][AaimWin]::GetWindowThreadProcessId($h, [ref]$procId)
            $proc = ''
            try { $proc = (Get-Process -Id $procId -ErrorAction Stop).ProcessName } catch {}
            $w = $r.Right - $r.Left
            $hh = $r.Bottom - $r.Top
            $foc = ''
            if ($h.ToInt64() -eq $fg.ToInt64()) { $foc = ' (focused)' }
            $global:AAIM_WIN_LINES.Add(("{0} [{1}] {2}x{3} at ({4},{5}){6}" -f $title, $proc, $w, $hh, $r.Left, $r.Top, $foc))
        }
    }
    return $true
}
[void][AaimWin]::EnumWindows($cb, [IntPtr]::Zero)
$global:AAIM_WIN_LINES | ForEach-Object { Write-Output $_ }
