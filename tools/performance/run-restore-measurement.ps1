param([switch]$CompileOnly)
$ErrorActionPreference = 'Stop'
$taskRepository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path

function Assert-PlainDirectory([string]$taskPath) {
    $taskItem = Get-Item -LiteralPath $taskPath -Force
    if (-not $taskItem.PSIsContainer -or ($taskItem.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Refusing nonplain directory: $taskPath"
    }
}

function Assert-PlainAncestors([string]$taskPath) {
    $taskCurrent = [IO.DirectoryInfo]$taskPath
    while ($null -ne $taskCurrent) {
        Assert-PlainDirectory $taskCurrent.FullName
        $taskCurrent = $taskCurrent.Parent
    }
}

Assert-PlainAncestors $taskRepository
Push-Location -LiteralPath $taskRepository
try {
    $taskJdk = Join-Path $taskRepository '.toolchains\jdk8\jdk8u504-b01'
    $taskCache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
    $taskLog4j = Get-ChildItem (Join-Path $taskCache 'caches\modules-2\files-2.1\org.apache.logging.log4j') -Recurse -File -Filter '*.jar' |
        Where-Object { $_.Name -like 'log4j-api-*' -or $_.Name -like 'log4j-core-*' } |
        Select-Object -ExpandProperty FullName
    $taskGson = Get-ChildItem (Join-Path $taskCache 'caches\modules-2\files-2.1\com.google.code.gson\gson\2.8.0') -Recurse -File -Filter '*.jar' |
        Select-Object -First 1 -ExpandProperty FullName
    if (-not $taskGson) { throw 'Minecraft Gson 2.8.0 cache is missing.' }
    if (-not $taskLog4j) { throw 'Cached Log4j API/core jars are missing.' }
    $taskMainClasses = Join-Path $taskRepository 'build\classes\java\main'
    foreach ($taskClass in @('BackupRestorer', 'RestoreMetrics', 'ArchiveStore', 'CatalogStore', 'SnapshotScanner')) {
        if (-not (Test-Path -LiteralPath (Join-Path $taskMainClasses "com\rlcmj\worldbackup\storage\$taskClass.class"))) {
            throw 'Build the current main sources before running restore measurement. This runner never invokes Gradle.'
        }
    }
    $taskBuild = Join-Path $taskRepository 'build'
    Assert-PlainAncestors $taskBuild
    $taskPerformance = Join-Path $taskBuild 'performance'
    if (-not (Test-Path -LiteralPath $taskPerformance)) {
        New-Item -ItemType Directory -Path $taskPerformance | Out-Null
    }
    Assert-PlainAncestors $taskPerformance
    # Never compile through package descendants left by an earlier invocation.
    $taskRunToken = [Guid]::NewGuid().ToString('N')
    $taskClasses = Join-Path $taskPerformance ('restore-compile-' + $taskRunToken)
    New-Item -ItemType Directory -Path $taskClasses -ErrorAction Stop | Out-Null
    Assert-PlainAncestors $taskClasses
    $taskClasspath = $taskMainClasses + ';' + $taskGson + ';' + ($taskLog4j -join ';')
    & (Join-Path $taskJdk 'bin\javac.exe') -encoding UTF-8 -cp $taskClasspath -d $taskClasses `
        (Join-Path $PSScriptRoot 'RestoreMeasurementBenchmark.java')
    if ($LASTEXITCODE -ne 0) { throw 'Restore measurement compilation failed.' }
    Write-Output "Fresh compilation directory: $taskClasses"
    if ($CompileOnly) { return }
    # Create an invocation-owned log; never overwrite a preexisting file or alias.
    $taskLog = Join-Path $taskPerformance ('restore-measurement-results-' + $taskRunToken + '.log')
    $taskLogStream = [IO.File]::Open($taskLog, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    $taskLogStream.Dispose()
    Write-Output "Raw restore measurement log: $taskLog"
    Write-Output 'Run only while Minecraft clients, Gradle, and other benchmarks are stopped. No cache flush is performed.'
    & (Join-Path $taskJdk 'bin\java.exe') -Xmx512m ('-Dlog4j.configurationFile=' + (Join-Path $PSScriptRoot 'log4j2.xml')) `
        -cp ($taskClasses + ';' + $taskClasspath) com.rlcmj.worldbackup.storage.RestoreMeasurementBenchmark `
        $taskPerformance 2>&1 | Tee-Object -FilePath $taskLog
    if ($LASTEXITCODE -ne 0) { throw "Restore measurement failed; raw output: $taskLog" }
    Write-Output "Raw restore measurement log: $taskLog"
} finally {
    Pop-Location
}
