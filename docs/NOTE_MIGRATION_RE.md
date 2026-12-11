# 小米、OPPO 与 vivo 便签迁移验证

下表记录初次静态分析所用的两份 APK。文末记录小米 8.6.0 的备份结构及其恢复至 OPPO 14.4.28 的实测结果。

| 厂商应用 | 包名 / 版本 | 数据库 | Room 版本 |
|---|---|---|---|
| 小米笔记 | `com.miui.notes` / `3.3.4.1`（versionCode `3341`） | `note.db` | APK 使用 Room；本轮只确认了生成表结构，尚未在设备 DB 上核验 `user_version` |
| OPPO 便签 | `com.coloros.note` / `14.4.28`（versionCode `140040028`） | `nearme_note.db` | `AppDatabase.DB_VERSION = 38` |

已分析 APK 的 SHA-256：

- 小米：`A3E9ED8168ABE0B8A802CB10D85F03E6DAF22F59CDEC7920FBEF64846AA8BAFD`
- OPPO：`25766B7E998E64A25ADF184AECBA0DEC4EB887C51904ED6C3D2625482A632651`

## 小米

`AppDatabase_Impl` 的 Room 数据表包括 `documents`、`folders`、`legacy_todos`、`chat_items`、`audio_summaries` 等。普通便签主体在 `documents`：`id` 为自增主键，正文在 `content`，标题在 `title`，时间为 `createdAt` / `updatedAt`，文件夹和父子关系分别由 `folderId` / `parentId` 表示，`uuid` 有唯一索引。主要表由 Room open delegate 执行 `CREATE TABLE IF NOT EXISTS` 创建，Room 元数据表记录 identity hash；不能只手工建一张 `documents` 表代替完整初始化。

`documents.isPrivate` 表示私密便签。应用自身备份/恢复实现会调用 `encryptIfPrivate`、`decryptOrKeep`，另有私密便签同步 Proto。因而转换器只读取 `isPrivate = 0` 的记录；对私密项按用户确认的规则计数跳过，不复制其密文、密钥或私密媒体。

## OPPO

版本 14.4.28 的 `AppDatabase` 声明 38 版 Room schema，并保留从早期版本升级的迁移。数据库同时包含较早的 `notes`、`notes_attributes`、`words`、`todo` 等表，以及当前富文本模型：

- `rich_notes`：`local_id` 主键，`text` / `raw_text` / `html_text` 存储文本表示，`folder_id`、时间、状态和扩展 JSON 同行保存。
- `folders`：文件夹元数据及 `encrypted`、`encrypted_pre`、`encryptSysVersion` 状态。
- `attachments`：以 `rich_note_id` 外键关联 `rich_notes`，保存附件类型、文件名、校验值、路径元数据和尺寸；实际媒体仍需同步应用私有目录文件。
- `speech_log_info`：语音摘要相关内容，另由外键关联便签。

`rich_notes` 的加密标记为 `encrypted`、`encrypted_pre`、`encryptSysVersion`；文件夹也有同类标记。因此读取便签时必须同时检查便签与所属文件夹的锁定状态。OPPO 富文本导入经过 `RichNoteSplitHelper` 和 `NoteProviderHelper`，会把 HTML 中媒体节点拆成独立附件；只把 HTML 字符串写入数据库不足以恢复图片、录音等附件。

## 加密与恢复边界

两份 APK 都使用 AndroidX Room 和普通 SQLite schema；静态检查未发现这两个主数据库采用 SQLCipher 的证据。便签锁定是应用层状态，数据库文件可读不代表锁定正文可直接作为明文使用。小米 APK 中出现 AES/CBC、AES/GCM 字符串，且恢复代码显式处理私密正文；本次静态检查没有将算法、密钥来源和所有版本分支完整绑定到单个便签写入路径，因此不会硬编码密钥或自行解密。OPPO 的状态字段与应用代码表明同样需要由原厂逻辑解锁；本实现不跨过锁屏或口令边界。

目标写入必须基于目标设备当前安装的便签应用数据库副本，先核验包名、版本、Room 表与必需列，再以 SQLite 事务追加记录。随后停止目标应用、检查数据库校验并通过 Root 原子替换，保留可回滚副本并修复属主及 SELinux 上下文。不能把源品牌的数据库整体复制到另一品牌的包目录。

## 小米 8.6.0 备份恢复至 OPPO 14.4.28

实测 CrateBackup 的 Root 备份外层为未加密的 `CBK1`（zstd 压缩的 tar），清单版本为 2。小米 8.6.0 的 `data_ce/databases/note.db` 使用 SQLite，`user_version = 46`。以只读模式将 `note.db-wal` 与主库一同打开后，完整性检查通过。这个版本采用 `note`、`data` 和 `account` 表。

- `note.type = 0` 为便签，`type = 1` 为用户文件夹，`type = 2` 为系统记录。备份内 APK 的 `com.miui.notes.provider.Notes.Note` 声明了私密目录 `-4` 和回收站 `-3`。读取正文的查询以 `type = 0`、`parent_id >= 0` 和 `deletion_tag = 0` 过滤普通记录。
- `note.plain_text` 提供正文，`data` 的 `vnd.android.cursor.item/text_note` 行提供富文本结构，通过 `data.note_id` 关联便签。文件夹名称来自 `note.subject`，便签内的 `parent_id` 指向文件夹主键。创建时间和修改时间来自 `created_date`、`modified_date`。
- OPPO 38 版数据库中的普通文本写入 `rich_notes.text`。转义后的 HTML 正文分别包装为 `raw_text` 的 `<div>` 片段和 `html_text` 的完整文档，后者包含 `html_type=HTML`、`html_version=1` 元数据。目标文件夹以 `folders.guid` 关联，模板取自目标设备当前的普通便签。
- 在 OPPO 设备上升级 14.4.28 后，使用设备数据库副本事务写入，核对 Room 标识、SQLite 完整性、外键及新增和原有便签行。按原数据库的属主、权限和 SELinux 上下文换入目标文件，并重新打开应用核对新增条目。

普通便签实测覆盖小米 8.6.0 到 OPPO 14.4.28 的文本、文件夹及时间字段。勾选项以字符保留状态。独立待办位于 `todo.db`。交互式清单、手写和语音仍需验证。

## 回收站便签

- 小米 8.6.0 以 `parent_id = -3` 表示回收站。移入回收站时，触发器把原目录写入 `origin_parent_id`，把移动时间写入 `moved_date`。该样本的 55 条回收站便签都来自已存在的普通用户文件夹。通过原目录核验公开状态后才读取正文和附件；来自私密目录 `-4` 的记录继续跳过。
- OPPO 14.4.28 用 `rich_notes.recycle_time > 0` 标记回收站记录，`deleted` 保持 0。转换保留小米的真实删除时间 `moved_date`，并用 `folder_id` 指回原文件夹。目标应用按 `recycle_time` 判断到期。
- 图片以附件类型 0 写入 `attachments`。HTML 中 `media-attachment` 块的 `img.src` 引用附件 ID，文件写入 `files/<便签ID>/<附件ID>_thumb.png`。已核对三条附件记录关联的图片、尺寸与字节摘要。
- 目标设备数据库副本通过 SQLite 完整性、外键及 Room 标识检查。换入并重开 OPPO「最近删除」后，复查到 55 条新增回收站便签及 3 个图片附件。新增条目的删除时间和图片摘要与转换副本一致，界面抽查可见新增条目和图片卡片。原有 6 条便签逐行一致，其中 3 条原本就在回收站，迁移后回收站共 58 条。

## OPPO 14.4.28 备份恢复至小米 8.6.0

- 实测备份的 `data_ce/databases/nearme_note.db` 采用 Room 38 版。查询同时检查便签和所属文件夹的加密状态。该样本有 3 条普通记录和 3 条回收站记录，均为文本。
- 将 `rich_notes.text` 写入小米 `note.plain_text` 和对应的 `data.content`。源文件夹以「OPPO 导入」前缀在目标创建。普通笔记指向对应的目标文件夹。回收站笔记写为 `parent_id = -3`，用 `origin_parent_id` 关联导入文件夹，并将 `recycle_time` 写入 `moved_date`。
- 真机核对通过。小米笔记的普通列表显示 3 条导入笔记，「文件夹 → 废纸篓」显示另外 3 条。启动应用后读回数据库，核对了正文、目录关联和删除时间，原有 56 条笔记保持原值。该样本没有图片附件，反向图片转换尚无实测数据。

## vivo 原子笔记

提供的安装包和备份均使用包名 `com.android.notes`。安装包 1.4.7.605 的 `NoteDBHelper` 使用 SQLite 160 版。备份清单与测试手机都是 5.4.5.107，实测主库为 `data_ce/databases/notes.db`，SQLite `user_version = 225`。保留了机上版本，以下恢复结果适用于 225 版结构。

- `notestable` 保存笔记，`notes_folder` 保存目录，分别通过 `folderID` 和 `note_book_guid` 关联目录行及其 GUID。新编辑器使用 `xhtml_content`，`new_content` 保存正文和媒体占位符，`content` 保存旧编辑器所需的带标记正文，`content_no_tag` 和 `content_digest` 用于纯文本表示。本次采用公开正文转换，源富文本样式未逐项映射。
- 原生删除实测将 `has_passwd` 从 0 改为 2，`state` 保持 0。删除时的毫秒时间写入 `curtimemillis` 和 `attr_update_time`，原编辑时间继续保存在 `content_update_time`。公开记录还须满足 `isEncrypted = 0` 和 `move_private = 0`。备份的外层 CBK1 未加密，主库可由普通 SQLite 打开。受保护记录依照应用状态跳过。
- 原生插图产生 `notes_picture` 行，使用 `noteid`、`note_guid` 和 `picture` 对应笔记及文件。XHTML 中的 `<vnote-image filename="…">` 引用图片，媒体实际存放在 `Android/data/com.android.notes/files/Pictures/.vivoNotes`，并有 `_thumb` 和 `_widget` 副本。小米反向插图使用 `data` 的图片行和正文占位符，对应文件保存在 `files/attachment`，以原始图片字节的 SHA-1 命名。
- `notes_document` 是单独的文档表。vivo 备份有 39 条文档记录，这轮六向测试以便签和它们的图片附件为范围。

## 2026 年 12 月 11 日三机互通

| 方向 | 普通笔记 | 回收站 | 图片 | 真机复核 |
|---|---:|---:|---:|---|
| 小米 8.6.0 → OPPO 14.4.28 | 3 | 55 | 3 | 新增 3 条普通笔记，复核了前次导入的 55 条回收站记录和 3 张图片 |
| OPPO 14.4.28 → 小米 8.6.0 | 3 | 3 | 0 | 复核前次导入的 6 条记录 |
| 小米 8.6.0 → vivo 5.4.5.107 | 3 | 55 | 3 | 本轮导入 |
| OPPO 14.4.28 → vivo 5.4.5.107 | 3 | 3 | 0 | 本轮导入 |
| vivo 5.4.5.107 → 小米 8.6.0 | 5 | 1 | 1 | 本轮导入 |
| vivo 5.4.5.107 → OPPO 14.4.28 | 5 | 1 | 1 | 本轮导入 |

vivo 的每个输出方向包含备份提供的 4 条用户笔记、一条合成图片笔记和一条在原厂应用中移动到回收站的合成笔记。备份里的单条预置笔记跳过。小米备份的 1 条私密笔记跳过，勾选项用字符保留状态。OPPO 备份样本全是文字。

三机均以现有数据库快照为基础追加，写入后重新启动原厂应用。读回核对了正文、目录、创建和编辑时间、删除状态与时间、图片关联和文件摘要。逐值校验了迁移前已有的笔记和附件行。原先导入 OPPO 的 3 条小米普通笔记在测试开始前已处于回收站，本轮保留原行，并按源备份用新标识补导这 3 条普通笔记。三个应用的普通列表和回收站均抽查到了两个来源的条目。随后以设备最新快照再跑离线转换，六个方向均识别了已有条目，新增数量为零。

上表使用本地 ADB 工具和 Python 离线转换脚本验证。交互式清单、手写、录音、独立文档和旧版 vivo 数据库恢复仍待验证。

## CrateBackup 应用内恢复

- 在目标手机开启 Root 模式，导入来源的 `.cbak` 后从现有归档恢复入口操作。应用根据源归档包名和目标品牌选择格式，目标手机需已安装并打开过对应的原厂笔记。当前支持小米 8.6.0（SQLite 46）、OPPO 14.4.28（Room 38）及 vivo 5.4.5.107（SQLite 225）的主空间备份。
- Kotlin 使用 Android SQLite 将已解锁的笔记转换并追加到目标数据库副本。归档解包复用原生 Rust 引擎。回收站保留删除时间，可识别的 JPEG 或 PNG 随笔记写入。恢复结果报告新增普通笔记、回收站、图片，以及已存在、锁定和格式不支持的条目数量。
- 用 Android 仪器测试覆盖六个转换方向的合成正文、图片字节、回收站时间、锁定过滤和重复恢复。应用引擎也成功解包并读取了三份原始备份。
- 小米、OPPO 和 vivo 真机各通过应用恢复入口导入另外两个品牌的合成归档。每次写入一条普通笔记、一条回收站笔记及一张图片。重复恢复各识别两条已有笔记，新增为零。合成笔记留在目标应用中供复核。
