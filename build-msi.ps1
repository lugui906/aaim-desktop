<#
============================================================
  Aaim —— Windows 一键打包 MSI
============================================================
  用法（工程根目录，PowerShell）：
      powershell -ExecutionPolicy Bypass -File build-msi.ps1
      powershell -ExecutionPolicy Bypass -File build-msi.ps1 -Version 1.0.0
      powershell -ExecutionPolicy Bypass -File build-msi.ps1 -Arch arm64
      powershell -ExecutionPolicy Bypass -File build-msi.ps1 -SkipPayload   # 复用已有 payload
      powershell -ExecutionPolicy Bypass -File build-msi.ps1 -WixDir D:\wix311

  它会自动:
    1) 用 prepare-payload.ps1 准备 payload
       （Gradle installDist + 嵌入式 Python + Office 依赖 + 精简 JRE）
    2) 没有 WiX 就自动下载 WiX 3.11 便携版到 .tools\wix3
    3) heat 采集目录 → candle 编译 → light 链接
       产出 dist\aaim-<版本>-<架构>.msi

  前置:
    - JDK 17+（没有也能下载 JRE，但构建 app 仍需要 JDK）
    - 联网（下载 Python / pip 依赖 / JRE / WiX）
  产物:
    dist\aaim-<版本>-<架构>.msi    （按当前用户安装，免管理员）
============================================================
#>
#Requires -Version 5.1
[CmdletBinding()]
param(
    [string]$Version = "1.0.0",
    [ValidateSet("x64", "arm64")][string]$Arch = "x64",
    [string]$PayloadDir = "",
    [switch]$RebuildPayload,
    [switch]$SkipPayload,
    [string]$WixDir = "",
    [string[]]$WixUrl = @()
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
if (-not $Root) { $Root = (Get-Location).Path }
if (-not $PayloadDir) { $PayloadDir = Join-Path $Root "build\payload-$Arch" }
$BuildDir = Join-Path $Root "build\wix-$Arch"
$DistDir  = Join-Path $Root "dist"

function Info($m) { Write-Host "[Aaim] $m" -ForegroundColor Cyan }
function Ok($m)   { Write-Host "[Aaim] $m" -ForegroundColor Green }
function Warn($m) { Write-Host "[Aaim] $m" -ForegroundColor Yellow }
function Die($m)  { Write-Host "[Aaim] $m" -ForegroundColor Red; exit 1 }

New-Item -ItemType Directory -Force -Path $BuildDir, $DistDir | Out-Null
$sw = [System.Diagnostics.Stopwatch]::StartNew()

# ---------- 1. payload ----------
if (-not $SkipPayload) {
    $prep = Join-Path $Root "prepare-payload.ps1"
    if (-not (Test-Path $prep)) { Die "缺少 prepare-payload.ps1" }
    # 注意：必须用 hashtable splat，数组 splat 不会把 "-Arch" 解析成具名参数
    $prepArgs = @{ Arch = $Arch; PayloadDir = $PayloadDir }
    if ($RebuildPayload) { $prepArgs["Rebuild"] = $true }
    Info "准备 payload（app + Python + JRE）..."
    & $prep @prepArgs
    if ($LASTEXITCODE -ne 0) { Die "prepare-payload.ps1 失败 (exit=$LASTEXITCODE)" }
} else {
    if (-not (Test-Path $PayloadDir)) { Die "指定 -SkipPayload 但 payload 不存在: $PayloadDir" }
    Info "复用 payload: $PayloadDir"
}

$ico = Join-Path $Root "installer\aaim.ico"
if (Test-Path $ico) { Copy-Item -Force $ico (Join-Path $PayloadDir "aaim.ico") }
else { Warn "缺少 installer\aaim.ico（ARP/快捷方式将无图标）" }

# ---------- 2. WiX ----------
function Resolve-Wix {
    if ($WixDir -and (Test-Path (Join-Path $WixDir "candle.exe"))) { return (Resolve-Path $WixDir).Path }
    foreach ($cand in @((Join-Path $Root "vendor\wix3"), (Join-Path $Root ".tools\wix3"))) {
        if (Test-Path (Join-Path $cand "candle.exe")) { return $cand }
    }
    $local = Join-Path $Root ".tools\wix3"

    $urls = $WixUrl
    if (-not $urls -or $urls.Count -eq 0) {
        if ($Arch -eq "arm64") {
            $urls = @(
                "https://github.com/wixtoolset/wix3/releases/download/wix3141rtm/wix314-binaries.zip",
                "https://github.com/wixtoolset/wix3/releases/download/wix3140rtm/wix314-binaries.zip",
                "https://github.com/wixtoolset/wix3/releases/download/wix3112rtm/wix311-binaries.zip"
            )
        } else {
            $urls = @(
                "https://github.com/wixtoolset/wix3/releases/download/wix3112rtm/wix311-binaries.zip"
            )
        }
    }

    Info "未找到 WiX，下载到 $local ..."
    New-Item -ItemType Directory -Force -Path $local | Out-Null
    $zip = Join-Path $env:TEMP "wix-binaries.zip"
    $ok = $false
    foreach ($u in $urls) {
        try {
            Info "  尝试: $u"
            Invoke-WebRequest -Uri $u -OutFile $zip -UseBasicParsing
            $ok = $true
            break
        } catch {
            Warn "  失败: $($_.Exception.Message)"
        }
    }
    if (-not $ok) {
        Die "WiX 下载失败（网络受限？）。请手动下载 wix311-binaries.zip 解压，再用 -WixDir <目录> 指定。"
    }
    Expand-Archive -Path $zip -DestinationPath $local -Force
    Remove-Item $zip -Force
    if (-not (Test-Path (Join-Path $local "candle.exe"))) { Die "WiX 解压后仍找不到 candle.exe" }
    return $local
}
$wix = Resolve-Wix
$heat = Join-Path $wix "heat.exe"
$candle = Join-Path $wix "candle.exe"
$light = Join-Path $wix "light.exe"
Ok "使用 WiX: $wix"

# ---------- 3. heat 采集 ----------
$harvest = Join-Path $BuildDir "harvest.wxs"
Info "采集目录树 (heat) ..."
& $heat dir $PayloadDir -cg AppFiles -dr INSTALLFOLDER -gg -sfrag -srd -sreg -var var.PayloadDir -out $harvest
if ($LASTEXITCODE -ne 0) { Die "heat 失败" }

# ---------- 4/5. candle + light（zh-cn，失败回退 en-us）----------
$productWxs = Join-Path $Root "installer\product.wxs"

# 向导资源：WixUI_InstallDir 必须有许可协议，否则 light 报
# "The WixUILicenseRtf variable is required"。文件在就传绝对路径。
$licenseRtf = Join-Path $Root "installer\License.rtf"
$uiBanner   = Join-Path $Root "installer\banner.bmp"
$uiDialog   = Join-Path $Root "installer\dialog.bmp"
$wixDefs = @()
if (Test-Path $licenseRtf) { $wixDefs += "-dLicenseRtf=$((Resolve-Path $licenseRtf).Path)" }
if (Test-Path $uiBanner)   { $wixDefs += "-dUiBanner=$((Resolve-Path $uiBanner).Path)" }
if (Test-Path $uiDialog)   { $wixDefs += "-dUiDialog=$((Resolve-Path $uiDialog).Path)" }
if ($wixDefs.Count -gt 0) { Info ("向导资源: " + ($wixDefs -join " ")) }
$pObj = Join-Path $BuildDir "product.wixobj"
$hObj = Join-Path $BuildDir "harvest.wixobj"
$msi  = Join-Path $DistDir "aaim-$Version-$Arch.msi"

Info "编译 harvest.wxs ..."
& $candle -nologo -arch $Arch "-dVersion=$Version" "-dPlatform=$Arch" "-dLang=2052" "-dPayloadDir=$PayloadDir" -out $hObj $harvest
if ($LASTEXITCODE -ne 0) { Die "candle harvest.wxs 失败" }

$script:linkOk = $false
function Invoke-MsiLink([int]$Lang, [string]$Culture) {
    $script:linkOk = $false
    Info "编译 product.wxs (lang=$Lang) + 链接 msi ($Culture) ..."
    & $candle -nologo -arch $Arch "-dVersion=$Version" "-dPlatform=$Arch" "-dLang=$Lang" "-dPayloadDir=$PayloadDir" @wixDefs -out $pObj $productWxs | Out-Host
    if ($LASTEXITCODE -ne 0) { return }
    # -sval：perUser 安装 + heat 采集的组件会触发 ICE38/ICE64/ICE91，
    # 这些在“当前用户安装”场景下可忽略。
    & $light -nologo -ext WixUIExtension "-cultures:$Culture" -sval -out $msi $pObj $hObj | Out-Host
    if ($LASTEXITCODE -eq 0) { $script:linkOk = $true }
}

Invoke-MsiLink 2052 "zh-cn"
if (-not $script:linkOk) {
    Warn "zh-cn 资源不可用，回退 en-us 重试 ..."
    if (Test-Path $msi) { Remove-Item -Force $msi }
    Invoke-MsiLink 1033 "en-us"
    if (-not $script:linkOk) { Die "light 失败" }
}
if (-not (Test-Path $msi)) { Die "未生成 msi" }

# ---------- 6. 完成 ----------
$sw.Stop()
$size = [math]::Round((Get-Item $msi).Length / 1MB, 2)
Ok "完成: $msi  ($size MB, 用时 $([math]::Round($sw.Elapsed.TotalSeconds,1))s)"
Write-Host ""
Write-Host "安装：双击 msi（当前用户安装，免管理员）"
Write-Host "静默安装：msiexec /i `"$msi`" /qn"
Write-Host "卸载：    msiexec /x `"$msi`" /qn"
