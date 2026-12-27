@echo off
powershell.exe -NoProfile -File "%~dp0control.ps1" -Stop
if errorlevel 1 pause
