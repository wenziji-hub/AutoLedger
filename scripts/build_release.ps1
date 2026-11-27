param(
    [Parameter(Mandatory = $true)][int]$VersionCode,
    [Parameter(Mandatory = $true)][string]$VersionName,
    [string]$GitHubRepo = "wenziji-hub/AutoLedger",
    [string]$Changelog = "性能优化与支付解析规则更新"
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Push-Location $root

try {
    $env:ANDROID_HOME = 'D:\tools\android-sdk'
    $env:ANDROID_SDK_ROOT = 'D:\tools\android-sdk'
    $env:JAVA_HOME = 'D:\tools\JDK'

    Write-Host "Running unit tests & building signed Release APK v$VersionName (Build $VersionCode)..."
    & gradle :core-engine:test :app:assembleRelease "-PversionCode=$VersionCode" "-PversionName=$VersionName" --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed" }

    $tag = if ($VersionName.StartsWith("v")) { $VersionName } else { "v$VersionName" }
    $cleanName = $VersionName.TrimStart("v")
    $releaseDir = Join-Path $root "release-dist\$tag"
    New-Item -ItemType Directory -Force -Path $releaseDir | Out-Null

    $apkFileName = "AutoLedger-$tag-release.apk"
    $apkDest = Join-Path $releaseDir $apkFileName
    Copy-Item -Path (Join-Path $root "app\build\outputs\apk\release\app-release.apk") -Destination $apkDest -Force

    $sha = (Get-FileHash -Path $apkDest -Algorithm SHA256).Hash.ToLower()
    $size = (Get-Item $apkDest).Length
    $apkUrl = if ($GitHubRepo) {
        "https://github.com/$GitHubRepo/releases/download/$tag/$apkFileName"
    } else {
        ""
    }

    $manifest = [ordered]@{
        versionCode  = $VersionCode
        versionName  = $cleanName
        tagName      = $tag
        apkFileName  = $apkFileName
        apkUrl       = $apkUrl
        apkSizeBytes = $size
        sha256       = $sha
        changelog    = $Changelog
        publishedAt  = (Get-Date).ToUniversalTime().ToString("yyyy-MM-ddTHH:mm:ssZ")
    } | ConvertTo-Json -Depth 4

    $manifestPath = Join-Path $releaseDir "version.json"
    Set-Content -Path $manifestPath -Value $manifest -Encoding UTF8

    Write-Host ""
    Write-Host "Release ready! Upload BOTH files below to GitHub Release ($tag):"
    Write-Host "  1. $apkDest"
    Write-Host "  2. $manifestPath"
    Write-Host "  SHA-256: $sha"
} finally {
    Pop-Location
}
