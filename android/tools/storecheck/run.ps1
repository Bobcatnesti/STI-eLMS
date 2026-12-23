# Runs the OfflineStore check on the desktop JVM: the real store source is
# compiled against small Android stubs, so no device is needed.
# The zstd dictionary comes from the repo's assets/ directory and zstd-jni
# from the full (host JVM) jar that Gradle stages on demand.
# Works with Windows PowerShell and with PowerShell 7 on Linux/macOS.
$ErrorActionPreference = "Stop"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = (Resolve-Path (Join-Path $here "../../..")).Path
$isWindowsHost = ($env:OS -eq "Windows_NT")
$exeSuffix = if ($isWindowsHost) { ".exe" } else { "" }
$javac = if ($env:JAVA_HOME) { Join-Path (Join-Path $env:JAVA_HOME "bin") "javac$exeSuffix" } else { "javac" }
$java = if ($env:JAVA_HOME) { Join-Path (Join-Path $env:JAVA_HOME "bin") "java$exeSuffix" } else { "java" }
$out = Join-Path ([IO.Path]::GetTempPath()) ("storecheck-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $out | Out-Null
try {
    # The app resolves the Android AAR; the desktop JVM needs the plain jar,
    # which carries the native library for this host.
    $libs = Join-Path $here "../../app/build/storecheck-libs"
    $jars = @(Get-ChildItem -Path $libs -Filter *.jar -ErrorAction SilentlyContinue |
        ForEach-Object FullName)
    if ($jars.Count -eq 0) {
        Push-Location (Join-Path $here "../..")
        try {
            if ($isWindowsHost) {
                & ".\gradlew.bat" -q :app:copyStoreCheckRuntime
            } else {
                & bash "./gradlew" -q :app:copyStoreCheckRuntime
            }
            if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        } finally {
            Pop-Location
        }
        $jars = @(Get-ChildItem -Path $libs -Filter *.jar | ForEach-Object FullName)
    }
    $classpath = (@($out) + $jars) -join [IO.Path]::PathSeparator
    $sources = @(
        (Join-Path $here "../../app/src/main/java/ph/sti/elmscache/OfflineStore.java")
    ) + @(Get-ChildItem -Recurse -Filter *.java (Join-Path $here "src"), (Join-Path $here "stubs") |
        ForEach-Object FullName)
    & $javac -encoding UTF-8 -cp $classpath -d $out $sources
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $java "-Delms.assets.dir=$(Join-Path $root 'assets')" -cp $classpath ph.sti.elmscache.OfflineStoreCheck
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    # The store check compiles against a DebugLog stub; check the real DebugLog
    # separately against the tiny android.util.Log stub.
    $debugOut = Join-Path $out "debuglog"
    New-Item -ItemType Directory -Path $debugOut | Out-Null
    $debugSources = @(
        (Join-Path $here "../../app/src/main/java/ph/sti/elmscache/DebugLog.java"),
        (Join-Path $here "stubs/android/util/Log.java"),
        (Join-Path $here "src/ph/sti/elmscache/DebugLogCheck.java")
    )
    & $javac -encoding UTF-8 -d $debugOut $debugSources
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $java -cp $debugOut ph.sti.elmscache.DebugLogCheck
    exit $LASTEXITCODE
} finally {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
}
