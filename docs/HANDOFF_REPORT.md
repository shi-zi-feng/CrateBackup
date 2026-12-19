# CrateBackup 交接报告

## 当前版本

- Git 分支：`main`
- Git 提交：`e7e7d93 添加项目交接报告`
- Rust 功能提交：`fb7cbf3 Root模式用Rust按目录恢复照片和视频`
- 远端主线：当前网络连接失败，`origin/main` 暂停在 `fb7cbf3`
- 工作区状态：干净

## 已完成的主要功能

- Root 模式按备份目录清单恢复照片和视频，保留 `DCIM/Camera`、`Pictures/图集` 等相对目录。
- Rust CLI 负责照片和视频的特权写入，Kotlin 在写入完成后请求 `MediaScannerConnection` 建立图库索引。
- 恢复过程使用临时文件和原子改名，校验源文件长度，避免覆盖同名文件并追加编号。
- Rust 恢复拒绝符号链接、路径穿越、非普通文件和不安全的媒体路径。
- 支持协作式取消，未完成的临时文件会被清理，已发布文件保留。
- 非 Root 模式继续使用现有 MediaStore 恢复流程。
- 已保留照片、视频的备份目录过滤和历史 `PHOTOS_VIDEOS` 合并归档兼容入口。

## 最近提交

- `fb7cbf3` Root 模式用 Rust 按目录恢复照片和视频
- `85aa081` 修复图集目录恢复并导入 SAF 归档
- `f86339c` 过滤设备日志权限并发布 1.0.3
- `699f3ac` 发布 1.0.2 并完善笔记录音提示
- `1f207d2` 发布 1.0.1 并限制日志读取进程范围
- `dea883a` 跨设备导入恢复原备份批次分组
- `98e9d23` 接入小米、OPPO 与 vivo 笔记跨品牌恢复

## 验证结果

- Rust 核心单元测试：25 项通过。
- Rust CLI 相册恢复测试：3 项通过。
- Android `:app:compileDebugKotlin`：通过。
- Android `:app:testDebugUnitTest`：通过。
- OPPO 设备隔离样本验证：照片、视频目录保留、字节摘要、同名编号和取消流程通过。

## 已清理内容

- 已删除本地功能分支 `codex/rust-media-restore` 和 `codex/swiftblock-cdc-integration`。
- 已清除 Rust、Android、Gradle 生成目录和旧研究报告目录。
- 保留 `build/release-signing` 签名材料、`build/zrip-comparison` 测试归档和 SwiftBlock 源码快照。
- SwiftBlock 极速压缩改动没有进入当前主线，之前未提交的工作区改动已按清理要求删除。

## 后续注意事项

- 清理了 `app/build`、Rust `target` 和 Gradle 项目缓存，下次构建会重新生成这些目录。
- 当前主线已经包含 Rust 照片和视频直接恢复功能，未保留对应功能分支。
- Rust 代码中的既有 `Atomic::fetch_update` 弃用警告不影响当前构建和测试。
