$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '../..')).Path
$cache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
$jdk = Join-Path $repo '.toolchains/jdk8/jdk8u504-b01'
$main = Join-Path $repo 'build/classes/java/main'
if (-not (Test-Path -LiteralPath (Join-Path $main 'com/rlcmj/worldbackup/storage/BackupRepository.class'))) {
    throw 'Build the main classes first'
}
foreach ($proc in @(Get-Process -Name java,javaw -ErrorAction SilentlyContinue)) {
    throw "Close Minecraft/Gradle before timing (PID $($proc.Id))"
}
function Find-ExactJar([string]$parent,[string]$file) {
    $base = Join-Path $cache ('caches/modules-2/files-2.1/' + $parent)
    $jars = @(Get-ChildItem -LiteralPath $base -Recurse -File -Filter $file)
    if ($jars.Count -ne 1) { throw "Expected exactly one cached $file" }
    return $jars[0].FullName
}
$dependencies = @(
    (Find-ExactJar 'com.google.code.gson/gson/2.8.0' 'gson-2.8.0.jar'),
    (Find-ExactJar 'org.apache.logging.log4j/log4j-api/2.15.0' 'log4j-api-2.15.0.jar'),
    (Find-ExactJar 'org.apache.logging.log4j/log4j-core/2.15.0' 'log4j-core-2.15.0.jar')
)
$verification = Join-Path $repo '.gradle/verification'
if (-not (Test-Path -LiteralPath $verification)) { New-Item -ItemType Directory -Path $verification | Out-Null }
$run = Join-Path $verification ('exit-backup-' + [Guid]::NewGuid().ToString('N'))
$classes = Join-Path $run 'classes'
New-Item -ItemType Directory -Path $run | Out-Null
New-Item -ItemType Directory -Path $classes | Out-Null
$performance = Join-Path $repo 'build/performance'
if (-not (Test-Path -LiteralPath $performance)) { New-Item -ItemType Directory -Path $performance | Out-Null }
$classpath = (@($main) + $dependencies) -join [IO.Path]::PathSeparator
$source = Join-Path $PSScriptRoot 'ExitBackupComparison.java'
$raw = Join-Path $run 'exit-backup.log'
Write-Output "RESULTS=$run"
Push-Location -LiteralPath $repo
try {
    (Get-FileHash -LiteralPath (@($source,(Join-Path $main 'com/rlcmj/worldbackup/storage/BackupRepository.class')) + $dependencies)) |
        Out-String -Width 4096 | Set-Content -LiteralPath (Join-Path $run 'inputs.txt') -Encoding UTF8
    & (Join-Path $jdk 'bin/javac.exe') -encoding UTF-8 -cp $classpath -d $classes $source
    if ($LASTEXITCODE -ne 0) { throw 'Exit comparison compilation failed' }
    & (Join-Path $jdk 'bin/java.exe') -Xmx512m ('-Dlog4j.configurationFile=' + (Join-Path $PSScriptRoot 'log4j2.xml')) -cp ($classes + ';' + $classpath) com.rlcmj.worldbackup.storage.ExitBackupComparison $performance 2>&1 | Tee-Object -FilePath $raw
    if ($LASTEXITCODE -ne 0) { throw "Exit comparison failed. See $raw" }
} finally {
    Pop-Location
}
