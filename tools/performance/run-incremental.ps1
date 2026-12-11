param()
$ErrorActionPreference = 'Stop'
$taskRepository = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
Push-Location -LiteralPath $taskRepository
try {
    $taskJdk = Join-Path $taskRepository '.toolchains\jdk8\jdk8u504-b01'
    $taskCache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
    $taskLog4j = Get-ChildItem (Join-Path $taskCache 'caches\modules-2\files-2.1\org.apache.logging.log4j') -Recurse -File -Filter '*.jar' |
        Where-Object { $_.Name -like 'log4j-api-*' -or $_.Name -like 'log4j-core-*' } |
        Select-Object -ExpandProperty FullName
    $taskGson = Get-ChildItem (Join-Path $taskCache 'caches\modules-2\files-2.1\com.google.code.gson\gson\2.8.0') -Recurse -File -Filter '*.jar' | Select-Object -First 1 -ExpandProperty FullName
    $taskMapped = Get-ChildItem 'build\fg_cache\net\minecraftforge\forge' -Recurse -File -Filter '*mapped*.jar' | Select-Object -First 1 -ExpandProperty FullName
    if (-not $taskGson -or -not $taskMapped) { throw 'Compile the project first to populate its dependency cache.' }
    $taskClasses = Join-Path $taskRepository 'build\performance\incremental-classes'
    New-Item -ItemType Directory -Path $taskClasses -Force | Out-Null
    $taskClasspath = (Join-Path $taskRepository 'build\classes\java\main') + ';' + $taskMapped + ';' + $taskGson + ';' + ($taskLog4j -join ';')
    & (Join-Path $taskJdk 'bin\javac.exe') -encoding UTF-8 -cp $taskClasspath -d $taskClasses (Join-Path $PSScriptRoot 'IncrementalComparison.java')
    if ($LASTEXITCODE -ne 0) { throw 'Incremental benchmark compilation failed.' }
    & (Join-Path $taskJdk 'bin\java.exe') -Xmx512m ('-Dlog4j.configurationFile=' + (Join-Path $PSScriptRoot 'log4j2.xml')) -cp ($taskClasses + ';' + $taskClasspath) com.rlcmj.worldbackup.runtime.IncrementalComparison (Join-Path $taskRepository 'build\performance')
    if ($LASTEXITCODE -ne 0) { throw 'Incremental benchmark failed.' }
} finally {
    Pop-Location
}
