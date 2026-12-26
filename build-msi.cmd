@echo off
rem Aaim - Windows MSI build (one click)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build-msi.ps1" %*
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" pause
exit /b %RC%
