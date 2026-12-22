# Publishes the single-file Windows exe and builds the MSI installer.
#
# Usage (from anywhere):
#   .\packaging\windows\build-msi.ps1 [-Version 0.1.42]
#
# Output:
#   out\win-single\STIeLMS.exe
#   out\STIeLMS-<Version>.msi
#   out\setup-payload\STIeLMS.msi   (fixed path embedded by the setup exe)
#   out\STIeLMS-setup.exe
#
# Requires the .NET 8 SDK (user-local install supported) and the WiX tool:
#   dotnet tool install --global wix --version 5.0.2

param(
    # MSI ProductVersion. CI passes 0.1.<run_number> so every release is
    # newer than the previous one (the MSI refuses downgrades).
    [string]$Version = "0.1.0"
)

$ErrorActionPreference = "Stop"

# MSI ProductVersion: major.minor.build, the first two fields max 255 and
# the build field max 65535. Fail early instead of producing a broken MSI.
if ($Version -notmatch '^\d{1,3}\.\d{1,3}\.\d{1,5}$') {
    throw "Version '$Version' is not a valid MSI ProductVersion (expected major.minor.build, e.g. 0.1.42)."
}
$versionParts = $Version.Split('.')
if ([int]$versionParts[0] -gt 255 -or [int]$versionParts[1] -gt 255 -or [int]$versionParts[2] -gt 65535) {
    throw "Version '$Version' is out of MSI range (major <= 255, minor <= 255, build <= 65535)."
}

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
# Prefer the user-local SDK; CI runners have dotnet on PATH instead.
$dotnet = Join-Path $env:USERPROFILE ".dotnet\dotnet.exe"
if (-not (Test-Path $dotnet)) {
    $dotnet = "dotnet"
}
$env:PATH = (Join-Path $env:USERPROFILE ".dotnet\tools") + ";" + $env:PATH

$project = Join-Path $root "windows\STIeLMSCache.Win"
$publishDir = Join-Path $root "out\win-single"
$msi = Join-Path $root "out\STIeLMS-$Version.msi"
$payloadDir = Join-Path $root "out\setup-payload"
$payloadMsi = Join-Path $payloadDir "STIeLMS.msi"

# The exe cannot be overwritten while it is running.
$running = Get-Process -Name STIeLMS -ErrorAction SilentlyContinue
if ($running) {
    Write-Host "STIeLMS is running - stopping it so the exe can be rebuilt..."
    $running | Stop-Process -Force
}

Write-Host "Publishing single-file exe..."
& $dotnet publish $project -c Release -r win-x64 --self-contained false `
    -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true `
    -o $publishDir
if ($LASTEXITCODE -ne 0) {
    throw "dotnet publish failed with exit code $LASTEXITCODE"
}

Write-Host "Building MSI (version $Version)..."
# SourceFile paths in the .wxs are relative to the .wxs location.
Push-Location $PSScriptRoot
try
{
    & wix build "STIeLMS.wxs" -arch x64 -d "Version=$Version" -o $msi
}
finally
{
    Pop-Location
}
if ($LASTEXITCODE -ne 0) {
    throw "wix build failed with exit code $LASTEXITCODE"
}

# The setup exe embeds the MSI from a fixed path: assert that the MSI really
# carries the requested ProductVersion before it is packaged, so a stale or
# mis-passed version can never ship silently.
function Get-MsiProductVersion([string]$Path) {
    $installer = New-Object -ComObject WindowsInstaller.Installer
    $database = $installer.OpenDatabase($Path, 0)
    $view = $database.OpenView("SELECT ``Value`` FROM ``Property`` WHERE ``Property``='ProductVersion'")
    $view.Execute()
    $record = $view.Fetch()
    if (-not $record) {
        throw "ProductVersion not found in $Path"
    }
    return $record.StringData(1)
}

$builtVersion = Get-MsiProductVersion $msi
if ($builtVersion -ne $Version) {
    throw "MSI ProductVersion is '$builtVersion', expected '$Version'"
}

# The setup exe embeds the MSI from a fixed path, so the version only
# appears in the file name of the real MSI.
New-Item -ItemType Directory -Force $payloadDir | Out-Null
Copy-Item $msi $payloadMsi -Force

Write-Host "MSI written to $msi"

$exe = Join-Path $root "out\STIeLMS-setup.exe"
Write-Host "Building EXE setup..."
$setupOut = Join-Path $root "out\setup"
& $dotnet publish (Join-Path $PSScriptRoot "Setup\Setup.csproj") -c Release -o $setupOut `
    -p:PublishSingleFile=true -p:SelfContained=false -p:Version=$Version
if ($LASTEXITCODE -ne 0) {
    throw "setup publish failed with exit code $LASTEXITCODE"
}
Copy-Item (Join-Path $setupOut "STIeLMS-setup.exe") $exe -Force
Write-Host "EXE written to $exe"
