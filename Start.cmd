@echo off
if exist "%~dp0Codex Insight.exe" (
  start "" "%~dp0Codex Insight.exe"
  exit /b 0
)
if not exist "%~dp0codex-insight.jar" (
  echo No JAR found. Download the Windows ZIP from GitHub Releases or run build.ps1 first.
  pause
  exit /b 1
)
powershell.exe -NoProfile -File "%~dp0control.ps1"
if errorlevel 1 (
  echo If PowerShell is restricted, see the manual Java startup instructions in README.md.
  pause
  exit /b 1
)
