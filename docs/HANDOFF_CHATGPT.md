# PhoneBackup — 发给 ChatGPT 即可开始工作的完整交接文档

> 使用方法：把本文件全文复制发给 ChatGPT，并把 `phone-backup/` 项目骨架整个文件夹（或压缩包）一起发给它。
> 然后说第一句话：“按本文档 Phase 1 开始，先实现 Rust 的 `.wxbak` pack + verify，跑通测试后再继续。”
> 不要只发一半，不要省略“硬性规则”和“验收标准”这两节。

---

## 1. 项目一句话

做一个 **Android 手机数据备份 App**，名字 **PhoneBackup**，本地优先、不依赖云账号，核心卖点是**可验证、可回滚、加密**，不是简单复制文件。

## 2. 已锁定的决定（不要再问，直接按这个做）

| 决定 | 内容 |
|---|---|
| 平台 | 只做 Android，不做 iOS |
| 模式 | 直接上 Root，Magisk / KernelSU，启动时检测 `su` |
| 存储 | 先本地，`BackupStorage` 接口后面再加 WebDAV / NAS |
| 语言 | Kotlin + Jetpack Compose + Rust |
| 包名 | `com.wechatpro.phonebackup` |
| 版本 | 0.1.0 / versionCode 1 |
| SDK | minSdk 26，compileSdk 36，targetSdk 36，ARM64 only（`arm64-v8a`） |
| 构建 | AGP 9.2.1，Java/Kotlin 17，JDK 21，Android SDK 36，Android NDK，Rust/Cargo + `aarch64-linux-android` target |
| 归档格式 | `.wxbak`，复用 WeChatBackup 的思路（见第 6 节） |
| 仓库 | 私有，暂不公开；没有 LICENSE，公开前再补 |

## 3. 背景与可复用的经验

开发者已有项目 **WeChatBackup**（私有，`shi-zi-feng/WeChatBackup`，Rust 为主）：

- 独立的微信数据备份与还原 Android App：Root、WCDB、Rust `.wxbak` 归档、校验与数据库回滚
- 设置：1.0.0 / code 1，`applicationId` `com.wechatpro.backup`，内部 Kotlin 命名空间 `com.wechatpro.module`，单模块 `:app`，minSdk 26，SDK 36，AGP 9.2.1，Java/Kotlin 17，ARM64 only
- 依赖：`com.tencent.wcdb:wcdb-android:1.1-19`、`androidx.documentfile:documentfile:1.1.0`
- 原生：`native/rust-wx-backup/`，包 `rust-wx-backup` 1.0.0，库 `wxhelper_backup`（`cdylib` + `rlib`），二进制 `wx_backup_worker`
- 构建：Windows 入口 `build.ps1`，检查 JDK 17+ 和 SDK 36，跑 Rust、单元测试、Lint、Release/R8，产物 `artifacts/WeChatBackup_1.0.0_R8.apk`
- 经验教训：Release 开了 R8 但用的是 debug/test 签名，正式发版必须换正式 keystore；回滚点不覆盖全部媒体文件；还原必须先停微信、显式确认。

PhoneBackup 不是把 WeChatBackup 改个名，而是把它的**归档引擎、校验、回滚思路**扩展到通用手机数据备份。微信备份是其中一个 Root 范围，不是全部。

## 4. 现有骨架（已完成，基于此继续，不要推倒重来）

位置：`phone-backup/`，共 22 个文件，结构如下：

```
phone-backup/
settings.gradle.kts rootProject.name = "PhoneBackup"，include(":app")
build.gradle.kts AGP 9.2.1 + Kotlin 2.2.0（apply false）
gradle.properties jvmargs -Xmx2048m，parallel，kotlin in-process
.gitignore 排除.gradle/、build/、local.properties、*.apk、*.jks、*.keystore、*.pem、.env、artifacts/
build.ps1 Windows 构建入口：检查 JDK/SDK -> Rust -> Gradle assembleRelease/test/lint -> artifacts/
README.md 项目说明 + 还没做的清单
docs/PLAN.md 方案（分阶段、数据范围、架构、安全、测试、风险、里程碑）
docs/ARCHITECTURE.md 架构与数据流
docs/HANDOFF_CHATGPT.md 本文件
app/build.gradle.kts namespace com.wechatpro.phonebackup，见第 5 节
app/proguard-rules.pro keep backup/root 包
app/src/main/AndroidManifest.xml
app/src/main/res/values/strings.xml、themes.xml
app/src/main/java/com/wechatpro/phonebackup/
MainActivity.kt 占位界面：显示 Root 状态 + 备份范围列表
root/RootChecker.kt Root 检测 + RootShell.run("su", "-c", cmd)
backup/BackupScope.kt 备份范围枚举（见第 5 节）
backup/BackupEngine.kt BackupEngine 接口 + BackupManifest + LocalBackupEngine（未实现，见第 5 节）
storage/LocalStorage.kt BackupStorage 接口 + 本地实现
ui/BackupUi.kt 占位，待实现 Compose 界面
native/rust-phone-backup/
Cargo.toml 包 rust-phone-backup 0.1.0，lib phone_backup（cdylib+rlib），bin phone_backup_worker
src/lib.rs 只有 sha256_hex + 一个测试，占位
src/main.rs worker 占位，pack/verify/restore 未实现
tools/build-rust-backup.ps1 Rust 构建脚本占位（待填 cargo ndk 命令）
```

**诚实状态（不要假装已完成）：**

- Rust 的 pack / verify / restore、JNI / worker 接线**还没实现**，`LocalBackupEngine` 目前明确返回 `NotImplementedError`，不会假装备份成功。
- 微信还原、应用数据还原的回滚点、定时备份（WorkManager）还没接。
- 没有 LICENSE，没有正式 keystore，没有图标，没有 Gradle Wrapper（需用你本地已有的 Gradle 或自行生成 wrapper）。

## 5. 技术栈与关键设置（精确值，照抄）

### 5.1 Gradle（`app/build.gradle.kts` 已有，按此为准）

- `namespace = "com.wechatpro.phonebackup"`，`compileSdk = 36`
- `applicationId = "com.wechatpro.phonebackup"`，`minSdk = 26`，`targetSdk = 36`，`versionCode = 1`，`versionName = "0.1.0"`，`ndk.abiFilters += "arm64-v8a"`
- `buildFeatures { buildConfig = true; compose = true}`，`kotlinCompilerExtensionVersion = "1.5.15"`
- Release：`isMinifyEnabled = true`，`isShrinkResources = true`，`proguard-android-optimize.txt` + `proguard-rules.pro`，**当前 `signingConfig = signingConfigs["debug"]` 仅用于开发，正式发版必须换正式 keystore（TODO 已标注）**
- `compileOptions` Java 17，Kotlin `jvmTarget = JVM_17`
- `packaging.jniLibs`：`useLegacyPackaging = false`，保留 `libphone_backup.so` / `libphone_backup_worker.so` 的调试符号，排除 `armeabi` / `armeabi-v7a` / `x86` / `x86_64`
- `lint { abortOnError = true; checkReleaseBuilds = false}`
- `sourceSets["main"].jniLibs.srcDir(build/generated/rustJniLibs)`
- Rust 构建任务 `buildRustBackup`（Exec，调 `tools/build-rust-backup.ps1`），挂在 `merge*NativeLibs` / `merge*JniLibFolders` 之前

### 5.2 依赖（`app/build.gradle.kts` 已有）

```
androidx.core:core-ktx:1.13.1
androidx.activity:activity-compose:1.9.3
androidx.compose:compose-bom:2024.09.00（ui、material3）
androidx.work:work-runtime-ktx:2.10.0
androidx.documentfile:documentfile:1.1.0
com.tencent.wcdb:wcdb-android:1.1-19
test: junit:junit:4.13.2、org.json:json:20260814
```

新增依赖前先说明理由，不要随意加库。网络库、图片库一律不加（MVP 不需要）。

### 5.3 备份范围（`backup/BackupScope.kt` 已有）

```kotlin
enum class BackupScope(val label: String, val needsRoot: Boolean) {
PHOTOS("照片 / 视频", false),
CONTACTS("联系人", false),
SMS("短信", false),
CALL_LOG("通话记录", false),
CALENDAR("日历", false),
FILES("文件（本地目录）", false),
APP_DATA("应用数据（Root）", true),
WECHAT("微信数据（Root + WCDB）", true),
APK("已安装应用 APK", true);
}
```

## 6. 备份格式 `.wxbak` v1（规范，Rust 和 Kotlin 都按这个实现）

### 6.1 文件结构

一个备份包就是一个 `.wxbak` 文件（先做单文件，后续再考虑分卷）：

```
[header: 16 字节] magic "WXBAK1" + 版本 u32 + manifest 长度 u32（小端）+ 预留
[manifest: UTF-8 JSON，长度见 header]
[data: 按 manifest.files 顺序排列的数据块，每块 = 原始字节或压缩后字节]
[trailer: 32 字节，整个文件（不含 trailer）的 SHA-256]
```

- 扩展名固定 `.wxbak`，文件名格式：`PhoneBackup_<yyyyMMdd_HHmmss>_<范围缩写>.wxbak`，例如 `PhoneBackup_20261209_120000_photos-contacts.wxbak`
- 校验失败的包**不入库**，不显示在备份列表里，不可还原。

### 6.2 Manifest JSON（示例，字段名固定）

```json
{
"formatVersion": 1,
"appVersion": "0.1.0",
"createdAtEpochMs": 1765243200000,
"deviceModel": "Xiaomi 15",
"androidSdk": 36,
"scopes": ["PHOTOS", "CONTACTS"],
"encrypted": false,
"compression": "none",
"files": [
{
"id": "photos/IMG_0001.jpg",
"sourcePath": "/storage/emulated/0/DCIM/Camera/IMG_0001.jpg",
"size": 3145728,
"sha256": "dcc5373969afbd120792f312dc06226cb6c5aea2df7e24401fcf5c9bbfdb7567",
"offset": 0,
"storedSize": 3145728,
"modifiedAtEpochMs": 1765200000000
}
]
}
```

- `compression`：MVP 只做 `"none"`，V1 再加 `"lz4"`（优先速度）或 `"zstd"`（优先体积），不要在 MVP 里同时做两种。
- `encrypted`：MVP 先做**可选密码加密**，`true` 时整个 data 区用密码加密（见 6.3），`false` 时明文。不要做“半加密”。
- 每个文件必须有 SHA-256，打包时算、校验时重算、还原后重算，三次都要对上。

### 6.3 加密（MVP 可选密码）

- 密码 -> Argon2id（内存 64MB，迭代 3 次，并行 1）-> 32 字节密钥
- 数据加密：AES-256-GCM，每个文件一个随机 nonce，nonce 存在该文件的 manifest 条目里（加字段 `nonceBase64`）
- 密钥本身**不用** Keystore 存（MVP 先不做密钥托管），密码只存在内存（`CharArray`，用完立即清零），绝不写日志、写文件、写 SharedPreferences
- 密码丢了恢复不了，UI 必须明确提示这句话
- 密码错误时 verify / restore 必须明确报错“密码错误”，不要报成“文件损坏”

### 6.4 Rust 引擎接口（必须实现）

`native/rust-phone-backup/src/lib.rs` 提供：

```rust
pub fn pack(staging_dir: &Path, output: &Path, manifest: &Manifest, password: Option<&str>) -> Result<(), EngineError>
pub fn verify(archive: &Path, password: Option<&str>) -> Result<VerifyReport, EngineError>
pub fn restore(archive: &Path, dest_dir: &Path, password: Option<&str>, scopes: &[String]) -> Result<RestoreReport, EngineError>
pub fn sha256_hex(data: &[u8]) -> String // 已有，保留
```

`src/main.rs` 提供 worker CLI，供 Kotlin 调用和桌面测试：

```
phone_backup_worker pack --staging <dir> --manifest <manifest.json> --output <file.wxbak> [--password <pwd>]
phone_backup_worker verify --archive <file.wxbak> [--password <pwd>]
phone_backup_worker restore --archive <file.wxbak> --dest <dir> [--password <pwd>] [--scopes PHOTOS,CONTACTS]
```

- 所有命令成功时 stdout 输出一行 JSON：`{"ok":true,...}`；失败时 exit code 非 0，stderr 输出人类可读错误，stdout 输出 `{"ok":false,"error":"..."}`
- 错误类型（`EngineError`）至少区分：`Io`、`CorruptArchive`、`WrongPassword`、`ManifestMismatch`、`Cancelled`，不要全部包成一个“失败”

## 7. Kotlin 侧要实现什么（按模块）

### 7.1 Root（`root/`，已有检测，补全执行与安全）

- `RootChecker.isRootAvailable()`：已有，保留；再加 `su` 二进制路径、Magisk / KernelSU 的简单区分（只做展示，不做分支逻辑）
- `RootShell.run(command: String): Triple<Int, String, String>`：已有；补规则：
- 所有 Root 命令必须走这个类，禁止在 UI / Collector 里直接 `Runtime.exec("su")`
- 命令白名单化：只允许备份/还原需要的命令（`cp`、`tar`、`am force-stop`、`pm`、`ls`、`stat`），禁止执行用户输入拼接的任意命令
- **绝不把命令输出原样写日志**，输出可能含路径、账号名、数据库内容；日志只记“命令名 + exit code + 耗时”
- 超时：单条命令默认 30 秒超时，超时杀掉并报错，不要无限等

### 7.2 数据采集器（新建 `backup/collectors/`，每个范围一个类）

| 范围 | 数据来源 | 关键 API / 路径 | 注意 |
|---|---|---|---|
| PHOTOS | MediaStore | `MediaStore.Images/Video.Media.EXTERNAL_CONTENT_URI`，取 `_data` / `RELATIVE_PATH` + `DATE_MODIFIED` | 大文件流式复制，不要一次性读进内存；按拍摄时间排序 |
| CONTACTS | Contacts Provider | `ContactsContract.Contacts` + `CommonDataKinds.Phone/Email`，导出为 vCard（`.vcf`） | 导出 vCard，不要自己发明格式；还原时用系统导入 |
| SMS | Telephony Provider | `Telephony.Sms.CONTENT_URI`，导出为 JSON（`address`、`date`、`type`、`body`） | 短信可能很多，分批读（每批 500 条），不要一次全查 |
| CALL_LOG | CallLog Provider | `CallLog.Calls.CONTENT_URI`，导出为 JSON | 同上，分批 |
| CALENDAR | Calendar Provider | `CalendarContract.Events`，导出为 iCalendar（`.ics`） | 用标准.ics，不要自定义 |
| FILES | SAF / 本地目录 | 用户选目录（SAF），递归复制 | 跳过 `.thumbdata`、缓存目录；记录跳过清单 |
| APP_DATA | Root | `su -c "tar -cf - /data/data/<包名>"`，先 `am force-stop <包名>` | 必须先停应用；排除 `cache/`、`code_cache/`；记录包名、版本、备份时间 |
| WECHAT | Root + WCDB | 微信数据目录（`/data/data/com.tencent.mm/`），`EnMicroMsg.db` 等，先停微信 | 复用 WeChatBackup 的做法：停应用 -> 拷库 -> 校验 -> 做回滚点；**还原测试只能在隔离环境做，绝不在主力机上直接测** |
| APK | PackageManager | `PackageManager.getInstalledPackages`，`applicationInfo.sourceDir` 复制 APK | 只备份用户应用，系统应用只记列表不拷 APK |

每个 Collector 的统一接口：

```kotlin
interface Collector {
val scope: BackupScope
fun collect(stagingDir: File, progress: (done: Long, total: Long) -> Unit): Result<List<BackupFileEntry>>
}
```

- `collect` 只写 `stagingDir`，绝不直接写最终 `.wxbak`
- 进度回调必须真实（按文件数/字节数），不要假进度条
- 失败时返回失败，不要返回“部分成功当成功”

### 7.3 备份引擎（`backup/BackupEngine.kt`，把占位实现换成真的）

已有接口，保留签名，`LocalBackupEngine` 按下面流程实现：

```
1. 检查 Root（Root 范围）/ 权限（非 Root 范围），缺什么就明确报错，不要静默跳过
2. 建暂存目录 staging（LocalStorage.stagingDir()），按范围调 Collector 写入
3. 生成 manifest（第 6.2 节格式），写 staging/manifest.json
4. 调 Rust（JNI 或 worker，见 7.4）打包 -> 输出到临时文件 *.wxbak.tmp
5. 调 Rust verify 校验临时文件，通过才重命名为正式.wxbak，移入 LocalStorage.backupDir()
6. 校验失败：删除临时文件，报错，不入库
7. 清理 staging，返回正式文件
```

- `verify(archive)`：调 Rust verify，返回 true/false，不要自己在 Kotlin 里重算一遍（避免两套逻辑不一致）
- `restore(archive, password, scopes)`：
1. 先 verify，不通过直接拒绝
2. 还原数据库类数据前先做**回滚点**：把目标位置现有文件/数据库复制到 `backupDir/.rollback/<时间戳>/`，写回滚清单
3. 还原前停目标应用（Root 范围）
4. 解包到临时目录，逐文件校验 SHA-256 再写入目标位置
5. 失败时用回滚点恢复，并明确告诉用户“已回滚”
6. 还原完出报告：成功数、失败数、缺失媒体清单

### 7.4 Rust 与 Kotlin 的接线（二选一，MVP 选 worker 方式）

- **MVP 用 worker 方式**：把 `phone_backup_worker` 打包进 `jniLibs/arm64-v8a/`，Kotlin 用 `ProcessBuilder` 执行它（命令见 6.4），解析 stdout 的 JSON。不要在 MVP 里手写 JNI（容易出错、难调试）。
- JNI（`libphone_backup.so`）放到 V1 再做，接口与 worker 保持一致（同一个 Rust lib）。
- `tools/build-rust-backup.ps1` 的占位要填成真实命令：`cargo ndk --target aarch64-linux-android build --release`，产物复制到 `app/build/generated/rustJniLibs/arm64-v8a/`（`app/build.gradle.kts` 的 `buildRustBackup` 任务已挂好）。

### 7.5 存储（`storage/LocalStorage.kt`，已有，补全）

- 已有：`backupDir()` = `<root>/PhoneBackup`，`stagingDir()` = `<root>/PhoneBackup/.staging`，`listArchives()` 按时间倒序
- 补：备份目录由用户在首次启动时选（SAF），存在 SharedPreferences；换目录后旧备份不自动迁移，要提示用户
- 补：磁盘空间检查，备份前估算大小，空间不足明确报错，不要备份到一半才失败
- V1 再加 `WebDAVStorage` / `NasStorage`，实现同一个 `BackupStorage` 接口

### 7.6 UI（`ui/` + `MainActivity.kt`，Compose，简洁中文）

三个主界面，不要多：

1. **首页**：Root 状态（可用/不可用 + 原因）、备份范围勾选（9 个范围，Root 范围在无 Root 时置灰并说明原因）、存储目录显示、密码输入框（可选，带“密码丢了恢复不了”提示）、按钮、进度条（真实进度 + 当前文件名 + 已备份字节）、按钮
2. **备份列表**：`listArchives()` 的结果，每项显示文件名、时间、范围、大小、校验状态；操作：；删除前二次确认
3. **还原确认页**：显示包信息、范围、警告（“将覆盖现有数据，已做回滚点”）、（需要二次确认）

- 所有耗时操作放后台（协程 + 前台服务 + 通知），不要阻塞 UI，不要在主线程做 IO
- 备份进行中可取消，取消后删除临时文件和 staging，不要留一半的包

### 7.7 定时备份（V1，MVP 不做，但接口先留好）

- WorkManager，`PeriodicWorkRequest`，条件：充电中 + Wi-Fi（如果备份目录是本地则只要求充电中）
- 定时任务只备份 MVP 范围，不做 Root 范围（避免半夜停应用）

## 8. 权限清单（`AndroidManifest.xml` 已有，按需补）

已有：`READ_MEDIA_IMAGES`、`READ_MEDIA_VIDEO`、`READ_CONTACTS`、`READ_SMS`、`READ_CALL_LOG`、`READ_CALENDAR`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_DATA_SYNC`、`REQUEST_INSTALL_PACKAGES`、`QUERY_ALL_PACKAGES`。

- 权限按需申请、分开申请，不要一次性全要；拒绝后要说明缺这个权限就不能备份对应范围
- `QUERY_ALL_PACKAGES` 是敏感权限，APK 备份功能说明里要写清楚用途；如果上架 Google Play 需要额外说明，MVP 先不考虑上架

## 9. 硬性规则（违反任何一条都算不合格）

1. **绝不假装成功**：没实现的函数必须明确抛错 / 返回失败，不许返回假的成功结果、假文件、假进度
2. **绝不把真实数据、密钥、keystore、测试账号、APK、数据库、聊天记录放进仓库**；`.gitignore` 已配好，不要绕过它
3. **绝不把密码、token、su 命令输出、数据库内容写进日志**
4. **Release 绝不能用 debug 签名发版**，正式发版前必须换正式 keystore
5. **校验失败的包绝不能入库、绝不能还原**
6. **还原数据库前必须先做回滚点**，没有回滚点不许还原
7. **不要改已锁定的决定**（第 2 节）：包名、SDK、ARM64、单模块、本地优先，有异议先说明理由再改，不要擅自改
8. **不要加不需要的依赖**，尤其不要加网络库、统计 SDK、广告 SDK
9. **不要改 manifest /.wxbak 格式**，有改动必须先更新第 6 节并说明兼容性（旧包能不能读）
10. **每完成一个 Phase 必须给出可运行的验证方法**（命令 + 预期结果），不要只说“完成了”

## 10. 开发周期指导（一个人，全职，每天 4–6 小时有效编码）

总周期 **4 周**，按 Phase 推进，不要并行做两个 Phase。每个 Phase 结束必须达到验收标准才能进入下一个。

### Phase 0 — 骨架（已完成，0.5 天复核）

- 复核现有 22 个文件能对上本文档第 4、5 节
- 在 Windows 开发机上装好 JDK 21 / SDK 36 / NDK / Rust + `aarch64-linux-android`，跑通 `./build.ps1` 的检查部分（JDK/SDK 存在性）
- 验收：骨架文件齐全，Gradle 能解析（`./gradlew.bat tasks` 不报错），`cargo test` 能跑（Rust 工具链完整时）

### Phase 1 — Rust `.wxbak` 引擎（第 1 周，5 天）

| 天 | 任务 | 交付 |
|---|---|---|
| Day 1 | Manifest 结构 + JSON 序列化/反序列化 + SHA-256（已有 `sha256_hex`，补全） | `lib.rs` 的 Manifest 类型 + 单元测试 |
| Day 2 | `pack`：读 staging + manifest -> 写 `.wxbak`（header + manifest + data + trailer），`compression = "none"` | `pack` 实现 + 单元测试 |
| Day 3 | `verify`：读 header/manifest/trailer，逐文件重算 SHA-256，输出报告 | `verify` 实现 + 单元测试 |
| Day 4 | `restore`：解包到目标目录，逐文件校验，输出报告；worker CLI 三个子命令 | `main.rs` 的 pack/verify/restore + CLI |
| Day 5 | 端到端测试：建 3 个测试文件（小文件、大文件 100MB、空文件）-> pack -> verify 通过 -> 改一个字节 -> verify 失败 -> restore -> 对比 SHA-256 全部一致 | 测试脚本 + 测试报告 |

- 验收：`cargo test` 全过；worker 在桌面端 pack/verify/restore 往返成功；篡改后 verify 必须失败；不要用任何网络依赖（离线可构建，优先只用 std + `sha2`，能不用第三方库就不用）

### Phase 2 — Kotlin 采集 + 备份（第 2 周，5 天）

| 天 | 任务 | 交付 |
|---|---|---|
| Day 1 | `Collector` 接口 + PHOTOS 采集器（MediaStore，流式复制） | 照片备份能跑通 |
| Day 2 | CONTACTS（vCard）、SMS（JSON 分批）、CALL_LOG（JSON 分批）、CALENDAR（.ics） | 4 个采集器 + 单元测试 |
| Day 3 | FILES（SAF 目录递归）+ 存储目录选择 + 磁盘空间检查 | 文件备份能跑通 |
| Day 4 | `LocalBackupEngine.backup()` 接 worker：staging -> manifest -> pack -> verify -> 入库；进度回调真实化 | 一次完整备份（照片+联系人）能在真机上跑通 |
| Day 5 | UI 首页：范围勾选、密码框、进度、取消；备份列表：查看、校验、删除 | 可用的 MVP 界面 |

- 验收：真机（Root 机）上选照片+联系人+短信备份，生成 `.wxbak`，verify 通过，备份列表能看到它；取消备份后不留临时文件

### Phase 3 — 还原 + 回滚（第 3 周，5 天）

| 天 | 任务 | 交付 |
|---|---|---|
| Day 1 | `restore` 流程：verify -> 解包到临时目录 -> 逐文件校验 -> 写入目标 | 还原照片/联系人能跑通 |
| Day 2 | 回滚点：还原前备份现有文件/数据库到 `.rollback/<时间戳>/`，失败恢复 | 回滚测试通过 |
| Day 3 | Root 范围：APP_DATA（停应用 + tar）+ APK（PackageManager） | 应用数据备份+还原（用一个不重要的 App 测试） |
| Day 4 | WECHAT：停微信 -> 拷库 -> 校验；还原只在隔离环境测 | 微信备份能跑通（备份侧）；还原侧只出方案+测试步骤，不在主力机上测 |
| Day 5 | 还原报告（成功/失败/缺失清单）+ 还原确认页 UI | 完整还原流程可用 |

- 验收：备份 -> 删除原文件 -> 还原 -> 文件 SHA-256 与备份前一致；模拟还原失败，回滚点能恢复原状；微信还原不在主力机上测试（写清楚测试步骤即可）

### Phase 4 — 打磨、测试、发布准备（第 4 周，5 天）

| 天 | 任务 | 交付 |
|---|---|---|
| Day 1 | 定时备份（WorkManager，充电中才跑，只做 MVP 范围）+ 前台服务通知 | 定时备份可用 |
| Day 2 | WebDAV 存储（实现 `BackupStorage` 接口） | WebDAV 备份可用（可选，若时间不够可砍掉，优先保证本地稳定） |
| Day 3 | 真机兼容测试：2 个品牌、Android 8 / 12 / 14、Magisk / KernelSU；修兼容问题 | 测试报告 |
| Day 4 | 异常测试：空间不足、密码错误、损坏包、中断恢复、取消备份、空库、大文件 | 异常测试报告 |
| Day 5 | Release：正式 keystore、R8、mapping、产物 `artifacts/PhoneBackup_0.1.0_R8.apk`、写 README 的“使用说明” | 可安装的 Release APK + 完整 README |

- 验收：Release APK 能在真机安装运行；全部异常测试有明确报错，不闪退、不丢数据；README 写清楚安装、备份、还原、密码丢失的后果

### 如果时间不够，砍什么（按顺序砍）

1. 先砍 WebDAV（Phase 4 Day 2）
2. 再砍定时备份（Phase 4 Day 1）
3. 再砍 APK 备份（Phase 3 Day 3）
4. **绝不砍**：校验、回滚点、密码提示、Root 安全规则

## 11. 测试清单（每个 Phase 都要跑，记录结果）

- [] 空备份（什么都不选）-> 明确报错，不生成空包
- [] 小文件 / 大文件（100MB）/ 空文件 -> pack/verify/restore 全部一致
- [] 篡改包一个字节 -> verify 失败，包不入库、不可还原
- [] 密码错误 -> 明确报“密码错误”，不是“文件损坏”
- [] 备份中取消 -> 不留临时文件、不留一半的包
- [] 磁盘空间不足 -> 备份前就报错，不备份到一半才失败
- [] 还原失败 -> 回滚点恢复原状，用户能看到“已回滚”
- [] 重复备份同一范围 -> 生成两个包，不覆盖旧包
- [] 无 Root 时选 Root 范围 -> 置灰 + 说明原因，不崩溃
- [] 权限拒绝 -> 对应范围不可选，并说明缺什么权限

## 12. 让 ChatGPT 开始工作的第一句话（复制粘贴）

> 我是 PhoneBackup 的开发者，项目骨架和完整方案都在上面这份文档和 `phone-backup/` 文件夹里。
> 请按文档 Phase 1 开始：先实现 Rust 的 `.wxbak` pack + verify（第 6 节规范），只用 std + `sha2`，不要加网络依赖。
> 每完成一天的任务就停下来，告诉我改了哪些文件、怎么验证（命令 + 预期结果），等我确认再继续下一天。
> 不要假装成功，不要跳过测试，不要改已锁定的决定。

## 13. 参考资料（需要时再查，不要先读一堆文档）

- WeChatBackup 的做法：Root + WCDB + Rust `.wxbak` 归档、校验、数据库回滚（见第 3 节）
- Android 官方：MediaStore、ContactsContract、Telephony.Sms、CallLog、CalendarContract、SAF、WorkManager、Foreground Service
- Rust：`cargo ndk`（aarch64-linux-android）、SHA-256、Argon2、AES-GCM

---

*文档版本：2026-12-09，基于 `docs/PLAN.md` + `docs/ARCHITECTURE.md` + 现有骨架整理。骨架有变时先更新本文档，再继续开发。*
