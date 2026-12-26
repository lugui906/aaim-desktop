<#
============================================================
  Aaim —— 准备 Windows MSI 的 payload
============================================================
  用法（在工程根目录，PowerShell）：
      powershell -ExecutionPolicy Bypass -File prepare-payload.ps1
      powershell -ExecutionPolicy Bypass -File prepare-payload.ps1 -Arch arm64
      powershell -ExecutionPolicy Bypass -File prepare-payload.ps1 -SkipBuild -SkipJre

  产物目录（默认 build\payload-<arch>\）：
      app\            Gradle installDist 的输出（bin\ + lib\）
      runtime\        精简 JRE（jlink）或下载的 Temurin JRE
      python\         嵌入式 Python + python-docx / openpyxl / python-pptx
      aaim.ico
      aaim.bat
      requirements-office.txt

  说明：
    - 有 JDK 17+ 时用 jlink 生成最小运行时；否则自动下载 Temurin JRE。
    - Python 用 python.org 的 embeddable 包；依赖装在 Lib\site-packages。
    - 全程只需要联网一次（Python / pip / JRE）。
============================================================
#>
[CmdletBinding()]
param(
    [ValidateSet("x64", "arm64")][string]$Arch = "x64",
    [string]$PayloadDir = "",
    [string]$PyVersion = "3.12.7",
    [string]$JreDir = "",
    [switch]$SkipBuild,
    [switch]$SkipPython,
    [switch]$SkipJre,
    [switch]$Rebuild
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
if (-not $Root) { $Root = (Get-Location).Path }
if (-not $PayloadDir) { $PayloadDir = Join-Path $Root "build\payload-$Arch" }

function Info($m) { Write-Host "[Aaim] $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "[Aaim] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "[Aaim] $m" -ForegroundColor Yellow }
function Die($m)  { Write-Host "[Aaim] $m" -ForegroundColor Red; throw $m }

if ($Rebuild -and (Test-Path $PayloadDir)) {
    Info "清理旧 payload: $PayloadDir"
    Remove-Item -Recurse -Force $PayloadDir
}
New-Item -ItemType Directory -Force -Path $PayloadDir | Out-Null

# ---------- 1) 构建 ----------
if (-not $SkipBuild) {
    $gw = Join-Path $Root "gradlew.bat"
    if (Test-Path $gw) {
        Info "gradlew clean installDist ..."
        & $gw clean installDist --no-daemon
    } else {
        Info "gradle clean installDist ..."
        & gradle clean installDist --no-daemon
    }
    if ($LASTEXITCODE -ne 0) { Die "Gradle 构建失败" }
}

$install = Join-Path $Root "build\install\aaim"
if (-not (Test-Path $install)) { Die "找不到 build\install\aaim，先跑 gradlew installDist" }

# ---------- 2) 应用文件 ----------
$appDir = Join-Path $PayloadDir "app"
if (Test-Path $appDir) { Remove-Item -Recurse -Force $appDir }
Copy-Item -Recurse -Force $install $appDir
Info "app -> $appDir"

Copy-Item -Force (Join-Path $Root "requirements-office.txt") $PayloadDir
Copy-Item -Force (Join-Path $Root "installer\aaim.ico") $PayloadDir
foreach ($doc in @("README.md", "README-WINDOWS.md", "CHANGELOG.md", "installer\License.txt")) {
    $src = Join-Path $Root $doc
    if (Test-Path $src) { Copy-Item -Force $src $PayloadDir }
}

@'
@echo off
set AAIM_HOME=%~dp0
"%~dp0runtime\bin\java.exe" -cp "%~dp0app\lib\*" aaim.MainKt %*
'@ | Set-Content -Path (Join-Path $PayloadDir "aaim.bat") -Encoding ASCII

# ---------- 3) 嵌入式 Python ----------
if (-not $SkipPython) {
    $pyDir = Join-Path $PayloadDir "python"
    $pyExe = Join-Path $pyDir "python.exe"
    New-Item -ItemType Directory -Force -Path $pyDir | Out-Null

    if (-not (Test-Path $pyExe)) {
        $zipArch = if ($Arch -eq "arm64") { "arm64" } else { "amd64" }
        $zip = Join-Path $env:TEMP "python-$PyVersion-embed-$zipArch.zip"
        $url = "https://www.python.org/ftp/python/$PyVersion/python-$PyVersion-embed-$zipArch.zip"
        Info "下载 $url"
        Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing
        Expand-Archive -Path $zip -DestinationPath $pyDir -Force
        Remove-Item $zip -Force
    } else {
        Info "已有嵌入式 Python，跳过解压"
    }

    # 嵌入式发行版默认关闭 site-packages
    $pth = Get-ChildItem -Path $pyDir -Filter "python*._pth" | Select-Object -First 1
    if ($pth) {
        $lines = @(Get-Content $pth.FullName)
        $out = @()
        foreach ($l in $lines) {
            if ($l -match '^\s*#\s*import site') { $out += "import site" }
            elseif ($l -match '^\s*import site') { $out += "import site" }
            else { $out += $l }
        }
        if ($out -notcontains "Lib\site-packages") { $out += "Lib\site-packages" }
        Set-Content -Path $pth.FullName -Value $out -Encoding ASCII
    }
    New-Item -ItemType Directory -Force -Path (Join-Path $pyDir "Lib\site-packages") | Out-Null

    if (-not (Test-Path (Join-Path $pyDir "Lib\site-packages\pip"))) {
        $getpip = Join-Path $env:TEMP "get-pip.py"
        Info "安装 pip ..."
        Invoke-WebRequest -Uri "https://bootstrap.pypa.io/get-pip.py" -OutFile $getpip -UseBasicParsing
        & $pyExe $getpip
        Remove-Item $getpip -Force
    }

    Info "安装 Office 依赖（python-docx / openpyxl / python-pptx）..."
    & $pyExe -m pip install --no-warn-script-location --disable-pip-version-check `
        -r (Join-Path $PayloadDir "requirements-office.txt")
    if ($LASTEXITCODE -ne 0) { Warn "pip 安装失败；Office 生成会不可用" }

    & $pyExe -c "import docx, openpyxl, pptx; print('office libs ok')"
    if ($LASTEXITCODE -ne 0) { Warn "Office 依赖自检失败" }

    # 触发 RapidOCR 首次模型下载，把模型放进 payload（否则目标机首次 OCR 可能联网失败）
    try {
        Info "预热 OCR 模型 ..."
        $probe = Join-Path $PayloadDir "ocr-probe.png"
        Add-Type -AssemblyName System.Drawing
        $bmp = New-Object System.Drawing.Bitmap 320, 80
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        $g.Clear([System.Drawing.Color]::White)
        $font = New-Object System.Drawing.Font("Arial", 24)
        $g.DrawString("Aaim OCR", $font, [System.Drawing.Brushes]::Black, 10, 20)
        $g.Dispose()
        $bmp.Save($probe, [System.Drawing.Imaging.ImageFormat]::Png)
        $bmp.Dispose()
        & $pyExe -c "from rapidocr import RapidOCR; RapidOCR()(r'$probe')"
        Remove-Item $probe -Force -ErrorAction SilentlyContinue
        Ok "OCR 模型就绪"
    } catch {
        Warn "OCR 预热失败（目标机首次使用可能需联网）: $($_.Exception.Message)"
    }
}

# ---------- 4) Java 运行时 ----------
if (-not $SkipJre) {
    $rt = Join-Path $PayloadDir "runtime"
    if (Test-Path $rt) { Remove-Item -Recurse -Force $rt }

    if ($JreDir) {
        Info "使用指定的 JRE: $JreDir"
        Copy-Item -Recurse -Force $JreDir $rt
    } else {
        $jlink = $null
        if ($env:JAVA_HOME) { $jlink = Join-Path $env:JAVA_HOME "bin\jlink.exe" }
        if ($jlink -and (Test-Path $jlink)) {
            Info "jlink 生成精简运行时 ..."
            & $jlink --add-modules java.base,java.desktop,java.logging,java.naming,java.net.http,jdk.crypto.ec,jdk.unsupported `
                --strip-debug --no-header-files --no-man-pages --output $rt
            if ($LASTEXITCODE -ne 0) { Warn "jlink 失败，改为下载 Temurin JRE" ; $jlink = $null }
        }
        if (-not $jlink) {
            $archName = if ($Arch -eq "arm64") { "arm64" } else { "x64" }
            $url = "https://api.adoptium.net/v3/binary/latest/17/ga/windows/$archName/jre/hotspot/normal/eclipse"
            $zip = Join-Path $env:TEMP "aaim-jre.zip"
            $tmp = Join-Path $env:TEMP "aaim-jre"
            Info "下载 $url"
            Invoke-WebRequest -Uri $url -OutFile $zip -UseBasicParsing
            if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
            Expand-Archive -Path $zip -DestinationPath $tmp -Force
            $java = Get-ChildItem -Path $tmp -Recurse -Filter "java.exe" | Select-Object -First 1
            if (-not $java) { Die "JRE 解压后找不到 java.exe" }
            $homeDir = Split-Path (Split-Path $java.FullName -Parent) -Parent
            Move-Item -Force $homeDir $rt
            Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
            Remove-Item $zip -Force
        }
    }
    if (-not (Test-Path (Join-Path $rt "bin\javaw.exe"))) { Die "runtime 缺少 bin\javaw.exe" }
}

# ---------- 5) 校验 ----------
foreach ($p in @("app\lib", "aaim.ico")) {
    if (-not (Test-Path (Join-Path $PayloadDir $p))) { Die "payload 缺少 $p" }
}
if (-not $SkipJre -and -not (Test-Path (Join-Path $PayloadDir "runtime\bin\javaw.exe"))) {
    Die "payload 缺少 runtime\bin\javaw.exe"
}
if (-not $SkipPython -and -not (Test-Path (Join-Path $PayloadDir "python\python.exe"))) {
    Die "payload 缺少 python\python.exe"
}

Ok "payload 就绪: $PayloadDir"
