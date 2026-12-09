# PhoneBackup 方案（2026-12-09 定稿）

## 已定

- 平台：只做 Android
- 模式：直接上 Root（Magisk / KernelSU），启动时检测 `su`
- 存储：先本地，`BackupStorage` 接口后面再加 WebDAV / NAS
- 语言：Kotlin + Compose + Rust，复用 WeChatBackup 的 `.wxbak` 思路

## 定位

本地优先的手机数据备份 App，不依赖云账号。核心是可验证、可回滚、加密，不是简单复制文件。

## 分阶段

- **MVP（先做）**：照片 / 视频、联系人、短信、通话记录、日历、文件；本地备份 + 还原；密码加密 + 完整性校验；备份管理（查看、删除、校验）。
- **V1**：增量备份、定时备份（WorkManager）、WebDAV / NAS。
- **V2**：Root 模式的应用数据、微信数据（WCDB）、APK 备份；还原回滚点。

## 数据范围

| 数据 | 方式 | 难度 |
|---|---|---|
| 照片 / 视频 | MediaStore | 低 |
| 联系人 | Contacts Provider | 低 |
| 短信 / 通话记录 | 系统 Provider | 低 |
| 日历 | Calendar Provider | 低 |
| 文件 | SAF / 本地目录 | 低 |
| 应用数据 | Root 拷 `/data/data/<包名>` | 高，需停应用 |
| 微信数据 | Root + WCDB | 高，需停微信、做回滚点 |
| APK | PackageManager | 中 |

不做：云端账号同步、跨品牌一键换机、在线恢复聊天记录。

## 架构

单模块 `:app`，见 `docs/ARCHITECTURE.md`。

- `root/`：Root 检测、su 执行，集中管理，不散落到 UI
- `backup/`：备份范围、引擎接口、清单
- `storage/`：本地存储，先本地
- `native/rust-phone-backup/`：归档引擎，分块、压缩、加密、校验
- `ui/`：Compose 备份界面（范围选择、密码、进度、取消）

## 备份格式 .wxbak

- manifest：版本、时间、范围、文件清单（路径、大小、SHA-256）
- 分块压缩：LZ4 优先速度，Zstd 优先体积
- 加密：Argon2 + AES-GCM，密钥用 Android Keystore 密封
- 流程：暂存 -> 打包 -> 校验通过才入库；校验失败不入库
- 还原：先校验包，再选范围还原；数据库类还原前先做回滚点；还原前停目标应用

## 安全和隐私

- 默认本地存储，不上传任何数据
- 密码丢了恢复不了，UI 必须明确提示
- 不在仓库里放真实数据、密钥、keystore、测试账号、APK
- 权限按需申请，分开申请，不要一次性全要

## 构建和发布

- JDK 21、Android SDK 36、NDK、Rust/Cargo + `aarch64-linux-android`
- 版本 0.1.0 / code 1，`com.wechatpro.phonebackup`，minSdk 26，SDK 36，ARM64 only，AGP 9.2.1，Java/Kotlin 17
- Release 开 R8 + 资源压缩；正式发版必须用正式 keystore，不能用 debug 签名

## 测试

- 合成数据：空库、大文件、损坏包、密码错误、中断恢复
- 真机：不同品牌、Android 8 到最新版、Magisk / KernelSU
- 还原测试在隔离环境做，别在主力机上测微信还原

## 风险

- Android 权限越收越紧，短信、通话记录、文件访问以后可能更难
- Root 兼容性差，不同 ROM 表现不一样
- 备份包损坏等于数据丢了，校验和回滚是底线，不能省

## 里程碑（一个人做，大概）

- 第 1 周：骨架 + 存储抽象 + 照片备份
- 第 2 周：联系人、短信、通话记录 + 加密 + 校验
- 第 3 周：还原 + 回滚 + 备份管理
- 第 4 周：定时备份 + WebDAV + 真机测试

## 下一步（按顺序）

1. Rust 实现 `.wxbak` 的 pack + verify
2. 接 JNI / worker，跑通一次照片备份 + 校验
3. 再做微信 / 应用数据还原 + 回滚点
