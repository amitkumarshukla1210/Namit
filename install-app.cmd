@echo off
rem First installation of the versioned software (run once, as Administrator).
rem Optional:  install-app.cmd -Port 4000     (use the port the links/tunnel already point to)
setlocal
net session >nul 2>&1 || ( echo Right-click this file and choose "Run as administrator". & pause & exit /b 1 )
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\app\install-app.ps1" %*
echo.
pause
