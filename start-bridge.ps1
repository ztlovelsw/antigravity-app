$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot\pc-bridge"

if (-not (Test-Path "node_modules")) {
    Write-Host "[Antigravity Bridge] Installing dependencies..." -ForegroundColor Cyan
    npm install
}

Write-Host "[Antigravity Bridge] Building TypeScript..." -ForegroundColor Cyan
npm run build

Write-Host "[Antigravity Bridge] Starting PC Bridge..." -ForegroundColor Green
Write-Host "[Tip] Open http://127.0.0.1:18765/pair in browser for QR code and Cloudflared tunnel controls." -ForegroundColor Gray
node --no-warnings dist\index.js @args
