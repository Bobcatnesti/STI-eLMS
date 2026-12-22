# Runs the OfflineStore check on the desktop JVM: the real store source is
# compiled against small Android stubs, so no device or Gradle is needed.
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$javac = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\javac.exe" } else { "javac" }
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
$out = Join-Path $env:TEMP ("storecheck-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $out | Out-Null
try {
    $sources = @(
        (Join-Path $here "..\..\app\src\main\java\ph\sti\elmscache\OfflineStore.java")
    ) + @(Get-ChildItem -Recurse -Filter *.java (Join-Path $here "src"), (Join-Path $here "stubs") |
        ForEach-Object FullName)
    & $javac -encoding UTF-8 -d $out $sources
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $java -cp $out ph.sti.elmscache.OfflineStoreCheck
    exit $LASTEXITCODE
} finally {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
}
