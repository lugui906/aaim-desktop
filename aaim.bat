@echo off
rem Aaim 启动器（Windows，需要 JDK 17+）
cd /d %~dp0
if exist build\install\aaim\bin\aaim.bat (
  call build\install\aaim\bin\aaim.bat %*
) else (
  call gradle -q run --args="--no-browser"
)
