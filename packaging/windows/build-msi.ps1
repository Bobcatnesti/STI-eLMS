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
Write-Host "Building EXE installer (IExpress)..."
$stage = Join-Path $root "out\iexpress"
if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
New-Item -ItemType Directory -Force $stage | Out-Null
Copy-Item $msi $stage
Set-Content (Join-Path $stage "install.cmd") @"
@echo off
msiexec /i "%~dp0STIeLMS-1.0.0.msi" /qn /norestart
"@ -Encoding Ascii
$sed = @"
[Version]
Class=IEXPRESS
SEDVersion=3
[Options]
PackagePurpose=InstallApp
ShowInstallProgramWindow=0
HideExtractAnimation=1
UseLongFileName=1
InsideCompressed=0
CAB_FixedSize=0
CAB_ResvCodeSigning=0
RebootMode=N
InstallPrompt=
DisplayLicense=
FinishMessage=
TargetName=$exe
FriendlyName=STI eLMS Setup
AppLaunched=install.cmd
PostInstallCmd=<None>
AdminQuietInstCmd=install.cmd
UserQuietInstCmd=install.cmd
SourceFiles=SourceFiles
[Strings]
FILE0="STIeLMS-1.0.0.msi"
FILE1="install.cmd"
[SourceFiles]
SourceFiles0=$stage
[SourceFiles0]
%FILE0%=
%FILE1%=
"@
$sedPath = Join-Path $stage "sti-elms.sed"
Set-Content $sedPath $sed -Encoding Ascii
# iexpress is a GUI-subsystem exe: Start-Process -Wait is required to avoid a race.
# It is bounded because iexpress can show a dialog and never exit on a headless runner.
$iexpress = "$env:WINDIR\System32\iexpress.exe"
if (Test-Path $iexpress) {
    $proc = Start-Process -FilePath $iexpress -ArgumentList '/N', "`"$sedPath`"" -PassThru
    if (-not $proc.WaitForExit(180000)) {
        $proc.Kill()
        Write-Warning "IExpress timed out after 180 s - skipping the EXE installer"
    }
    if (-not (Test-Path $exe)) {
        Write-Warning "IExpress exited with $($proc.ExitCode) and did not produce $exe"
    }
} else {
    Write-Warning "iexpress.exe not found - skipping the EXE installer"
}

if (Test-Path $exe) {
    Write-Host "EXE written to $exe"
} else {
    Write-Host "EXE installer not produced (MSI is still available)"
}
