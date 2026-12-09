param(
    [string]$JdkPath = 'C:/tools/jdk-21',
    [string]$SdkPath = 'C:/tools/android-sdk',
    [switch]$Offline,
    [switch]$SkipPackaging
)

$ErrorActionPreference = 'Stop'

# JDK 17+ / SDK 36 check, same discipline as WeChatBackup's build.ps1.
if (-not (Test-Path "$JdkPath/bin/java.exe")) { throw "JDK not found at $JdkPath" }
if (-not (Test-Path "$SdkPath/platforms/android-36")) { throw "Android SDK 36 not found at $SdkPath" }
$env:JAVA_HOME = $JdkPath
$env:ANDROID_HOME = $SdkPath

# 1. Rust engine (ARM64) -> app/build/generated/rustJniLibs
& powershell.exe -NoProfile -ExecutionPolicy Bypass -File "$PSScriptRoot/tools/build-rust-backup.ps1" `
    -OutputDir "$PSScriptRoot/app/build/generated/rustJniLibs/arm64-v8a"

# 2. JVM unit tests + Lint + Release/R8
$gradleArgs = @('assembleRelease', 'testDebugUnitTest', 'lintRelease')
if ($Offline) { $gradleArgs += '--offline' }
& "$PSScriptRoot/gradlew.bat" @gradleArgs

if (-not $SkipPackaging) {
    New-Item -ItemType Directory -Force "$PSScriptRoot/artifacts" | Out-Null
    Copy-Item "$PSScriptRoot/app/build/outputs/apk/release/app-release.apk" `
        "$PSScriptRoot/artifacts/PhoneBackup_0.1.0_R8.apk" -Force
    Write-Host "Done: artifacts/PhoneBackup_0.1.0_R8.apk"
}
