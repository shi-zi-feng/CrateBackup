# PhoneBackup 架构（0.1.0 骨架）

## 原则

- 本地优先，不上传数据
- 备份包先校验再入库，还原前先做回滚点
- Root 操作集中在 `root/`，不要散落在 UI 里
- 归档格式由 Rust 定，Kotlin 只做调用和展示

## 数据流

```
UI (Compose)
  -> BackupEngine.backup(scopes, password, outputDir)
    -> Root: 停目标应用 / 拷私有目录、数据库
    -> 暂存目录 staging（不直接写最终包）
    -> Rust: 分块 + 压缩 + 加密 + SHA-256 -> .wxbak
    -> 校验通过 -> 移入本地备份目录，写入清单
```

还原是反向流程，校验失败直接拒绝，不做部分还原。

## 备份格式 .wxbak

- manifest：版本、时间、范围、文件清单（路径、大小、SHA-256）
- 数据分块：LZ4 优先速度，Zstd 优先体积
- 加密：Argon2 + AES-GCM，密钥用 Android Keystore 密封
- 密码丢了恢复不了，UI 必须明确提示

## Root 风险

- 不同 ROM 的 su 实现、SELinux 策略不一样，先在真机上测 Magisk / KernelSU
- 还原数据库前必须停应用，否则库可能正在写
- 回滚点不覆盖全部媒体文件，这点要在 UI 和文档里写清楚
