$ErrorActionPreference = "Stop"

$DesktopDir = $PSScriptRoot
$BridgeDir = Split-Path -Parent $DesktopDir
$RepoRoot = Split-Path -Parent $BridgeDir
$PublishDir = Join-Path $DesktopDir "publish"
$OutputExe = Join-Path $RepoRoot "AntigravityBridge.exe"

Write-Host "[1/3] Building pc-bridge TypeScript..." -ForegroundColor Cyan
Push-Location $BridgeDir
try {
    & npm run build
    if ($LASTEXITCODE -ne 0) {
        throw "pc-bridge TypeScript build failed with exit code $LASTEXITCODE"
    }
} finally {
    Pop-Location
}

Write-Host "[2/3] Publishing AntigravityBridge.exe (.NET 8 single-file GUI)..." -ForegroundColor Cyan
& dotnet publish (Join-Path $DesktopDir "AntigravityBridge.csproj") `
    -c Release `
    -r win-x64 `
    --self-contained false `
    -p:PublishSingleFile=true `
    -p:IncludeNativeLibrariesForSelfExtract=true `
    -o $PublishDir

if ($LASTEXITCODE -ne 0) {
    throw "dotnet publish failed with exit code $LASTEXITCODE"
}

$PublishedExe = Join-Path $PublishDir "AntigravityBridge.exe"
if (-not (Test-Path $PublishedExe)) {
    throw "Published executable not found at $PublishedExe"
}

Write-Host "[3/3] Copying AntigravityBridge.exe to workspace root..." -ForegroundColor Cyan
Copy-Item -Force $PublishedExe $OutputExe

$sizeMb = [Math]::Round((Get-Item $OutputExe).Length / 1MB, 2)
Write-Host ""
Write-Host "Build succeeded!" -ForegroundColor Green
Write-Host "  EXE : $OutputExe ($sizeMb MB)" -ForegroundColor Green
