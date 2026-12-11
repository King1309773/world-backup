$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Assert-CanonicalTaskPath([string]$taskPath) {
    if ($taskPath -notmatch '^[A-Za-z]:\\' -or $taskPath -match '(^|[\\/])\.\.?([\\/]|$)' -or $taskPath -match '~[0-9]') {
        throw "Refusing relative, provider, or aliased path: $taskPath"
    }
    $taskFullPath = [IO.Path]::GetFullPath($taskPath)
    if (-not [string]::Equals($taskFullPath.TrimEnd('\'), $taskPath.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing noncanonical path: $taskPath"
    }
}

function Assert-PlainTaskItem([string]$taskPath, [bool]$taskDirectory) {
    Assert-CanonicalTaskPath $taskPath
    $taskItem = Get-Item -LiteralPath $taskPath -Force
    $taskLinkProperty = $taskItem.PSObject.Properties['LinkType']
    if ($taskItem.PSIsContainer -ne $taskDirectory -or
            ($taskItem.Attributes -band [IO.FileAttributes]::ReparsePoint) -or
            ($null -ne $taskLinkProperty -and $taskLinkProperty.Value)) {
        throw "Refusing nonplain file or directory: $taskPath"
    }
    if (-not [string]::Equals($taskItem.FullName.TrimEnd('\'), $taskPath.TrimEnd('\'), [StringComparison]::OrdinalIgnoreCase)) {
        throw "Refusing aliased item: $taskPath"
    }
}

function Assert-PlainTaskAncestors([string]$taskPath) {
    Assert-CanonicalTaskPath $taskPath
    $taskCurrent = [IO.DirectoryInfo]$taskPath
    while ($null -ne $taskCurrent) {
        Assert-PlainTaskItem $taskCurrent.FullName $true
        $taskCurrent = $taskCurrent.Parent
    }
}

function Assert-PlainTaskFile([string]$taskPath) {
    Assert-PlainTaskAncestors (Split-Path -Parent $taskPath)
    Assert-PlainTaskItem $taskPath $false
}

function New-PlainTaskChild([string]$taskParent, [string]$taskName, [bool]$taskMustBeNew) {
    Assert-PlainTaskAncestors $taskParent
    $taskChild = Join-Path $taskParent $taskName
    if (Test-Path -LiteralPath $taskChild) {
        if ($taskMustBeNew) { throw "Owned output already exists: $taskChild" }
    } else {
        New-Item -ItemType Directory -Path $taskChild -ErrorAction Stop | Out-Null
    }
    Assert-PlainTaskAncestors $taskChild
    return $taskChild
}

function New-OwnedTaskLog([string]$taskParent, [string]$taskName) {
    Assert-PlainTaskAncestors $taskParent
    $taskLog = Join-Path $taskParent $taskName
    $taskStream = [IO.File]::Open($taskLog, [IO.FileMode]::CreateNew, [IO.FileAccess]::Write, [IO.FileShare]::None)
    $taskStream.Dispose()
    Assert-PlainTaskFile $taskLog
    return $taskLog
}

# All tools and dependencies are local. No Gradle invocation or download occurs.
Assert-PlainTaskAncestors $PSScriptRoot
$taskRepository = ([IO.DirectoryInfo]$PSScriptRoot).Parent.Parent.FullName
Assert-PlainTaskAncestors $taskRepository
$taskJdk = Join-Path $taskRepository '.toolchains\jdk8\jdk8u504-b01'
$taskJavac = Join-Path $taskJdk 'bin\javac.exe'
$taskJava = Join-Path $taskJdk 'bin\java.exe'
$taskJarTool = Join-Path $taskJdk 'bin\jar.exe'
foreach ($taskTool in @($taskJavac, $taskJava, $taskJarTool)) { Assert-PlainTaskFile $taskTool }

$taskCache = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $env:USERPROFILE '.gradle' }
Assert-PlainTaskAncestors $taskCache
$taskForgeVersion = '1.12.2-14.23.5.2860_mapped_stable_39-1.12'
$taskForge = Join-Path $taskCache ('caches\forge_gradle\minecraft_user_repo\net\minecraftforge\forge\' +
        $taskForgeVersion + '\forge-' + $taskForgeVersion + '.jar')
$taskLog4j = Join-Path $taskCache 'caches\modules-2\files-2.1\org.apache.logging.log4j\log4j-api\2.15.0\4a5aa7e55a29391c6f66e0b259d5189aa11e45d0\log4j-api-2.15.0.jar'
foreach ($taskDependency in @($taskForge, $taskLog4j)) { Assert-PlainTaskFile $taskDependency }

$taskSampler = Join-Path $PSScriptRoot 'FrameIntervalHistogram.java'
$taskProbe = Join-Path $PSScriptRoot 'QaFrameProbe.java'
$taskSelfTest = Join-Path $PSScriptRoot 'FrameIntervalHistogramSelfTest.java'
foreach ($taskSource in @($taskSampler, $taskProbe, $taskSelfTest)) { Assert-PlainTaskFile $taskSource }

$taskGradle = New-PlainTaskChild $taskRepository '.gradle' $false
$taskVerification = New-PlainTaskChild $taskGradle 'verification' $false
$taskOutput = New-PlainTaskChild $taskVerification ('frame-probe-' + [Guid]::NewGuid().ToString('N')) $true
$taskSelfTestClasses = New-PlainTaskChild $taskOutput 'selftest-classes' $true
$taskModClasses = New-PlainTaskChild $taskOutput 'mod-classes' $true
Write-Output "FRAME_PROBE_OUTPUT=$taskOutput"
foreach ($taskDependency in @($taskForge, $taskLog4j)) {
    $taskHash = (Get-FileHash -LiteralPath $taskDependency -Algorithm SHA256).Hash
    Write-Output "DEPENDENCY_SHA256=$taskHash PATH=$taskDependency"
}

$taskSelfTestCompileLog = New-OwnedTaskLog $taskOutput 'selftest-compile.log'
& $taskJavac -encoding UTF-8 -d $taskSelfTestClasses $taskSampler $taskSelfTest 2>&1 |
    Tee-Object -FilePath $taskSelfTestCompileLog
if ($LASTEXITCODE -ne 0) { throw "Frame sampler self-test compilation failed: $taskSelfTestCompileLog" }
$taskSelfTestLog = New-OwnedTaskLog $taskOutput 'selftest.log'
& $taskJava -cp $taskSelfTestClasses com.rlcmj.worldbackup.qa.FrameIntervalHistogramSelfTest 2>&1 |
    Tee-Object -FilePath $taskSelfTestLog
if ($LASTEXITCODE -ne 0) { throw "Frame sampler self-test failed: $taskSelfTestLog" }

$taskModCompileLog = New-OwnedTaskLog $taskOutput 'mod-compile.log'
$taskClasspath = $taskForge + ';' + $taskLog4j
& $taskJavac -encoding UTF-8 -cp $taskClasspath -d $taskModClasses $taskSampler $taskProbe 2>&1 |
    Tee-Object -FilePath $taskModCompileLog
if ($LASTEXITCODE -ne 0) { throw "QA companion mod compilation failed: $taskModCompileLog" }

# Include only these two classes, never the self-test or production mod classes.
$taskJar = Join-Path $taskOutput 'worldbackup-qa-frame-probe-1.0.jar'
if (Test-Path -LiteralPath $taskJar) { throw "Owned jar already exists: $taskJar" }
Assert-PlainTaskAncestors $taskOutput
$taskJarLog = New-OwnedTaskLog $taskOutput 'jar.log'
& $taskJarTool cf $taskJar -C $taskModClasses 'com/rlcmj/worldbackup/qa/FrameIntervalHistogram.class' `
    -C $taskModClasses 'com/rlcmj/worldbackup/qa/QaFrameProbe.class' 2>&1 | Tee-Object -FilePath $taskJarLog
if ($LASTEXITCODE -ne 0) { throw "QA companion jar creation failed: $taskJarLog" }
Assert-PlainTaskFile $taskJar
$taskEntries = @(& $taskJarTool tf $taskJar)
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect QA companion jar.' }
$taskExpectedEntries = @('META-INF/', 'META-INF/MANIFEST.MF',
        'com/rlcmj/worldbackup/qa/FrameIntervalHistogram.class', 'com/rlcmj/worldbackup/qa/QaFrameProbe.class')
if (@(Compare-Object $taskExpectedEntries $taskEntries).Count -ne 0) { throw 'Unexpected QA companion jar contents.' }
$taskJarHash = (Get-FileHash -LiteralPath $taskJar -Algorithm SHA256).Hash
Write-Output "FRAME_PROBE_JAR=$taskJar"
Write-Output "FRAME_PROBE_JAR_SHA256=$taskJarHash"
Write-Output "SELF_TEST_LOG=$taskSelfTestLog"
