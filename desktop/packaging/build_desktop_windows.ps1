$utf8 = New-Object System.Text.UTF8Encoding($false)
[Console]::InputEncoding = $utf8
[Console]::OutputEncoding = $utf8
$OutputEncoding = $utf8
$PSDefaultParameterValues['*:Encoding'] = 'utf8'

# Build the ShiYin 2.2 native desktop app for Windows (Rust + system WebView2).
#
# Usage (from the repository root):
#   powershell -NoProfile -ExecutionPolicy Bypass -File packaging\build_desktop_windows.ps1
#
# Prerequisites: Rust stable (cargo). No Node.js or Python needed.
# Outputs: dist\native\ShiYin\ShiYin.exe (about 5 MB)
#          dist\ShiYin-<version>-Windows-<arch>-portable.zip
#          dist\installer\ShiYin-Setup-<version>.exe

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

function Find-InnoSetupCompiler {
    $candidates = @()
    foreach ($base in @($env:LOCALAPPDATA, ${env:ProgramFiles(x86)}, $env:ProgramFiles)) {
        if (-not [string]::IsNullOrWhiteSpace($base)) {
            $candidates += (Join-Path $base "Programs\Inno Setup 6\ISCC.exe")
            $candidates += (Join-Path $base "Inno Setup 6\ISCC.exe")
        }
    }
    $command = Get-Command "ISCC.exe" -ErrorAction SilentlyContinue
    if ($command) { $candidates += $command.Source }
    foreach ($path in ($candidates | Select-Object -Unique)) {
        if ($path -and (Test-Path -LiteralPath $path -PathType Leaf)) { return $path }
    }
    return $null
}

$cargo = Get-Command "cargo" -ErrorAction SilentlyContinue
if (-not $cargo) {
    throw "Rust (cargo) was not found. Install Rust from https://rustup.rs, open a new terminal, then rerun this script."
}
Write-Host "Using $(& $cargo.Source --version)" -ForegroundColor Green

$Version = $null
foreach ($line in Get-Content (Join-Path $Root "native\Cargo.toml")) {
    if ($line -match '^version\s*=\s*"([^"]+)"') { $Version = $Matches[1]; break }
}
if ([string]::IsNullOrWhiteSpace($Version)) { throw "Could not read version from native\Cargo.toml" }
$Arch = if ($env:PROCESSOR_ARCHITECTURE -eq "ARM64") { "arm64" } else { "x64" }

Write-Host "== 1/4 Build Rust native app ==" -ForegroundColor Cyan
& $cargo.Source build --manifest-path (Join-Path $Root "native\Cargo.toml") --release --locked
if ($LASTEXITCODE -ne 0) { throw "cargo build failed" }

Write-Host "== 2/4 Stage native app ==" -ForegroundColor Cyan
$Dist = Join-Path $Root "dist\native\ShiYin"
if (Test-Path $Dist) { Remove-Item $Dist -Recurse -Force }
New-Item -ItemType Directory -Path $Dist -Force | Out-Null
Copy-Item (Join-Path $Root "native\target\release\shiyin.exe") (Join-Path $Dist "ShiYin.exe")
Copy-Item (Join-Path $Root "web") (Join-Path $Dist "web") -Recurse
Copy-Item (Join-Path $Root "LICENSE") $Dist
Copy-Item (Join-Path $PSScriptRoot "shiyin.ico") $Dist
Copy-Item (Join-Path $PSScriptRoot "shiyin.png") $Dist

$loader = Get-ChildItem -Path (Join-Path $Root "native\target\release") -Recurse -Filter "WebView2Loader.dll" -ErrorAction SilentlyContinue |
    Where-Object { $_.FullName -match "\\x64\\" } | Select-Object -First 1
if (-not $loader) {
    $loader = Get-ChildItem -Path (Join-Path $env:USERPROFILE ".cargo\registry\src") -Recurse -Filter "WebView2Loader.dll" -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match "\\x64\\" } | Select-Object -First 1
}
if (-not $loader) { throw "WebView2Loader.dll was not found in the Rust build output or cargo registry." }
Copy-Item $loader.FullName (Join-Path $Dist "WebView2Loader.dll")
$SizeMB = (Get-ChildItem $Dist -Recurse -File | Measure-Object Length -Sum).Sum / 1MB
Write-Host ("App folder: {0} ({1:N2} MB)" -f $Dist, $SizeMB) -ForegroundColor Green

Write-Host "== 3/4 Create portable zip ==" -ForegroundColor Cyan
$StageRoot = Join-Path $Root "build\portable"
$Folder = "ShiYin-$Version-Windows-$Arch"
$Stage = Join-Path $StageRoot $Folder
if (Test-Path $StageRoot) { Remove-Item $StageRoot -Recurse -Force }
New-Item -ItemType Directory -Path $Stage -Force | Out-Null
Copy-Item $Dist (Join-Path $Stage "ShiYin") -Recurse
$Zip = Join-Path $Root "dist\MusicDock-$Version-Windows-$Arch-portable.zip"
Remove-Item $Zip -Force -ErrorAction SilentlyContinue
& tar.exe -a -c -f $Zip -C $StageRoot $Folder
if ($LASTEXITCODE -ne 0) { throw "Creating portable zip failed" }

Write-Host "== 4/4 Build Windows installer ==" -ForegroundColor Cyan
$env:SHIYIN_VERSION = $Version
$iscc = Find-InnoSetupCompiler
if (-not $iscc) {
    $winget = Get-Command "winget.exe" -ErrorAction SilentlyContinue
    if ($winget) {
        Write-Host "Inno Setup 6 not found; installing it for the current user..." -ForegroundColor Yellow
        & $winget.Source install --id JRSoftware.InnoSetup --exact --scope user --silent --accept-source-agreements --accept-package-agreements
        $iscc = Find-InnoSetupCompiler
    }
}
if (-not $iscc) {
    throw "Inno Setup 6 (ISCC.exe) was not found. The portable package was built, but the installer was not. Install Inno Setup 6, then rerun this script."
}
& $iscc (Join-Path $PSScriptRoot "ShiYin-Native.iss")
if ($LASTEXITCODE -ne 0) { throw "Inno Setup compilation failed" }

Write-Host ""
Get-ChildItem (Join-Path $Root "dist") -Filter "ShiYin-*-Windows-*-portable.zip" -File | ForEach-Object {
    Write-Host ('Portable package: {0} ({1:N2} MB)' -f $_.FullName, ($_.Length / 1MB)) -ForegroundColor Green
}
Get-ChildItem (Join-Path $Root "dist\installer") -Filter "ShiYin-Setup-*.exe" -File | ForEach-Object {
    Write-Host ('Installer: {0} ({1:N2} MB)' -f $_.FullName, ($_.Length / 1MB)) -ForegroundColor Green
}
