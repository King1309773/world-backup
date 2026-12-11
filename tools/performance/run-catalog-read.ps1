param([switch]$CompileOnly, [switch]$SelfCheckOnly)
$ErrorActionPreference = 'Stop'
$taskRepository = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path

function Assert-PlainDirectory([string]$taskPath) {
    $taskItem = Get-Item -LiteralPath $taskPath -Force
    if (-not $taskItem.PSIsContainer -or ($taskItem.Attributes -band [IO.FileAttributes]::ReparsePoint)) {
        throw "Refusing nonplain directory: $taskPath"
    }
    if ([IO.Path]::GetFullPath($taskPath) -cne $taskItem.FullName) { throw "Noncanonical directory: $taskPath" }
}
function Assert-PlainAncestors([string]$taskPath) {
    $taskCurrent = [IO.DirectoryInfo]$taskPath
    while ($null -ne $taskCurrent) {
        Assert-PlainDirectory $taskCurrent.FullName
        $taskCurrent = $taskCurrent.Parent
    }
}
function Assert-NoOtherJava {
    # Inspect process metadata, never print command lines (which may contain credentials).
    $taskOthers = @(Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^(java|javaw|gradle)(\.exe)?$' })
    if ($taskOthers.Count -ne 0) {
        $taskSummary = ($taskOthers | ForEach-Object { $_.Name + ':' + $_.ProcessId }) -join ','
        throw "Stop other Minecraft/Gradle/benchmark Java processes before timing. Processes: $taskSummary"
    }
}
function Get-SingleCachedBinary([string]$taskCacheRoot, [string]$taskGroup, [string]$taskArtifact, [string]$taskVersion) {
    $taskModule = Join-Path $taskCacheRoot ("caches\modules-2\files-2.1\$taskGroup\$taskArtifact\$taskVersion")
    if (-not (Test-Path -LiteralPath $taskModule -PathType Container)) {
        throw "Required cached dependency is missing: ${taskGroup}:${taskArtifact}:$taskVersion"
    }
    $taskBinaryName = "$taskArtifact-$taskVersion.jar"
    $taskMatches = @(Get-ChildItem -LiteralPath $taskModule -Recurse -File -Filter $taskBinaryName |
        Where-Object { $_.Name -ceq $taskBinaryName })
    if ($taskMatches.Count -ne 1) { throw "Expected exactly one cached binary $taskBinaryName; found $($taskMatches.Count). Classifiers and mixed versions are not accepted." }
    return $taskMatches[0].FullName
}

Assert-PlainAncestors $taskRepository
Push-Location -LiteralPath $taskRepository
try {
    $taskJdk = Join-Path $taskRepository '.toolchains\jdk8\jdk8u504-b01'
    $taskCache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
    # Use the actual mapped Forge dependency metadata for this repository's Minecraft target.
    # Do not infer Log4j from every cached version or silently upgrade the measured classpath.
    $taskBuildScript = Get-Content -LiteralPath (Join-Path $taskRepository 'build.gradle') -Raw
    $taskForgeMatches = [regex]::Matches($taskBuildScript, "(?m)^\s*minecraft\s+'net\.minecraftforge:forge:(1\.12\.2-[0-9.]+)'\s*$")
    $taskMappingMatches = [regex]::Matches($taskBuildScript, "(?m)^\s*mappings\s+channel:\s*'stable',\s*version:\s*'([0-9]+-1\.12)'\s*$")
    if ($taskForgeMatches.Count -ne 1 -or $taskMappingMatches.Count -ne 1) {
        throw 'Cannot identify the single Minecraft 1.12.2 Forge/stable mapping target; refusing to guess dependency versions.'
    }
    $taskMappedVersion = $taskForgeMatches[0].Groups[1].Value + '_mapped_stable_' + $taskMappingMatches[0].Groups[1].Value
    $taskPomRelative = "net\minecraftforge\forge\$taskMappedVersion\forge-$taskMappedVersion.pom"
    $taskPomCandidates = @((Join-Path $taskRepository ('build\fg_cache\' + $taskPomRelative)),
        (Join-Path $taskCache ('caches\forge_gradle\minecraft_user_repo\' + $taskPomRelative)))
    $taskDependencyPom = $taskPomCandidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf } | Select-Object -First 1
    if (-not $taskDependencyPom) { throw "Mapped Forge dependency metadata is missing for $taskMappedVersion; compile the current target first. No dependency-version fallback is allowed." }
    [xml]$taskPom = Get-Content -LiteralPath $taskDependencyPom -Raw
    if ($taskPom.project.groupId -cne 'net.minecraftforge' -or $taskPom.project.artifactId -cne 'forge' -or
        -not ($taskPom.project.version -ceq $taskMappedVersion -or $taskPom.project.version.StartsWith($taskMappedVersion + '_at_'))) {
        throw 'Cached dependency POM does not match the configured mapped Forge target.'
    }
    $taskApi = @($taskPom.project.dependencies.dependency | Where-Object { $_.groupId -ceq 'org.apache.logging.log4j' -and $_.artifactId -ceq 'log4j-api' })
    $taskCore = @($taskPom.project.dependencies.dependency | Where-Object { $_.groupId -ceq 'org.apache.logging.log4j' -and $_.artifactId -ceq 'log4j-core' })
    if ($taskApi.Count -ne 1 -or $taskCore.Count -ne 1 -or $taskApi[0].version -cne $taskCore[0].version -or
        $taskApi[0].version -notmatch '^[0-9]+\.[0-9]+\.[0-9]+(?:[-.][A-Za-z0-9]+)*$' -or $taskApi[0].classifier -or $taskCore[0].classifier) {
        throw 'Cached mapped Forge metadata must specify one matching, unclassified Log4j API/core binary version.'
    }
    $taskLog4jVersion = [string]$taskApi[0].version
    $taskGson = Get-SingleCachedBinary $taskCache 'com.google.code.gson' 'gson' '2.8.0'
    $taskLog4j = @((Get-SingleCachedBinary $taskCache 'org.apache.logging.log4j' 'log4j-api' $taskLog4jVersion),
        (Get-SingleCachedBinary $taskCache 'org.apache.logging.log4j' 'log4j-core' $taskLog4jVersion))
    $taskDependencyMetadata = @(('dependency_metadata=' + $taskDependencyPom),
        ('dependency_metadata_SHA256=' + (Get-FileHash -LiteralPath $taskDependencyPom -Algorithm SHA256).Hash.ToLowerInvariant()),
        ('dependency_versions=Gson:2.8.0,Log4jAPI:' + $taskLog4jVersion + ',Log4jCore:' + $taskLog4jVersion))
    foreach ($taskBinary in @($taskGson) + $taskLog4j) {
        $taskDependencyMetadata += 'dependency_binary=' + $taskBinary + ' SHA256=' + (Get-FileHash -LiteralPath $taskBinary -Algorithm SHA256).Hash.ToLowerInvariant()
    }
    foreach ($taskLine in $taskDependencyMetadata) { Write-Output $taskLine }
    $taskMainClasses = Join-Path $taskRepository 'build\classes\java\main'
    foreach ($taskClass in @('CatalogStore', 'StrictCatalogReader', 'AtomicFiles')) {
        if (-not (Test-Path -LiteralPath (Join-Path $taskMainClasses "com\rlcmj\worldbackup\storage\$taskClass.class"))) {
            throw 'Compile current main sources first. This tool never invokes Gradle.'
        }
    }
    $taskBuild = Join-Path $taskRepository 'build'
    Assert-PlainAncestors $taskBuild
    $taskPerformance = Join-Path $taskBuild 'performance'
    if (-not (Test-Path -LiteralPath $taskPerformance)) { New-Item -ItemType Directory -Path $taskPerformance | Out-Null }
    Assert-PlainAncestors $taskPerformance
    $taskToken = [Guid]::NewGuid().ToString('N')
    $taskClasses = Join-Path $taskPerformance ('catalog-read-compile-' + $taskToken)
    New-Item -ItemType Directory -Path $taskClasses -ErrorAction Stop | Out-Null
    Assert-PlainAncestors $taskClasses
    $taskClasspath = $taskMainClasses + ';' + $taskGson + ';' + ($taskLog4j -join ';')
    $taskLegacy = Join-Path $taskRepository 'src\test\java\com\rlcmj\worldbackup\storage\LegacyCatalogStore.java'
    $taskOriginalSource = ((& git show '0790097:src/main/java/com/rlcmj/worldbackup/storage/CatalogStore.java') -join "`n").Replace('CatalogStore', 'LegacyCatalogStore').TrimEnd()
    if ($LASTEXITCODE -ne 0) { throw 'Original catalog source is unavailable.' }
    $taskLegacySource = (Get-Content -LiteralPath $taskLegacy -Raw).Replace("`r`n", "`n").TrimEnd()
    if ($taskOriginalSource -cne $taskLegacySource) { throw 'Legacy baseline is not the exact mechanical class/constructor rename.' }
    & (Join-Path $taskJdk 'bin\javac.exe') -encoding UTF-8 -cp $taskClasspath -d $taskClasses `
        (Join-Path $PSScriptRoot 'CatalogReadComparison.java') $taskLegacy
    if ($LASTEXITCODE -ne 0) { throw 'Catalog comparison compilation failed.' }
    Write-Output "Fresh compilation directory: $taskClasses"
    if ($CompileOnly) { return }
    $taskFullClasspath = $taskClasses + ';' + $taskClasspath
    if ($SelfCheckOnly) {
        & (Join-Path $taskJdk 'bin\java.exe') -Xmx512m -XX:+UseParallelGC -cp $taskFullClasspath `
            com.rlcmj.worldbackup.storage.CatalogReadComparison --self-check
        if ($LASTEXITCODE -ne 0) { throw 'Catalog comparison self-check failed.' }
        return
    }
    Assert-NoOtherJava
    $taskChildren = Join-Path $taskPerformance ('catalog-read-children-' + $taskToken)
    New-Item -ItemType Directory -Path $taskChildren -ErrorAction Stop | Out-Null
    Assert-PlainAncestors $taskChildren
    $taskLog = Join-Path $taskPerformance ('catalog-read-results-' + $taskToken + '.log')
    $taskLogStream = [IO.File]::Open($taskLog, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::Read)
    $taskWriter = New-Object IO.StreamWriter($taskLogStream, (New-Object Text.UTF8Encoding($false)))
    $taskWriter.AutoFlush = $true
    try {
        $taskSystem = Get-CimInstance Win32_OperatingSystem
        $taskCpu = Get-CimInstance Win32_Processor | Select-Object -First 1
        $taskMetadata = @(
            ('measurement_actual_time=' + (Get-Date).ToString('yyyy-MM-ddTHH:mm:ssK')),
            ('system=' + $taskSystem.Caption + ' build=' + $taskSystem.BuildNumber + ' RAM_MiB=' + [Math]::Round($taskSystem.TotalVisibleMemorySize / 1024) + ' CPU=' + $taskCpu.Name + ' logical=' + $taskCpu.NumberOfLogicalProcessors),
            'preflight_other_java_processes=0 no_Gradle_invocation=true no_OS_cache_flush=true',
            ('repository_HEAD=' + (& git rev-parse HEAD)),
            ('baseline_original_commit=' + (& git rev-parse 0790097) + ' mechanical_rename_verified=true compiled_only_with_tool=true'),
            'runtime_reference_commit=ae3148b24d75c60baf7c87482d37e44bbcab8239',
            ('raw_log=' + $taskLog),
            ('child_logs=' + $taskChildren),
            ('fresh_compiler_output=' + $taskClasses)
        )
        $taskMetadata += $taskDependencyMetadata
        foreach ($taskSource in @('tools/performance/CatalogReadComparison.java', 'tools/performance/run-catalog-read.ps1', 'src/test/java/com/rlcmj/worldbackup/storage/LegacyCatalogStore.java', 'src/main/java/com/rlcmj/worldbackup/storage/CatalogStore.java', 'src/main/java/com/rlcmj/worldbackup/storage/StrictCatalogReader.java', 'src/main/java/com/rlcmj/worldbackup/storage/StrictJsonInput.java')) {
            $taskMetadata += 'source_SHA256=' + $taskSource + ':' + (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $taskRepository $taskSource)).Hash.ToLowerInvariant()
        }
        $taskMetadata += 'class_file_SHA256=com/rlcmj/worldbackup/storage/StrictJsonInput.class:' + (Get-FileHash -Algorithm SHA256 -LiteralPath (Join-Path $taskMainClasses 'com\rlcmj\worldbackup\storage\StrictJsonInput.class')).Hash.ToLowerInvariant()
        foreach ($taskLine in $taskMetadata) { $taskWriter.WriteLine($taskLine); Write-Output $taskLine }
        # Check again immediately before starting the sole measurement coordinator.
        Assert-NoOtherJava
        & (Join-Path $taskJdk 'bin\java.exe') -Xmx512m -XX:+UseParallelGC `
            ('-Dlog4j.configurationFile=' + (Join-Path $PSScriptRoot 'log4j2.xml')) -cp $taskFullClasspath `
            com.rlcmj.worldbackup.storage.CatalogReadComparison $taskPerformance $taskChildren 2>&1 |
            ForEach-Object { $taskWriter.WriteLine($_.ToString()); Write-Output $_ }
        $taskExitCode = $LASTEXITCODE
    } finally { $taskWriter.Dispose() }
    if ($taskExitCode -ne 0) { throw "Catalog comparison failed exit=$taskExitCode; raw output: $taskLog" }
    Write-Output "Raw catalog comparison log: $taskLog"
    Write-Output ('Raw log SHA256: ' + (Get-FileHash -LiteralPath $taskLog -Algorithm SHA256).Hash.ToLowerInvariant())
} finally { Pop-Location }
