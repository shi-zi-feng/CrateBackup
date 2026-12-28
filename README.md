# CrateBackup · 高级备份

**CrateBackup（高级备份）** 是一款为 Android 打造的现代化开源应用备份与还原工具，融合了 **Rust 原生高速压缩加密引擎** 与 **60/120fps 2.5D 卡通牛皮纸箱 + 亚克力体素块工坊动画**。

> 将每个应用的安装包与数据切片为 64 枚透明亚克力像素块，沿抛物线堆叠成 45° 等距视角立体方块，装入可折叠封箱的卡通牛皮纸箱，经 BLAKE3 盖章校验后沿传送带出库归档。

---

## 核心特性

- **需要 Root 授权**
  - 首次启动时在 Magisk、KernelSU 或 APatch 中授权。权限被撤销后，可在设置中重新检测。
  - 支持多用户与分身应用、系统应用、APK 与分包、CE 和 DE 私有数据、外部数据及运行时权限元信息。登录状态能否迁移取决于应用和设备密钥。
  - 升级后保留旧归档的来源信息。新备份和恢复均使用 Root。
- **Rust 原生归档内核 (`cratebackup-core`)**
  - **Zstandard 流式压缩**：提供 `极速 (1)`、`均衡 (6)`、`高压缩 (14)` 三档压缩。
  - **BLAKE3 完整性校验**：每个归档文件生成并持久化 BLAKE3 摘要，一键校验防篡改。
  - **ChaCha20-Poly1305 可选加密**：支持按口令派生 256-bit 密钥加密归档，口令不落明文日志。
  - **原子落盘 & 协作式取消**：先写入 `.tmp` 临时文件，取消时自动清理，完成后原子重命名。
- **纸箱工坊 2.5D 实时动画引擎**
  - 自动提取每个应用图标的 3~4 个主色调驱动 **4×4×4 亚克力体素立方体**。
  - 与 Rust 底层 64 分片真实进度联动：扫描激光 → 抛物线像素切片 → 亚克力立方体成型 → 抛入卡通纸箱（弹性挤压）→ 四折页封箱 + 胶带 + BLAKE3 印章 → 传送带出库。
- **自定义备份目录**
  - 可用内置 Root 浏览器选择内部共享存储的子目录，或通过系统选择器选择其他存储卷。保存前会检查目录读写能力，其他文档提供程序使用 SAF 镜像。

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
