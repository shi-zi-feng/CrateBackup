//! 基于 BLAKE3 文件指纹的增量备份链与链式还原模块。
//!
//! 通过两级快慢路径实现高效增量扫描：
//! 1. 快路径：比对 `(size, mtime_secs)`，若与基线索引完全一致则直接跳过，零磁盘读取；
//! 2. 慢路径：对新增或时间戳变化的文件以 256 KiB 缓冲计算 BLAKE3，若内容指纹仍与基线一致
//!    同样跳过打包并刷新时间戳索引；仅将真正新增或变更的文件连同 `incremental_delta.json`
//!    打包进 CBK1 容器（多线程 zstd + 可选 ChaCha20-Poly1305 + 全文件 BLAKE3）。

use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Cursor, Read, Write};
use std::path::{Path, PathBuf};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

use rayon::prelude::*;
use serde::{Deserialize, Serialize};

use crate::archive::{
    append_file_with_progress_and_hash, atomic_replace_file, build_backup_scope,
    build_payload_reader, is_ignorable_ephemeral_or_cache_path, is_lenient_source_path,
    map_decode_io_error,
    sanitize_relative_path, select_effective_zstd_level, verify_file_unchanged_after_read,
    with_rescanned_plan, BackupFilterOptions, FileSnapshotIdentity, HashingWriter, PayloadReader,
    PayloadWriter, PlannedEntry, TrackingReader, COPY_BUF_SIZE, MANIFEST_ENTRY_PATH,
    OUTPUT_BUF_SIZE,
};
use crate::crypto::{
    derive_key, ArchiveHeader, DecryptingReader, EncryptingWriter, CBK1_MAGIC,
};
use crate::error::{CoreError, CoreResult};
use crate::fs_safe::{
    create_file_no_symlink, ensure_dir_no_symlink, read_bounded_io, read_file_bounded,
    remove_file_no_symlink, MAX_DELTA_BYTES, MAX_MANIFEST_BYTES,
};
use crate::progress::{CancelChecker, ProgressCallback, ProgressTracker};

/// 增量归档内部增量元数据文件的固定路径。
pub(crate) const INCREMENTAL_DELTA_ENTRY_PATH: &str = "incremental_delta.json";

/// Rayon 并行慢路径单文件 BLAKE3 哈希读取缓冲大小（256 KiB），兼顾吞吐与多线程内存上限。
const HASH_READ_BUF_SIZE: usize = 256 * 1024;

/// 慢路径 Rayon 并行比对的单批次最大文件数（每批结束后向主线程推送实时比对进度）。
const COMPARE_BATCH_MAX_FILES: usize = 128;

/// 慢路径 Rayon 并行比对的单批次最大累计字节数（32 MiB），保证大文件场景每批及时刷新进度。
const COMPARE_BATCH_MAX_BYTES: u64 = 32 * 1024 * 1024;

/// 加密外置增量索引文件的物理字节上限（在 `MAX_DELTA_BYTES` 明文上限之上预留 CBK1 头部与 AEAD 分帧标签开销）。
const MAX_ENCRYPTED_INDEX_BYTES: u64 = MAX_DELTA_BYTES + 4 * 1024 * 1024;

/// 单个文件的指纹索引条目（用于增量比对）。
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct FileIndexEntry {
    /// tar 归档内标准化相对路径。
    pub path: String,
    /// 文件字节大小。
    pub size: u64,
    /// 文件最后修改时间（Unix 秒级时间戳）。
    pub mtime_secs: u64,
    /// 文件内容 BLAKE3 十六进制摘要。
    pub blake3: String,
    /// 文件最后修改时间纳秒分量（兼容历史索引，缺失时为 `None`）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub mtime_nanos: Option<u32>,
    /// Unix 平台状态变更时间秒数（兼容历史索引，缺失时为 `None`）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ctime_secs: Option<u64>,
    /// Unix 平台状态变更时间纳秒分量（兼容历史索引，缺失时为 `None`）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ctime_nanos: Option<u32>,
    /// Unix 平台 inode 号（兼容历史索引，缺失时为 `None`）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub inode: Option<u64>,
}

impl FileIndexEntry {
    /// 根据一致性元数据快照与 BLAKE3 摘要构造索引条目。
    ///
    /// # 参数
    /// - `path`: tar 归档内标准化相对路径。
    /// - `blake3`: 文件内容 BLAKE3 十六进制摘要。
    /// - `identity`: 扫描或打包阶段验证通过的文件元数据快照。
    fn from_snapshot(path: String, blake3: String, identity: FileSnapshotIdentity) -> Self {
        Self {
            path,
            size: identity.size,
            mtime_secs: identity.mtime_secs,
            blake3,
            mtime_nanos: Some(identity.mtime_nanos),
            ctime_secs: identity.ctime_secs,
            ctime_nanos: identity.ctime_nanos,
            inode: identity.inode,
        }
    }
}

/// 备份文件指纹索引快照（持久化为 UTF-8 JSON 供下一次增量备份参考）。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BackupIndex {
    /// 索引结构版本号（当前固定为 1）。
    pub schema_version: u32,
    /// 当前归档标识符（通常为输出归档文件名）。
    pub archive_id: String,
    /// 父级基线归档标识符；全量基线为 `None`。
    pub parent_archive_id: Option<String>,
    /// 本次快照中所有有效文件的指纹列表。
    pub entries: Vec<FileIndexEntry>,
    /// 本次备份扫描开始时的 Unix 秒级时间戳，用于拦截“同大小同秒”快路径竞态（兼容历史索引）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scan_started_secs: Option<u64>,
    /// 备份源范围与过滤规则的确定性 BLAKE3 指纹，用于校验增量范围一致性（兼容历史索引）。
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scope_fingerprint: Option<String>,
}

/// 写入增量 `.cbak` 内部的增量变更描述（`incremental_delta.json`）。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IncrementalDelta {
    /// 所依赖的基线归档标识符（首次基线为 `None`）。
    pub base_archive_id: Option<String>,
    /// 相对基线已删除的文件归档路径列表，还原时需在目标目录中安全移除。
    pub deleted_paths: Vec<String>,
    /// 应用本次增量后的最新完整文件指纹索引。
    pub updated_index: BackupIndex,
}

/// 增量备份接口返回结构体（与 JNI JSON 契约一致）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct IncrementalBackupResult {
    /// 操作是否成功。
    pub ok: bool,
    /// 最终生成的归档路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive_path: Option<String>,
    /// 归档文件大小（字节）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive_size: Option<u64>,
    /// 归档文件整体 BLAKE3 摘要。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 是否启用了加密。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub encrypted: Option<bool>,
    /// 本次实际打包的新增/变更文件数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files_count: Option<u64>,
    /// 命中基线指纹而跳过的未变更文件数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub skipped_files: Option<u64>,
    /// 扫描到的总文件数（`files_count + skipped_files`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_scanned_files: Option<u64>,
    /// 通过跳过未变更文件节省的原始输入字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub saved_bytes: Option<u64>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均处理吞吐速率（字节/秒，按扫描总字节计算）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 本次是否基于有效基线生成了增量包（无基线时为 `false`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub is_incremental: Option<bool>,
    /// 失败时的错误消息。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl IncrementalBackupResult {
    /// 根据核心错误构造失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            archive_path: None,
            archive_size: None,
            blake3: None,
            encrypted: None,
            files_count: None,
            skipped_files: None,
            total_scanned_files: None,
            saved_bytes: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            is_incremental: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 增量链式还原接口返回结构体（与 JNI JSON 契约一致）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct IncrementalRestoreResult {
    /// 还原是否成功。
    pub ok: bool,
    /// 还原落盘的用户文件数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files_restored: Option<u64>,
    /// 还原落盘的用户总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_restored: Option<u64>,
    /// 链式回放过程中按 `deletedPaths` 安全删除的旧文件数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub deleted_applied: Option<u64>,
    /// 链尾最新归档的 UTF-8 `manifest.json` 文本。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub manifest_json: Option<String>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均还原速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 失败时的错误消息。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl IncrementalRestoreResult {
    /// 根据核心错误构造失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            files_restored: None,
            bytes_restored: None,
            deleted_applied: None,
            manifest_json: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 执行增量备份（若 `base_index_path` 缺失或为空则自动生成全量基线归档与索引文件）。
///
/// # 参数
/// - `manifest_json`: UTF-8 清单 JSON。
/// - `source_paths`: 待扫描源文件或目录列表。
/// - `archive_entries`: 对应的归档内路径前缀列表。
/// - `base_index_path`: 上一次备份生成的索引文件路径（可为 `None` 或空字符串）。
/// - `output_path`: 输出 `.cbak` 路径（原子 `.tmp` 替换）。
/// - `index_output_path`: 本次新索引输出路径（UTF-8 JSON，原子 `.tmp` 替换）。
/// - `compression_level`: zstd 压缩等级（1..=19）。
/// - `passphrase`: 可选加密口令。
/// - `cancel_flag_path`: 协作式取消标志文件路径。
/// - `callback`: 64 分片进度回调。
#[allow(clippy::too_many_arguments)]
pub fn create_incremental_backup(
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    base_index_path: Option<&str>,
    output_path: &str,
    index_output_path: &str,
    compression_level: i32,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<IncrementalBackupResult> {
    create_incremental_backup_with_options(
        manifest_json,
        source_paths,
        archive_entries,
        base_index_path,
        output_path,
        index_output_path,
        compression_level,
        passphrase,
        cancel_flag_path,
        &BackupFilterOptions::default(),
        callback,
    )
}

/// 执行增量备份（支持扩展名白名单、排除目录与归档前缀过滤）。
///
/// - **范围与完整扫描守卫**：仅在确认目录完整扫描无权限/枚举异常、且本次源范围与过滤规则和旧基线
///   完全一致时，才基于旧基线生成增量包与删除清单；范围变更时自动转为新全量基线并保留旧基线；
///   已观察的文件变化时丢弃临时归档并重新扫描一次，缺失的旧路径须通过轮换核对才能作为删除记录。
/// - **首次增量（无基线索引或范围变更降级为新基线）**：采用单遍流式「写 tar 同时算 BLAKE3」管线，
///   消除双倍读盘并在 tar 末尾追加 `incremental_delta.json`（与 `restore_incremental_chain` 100% 兼容）。
/// - **后续增量（有基线索引且范围一致）**：使用纳秒级 `mtime`/`ctime`/`inode` 与 2 秒竞态窗口保护
///   执行快路径比对，不满足条件时走 Rayon 分批并行 BLAKE3 慢路径，并在打包阶段再次核验内容一致。
/// - **明确可忽略缓存规则**：仅对明确可忽略的缓存/瞬时文件在 `NotFound` 时允许跳过，
///   对已有基线条目的消失保留路径并重试，以免将竞态解释为删除。权限错误一律中止。
/// 参数与 [create_incremental_backup] 相同，`filter` 额外限定备份范围。同步读写归档及 UTF-8
/// 索引，成功返回已提交归档的统计，失败或取消返回错误并清理未完成的临时输出。
#[allow(clippy::too_many_arguments)]
pub fn create_incremental_backup_with_options(
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    base_index_path: Option<&str>,
    output_path: &str,
    index_output_path: &str,
    compression_level: i32,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    filter: &BackupFilterOptions,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<IncrementalBackupResult> {
    if output_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "output_path must not be empty".to_string(),
        ));
    }
    if source_paths.len() != archive_entries.len() {
        return Err(CoreError::InvalidArgument(format!(
            "source_paths len ({}) != archive_entries len ({})",
            source_paths.len(),
            archive_entries.len()
        )));
    }

    let started_at = Instant::now();
    let current_scan_started_secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let active_passphrase = passphrase.filter(|p| !p.is_empty());

    // 1. 加载基线索引：自动识别 CBK1 加密索引与历史明文 JSON，认证失败或损坏一律中止且绝不静默降级
    let loaded_base_index = load_base_index(base_index_path, active_passphrase)?;

    // 2. 计算当前备份范围指纹，并校验是否与旧基线完全一致（范围不一致时禁止生成删除清单，转为新基线）
    let scope = build_backup_scope(source_paths, archive_entries, filter, &cancel_checker)?;
    let base_index: Option<BackupIndex> = match loaded_base_index {
        Some(idx) => {
            let scope_consistent = match idx.scope_fingerprint.as_deref() {
                Some(base_fp) => base_fp == scope.fingerprint,
                None => idx
                    .entries
                    .iter()
                    .all(|entry| scope.contains_legacy_entry(&entry.path, filter)),
            };
            if scope_consistent {
                Some(idx)
            } else {
                None
            }
        }
        None => None,
    };
    with_rescanned_plan(
        source_paths,
        archive_entries,
        filter,
        &cancel_checker,
        |planned| {
            write_incremental_attempt(
                manifest_json,
                planned,
                base_index.as_ref(),
                &scope.fingerprint,
                output_path,
                index_output_path,
                compression_level,
                active_passphrase,
                cancel_checker.clone(),
                callback,
                started_at,
                current_scan_started_secs,
            )
        },
    )
}

/// 根据本轮完整扫描计划同步比对并写入一次增量归档，失败由调用方决定是否重扫。
///
/// `all_planned`、`base_index` 和 `scope_fingerprint` 决定归档范围；清单、路径、压缩、
/// 口令和取消进度参数沿用公开入口。两次尝试共享开始时刻，只有成功的尝试发布归档与索引。
#[allow(clippy::too_many_arguments)]
fn write_incremental_attempt(
    manifest_json: &str,
    all_planned: &[PlannedEntry],
    base_index: Option<&BackupIndex>,
    scope_fingerprint: &str,
    output_path: &str,
    index_output_path: &str,
    compression_level: i32,
    active_passphrase: Option<&str>,
    cancel_checker: CancelChecker,
    callback: &mut dyn ProgressCallback,
    started_at: Instant,
    current_scan_started_secs: u64,
) -> CoreResult<IncrementalBackupResult> {
    let encrypted = active_passphrase.is_some();
    let is_incremental = base_index.is_some();
    let total_scanned_files = all_planned.iter().filter(|e| !e.is_dir).count() as u64;
    let total_scanned_bytes: u64 = all_planned
        .iter()
        .map(|e| e.size)
        .fold(manifest_json.len() as u64, |acc, s| acc.saturating_add(s));

    let archive_id = Path::new(output_path)
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("archive.cbak")
        .to_string();
    let manifest_bytes = manifest_json.as_bytes();

    let out_path = Path::new(output_path);
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp_path = PathBuf::from(format!("{}.tmp", output_path));
    let _ = fs::remove_file(&tmp_path);

    // 分支 A：首次增量备份（或范围变更降级为新全量基线）—— 单遍流式打包并同步计算单文件 BLAKE3
    if !is_incremental {
        let zstd_level = select_effective_zstd_level(compression_level, all_planned);
        let mut tracker = ProgressTracker::new_ranged(
            total_scanned_bytes,
            0,
            63,
            Some("packing"),
            cancel_checker,
            callback,
        );
        tracker.emit_now();

        let write_res = write_first_incremental_single_pass(
            &tmp_path,
            manifest_bytes,
            all_planned,
            &archive_id,
            current_scan_started_secs,
            scope_fingerprint,
            zstd_level,
            active_passphrase,
            &mut tracker,
        );

        return match write_res {
            Ok((blake3_hex, archive_size, files_count, updated_index)) => {
                let staged_index =
                    match prepare_index_temp(index_output_path, &updated_index, active_passphrase) {
                        Ok(staged) => staged,
                        Err(err) => {
                            let _ = fs::remove_file(&tmp_path);
                            return Err(err);
                        }
                    };
                if let Err(err) = tracker.check_cancelled() {
                    let _ = fs::remove_file(&tmp_path);
                    if let Some((ref idx_tmp, _)) = staged_index {
                        let _ = fs::remove_file(idx_tmp);
                    }
                    return Err(err);
                }
                if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
                    let _ = fs::remove_file(&tmp_path);
                    if let Some((ref idx_tmp, _)) = staged_index {
                        let _ = fs::remove_file(idx_tmp);
                    }
                    return Err(err);
                }
                if let Some((idx_tmp, idx_dst)) = staged_index {
                    if let Err(err) = atomic_replace_file(&idx_tmp, &idx_dst) {
                        let _ = fs::remove_file(&idx_tmp);
                        return Err(err);
                    }
                }
                tracker.finish();
                let elapsed_ms = started_at.elapsed().as_millis() as u64;
                let avg_speed = compute_avg_speed(total_scanned_bytes, elapsed_ms);
                Ok(IncrementalBackupResult {
                    ok: true,
                    archive_path: Some(output_path.to_string()),
                    archive_size: Some(archive_size),
                    blake3: Some(blake3_hex),
                    encrypted: Some(encrypted),
                    files_count: Some(files_count),
                    skipped_files: Some(0),
                    total_scanned_files: Some(total_scanned_files),
                    saved_bytes: Some(0),
                    elapsed_ms: Some(elapsed_ms),
                    avg_speed_bytes_per_sec: Some(avg_speed),
                    is_incremental: Some(false),
                    error: None,
                    cancelled: None,
                })
            }
            Err(err) => {
                let _ = fs::remove_file(&tmp_path);
                Err(err)
            }
        };
    }

    // 分支 B：后续增量备份（存在范围一致的基线索引）—— 严格快路径 + Rayon 分批并行 BLAKE3 + 打包再校验
    let base_scan_started_secs = base_index.as_ref().and_then(|idx| idx.scan_started_secs);
    let base_map: BTreeMap<String, FileIndexEntry> = base_index
        .as_ref()
        .map(|idx| {
            idx.entries
                .iter()
                .map(|e| (e.path.clone(), e.clone()))
                .collect()
        })
        .unwrap_or_default();

    let mut changed_entries: Vec<PlannedEntry> = Vec::new();
    let mut expected_changed_hashes: HashMap<String, String> = HashMap::new();
    let mut updated_entries: Vec<FileIndexEntry> = Vec::new();
    let mut current_paths: HashSet<String> = HashSet::new();
    let mut skipped_files: u64 = 0;
    let mut saved_bytes: u64 = 0;
    let mut slow_candidates: Vec<&PlannedEntry> = Vec::new();

    {
        let mut compare_tracker = ProgressTracker::new_ranged(
            total_scanned_bytes,
            0,
            31,
            Some("comparing"),
            cancel_checker.clone(),
            callback,
        );
        compare_tracker.emit_now();

        for entry in all_planned {
            compare_tracker.check_cancelled()?;
            if entry.is_dir {
                changed_entries.push(entry.clone());
                continue;
            }
            // 快路径：必须同时匹配大小、纳秒级 mtime、Unix ctime/inode 并避开 2 秒同秒写入窗口
            if let Some(base_entry) = base_map.get(&entry.archive_path) {
                if can_use_fast_path(
                    base_entry,
                    entry,
                    base_scan_started_secs,
                    current_scan_started_secs,
                ) {
                    // 长扫描结束后源可能已轮转。只复查元数据，命中时仍不读取文件内容。
                    let relaxed = is_lenient_source_path(&entry.archive_path);
                    let meta = match fs::symlink_metadata(&entry.source_path) {
                        Ok(meta) => Some(meta),
                        Err(error)
                            if relaxed
                                && matches!(
                                    error.kind(),
                                    io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
                                ) => None,
                        Err(error) => {
                            return Err(CoreError::observed_source_io(&entry.archive_path, error));
                        }
                    };
                    if let Some(meta) = meta {
                        if meta.is_file()
                            && FileSnapshotIdentity::from_metadata(&meta)
                                == entry.snapshot_identity()
                        {
                            current_paths.insert(entry.archive_path.clone());
                            skipped_files = skipped_files.saturating_add(1);
                            saved_bytes = saved_bytes.saturating_add(entry.size);
                            updated_entries.push(FileIndexEntry::from_snapshot(
                                entry.archive_path.clone(),
                                base_entry.blake3.clone(),
                                entry.snapshot_identity(),
                            ));
                            compare_tracker.advance(entry.size)?;
                            continue;
                        }
                    }
                    if !relaxed {
                        return Err(CoreError::source_unstable(&entry.archive_path));
                    }
                    // 私有数据快路径复核失败时降级到慢路径重新读取当前内容，而不是中止整次备份。
                }
            }
            slow_candidates.push(entry);
        }

        // 按文件数与字节数切分批次，使用 Rayon 并行计算 BLAKE3 并校验读取前后元数据未变更
        let mut idx = 0usize;
        while idx < slow_candidates.len() {
            compare_tracker.check_cancelled()?;
            let mut batch_end = idx;
            let mut batch_bytes: u64 = 0;
            while batch_end < slow_candidates.len()
                && (batch_end - idx) < COMPARE_BATCH_MAX_FILES
                && (batch_bytes == 0 || batch_bytes < COMPARE_BATCH_MAX_BYTES)
            {
                batch_bytes = batch_bytes.saturating_add(slow_candidates[batch_end].size);
                batch_end += 1;
            }

            let batch_slice = &slow_candidates[idx..batch_end];
            let mut hashed_batch: Vec<CoreResult<Option<(String, FileSnapshotIdentity)>>> = batch_slice
                .par_iter()
                .map(|entry| {
                    let mut local_buf = vec![0u8; HASH_READ_BUF_SIZE];
                    compute_file_blake3_verified(
                        &entry.source_path,
                        &entry.archive_path,
                        entry.snapshot_identity(),
                        &mut local_buf,
                        &cancel_checker,
                    )
                })
                .collect();

            // 同一并行批次可能同时遇到轮换与权限错误，后者必须直接返回，避免被前一项触发的重扫掩盖。
            if let Some(index) = hashed_batch.iter().position(|result| {
                matches!(result, Err(error) if !matches!(error, CoreError::SourceUnstable(_)))
            }) {
                hashed_batch.swap_remove(index)?;
            }
            for (offset, hash_res) in hashed_batch.into_iter().enumerate() {
                let entry = slow_candidates[idx + offset];
                let hashed_opt = hash_res?;
                compare_tracker.advance(entry.size)?;

                // 源文件在扫描后消失或被拒绝读取时跳过；未加入 current_paths 的基线项沿用旧删除清单行为。
                let Some((file_blake3, verified_identity)) = hashed_opt else {
                    continue;
                };

                current_paths.insert(entry.archive_path.clone());
                if let Some(base_entry) = base_map.get(&entry.archive_path) {
                    if base_entry.blake3 == file_blake3 {
                        skipped_files = skipped_files.saturating_add(1);
                        saved_bytes = saved_bytes.saturating_add(verified_identity.size);
                        updated_entries.push(FileIndexEntry::from_snapshot(
                            entry.archive_path.clone(),
                            file_blake3,
                            verified_identity,
                        ));
                        continue;
                    }
                }

                updated_entries.push(FileIndexEntry::from_snapshot(
                    entry.archive_path.clone(),
                    file_blake3.clone(),
                    verified_identity,
                ));
                expected_changed_hashes.insert(entry.archive_path.clone(), file_blake3);
                changed_entries.push(entry.clone());
            }
            idx = batch_end;
        }
        compare_tracker.emit_now();
    }

    // 4. 打包变更文件（打包时同步重算 BLAKE3 并核对与比对阶段一致），确认无误后再生成删除清单与新索引
    let pack_bytes: u64 = changed_entries
        .iter()
        .map(|e| e.size)
        .fold(manifest_bytes.len() as u64, |acc, s| acc.saturating_add(s));

    let mut tracker = ProgressTracker::new_ranged(
        pack_bytes,
        32,
        63,
        Some("packing"),
        cancel_checker,
        callback,
    );
    let zstd_level = select_effective_zstd_level(compression_level, &changed_entries);

    let write_res = write_incremental_to_temp(
        &tmp_path,
        manifest_bytes,
        &archive_id,
        base_index.as_ref().map(|b| b.archive_id.as_str()),
        current_scan_started_secs,
        scope_fingerprint,
        &base_map,
        updated_entries,
        current_paths,
        &changed_entries,
        &expected_changed_hashes,
        zstd_level,
        active_passphrase,
        &mut tracker,
    );

    match write_res {
        Ok((blake3_hex, archive_size, updated_index, files_count)) => {
            // 先完成外置索引临时文件落盘与加密（加密备份严禁明文降级），再原子提交归档与索引
            let staged_index =
                match prepare_index_temp(index_output_path, &updated_index, active_passphrase) {
                    Ok(staged) => staged,
                    Err(err) => {
                        let _ = fs::remove_file(&tmp_path);
                        return Err(err);
                    }
                };
            if let Err(err) = tracker.check_cancelled() {
                let _ = fs::remove_file(&tmp_path);
                if let Some((ref idx_tmp, _)) = staged_index {
                    let _ = fs::remove_file(idx_tmp);
                }
                return Err(err);
            }
            if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
                let _ = fs::remove_file(&tmp_path);
                if let Some((ref idx_tmp, _)) = staged_index {
                    let _ = fs::remove_file(idx_tmp);
                }
                return Err(err);
            }
            if let Some((idx_tmp, idx_dst)) = staged_index {
                if let Err(err) = atomic_replace_file(&idx_tmp, &idx_dst) {
                    let _ = fs::remove_file(&idx_tmp);
                    return Err(err);
                }
            }

            tracker.finish();
            let elapsed_ms = started_at.elapsed().as_millis() as u64;
            let avg_speed = compute_avg_speed(total_scanned_bytes, elapsed_ms);
            Ok(IncrementalBackupResult {
                ok: true,
                archive_path: Some(output_path.to_string()),
                archive_size: Some(archive_size),
                blake3: Some(blake3_hex),
                encrypted: Some(encrypted),
                files_count: Some(files_count),
                skipped_files: Some(skipped_files),
                total_scanned_files: Some(total_scanned_files),
                saved_bytes: Some(saved_bytes),
                elapsed_ms: Some(elapsed_ms),
                avg_speed_bytes_per_sec: Some(avg_speed),
                is_incremental: Some(is_incremental),
                error: None,
                cancelled: None,
            })
        }
        Err(err) => {
            let _ = fs::remove_file(&tmp_path);
            Err(err)
        }
    }
}

/// 判断单个文件是否满足增量比对零读盘快路径条件。
///
/// 为彻底防范“同大小同秒”改写及低精度时间戳文件系统（1~2 秒粒度）竞态，仅当同时满足以下条件时返回 `true`：
/// 1. 字节大小、秒级与纳秒级 `mtime` 完全一致且 `mtime_secs > 0`；
/// 2. 基线与当前均具备有效扫描时间戳，且文件 `mtime_secs` 早于两者至少 2 秒；
/// 3. Unix 平台上 `inode` 与 `ctime`（秒与纳秒）完全一致。
/// 任一条件不满足（包括历史无纳秒字段索引）时安全回落慢路径计算 BLAKE3 核验内容。
fn can_use_fast_path(
    base_entry: &FileIndexEntry,
    entry: &PlannedEntry,
    base_scan_started_secs: Option<u64>,
    current_scan_started_secs: u64,
) -> bool {
    if base_entry.size != entry.size
        || base_entry.mtime_secs != entry.mtime_secs
        || entry.mtime_secs == 0
    {
        return false;
    }
    if base_entry.mtime_nanos != Some(entry.mtime_nanos) {
        return false;
    }
    let Some(base_scan_secs) = base_scan_started_secs else {
        return false;
    };
    if entry.mtime_secs.saturating_add(2) > base_scan_secs
        || entry.mtime_secs.saturating_add(2) > current_scan_started_secs
    {
        return false;
    }
    if entry.inode.is_some()
        && (base_entry.inode != entry.inode
            || base_entry.ctime_secs != entry.ctime_secs
            || base_entry.ctime_nanos != entry.ctime_nanos)
    {
        return false;
    }
    true
}

/// 首次增量备份单遍流式写入临时 CBK1 归档：边打包边计算每个文件的 BLAKE3 摘要并校验前后一致性，
/// 在 tar 末尾追加 `incremental_delta.json`，彻底省去整包二次读盘。
#[allow(clippy::too_many_arguments)]
fn write_first_incremental_single_pass(
    tmp_path: &Path,
    manifest_bytes: &[u8],
    all_planned: &[PlannedEntry],
    archive_id: &str,
    scan_started_secs: u64,
    scope_fingerprint: &str,
    zstd_level: i32,
    passphrase: Option<&str>,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<(String, u64, u64, BackupIndex)> {
    let file = File::create(tmp_path)?;
    let buf_writer = BufWriter::with_capacity(OUTPUT_BUF_SIZE, file);
    let mut hashing_writer = HashingWriter::new(buf_writer);

    let header = if passphrase.is_some() {
        ArchiveHeader::encrypted_random()
    } else {
        ArchiveHeader::plain()
    };
    header.write_to(&mut hashing_writer)?;

    let payload_writer = if let Some(pass) = passphrase {
        let salt = header
            .salt
            .ok_or_else(|| CoreError::Internal("missing salt for encrypted backup".into()))?;
        let base_nonce = header
            .base_nonce
            .ok_or_else(|| CoreError::Internal("missing nonce for encrypted backup".into()))?;
        let key = derive_key(pass, &salt);
        PayloadWriter::Encrypted(EncryptingWriter::new(
            hashing_writer,
            &key,
            header.flags,
            base_nonce,
        ))
    } else {
        PayloadWriter::Plain(hashing_writer)
    };

    // 与 archive.rs 对齐：极速模式（level == 1）启用 zstd 负加速等级 -3，线程数遵循本进程额度
    let encoder_level = if zstd_level == 1 { -3 } else { zstd_level };
    let mut zstd_encoder = zstd::stream::write::Encoder::new(payload_writer, encoder_level)
        .map_err(|e| CoreError::Io(format!("failed to initialize zstd encoder: {}", e)))?;
    if let Some(workers) = crate::archive::compression_workers() {
        let _ = zstd_encoder.multithread(workers);
    }

    let mut tar_builder = tar::Builder::new(zstd_encoder);

    // 1. 写入 manifest.json
    tracker.check_cancelled()?;
    let mut manifest_header = tar::Header::new_gnu();
    manifest_header.set_size(manifest_bytes.len() as u64);
    manifest_header.set_mode(0o644);
    manifest_header.set_cksum();
    tar_builder.append_data(&mut manifest_header, MANIFEST_ENTRY_PATH, manifest_bytes)?;
    tracker.advance(manifest_bytes.len() as u64)?;

    // 2. 单遍流式写入所有目录与文件，并收集每个实际落包文件的 BLAKE3 摘要与验证快照
    let mut updated_entries: Vec<FileIndexEntry> = Vec::with_capacity(all_planned.len());
    let mut files_count: u64 = 0;

    for entry in all_planned {
        tracker.check_cancelled()?;
        if entry.is_dir {
            let mut dir_header = tar::Header::new_gnu();
            dir_header.set_entry_type(tar::EntryType::Directory);
            dir_header.set_size(0);
            dir_header.set_mode(0o755);
            dir_header.set_cksum();
            tar_builder.append_data(&mut dir_header, &entry.archive_path, io::empty())?;
        } else if let Some((file_blake3, verified_identity)) = append_file_with_progress_and_hash(
            &mut tar_builder,
            &entry.source_path,
            &entry.archive_path,
            entry.snapshot_identity(),
            COPY_BUF_SIZE,
            tracker,
        )? {
            updated_entries.push(FileIndexEntry::from_snapshot(
                entry.archive_path.clone(),
                file_blake3,
                verified_identity,
            ));
            files_count = files_count.saturating_add(1);
        }
    }

    // 3. 在 tar 末尾追加 incremental_delta.json（与 restore_incremental_chain 完整兼容）
    tracker.check_cancelled()?;
    let updated_index = BackupIndex {
        schema_version: 1,
        archive_id: archive_id.to_string(),
        parent_archive_id: None,
        entries: updated_entries,
        scan_started_secs: Some(scan_started_secs),
        scope_fingerprint: Some(scope_fingerprint.to_string()),
    };
    let delta = IncrementalDelta {
        base_archive_id: None,
        deleted_paths: Vec::new(),
        updated_index: updated_index.clone(),
    };
    let delta_json = serde_json::to_string(&delta)?;
    let delta_bytes = delta_json.as_bytes();
    let mut delta_header = tar::Header::new_gnu();
    delta_header.set_size(delta_bytes.len() as u64);
    delta_header.set_mode(0o644);
    delta_header.set_cksum();
    tar_builder.append_data(&mut delta_header, INCREMENTAL_DELTA_ENTRY_PATH, delta_bytes)?;

    let zstd_encoder = tar_builder.into_inner()?;
    let payload_writer = zstd_encoder.finish()?;
    let hashing_writer = payload_writer.finish()?;
    let (mut buf_writer, blake3_hex, archive_size) = hashing_writer.into_inner_and_hash()?;
    buf_writer.flush()?;
    let raw_file = buf_writer
        .into_inner()
        .map_err(|e| CoreError::Io(e.to_string()))?;
    raw_file.sync_all()?;

    Ok((blake3_hex, archive_size, files_count, updated_index))
}

/// 将清单、所有经二次内容核验的变更文件与最终 `incremental_delta.json` 写入临时 CBK1 归档。
///
/// 写入每个变更文件时会同步重算 BLAKE3 并核对与比对阶段一致，且验证读取前后元数据未发生变更；
/// 若任意非可忽略文件消失、无权读取或发生内容篡改/并发写入，立即中止并返回错误，绝不生成残缺索引或误删清单。
#[allow(clippy::too_many_arguments)]
fn write_incremental_to_temp(
    tmp_path: &Path,
    manifest_bytes: &[u8],
    archive_id: &str,
    base_archive_id: Option<&str>,
    scan_started_secs: u64,
    scope_fingerprint: &str,
    base_map: &BTreeMap<String, FileIndexEntry>,
    mut updated_entries: Vec<FileIndexEntry>,
    mut current_paths: HashSet<String>,
    changed_entries: &[PlannedEntry],
    expected_changed_hashes: &HashMap<String, String>,
    zstd_level: i32,
    passphrase: Option<&str>,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<(String, u64, BackupIndex, u64)> {
    let file = File::create(tmp_path)?;
    let buf_writer = BufWriter::with_capacity(OUTPUT_BUF_SIZE, file);
    let mut hashing_writer = HashingWriter::new(buf_writer);

    let header = if passphrase.is_some() {
        ArchiveHeader::encrypted_random()
    } else {
        ArchiveHeader::plain()
    };
    header.write_to(&mut hashing_writer)?;

    let payload_writer = if let Some(pass) = passphrase {
        let salt = header
            .salt
            .ok_or_else(|| CoreError::Internal("missing salt for encrypted backup".into()))?;
        let base_nonce = header
            .base_nonce
            .ok_or_else(|| CoreError::Internal("missing nonce for encrypted backup".into()))?;
        let key = derive_key(pass, &salt);
        PayloadWriter::Encrypted(EncryptingWriter::new(
            hashing_writer,
            &key,
            header.flags,
            base_nonce,
        ))
    } else {
        PayloadWriter::Plain(hashing_writer)
    };

    // 与 archive.rs 对齐：极速模式（level == 1）启用 zstd 负加速等级 -3，线程数遵循本进程额度
    let encoder_level = if zstd_level == 1 { -3 } else { zstd_level };
    let mut zstd_encoder = zstd::stream::write::Encoder::new(payload_writer, encoder_level)
        .map_err(|e| CoreError::Io(format!("failed to initialize zstd encoder: {}", e)))?;
    if let Some(workers) = crate::archive::compression_workers() {
        let _ = zstd_encoder.multithread(workers);
    }

    let mut tar_builder = tar::Builder::new(zstd_encoder);

    // 写入 manifest.json
    tracker.check_cancelled()?;
    let mut manifest_header = tar::Header::new_gnu();
    manifest_header.set_size(manifest_bytes.len() as u64);
    manifest_header.set_mode(0o644);
    manifest_header.set_cksum();
    tar_builder.append_data(&mut manifest_header, MANIFEST_ENTRY_PATH, manifest_bytes)?;
    tracker.advance(manifest_bytes.len() as u64)?;

    // 写入变更文件与目录条目，边写边重算 BLAKE3 校验与比对阶段完全一致
    let mut skipped_during_pack: HashSet<String> = HashSet::new();
    let mut files_written: u64 = 0;
    for entry in changed_entries {
        tracker.check_cancelled()?;
        if entry.is_dir {
            let mut dir_header = tar::Header::new_gnu();
            dir_header.set_entry_type(tar::EntryType::Directory);
            dir_header.set_size(0);
            dir_header.set_mode(0o755);
            dir_header.set_cksum();
            tar_builder.append_data(&mut dir_header, &entry.archive_path, io::empty())?;
        } else if let Some((packed_blake3, verified_id)) = append_file_with_progress_and_hash(
            &mut tar_builder,
            &entry.source_path,
            &entry.archive_path,
            entry.snapshot_identity(),
            COPY_BUF_SIZE,
            tracker,
        )? {
            if let Some(expected_hash) = expected_changed_hashes.get(&entry.archive_path) {
                if &packed_blake3 != expected_hash {
                    if is_lenient_source_path(&entry.archive_path) {
                        // 私有数据可能在比对与实际打包之间继续变化，以最终实际写入内容刷新索引而不回滚整包。
                        if let Some(updated) = updated_entries
                            .iter_mut()
                            .find(|item| item.path == entry.archive_path)
                        {
                            *updated = FileIndexEntry::from_snapshot(
                                entry.archive_path.clone(),
                                packed_blake3.clone(),
                                verified_id,
                            );
                        }
                    } else {
                        return Err(CoreError::source_unstable(&entry.archive_path));
                    }
                }
            }
            files_written = files_written.saturating_add(1);
        } else if base_map.contains_key(&entry.archive_path)
            && !is_lenient_source_path(&entry.archive_path)
        {
            return Err(CoreError::source_unstable(&entry.archive_path));
        } else {
            // 文件在打包前消失或暂时不可读时跳过；索引按旧行为据实际落包集合更新。
            skipped_during_pack.insert(entry.archive_path.clone());
        }
    }

    if !skipped_during_pack.is_empty() {
        // 复用旧索引规则：实际未读入新归档的文件从当前索引移除，并参与基线删除清单。
        updated_entries.retain(|item| !skipped_during_pack.contains(&item.path));
        current_paths.retain(|path| !skipped_during_pack.contains(path));
    }

    let mut deleted_paths: Vec<String> = base_map
        .keys()
        .filter(|p| !current_paths.contains(*p))
        .cloned()
        .collect();
    deleted_paths.sort();

    let updated_index = BackupIndex {
        schema_version: 1,
        archive_id: archive_id.to_string(),
        parent_archive_id: base_archive_id.map(str::to_string),
        entries: updated_entries,
        scan_started_secs: Some(scan_started_secs),
        scope_fingerprint: Some(scope_fingerprint.to_string()),
    };
    let delta = IncrementalDelta {
        base_archive_id: base_archive_id.map(str::to_string),
        deleted_paths,
        updated_index: updated_index.clone(),
    };
    let delta_json = serde_json::to_string(&delta)?;
    let delta_bytes = delta_json.as_bytes();

    // 在 tar 末尾追加 incremental_delta.json，确保与实际落包集合一致
    tracker.check_cancelled()?;
    let mut delta_header = tar::Header::new_gnu();
    delta_header.set_size(delta_bytes.len() as u64);
    delta_header.set_mode(0o644);
    delta_header.set_cksum();
    tar_builder.append_data(&mut delta_header, INCREMENTAL_DELTA_ENTRY_PATH, delta_bytes)?;
    tracker.advance(delta_bytes.len() as u64)?;

    let zstd_encoder = tar_builder.into_inner()?;
    let payload_writer = zstd_encoder.finish()?;
    let hashing_writer = payload_writer.finish()?;
    let (mut buf_writer, blake3_hex, archive_size) = hashing_writer.into_inner_and_hash()?;
    buf_writer.flush()?;
    let raw_file = buf_writer
        .into_inner()
        .map_err(|e| CoreError::Io(e.to_string()))?;
    raw_file.sync_all()?;

    Ok((blake3_hex, archive_size, updated_index, files_written))
}

/// 按顺序回放增量归档链（`[base.cbak, inc1.cbak, ...]`）以还原目标目录至最终状态。
///
/// 每个增量层在解包新增/更新文件后，会依据 `incremental_delta.json` 中的 `deletedPaths`
/// 安全删除已被移除的旧文件（内置路径穿越防护，绝不触及 `target_dir` 外部路径）。
pub fn restore_incremental_chain(
    chain_archive_paths: &[String],
    target_dir: &str,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<IncrementalRestoreResult> {
    if chain_archive_paths.is_empty() {
        return Err(CoreError::InvalidArgument(
            "chain_archive_paths must not be empty".to_string(),
        ));
    }
    if target_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "target_dir must not be empty".to_string(),
        ));
    }

    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let mut total_archive_bytes: u64 = 0;
    for path_str in chain_archive_paths {
        let meta = fs::metadata(path_str)?;
        total_archive_bytes = total_archive_bytes.saturating_add(meta.len());
    }

    let target_root = Path::new(target_dir);
    fs::create_dir_all(target_root)?;

    let mut tracker = ProgressTracker::new(total_archive_bytes, cancel_checker, callback);
    let mut files_restored: u64 = 0;
    let mut bytes_restored: u64 = 0;
    let mut deleted_applied: u64 = 0;
    let mut latest_manifest: Option<String> = None;
    let mut copy_buf = vec![0u8; COPY_BUF_SIZE];

    for archive_path in chain_archive_paths {
        tracker.check_cancelled()?;
        let file = File::open(archive_path)?;
        let mut delta_for_layer: Option<IncrementalDelta> = None;

        {
            let mut tracking_reader = TrackingReader {
                inner: BufReader::with_capacity(COPY_BUF_SIZE, file),
                tracker: &mut tracker,
            };
            let header = ArchiveHeader::read_from(&mut tracking_reader)?;
            let encrypted = header.is_encrypted();
            let payload_reader = build_payload_reader(&mut tracking_reader, &header, passphrase)?;
            let zstd_decoder = zstd::stream::read::Decoder::new(payload_reader)
                .map_err(|e| map_decode_io_error(e, encrypted))?;
            let mut archive = tar::Archive::new(zstd_decoder);

            let entries = archive
                .entries()
                .map_err(|e| map_decode_io_error(e, encrypted))?;

            for entry_res in entries {
                let mut entry = entry_res.map_err(|e| map_decode_io_error(e, encrypted))?;
                let raw_path = entry
                    .path()
                    .map_err(|e| map_decode_io_error(e, encrypted))?
                    .to_string_lossy()
                    .replace('\\', "/");

                if raw_path == MANIFEST_ENTRY_PATH {
                    // 使用 read_bounded_io 保留底层 PermissionDenied/InvalidData 类型。
                    let bytes =
                        read_bounded_io(&mut entry, MAX_MANIFEST_BYTES, MANIFEST_ENTRY_PATH)
                            .map_err(|e| map_decode_io_error(e, encrypted))?;
                    latest_manifest = Some(String::from_utf8(bytes)?);
                    continue;
                }
                if raw_path == INCREMENTAL_DELTA_ENTRY_PATH {
                    let bytes = read_bounded_io(
                        &mut entry,
                        MAX_DELTA_BYTES,
                        INCREMENTAL_DELTA_ENTRY_PATH,
                    )
                    .map_err(|e| map_decode_io_error(e, encrypted))?;
                    let text = String::from_utf8(bytes)?;
                    delta_for_layer = Some(serde_json::from_str(&text)?);
                    continue;
                }

                let safe_rel = sanitize_relative_path(&raw_path)?;
                if safe_rel.as_os_str().is_empty() {
                    continue;
                }
                let entry_type = entry.header().entry_type();
                if entry_type.is_dir() {
                    ensure_dir_no_symlink(target_root, &safe_rel)?;
                } else if entry_type.is_file() {
                    let file = create_file_no_symlink(target_root, &safe_rel)?;
                    let mut out_file = BufWriter::with_capacity(COPY_BUF_SIZE, file);
                    loop {
                        let n = entry
                            .read(&mut copy_buf)
                            .map_err(|e| map_decode_io_error(e, encrypted))?;
                        if n == 0 {
                            break;
                        }
                        out_file.write_all(&copy_buf[..n])?;
                        bytes_restored = bytes_restored.saturating_add(n as u64);
                    }
                    out_file.flush()?;
                    files_restored = files_restored.saturating_add(1);
                }
            }

            let mut zstd_decoder = archive.into_inner();
            let mut sink = [0u8; 4096];
            while zstd_decoder
                .read(&mut sink)
                .map_err(|e| map_decode_io_error(e, encrypted))?
                > 0
            {}
            let mut payload_reader = zstd_decoder.finish().into_inner();
            if let PayloadReader::Encrypted(ref mut dec) = payload_reader {
                dec.drain_to_end()
                    .map_err(|e| map_decode_io_error(e, encrypted))?;
            }
        }

        // 应用本层删除清单，严格校验相对路径并拒绝跟随符号链接删除目标目录外文件
        if let Some(delta) = delta_for_layer {
            for deleted_rel in &delta.deleted_paths {
                let safe_rel = sanitize_relative_path(deleted_rel)?;
                if safe_rel.as_os_str().is_empty() {
                    continue;
                }
                if remove_file_no_symlink(target_root, &safe_rel)? {
                    deleted_applied = deleted_applied.saturating_add(1);
                }
            }
        }
    }

    let manifest_json = latest_manifest
        .ok_or_else(|| CoreError::InvalidArchive("archive chain missing manifest.json".into()))?;
    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    let avg_speed = compute_avg_speed(bytes_restored, elapsed_ms);

    Ok(IncrementalRestoreResult {
        ok: true,
        files_restored: Some(files_restored),
        bytes_restored: Some(bytes_restored),
        deleted_applied: Some(deleted_applied),
        manifest_json: Some(manifest_json),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(avg_speed),
        error: None,
        cancelled: None,
    })
}

/// 以流式缓冲计算单个文件的 BLAKE3 十六进制摘要（严格模式，供云端上传/下载校验使用）。
pub(crate) fn compute_file_blake3(
    path: &Path,
    buf: &mut [u8],
    cancel_checker: &CancelChecker,
) -> CoreResult<String> {
    let mut file = File::open(path)?;
    let mut hasher = blake3::Hasher::new();
    loop {
        cancel_checker.check()?;
        let n = file.read(buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize().to_hex().to_string())
}

/// 以流式缓冲计算单个文件的 BLAKE3 十六进制摘要与实际读取字节数；严格路径在读取前后校验文件未发生变更，
/// 应用私有数据尽力路径仅读取有限长度并允许源在过程中继续变化。
///
/// 仅当路径命中明确可忽略的缓存/瞬时文件规则且打开时返回 `NotFound` 时返回 `Ok(None)`；
/// 任何 `PermissionDenied`、常规文件消失、读取中途异常或并发写入均携带脱敏 `archive_path` 返回错误。
#[cfg(test)]
pub(crate) fn compute_file_blake3_tolerant(
    path: &Path,
    archive_path: &str,
    buf: &mut [u8],
    cancel_checker: &CancelChecker,
) -> CoreResult<Option<(String, u64)>> {
    let mut file = match File::open(path) {
        Ok(f) => f,
        Err(e)
            if e.kind() == io::ErrorKind::NotFound
                && is_ignorable_ephemeral_or_cache_path(archive_path) =>
        {
            return Ok(None);
        }
        Err(e) => return Err(CoreError::io_with_path(archive_path, e)),
    };
    let meta_before = file
        .metadata()
        .map_err(|e| CoreError::io_with_path(archive_path, e))?;
    if !meta_before.is_file() {
        return Err(CoreError::io_with_path(
            archive_path,
            io::Error::new(
                io::ErrorKind::InvalidData,
                "source entry is no longer a regular file",
            ),
        ));
    }
    let identity_before = FileSnapshotIdentity::from_metadata(&meta_before);
    let mut hasher = blake3::Hasher::new();
    let mut total_read: u64 = 0;
    loop {
        cancel_checker.check()?;
        let n = file
            .read(buf)
            .map_err(|e| CoreError::io_with_path(archive_path, e))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total_read = total_read.saturating_add(n as u64);
    }
    verify_file_unchanged_after_read(path, archive_path, &file, identity_before, total_read)?;
    Ok(Some((hasher.finalize().to_hex().to_string(), total_read)))
}

/// 增量慢路径专用：核对扫描阶段快照后计算单文件 BLAKE3，并在读取完毕后再次验证磁盘元数据一致。
///
/// 仅对明确可忽略的缓存/瞬时文件在打开前遇到 `NotFound` 时返回 `Ok(None)`；
/// 用 `buf` 读取 `path` 并定期查询 `cancel_checker`。成功返回摘要和已验证的身份；
/// 已观察源的身份变化或缺失通过 `archive_path` 触发有限重扫，权限和普通 I/O 错误直接上报。
fn compute_file_blake3_verified(
    path: &Path,
    archive_path: &str,
    expected_identity: FileSnapshotIdentity,
    buf: &mut [u8],
    cancel_checker: &CancelChecker,
) -> CoreResult<Option<(String, FileSnapshotIdentity)>> {
    let relaxed = is_lenient_source_path(archive_path);
    let file = match File::open(path) {
        Ok(f) => f,
        Err(e)
            if relaxed
                && matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(None);
        }
        Err(e)
            if e.kind() == io::ErrorKind::NotFound
                && is_ignorable_ephemeral_or_cache_path(archive_path) =>
        {
            return Ok(None);
        }
        Err(e) => return Err(CoreError::observed_source_io(archive_path, e)),
    };
    let meta_before = match file.metadata() {
        Ok(meta) => meta,
        Err(error)
            if relaxed
                && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(None);
        }
        Err(error) => return Err(CoreError::observed_source_io(archive_path, error)),
    };
    let identity_before = FileSnapshotIdentity::from_metadata(&meta_before);
    if !meta_before.is_file() || (!relaxed && identity_before != expected_identity) {
        if relaxed {
            return Ok(None);
        }
        return Err(CoreError::source_unstable(archive_path));
    }
    // 只散列本轮扫描确认的长度，持续增长留给读后校验处理，避免追读活跃日志。
    let read_size = if relaxed {
        identity_before.size.min(expected_identity.size)
    } else {
        identity_before.size
    };
    let mut reader = (&file).take(read_size);
    let mut hasher = blake3::Hasher::new();
    let mut total_read: u64 = 0;
    loop {
        cancel_checker.check()?;
        let n = match reader.read(buf) {
            Ok(n) => n,
            Err(error)
                if is_lenient_source_path(archive_path)
                    && matches!(
                        error.kind(),
                        io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied
                    ) =>
            {
                // 与历史逻辑一致，读取中临时消失或拒绝访问时丢弃当前摘要并跳过该文件。
                return Ok(None);
            }
            Err(error) => return Err(CoreError::observed_source_io(archive_path, error)),
        };
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total_read = total_read.saturating_add(n as u64);
    }
    verify_file_unchanged_after_read(path, archive_path, &file, identity_before, total_read)?;
    let verified_identity = if relaxed {
        FileSnapshotIdentity {
            size: read_size,
            ..identity_before
        }
    } else {
        identity_before
    };
    Ok(Some((
        hasher.finalize().to_hex().to_string(),
        verified_identity,
    )))
}

/// 加载外置基线增量索引，透明支持既有 `CBK1` 加密索引与历史明文 UTF-8 JSON 索引。
///
/// - 若文件以 `CBK1` 魔数开头，复用 `ArchiveHeader` + `derive_key` + `DecryptingReader` 执行流式 AEAD 解密
///   并排空校验终结帧；缺失口令、口令错误、未加密伪造头或密文损坏一律返回 `CoreError::AuthFailed` 或
///   `CoreError::InvalidArchive`，严禁静默降级为无基线全量备份。
/// - 若文件不以 `CBK1` 开头，则按历史明文显式 UTF-8 JSON 解析（受 `MAX_DELTA_BYTES` 上限保护），
///   兼容旧版已存在的明文索引文件并在下次加密备份时平滑升级为加密外置索引。
///
/// # 参数
/// - `base_index_path`: 调用方提供的上一次外置索引文件路径（或内联 JSON 字符串）。
/// - `active_passphrase`: 当前备份会话的有效口令（严禁输出到日志或错误文本）。
///
/// # 返回
/// 加载成功返回 `Ok(Some(BackupIndex))`，未提供或路径不存在时返回 `Ok(None)`，认证/格式/I/O 错误上抛。
fn load_base_index(
    base_index_path: Option<&str>,
    active_passphrase: Option<&str>,
) -> CoreResult<Option<BackupIndex>> {
    let Some(raw_spec) = base_index_path.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    let candidate = Path::new(raw_spec);
    if !candidate.exists() {
        if raw_spec.starts_with('{') && raw_spec.ends_with('}') {
            return Ok(Some(serde_json::from_str(raw_spec)?));
        }
        return Ok(None);
    }

    let raw_bytes = read_file_bounded(candidate, MAX_ENCRYPTED_INDEX_BYTES, "base_index")?;
    if raw_bytes.starts_with(&CBK1_MAGIC) {
        let mut cursor = Cursor::new(raw_bytes);
        let header = ArchiveHeader::read_from(&mut cursor)?;
        if !header.is_encrypted() {
            return Err(CoreError::InvalidArchive(
                "unexpected unencrypted CBK1 header in incremental index".into(),
            ));
        }
        let pass = active_passphrase.filter(|p| !p.is_empty()).ok_or_else(|| {
            CoreError::AuthFailed("passphrase required for encrypted incremental index".into())
        })?;
        let salt = header.salt.ok_or_else(|| {
            CoreError::InvalidArchive("missing salt in encrypted incremental index".into())
        })?;
        let base_nonce = header.base_nonce.ok_or_else(|| {
            CoreError::InvalidArchive("missing nonce in encrypted incremental index".into())
        })?;
        let key = derive_key(pass, &salt);
        let mut dec = DecryptingReader::new(cursor, &key, header.flags, base_nonce);
        let plain_bytes = read_bounded_io(&mut dec, MAX_DELTA_BYTES, "base_index")
            .map_err(|e| map_decode_io_error(e, true))?;
        dec.drain_to_end()
            .map_err(|e| map_decode_io_error(e, true))?;
        let text = String::from_utf8(plain_bytes)?;
        return Ok(Some(serde_json::from_str(&text)?));
    }

    // 兼容历史明文 UTF-8 JSON 外置索引（严格校验明文大小上限，损坏时不静默忽略）
    if raw_bytes.len() as u64 > MAX_DELTA_BYTES {
        return Err(CoreError::InvalidArchive(format!(
            "base_index exceeds maximum allowed size ({} bytes)",
            MAX_DELTA_BYTES
        )));
    }
    let text = String::from_utf8(raw_bytes)?;
    Ok(Some(serde_json::from_str(&text)?))
}

/// 将索引对象写入 `<index_output_path>.tmp` 并刷盘，准备原子提交至目标路径。
///
/// - 当 `passphrase` 非空（加密备份）时，必须使用项目既有 `CBK1` 分帧 ChaCha20-Poly1305 封装
///   （`ArchiveHeader::encrypted_random` + `derive_key` + `EncryptingWriter`）加密显式 UTF-8 JSON，
///   严禁以明文落盘或静默降级。
/// - 当 `passphrase` 为空（明文备份）时，直接写入显式 UTF-8 JSON。
/// - 任意写入、加密或刷盘失败都会自动清理 `.tmp` 文件并向上返回错误。
///
/// # 参数
/// - `index_output_path`: 外置索引最终输出路径；为空白时返回 `Ok(None)`。
/// - `index`: 待持久化的 `BackupIndex` 快照。
/// - `passphrase`: 可选加密口令（严禁输出到日志）。
///
/// # 返回
/// 若需要落盘则返回 `Ok(Some((tmp_path, dst_path)))` 供调用方原子重命名提交。
fn prepare_index_temp(
    index_output_path: &str,
    index: &BackupIndex,
    passphrase: Option<&str>,
) -> CoreResult<Option<(PathBuf, PathBuf)>> {
    let trimmed = index_output_path.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    let dst = Path::new(trimmed);
    if let Some(parent) = dst.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp = PathBuf::from(format!("{}.tmp", trimmed));
    let _ = fs::remove_file(&tmp);

    let json_bytes = serde_json::to_vec_pretty(index)?;
    let write_res: CoreResult<()> = (|| {
        if let Some(pass) = passphrase.filter(|p| !p.is_empty()) {
            let header = ArchiveHeader::encrypted_random();
            let salt = header
                .salt
                .ok_or_else(|| CoreError::Internal("missing salt for encrypted index".into()))?;
            let base_nonce = header
                .base_nonce
                .ok_or_else(|| CoreError::Internal("missing nonce for encrypted index".into()))?;
            let key = derive_key(pass, &salt);

            let file = File::create(&tmp)?;
            let mut writer = BufWriter::new(file);
            header.write_to(&mut writer)?;
            let mut enc = EncryptingWriter::new(writer, &key, header.flags, base_nonce);
            enc.write_all(&json_bytes)?;
            let mut writer = enc.finish()?;
            writer.flush()?;
            let raw_file = writer
                .into_inner()
                .map_err(|e| CoreError::Io(e.to_string()))?;
            raw_file.sync_all()?;
        } else {
            let mut f = File::create(&tmp)?;
            f.write_all(&json_bytes)?;
            f.sync_all()?;
        }
        Ok(())
    })();

    if let Err(err) = write_res {
        let _ = fs::remove_file(&tmp);
        return Err(err);
    }
    Ok(Some((tmp, dst.to_path_buf())))
}

/// 根据处理总字节与耗时毫秒数估算平均吞吐速率（字节/秒）。
pub(crate) fn compute_avg_speed(bytes: u64, elapsed_ms: u64) -> u64 {
    if elapsed_ms == 0 {
        bytes.saturating_mul(1000)
    } else {
        ((bytes as u128).saturating_mul(1000) / (elapsed_ms as u128)) as u64
    }
}

/// 通过正常备份入口的阶段回调模拟源文件轮转，验证归档、外置索引和删除记录始终对应。
#[cfg(test)]
mod live_input_tests {
    use super::*;
    use crate::progress::NoopProgressCallback;
    use tempfile::tempdir;

    /// 首次收到指定阶段时同步触发一次磁盘改动，避免依赖线程调度或睡眠模拟竞态。
    struct ChangeOnStage<F> {
        /// 执行改动的比较或打包阶段。
        stage: &'static str,
        /// 消耗后即移除的测试操作。
        change: Option<F>,
    }

    impl<F: FnOnce()> ProgressCallback for ChangeOnStage<F> {
        /// 无阶段的回调只携带统计数据，测试按阶段触发改动，因此直接返回。
        fn on_progress(&mut self, _: i32, _: i32, _: u64, _: u64, _: u64) {}

        /// 收到目标阶段时在当前线程执行文件操作，后续进度不会重复触发。
        fn on_stage_progress(&mut self, stage: &str, _: i32, _: i32, _: u64, _: u64, _: u64) {
            if self.stage == stage {
                if let Some(change) = self.change.take() {
                    change();
                }
            }
        }
    }

    /// 用临时目录中的源与可选基线调用实际增量入口，将归档和 UTF-8 索引写入指定位置。
    /// `progress` 可在扫描后修改文件，返回生产接口的结果或错误。
    fn backup(
        source: &Path,
        base: Option<&Path>,
        archive: &Path,
        index: &Path,
        progress: &mut dyn ProgressCallback,
    ) -> CoreResult<IncrementalBackupResult> {
        create_incremental_backup(
            "{}",
            &[source.to_str().unwrap().to_owned()],
            &["data_ce".to_string()],
            base.map(|path| path.to_str().unwrap()),
            archive.to_str().unwrap(),
            index.to_str().unwrap(),
            1,
            None,
            "",
            progress,
        )
    }

    /// 在首次扫描后及后续比较后改写同一文件，验证归档与索引精确对应扫描长度内实际写入的版本前缀。
    #[test]
    fn incremental_indexes_the_packed_scanned_length_prefix() {
        let temp = tempdir().unwrap();
        let root = temp.path();
        let source = root.join("src");
        fs::create_dir_all(source.join(".vfs")).unwrap();
        let path = source.join(".vfs/fs.bin");
        fs::write(&path, b"scan").unwrap();
        let mut chain = Vec::new();
        let base_index = root.join("base.json");
        let inc_index = root.join("inc.json");

        for (archive_name, index, base, version) in [
            ("base.cbak", &base_index, None, "base version"),
            (
                "inc.cbak",
                &inc_index,
                Some(base_index.as_path()),
                "final packed version",
            ),
        ] {
            if base.is_some() {
                // 和基线等长，强制慢路径比较。旧版索引缺少扫描时刻也必须支持。
                fs::write(&path, b"diff version").unwrap();
                let mut legacy: BackupIndex =
                    serde_json::from_slice(&fs::read(&base_index).unwrap()).unwrap();
                legacy.scan_started_secs = None;
                fs::write(&base_index, serde_json::to_vec(&legacy).unwrap()).unwrap();
            }
            let scanned_len = fs::metadata(&path).unwrap().len() as usize;
            let expected = &version.as_bytes()[..version.len().min(scanned_len)];
            let archive = root.join(archive_name);
            let mut change = ChangeOnStage {
                stage: "packing",
                change: Some(|| fs::write(&path, version.as_bytes()).unwrap()),
            };
            let result = backup(&source, base, &archive, index, &mut change).unwrap();
            assert!(change.change.is_none());
            assert_eq!(result.files_count, Some(1));
            let stored: BackupIndex = serde_json::from_slice(&fs::read(index).unwrap()).unwrap();
            assert_eq!(stored.entries.len(), 1);
            assert_eq!(stored.entries[0].path, "data_ce/.vfs/fs.bin");
            assert_eq!(stored.entries[0].size, expected.len() as u64);
            assert_eq!(
                stored.entries[0].blake3,
                blake3::hash(expected).to_hex().as_str()
            );

            chain.push(archive.to_str().unwrap().to_owned());
            let restored = root.join(format!("restored-{archive_name}"));
            let replay = restore_incremental_chain(
                &chain,
                restored.to_str().unwrap(),
                None,
                "",
                &mut NoopProgressCallback,
            )
            .unwrap();
            assert_eq!(replay.deleted_applied, Some(0));
            assert_eq!(
                fs::read(restored.join("data_ce/.vfs/fs.bin")).unwrap(),
                expected
            );
        }
    }

    /// 基线文件在比较或打包前消失时，验证新索引与增量删除清单按实际落包集合更新。
    #[test]
    fn incremental_records_deletion_when_baseline_file_is_skipped() {
        for stage in ["comparing", "packing"] {
            let temp = tempdir().unwrap();
            let root = temp.path();
            let source = root.join("src");
            fs::create_dir(&source).unwrap();
            let path = source.join("state.tmp");
            fs::write(&path, b"old").unwrap();
            let archive = root.join("base.cbak");
            let index = root.join("base.json");
            backup(&source, None, &archive, &index, &mut NoopProgressCallback).unwrap();
            let mut baseline: BackupIndex =
                serde_json::from_slice(&fs::read(&index).unwrap()).unwrap();
            baseline.scan_started_secs = None;
            fs::write(&index, serde_json::to_vec(&baseline).unwrap()).unwrap();
            fs::write(&path, b"changed before disappearance").unwrap();

            let inc_archive = root.join("inc.cbak");
            let mut change = ChangeOnStage {
                stage,
                change: Some(|| fs::remove_file(&path).unwrap()),
            };
            let result = backup(&source, Some(&index), &inc_archive, &index, &mut change).unwrap();
            assert!(change.change.is_none());
            assert_eq!(result.files_count, Some(0));
            assert!(!path.exists());
            assert!(inc_archive.is_file());
            assert!(!root.join("inc.cbak.tmp").exists());

            let stored: BackupIndex = serde_json::from_slice(&fs::read(&index).unwrap()).unwrap();
            assert!(stored.entries.is_empty());
            let restored = root.join("restored");
            let replay = restore_incremental_chain(
                &[
                    archive.to_str().unwrap().to_owned(),
                    inc_archive.to_str().unwrap().to_owned(),
                ],
                restored.to_str().unwrap(),
                None,
                "",
                &mut NoopProgressCallback,
            )
            .unwrap();
            assert_eq!(replay.deleted_applied, Some(1));
            assert!(!restored.join("data_ce/state.tmp").exists());
        }
    }

    /// 轮转发生在扫描结束后时，本轮只按旧路径生成删除记录；新文件在下一次扫描中进入备份。
    #[test]
    fn incremental_defers_unscanned_rotated_database_log_until_next_scan() {
        let temp = tempdir().unwrap();
        let root = temp.path();
        let source = root.join("src");
        let db = source.join("app_hk_db");
        fs::create_dir_all(&db).unwrap();
        let old = db.join("000259.log");
        let replacement = db.join("000260.log");
        let base = root.join("base.cbak");
        let index = root.join("base.json");
        let output = root.join("inc.cbak");
        let next_index = root.join("inc.json");
        fs::write(&old, b"previous").unwrap();
        backup(&source, None, &base, &index, &mut NoopProgressCallback).unwrap();
        let baseline = fs::read(&index).unwrap();

        let mut rotate = ChangeOnStage {
            stage: "comparing",
            change: Some(|| {
                fs::remove_file(&old).unwrap();
                fs::write(&replacement, b"next generation").unwrap();
            }),
        };
        let result = backup(&source, Some(&index), &output, &next_index, &mut rotate).unwrap();
        assert!(rotate.change.is_none());
        assert_eq!(result.is_incremental, Some(true));
        assert_eq!(result.files_count, Some(0));
        assert!(!old.exists());
        assert_eq!(fs::read(&replacement).unwrap(), b"next generation");
        assert_eq!(fs::read(&index).unwrap(), baseline);
        assert!(!root.join("inc.cbak.tmp").exists());

        let stored: BackupIndex = serde_json::from_slice(&fs::read(&next_index).unwrap()).unwrap();
        assert!(stored.entries.is_empty());
        let restored = root.join("restored-incremental");
        let replay = restore_incremental_chain(
            &[
                base.to_str().unwrap().to_owned(),
                output.to_str().unwrap().to_owned(),
            ],
            restored.to_str().unwrap(),
            None,
            "",
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(replay.deleted_applied, Some(1));
        assert!(!restored.join("data_ce/app_hk_db/000259.log").exists());
        assert!(!restored.join("data_ce/app_hk_db/000260.log").exists());

        let next_full = root.join("next-full.cbak");
        let next_full_index = root.join("next-full.json");
        let next = backup(
            &source,
            None,
            &next_full,
            &next_full_index,
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(next.files_count, Some(1));
        let next_stored: BackupIndex =
            serde_json::from_slice(&fs::read(next_full_index).unwrap()).unwrap();
        assert_eq!(next_stored.entries.len(), 1);
        assert_eq!(next_stored.entries[0].path, "data_ce/app_hk_db/000260.log");
        let next_restored = root.join("restored-next");
        restore_incremental_chain(
            &[next_full.to_str().unwrap().to_owned()],
            next_restored.to_str().unwrap(),
            None,
            "",
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(
            fs::read(next_restored.join("data_ce/app_hk_db/000260.log")).unwrap(),
            b"next generation"
        );
    }

    /// 文件在扫描后改变时，快路径复核失败并读取当前内容，但只将扫描长度内的前缀写入索引与归档。
    #[test]
    fn incremental_fast_path_rechecks_source_and_indexes_read_prefix() {
        let temp = tempdir().unwrap();
        let root = temp.path();
        let source = root.join("src");
        fs::create_dir_all(source.join("app_hk_db")).unwrap();
        let path = source.join("app_hk_db/000259.log");
        fs::write(&path, b"old").unwrap();
        File::options()
            .write(true)
            .open(&path)
            .unwrap()
            .set_modified(UNIX_EPOCH + std::time::Duration::from_secs(1_600_000_000))
            .unwrap();
        let base = root.join("base.json");
        let base_archive = root.join("base.cbak");
        backup(
            &source,
            None,
            &base_archive,
            &base,
            &mut NoopProgressCallback,
        )
        .unwrap();
        let mut change = ChangeOnStage {
            stage: "comparing",
            change: Some(|| fs::write(&path, b"new log entry").unwrap()),
        };
        let index = root.join("inc.json");
        let inc_archive = root.join("inc.cbak");
        let result = backup(&source, Some(&base), &inc_archive, &index, &mut change).unwrap();
        assert!(change.change.is_none());
        assert_eq!(result.files_count, Some(1));
        assert_eq!(result.skipped_files, Some(0));
        let stored: BackupIndex = serde_json::from_slice(&fs::read(index).unwrap()).unwrap();
        assert_eq!(stored.entries.len(), 1);
        assert_eq!(stored.entries[0].size, 3);
        assert_eq!(
            stored.entries[0].blake3,
            blake3::hash(b"new").to_hex().as_str()
        );
        let restored = root.join("restored");
        restore_incremental_chain(
            &[
                base_archive.to_str().unwrap().to_owned(),
                inc_archive.to_str().unwrap().to_owned(),
            ],
            restored.to_str().unwrap(),
            None,
            "",
            &mut NoopProgressCallback,
        )
        .unwrap();
        assert_eq!(
            fs::read(restored.join("data_ce/app_hk_db/000259.log")).unwrap(),
            b"new"
        );
    }
}
