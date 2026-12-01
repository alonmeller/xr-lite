@echo off
title XR-LITE
cd /d "%~dp0"
where node >nul 2>nul
if errorlevel 1 (
  echo Node.js is not installed. Opening nodejs.org - install the LTS version, then run this file again.
  start https://nodejs.org
  pause
  exit /b
)
node server.js
pause
