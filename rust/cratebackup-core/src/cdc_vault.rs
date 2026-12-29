//! 基于 Gear-Hash FastCDC 内容定义分块的去重备份仓库模块。
//!
//! 将输入文件按内容边界切分为 256 KiB ~ 4 MiB（平均 1 MiB）的变长数据块，
//! 以 BLAKE3 摘要作为唯一块 ID 并经 Zstd 压缩后原子落盘至 `<vaultDir>/chunks/<h[0..2]>/<h>.zst`；
//! 跨版本、跨应用重复的数据块直接复用零写入，快照元数据以轻量 UTF-8 JSON 存储于
//! `<vaultDir>/snapshots/<snapshotId>.json`，并支持基于可达快照的垃圾回收（GC）。

use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, RwLock};
use std::time::{SystemTime, UNIX_EPOCH};

use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};

use crate::archive::{
    atomic_replace_file, is_ignorable_ephemeral_or_cache_path, is_lenient_source_path,
    sanitize_relative_path, verify_file_unchanged_after_read, with_rescanned_plan, BackupFilterOptions,
    FileSnapshotIdentity, PlannedEntry, COPY_BUF_SIZE,
};
use crate::error::{CoreError, CoreResult};
use crate::fs_safe::{
    create_file_no_symlink, ensure_dir_no_symlink, read_bounded, read_file_bounded,
    MAX_CDC_SNAPSHOT_BYTES,
};
use crate::incremental::compute_avg_speed;
use crate::progress::{CancelChecker, ProgressCallback, ProgressTracker};

/// FastCDC 最小分块字节数（256 KiB）。
const CDC_MIN_SIZE: usize = 256 * 1024;

/// FastCDC 目标平均分块字节数（1 MiB）。
const CDC_AVG_SIZE: usize = 1024 * 1024;

/// FastCDC 最大分块字节数（4 MiB）。
const CDC_MAX_SIZE: usize = 4 * 1024 * 1024;

/// 小于平均长度时使用的严格掩码（21 位），抑制过早切块。
const CDC_MASK_S: u64 = 0x0000_0000_001F_FFFF;

/// 大于等于平均长度时使用的宽松掩码（19 位），加快在均值附近收敛切块。
const CDC_MASK_L: u64 = 0x0000_0000_0007_FFFF;

/// 编译期生成的 256 项 Gear 哈希随机查找表（基于 SplitMix64 确定性派生）。
const GEAR_TABLE: [u64; 256] = generate_gear_table();

/// 进程级递增计数器，为并发写入快照的任务分配互不冲突的临时数据块文件名。
static NEXT_CHUNK_TEMP_ID: AtomicU64 = AtomicU64::new(1);

/// 仅对最终的存在性检查与重命名加锁串行；数据块压缩与落盘保持并发。
/// 相比硬链接，同目录原子重命名在 Android 外部存储（FUSE/FAT）上同样可用。
static CHUNK_PUBLISH_LOCK: Mutex<()> = Mutex::new(());

/// 快照创建持有读锁、垃圾回收持有写锁，防止 GC 与进行中的快照并发竞态删除活跃数据块。
/// 加锁顺序固定为 `VAULT_GC_LOCK -> CHUNK_PUBLISH_LOCK`，避免死锁。
static VAULT_GC_LOCK: RwLock<()> = RwLock::new(());

/// 单个压缩分块文件的最大允许物理字节数（4 MiB 原始上限加头部余量）。
const MAX_CDC_COMPRESSED_CHUNK_BYTES: u64 = (CDC_MAX_SIZE as u64) + 64 * 1024;

/// 在编译期构造确定性 256 项 Gear 哈希表。
const fn generate_gear_table() -> [u64; 256] {
    let mut table = [0u64; 256];
    let mut state: u64 = 0x243F_6A88_85A3_08D3;
    let mut i = 0;
    while i < 256 {
        state = state.wrapping_add(0x9E37_79B9_7F4A_7C15);
        let mut z = state;
        z = (z ^ (z >> 30)).wrapping_mul(0xBF58_476D_1CE4_E5B9);
        z = (z ^ (z >> 27)).wrapping_mul(0x94D0_49BB_1331_11EB);
        table[i] = z ^ (z >> 31);
        i += 1;
    }
    table
}

/// CDC 快照内的单个文件或目录记录。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CdcFileRecord {
    /// 标准化相对路径。
    pub path: String,
    /// 文件逻辑字节大小（目录为 0）。
    pub size: u64,
    /// 文件最后修改时间（Unix 秒）。
    pub mtime_secs: u64,
    /// 是否为目录条目。
    #[serde(default)]
    pub is_dir: bool,
    /// 组成该文件内容的有序 BLAKE3 分块摘要列表。
    pub chunk_hashes: Vec<String>,
}

/// 持久化在 `<vaultDir>/snapshots/<snapshotId>.json` 中的 CDC 快照结构。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CdcSnapshot {
    /// 快照结构版本号（当前固定为 1）。
    pub schema_version: u32,
    /// 快照唯一标识符。
    pub snapshot_id: String,
    /// 关联的 UTF-8 清单 JSON 文本。
    pub manifest_json: String,
    /// 本快照包含的全部文件与空目录记录。
    pub files: Vec<CdcFileRecord>,
    /// 本快照逻辑原始总字节数。
    pub total_logical_bytes: u64,
    /// 本次新写入仓库的压缩后块字节数。
    pub new_chunk_bytes: u64,
    /// 本次通过命中已有块节省的逻辑字节数。
    pub dedup_saved_bytes: u64,
}

/// CDC 快照创建接口返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CdcCreateResult {
    /// 操作是否成功。
    pub ok: bool,
    /// 生成的快照 JSON 完整路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snapshot_path: Option<String>,
    /// 快照唯一 ID。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snapshot_id: Option<String>,
    /// 实际落盘快照 JSON 的 BLAKE3 摘要，与随机快照 ID 分开保存。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub snapshot_blake3: Option<String>,
    /// 扫描打包的逻辑总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_logical_bytes: Option<u64>,
    /// 新写入仓库的压缩块字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub new_chunk_bytes: Option<u64>,
    /// 去重复用节省的逻辑字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub dedup_saved_bytes: Option<u64>,
    /// 命中的已有分块数量。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reused_chunks: Option<u64>,
    /// 本次新增落盘的分块数量。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub new_chunks: Option<u64>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均处理吞吐速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl CdcCreateResult {
    /// 根据核心错误构造失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            snapshot_path: None,
            snapshot_id: None,
            snapshot_blake3: None,
            total_logical_bytes: None,
            new_chunk_bytes: None,
            dedup_saved_bytes: None,
            reused_chunks: None,
            new_chunks: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// CDC 快照恢复接口返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CdcRestoreResult {
    /// 恢复是否成功。
    pub ok: bool,
    /// 还原的用户文件总数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files_restored: Option<u64>,
    /// 还原的总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_restored: Option<u64>,
    /// 快照内置的 UTF-8 `manifestJson`。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub manifest_json: Option<String>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均还原速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl CdcRestoreResult {
    /// 根据核心错误构造失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            files_restored: None,
            bytes_restored: None,
            manifest_json: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// CDC 去重仓库垃圾回收接口返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CdcPruneResult {
    /// GC 是否成功完成。
    pub ok: bool,
    /// 被回收的孤立块文件数量。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub deleted_chunks: Option<u64>,
    /// 释放的物理磁盘字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reclaimed_bytes: Option<u64>,
    /// 回收后仍保留的有效块文件数量。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remaining_chunks: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl CdcPruneResult {
    /// 根据核心错误构造 GC 失败结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            deleted_chunks: None,
            reclaimed_bytes: None,
            remaining_chunks: None,
            error: Some(err.to_string()),
        }
    }
}

/// 在给定字节切片中按 Gear-Hash FastCDC 算法寻找下一个内容定义切块点长度。
fn find_fastcdc_cut(data: &[u8]) -> usize {
    let len = data.len();
    if len <= CDC_MIN_SIZE {
        return len;
    }
    let max_pos = len.min(CDC_MAX_SIZE);
    let normal_size = max_pos.min(CDC_AVG_SIZE);
    let mut fp: u64 = 0;

    let mut i = CDC_MIN_SIZE;
    while i < normal_size {
        fp = (fp << 1).wrapping_add(GEAR_TABLE[data[i] as usize]);
        if (fp & CDC_MASK_S) == 0 {
            return i + 1;
        }
        i += 1;
    }
    while i < max_pos {
        fp = (fp << 1).wrapping_add(GEAR_TABLE[data[i] as usize]);
        if (fp & CDC_MASK_L) == 0 {
            return i + 1;
        }
        i += 1;
    }
    max_pos
}

/// 计算指定分块哈希在仓库中的物理路径：`<vaultDir>/chunks/<hash[0..2]>/<hash>.zst`。
///
/// 仅接受 64 位小写十六进制 BLAKE3 摘要，避免大小写分片不一致或异常路径注入。
pub(crate) fn chunk_file_path(vault_dir: &Path, chunk_hash: &str) -> CoreResult<PathBuf> {
    if chunk_hash.len() != 64
        || !chunk_hash
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
    {
        return Err(CoreError::InvalidArchive(format!(
            "invalid CDC chunk hash: {}",
            chunk_hash
        )));
    }
    let prefix = &chunk_hash[0..2];
    Ok(vault_dir
        .join("chunks")
        .join(prefix)
        .join(format!("{}.zst", chunk_hash)))
}

/// 生成带时间戳与随机后缀的快照 ID。
fn generate_snapshot_id() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let mut rnd = [0u8; 4];
    OsRng.fill_bytes(&mut rnd);
    format!(
        "snap_{}_{:02x}{:02x}{:02x}{:02x}",
        secs, rnd[0], rnd[1], rnd[2], rnd[3]
    )
}

/// 创建基于 FastCDC 块级去重的备份快照。
///
/// 相同内容分块仅首次写入磁盘，后续跨版本与跨应用快照直接引用已有块 ID，大幅节省存储空间。
pub fn cdc_create_snapshot(
    vault_dir: &str,
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    compression_level: i32,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CdcCreateResult> {
    cdc_create_snapshot_with_options(
        vault_dir,
        manifest_json,
        source_paths,
        archive_entries,
        compression_level,
        cancel_flag_path,
        &BackupFilterOptions::default(),
        callback,
    )
}

/// 创建基于 FastCDC 块级去重的备份快照（支持扩展名白名单、排除目录与归档前缀过滤）。
///
/// 仅对明确可忽略的缓存/瞬时文件在打开前遇到 `NotFound` 时允许跳过；
/// 应用私有数据尽力路径允许跳过临时不可读文件并按有限长度创建块快照，其他路径仍在变化时重扫一次。
/// 权限、仓库写入或取消错误直接返回。
/// 输入路径与归档名一一对应，压缩和进度回调在调用线程执行。成功返回已发布快照的信息。
#[allow(clippy::too_many_arguments)]
pub fn cdc_create_snapshot_with_options(
    vault_dir: &str,
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    compression_level: i32,
    cancel_flag_path: &str,
    filter: &BackupFilterOptions,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CdcCreateResult> {
    if vault_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument("vault_dir must not be empty".into()));
    }
    if source_paths.len() != archive_entries.len() {
        return Err(CoreError::InvalidArgument(format!(
            "source_paths len ({}) != archive_entries len ({})",
            source_paths.len(),
            archive_entries.len()
        )));
    }

    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let vault_root = Path::new(vault_dir);
    fs::create_dir_all(vault_root.join("chunks"))?;
    fs::create_dir_all(vault_root.join("snapshots"))?;

    // 在整次快照创建与落盘期间持有读锁，阻止 GC 在引用索引提交前删除新发布或已复用的块。
    let _gc_read_guard = VAULT_GC_LOCK
        .read()
        .unwrap_or_else(|poisoned| poisoned.into_inner());

    with_rescanned_plan(
        source_paths,
        archive_entries,
        filter,
        &cancel_checker,
        |planned| {
            write_cdc_snapshot(
                planned,
                vault_root,
                manifest_json,
                compression_level,
                cancel_checker.clone(),
                callback,
            )
        },
    )
}

/// 将一次扫描计划流式写入指定仓库，使用给定压缩级别、清单、取消标志与进度回调。
/// 调用方在整个尝试期间持有仓库读锁。所有文件复核成功才提交快照并返回统计；
/// 失败时已发布的完整块可被并发快照复用，后续 GC 按已提交快照回收孤块。
fn write_cdc_snapshot(
    planned: &[PlannedEntry],
    vault_root: &Path,
    manifest_json: &str,
    compression_level: i32,
    cancel_checker: CancelChecker,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CdcCreateResult> {
    let estimated_logical_bytes: u64 = planned.iter().map(|e| e.size).sum();
    let zstd_level = compression_level.clamp(1, 19);

    let mut tracker = ProgressTracker::new(estimated_logical_bytes, cancel_checker, callback);
    let mut file_records: Vec<CdcFileRecord> = Vec::with_capacity(planned.len());
    let mut new_chunk_bytes: u64 = 0;
    let mut dedup_saved_bytes: u64 = 0;
    let mut reused_chunks: u64 = 0;
    let mut new_chunks: u64 = 0;

    // 复用单个 4 MiB 滑动读取缓冲，避免为每个文件反复分配大内存
    let mut window = vec![0u8; CDC_MAX_SIZE];

    for entry in planned {
        tracker.check_cancelled()?;
        if entry.is_dir {
            file_records.push(CdcFileRecord {
                path: entry.archive_path.clone(),
                size: 0,
                mtime_secs: 0,
                is_dir: true,
                chunk_hashes: Vec::new(),
            });
            continue;
        }

        let expected_identity = entry.snapshot_identity();
        let mtime_secs = entry.mtime_secs;
        let relaxed = is_lenient_source_path(&entry.archive_path);
        let file = match File::open(&entry.source_path) {
            Ok(f) => f,
            Err(e)
                if relaxed
                    && matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
            {
                tracker.advance(entry.size)?;
                continue;
            }
            Err(e)
                if e.kind() == io::ErrorKind::NotFound
                    && is_ignorable_ephemeral_or_cache_path(&entry.archive_path) =>
            {
                tracker.advance(entry.size)?;
                continue;
            }
            Err(e) => return Err(CoreError::observed_source_io(&entry.archive_path, e)),
        };
        let meta_before = match file.metadata() {
            Ok(meta) => meta,
            Err(error)
                if relaxed
                    && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
            {
                tracker.advance(entry.size)?;
                continue;
            }
            Err(error) => return Err(CoreError::observed_source_io(&entry.archive_path, error)),
        };
        if !meta_before.is_file() {
            if relaxed {
                tracker.advance(entry.size)?;
                continue;
            }
            return Err(CoreError::source_unstable(&entry.archive_path));
        }
        let identity_before = FileSnapshotIdentity::from_metadata(&meta_before);
        if !relaxed && identity_before != expected_identity {
            return Err(CoreError::source_unstable(&entry.archive_path));
        }

        let mut chunk_hashes: Vec<String> = Vec::new();
        let mut actual_size: u64 = 0;
        let mut source_became_unreadable = false;
        {
            // 最多读取打开时记录的长度；持续追加的数据由末尾身份复核识别，避免单次尝试一直追读。
            let read_size = if relaxed {
                identity_before.size.min(expected_identity.size)
            } else {
                identity_before.size
            };
            let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, (&file).take(read_size));
            let mut valid_len: usize = 0;
            let mut eof = false;

            loop {
                tracker.check_cancelled()?;
                // 填满窗口或遇到 EOF；源读错误与块仓库错误分开归类。
                while valid_len < CDC_MAX_SIZE && !eof {
                    match reader.read(&mut window[valid_len..CDC_MAX_SIZE]) {
                        Ok(0) => eof = true,
                        Ok(n) => {
                            valid_len += n;
                            actual_size = actual_size.saturating_add(n as u64);
                        }
                        Err(error)
                            if relaxed
                                && matches!(
                                    error.kind(),
                                    io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
                                ) =>
                        {
                            // 沿用历史行为：读取途中不可访问则丢弃当前文件的快照记录，已写孤块由 GC 清理。
                            source_became_unreadable = true;
                            break;
                        }
                        Err(error) => {
                            return Err(CoreError::observed_source_io(&entry.archive_path, error))
                        }
                    }
                }
                if source_became_unreadable {
                    break;
                }
                if valid_len == 0 {
                    break;
                }

                let cut = find_fastcdc_cut(&window[..valid_len]);
                let chunk_slice = &window[..cut];
                let hash_hex = blake3::hash(chunk_slice).to_hex().to_string();
                let cpath = chunk_file_path(vault_root, &hash_hex)?;

                if cpath.try_exists()? {
                    reused_chunks = reused_chunks.saturating_add(1);
                    dedup_saved_bytes = dedup_saved_bytes.saturating_add(cut as u64);
                } else {
                    if let Some(parent) = cpath.parent() {
                        fs::create_dir_all(parent)?;
                    }
                    let compressed = zstd::bulk::compress(chunk_slice, zstd_level)
                        .map_err(|e| CoreError::Io(format!("CDC zstd compress failed: {}", e)))?;
                    if publish_chunk(&cpath, &compressed)? {
                        new_chunks = new_chunks.saturating_add(1);
                        new_chunk_bytes = new_chunk_bytes.saturating_add(compressed.len() as u64);
                    } else {
                        reused_chunks = reused_chunks.saturating_add(1);
                        dedup_saved_bytes = dedup_saved_bytes.saturating_add(cut as u64);
                    }
                }

                chunk_hashes.push(hash_hex);
                tracker.advance(cut as u64)?;

                if cut < valid_len {
                    window.copy_within(cut..valid_len, 0);
                    valid_len -= cut;
                } else {
                    valid_len = 0;
                }
            }
        }
        if source_became_unreadable {
            continue;
        }

        // 读取完毕后不再核对源文件是否变化，历史兼容策略保留本次已读到的内容。
        verify_file_unchanged_after_read(
            &entry.source_path,
            &entry.archive_path,
            &file,
            identity_before,
            actual_size,
        )?;

        file_records.push(CdcFileRecord {
            path: entry.archive_path.clone(),
            size: actual_size,
            mtime_secs,
            is_dir: false,
            chunk_hashes,
        });
    }

    let total_logical_bytes: u64 = file_records
        .iter()
        .map(|r| r.size)
        .fold(0u64, |acc, s| acc.saturating_add(s));
    let snapshot_id = generate_snapshot_id();
    let snapshot_path = vault_root
        .join("snapshots")
        .join(format!("{}.json", snapshot_id));
    let snapshot = CdcSnapshot {
        schema_version: 1,
        snapshot_id: snapshot_id.clone(),
        manifest_json: manifest_json.to_string(),
        files: file_records,
        total_logical_bytes,
        new_chunk_bytes,
        dedup_saved_bytes,
    };

    let tmp_snap = PathBuf::from(format!("{}.tmp", snapshot_path.to_string_lossy()));
    let json_bytes = serde_json::to_vec_pretty(&snapshot)?;
    let write_snap_res: CoreResult<()> = (|| {
        let mut sf = File::create(&tmp_snap)?;
        sf.write_all(&json_bytes)?;
        sf.sync_all()?;
        drop(sf);
        tracker.check_cancelled()?;
        atomic_replace_file(&tmp_snap, &snapshot_path)
    })();
    if let Err(err) = write_snap_res {
        let _ = fs::remove_file(&tmp_snap);
        return Err(err);
    }

    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    Ok(CdcCreateResult {
        ok: true,
        snapshot_path: Some(snapshot_path.to_string_lossy().to_string()),
        snapshot_id: Some(snapshot_id),
        snapshot_blake3: Some(blake3::hash(&json_bytes).to_hex().to_string()),
        total_logical_bytes: Some(total_logical_bytes),
        new_chunk_bytes: Some(new_chunk_bytes),
        dedup_saved_bytes: Some(dedup_saved_bytes),
        reused_chunks: Some(reused_chunks),
        new_chunks: Some(new_chunks),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(total_logical_bytes, elapsed_ms)),
        error: None,
        cancelled: None,
    })
}

/// 在最终目标路径旁创建一个独占且名称唯一的临时数据块文件。
fn create_unique_chunk_temp(final_path: &Path) -> CoreResult<(PathBuf, File)> {
    loop {
        let id = NEXT_CHUNK_TEMP_ID.fetch_add(1, Ordering::Relaxed);
        let temp_path = PathBuf::from(format!(
            "{}.{}.{}.tmp",
            final_path.to_string_lossy(),
            std::process::id(),
            id
        ));
        match File::options().write(true).create_new(true).open(&temp_path) {
            Ok(file) => return Ok((temp_path, file)),
            Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(error) => return Err(error.into()),
        }
    }
}

/// 发布完整的压缩数据块，且不覆盖已并发发布的同哈希数据块。
///
/// 仅在临时文件完整写入并 `sync_all` 刷盘后才通过重命名对外可见。
/// 短临界区进程级锁可让并发快照工作线程互斥发布，无需依赖 FUSE/FAT 的硬链接能力；
/// 即使其他进程同时竞争重命名，也只会以同一内容寻址数据块的完整副本替换目标文件。
fn publish_chunk(final_path: &Path, compressed_bytes: &[u8]) -> CoreResult<bool> {
    let (temp_path, mut file) = create_unique_chunk_temp(final_path)?;
    if let Err(error) = file.write_all(compressed_bytes).and_then(|_| file.sync_all()) {
        drop(file);
        let _ = fs::remove_file(&temp_path);
        return Err(error.into());
    }
    drop(file);
    let result = commit_chunk_temp(&temp_path, final_path);
    if !matches!(result, Ok(true)) {
        // 复用已有数据块或提交失败时，都需要清理当前独占创建的临时文件。
        let cleanup = fs::remove_file(&temp_path);
        if result.is_ok() {
            cleanup?;
        }
    }
    result.map_err(Into::into)
}

fn commit_chunk_temp(temp_path: &Path, final_path: &Path) -> std::io::Result<bool> {
    let _guard = CHUNK_PUBLISH_LOCK.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    if final_path.try_exists()? {
        return Ok(false);
    }
    match fs::rename(temp_path, final_path) {
        Ok(()) => Ok(true),
        // Windows 拒绝直接重命名覆盖已存在目标；若其他进程已完成同一内容块的落盘，则直接复用。
        Err(_) if final_path.try_exists()? => Ok(false),
        Err(error) => Err(error),
    }
}

/// 根据 CDC 快照文件绝对路径推导并校验所属去重仓库根目录。
///
/// 严格要求快照文件位于 `<vaultDir>/snapshots/` 目录下，且 `snapshots`、`vaultDir`
/// 及 `chunks` 均为真实目录（非符号链接），禁止猜测或回退到无关目录。
///
/// # 参数
/// - `snapshot_path`: 快照文件绝对路径。
///
/// # 返回
/// 校验通过的去重仓库根目录路径；目录结构不合法或含符号链接时返回 `CoreError::InvalidArgument`。
pub fn resolve_cdc_vault_from_snapshot(snapshot_path: &Path) -> CoreResult<PathBuf> {
    let snapshots_dir = snapshot_path
        .parent()
        .filter(|p| p.file_name().and_then(|n| n.to_str()) == Some("snapshots"))
        .ok_or_else(|| CoreError::InvalidArgument("CDC 快照目录无效".into()))?;
    let snapshots_meta = fs::symlink_metadata(snapshots_dir)
        .map_err(|_| CoreError::InvalidArgument("CDC 快照目录不可访问".into()))?;
    if snapshots_meta.file_type().is_symlink() || !snapshots_meta.is_dir() {
        return Err(CoreError::InvalidArgument("CDC 快照目录无效".into()));
    }

    let vault_dir = snapshots_dir
        .parent()
        .ok_or_else(|| CoreError::InvalidArgument("CDC 仓库根目录无效".into()))?;
    let vault_meta = fs::symlink_metadata(vault_dir)
        .map_err(|_| CoreError::InvalidArgument("CDC 仓库根目录不可访问".into()))?;
    if vault_meta.file_type().is_symlink() || !vault_meta.is_dir() {
        return Err(CoreError::InvalidArgument("CDC 仓库根目录无效".into()));
    }

    let chunks_dir = vault_dir.join("chunks");
    let chunks_meta = fs::symlink_metadata(&chunks_dir)
        .map_err(|_| CoreError::InvalidArgument("CDC 分块目录缺失".into()))?;
    if chunks_meta.file_type().is_symlink() || !chunks_meta.is_dir() {
        return Err(CoreError::InvalidArgument("CDC 分块目录无效".into()));
    }

    Ok(vault_dir.to_path_buf())
}

/// 从 CDC 去重仓库与指定快照 JSON 完整还原所有目录与文件，并逐块校验 BLAKE3 与文件长度。
///
/// 仅读取快照实际引用的分块，通过 `sanitize_relative_path`、`ensure_dir_no_symlink` 与
/// `create_file_no_symlink` 阻断目录穿越与符号链接逃逸，且不对恢复目标执行 `chown`。
pub fn cdc_restore_snapshot(
    vault_dir: &str,
    snapshot_path: &str,
    target_dir: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CdcRestoreResult> {
    if vault_dir.trim().is_empty() || snapshot_path.trim().is_empty() || target_dir.trim().is_empty()
    {
        return Err(CoreError::InvalidArgument(
            "vault_dir, snapshot_path, and target_dir must not be empty".into(),
        ));
    }

    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let raw = read_file_bounded(
        Path::new(snapshot_path),
        MAX_CDC_SNAPSHOT_BYTES,
        "CDC snapshot",
    )?;
    let text = String::from_utf8(raw)?;
    let snapshot: CdcSnapshot = serde_json::from_str(&text)?;
    if snapshot.schema_version != 1 {
        return Err(CoreError::InvalidArgument("不支持的 CDC 版本".into()));
    }

    let vault_root = Path::new(vault_dir);
    let target_root = Path::new(target_dir);
    fs::create_dir_all(target_root)?;

    let mut tracker = ProgressTracker::new(snapshot.total_logical_bytes, cancel_checker, callback);
    let mut files_restored: u64 = 0;
    let mut bytes_restored: u64 = 0;

    for record in &snapshot.files {
        tracker.check_cancelled()?;
        let safe_rel = sanitize_relative_path(&record.path)?;
        if safe_rel.as_os_str().is_empty() {
            continue;
        }
        if record.is_dir {
            if !record.chunk_hashes.is_empty() || record.size != 0 {
                return Err(CoreError::InvalidArchive("CDC 目录条目无效".into()));
            }
            ensure_dir_no_symlink(target_root, &safe_rel)?;
            continue;
        }

        let file = create_file_no_symlink(target_root, &safe_rel)?;
        let mut writer = BufWriter::with_capacity(COPY_BUF_SIZE, file);
        let mut remaining = record.size;
        for hash in &record.chunk_hashes {
            tracker.check_cancelled()?;
            let chunk_bytes = read_and_verify_chunk(vault_root, hash)?;
            let chunk_len = chunk_bytes.len() as u64;
            remaining = remaining
                .checked_sub(chunk_len)
                .ok_or_else(|| CoreError::InvalidArchive("CDC 分块超出文件长度".into()))?;
            writer.write_all(&chunk_bytes)?;
            bytes_restored = bytes_restored.saturating_add(chunk_len);
            tracker.advance(chunk_len)?;
        }
        if remaining != 0 {
            return Err(CoreError::InvalidArchive("CDC 文件缺少分块".into()));
        }
        writer.flush()?;
        files_restored = files_restored.saturating_add(1);
    }

    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    Ok(CdcRestoreResult {
        ok: true,
        files_restored: Some(files_restored),
        bytes_restored: Some(bytes_restored),
        manifest_json: Some(snapshot.manifest_json),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(bytes_restored, elapsed_ms)),
        error: None,
        cancelled: None,
    })
}

/// 在调用线程只读校验 CDC 快照及其引用的全部块，不解包到磁盘，也不遍历无关快照。
///
/// `snapshot_path` 必须指向仓内 snapshots 下的 JSON 文件，`expected` 是快照摘要或旧索引的快照 ID。
/// 逐块复用恢复时的解压上限及 BLAKE3 校验，经 `callback` 同步报告逻辑字节进度。
/// 返回快照文件自身摘要；格式、身份、文件长度、块内容或读取错误均立即上抛。
pub fn verify_cdc_snapshot(
    snapshot_path: &str,
    expected: Option<&str>,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<String> {
    let path = Path::new(snapshot_path);
    let vault = path
        .parent()
        .filter(|p| p.ends_with("snapshots"))
        .and_then(Path::parent)
        .ok_or_else(|| CoreError::InvalidArgument("CDC 快照目录无效".into()))?;
    let raw = read_file_bounded(path, MAX_CDC_SNAPSHOT_BYTES, "CDC snapshot")?;
    let digest = blake3::hash(&raw).to_hex().to_string();
    // 旧版本只保存 snap_ 开头的标识，仍要核对文件名、内部 ID 和每个数据块。
    if let Some(hash) = expected.filter(|s| !s.starts_with("snap_")) {
        if !digest.eq_ignore_ascii_case(hash) {
            return Err(CoreError::ChecksumMismatch {
                expected: hash.to_owned(),
                actual: digest,
            });
        }
    }
    let snapshot: CdcSnapshot = serde_json::from_slice(&raw)
        .map_err(|_| CoreError::InvalidArchive("CDC 快照格式无效".into()))?;
    if snapshot.schema_version != 1 {
        return Err(CoreError::InvalidArgument("不支持的 CDC 版本".into()));
    }
    if path.file_stem().and_then(|s| s.to_str()) != Some(snapshot.snapshot_id.as_str())
        || expected.is_some_and(|id| id.starts_with("snap_") && id != snapshot.snapshot_id)
    {
        return Err(CoreError::InvalidArchive("CDC 快照标识不一致".into()));
    }
    // 旧快照的逻辑总量取自扫描时估值，可能包含随后消失的缓存文件，逐文件以实际入库长度为准。
    let mut tracker = ProgressTracker::new(
        snapshot.total_logical_bytes,
        CancelChecker::new(""),
        callback,
    );
    for record in &snapshot.files {
        sanitize_relative_path(&record.path)?;
        if record.is_dir && (!record.chunk_hashes.is_empty() || record.size != 0) {
            return Err(CoreError::InvalidArchive("CDC 目录条目无效".into()));
        }
        let mut remaining = record.size;
        for hash in &record.chunk_hashes {
            let size = read_and_verify_chunk(vault, hash)?.len() as u64;
            remaining = remaining.checked_sub(size).ok_or_else(|| {
                CoreError::InvalidArchive("CDC 分块超出文件长度".into())
            })?;
            tracker.advance(size)?;
        }
        if remaining != 0 {
            return Err(CoreError::InvalidArchive("CDC 文件缺少分块".into()));
        }
    }
    tracker.finish();
    Ok(digest)
}

/// 读取并解压单个去重块文件，严格限制解压体积并重新计算 BLAKE3 校验其未被损坏。
pub(crate) fn read_and_verify_chunk(vault_root: &Path, chunk_hash: &str) -> CoreResult<Vec<u8>> {
    let cpath = chunk_file_path(vault_root, chunk_hash)?;
    let compressed = read_file_bounded(&cpath, MAX_CDC_COMPRESSED_CHUNK_BYTES, "CDC chunk")?;
    let decoder = zstd::stream::read::Decoder::new(&compressed[..])
        .map_err(|e| CoreError::InvalidArchive(format!("CDC chunk zstd init failed: {}", e)))?;
    let raw = read_bounded(decoder, CDC_MAX_SIZE as u64, "CDC chunk decompressed")?;
    let actual = blake3::hash(&raw).to_hex().to_string();
    if !actual.eq_ignore_ascii_case(chunk_hash) {
        return Err(CoreError::ChecksumMismatch {
            expected: chunk_hash.to_lowercase(),
            actual,
        });
    }
    Ok(raw)
}

/// 扫描并回收去重仓库中不再被 `keep_snapshot_paths` 引用的孤立分块文件。
///
/// 采用 fail-closed 策略：任意保留快照缺失、不可读、超限或 JSON 损坏时立即中止且不删除任何分块，
/// 并通过 `VAULT_GC_LOCK` 写锁与 `CHUNK_PUBLISH_LOCK` 互斥串行，防止误删并发写入的活跃块。
pub fn cdc_prune_vault(
    vault_dir: &str,
    keep_snapshot_paths: &[String],
) -> CoreResult<CdcPruneResult> {
    if vault_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument("vault_dir must not be empty".into()));
    }
    let _gc_write_guard = VAULT_GC_LOCK
        .write()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let _publish_guard = CHUNK_PUBLISH_LOCK
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());

    let vault_root = Path::new(vault_dir);
    let mut referenced: HashSet<String> = HashSet::new();

    for snap_path in keep_snapshot_paths {
        if snap_path.trim().is_empty() {
            return Err(CoreError::InvalidArgument(
                "keep snapshot path must not be empty".into(),
            ));
        }
        let path = Path::new(snap_path);
        let raw = read_file_bounded(path, MAX_CDC_SNAPSHOT_BYTES, "CDC snapshot")?;
        let text = String::from_utf8(raw)?;
        let snap: CdcSnapshot = serde_json::from_str(&text)?;
        for file in snap.files {
            for hash in file.chunk_hashes {
                referenced.insert(hash.to_ascii_lowercase());
            }
        }
    }

    let chunks_root = vault_root.join("chunks");
    let mut deleted_chunks: u64 = 0;
    let mut reclaimed_bytes: u64 = 0;
    let mut remaining_chunks: u64 = 0;

    if chunks_root.is_dir() {
        for shard_res in fs::read_dir(&chunks_root)? {
            let shard_path = shard_res?.path();
            let shard_meta = match fs::symlink_metadata(&shard_path) {
                Ok(m) => m,
                Err(_) => continue,
            };
            if shard_meta.file_type().is_symlink() || !shard_meta.is_dir() {
                continue;
            }
            for item_res in fs::read_dir(&shard_path)? {
                let item_path = item_res?.path();
                let item_meta = match fs::symlink_metadata(&item_path) {
                    Ok(m) => m,
                    Err(_) => continue,
                };
                if item_meta.file_type().is_symlink() || !item_meta.is_file() {
                    continue;
                }
                if item_path.extension().and_then(|e| e.to_str()) != Some("zst") {
                    continue;
                }
                let stem = item_path
                    .file_stem()
                    .and_then(|s| s.to_str())
                    .unwrap_or("")
                    .to_ascii_lowercase();
                if referenced.contains(&stem) {
                    remaining_chunks = remaining_chunks.saturating_add(1);
                } else {
                    let sz = item_meta.len();
                    if fs::remove_file(&item_path).is_ok() {
                        deleted_chunks = deleted_chunks.saturating_add(1);
                        reclaimed_bytes = reclaimed_bytes.saturating_add(sz);
                    }
                }
            }
        }
    }

    Ok(CdcPruneResult {
        ok: true,
        deleted_chunks: Some(deleted_chunks),
        reclaimed_bytes: Some(reclaimed_bytes),
        remaining_chunks: Some(remaining_chunks),
        error: None,
    })
}

#[cfg(test)]
mod concurrent_publish_tests {
    use super::{chunk_file_path, commit_chunk_temp, create_unique_chunk_temp, publish_chunk, read_and_verify_chunk};
    use std::fs;
    use std::io::Write;
    use std::sync::{Arc, Barrier};

    #[test]
    fn simultaneous_writers_publish_one_complete_verified_chunk() {
        let temp = tempfile::TempDir::new().expect("create vault test directory");
        let vault = temp.path();
        let chunk = vec![0x5Au8; 2 * 1024 * 1024];
        let digest = blake3::hash(&chunk).to_hex().to_string();
        let final_path = chunk_file_path(vault, &digest).expect("derive chunk path");
        fs::create_dir_all(final_path.parent().expect("chunk shard")).expect("create chunk shard");
        let compressed = Arc::new(zstd::bulk::compress(&chunk, 3).expect("compress chunk"));
        let barrier = Arc::new(Barrier::new(8));

        let writers: Vec<_> = (0..8)
            .map(|_| {
                let path = final_path.clone();
                let bytes = Arc::clone(&compressed);
                let start = Arc::clone(&barrier);
                std::thread::spawn(move || {
                    start.wait();
                    publish_chunk(&path, bytes.as_slice()).expect("publish chunk")
                })
            })
            .collect();
        let published = writers
            .into_iter()
            .map(|writer| writer.join().expect("join writer"))
            .filter(|did_publish| *did_publish)
            .count();

        assert_eq!(published, 1, "only one writer owns the shared chunk ID");
        assert_eq!(read_and_verify_chunk(vault, &digest).expect("read published chunk"), chunk);
        let chunk_files: Vec<_> = fs::read_dir(final_path.parent().expect("chunk shard"))
            .expect("list chunk shard")
            .map(|entry| entry.expect("read chunk entry").path())
            .collect();
        assert_eq!(chunk_files, vec![final_path]);
    }

    #[test]
    fn existing_chunk_is_reused_without_replacing_its_compressed_bytes() {
        let temp = tempfile::TempDir::new().expect("create vault test directory");
        let chunk: Vec<_> = (0..128 * 1024).map(|i| (i % 251) as u8).collect();
        let digest = blake3::hash(&chunk).to_hex().to_string();
        let final_path = chunk_file_path(temp.path(), &digest).expect("derive chunk path");
        fs::create_dir_all(final_path.parent().expect("chunk shard")).expect("create chunk shard");
        let first = zstd::bulk::compress(&chunk, 1).expect("compress initial chunk");
        let later = zstd::bulk::compress(&chunk, 9).expect("compress racing chunk");

        assert!(publish_chunk(&final_path, &first).expect("publish initial chunk"));
        assert!(!publish_chunk(&final_path, &later).expect("reuse existing chunk"));
        assert_eq!(fs::read(&final_path).expect("read stored bytes"), first);
        assert_eq!(read_and_verify_chunk(temp.path(), &digest).expect("verify chunk"), chunk);
        assert_eq!(fs::read_dir(final_path.parent().unwrap()).unwrap().count(), 1);
    }

    #[test]
    fn chunk_final_name_appears_only_after_complete_temp_is_committed() {
        let temp = tempfile::TempDir::new().expect("create publication test directory");
        let destination = temp.path().join("chunk.zst");
        let (temp_path, mut file) = create_unique_chunk_temp(&destination).expect("create unique temp");
        file.write_all(b"first half").expect("write partial chunk");
        assert!(!destination.exists(), "readers cannot observe an incomplete chunk");
        file.write_all(b" and second half").expect("finish chunk");
        file.sync_all().expect("sync complete chunk");
        drop(file);

        assert!(commit_chunk_temp(&temp_path, &destination).expect("commit complete chunk"));
        assert!(!temp_path.exists(), "rename consumes the temporary name");
        assert_eq!(fs::read(destination).unwrap(), b"first half and second half");
    }
}

/// 使用真实快照入口和同步进度回调，在分块与身份复核之间确定性地修改源文件。
#[cfg(test)]
mod unstable_source_tests {
    use super::{
        cdc_create_snapshot, cdc_prune_vault, cdc_restore_snapshot, chunk_file_path, CdcSnapshot,
    };
    use crate::progress::{NoopProgressCallback, ProgressCallback};
    use std::fs;

    /// 第一次产生有效进度时执行一次文件变更，使测试无需依赖并发调度或固定延时。
    struct ChangeOnce<F>(Option<F>);

    impl<F: FnOnce()> ProgressCallback for ChangeOnce<F> {
        /// 在打包线程同步执行预设变更，后续进度事件不再修改源文件。
        fn on_progress(&mut self, _: i32, _: i32, processed: u64, _: u64, _: u64) {
            if processed > 0 {
                if let Some(change) = self.0.take() {
                    change();
                }
            }
        }
    }

    /// 首个已读分块后覆盖源文件，验证快照保留本轮实际读取的扫描长度内容且不重试。
    #[test]
    fn cdc_keeps_bytes_read_before_source_changes() {
        let temp = tempfile::tempdir().unwrap();
        let source = temp.path().join("fs.bin");
        let vault = temp.path().join("vault");
        let old = b"old";
        let new = b"a complete replacement";
        fs::write(&source, old).unwrap();
        let mut callback = ChangeOnce(Some(|| fs::write(&source, new).unwrap()));
        let result = cdc_create_snapshot(
            vault.to_str().unwrap(),
            "{}",
            &[source.to_str().unwrap().to_owned()],
            &["data_ce/.vfs/fs.bin".to_owned()],
            1,
            "",
            &mut callback,
        )
        .unwrap();
        assert!(callback.0.is_none());
        let path = result.snapshot_path.unwrap();
        let snapshot: CdcSnapshot = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
        let hash = blake3::hash(old).to_hex().to_string();
        let chunk = chunk_file_path(&vault, &hash).unwrap();
        assert_eq!(result.new_chunks, Some(1));
        assert_eq!(result.reused_chunks, Some(0));
        assert_eq!(
            snapshot.new_chunk_bytes,
            fs::metadata(&chunk).unwrap().len()
        );
        assert_eq!(snapshot.dedup_saved_bytes, 0);
        assert_eq!(snapshot.total_logical_bytes, old.len() as u64);
        assert_eq!(snapshot.files.len(), 1);
        assert_eq!(snapshot.files[0].chunk_hashes, vec![hash]);
        let replacement = chunk_file_path(&vault, &blake3::hash(new).to_hex()).unwrap();
        assert!(!replacement.exists());
        let pruned = cdc_prune_vault(vault.to_str().unwrap(), std::slice::from_ref(&path)).unwrap();
        assert_eq!(pruned.deleted_chunks, Some(0));
        assert!(chunk.is_file());
        let restored = temp.path().join("restore");
        cdc_restore_snapshot(
            vault.to_str().unwrap(),
            &path,
            restored.to_str().unwrap(),
            "",
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(
            fs::read(restored.join("data_ce/.vfs/fs.bin"))
                .unwrap()
                .as_slice(),
            old
        );
    }

    /// 已读到日志内容后源路径消失时，仍发布包含该内容的快照；只有不再保留快照时 GC 才移除分块。
    #[test]
    fn cdc_publishes_snapshot_when_database_log_vanishes_after_read() {
        let temp = tempfile::tempdir().unwrap();
        let db = temp.path().join("app_hk_db");
        fs::create_dir(&db).unwrap();
        let source = db.join("000259.log");
        let vault = temp.path().join("vault");
        let contents = b"database journal";
        fs::write(&source, contents).unwrap();
        let mut callback = ChangeOnce(Some(|| fs::remove_file(&source).unwrap()));
        let result = cdc_create_snapshot(
            vault.to_str().unwrap(),
            "{}",
            &[db.to_str().unwrap().to_owned()],
            &["data_ce/app_hk_db".to_owned()],
            1,
            "",
            &mut callback,
        )
        .unwrap();
        assert!(callback.0.is_none());
        let path = result.snapshot_path.unwrap();
        let snapshot: CdcSnapshot = serde_json::from_slice(&fs::read(&path).unwrap()).unwrap();
        assert_eq!(snapshot.total_logical_bytes, contents.len() as u64);
        assert_eq!(snapshot.files.len(), 1);
        let restored = temp.path().join("restore");
        cdc_restore_snapshot(
            vault.to_str().unwrap(),
            &path,
            restored.to_str().unwrap(),
            "",
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(
            fs::read(restored.join("data_ce/app_hk_db/000259.log")).unwrap(),
            contents
        );
        let kept = cdc_prune_vault(vault.to_str().unwrap(), std::slice::from_ref(&path)).unwrap();
        assert_eq!(kept.deleted_chunks, Some(0));
        let pruned = cdc_prune_vault(vault.to_str().unwrap(), &[]).unwrap();
        assert_eq!(pruned.deleted_chunks, Some(1));
    }
}
