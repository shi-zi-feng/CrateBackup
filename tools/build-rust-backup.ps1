param([string]$OutputDir = "$PSScriptRoot/../app/build/generated/rustJniLibs/arm64-v8a")

$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force $OutputDir | Out-Null

# TODO: replace with the real cargo ndk build once the .wxbak pack/verify
# engine lands in native/rust-phone-backup.
# Expected: cargo ndk --target aarch64-linux-android build --release
#   -> copy libphone_backup.so + phone_backup_worker into $OutputDir
Write-Host "Rust build step is a placeholder until the .wxbak engine lands."
Write-Host "Target dir: $OutputDir"
