@echo off
setlocal
cd /d "%~dp0"
if not exist streamtube-gui.jar call powershell -NoProfile -ExecutionPolicy Bypass -File build-gui.ps1
where javaw >nul 2>nul
if %errorlevel%==0 (
  start "" javaw -jar streamtube-gui.jar
) else (
  start "" java -jar streamtube-gui.jar
)
