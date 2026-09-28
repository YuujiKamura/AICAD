@echo off
setlocal
set RUNNER=%~dp0run-aicad.cmd
launch-gui "%RUNNER%" %*
