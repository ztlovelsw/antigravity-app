@echo off
chcp 65001 >nul
setlocal
title Antigravity Remote - PC Bridge (Tailscale + Cloudflared)

where pwsh >nul 2>nul
if errorlevel 1 goto :try_powershell
pwsh -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-bridge.ps1" %*
set "EXIT_CODE=%errorlevel%"
goto :done

:try_powershell
where powershell >nul 2>nul
if errorlevel 1 goto :no_powershell
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start-bridge.ps1" %*
set "EXIT_CODE=%errorlevel%"
goto :done

:no_powershell
echo [ERROR] PowerShell not found. Please install PowerShell or run start-bridge.ps1 directly.
set "EXIT_CODE=1"

:done
echo.
echo [Antigravity Bridge] Bridge process stopped (exit code %EXIT_CODE%).
if not defined AGY_NO_PAUSE pause
exit /b %EXIT_CODE%
