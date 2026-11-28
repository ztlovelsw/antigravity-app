@echo off
chcp 65001 >nul
setlocal
title Antigravity Remote - PC Bridge (Tailscale + Cloudflared)

where pwsh >nul 2>nul
if %errorlevel%==0 (
    pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-bridge.ps1" %*
    set "EXIT_CODE=%errorlevel%"
    goto :done
)

where powershell >nul 2>nul
if %errorlevel%==0 (
    powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-bridge.ps1" %*
    set "EXIT_CODE=%errorlevel%"
    goto :done
)

echo [ERROR] PowerShell not found. Please install PowerShell or run start-bridge.ps1 directly.
set "EXIT_CODE=1"

:done
echo.
echo [Antigravity Bridge] Bridge process stopped (exit code %EXIT_CODE%).
pause
exit /b %EXIT_CODE%
