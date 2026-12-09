# PhoneBackup

Android 手机数据备份 App：**Android / 直接 Root / 本地优先，可同步到 WebDAV 与 NAS**。

一句话：把整台手机的数据（照片、联系人、短信、通话记录、日历、文件，Root 下还有应用数据、微信数据、APK）打成一个可校验、可加密、可回滚的 `.wxbak` 归档，先存本地，需要时再同步一份到自己的 WebDAV 或 NAS，不依赖任何云账号。

复用 WeChatBackup 的思路：Kotlin + Rust、`.wxbak` 归档、校验、回滚点、密码加密。

## 一、项目做什么

备份范围（见 `app/.../backup/BackupScope.kt`，共 9 项）：

| 范围 | 要 Root 吗 | 说明 |
| --- | --- | --- |
| 照片 / 视频 | 否 | 系统媒体库 |
| 联系人 | 否 | 系统通讯录 |
| 短信 | 否 | 系统短信库 |
| 通话记录 | 否 | 系统通话记录 |
| 日历 | 否 | 系统日历 |
| 文件（本地目录） | 否 | 用户选定的本地目录 |
| 应用数据 | 是 | Root 下读应用私有目录 |
| 微信数据 | 是 | Root + WCDB 数据库 |
| 已安装应用 APK | 是 | 从系统提取已安装 APK |

核心能力：

- **备份**：选范围 → 快照/停目标应用（Root 范围）→ 复制到临时目录 → Rust 打包成 `.wxbak`（压缩 + 可选密码加密 + SHA-256）→ 校验通过才算可用。
- **校验**：随时对已有归档做完整校验，损坏的归档不允许恢复。
- **恢复**：恢复前先校验，恢复前先做回滚点（数据库与关键文件先备份一份），恢复要用户明确确认，恢复微信数据时会停掉/冻结微信。
- **存储**：本地优先；同一份 `.wxbak` 可以再同步到 WebDAV 或 NAS（见第三节）。
- **定时备份**：WorkManager 定时任务（待接入），只在充电 + Wi-Fi 时跑。

## 二、目标

1. 一台手机的数据能完整备份、完整恢复，恢复错了能回滚。
2. 备份文件本身可信：压缩、加密、校验三件套，坏了能发现，不会静默恢复坏数据。
3. 数据不出自己的手：默认只存本地；WebDAV / NAS 也是用户自己的服务器，不走第三方云。
4. 不假装成功：任何一步没做完都明确报错，绝不显示“备份成功”来骗人。
5. 四周内跑通 MVP：照片备份 + 本地校验 + WebDAV/NAS 同步，再接 Root 的微信/应用数据恢复。

## 三、怎么实现

### 架构

```
┌──────────────────────────────┐
│  Kotlin / Compose 界面        │  MainActivity、BackupUi（待完善）
├──────────────────────────────┤
│  Kotlin 业务层                │  BackupScope、BackupEngine、RootChecker
│                              │  LocalStorage、WebDavStorage、NasStorage
├──────────────────────────────┤
│  Rust 归档引擎 (.wxbak)       │  打包、压缩、加密、校验
│  libphone_backup.so / worker  │  JNI + 独立命令行 worker
└──────────────────────────────┘
```

- 界面只负责选范围、选存储位置、输密码、看进度；真正干活的在 Rust。
- 所有 `su` 调用都收在 `root/RootChecker.kt` 里，别处不直接调 `su`。

### `.wxbak` 归档格式（v1）

一个归档 = 清单 + 分块数据：

- 清单（manifest）：版本号、创建时间、备份范围、每个文件的路径、大小、SHA-256。
- 数据：文件分块存放，整包做 SHA-256 校验；压缩用 LZ4/Zstd，密码加密用 AES-GCM，密钥走 Android Keystore 密封缓存。
- 只归档本机已有的媒体，不重新下载；回滚点不覆盖全部媒体文件。

### 存储：本地 / WebDAV / NAS

三者共用一套思路：**本地先落盘、校验通过，再同步到远端**。远端永远只是副本，本地归档才是源头。

```kotlin
interface BackupStorage {           // 本地：LocalStorage，已实现
    fun backupDir(): File           // PhoneBackup/
    fun stagingDir(): File          // PhoneBackup/.staging/
    fun listArchives(): List<File>  // 列出本地 .wxbak
}

interface RemoteStorage {           // 远端：WebDavStorage、NasStorage，待接入
    fun upload(archive: File): Result<Unit>
    fun download(name: String, dest: File): Result<Unit>
    fun listArchives(): Result<List<String>>
    fun testConnection(): Result<Unit>
}
```

- **本地**（`storage/LocalStorage.kt`，已实现）：备份目录 `PhoneBackup/`，临时目录 `PhoneBackup/.staging/`，列出本地 `.wxbak` 按时间倒序。
- **WebDAV**（`storage/WebDavStorage.kt`，骨架）：OkHttp 实现，Basic 认证，PUT 上传、GET 下载、PROPFIND 列目录、MKCOL 建目录。配置：服务器地址、用户名、密码、基础路径。上传后用远端 HEAD/GET + 清单 SHA-256 再校验一次。
- **NAS**（`storage/NasStorage.kt`，骨架）：SMB 协议（jcifs-ng），配置：主机、共享名、用户名、密码、域；同样是上传/下载/列目录/测连通性。如果你的 NAS 本身开了 WebDAV，直接用 WebDAV 那条路更简单。
- 账号密码只存在本机（Android Keystore 密封），**绝不进仓库**，也别写进代码或配置文件里。

### Root

`root/RootChecker.kt`：先看 `/system/bin/su`、`/system/xbin/su`，再跑 `su -c id`，输出有 `uid=0` 才算有 Root。Root 范围备份前先快照/停目标应用，恢复时停掉/冻结微信。

## 四、实现方案（四周）

| 周 | 做什么 | 验收 |
| --- | --- | --- |
| 第 1 周 | Rust `.wxbak` 打包 + 校验；JNI 接线；照片备份跑通 | 能打出一个 `.wxbak`，校验通过，Kotlin 能调通 |
| 第 2 周 | 联系人/短信/通话记录/日历/文件备份；本地恢复 + 回滚点 | 无 Root 的 6 项都能备能恢复，恢复失败能回滚 |
| 第 3 周 | WebDAV / NAS 同步；定时备份（WorkManager） | 同步后远端文件校验一致；定时任务只在充电 + Wi-Fi 跑 |
| 第 4 周 | Root 应用数据、微信数据、APK；发布前检查 | 微信备份恢复走通；R8 包能装能跑；补 LICENSE、扫密钥 |

硬规则：

- 不伪造成功：没实现的功能明确报未实现。
- 先校验再恢复，恢复前先做回滚点。
- 不上传真实数据、密钥、keystore、APK、数据库到仓库。
- 发布前补 LICENSE，做一次完整密钥/历史扫描。

## 五、代码骨架

当前状态：**骨架，不是可用产品**。Kotlin 约 170 行，Rust 约 30 行。

```
app/                                   Android / Kotlin，单模块 :app
  src/main/AndroidManifest.xml         权限：媒体、联系人、短信、通话记录、日历、前台服务等
  src/main/java/com/wechatpro/phonebackup/
    MainActivity.kt                    入口：查 Root，列备份范围和存储目标
    backup/BackupScope.kt              9 个备份范围，带 needsRoot 标记
    backup/BackupEngine.kt             备份引擎接口 + 清单结构；实现类目前报未实现
    root/RootChecker.kt                Root 检测 + su 执行（所有 su 调用收在这里）
    storage/LocalStorage.kt            本地存储，已实现
    storage/StorageConfig.kt           WebDAV / NAS 配置结构
    storage/WebDavStorage.kt           WebDAV 同步，骨架（待接入 OkHttp）
    storage/NasStorage.kt              NAS（SMB）同步，骨架（待接入 jcifs-ng）
    ui/BackupUi.kt                     界面占位：范围勾选、存储选择、密码、进度、取消
  src/main/res/values/                 strings / themes
  build.gradle.kts                     依赖：Compose、WorkManager、WCDB、OkHttp、jcifs-ng
native/rust-phone-backup/              Rust 归档引擎
  Cargo.toml                           库名 phone_backup（cdylib + rlib），worker 二进制
  src/lib.rs                           目前只有 sha256_hex + 一个测试
  src/main.rs                          独立 worker 占位（pack/verify/restore 待实现）
tools/build-rust-backup.ps1            Rust 构建脚本占位
build.ps1                              Windows 构建入口（JDK/SDK 检查 + Rust + Gradle）
settings.gradle.kts / build.gradle.kts / gradle.properties
.gitignore
```

已实现的：Root 检测、备份范围定义、本地存储目录、SHA-256、界面入口。
还没实现的：Rust 打包/校验/恢复、JNI 接线、WebDAV/NAS 客户端、范围采集、恢复回滚、定时备份、完整备份界面。

## 六、关键设置

- 版本 0.1.0 / code 1，`applicationId`：`com.wechatpro.phonebackup`
- minSdk 26，compile/target SDK 36，ARM64 only，AGP 9.2.1，Java/Kotlin 17
- Release 开 R8 + 资源压缩；**正式发版必须用正式 keystore，不能用 debug 签名**（`app/build.gradle.kts` 里已标 TODO）
- 依赖：Compose、WorkManager、DocumentFile、腾讯 WCDB 1.1-19、OkHttp（WebDAV）、jcifs-ng（NAS/SMB）

## 七、构建

需要 JDK 21、Android SDK 36、Android NDK、Rust/Cargo + `aarch64-linux-android` 目标。

```powershell
./build.ps1 -JdkPath 'C:/tools/jdk-21' -SdkPath 'C:/tools/android-sdk'
```

注意：这台机器上的 Rust 工具链之前安装被打断，`cargo test` 目前跑不起来（toolchain 不完整），请在你的 Windows 开发机上按 WeChatBackup 那套装好 JDK 21 / SDK 36 / NDK / Rust 再构建。
