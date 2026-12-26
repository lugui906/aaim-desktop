<#
  Aaim —— Windows 安装后自检（在目标机 PowerShell 里跑）
  用法：
      powershell -ExecutionPolicy Bypass -File tools-windows-selftest.ps1
      powershell -ExecutionPolicy Bypass -File tools-windows-selftest.ps1 -InstallDir "D:\Aaim"
  检查：运行时 / Python Office 库 / UIAutomation / 截屏 / 剪贴板 / 主程序启动
#>
[CmdletBinding()]
param([string]$InstallDir = "")

$ErrorActionPreference = "Continue"
if (-not $InstallDir) { $InstallDir = Join-Path $env:LOCALAPPDATA "Programs\Aaim" }

$pass = 0; $fail = 0
function Check($name, $ok, $detail) {
    if ($ok) { $script:pass++; Write-Host ("[PASS] {0}  {1}" -f $name, $detail) -ForegroundColor Green }
    else     { $script:fail++; Write-Host ("[FAIL] {0}  {1}" -f $name, $detail) -ForegroundColor Red }
}

Write-Host "Aaim self-test  $InstallDir" -ForegroundColor Cyan

# 1) 文件
$java = Join-Path $InstallDir "runtime\bin\java.exe"
$py   = Join-Path $InstallDir "python\python.exe"
$lib  = Join-Path $InstallDir "app\lib"
Check "runtime\bin\java.exe" (Test-Path $java) $java
Check "python\python.exe" (Test-Path $py) $py
Check "app\lib" (Test-Path $lib) $lib

# 2) Java
if (Test-Path $java) {
    $v = & $java -version 2>&1 | Select-Object -First 1
    Check "Java 运行" ($LASTEXITCODE -eq 0) ($v -join " ")
}

# 3) Python Office 依赖
if (Test-Path $py) {
    $o = & $py -c "import docx, openpyxl, pptx; print('ok')" 2>&1
    Check "Office 库 (docx/xlsx/pptx)" (($o -join "") -match "ok") ($o -join " ")
}

# 3b) OCR（随包 RapidOCR）
if (Test-Path $py) {
    $o = & $py -c "from rapidocr import RapidOCR; print('ocr ok')" 2>&1
    Check "OCR (RapidOCR)" (($o -join "") -match "ocr ok") ($o -join " ")
}

# 4) 主程序（--selftest / --doctor 不启服务）
if (Test-Path $java -and (Test-Path $lib)) {
    $o = & $java -cp "$lib\*" aaim.MainKt --selftest 2>&1
    Check "主程序 --selftest" (($o -join " ") -match "platform=windows") (($o | Select-Object -Last 2) -join " | ")
    $d = & $java -cp "$lib\*" aaim.MainKt --doctor 2>&1
    Check "诊断 --doctor" (($d -join " ") -match "uia=ok") (($d | Select-Object -First 4) -join " | ")
}

# 5) UIAutomation
try {
    Add-Type -AssemblyName UIAutomationClient
    Add-Type -AssemblyName UIAutomationTypes
    $el = [System.Windows.Automation.AutomationElement]::FocusedElement
    $name = ""
    if ($null -ne $el) { try { $name = $el.Current.Name } catch {} }
    Check "UIAutomation" $true ("焦点: " + $name)
} catch {
    Check "UIAutomation" $false $_.Exception.Message
}

# 6) 截屏（全屏）
try {
    Add-Type -AssemblyName System.Windows.Forms, System.Drawing
    $b = [System.Windows.Forms.SystemInformation]::VirtualScreen
    $bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    $g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size)
    $tmp = Join-Path $env:TEMP "aaim-selftest.png"
    $bmp.Save($tmp, [System.Drawing.Imaging.ImageFormat]::Png)
    $g.Dispose(); $bmp.Dispose()
    Check "截屏" (Test-Path $tmp) ("$($b.Width)x$($b.Height) -> $tmp")
} catch {
    Check "截屏" $false $_.Exception.Message
}

# 7) 剪贴板
try {
    Set-Clipboard -Value "aaim-clipboard-test"
    $t = Get-Clipboard -Raw
    Check "剪贴板" ($t -match "aaim-clipboard-test") $t
} catch {
    Check "剪贴板" $false $_.Exception.Message
}

# 8) SendKeys 语法翻译（不实际敲键）
try {
    Add-Type -AssemblyName System.Windows.Forms
    Check "SendKeys 可用" $true "（实际敲键需要前台窗口，请用 aaim.bat 手动验证）"
} catch {
    Check "SendKeys" $false $_.Exception.Message
}

Write-Host ""
Write-Host ("结果: {0} 通过, {1} 失败" -f $pass, $fail) -ForegroundColor Cyan
if ($fail -gt 0) { exit 1 }
