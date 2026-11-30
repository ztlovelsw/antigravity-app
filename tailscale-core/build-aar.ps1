param(
    [string]$Targets = "android/arm64,android/arm,android/amd64",
    [int]$AndroidApi = 26,
    [string]$OutputAar = ""
)

$ErrorActionPreference = "Stop"
$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$repoRoot = Split-Path -Parent $scriptDir
if ([string]::IsNullOrWhiteSpace($OutputAar)) {
    $OutputAar = Join-Path $repoRoot "android-app\app\libs\tailscale-core.aar"
}

$gopath = (go env GOPATH).Trim()
$env:PATH = "$env:PATH;$gopath\bin"

if (-not $env:ANDROID_HOME) {
    $localProps = Join-Path $repoRoot "android-app\local.properties"
    if (Test-Path $localProps) {
        $line = Get-Content $localProps | Where-Object { $_ -match '^sdk\.dir=' } | Select-Object -First 1
        if ($line) {
            $env:ANDROID_HOME = $line.Replace('sdk.dir=', '').Replace('\\', '\').Replace('\:', ':')
        }
    }
}
if (-not $env:ANDROID_HOME) {
    $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
}

if (-not $env:ANDROID_NDK_HOME) {
    $ndkRoot = Join-Path $env:ANDROID_HOME "ndk"
    if (Test-Path $ndkRoot) {
        $latestNdk = Get-ChildItem $ndkRoot -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($latestNdk) {
            $env:ANDROID_NDK_HOME = $latestNdk.FullName
        }
    }
}
if (-not $env:ANDROID_NDK_HOME -or -not (Test-Path $env:ANDROID_NDK_HOME)) {
    throw "ANDROID_NDK_HOME not found under $($env:ANDROID_HOME)\ndk. Please install Android NDK (e.g. ndk;27.2.12479018)."
}

if (-not (Get-Command gomobile -ErrorAction SilentlyContinue)) {
    Write-Host "Installing gomobile and gobind..."
    go install golang.org/x/mobile/cmd/gomobile@latest
    go install golang.org/x/mobile/cmd/gobind@latest
}

$outDir = Split-Path -Parent $OutputAar
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

Push-Location $scriptDir
try {
    Write-Host "Using ANDROID_HOME=$($env:ANDROID_HOME)"
    Write-Host "Using ANDROID_NDK_HOME=$($env:ANDROID_NDK_HOME)"
    Write-Host "Building $OutputAar ($Targets, androidapi=$AndroidApi)..."
    # Enforce 16KB ELF page alignment for Android 15+/16+ devices
    $env:CGO_LDFLAGS = "-Wl,-z,max-page-size=16384"
    gomobile bind `
        -v `
        -target="$Targets" `
        -androidapi $AndroidApi `
        -javapkg="com.antigravity.remote.tsnet" `
        -ldflags="-s -w -checklinkname=0" `
        -o "$OutputAar" `
        ./tailscalecore
    Write-Host "Built embedded Tailscale AAR successfully: $OutputAar"
    Get-Item $OutputAar | Select-Object FullName, Length, LastWriteTime
} finally {
    Pop-Location
}
