[CmdletBinding()]
param(
    [string]$SigningDirectory = (Join-Path $env:LOCALAPPDATA 'Jingcai\android-signing'),
    [string]$SdkRoot = $env:ANDROID_HOME,
    [string]$JavaHome = $env:JAVA_HOME,
    [securestring]$SigningPassword,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$project = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
if ([string]::IsNullOrWhiteSpace($SdkRoot)) { $SdkRoot = $env:ANDROID_SDK_ROOT }
if ([string]::IsNullOrWhiteSpace($SdkRoot)) { throw 'Set ANDROID_HOME or pass -SdkRoot.' }
if ($JavaHome) { $env:JAVA_HOME = $JavaHome }
$signer = Join-Path $SdkRoot 'build-tools\35.0.0\apksigner.bat'
$key = Join-Path $SigningDirectory 'jingcai-android.p12'
$lineage = Join-Path $SigningDirectory 'android-signing-lineage.bin'
foreach ($dependency in @($key, $lineage, $signer)) {
    if (!(Test-Path -LiteralPath $dependency -PathType Leaf)) { throw "Missing required file: $dependency" }
}
if (!$SigningPassword) {
    $passwordFile = Join-Path $SigningDirectory 'password.dpapi'
    if (!(Test-Path -LiteralPath $passwordFile -PathType Leaf)) {
        throw 'Pass the existing release-key password as -SigningPassword.'
    }
    $SigningPassword = (Get-Content -LiteralPath $passwordFile -Raw).Trim() | ConvertTo-SecureString
}

$gradleArgs = @(':app:assembleRelease', ':app:lintRelease')
if ($Offline) { $gradleArgs += '--offline' }
Push-Location -LiteralPath $project
try {
    & .\gradlew.bat @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw 'Android release build failed.' }
} finally {
    Pop-Location
}

$buildOutput = Join-Path $project 'app\build\outputs\apk\release'
$metadata = Get-Content -LiteralPath (Join-Path $buildOutput 'output-metadata.json') -Raw | ConvertFrom-Json
$variant = @($metadata.elements)
if ($variant.Count -ne 1) { throw 'Expected a single universal release APK.' }
$apk = Join-Path $buildOutput $variant[0].outputFile
$out = Join-Path $project '发布'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$filename = "Jingcai-$($variant[0].versionName)-android.apk"
$release = Join-Path $out $filename
$candidate = Join-Path $out (".$filename.signed")
$signatureOptions = @(
    '--ks', $key, '--ks-key-alias', 'jingcai-android', '--ks-pass', 'env:JINGCAI_RELEASE_PASSWORD',
    '--lineage', $lineage, '--rotation-min-sdk-version', '28',
    '--v1-signing-enabled', 'false', '--v2-signing-enabled', 'false',
    '--v3-signing-enabled', 'true', '--v4-signing-enabled', 'false', '--out', $candidate
)
$env:JINGCAI_RELEASE_PASSWORD = [System.Net.NetworkCredential]::new('', $SigningPassword).Password
try {
    & $signer sign @signatureOptions $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK signing failed.' }
    & $signer verify --verbose $candidate
    if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
    Move-Item -LiteralPath $candidate -Destination $release -Force
} finally {
    Remove-Item Env:JINGCAI_RELEASE_PASSWORD -ErrorAction SilentlyContinue
}

$checksum = (Get-FileHash -LiteralPath $release -Algorithm SHA256).Hash.ToLowerInvariant()
"$checksum  $filename" | Set-Content -LiteralPath (Join-Path $out 'SHA256SUMS.txt') -Encoding ascii
Get-Item -LiteralPath $release
