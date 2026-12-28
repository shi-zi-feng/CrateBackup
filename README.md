# CrateBackup · 高级备份

**CrateBackup（高级备份）** 是一款为 Android 打造的现代化开源应用备份与还原工具，融合了 **Rust 原生高速压缩加密引擎** 与 **60/120fps 2.5D 卡通牛皮纸箱 + 亚克力体素块工坊动画**。

> 将每个应用的安装包与数据切片为 64 枚透明亚克力像素块，沿抛物线堆叠成 45° 等距视角立体方块，装入可折叠封箱的卡通牛皮纸箱，经 BLAKE3 盖章校验后沿传送带出库归档。

---

## 核心特性

- **三种运行模式**
  - Root 全量模式支持多用户与分身应用、系统应用、APK 与分包、CE 和 DE 私有数据、外部数据及运行时权限元信息。登录状态能否迁移取决于应用和设备密钥。
  - Shizuku 增强模式可备份及恢复受限的外部应用目录，并静默安装整组 APK 分包。
  - 无 Root 轻享模式可备份 APK、分包与普通权限可读的外部数据。恢复 APK 时打开系统安装器。
  - 首次引导可选择运行模式，之后可在设置中切换及重新检查授权。
- **性能与并发**
  - 在「设置 → 性能与并发」选择省电、智能、极速或自定义。默认智能模式下，应用备份、应用恢复和归档校验各自最多同时处理 4 项，省电和极速分别为 1 项和 6 项。自定义可分别设置为 1～8 项，下一批生效。切换预设会保留三个自定义值。
  - 手动备份和定时备份共用应用名额。系统温控、内存压力、存储位置和任务体积可能进一步降低并发。数据体积未知时最多并行处理两个此类任务，CDC 写入和扩展数据备份仍逐项执行。
  - 批量恢复期间独占仓库。不同包名的应用可并行校验、解包和恢复数据，同包的主空间与分身依次恢复。系统安装 APK 的步骤排队执行，扩展数据与厂商笔记单独处理。暂存空间不足 2 GiB 时只允许单项运行。
  - 恢复队列按归档展示实时进度，已恢复容量只累计成功项。取消后停止领取新任务，等待已开始的安装、数据切换或回滚结束。取消不会撤销已经成功的项目。
- **Rust 原生归档内核 (`cratebackup-core`)**
  - **Zstandard 流式压缩**：提供 `极速 (1)`、`均衡 (6)`、`高压缩 (14)` 三档压缩。
  - **BLAKE3 完整性校验**：每个归档文件生成并持久化 BLAKE3 摘要，一键校验防篡改。
  - **ChaCha20-Poly1305 可选加密**：支持按口令派生 256-bit 密钥加密归档，口令不落明文日志。
  - **原子落盘 & 协作式取消**：先写入 `.tmp` 临时文件，取消时自动清理，完成后原子重命名。
- **纸箱工坊 2.5D 实时动画引擎**
  - 备份沿用连续装箱与发运动画。恢复与完整性校验按真实任务进度分配工位，校验区分内容损坏、认证失败与读取失败。
  - 恢复与校验动画可选智能、完整、简洁或关闭，支持自动或手动限制为 1～8 个动画工位。显示上限独立于任务并发，调整工位数不会改变后台并发上限。
  - 自动提取每个应用图标的 3~4 个主色调驱动 **4×4×4 亚克力体素立方体**。
  - 与 Rust 底层 64 分片真实进度联动：扫描激光 → 抛物线像素切片 → 亚克力立方体成型 → 抛入卡通纸箱（弹性挤压）→ 四折页封箱 + 胶带 + BLAKE3 印章 → 传送带出库。
- **自定义备份目录**
  - 可用内置 Root 浏览器选择内部共享存储的子目录，或通过系统选择器选择其他存储卷。保存前会检查目录读写能力。免 Root 模式使用应用目录落盘，可通过系统选择器启用 SAF 镜像。

---

## 项目架构

```text
CrateBackup/
├── app/
│   └── src/main/
│       ├── jniLibs/                    # APK 仅打包 arm64-v8a 原生库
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

APK 仅支持 `arm64-v8a`。构建原生库需要安装 Rust 工具链、Android NDK 和 `aarch64-linux-android` 目标平台。

运行以下命令前，请将 NDK 中 `toolchains/llvm/prebuilt/<主机平台>/bin` 目录加入 `PATH`，供 Cargo 查找对应的 Android Clang 与 `llvm-ar`。

```bash
cd rust/cratebackup-core

# 运行 Rust 单元测试（明文/加密打包还原、错误口令拒绝、篡改检测、取消清理）
cargo test

# 交叉编译 ARM64 动态库和 Root 命令行工具
cargo build --release --target aarch64-linux-android
```

将 ARM64 构建产物复制到 `app/src/main/jniLibs/arm64-v8a/`，保留 `libcratebackup_core.so` 的文件名，并将可执行文件 `cratebackup_cli` 命名为 `libcratebackup_cli.so`，以便 Android 安装时解压。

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
