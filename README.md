# CrateBackup · 高级备份

**CrateBackup（高级备份）** 是一款为 Android 打造的现代化开源应用备份与还原工具，融合了 **Rust 原生高速压缩加密引擎** 与 **60/120fps 2.5D 卡通牛皮纸箱 + 亚克力体素块工坊动画**。

> 将每个应用的安装包与数据切片为 64 枚透明亚克力像素块，沿抛物线堆叠成 45° 等距视角立体方块，装入可折叠封箱的卡通牛皮纸箱，经 BLAKE3 盖章校验后沿传送带出库归档。

---

## 核心特性

- **双模式运行，首次引导 + 随时切换**
  - **Root 全量模式（支持分身/多用户、系统应用与保登录态还原）**：支持枚举并独立备份主空间、MIUI/HyperOS 999 分身、工作空间 10 等多用户实例及系统应用；备份前自动 `am force-stop --user <uid>` 落盘 SQLite WAL/SHM，同时采集 CE（`/data/user/<uid>/<pkg>`）、DE（`/data/user_de/<uid>/<pkg>`）、外部 `Android/{data,obb,media}` 与已授运行时权限元信息；还原时自动 `pm install-create --user <uid>`（预装系统应用容错跳过）、按 `stat -c '%u:%g'` 修复 CE/DE 属主与 SELinux 上下文（`restorecon -RF`）并重新授予运行时权限以完整保留登录态。
  - **无 Root 轻享模式**：无需 Root 即可备份主 APK、Split APK 与可读外部数据；还原时通过 `FileProvider` 安全调起系统安装器。
  - 首次启动通过 **OOBE 引导页** 选择默认模式，也可在设置页随时切换。
- **性能与并发**
  - 在「设置 → 性能与并发」选择省电、智能、极速或自定义。默认智能模式下，应用备份和归档校验各自最多同时处理 4 项，省电和极速分别为 1 项和 6 项。自定义可分别设置为 1～8 项，下一批生效。
  - 手动备份和定时备份共用应用名额。系统温控、内存压力、存储位置和任务体积可能进一步降低并发。数据体积未知时最多并行处理两个此类任务，CDC 写入和扩展数据备份仍逐项执行。
- **Rust 原生归档内核 (`cratebackup-core`)**
  - **Zstandard 流式压缩**：提供 `极速 (1)`、`均衡 (6)`、`高压缩 (14)` 三档压缩。
  - **BLAKE3 完整性校验**：每个归档文件生成并持久化 BLAKE3 摘要，一键校验防篡改。
  - **ChaCha20-Poly1305 可选加密**：支持按口令派生 256-bit 密钥加密归档，口令不落明文日志。
  - **原子落盘 & 协作式取消**：先写入 `.tmp` 临时文件，取消时自动清理，完成后原子重命名。
- **纸箱工坊 2.5D 实时动画引擎**
  - 自动提取每个应用图标的 3~4 个主色调驱动 **4×4×4 亚克力体素立方体**。
  - 与 Rust 底层 64 分片真实进度联动：扫描激光 → 抛物线像素切片 → 亚克力立方体成型 → 抛入卡通纸箱（弹性挤压）→ 四折页封箱 + 胶带 + BLAKE3 印章 → 传送带出库。
- **SAF 外部目录镜像**
  - 支持通过系统 `OpenDocumentTree` 选定外部存储目录树，本地原子归档完成后自动同步副本。

---

## 项目架构

```text
CrateBackup/
├── app/
│   └── src/main/
│       ├── jniLibs/                    # Rust 交叉编译产出的 arm64-v8a / armeabi-v7a .so
│       └── java/io/cratebackup/app/
│           ├── MainActivity.kt         # Edge-to-Edge Compose 入口
│           ├── nativebridge/           # JNI 桥接与 JSON 结果解析
│           ├── domain/                 # 领域模型、阶段枚举与归档清单
│           ├── data/                   # DataStore 设置、RootShell、索引存储、流水线仓库
│           ├── viewmodel/              # 单一数据源 CrateBackupViewModel
│           └── ui/                     # 卡通牛皮纸主题、2.5D Canvas 动画与三栏页面
└── rust/
    └── cratebackup-core/               # Rust JNI 核心库 (tar + zstd + blake3 + chacha20poly1305)
```

---

## 构建说明

### 1. 构建 Rust 原生动态库

需要安装 Rust 工具链、Android NDK 以及 Android 目标平台（`aarch64-linux-android`、`armv7-linux-androideabi`）：

运行以下命令前，请将 NDK 中 `toolchains/llvm/prebuilt/<主机平台>/bin` 目录加入 `PATH`，供 Cargo 查找对应的 Android Clang 与 `llvm-ar`。

```bash
cd rust/cratebackup-core

# 运行 Rust 单元测试（明文/加密打包还原、错误口令拒绝、篡改检测、取消清理）
cargo test

# 交叉编译 Android ABI 动态库
cargo build --release --target aarch64-linux-android
cargo build --release --target armv7-linux-androideabi
cargo build --release --target x86_64-linux-android
```

将编译生成的 `libcratebackup_core.so` 分别复制到：
- `app/src/main/jniLibs/arm64-v8a/libcratebackup_core.so`
- `app/src/main/jniLibs/armeabi-v7a/libcratebackup_core.so`
- `app/src/main/jniLibs/x86_64/libcratebackup_core.so`

### 2. 构建 Android APK 与运行单元测试

```bash
# Windows PowerShell
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest

# macOS / Linux
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

生成的调试安装包位于 `app/build/outputs/apk/debug/app-debug.apk`。

---

## 开源协议

本项目基于 [MIT License](LICENSE) 开源。
