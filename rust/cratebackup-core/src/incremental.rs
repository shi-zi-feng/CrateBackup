//! 基于 BLAKE3 文件指纹的增量备份链与链式还原模块。
//!
//! 通过两级快慢路径实现高效增量扫描：
//! 1. 快路径：比对 `(size, mtime_secs)`，若与基线索引完全一致则直接跳过，零磁盘读取；
//! 2. 慢路径：对新增或时间戳变化的文件以 256 KiB 缓冲计算 BLAKE3，若内容指纹仍与基线一致
//!    同样跳过打包并刷新时间戳索引；仅将真正新增或变更的文件连同 `incremental_delta.json`
//!    打包进 CBK1 容器（多线程 zstd + 可选 ChaCha20-Poly1305 + 全文件 BLAKE3）。

use std::collections::{BTreeMap, HashSet};
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};
use std::time::Instant;

use rayon::prelude::*;
use serde::{Deserialize, Serialize};

use crate::archive::{
    append_file_with_progress, append_file_with_progress_and_hash, atomic_replace_file,
    build_payload_reader, map_decode_io_error, plan_backup_entries_with_options,
    sanitize_relative_path, select_effective_zstd_level, BackupFilterOptions, HashingWriter,
    PayloadReader, PayloadWriter, PlannedEntry, TrackingReader, COPY_BUF_SIZE, MANIFEST_ENTRY_PATH,
    OUTPUT_BUF_SIZE,
};
use crate::crypto::{derive_key, ArchiveHeader, EncryptingWriter};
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
/// - **首次增量（无基线索引）**：采用单遍流式「写 tar 同时算 BLAKE3」管线，彻底消除双倍读盘，
///   并在 tar 末尾追加 `incremental_delta.json`（与 `restore_incremental_chain` 100% 兼容）。
/// - **后续增量（有基线索引）**：使用扫描阶段缓存的 `mtime_secs` 执行零 `stat` 快路径比对，
///   慢路径按批次通过 Rayon 并行计算 BLAKE3 并实时上报 `comparing` 阶段进度。
/// - **瞬时文件容错**：对扫描后消失（`NotFound`）或无权限（`PermissionDenied`）的临时文件安全跳过，
///   不写入 `current_paths`/`updated_entries`（若曾存在于基线，则自动记入 `deleted_paths`）。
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
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    // 1. 加载基线索引（优先识别真实存在的文件路径，仅在路径不存在且形如 JSON 对象时直接解析文本）
    let base_index: Option<BackupIndex> = match base_index_path
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(path_str) if Path::new(path_str).exists() => {
            let raw = read_file_bounded(Path::new(path_str), MAX_DELTA_BYTES, "base_index")?;
            let text = String::from_utf8(raw)?;
            Some(serde_json::from_str(&text)?)
        }
        Some(raw_json) if raw_json.starts_with('{') && raw_json.ends_with('}') => {
            Some(serde_json::from_str(raw_json)?)
        }
        _ => None,
    };
    let is_incremental = base_index.is_some();

    // 2. 多级并行扫描源目录（同时缓存每个文件的 mtime_secs）
    let all_planned =
        plan_backup_entries_with_options(source_paths, archive_entries, filter, &cancel_checker)?;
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

    let active_passphrase = passphrase.filter(|p| !p.is_empty());
    let encrypted = active_passphrase.is_some();

    // 分支 A：首次增量备份（无基线索引）—— 单遍流式打包并同步计算单文件 BLAKE3，避免双倍读盘
    if !is_incremental {
        let zstd_level = select_effective_zstd_level(compression_level, &all_planned);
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
            &all_planned,
            &archive_id,
            zstd_level,
            active_passphrase,
            &mut tracker,
        );

        return match write_res {
            Ok((blake3_hex, archive_size, files_count, updated_index)) => {
                if let Err(err) = tracker.check_cancelled() {
                    let _ = fs::remove_file(&tmp_path);
                    return Err(err);
                }
                if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
                    let _ = fs::remove_file(&tmp_path);
                    return Err(err);
                }
                if !index_output_path.trim().is_empty() {
                    write_index_atomic(index_output_path, &updated_index)?;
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

    // 分支 B：后续增量备份（存在基线索引）—— 快路径零 stat + Rayon 分批并行 BLAKE3 + 实时比对进度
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
    let mut updated_entries: Vec<FileIndexEntry> = Vec::new();
    let mut current_paths: HashSet<String> = HashSet::new();
    let mut skipped_files: u64 = 0;
    let mut saved_bytes: u64 = 0;
    let mut slow_candidates: Vec<PlannedEntry> = Vec::new();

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
                changed_entries.push(entry);
                continue;
            }
            // 快路径：直接复用扫描阶段缓存的 (size, mtime_secs)，零额外 stat() 系统调用
            if let Some(base_entry) = base_map.get(&entry.archive_path) {
                if base_entry.size == entry.size && base_entry.mtime_secs == entry.mtime_secs {
                    current_paths.insert(entry.archive_path.clone());
                    skipped_files = skipped_files.saturating_add(1);
                    saved_bytes = saved_bytes.saturating_add(entry.size);
                    updated_entries.push(base_entry.clone());
                    compare_tracker.advance(entry.size)?;
                    continue;
                }
            }
            slow_candidates.push(entry);
        }

        // 按文件数与字节数切分批次，使用 Rayon 并行计算 BLAKE3，并在每批完成后安全回推进度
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
            let hashed_batch: Vec<CoreResult<Option<(String, u64)>>> = batch_slice
                .par_iter()
                .map(|entry| {
                    let mut local_buf = vec![0u8; HASH_READ_BUF_SIZE];
                    compute_file_blake3_tolerant(
                        &entry.source_path,
                        &entry.archive_path,
                        &mut local_buf,
                        &cancel_checker,
                    )
                })
                .collect();

            for (offset, hash_res) in hashed_batch.into_iter().enumerate() {
                let entry = &slow_candidates[idx + offset];
                let hashed_opt = hash_res?;
                compare_tracker.advance(entry.size)?;

                // 瞬时消失（NotFound）或无权限（PermissionDenied）的临时文件安全跳过，
                // 不加入 current_paths，若基线曾记录该文件将自动归入 deleted_paths。
                let Some((file_blake3, actual_size)) = hashed_opt else {
                    continue;
                };

                current_paths.insert(entry.archive_path.clone());
                if let Some(base_entry) = base_map.get(&entry.archive_path) {
                    if base_entry.blake3 == file_blake3 {
                        skipped_files = skipped_files.saturating_add(1);
                        saved_bytes = saved_bytes.saturating_add(entry.size);
                        updated_entries.push(FileIndexEntry {
                            path: entry.archive_path.clone(),
                            size: actual_size,
                            mtime_secs: entry.mtime_secs,
                            blake3: file_blake3,
                        });
                        continue;
                    }
                }

                updated_entries.push(FileIndexEntry {
                    path: entry.archive_path.clone(),
                    size: actual_size,
                    mtime_secs: entry.mtime_secs,
                    blake3: file_blake3,
                });
                changed_entries.push(PlannedEntry {
                    source_path: entry.source_path.clone(),
                    archive_path: entry.archive_path.clone(),
                    is_dir: false,
                    size: actual_size,
                    mtime_secs: entry.mtime_secs,
                });
            }
            idx = batch_end;
        }
        compare_tracker.emit_now();
    }

    // 3. 打包变更文件后根据实际写入结果生成删除清单与最新索引（瞬时消失文件不得误记为已备份）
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
        &base_map,
        updated_entries,
        current_paths,
        &changed_entries,
        zstd_level,
        active_passphrase,
        &mut tracker,
    );

    match write_res {
        Ok((blake3_hex, archive_size, updated_index, files_count)) => {
            if let Err(err) = tracker.check_cancelled() {
                let _ = fs::remove_file(&tmp_path);
                return Err(err);
            }
            if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
                let _ = fs::remove_file(&tmp_path);
                return Err(err);
            }

            // 原子落盘最新 UTF-8 索引 JSON，供下一次增量备份使用
            if !index_output_path.trim().is_empty() {
                write_index_atomic(index_output_path, &updated_index)?;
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

/// 首次增量备份单遍流式写入临时 CBK1 归档：边打包边计算每个文件的 BLAKE3 摘要，
/// 并在 tar 末尾追加 `incremental_delta.json`，彻底省去整包二次读盘。
fn write_first_incremental_single_pass(
    tmp_path: &Path,
    manifest_bytes: &[u8],
    all_planned: &[PlannedEntry],
    archive_id: &str,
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

    // 与 archive.rs 对齐：极速模式（level == 1）启用 zstd 负加速等级 -3，多线程上限提升至 8 线程
    let encoder_level = if zstd_level == 1 { -3 } else { zstd_level };
    let mut zstd_encoder = zstd::stream::write::Encoder::new(payload_writer, encoder_level)
        .map_err(|e| CoreError::Io(format!("failed to initialize zstd encoder: {}", e)))?;
    let worker_threads = std::thread::available_parallelism()
        .map(|n| n.get().clamp(2, 8) as u32)
        .unwrap_or(2);
    let _ = zstd_encoder.multithread(worker_threads);

    let mut tar_builder = tar::Builder::new(zstd_encoder);

    // 1. 写入 manifest.json
    tracker.check_cancelled()?;
    let mut manifest_header = tar::Header::new_gnu();
    manifest_header.set_size(manifest_bytes.len() as u64);
    manifest_header.set_mode(0o644);
    manifest_header.set_cksum();
    tar_builder.append_data(&mut manifest_header, MANIFEST_ENTRY_PATH, manifest_bytes)?;
    tracker.advance(manifest_bytes.len() as u64)?;

    // 2. 单遍流式写入所有目录与文件，并收集每个实际落包文件的 BLAKE3 摘要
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
        } else if let Some((file_blake3, actual_size)) = append_file_with_progress_and_hash(
            &mut tar_builder,
            &entry.source_path,
            &entry.archive_path,
            entry.size,
            COPY_BUF_SIZE,
            tracker,
        )? {
            updated_entries.push(FileIndexEntry {
                path: entry.archive_path.clone(),
                size: actual_size,
                mtime_secs: entry.mtime_secs,
                blake3: file_blake3,
            });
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

/// 将清单、所有实际写入成功的变更文件与最终 `incremental_delta.json` 写入临时 CBK1 归档。
///
/// 先写入变更文件、再生成 `incremental_delta.json` 并返回修正后的 `updated_index` 与写入文件数，
/// 确保打包期间瞬时消失（`NotFound`）或无权限的文件不会残留在归档内或外部索引中。
#[allow(clippy::too_many_arguments)]
fn write_incremental_to_temp(
    tmp_path: &Path,
    manifest_bytes: &[u8],
    archive_id: &str,
    base_archive_id: Option<&str>,
    base_map: &BTreeMap<String, FileIndexEntry>,
    mut updated_entries: Vec<FileIndexEntry>,
    mut current_paths: HashSet<String>,
    changed_entries: &[PlannedEntry],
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

    // 与 archive.rs 对齐：极速模式（level == 1）启用 zstd 负加速等级 -3，多线程上限提升至 8 线程
    let encoder_level = if zstd_level == 1 { -3 } else { zstd_level };
    let mut zstd_encoder = zstd::stream::write::Encoder::new(payload_writer, encoder_level)
        .map_err(|e| CoreError::Io(format!("failed to initialize zstd encoder: {}", e)))?;
    let worker_threads = std::thread::available_parallelism()
        .map(|n| n.get().clamp(2, 8) as u32)
        .unwrap_or(2);
    let _ = zstd_encoder.multithread(worker_threads);

    let mut tar_builder = tar::Builder::new(zstd_encoder);

    // 写入 manifest.json
    tracker.check_cancelled()?;
    let mut manifest_header = tar::Header::new_gnu();
    manifest_header.set_size(manifest_bytes.len() as u64);
    manifest_header.set_mode(0o644);
    manifest_header.set_cksum();
    tar_builder.append_data(&mut manifest_header, MANIFEST_ENTRY_PATH, manifest_bytes)?;
    tracker.advance(manifest_bytes.len() as u64)?;

    // 写入变更文件与目录条目，记录未能实际落包的文件以便剔除出索引
    let mut copy_buf = vec![0u8; COPY_BUF_SIZE];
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
        } else if append_file_with_progress(
            &mut tar_builder,
            &entry.source_path,
            &entry.archive_path,
            entry.size,
            &mut copy_buf,
            tracker,
        )? {
            files_written = files_written.saturating_add(1);
        } else {
            skipped_during_pack.insert(entry.archive_path.clone());
        }
    }

    if !skipped_during_pack.is_empty() {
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

/// 以流式缓冲计算单个文件的 BLAKE3 十六进制摘要与实际读取字节数，并在读取期间检查取消信号。
///
/// 容忍扫描后瞬时消失（`NotFound`）或无权读取（`PermissionDenied`）的临时文件，遇到时返回 `Ok(None)`；
/// 其他不可忽略的 I/O 错误会携带脱敏后的 `archive_path` 返回，便于故障排查且不泄露敏感信息。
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
                || e.kind() == io::ErrorKind::PermissionDenied =>
        {
            return Ok(None);
        }
        Err(e) => return Err(CoreError::io_with_path(archive_path, e)),
    };
    let mut hasher = blake3::Hasher::new();
    let mut total_read: u64 = 0;
    loop {
        cancel_checker.check()?;
        let n = match file.read(buf) {
            Ok(n) => n,
            Err(e)
                if e.kind() == io::ErrorKind::NotFound
                    || e.kind() == io::ErrorKind::PermissionDenied =>
            {
                return Ok(None);
            }
            Err(e) => return Err(CoreError::io_with_path(archive_path, e)),
        };
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        total_read = total_read.saturating_add(n as u64);
    }
    Ok(Some((hasher.finalize().to_hex().to_string(), total_read)))
}

/// 将索引对象以显式 UTF-8 JSON 原子写入指定路径。
fn write_index_atomic(index_output_path: &str, index: &BackupIndex) -> CoreResult<()> {
    let dst = Path::new(index_output_path);
    if let Some(parent) = dst.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp = PathBuf::from(format!("{}.tmp", index_output_path));
    let json_bytes = serde_json::to_vec_pretty(index)?;
    let mut f = File::create(&tmp)?;
    f.write_all(&json_bytes)?;
    f.sync_all()?;
    drop(f);
    atomic_replace_file(&tmp, dst)
}

/// 根据处理总字节与耗时毫秒数估算平均吞吐速率（字节/秒）。
pub(crate) fn compute_avg_speed(bytes: u64, elapsed_ms: u64) -> u64 {
    if elapsed_ms == 0 {
        bytes.saturating_mul(1000)
    } else {
        ((bytes as u128).saturating_mul(1000) / (elapsed_ms as u128)) as u64
    }
}
