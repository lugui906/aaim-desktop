param([string]$Title = "Aaim")
$ErrorActionPreference = 'SilentlyContinue'

Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
using System.Text;

public static class AaimTitle {
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetClassName(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    [DllImport("dwmapi.dll")] public static extern int DwmSetWindowAttribute(IntPtr h, int attr, ref int val, int size);
}
'@

$global:AAIM_TITLE_HWND = [IntPtr]::Zero
$cb = [AaimTitle+EnumProc]{
    param([IntPtr]$h, [IntPtr]$l)
    if ([AaimTitle]::IsWindowVisible($h)) {
        $cls = New-Object System.Text.StringBuilder 256
        [void][AaimTitle]::GetClassName($h, $cls, 256)
        if ($cls.ToString() -eq 'Chrome_WidgetWin_1') {
            $sb = New-Object System.Text.StringBuilder 512
            [void][AaimTitle]::GetWindowText($h, $sb, 512)
            if ($sb.ToString() -like "*$Title*") {
                $global:AAIM_TITLE_HWND = $h
                return $false
            }
        }
    }
    return $true
}
[void][AaimTitle]::EnumWindows($cb, [IntPtr]::Zero)

$h = $global:AAIM_TITLE_HWND
if ($h -eq [IntPtr]::Zero) { Write-Output 'NOTFOUND'; exit 1 }

# COLORREF = 0x00BBGGRR
$caption = 0x00F7F1EE   # #EEF1F7
$text    = 0x001E1C1C   # #1C1C1E
$light   = 0
[void][AaimTitle]::DwmSetWindowAttribute($h, 35, [ref]$caption, 4)
[void][AaimTitle]::DwmSetWindowAttribute($h, 36, [ref]$text, 4)
[void][AaimTitle]::DwmSetWindowAttribute($h, 20, [ref]$light, 4)
Write-Output 'OK'
