<#
.SYNOPSIS
    使用 . .\setup-build-env.ps1 在当前 PowerShell 会话中启用项目内的 Windows x64 构建工具链。
.DESCRIPTION
    设置当前进程的环境变量并以 UTF-8 更新 local.properties。找不到必需的工具时终止配置。
#>
$ErrorActionPreference = 'Stop'

$projectRoot = $PSScriptRoot
$toolchainRoot = Join-Path $projectRoot '.toolchain'
$sdkRoot = Join-Path $projectRoot '.android-sdk'
$androidUserDir = Join-Path $projectRoot '.android-user'
$cargoHome = Join-Path $projectRoot '.cargo-home'
$rustupHome = Join-Path $projectRoot '.rustup-home'
$gradleHome = Join-Path $projectRoot '.gradle-cache'

$javaExecutable = Get-ChildItem -Path (Join-Path $toolchainRoot 'jdk') -Filter 'java.exe' -Recurse -File -ErrorAction SilentlyContinue |
    Select-Object -First 1
if ($null -eq $javaExecutable) {
    throw "项目内未找到 Java，请先将 JDK 安装到 $toolchainRoot。"
}

$ndkRoot = Join-Path $sdkRoot 'ndk'
$ndk = Get-ChildItem -Path $ndkRoot -Directory -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe') } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if ($null -eq $ndk) {
    throw "项目内未找到 Android NDK，请先通过 sdkmanager 安装 NDK。"
}

$jdkRoot = $javaExecutable.Directory.Parent.FullName
$ndkBin = Join-Path $ndk.FullName 'toolchains\llvm\prebuilt\windows-x86_64\bin'
$cargoBin = Join-Path $cargoHome 'bin'
$cmdlineToolsBin = Join-Path $sdkRoot 'cmdline-tools\latest\bin'
$platformToolsBin = Join-Path $sdkRoot 'platform-tools'
$ndkClang = Join-Path $ndkBin 'clang.exe'

# Rust 的主机测试和 Android 构建脚本都需要 Windows 主机链接工具。
$msvcRoot = Join-Path $toolchainRoot 'vs-build-tools'
$msvcVersion = Get-ChildItem (Join-Path $msvcRoot 'VC\Tools\MSVC') -Directory -ErrorAction SilentlyContinue |
    Where-Object { Test-Path (Join-Path $_.FullName 'bin\Hostx64\x64\link.exe') } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if ($null -eq $msvcVersion) {
    throw "项目内未找到 MSVC 工具链，请先安装到 $msvcRoot。"
}
$msvcBin = Join-Path $msvcVersion.FullName 'bin\Hostx64\x64'
$windowsSdkRoot = Join-Path $msvcRoot 'Windows Kits\10'
# 头文件、库和工具使用同一 SDK 版本，跳过下载或解压中断留下的不完整版本。
$windowsSdkVersion = Get-ChildItem (Join-Path $windowsSdkRoot 'Include') -Directory -ErrorAction SilentlyContinue |
    Where-Object {
        (Test-Path (Join-Path $_.FullName 'ucrt\stdio.h')) -and
        (Test-Path (Join-Path $_.FullName 'um\Windows.h')) -and
        (Test-Path (Join-Path $windowsSdkRoot "Lib\$($_.Name)\um\x64\kernel32.lib")) -and
        (Test-Path (Join-Path $windowsSdkRoot "Lib\$($_.Name)\ucrt\x64\ucrt.lib")) -and
        (Test-Path (Join-Path $windowsSdkRoot "bin\$($_.Name)\x64\rc.exe"))
    } |
    Sort-Object { [version]$_.Name } -Descending |
    Select-Object -First 1
if ($null -eq $windowsSdkVersion) {
    throw "项目内未找到完整的 Windows SDK，请将 Include、Lib 和 bin 安装到 $windowsSdkRoot。"
}
$windowsSdkLib = Join-Path $windowsSdkRoot "Lib\$($windowsSdkVersion.Name)"
$windowsSdkBin = Join-Path $windowsSdkRoot "bin\$($windowsSdkVersion.Name)\x64"

$env:JAVA_HOME = $jdkRoot
$env:ANDROID_HOME = $sdkRoot
$env:ANDROID_SDK_ROOT = $sdkRoot
$env:ANDROID_USER_HOME = $androidUserDir
$env:ANDROID_NDK_HOME = $ndk.FullName
$env:NDK_HOME = $ndk.FullName
$env:GRADLE_USER_HOME = $gradleHome
$env:CARGO_HOME = $cargoHome
$env:RUSTUP_HOME = $rustupHome
$env:RUSTUP_TOOLCHAIN = 'stable-x86_64-pc-windows-msvc'
$env:VCToolsInstallDir = "$($msvcVersion.FullName)\"
$env:INCLUDE = @(
    (Join-Path $msvcVersion.FullName 'include'),
    (Join-Path $windowsSdkVersion.FullName 'ucrt'),
    (Join-Path $windowsSdkVersion.FullName 'um'),
    (Join-Path $windowsSdkVersion.FullName 'shared')
) -join ';'
$env:LIB = @(
    (Join-Path $msvcVersion.FullName 'lib\x64'),
    (Join-Path $windowsSdkLib 'ucrt\x64'),
    (Join-Path $windowsSdkLib 'um\x64')
) -join ';'

$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER = $ndkClang
$env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER = $ndkClang
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER = $ndkClang
# NDK 30 没有 ARMv7 的 Clang 启动脚本，直接向 Clang 指定目标和最低 API 级别。
$env:CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS = '-C link-arg=--target=aarch64-linux-android31 -C link-arg=-Wl,-z,max-page-size=16384'
$env:CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS = '-C link-arg=--target=armv7a-linux-androideabi31'
$env:CARGO_TARGET_X86_64_LINUX_ANDROID_RUSTFLAGS = '-C link-arg=--target=x86_64-linux-android31 -C link-arg=-Wl,-z,max-page-size=16384'
$env:CC_aarch64_linux_android = $ndkClang
$env:CC_armv7_linux_androideabi = $ndkClang
$env:CC_x86_64_linux_android = $ndkClang
$env:CFLAGS_aarch64_linux_android = '--target=aarch64-linux-android31'
$env:CFLAGS_armv7_linux_androideabi = '--target=armv7a-linux-androideabi31'
$env:CFLAGS_x86_64_linux_android = '--target=x86_64-linux-android31'
$env:AR_aarch64_linux_android = Join-Path $ndkBin 'llvm-ar.exe'
$env:AR_armv7_linux_androideabi = Join-Path $ndkBin 'llvm-ar.exe'
$env:AR_x86_64_linux_android = Join-Path $ndkBin 'llvm-ar.exe'

$env:PATH = @(
    (Join-Path $jdkRoot 'bin'),
    $msvcBin,
    $windowsSdkBin,
    $cargoBin,
    $ndkBin,
    $cmdlineToolsBin,
    $platformToolsBin,
    $env:PATH
) -join ';'

$sdkPathForGradle = $sdkRoot.Replace('\', '/')
$localPropertiesPath = Join-Path $projectRoot 'local.properties'
$localProperties = if (Test-Path -LiteralPath $localPropertiesPath) {
    Get-Content -LiteralPath $localPropertiesPath -Encoding UTF8 | Where-Object { $_ -notmatch '^\s*sdk\.dir\s*[:=]' }
}
[IO.File]::WriteAllLines($localPropertiesPath, [string[]](@($localProperties | Where-Object { $null -ne $_ }) + "sdk.dir=$sdkPathForGradle"), [Text.UTF8Encoding]::new($false))

Write-Output "Java: $env:JAVA_HOME"
Write-Output "Android SDK: $env:ANDROID_HOME"
Write-Output "Android NDK: $env:ANDROID_NDK_HOME"
Write-Output "Gradle 缓存: $env:GRADLE_USER_HOME"
Write-Output "Rust 缓存: $env:CARGO_HOME"
Write-Output "Rust 主机工具链: $env:RUSTUP_TOOLCHAIN"
