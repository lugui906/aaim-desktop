@echo off
setlocal
cd /d "%~dp0"

set CSC=C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe

if not exist "pkg\extract\lib\net462\Microsoft.Web.WebView2.Core.dll" (
  echo [x] WebView2 SDK missing: pkg\extract\lib\net462
  exit /b 1
)

copy /y "pkg\extract\lib\net462\Microsoft.Web.WebView2.Core.dll" . >nul
copy /y "pkg\extract\lib\net462\Microsoft.Web.WebView2.WinForms.dll" . >nul
copy /y "pkg\extract\runtimes\win-x64\native\WebView2Loader.dll" . >nul

"%CSC%" /nologo /codepage:65001 /target:winexe /platform:x64 /optimize+ ^
  /win32icon:aaim.ico /win32manifest:app.manifest ^
  /out:Aaim.exe Shell.cs ^
  /r:System.dll /r:System.Drawing.dll /r:System.Windows.Forms.dll ^
  /r:Microsoft.Web.WebView2.Core.dll /r:Microsoft.Web.WebView2.WinForms.dll

if errorlevel 1 (
  echo [x] build failed
  exit /b 1
)
echo [ok] Aaim.exe built
for %%f in (Aaim.exe Microsoft.Web.WebView2.Core.dll Microsoft.Web.WebView2.WinForms.dll WebView2Loader.dll) do echo      %%~f  %%~zf bytes
