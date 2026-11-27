@echo off
chcp 65001 >nul
setlocal
title Antigravity Remote - PC Bridge (Tailscale)

cd /d "%~dp0pc-bridge"

where node >nul 2>nul
if errorlevel 1 (
    echo [ERROR] Node.js not found. Please install Node.js 22+ first.
    pause
    exit /b 1
)

if not exist "node_modules" (
    echo [Antigravity Bridge] Installing dependencies...
    call npm install
    if errorlevel 1 (
        echo [ERROR] npm install failed.
        pause
        exit /b 1
    )
)

if not exist "dist\index.js" (
    echo [Antigravity Bridge] Building TypeScript...
    call npm run build
    if errorlevel 1 (
        echo [ERROR] npm run build failed.
        pause
        exit /b 1
    )
)

echo [Antigravity Bridge] Starting Tailscale PC Bridge...
echo [Tip] Open http://127.0.0.1:18765/pair in browser for QR code pairing.
echo.
node --no-warnings dist\index.js

echo.
echo [Antigravity Bridge] Bridge process stopped (exit code %errorlevel%).
pause
