@echo off
if exist "%~dp0Codex Insight.exe" (
  start "" /wait "%~dp0Codex Insight.exe" --stop
  exit /b
)
powershell.exe -NoProfile -File "%~dp0control.ps1" -Stop
if errorlevel 1 pause
