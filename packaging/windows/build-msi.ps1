# Publishes the single-file Windows exe and builds the MSI installer.
#
# Usage (from anywhere):
#   .\packaging\windows\build-msi.ps1
#
# Output:
#   out\win-single\STIeLMS.exe
#   out\STIeLMS-1.0.0.msi
#
# Requires the .NET 8 SDK (user-local install supported) and the WiX tool:
#   dotnet tool install --global wix --version 5.0.2

$ErrorActionPreference = "Stop"

$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
# Prefer the user-local SDK; CI runners have dotnet on PATH instead.
$dotnet = Join-Path $env:USERPROFILE ".dotnet\dotnet.exe"
if (-not (Test-Path $dotnet)) {
    $dotnet = "dotnet"
}
$env:PATH = (Join-Path $env:USERPROFILE ".dotnet\tools") + ";" + $env:PATH

$project = Join-Path $root "windows\STIeLMSCache.Win"
$publishDir = Join-Path $root "out\win-single"
$msi = Join-Path $root "out\STIeLMS-1.0.0.msi"

# The exe cannot be overwritten while it is running.
Stop-Process -Name STIeLMS -Force -ErrorAction SilentlyContinue

Write-Host "Publishing single-file exe..."
& $dotnet publish $project -c Release -r win-x64 --self-contained false `
    -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true `
    -o $publishDir
if ($LASTEXITCODE -ne 0) {
    throw "dotnet publish failed with exit code $LASTEXITCODE"
}

Write-Host "Building MSI..."
# SourceFile paths in the .wxs are relative to the .wxs location.
Push-Location $PSScriptRoot
try
{
    & wix build "STIeLMS.wxs" -arch x64 -o $msi
}
finally
{
    Pop-Location
}
if ($LASTEXITCODE -ne 0) {
    throw "wix build failed with exit code $LASTEXITCODE"
}

Write-Host "MSI written to $msi"

$exe = Join-Path $root "out\STIeLMS-setup.exe"
Write-Host "Building EXE setup..."
$setupOut = Join-Path $root "out\setup"
& $dotnet publish (Join-Path $PSScriptRoot "Setup\Setup.csproj") -c Release -o $setupOut `
    -p:PublishSingleFile=true -p:SelfContained=false
if ($LASTEXITCODE -ne 0) {
    throw "setup publish failed with exit code $LASTEXITCODE"
}
Copy-Item (Join-Path $setupOut "STIeLMS-setup.exe") $exe -Force
Write-Host "EXE written to $exe"
