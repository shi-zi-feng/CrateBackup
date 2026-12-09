# PhoneBackup

Android 手机数据备份 App：**Android / 直接 Root / 先本地存储**。

复用 WeChatBackup 的思路：Kotlin + Rust、`.wxbak` 归档、校验、回滚点、密码加密。不依赖云账号，默认只存本地。

## 决定（2026-12-09）

- 平台：只做 Android
- 模式：直接上 Root，Root 检测在 `root/RootChecker.kt`
- 存储：先本地，`storage/LocalStorage.kt`；WebDAV / NAS 后面在同一个 `BackupStorage` 接口后加

## 备份范围

- 无 Root：照片 / 视频、联系人、短信、通话记录、日历、文件
- Root：应用数据、微信数据（WCDB）、已安装应用 APK
- 见 `backup/BackupScope.kt`

## 方案

完整方案在 `docs/PLAN.md`，架构在 `docs/ARCHITECTURE.md`。分阶段：MVP 先做照片、联系人、短信、通话记录、日历、文件 + 本地备份还原；V1 加增量、定时、WebDAV；V2 再做 Root 应用数据、微信、APK。

## 结构

```
app/                          Android / Kotlin，单模块 :app
  src/main/java/.../root/      Root 检测、su 执行
  src/main/java/.../backup/    备份范围、备份引擎接口、清单
  src/main/java/.../storage/   本地存储（先本地）
  src/main/res/                strings / themes
native/rust-phone-backup/     Rust 归档引擎：分块、压缩、加密、校验
tools/                        Rust 构建脚本
docs/                         方案 PLAN.md、架构 ARCHITECTURE.md
build.ps1                     Windows 构建入口（JDK/SDK 检查 + Rust + Gradle）
```

## 关键设置

- 版本 0.1.0 / code 1，`applicationId`：`com.wechatpro.phonebackup`
- minSdk 26，compile/target SDK 36，ARM64 only，AGP 9.2.1，Java/Kotlin 17
- Release 开 R8 + 资源压缩；**正式发版必须用正式 keystore，不能用 debug 签名**（`app/build.gradle.kts` 里已标 TODO）

## 构建要求

JDK 21、Android SDK 36、Android NDK、Rust/Cargo + `aarch64-linux-android` 目标。

```powershell
./build.ps1 -JdkPath 'C:/tools/jdk-21' -SdkPath 'C:/tools/android-sdk'
```

## 还没做的（诚实说明）

- Rust 的 pack / verify / restore、JNI 接线还没实现，`BackupEngine` 目前会明确报未实现，不会假装备份成功。
- 微信还原、应用数据还原的回滚点、定时备份（WorkManager）还没接。
- 没有 LICENSE，公开前要先补；也不要把真实数据、密钥、keystore 放进仓库。
- 注意：这台机器上的 Rust 工具链之前安装被打断，`cargo test` 目前跑不起来（toolchain 不完整），需要在你的 Windows 开发机上按 WeChatBackup 那套装好 JDK 21 / SDK 36 / NDK / Rust 再构建；骨架本身不依赖这台机器的工具链。

## 下一步

1. Rust 实现 `.wxbak` 的 pack + verify
2. 接 JNI，跑通一次照片备份 + 校验
3. 再做微信 / 应用数据还原 + 回滚点
