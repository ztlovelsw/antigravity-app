$ErrorActionPreference = "Stop"
Set-Location "$PSScriptRoot\pc-bridge"

if (-not (Get-Command node -ErrorAction SilentlyContinue)) {
    Write-Error "[Antigravity Bridge] Node.js not found. Please install Node.js 22+ first."
    exit 1
}

$lockFile = "package-lock.json"
$lockStamp = "node_modules\.lock-hash"
$needInstall = -not (Test-Path "node_modules")

if (Test-Path $lockFile) {
    $currentHash = (Get-FileHash -Algorithm SHA256 -Path $lockFile).Hash
    $savedHash = if (Test-Path $lockStamp) { (Get-Content -Raw $lockStamp).Trim() } else { "" }
    if ($currentHash -ne $savedHash) {
        $needInstall = $true
    }
}

if ($needInstall) {
    Write-Host "[Antigravity Bridge] Installing dependencies (npm ci)..." -ForegroundColor Cyan
    if (Test-Path $lockFile) {
        & npm ci
    } else {
        & npm install
    }
    if ($LASTEXITCODE -ne 0) {
        Write-Error "[Antigravity Bridge] Dependency installation failed (exit code $LASTEXITCODE)."
        exit $LASTEXITCODE
    }
    if ((Test-Path $lockFile) -and (Test-Path "node_modules")) {
        $currentHash = (Get-FileHash -Algorithm SHA256 -Path $lockFile).Hash
        Set-Content -Path $lockStamp -Value $currentHash -NoNewline
    }
}

$distEntry = "dist\index.js"
$needBuild = -not (Test-Path $distEntry)
if (-not $needBuild) {
    $distTime = (Get-Item $distEntry).LastWriteTimeUtc
    $sourceFiles = @()
    if (Test-Path "src") {
        $sourceFiles += Get-ChildItem -Path "src" -Recurse -File
    }
    foreach ($cfg in @("tsconfig.json", "package.json")) {
        if (Test-Path $cfg) { $sourceFiles += Get-Item $cfg }
    }
    if ($sourceFiles | Where-Object { $_.LastWriteTimeUtc -gt $distTime } | Select-Object -First 1) {
        $needBuild = $true
    }
}

if ($needBuild) {
    Write-Host "[Antigravity Bridge] Building TypeScript..." -ForegroundColor Cyan
    & npm run build
    if ($LASTEXITCODE -ne 0) {
        Write-Error "[Antigravity Bridge] TypeScript build failed (exit code $LASTEXITCODE)."
        exit $LASTEXITCODE
    }
}

Write-Host "[Antigravity Bridge] Starting PC Bridge..." -ForegroundColor Green
& node --no-warnings dist\index.js @args
exit $LASTEXITCODE
