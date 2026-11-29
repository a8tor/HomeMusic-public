#Requires -Version 5.1
<#
.SYNOPSIS
  Updates apk/ and automatically commits and pushes changes to apk/.
.DESCRIPTION
  By default, verifies a staged APK from dist/apk against its latest.json.
  The Gradle release task passes the exact APK path and the versionCode used to build it.
  Use -SkipPush to update files without staging, committing or pushing them.
#>
[CmdletBinding(SupportsShouldProcess, DefaultParameterSetName = 'Staged')]
param(
    [Parameter(ParameterSetName = 'Staged')]
    [Parameter(Mandatory, ParameterSetName = 'Gradle')]
    [string]$ApkPath,
    [Parameter(Mandatory, ParameterSetName = 'Gradle')]
    [ValidateRange(1, 2100000000)]
    [int]$BuiltVersionCode,
    [switch]$SkipPush
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$destination = Join-Path $root 'apk'
$pattern = '^app-homemusic-release-([0-9]+\.[0-9]+\.[0-9]+)\.apk$'

function Get-ApkSha256([string]$Path) {
    # In Windows PowerShell, Get-FileHash -LiteralPath can fail under -WhatIf.
    $stream = [IO.File]::OpenRead($Path)
    try { (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash.ToLowerInvariant() }
    finally { $stream.Dispose() }
}

if ($ApkPath) {
    $apk = Get-Item -LiteralPath $ApkPath
} else {
    $apk = Get-ChildItem -LiteralPath (Join-Path $root 'dist/apk') -File |
        Where-Object { $_.Name -cmatch $pattern } |
        Sort-Object { [version]([regex]::Match($_.Name, $pattern).Groups[1].Value) } -Descending |
        Select-Object -First 1
}
if (-not $apk -or $apk.PSIsContainer -or $apk.Name -cnotmatch $pattern) {
    throw 'Expected a versioned app-homemusic-release-*.apk file.'
}
$version = $Matches[1]
if ($apk.DirectoryName -ieq $destination) {
    throw 'The APK source must be outside the repository apk directory.'
}

if ($apk.Length -lt 1) { throw 'The APK is empty.' }
$sha = Get-ApkSha256 $apk.FullName
$notes = ''
if ($PSCmdlet.ParameterSetName -eq 'Gradle') {
    $versionCode = $BuiltVersionCode
} else {
    # The staging script already inspected the signed APK. Verify these exact bytes.
    $staged = Get-Content -LiteralPath (Join-Path $apk.DirectoryName 'latest.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($staged.file -cne $apk.Name -or $staged.versionName -cne $version -or
        ($staged.versionCode -isnot [int] -and $staged.versionCode -isnot [long]) -or
        $staged.versionCode -lt 1 -or $staged.versionCode -gt 2100000000 -or
        $staged.size -ne $apk.Length -or $staged.sha256 -ine $sha) {
        throw 'The APK does not match its staging manifest. Stage it with release-android.ps1 first.'
    }
    $versionCode = $staged.versionCode
    $notes = [string]$staged.notes
}

$manifest = [ordered]@{
    versionCode = $versionCode
    versionName = $version
    notes = $notes
    file = $apk.Name
    size = $apk.Length
    sha256 = $sha
}
$latest = Join-Path $destination 'latest.json'
$target = Join-Path $destination $apk.Name
if (Test-Path -LiteralPath $latest) {
    $previous = Get-Content -LiteralPath $latest -Raw -Encoding UTF8 | ConvertFrom-Json
    if ($manifest.versionCode -lt $previous.versionCode -or
        ($manifest.versionCode -eq $previous.versionCode -and $sha -ine $previous.sha256)) {
        throw 'A different release must have a higher versionCode than the current repository release.'
    }
    if ($apk.Name -ieq $previous.file -and $sha -ine $previous.sha256) {
        throw 'A different release must have a new APK filename.'
    }
}

$action = "Update $($apk.Name) ($versionCode) and remove other APKs"
if (-not $SkipPush) { $action += '; commit and push apk/ changes if Git is available' }
if (-not $PSCmdlet.ShouldProcess($destination, $action)) { return }
& {
    New-Item -ItemType Directory -Path $destination -Force | Out-Null
    $tempApk = "$target.$([guid]::NewGuid()).tmp"
    $tempManifest = "$latest.$([guid]::NewGuid()).tmp"
    try {
        Copy-Item -LiteralPath $apk.FullName -Destination $tempApk
        (Get-Item -LiteralPath $tempApk).IsReadOnly = $false
        if ((Get-ApkSha256 $tempApk) -cne $sha) {
            throw 'Copied APK failed SHA-256 verification.'
        }
        [IO.File]::WriteAllText($tempManifest, (($manifest | ConvertTo-Json) + "`n"))
        if ([IO.File]::Exists($target)) {
            (Get-Item -LiteralPath $target -Force).IsReadOnly = $false
            [IO.File]::Replace($tempApk, $target, [NullString]::Value)
        }
        else { [IO.File]::Move($tempApk, $target) }
        if ([IO.File]::Exists($latest)) { [IO.File]::Replace($tempManifest, $latest, [NullString]::Value) }
        else { [IO.File]::Move($tempManifest, $latest) }
        Get-ChildItem -LiteralPath $destination -File -Filter '*.apk' -Force |
            Where-Object { $_.FullName -ine $target } |
            ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
    } finally {
        foreach ($temp in @($tempApk, $tempManifest)) {
            if ([IO.File]::Exists($temp)) { Remove-Item -LiteralPath $temp -Force }
        }
    }
    Write-Host "Staged $($apk.Name): $($manifest.size) bytes, SHA-256 $sha"
}
if ($SkipPush) {
    Write-Host 'Git add/commit/push skipped (-SkipPush).'
    return
}

$git = Get-Command git -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $git) {
    Write-Warning 'Git not found in PATH; apk/ was updated, commit/push skipped.'
    return
}
# A linked worktree has a .git file rather than a directory. Do not fall back
# to Git discovery in ancestor directories if this checkout has no .git entry.
if (-not (Test-Path -LiteralPath (Join-Path $root '.git'))) {
    Write-Warning 'No .git entry at the project root; apk/ was updated, commit/push skipped.'
    return
}

function Invoke-PublishGit([string[]]$GitArgs, [int[]]$AllowedExitCodes = @(0)) {
    # Windows PowerShell can treat native stderr as a PowerShell error, even
    # when Git succeeds. Collect both streams and inspect the actual exit code.
    $ErrorActionPreference = 'Continue'
    $PSNativeCommandUseErrorActionPreference = $false
    $output = & $git.Source -C $root @GitArgs 2>&1
    $code = $LASTEXITCODE
    $text = (($output | ForEach-Object {
        if ($_ -is [System.Management.Automation.ErrorRecord]) { $_.Exception.Message }
        else { [string]$_ }
    }) -join "`n").Trim()
    if ($code -notin $AllowedExitCodes) {
        throw "git $($GitArgs[0]) failed (exit $code):`n$text"
    }
    if ($text) { Write-Host $text }
    return $code
}

$message = "release: APK $version ($versionCode)"
Write-Host 'Publishing apk/ via Git (only apk/ will be committed).'
try {
    $null = Invoke-PublishGit @('add', '--', 'apk')
    if ((Invoke-PublishGit @('diff', '--cached', '--quiet', '--', 'apk/') @(0, 1)) -eq 0) {
        Write-Host 'No changes in apk/ to commit; commit/push skipped.'
        return
    }
    $null = Invoke-PublishGit @('commit', '-m', $message, '--', 'apk/')
} catch {
    Write-Warning "$_`nAPK files are already updated. From the repository root, run git add -- apk, then git commit -m `"$message`" -- apk/, then git push."
    return
}

try {
    $null = Invoke-PublishGit @('push')
} catch {
    Write-Warning "$_`nThe APK is in apk/ and the release commit is local. After resolving the error, retry: git -C `"$root`" push"
}
