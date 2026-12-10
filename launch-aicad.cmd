@echo off
setlocal
if /i "%~1"=="--ghostty-pipe" (
    launch-gui "C:\Program Files\Java\jdk-21\bin\javaw.exe" "%~dp0." "@%~dp0desktop\build\viewer-classpath.txt" MainKt %*
    exit /b
)
set RUNNER=%~dp0run-aicad.cmd
launch-gui "%RUNNER%" %*
