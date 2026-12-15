[CmdletBinding()]
param(
    [string]$VlcVersion = '3.0.24'
)

$ErrorActionPreference = 'Stop'
$repositoryRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
Set-Location -LiteralPath $repositoryRoot

function Invoke-Maven
{
    param([Parameter(Mandatory)][string[]]$Arguments)

    & mvn @Arguments
    if ($LASTEXITCODE -ne 0)
    {
        throw "Maven failed: mvn $($Arguments -join ' ')"
    }
}

$bomFiles = @()
$trackedFileHashes = @{}
$trackedFiles = @(& git ls-files --cached --others --exclude-standard)
if ($LASTEXITCODE -ne 0)
{
    throw 'Unable to list tracked files.'
}

foreach ($relativePath in $trackedFiles)
{
    $path = Join-Path $repositoryRoot $relativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf))
    {
        continue
    }

    $bytes = [System.IO.File]::ReadAllBytes($path)
    $trackedFileHashes[$relativePath] = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
    if ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
    {
        $bomFiles += $relativePath
    }
}

if ($bomFiles.Count -gt 0)
{
    throw "UTF-8 BOMs are not allowed:`n$($bomFiles -join [Environment]::NewLine)"
}

# Keep both sets of reports from the clean release build.
Invoke-Maven @('clean', '-Prelease,playback', "-Dvlc.version=$VlcVersion", 'verify')
foreach ($suite in @('surefire', 'failsafe'))
{
    $reports = @(Get-ChildItem -LiteralPath "target\$suite-reports" -Filter 'TEST-*.xml')
    if ($reports.Count -eq 0) { throw "Missing $suite results." }
    foreach ($report in $reports)
    {
        [xml]$result = Get-Content -LiteralPath $report.FullName -Raw
        $summary = $result.testsuite
        if ([int]$summary.tests -lt 1 -or [int]$summary.errors -or [int]$summary.failures -or [int]$summary.skipped)
        {
            throw "Incomplete or unsuccessful test suite: $($report.Name)"
        }
    }
}

$appImage = Join-Path $repositoryRoot 'target\dist\BarnWatch9000'
$launcher = Join-Path $appImage 'BarnWatch9000.exe'
$appDirectory = Join-Path $appImage 'app'
$runtimeJava = Join-Path $appImage 'runtime\bin\java.exe'
if (-not (Test-Path -LiteralPath $launcher -PathType Leaf) -or
    -not (Test-Path -LiteralPath $runtimeJava -PathType Leaf))
{
    throw 'Packaged launcher or runtime is missing.'
}

$runtimeVersion = (& $runtimeJava --version 2>&1) -join [Environment]::NewLine
if ($LASTEXITCODE -ne 0 -or $runtimeVersion -notmatch '^openjdk 25\.0\.(\d+)\b' -or [int]$Matches[1] -lt 4)
{
    throw "Expected OpenJDK 25.0.4 or a later Java 25 patch:`n$runtimeVersion"
}

[xml]$pom = Get-Content -LiteralPath (Join-Path $repositoryRoot 'pom.xml') -Raw
$version = [string]$pom.project.version
$versionSource = Get-Content -LiteralPath (
        Join-Path $repositoryRoot 'src\main\java\com\barnwatch9000\AppVersion.java') -Raw
$escapedVersion = [regex]::Escape($version)
if ($versionSource -notmatch "CURRENT\s*=\s*`"$escapedVersion`"")
{
    throw "AppVersion.CURRENT does not match pom.xml version $version."
}

$appJar = @(Get-ChildItem -LiteralPath $appDirectory -Filter 'BarnWatch9000*.jar' -File)
if ($appJar.Count -ne 1)
{
    throw "Expected exactly one BarnWatch9000 application JAR under $appDirectory; found $($appJar.Count)."
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$jarArchive = [System.IO.Compression.ZipFile]::OpenRead($appJar[0].FullName)
try
{
    $manifestEntry = $jarArchive.GetEntry('META-INF/MANIFEST.MF')
    if ($null -eq $manifestEntry)
    {
        throw 'The application JAR has no manifest.'
    }
    $manifestReader = [System.IO.StreamReader]::new($manifestEntry.Open())
    try
    {
        $manifest = $manifestReader.ReadToEnd()
    }
    finally
    {
        $manifestReader.Dispose()
    }
    if ($manifest -notmatch "(?m)^Implementation-Version:\s*$escapedVersion\r?$")
    {
        throw "The application JAR manifest does not declare Implementation-Version $version."
    }
}
finally
{
    $jarArchive.Dispose()
}

& (Join-Path $PSScriptRoot 'package-release.ps1') -SkipBuild
if ($LASTEXITCODE -ne 0)
{
    throw 'Release archive creation failed.'
}

$archivePath = Join-Path $repositoryRoot "target\release\BarnWatch9000-$version-windows-x64.zip"
$checksumPath = "$archivePath.sha256"
if (-not (Test-Path -LiteralPath $archivePath -PathType Leaf) -or
    -not (Test-Path -LiteralPath $checksumPath -PathType Leaf))
{
    throw 'The release ZIP or its SHA-256 checksum is missing.'
}

$hash = (Get-FileHash -LiteralPath $archivePath -Algorithm SHA256).Hash.ToLowerInvariant()
if ((Get-Content -LiteralPath $checksumPath -Raw).TrimEnd() -cne "$hash *$([IO.Path]::GetFileName($archivePath))")
{
    throw 'Release SHA-256 or archive filename mismatch.'
}

$archive = [System.IO.Compression.ZipFile]::OpenRead($archivePath)
try
{
    $entryNames = @($archive.Entries | ForEach-Object { $_.FullName.Replace('\', '/') })
    foreach ($requiredEntry in @(
        'BarnWatch9000/BarnWatch9000.exe',
        'BarnWatch9000/runtime/bin/java.exe',
        'BarnWatch9000/LICENSE',
        'BarnWatch9000/README.md',
        'BarnWatch9000/CHANGELOG.md'
    ))
    {
        if ($entryNames -notcontains $requiredEntry)
        {
            throw "Release ZIP is missing $requiredEntry."
        }
    }

    if (-not ($entryNames | Where-Object { $_ -match '^BarnWatch9000/app/BarnWatch9000[^/]*\.jar$' }))
    {
        throw 'Release ZIP is missing the BarnWatch9000 application JAR.'
    }
}
finally
{
    $archive.Dispose()
}

$smokeDirectory = [System.IO.Path]::GetFullPath((
        Join-Path $repositoryRoot "target\smoke-$([guid]::NewGuid().ToString('N'))"))
$targetRoot = [System.IO.Path]::GetFullPath((Join-Path $repositoryRoot 'target'))
if (-not $smokeDirectory.StartsWith($targetRoot + [System.IO.Path]::DirectorySeparatorChar,
        [System.StringComparison]::OrdinalIgnoreCase))
{
    throw "Refusing to use a smoke-test directory outside target: $smokeDirectory"
}

$previousDataDirectory = [Environment]::GetEnvironmentVariable('BARNWATCH9000_DATA_DIR', 'Process')
try
{
    [System.IO.Compression.ZipFile]::ExtractToDirectory($archivePath, $smokeDirectory)
    $extracted = Join-Path $smokeDirectory 'BarnWatch9000'
    $dataDirectory = Join-Path $smokeDirectory 'test data'
    [Environment]::SetEnvironmentVariable('BARNWATCH9000_DATA_DIR', $dataDirectory, 'Process')
    $smokeProcess = Start-Process `
        -FilePath (Join-Path $extracted 'BarnWatch9000.exe') `
        -ArgumentList '--smoke-test' `
        -PassThru `
        -WorkingDirectory $extracted `
        -WindowStyle Hidden
    if (-not $smokeProcess.WaitForExit(30000))
    {
        $smokeProcess.Kill()
        $smokeProcess.WaitForExit()
        throw 'Packaged launcher did not exit in 30 seconds.'
    }
    if ($smokeProcess.ExitCode -ne 0)
    {
        throw "Packaged launcher smoke test exited with code $($smokeProcess.ExitCode)."
    }
    if (-not (Test-Path -LiteralPath (Join-Path $dataDirectory 'barnwatch9000.db') -PathType Leaf))
    {
        throw 'Packaged launcher smoke test did not create its isolated database.'
    }
    $receipt = Get-Content -LiteralPath (Join-Path $dataDirectory 'smoke.txt') -Raw
    if ($receipt -notmatch "^$escapedVersion $([regex]::Escape($VlcVersion))(?:\s|$)")
    {
        throw "Unexpected application or VLC version: $receipt"
    }
    Write-Host "Extracted Windows launcher verified: $receipt"
}
finally
{
    [Environment]::SetEnvironmentVariable('BARNWATCH9000_DATA_DIR', $previousDataDirectory, 'Process')
    if (Test-Path -LiteralPath $smokeDirectory)
    {
        Remove-Item -LiteralPath $smokeDirectory -Recurse -Force
    }
}

$trackedFilesAfter = @(& git ls-files --cached --others --exclude-standard)
if ($LASTEXITCODE -ne 0 -or
    (Compare-Object -ReferenceObject @($trackedFiles) -DifferenceObject $trackedFilesAfter))
{
    throw 'Verification changed the set of tracked files.'
}

$changedByVerification = @()
foreach ($relativePath in $trackedFilesAfter)
{
    $path = Join-Path $repositoryRoot $relativePath
    if (-not (Test-Path -LiteralPath $path -PathType Leaf))
    {
        $changedByVerification += $relativePath
        continue
    }
    $currentHash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
    if ($currentHash -ne $trackedFileHashes[$relativePath])
    {
        $changedByVerification += $relativePath
    }
}

if ($changedByVerification.Count -gt 0)
{
    throw "Verification changed tracked files:`n$($changedByVerification -join [Environment]::NewLine)"
}
