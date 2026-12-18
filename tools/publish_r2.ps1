<#
    Publish a validated APK to the Cloudflare R2 Worker endpoint.

    This script does not build an APK and does not create a GitHub Release.
    It reads the repository AndroidManifest.xml, checks the embedded APK
    identity with aapt2, uploads the APK and two JSON manifests, then downloads
    both manifests and the complete APK again to verify bytes and SHA-256.

    The quota guard is a lower bound when the Worker reports a truncated list.
    No object is deleted automatically.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Project,
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][string]$Apk,
    [string]$Notes = '',
    [int]$VersionCode = 0,
    [string]$BaseUrl = 'https://dl.736.de5.net',
    [string]$TokenFile = '',
    [string]$Aapt2 = '',
    [int64]$MaxBytes = 5368709120,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$script:publishTempFiles = @()

function Fail($message) {
    Write-Host "FAIL: $message" -ForegroundColor Red
    exit 1
}

function Ok($message) {
    Write-Host "OK:   $message" -ForegroundColor Green
}

function New-TempPath([string]$suffix) {
    $name = 'car-browser-r2-' + [Guid]::NewGuid().ToString('N') + $suffix
    $path = Join-Path ([System.IO.Path]::GetTempPath()) $name
    $script:publishTempFiles += $path
    return $path
}

function Get-Sha256Hex([string]$path) {
    $algorithm = [System.Security.Cryptography.SHA256]::Create()
    $stream = [System.IO.File]::OpenRead($path)
    try {
        $bytes = $algorithm.ComputeHash($stream)
    } finally {
        $stream.Dispose()
        $algorithm.Dispose()
    }
    return (-join ($bytes | ForEach-Object { $_.ToString('x2') }))
}

function Resolve-Aapt2() {
    if ($Aapt2) {
        if (-not (Test-Path -LiteralPath $Aapt2)) {
            Fail "aapt2 not found: $Aapt2"
        }
        return (Resolve-Path -LiteralPath $Aapt2).Path
    }

    $sdk = $env:ANDROID_HOME
    if (-not $sdk -or -not (Test-Path -LiteralPath $sdk)) {
        if ($env:LOCALAPPDATA) {
            $sdk = Join-Path $env:LOCALAPPDATA 'Android\Sdk'
        } else {
            $sdk = ''
        }
    }
    if ($sdk) {
        $candidate = Join-Path $sdk 'build-tools\35.0.0\aapt2.exe'
        if (Test-Path -LiteralPath $candidate) {
            return $candidate
        }
    }

    $command = Get-Command aapt2.exe -ErrorAction SilentlyContinue
    if ($command) {
        return $command.Source
    }
    Fail 'aapt2 is missing; set ANDROID_HOME or pass -Aapt2'
}

function Get-ApkIdentity([string]$path, [string]$aapt) {
    $errorFile = New-TempPath '.aapt2.err'
    $output = & $aapt dump badging $path 2>$errorFile | Out-String
    $exitCode = $LASTEXITCODE
    if (Test-Path -LiteralPath $errorFile) {
        $errorRaw = Get-Content -LiteralPath $errorFile -Raw -Encoding UTF8
        if ($null -eq $errorRaw) { $errorText = '' } else { $errorText = $errorRaw.Trim() }
    } else { $errorText = '' }
    if ($exitCode -ne 0) {
        Fail "aapt2 could not read the APK (exit $exitCode): $errorText"
    }

    $match = [regex]::Match($output,
        "package:\s+name='([^']+)'\s+versionCode='(\d+)'\s+versionName='([^']*)'")
    if (-not $match.Success) {
        Fail 'aapt2 output has no package/version identity'
    }
    return [pscustomobject]@{
        Package = $match.Groups[1].Value
        VersionCode = [int]$match.Groups[2].Value
        Version = $match.Groups[3].Value
    }
}

function Invoke-CurlFile([string]$url, [string]$destination, [string[]]$headers, [int]$maxSeconds = 300) {
    $errorFile = New-TempPath '.curl.err'
    $curlArgs = @('-sS', '--fail', '--location', '--max-time', "$maxSeconds")
    foreach ($header in $headers) {
        $curlArgs += @('-H', $header)
    }
    $curlArgs += @('--output', $destination, $url)
    & curl.exe @curlArgs 2>$errorFile | Out-Null
    $exitCode = $LASTEXITCODE
    if (Test-Path -LiteralPath $errorFile) {
        $errorRaw = Get-Content -LiteralPath $errorFile -Raw -Encoding UTF8
        if ($null -eq $errorRaw) { $errorText = '' } else { $errorText = $errorRaw.Trim() }
    } else { $errorText = '' }
    if ($exitCode -ne 0) {
        Fail "download failed for $url (curl exit $exitCode): $errorText"
    }
}

function UploadFile([string]$key, [string]$path, [string]$contentType) {
    $url = "$BaseUrl/$key"
    $errorFile = New-TempPath '.upload.err'
    $curlArgs = @(
        '-sS', '--fail', '--max-time', '300', '-X', 'PUT',
        '-H', "X-Upload-Token: $token",
        '-H', "Content-Type: $contentType",
        '--data-binary', "@$path",
        '-w', "`n%{http_code}",
        $url
    )
    $output = & curl.exe @curlArgs 2>$errorFile | Out-String
    $exitCode = $LASTEXITCODE
    if (Test-Path -LiteralPath $errorFile) {
        $errorRaw = Get-Content -LiteralPath $errorFile -Raw -Encoding UTF8
        if ($null -eq $errorRaw) { $errorText = '' } else { $errorText = $errorRaw.Trim() }
    } else { $errorText = '' }
    $statusLines = ([string]$output).Trim() -split "`r?`n"
    $status = ([string]($statusLines | Select-Object -Last 1)).Trim()
    if ($exitCode -ne 0 -or $status -ne '200') {
        Fail "upload failed for $key (curl exit $exitCode, HTTP $status): $errorText"
    }
    Ok "uploaded $key"
}

function Read-ManifestObject([string]$url, [string]$label) {
    $path = New-TempPath '.json'
    Invoke-CurlFile -url $url -destination $path -headers @() -maxSeconds 60
    try {
        return (Get-Content -LiteralPath $path -Raw -Encoding UTF8 | ConvertFrom-Json)
    } catch {
        Fail "$label is not valid JSON: $($_.Exception.Message)"
    }
}

function Assert-ManifestObject($object, [string]$label, [string]$version,
        [int]$versionCode, [string]$apkKey, [int64]$size, [string]$sha) {
    if ([string]$object.version -ne $version -or
        [int]$object.versionCode -ne $versionCode -or
        [string]$object.apk -ne $apkKey -or
        [int64]$object.size -ne $size -or
        ([string]$object.sha256).ToLowerInvariant() -ne $sha) {
        Fail "readback mismatch in $label"
    }
    if ([string]::IsNullOrWhiteSpace([string]$object.notes)) {
        Fail "readback notes are empty in $label"
    }
    Ok "readback $label"
}

$BaseUrl = $BaseUrl.TrimEnd('/')
if (-not $Project -or $Project -notmatch '^[A-Za-z0-9][A-Za-z0-9._-]*$') {
    Fail 'Project contains unsupported characters'
}
if (-not $Version -or $Version -notmatch '^[0-9]+(?:\.[0-9]+){0,3}$') {
    Fail "invalid Version: $Version"
}
if ($VersionCode -le 0) {
    Fail 'VersionCode must be positive'
}
if ([string]::IsNullOrWhiteSpace($Notes)) {
    Fail 'Notes must not be empty'
}
if (-not (Test-Path -LiteralPath $Apk)) {
    Fail "APK not found: $Apk"
}
$apkItem = Get-Item -LiteralPath $Apk
if ($apkItem.PSIsContainer -or $apkItem.Extension.ToLowerInvariant() -ne '.apk') {
    Fail "Apk must be an .apk file: $Apk"
}
if ($apkItem.Length -le 0) {
    Fail 'APK is empty'
}
$expectedFileName = "car-browser-$Version.apk"
if ($apkItem.Name -ne $expectedFileName) {
    Fail "APK filename must be $expectedFileName, got $($apkItem.Name)"
}

$root = Split-Path -Parent $PSScriptRoot
$manifestPath = Join-Path $root 'AndroidManifest.xml'
if (-not (Test-Path -LiteralPath $manifestPath)) {
    Fail "AndroidManifest.xml not found: $manifestPath"
}
$manifestText = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8
$packageMatch = [regex]::Match($manifestText, 'package="([^"]+)"')
$manifestVersionMatch = [regex]::Match($manifestText, 'android:versionName="([^"]+)"')
$manifestCodeMatch = [regex]::Match($manifestText, 'android:versionCode="(\d+)"')
if (-not $packageMatch.Success -or -not $manifestVersionMatch.Success -or -not $manifestCodeMatch.Success) {
    Fail 'AndroidManifest.xml lacks package/versionName/versionCode'
}
$sourcePackage = $packageMatch.Groups[1].Value
$sourceVersion = $manifestVersionMatch.Groups[1].Value
$sourceCode = [int]$manifestCodeMatch.Groups[1].Value
if ($Version -ne $sourceVersion -or $VersionCode -ne $sourceCode) {
    Fail "arguments do not match AndroidManifest.xml: source=$sourceVersion/$sourceCode args=$Version/$VersionCode"
}

$aapt2Path = Resolve-Aapt2
$apkIdentity = Get-ApkIdentity -path $apkItem.FullName -aapt $aapt2Path
if ($apkIdentity.Package -ne $sourcePackage -or $apkIdentity.Version -ne $sourceVersion -or $apkIdentity.VersionCode -ne $sourceCode) {
    Fail "embedded APK identity does not match: $($apkIdentity.Package) $($apkIdentity.Version)/$($apkIdentity.VersionCode)"
}

$sha = Get-Sha256Hex $apkItem.FullName
$size = $apkItem.Length
$apkKey = "$Project/$($apkItem.Name)"
$manifest = [ordered]@{
    version = $Version
    versionCode = $VersionCode
    apk = $apkKey
    size = $size
    sha256 = $sha
    publishedAt = (Get-Date).ToUniversalTime().ToString('yyyy-MM-ddTHH:mm:ssZ')
    notes = $Notes.Trim()
}
$manifestJson = ($manifest | ConvertTo-Json -Depth 4)

Write-Host "project : $Project"
Write-Host "version : $Version (code $VersionCode)"
Write-Host "apk     : $apkKey  $size bytes"
Write-Host "sha256  : $sha"
Write-Host "base    : $BaseUrl"
Write-Host "identity: $sourcePackage / $($apkIdentity.Version) ($($apkIdentity.VersionCode))"

if ($DryRun) {
    Write-Host '--- latest.json (dry run) ---'
    Write-Host $manifestJson
    exit 0
}

if (-not $TokenFile) {
    $authName = ([char]0x8BA4).ToString() + ([char]0x8BC1).ToString()
    $TokenFile = Join-Path ([Environment]::GetFolderPath('Desktop')) (Join-Path $authName 'r2-upload-token.txt')
}
if (-not (Test-Path -LiteralPath $TokenFile)) {
    Fail "upload token missing: $TokenFile"
}
$tokenRaw = Get-Content -LiteralPath $TokenFile -Raw -Encoding UTF8
if ($null -eq $tokenRaw) { $token = '' } else { $token = $tokenRaw.Trim() }
if (-not $token) {
    Fail "upload token is empty: $TokenFile"
}

try {
    $usagePath = New-TempPath '.usage.json'
    Invoke-CurlFile -url "$BaseUrl/_ls" -destination $usagePath -headers @("X-Upload-Token: $token") -maxSeconds 60
    try {
        $usage = Get-Content -LiteralPath $usagePath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        Fail "usage query returned invalid JSON: $($_.Exception.Message)"
    }
    if ($null -eq $usage.objects) {
        Fail 'usage query has no objects list'
    }
    $used = [int64]0
    foreach ($object in $usage.objects) {
        $used += [int64]$object.size
    }
    $after = $used + $size
    $limitMb = [math]::Round($MaxBytes / 1MB, 0)
    $usedMb = [math]::Round($used / 1MB, 2)
    $afterMb = [math]::Round($after / 1MB, 2)
    $percent = [math]::Round(100.0 * $after / $MaxBytes, 1)
    Write-Host "storage : used $usedMb MB, after upload $afterMb MB / $limitMb MB ($percent%)"
    if ($usage.truncated) {
        Write-Host 'warning : object list was truncated; usage is a lower bound' -ForegroundColor Yellow
    }
    if ($after -gt $MaxBytes) {
        Fail "quota guard: $afterMb MB > $limitMb MB; nothing was uploaded"
    }

    $manifestPathTemp = New-TempPath '.latest.json'
    [System.IO.File]::WriteAllText($manifestPathTemp, $manifestJson,
        (New-Object System.Text.UTF8Encoding($false)))
    UploadFile -key $apkKey -path $apkItem.FullName -contentType 'application/vnd.android.package-archive'
    UploadFile -key "$Project/latest.json" -path $manifestPathTemp -contentType 'application/json; charset=utf-8'
    UploadFile -key "$Project/history/$Version.json" -path $manifestPathTemp -contentType 'application/json; charset=utf-8'

    $latest = Read-ManifestObject -url "$BaseUrl/$Project/latest.json" -label 'latest.json'
    $history = Read-ManifestObject -url "$BaseUrl/$Project/history/$Version.json" -label "history/$Version.json"
    Assert-ManifestObject $latest 'latest.json' $Version $VersionCode $apkKey $size $sha
    Assert-ManifestObject $history "history/$Version.json" $Version $VersionCode $apkKey $size $sha

    $remoteApk = New-TempPath '.apk'
    Invoke-CurlFile -url "$BaseUrl/$apkKey" -destination $remoteApk -headers @() -maxSeconds 300
    $remoteItem = Get-Item -LiteralPath $remoteApk
    $remoteSha = Get-Sha256Hex $remoteApk
    if ($remoteItem.Length -ne $size -or $remoteSha -ne $sha) {
        Fail "full APK readback differs: remote=$($remoteItem.Length)/$remoteSha local=$size/$sha"
    }
    Ok "readback full APK $($remoteItem.Length) bytes / $remoteSha"
} finally {
    foreach ($temp in $script:publishTempFiles) {
        if (Test-Path -LiteralPath $temp) {
            Remove-Item -LiteralPath $temp -Force -ErrorAction SilentlyContinue
        }
    }
    $script:publishTempFiles = @()
}

Write-Host ''
Write-Host "published: $BaseUrl/$Project/latest.json"