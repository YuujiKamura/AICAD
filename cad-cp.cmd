@echo off
setlocal
pwsh -NoProfile -File "%~dp0cad-cp.ps1" %*
