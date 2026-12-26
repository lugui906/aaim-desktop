@echo off
rem Build hdauto.exe with the in-box .NET Framework compiler (no SDK needed)
cd /d "%~dp0"
set "CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if not exist "%CSC%" set "CSC=%WINDIR%\Microsoft.NET\Framework\v4.0.30319\csc.exe"
if not exist "%CSC%" (
  echo [X] csc.exe not found
  pause
  exit /b 1
)
set "WPF=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\WPF"
if not exist "%WPF%\UIAutomationClient.dll" set "WPF=%WINDIR%\Microsoft.NET\Framework\v4.0.30319\WPF"

"%CSC%" /nologo /target:exe /platform:x64 /out:hdauto.exe HdAuto.cs ^
  /r:System.Drawing.dll ^
  /r:"%WPF%\UIAutomationClient.dll" ^
  /r:"%WPF%\UIAutomationTypes.dll"
if errorlevel 1 (
  echo [X] build failed
  pause
  exit /b 1
)
echo [OK] hdauto.exe
