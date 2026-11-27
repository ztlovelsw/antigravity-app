$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot\pc-bridge"

if (-not (Test-Path "node_modules")) {
    Write-Host "[Antigravity Bridge] Installing dependencies..." -ForegroundColor Cyan
    npm install
}

if (-not (Test-Path "dist\index.js")) {
    Write-Host "[Antigravity Bridge] Building TypeScript..." -ForegroundColor Cyan
    npm run build
}

Write-Host "[Antigravity Bridge] Starting Tailscale PC Bridge..." -ForegroundColor Green
node --no-warnings dist\index.js
