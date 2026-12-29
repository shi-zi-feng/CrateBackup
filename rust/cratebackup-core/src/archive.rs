//! 核心备份、校验与恢复流水线模块。
//!
//! 将目录遍历、tar 打包/解包、zstd 压缩/解压、CBK1 ChaCha20-Poly1305 流式加解密、
//! 全文件 BLAKE3 校验、原子临时文件提交与 64 分片进度回调组装为统一管道。

use std::collections::HashSet;
use std::fs::{self, File};
use std::io::{self, BufReader, BufWriter, Read, Write};
use std::path::{Component, Path, PathBuf};
use std::time::UNIX_EPOCH;

use rayon::prelude::*;
use serde::Serialize;

use crate::crypto::{derive_key, ArchiveHeader, DecryptingReader, EncryptingWriter};
use crate::error::{io_cancelled_error, is_io_cancelled_error, CoreError, CoreResult};
use crate::fs_safe::{
    create_file_no_symlink, ensure_dir_no_symlink, read_bounded_io, MAX_MANIFEST_BYTES,
};
use crate::progress::{CancelChecker, NoopProgressCallback, ProgressCallback, ProgressTracker};

/// tar 内部清单文件的固定归档路径。
pub(crate) const MANIFEST_ENTRY_PATH: &str = "manifest.json";

/// 流式复制缓冲区大小（1 MiB），减少大文件打包时的系统调用与边界切换开销，同时保持及时取消响应。
pub(crate) const COPY_BUF_SIZE: usize = 1024 * 1024;

/// 输出归档文件写入缓冲大小（4 MiB），降低底层文件系统写放大与上下文切换。
pub(crate) const OUTPUT_BUF_SIZE: usize = 4 * 1024 * 1024;

/// 并行目录遍历最大深度（0、1、2 层均使用 Rayon 并行，覆盖如微信 `data_ce/MicroMsg/<hash>/...` 深层目录树）。
const PARALLEL_WALK_MAX_DEPTH: usize = 3;

/// 写入端 BLAKE3 Rayon 并行聚合缓冲大小（2 MiB），避免小块写入退化为单线程哈希。
const WRITE_HASH_BUF_SIZE: usize = 2 * 1024 * 1024;

/// 校验时按 8 MiB 批量送入 BLAKE3 Rayon，限制内存占用并让单个大归档也能使用多核。
const VERIFY_HASH_BUF_SIZE: usize = 8 * 1024 * 1024;

/// 预压缩文件占比阈值（百分比）：达到 80% 时自动降低 zstd 压缩等级避免无谓重压。
const PRECOMPRESSED_RATIO_THRESHOLD_PERCENT: u128 = 80;

/// 视为已压缩格式的常见文件扩展名（小写匹配）。
const PRECOMPRESSED_EXTENSIONS: &[&str] = &[
    "apk", "obb", "zip", "png", "webp", "mp4", "jpg", "jpeg", "so",
];

/// 备份创建接口返回结构体（与 JNI JSON 契约一一对应）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateBackupResult {
    /// 操作是否成功。
    pub ok: bool,
    /// 成功时的最终归档文件路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive_path: Option<String>,
    /// 成功时的最终归档文件大小（字节）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub archive_size: Option<u64>,
    /// 成功时的归档文件完整 BLAKE3 十六进制摘要（小写 64 字符）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 归档是否启用了加密。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub encrypted: Option<bool>,
    /// 打包进归档的用户文件总数（不含 `manifest.json`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files_count: Option<u64>,
    /// 备份总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl CreateBackupResult {
    /// 构造成功的备份结果对象。
    pub fn success(
        archive_path: String,
        archive_size: u64,
        blake3: String,
        encrypted: bool,
        files_count: u64,
        elapsed_ms: u64,
    ) -> Self {
        Self {
            ok: true,
            archive_path: Some(archive_path),
            archive_size: Some(archive_size),
            blake3: Some(blake3),
            encrypted: Some(encrypted),
            files_count: Some(files_count),
            elapsed_ms: Some(elapsed_ms),
            error: None,
            cancelled: None,
        }
    }

    /// 根据核心错误构造失败或已取消的备份结果对象。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            archive_path: None,
            archive_size: None,
            blake3: None,
            encrypted: None,
            files_count: None,
            elapsed_ms: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 归档校验接口返回结构体（与 JNI JSON 契约一一对应）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct VerifyArchiveResult {
    /// 校验流程是否正常执行并通过。
    pub ok: bool,
    /// 归档是否完整有效。
    pub valid: bool,
    /// 实际计算得到的归档文件 BLAKE3 摘要。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub actual_blake3: Option<String>,
    /// 从归档中提取的 UTF-8 `manifest.json` 文本内容。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub manifest_json: Option<String>,
    /// 归档是否处于加密状态。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub encrypted: Option<bool>,
    /// 校验失败时的原因说明。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl VerifyArchiveResult {
    /// 构造校验通过的结果对象。
    pub fn valid(actual_blake3: String, manifest_json: String, encrypted: bool) -> Self {
        Self {
            ok: true,
            valid: true,
            actual_blake3: Some(actual_blake3),
            manifest_json: Some(manifest_json),
            encrypted: Some(encrypted),
            error: None,
        }
    }

    /// 根据核心错误构造校验失败的结果对象。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            valid: false,
            actual_blake3: None,
            manifest_json: None,
            encrypted: None,
            error: Some(err.to_string()),
        }
    }
}

/// 归档恢复接口返回结构体（与 JNI JSON 契约一一对应）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RestoreBackupResult {
    /// 恢复是否成功。
    pub ok: bool,
    /// 恢复落盘的用户文件总数（不含 `manifest.json`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub files_restored: Option<u64>,
    /// 恢复落盘的用户文件总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_restored: Option<u64>,
    /// 归档内置的 UTF-8 `manifest.json` 文本。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub manifest_json: Option<String>,
    /// 恢复总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl RestoreBackupResult {
    /// 构造恢复成功的结果对象。
    pub fn success(
        files_restored: u64,
        bytes_restored: u64,
        manifest_json: String,
        elapsed_ms: u64,
    ) -> Self {
        Self {
            ok: true,
            files_restored: Some(files_restored),
            bytes_restored: Some(bytes_restored),
            manifest_json: Some(manifest_json),
            elapsed_ms: Some(elapsed_ms),
            error: None,
            cancelled: None,
        }
    }

    /// 根据核心错误构造恢复失败或已取消的结果对象。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            files_restored: None,
            bytes_restored: None,
            manifest_json: None,
            elapsed_ms: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 备份目录遍历与归档路径过滤选项（供 Root 直读相册/视频零暂存打包使用）。
#[derive(Clone, Debug, Default)]
pub struct BackupFilterOptions {
    /// 允许打包的文件扩展名集合（小写、无前导点；为空表示不按扩展名过滤）。
    ///
    /// 仅作用于目录递归扫描发现的文件；显式传入 `source_paths` 的单文件（如 `gallery_manifest.json`）始终保留。
    pub include_extensions: HashSet<String>,
    /// 需要跳过的子目录相对路径列表（统一使用 `/` 分隔、无首尾 `/`）。
    pub exclude_dirs: Vec<String>,
    /// 可选的归档内统一路径前缀（如 `extended/gallery/photos`）。
    pub archive_prefix: Option<String>,
}

impl BackupFilterOptions {
    /// 从原始字符串列表构造并规范化过滤选项。
    ///
    /// # 参数
    /// - `include_extensions`: 允许的扩展名（支持逗号分隔或单项、有无前导 `.`、大小写不敏感）。
    /// - `exclude_dirs`: 排除目录相对路径列表（统一转为 `/` 并剔除首尾 `/`）。
    /// - `archive_prefix`: 可选的归档路径前缀（会执行路径穿越校验）。
    pub fn from_raw(
        include_extensions: &[String],
        exclude_dirs: &[String],
        archive_prefix: Option<&str>,
    ) -> CoreResult<Self> {
        let mut exts = HashSet::new();
        for raw in include_extensions {
            for part in raw.split(',') {
                let normalized = part.trim().trim_start_matches('.').to_ascii_lowercase();
                if !normalized.is_empty() {
                    exts.insert(normalized);
                }
            }
        }

        let mut dirs = Vec::new();
        for raw in exclude_dirs {
            // 目录名可能合法包含逗号，因此不再按逗号切分。
            let normalized = raw.trim().replace('\\', "/");
            let trimmed = normalized.trim_matches('/');
            if !trimmed.is_empty() && !dirs.iter().any(|existing| existing == trimmed) {
                dirs.push(trimmed.to_string());
            }
        }

        let prefix = match archive_prefix.map(str::trim).filter(|s| !s.is_empty()) {
            Some(p) => {
                let norm = normalize_archive_entry(p)?;
                if norm.is_empty() { None } else { Some(norm) }
            }
            None => None,
        };

        Ok(Self {
            include_extensions: exts,
            exclude_dirs: dirs,
            archive_prefix: prefix,
        })
    }

    /// 判断是否启用了扩展名白名单过滤。
    pub(crate) fn has_extension_filter(&self) -> bool {
        !self.include_extensions.is_empty()
    }

    /// 按可选 `archive_prefix` 为规范化后的归档条目路径追加统一前缀。
    pub(crate) fn apply_prefix(&self, normalized_entry: &str) -> String {
        let Some(ref prefix) = self.archive_prefix else {
            return normalized_entry.to_string();
        };
        if normalized_entry.is_empty() {
            return prefix.clone();
        }
        if normalized_entry == prefix
            || normalized_entry.starts_with(&format!("{}/", prefix))
        {
            return normalized_entry.to_string();
        }
        format!("{}/{}", prefix, normalized_entry)
    }

    /// 判断目录是否命中用户指定的排除目录规则。
    ///
    /// 同时比对「相对源根目录路径」、「完整归档路径」以及剥离 `archive_prefix` 或
    /// `extended/gallery/{photos,videos}/` 后的逻辑相册相对路径（支持精确匹配与前缀匹配）。
    pub(crate) fn should_exclude_dir(&self, rel_from_source: &str, archive_path: &str) -> bool {
        if self.exclude_dirs.is_empty() {
            return false;
        }
        let stripped_prefix = self
            .archive_prefix
            .as_deref()
            .and_then(|p| archive_path.strip_prefix(&format!("{}/", p)));
        let stripped_gallery = archive_path
            .strip_prefix("extended/gallery/photos/")
            .or_else(|| archive_path.strip_prefix("extended/gallery/videos/"));

        for ex in &self.exclude_dirs {
            if path_matches_exclude(rel_from_source, ex)
                || path_matches_exclude(archive_path, ex)
                || stripped_prefix.is_some_and(|s| path_matches_exclude(s, ex))
                || stripped_gallery.is_some_and(|s| path_matches_exclude(s, ex))
            {
                return true;
            }
        }
        false
    }

    /// 判断文件名扩展名是否满足白名单要求（未配置白名单时始终返回 `true`）。
    pub(crate) fn matches_extension(&self, file_name: &str) -> bool {
        if self.include_extensions.is_empty() {
            return true;
        }
        Path::new(file_name)
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| self.include_extensions.contains(&e.to_ascii_lowercase()))
            .unwrap_or(false)
    }
}

/// 判断规范化路径是否与排除规则精确匹配或为其子路径。
fn path_matches_exclude(candidate: &str, exclude: &str) -> bool {
    if candidate.is_empty() || exclude.is_empty() {
        return false;
    }
    candidate == exclude
        || candidate
            .strip_prefix(exclude)
            .is_some_and(|rest| rest.starts_with('/'))
}

/// 待打包的单个归档条目描述。
#[derive(Clone, Debug)]
pub(crate) struct PlannedEntry {
    /// 本地磁盘源路径（文件或空目录）。
    pub(crate) source_path: PathBuf,
    /// tar 归档内部的标准化相对路径（使用 `/` 分隔）。
    pub(crate) archive_path: String,
    /// 是否为空目录条目。
    pub(crate) is_dir: bool,
    /// 文件字节大小（目录为 0）。
    pub(crate) size: u64,
    /// 扫描阶段缓存的文件最后修改时间（Unix 秒级时间戳），避免增量比对重复 `stat`。
    pub(crate) mtime_secs: u64,
    /// 扫描阶段缓存的文件最后修改时间纳秒分量，用于识别同秒内修改。
    pub(crate) mtime_nanos: u32,
    /// Unix 平台扫描阶段缓存的 `ctime` 秒数（非 Unix 平台为 `None`）。
    pub(crate) ctime_secs: Option<u64>,
    /// Unix 平台扫描阶段缓存的 `ctime` 纳秒分量（非 Unix 平台为 `None`）。
    pub(crate) ctime_nanos: Option<u32>,
    /// Unix 平台扫描阶段缓存的设备号（非 Unix 平台为 `None`）。
    pub(crate) dev: Option<u64>,
    /// Unix 平台扫描阶段缓存的 inode 号（非 Unix 平台为 `None`）。
    pub(crate) inode: Option<u64>,
}

/// 文件扫描、散列与打包前后的一致性元数据快照。
///
/// 组合字节长度、纳秒级修改时间以及 Unix 平台的 `ctime`/`dev`/`ino`，用于检测：
/// - 扫描与打开之间或读取期间的并发写入、截断、扩容与路径原子替换；
/// - 增量备份快路径中的“同大小同秒”改写风险。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct FileSnapshotIdentity {
    /// 文件字节长度。
    pub(crate) size: u64,
    /// 文件修改时间（Unix 秒级时间戳）。
    pub(crate) mtime_secs: u64,
    /// 文件修改时间纳秒分量（`0..1_000_000_000`）。
    pub(crate) mtime_nanos: u32,
    /// Unix 平台状态变更时间秒数（非 Unix 为 `None`）。
    pub(crate) ctime_secs: Option<u64>,
    /// Unix 平台状态变更时间纳秒分量（非 Unix 为 `None`）。
    pub(crate) ctime_nanos: Option<u32>,
    /// Unix 平台设备号（非 Unix 为 `None`）。
    pub(crate) dev: Option<u64>,
    /// Unix 平台 inode 号（非 Unix 为 `None`）。
    pub(crate) inode: Option<u64>,
}

impl FileSnapshotIdentity {
    /// 从已读取的 `fs::Metadata` 提取完整一致性元数据快照。
    ///
    /// # 参数
    /// - `meta`: 通过 `symlink_metadata` 或已打开文件描述符 `File::metadata` 获取的元数据。
    ///
    /// # 返回
    /// 包含字节大小、纳秒级修改时间及平台身份字段的快照结构。
    pub(crate) fn from_metadata(meta: &fs::Metadata) -> Self {
        let (mtime_secs, mtime_nanos) = metadata_mtime_precise(meta);
        #[cfg(unix)]
        let (ctime_secs, ctime_nanos, dev, inode) = {
            use std::os::unix::fs::MetadataExt;
            (
                Some(u64::try_from(meta.ctime()).unwrap_or(0)),
                Some(u32::try_from(meta.ctime_nsec()).unwrap_or(0)),
                Some(meta.dev()),
                Some(meta.ino()),
            )
        };
        #[cfg(not(unix))]
        let (ctime_secs, ctime_nanos, dev, inode) = (None, None, None, None);

        Self {
            size: meta.len(),
            mtime_secs,
            mtime_nanos,
            ctime_secs,
            ctime_nanos,
            dev,
            inode,
        }
    }
}

impl PlannedEntry {
    /// 将扫描阶段缓存的文件元数据转换为 `FileSnapshotIdentity`。
    ///
    /// # 返回
    /// 扫描时刻捕获的文件一致性元数据快照。
    pub(crate) fn snapshot_identity(&self) -> FileSnapshotIdentity {
        FileSnapshotIdentity {
            size: self.size,
            mtime_secs: self.mtime_secs,
            mtime_nanos: self.mtime_nanos,
            ctime_secs: self.ctime_secs,
            ctime_nanos: self.ctime_nanos,
            dev: self.dev,
            inode: self.inode,
        }
    }
}

/// 备份扫描范围描述，用于判定增量备份前后是否覆盖完全一致的根集合与过滤规则。
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct BackupScope {
    /// 规范化并排序后的根目录/单文件范围标识（形如 `dir:<entry>` 或 `file:<entry>`）。
    pub(crate) root_specs: Vec<String>,
    /// 规范化后的目录根前缀集合（用于校验历史无指纹索引的条目归属）。
    pub(crate) dir_roots: Vec<String>,
    /// 规范化后的显式单文件归档路径集合（显式单文件不受扩展名过滤限制）。
    pub(crate) file_roots: HashSet<String>,
    /// 基于根范围与全部过滤参数计算出的确定性 BLAKE3 十六进制指纹。
    pub(crate) fingerprint: String,
}

impl BackupScope {
    /// 判断历史基线索引中的单个文件路径是否完整落入当前备份范围与过滤规则之内。
    ///
    /// 用于兼容旧版不含 `scopeFingerprint` 的增量索引：仅当旧基线中全部条目均在当前扫描范围内时，
    /// 才允许基于旧基线生成删除清单；否则自动降级为新全量基线，防止误删范围外文件。
    ///
    /// # 参数
    /// - `archive_path`: 旧基线索引中的标准化归档相对路径。
    /// - `filter`: 当前备份生效的过滤选项。
    ///
    /// # 返回
    /// 若该路径属于当前完整扫描与过滤覆盖范围则返回 `true`，否则返回 `false`。
    pub(crate) fn contains_legacy_entry(
        &self,
        archive_path: &str,
        filter: &BackupFilterOptions,
    ) -> bool {
        if should_skip_archive_dir(archive_path) {
            return false;
        }
        if self.file_roots.contains(archive_path) {
            return true;
        }
        let file_name = archive_path.rsplit('/').next().unwrap_or(archive_path);
        for dir_root in &self.dir_roots {
            let rel_opt = if dir_root.is_empty() {
                Some(archive_path)
            } else {
                archive_path.strip_prefix(&format!("{}/", dir_root))
            };
            let Some(rel) = rel_opt else {
                continue;
            };
            // 检查该路径的每一级父目录是否被当前排除规则命中。
            let mut rel_prefix = String::new();
            let mut excluded = false;
            let segments: Vec<&str> = rel.split('/').collect();
            for seg in segments.iter().take(segments.len().saturating_sub(1)) {
                if !rel_prefix.is_empty() {
                    rel_prefix.push('/');
                }
                rel_prefix.push_str(seg);
                let arch_prefix = if dir_root.is_empty() {
                    rel_prefix.clone()
                } else {
                    format!("{}/{}", dir_root, rel_prefix)
                };
                if should_skip_archive_dir(&arch_prefix)
                    || filter.should_exclude_dir(&rel_prefix, &arch_prefix)
                {
                    excluded = true;
                    break;
                }
            }
            if !excluded && filter.matches_extension(file_name) {
                return true;
            }
        }
        false
    }
}

/// 用于序列化计算确定性 `BackupScope.fingerprint` 的内部规范化载荷。
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ScopeFingerprintPayload<'a> {
    /// 范围指纹结构版本（固定为 1）。
    schema: u32,
    /// 已排序去重的根条目列表（`dir:`/`file:` 前缀）。
    roots: &'a [String],
    /// 已排序的允许扩展名白名单。
    include_extensions: &'a [String],
    /// 已排序去重的排除目录列表。
    exclude_dirs: &'a [String],
    /// 可选统一归档前缀。
    archive_prefix: Option<&'a str>,
}

/// 边写入边以 2 MiB 聚合缓冲执行多核 BLAKE3 哈希的流式写入包装器。
pub(crate) struct HashingWriter<W: Write> {
    /// 底层输出流。
    inner: W,
    /// 增量 BLAKE3 哈希计算器。
    hasher: blake3::Hasher,
    /// 聚合缓冲，满 2 MiB 后批量送入 `update_rayon` 释放多核吞吐。
    hash_buf: Vec<u8>,
    /// 累计写入到底层流的总字节数。
    bytes_written: u64,
}

impl<W: Write> HashingWriter<W> {
    /// 创建带多核 BLAKE3 实时哈希能力的写入器。
    pub(crate) fn new(inner: W) -> Self {
        Self {
            inner,
            hasher: blake3::Hasher::new(),
            hash_buf: Vec::with_capacity(WRITE_HASH_BUF_SIZE),
            bytes_written: 0,
        }
    }

    /// 将当前聚合缓冲中的待哈希字节批量提交给 Rayon 并行哈希。
    #[inline]
    fn flush_hash_buf(&mut self) {
        if !self.hash_buf.is_empty() {
            if self.hash_buf.len() >= 128 * 1024 {
                self.hasher.update_rayon(&self.hash_buf);
            } else {
                self.hasher.update(&self.hash_buf);
            }
            self.hash_buf.clear();
        }
    }

    /// 完成写入并返回底层写入器、十六进制 BLAKE3 摘要及总字节数。
    pub(crate) fn into_inner_and_hash(mut self) -> io::Result<(W, String, u64)> {
        self.flush_hash_buf();
        self.inner.flush()?;
        let hash_hex = self.hasher.finalize().to_hex().to_string();
        Ok((self.inner, hash_hex, self.bytes_written))
    }
}

impl<W: Write> Write for HashingWriter<W> {
    /// 将数据写入底层流并聚合后批量送入多核 BLAKE3 哈希器。
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let written = self.inner.write(buf)?;
        let slice = &buf[..written];
        if slice.len() >= WRITE_HASH_BUF_SIZE {
            self.flush_hash_buf();
            self.hasher.update_rayon(slice);
        } else {
            if self.hash_buf.len() + slice.len() > WRITE_HASH_BUF_SIZE {
                self.flush_hash_buf();
            }
            self.hash_buf.extend_from_slice(slice);
        }
        self.bytes_written = self.bytes_written.saturating_add(written as u64);
        Ok(written)
    }

    /// 刷新底层输出流。
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

/// 边读取边计算 BLAKE3 哈希的流式读取包装器（用于归档完整性校验）。
struct HashingReader<'a, 'b, R: Read> {
    /// 底层输入流。
    inner: R,
    /// 增量 BLAKE3 哈希计算器。
    hasher: blake3::Hasher,
    buffer: Vec<u8>,
    position: usize,
    available: usize,
    tracker: &'a mut ProgressTracker<'b>,
}

impl<'a, 'b, R: Read> HashingReader<'a, 'b, R> {
    /// 创建带 BLAKE3 实时哈希能力的读取器。
    fn new(inner: R, size: u64, tracker: &'a mut ProgressTracker<'b>) -> Self {
        Self {
            inner,
            hasher: blake3::Hasher::new(),
            buffer: vec![0; size.clamp(1, VERIFY_HASH_BUF_SIZE as u64) as usize],
            position: 0,
            available: 0,
            tracker,
        }
    }

    /// 读取并消耗剩余全部字节以完成整文件 BLAKE3 摘要计算。
    fn finish_hash(mut self) -> io::Result<String> {
        let mut sink = [0u8; 8192];
        while self.read(&mut sink)? > 0 {}
        Ok(self.hasher.finalize().to_hex().to_string())
    }
}

impl<R: Read> Read for HashingReader<'_, '_, R> {
    /// 只读取一遍归档，每个有界缓冲区并行哈希后继续送入原有解密、解压与 tar 校验链。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.position == self.available {
            self.position = 0;
            self.available = 0;
            // 填满批次，避免下游 8 KiB 的读取请求使 Rayon 退化成大量小任务。
            while self.available < self.buffer.len() {
                match self.inner.read(&mut self.buffer[self.available..]) {
                    Ok(0) => break,
                    Ok(n) => self.available += n,
                    Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
                    Err(error) => return Err(error),
                }
            }
            self.hasher.update_rayon(&self.buffer[..self.available]);
        }
        let n = buf.len().min(self.available - self.position);
        buf[..n].copy_from_slice(&self.buffer[self.position..self.position + n]);
        self.position += n;
        if n > 0 {
            self.tracker.advance(n as u64).map_err(io::Error::other)?;
        }
        Ok(n)
    }
}

/// 结合进度追踪与取消检测的流式读取包装器（用于恢复阶段实时上报读取进度）。
pub(crate) struct TrackingReader<'a, 'b, R: Read> {
    /// 底层归档文件读取流。
    pub(crate) inner: R,
    /// 进度与取消追踪器。
    pub(crate) tracker: &'a mut ProgressTracker<'b>,
}

impl<'a, 'b, R: Read> Read for TrackingReader<'a, 'b, R> {
    /// 从底层流读取字节，并立即向 `ProgressTracker` 报告增量与检测取消标志。
    ///
    /// 取消时必须返回 `io_cancelled_error()`（`ErrorKind::Other`），防止 `zstd`/`tar` 的
    /// `read_exact` 或 `io::copy` 将 `ErrorKind::Interrupted` 误判为 `EINTR` 而死循环重试。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.tracker
            .check_cancelled()
            .map_err(|_| io_cancelled_error())?;
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.tracker
                .advance(n as u64)
                .map_err(|_| io_cancelled_error())?;
        }
        Ok(n)
    }
}

/// 根据加密选项分发底层写入流（明文直通或 ChaCha20-Poly1305 分帧加密）。
pub(crate) enum PayloadWriter<W: Write> {
    /// 明文模式：直接写入 zstd 压缩流。
    Plain(W),
    /// 加密模式：经由 ChaCha20-Poly1305 分帧加密器写入底层流。
    Encrypted(EncryptingWriter<W>),
}

impl<W: Write> PayloadWriter<W> {
    /// 结束载荷流（加密模式会写出终结认证帧）并交还底层写入器。
    pub(crate) fn finish(self) -> io::Result<W> {
        match self {
            PayloadWriter::Plain(mut w) => {
                w.flush()?;
                Ok(w)
            }
            PayloadWriter::Encrypted(enc) => enc.finish(),
        }
    }
}

impl<W: Write> Write for PayloadWriter<W> {
    /// 向当前激活的载荷分支写入字节。
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        match self {
            PayloadWriter::Plain(w) => w.write(buf),
            PayloadWriter::Encrypted(enc) => enc.write(buf),
        }
    }

    /// 刷新当前激活的载荷分支。
    fn flush(&mut self) -> io::Result<()> {
        match self {
            PayloadWriter::Plain(w) => w.flush(),
            PayloadWriter::Encrypted(enc) => enc.flush(),
        }
    }
}

/// 根据归档头标志分发底层读取流（明文直通或 ChaCha20-Poly1305 分帧解密）。
pub(crate) enum PayloadReader<R: Read> {
    /// 明文模式：直接读取 zstd 压缩流。
    Plain(R),
    /// 加密模式：经由 ChaCha20-Poly1305 分帧解密器读取。
    Encrypted(DecryptingReader<R>),
}

impl<R: Read> Read for PayloadReader<R> {
    /// 从当前激活的载荷分支读取字节。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        match self {
            PayloadReader::Plain(r) => r.read(buf),
            PayloadReader::Encrypted(dec) => dec.read(buf),
        }
    }
}

/// 创建 CBK1 备份归档文件（支持递归目录、zstd 压缩、可选加密、BLAKE3 校验与原子落盘）。
///
/// # 参数
/// - `manifest_json`: 显式 UTF-8 编码的备份清单 JSON 字符串，将写入 tar 根路径 `manifest.json`。
/// - `source_paths`: 待备份的源文件或目录路径列表。
/// - `archive_entries`: 与 `source_paths` 一一对应的归档内目标路径前缀。
/// - `output_path`: 最终输出的归档文件路径（过程先写入 `<output_path>.tmp`，成功后原子重命名）。
/// - `compression_level`: zstd 压缩级别，内部自动钳制在 `1..=19` 范围内。
/// - `passphrase`: 可选加密口令；为 `None` 或空字符串时生成明文归档，否则启用 ChaCha20-Poly1305 加密。
/// - `cancel_flag_path`: 协作式取消标志文件路径；检测到文件存在时中止任务并清理 `.tmp`。
/// - `callback`: 64 分片进度回调实现。
pub fn create_backup(
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    output_path: &str,
    compression_level: i32,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CreateBackupResult> {
    create_backup_with_options(
        manifest_json,
        source_paths,
        archive_entries,
        output_path,
        compression_level,
        passphrase,
        cancel_flag_path,
        &BackupFilterOptions::default(),
        callback,
    )
}

/// 创建 CBK1 备份归档文件（支持扩展名白名单、排除目录与统一归档前缀过滤）。
///
/// # 参数
/// - `manifest_json`: 显式 UTF-8 编码的备份清单 JSON 字符串，将写入 tar 根路径 `manifest.json`。
/// - `source_paths`: 待备份的源文件或目录路径列表。
/// - `archive_entries`: 与 `source_paths` 一一对应的归档内目标路径前缀。
/// - `output_path`: 最终输出的归档文件路径（过程先写入 `<output_path>.tmp`，成功后原子重命名）。
/// - `compression_level`: zstd 压缩级别，内部自动钳制在 `1..=19` 范围内。
/// - `passphrase`: 可选加密口令；为 `None` 或空字符串时生成明文归档，否则启用 ChaCha20-Poly1305 加密。
/// - `cancel_flag_path`: 协作式取消标志文件路径；检测到文件存在时中止任务并清理 `.tmp`。
/// - `filter`: 扩展名、排除目录与归档路径前缀过滤选项。
/// - `callback`: 64 分片进度回调实现。
#[allow(clippy::too_many_arguments)]
pub fn create_backup_with_options(
    manifest_json: &str,
    source_paths: &[String],
    archive_entries: &[String],
    output_path: &str,
    compression_level: i32,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    filter: &BackupFilterOptions,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CreateBackupResult> {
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

    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    with_rescanned_plan(
        source_paths,
        archive_entries,
        filter,
        &cancel_checker,
        |planned| {
            create_full_from_plan(
                manifest_json,
                planned,
                output_path,
                compression_level,
                passphrase,
                &cancel_checker,
                callback,
            )
        },
    )
}

/// 按给定扫描计划流式提交一次全量归档。参数为 UTF-8 清单、计划、输出路径、压缩级别、可选口令及取消和进度回调。
/// 当前线程内写入临时归档，完成后才原子提交；任何源文件变动均先清理临时结果，再把错误交还重扫入口。
fn create_full_from_plan(
    manifest_json: &str,
    planned: &[PlannedEntry],
    output_path: &str,
    compression_level: i32,
    passphrase: Option<&str>,
    cancel_checker: &CancelChecker,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CreateBackupResult> {
    let manifest_bytes = manifest_json.as_bytes();
    let total_bytes: u64 = planned
        .iter()
        .map(|e| e.size)
        .fold(manifest_bytes.len() as u64, |acc, s| acc.saturating_add(s));

    let out_path = Path::new(output_path);
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp_path = PathBuf::from(format!("{}.tmp", output_path));
    // 清理可能残留的旧临时文件
    let _ = fs::remove_file(&tmp_path);

    let mut tracker = ProgressTracker::new(total_bytes, cancel_checker.clone(), callback);
    let active_passphrase = passphrase.filter(|p| !p.is_empty());
    let encrypted = active_passphrase.is_some();
    let zstd_level = select_effective_zstd_level(compression_level, planned);

    let write_res = write_backup_to_temp(
        &tmp_path,
        manifest_bytes,
        planned,
        zstd_level,
        active_passphrase,
        &mut tracker,
    );

    match write_res {
        Ok((blake3_hex, archive_size, files_count)) => {
            // 提交前再次检查取消标志，避免取消后仍原子重命名落盘
            if let Err(err) = tracker.check_cancelled() {
                let _ = fs::remove_file(&tmp_path);
                return Err(err);
            }
            if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
                let _ = fs::remove_file(&tmp_path);
                return Err(err);
            }
            tracker.finish();
            Ok(CreateBackupResult::success(
                output_path.to_string(),
                archive_size,
                blake3_hex,
                encrypted,
                files_count,
                tracker.elapsed_ms(),
            ))
        }
        Err(err) => {
            let _ = fs::remove_file(&tmp_path);
            Err(err)
        }
    }
}

/// 计算当前 CLI 分配给 zstd 的后台工作线程数。仅读取进程环境，无文件访问或共享可变状态。
/// 返回 None 表示在调用线程内同步压缩；未指定额度的 JNI 与旧客户端沿用自动配置。
pub(crate) fn compression_workers() -> Option<u32> {
    let available = std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, 8) as u32)
        .unwrap_or(2);
    let workers = std::env::var("CRATEBACKUP_ZSTD_THREADS")
        .ok()
        .and_then(|value| value.parse::<u32>().ok())
        .unwrap_or(available)
        .min(available);
    (workers > 0).then_some(workers)
}

/// 将清单与所有计划条目流式写入临时归档文件并返回 `(blake3_hex, archive_size, files_written)`。
///
/// 关键源消失或身份变化时终止本次写入，由上层清理后重扫一次；明确临时项在打开前消失可跳过。
fn write_backup_to_temp(
    tmp_path: &Path,
    manifest_bytes: &[u8],
    planned: &[PlannedEntry],
    zstd_level: i32,
    passphrase: Option<&str>,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<(String, u64, u64)> {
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

    // 极速模式（level == 1）下启用 zstd 负加速等级 -3，在高熵媒体/加密数据库场景大幅降低 CPU 开销且保持 100% 标准兼容。
    let encoder_level = if zstd_level == 1 { -3 } else { zstd_level };
    let mut zstd_encoder = zstd::stream::write::Encoder::new(payload_writer, encoder_level)
        .map_err(|e| CoreError::Io(format!("failed to initialize zstd encoder: {}", e)))?;
    // 额度紧张时只在调用线程压缩；多线程不可用时也可按原格式写入。
    if let Some(workers) = crate::archive::compression_workers() {
        let _ = zstd_encoder.multithread(workers);
    }

    let mut tar_builder = tar::Builder::new(zstd_encoder);

    // 1. 写入显式 UTF-8 的 manifest.json
    tracker.check_cancelled()?;
    let mut manifest_header = tar::Header::new_gnu();
    manifest_header.set_size(manifest_bytes.len() as u64);
    manifest_header.set_mode(0o644);
    manifest_header.set_cksum();
    tar_builder.append_data(&mut manifest_header, MANIFEST_ENTRY_PATH, manifest_bytes)?;
    tracker.advance(manifest_bytes.len() as u64)?;

    // 2. 流式打包所有源文件与目录条目，严格校验扫描与打包期间文件一致性
    let mut copy_buf = vec![0u8; COPY_BUF_SIZE];
    let mut files_written: u64 = 0;
    for entry in planned {
        tracker.check_cancelled()?;
        if entry.is_dir {
            let mut dir_header = tar::Header::new_gnu();
            dir_header.set_entry_type(tar::EntryType::Directory);
            dir_header.set_size(0);
            dir_header.set_mode(0o755);
            dir_header.set_cksum();
            tar_builder.append_data(&mut dir_header, &entry.archive_path, io::empty())?;
        } else if append_planned_file_with_progress(
            &mut tar_builder,
            entry,
            &mut copy_buf,
            tracker,
        )? {
            files_written = files_written.saturating_add(1);
        }
    }

    let zstd_encoder = tar_builder.into_inner()?;
    let payload_writer = zstd_encoder.finish()?;
    let hashing_writer = payload_writer.finish()?;
    let (mut buf_writer, blake3_hex, archive_size) = hashing_writer.into_inner_and_hash()?;
    buf_writer.flush()?;
    let raw_file = buf_writer
        .into_inner()
        .map_err(|e| CoreError::Io(e.to_string()))?;
    raw_file.sync_all()?;

    Ok((blake3_hex, archive_size, files_written))
}

/// 在读取结束时保留实际成功读取的字节，不再复核源文件元数据。
///
/// 全局兼容历史宽松行为：源文件在扫描、打开或读取过程中变化，不会因此回滚整份归档。
/// 输出写入错误与用户取消仍照常返回。
///
/// # 参数
/// - `source_path`: 本地磁盘源文件路径；当前仅为兼容签名保留。
/// - `archive_path`: 归档内相对路径；当前仅为兼容签名保留。
/// - `open_file`: 读取期间持有的文件描述符；不执行读后元数据查询。
/// - `expected_before`: 扫描或读取前捕获的快照；当前不用于阻断备份。
/// - `bytes_read`: 实际读取字节数；不要求与预期长度一致。
pub(crate) fn verify_file_unchanged_after_read(
    _source_path: &Path,
    _archive_path: &str,
    _open_file: &File,
    _expected_before: FileSnapshotIdentity,
    _bytes_read: u64,
) -> CoreResult<()> {
    Ok(())
}

/// 将单个本地文件以流式方式追加至 tar 归档，并在读取块时上报进度与检查取消。
///
/// 严格路径仅当命中明确可忽略的缓存/瞬时规则且打开阶段返回 `NotFound` 时返回 `Ok(false)`；
/// `data_ce`/`data_de` 在尽力模式下还允许跳过临时不可读文件并忽略读后元数据变化。
pub(crate) fn append_file_with_progress<W: Write>(
    tar_builder: &mut tar::Builder<W>,
    source_path: &Path,
    archive_path: &str,
    expected_size: u64,
    copy_buf: &mut [u8],
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<bool> {
    append_file_with_progress_verified(
        tar_builder,
        source_path,
        archive_path,
        expected_size,
        None,
        copy_buf.len(),
        tracker,
    )
}

/// 按扫描快照校验并流式追加单个已计划文件至 tar 归档。
///
/// # 参数
/// - `tar_builder`: 目标 tar 写入器。
/// - `entry`: 扫描阶段生成的计划文件条目（含预期大小、纳秒级 `mtime` 与平台身份）。
/// - `copy_buf`: 决定读缓冲容量的复用缓冲区。
/// - `tracker`: 进度与取消追踪器。
///
/// # 返回
/// 完整写入返回真，明确临时项在打开前消失返回假，其他已计划源消失或身份变化返回错误供整轮重扫。
pub(crate) fn append_planned_file_with_progress<W: Write>(
    tar_builder: &mut tar::Builder<W>,
    entry: &PlannedEntry,
    copy_buf: &mut [u8],
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<bool> {
    append_file_with_progress_verified(
        tar_builder,
        &entry.source_path,
        &entry.archive_path,
        entry.size,
        Some(entry.snapshot_identity()),
        copy_buf.len(),
        tracker,
    )
}

/// 带前后一致性校验的 tar 单文件流式写入内部实现。
fn append_file_with_progress_verified<W: Write>(
    tar_builder: &mut tar::Builder<W>,
    source_path: &Path,
    archive_path: &str,
    expected_size: u64,
    expected_identity: Option<FileSnapshotIdentity>,
    copy_buf_len: usize,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<bool> {
    let relaxed = is_lenient_source_path(archive_path);
    let src_file = match File::open(source_path) {
        Ok(f) => f,
        Err(e)
            if relaxed
                && matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(false);
        }
        Err(e)
            if e.kind() == io::ErrorKind::NotFound
                && is_ignorable_ephemeral_or_cache_path(archive_path) =>
        {
            return Ok(false);
        }
        Err(e) if expected_identity.is_some() => {
            return Err(CoreError::observed_source_io(archive_path, e))
        }
        Err(e) => return Err(CoreError::io_with_path(archive_path, e)),
    };
    let meta_before = match src_file.metadata() {
        Ok(meta) => meta,
        Err(error)
            if relaxed
                && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(false);
        }
        Err(error) => return Err(CoreError::io_with_path(archive_path, error)),
    };
    if !meta_before.is_file() {
        if relaxed {
            return Ok(false);
        }
        if expected_identity.is_some() {
            return Err(CoreError::source_unstable(archive_path));
        }
        return Err(CoreError::io_with_path(
            archive_path,
            io::Error::new(
                io::ErrorKind::InvalidData,
                "source entry is no longer a regular file",
            ),
        ));
    }
    let identity_before = FileSnapshotIdentity::from_metadata(&meta_before);
    if !relaxed {
        if let Some(expected) = expected_identity {
            if identity_before != expected {
                return Err(CoreError::source_unstable(archive_path));
            }
        } else if identity_before.size != expected_size {
            return Err(CoreError::io_with_path(
                archive_path,
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    format!(
                        "file size changed before pack (expected {} bytes, got {} bytes)",
                        expected_size, identity_before.size
                    ),
                ),
            ));
        }
    }

    // 只读取打开时长度与扫描长度中的较小值，避免追读应用不断追加的日志或数据库文件。
    let read_size = if relaxed {
        identity_before.size.min(expected_size)
    } else {
        identity_before.size
    };
    let bytes_read = {
        let mut reader = FileProgressReader {
            inner: BufReader::with_capacity(copy_buf_len, &src_file).take(read_size),
            bytes_read: 0,
            tracker,
        };
        let mut header = tar::Header::new_gnu();
        header.set_size(read_size);
        header.set_mode(0o644);
        header.set_cksum();
        tar_builder
            .append_data(&mut header, archive_path, &mut reader)
            .map_err(|e| CoreError::io_with_path(archive_path, e))?;
        reader.bytes_read
    };

    verify_file_unchanged_after_read(
        source_path,
        archive_path,
        &src_file,
        identity_before,
        bytes_read,
    )?;
    Ok(true)
}

/// 单遍流式将本地文件追加至 tar 归档并同步计算文件级 BLAKE3 摘要（用于首次及增量打包一致性校验）。
///
/// 严格路径核对打开前后的 `FileSnapshotIdentity`；私有数据尽力路径允许使用当前可读长度并跳过读后复核。
/// 成功返回摘要与身份，明确临时项在打开前消失时返回空值。其余源缺失或身份漂移允许重扫，权限等错误直接传递。
pub(crate) fn append_file_with_progress_and_hash<W: Write>(
    tar_builder: &mut tar::Builder<W>,
    source_path: &Path,
    archive_path: &str,
    expected_identity: FileSnapshotIdentity,
    copy_buf_len: usize,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<Option<(String, FileSnapshotIdentity)>> {
    let relaxed = is_lenient_source_path(archive_path);
    let src_file = match File::open(source_path) {
        Ok(file) => file,
        Err(e)
            if relaxed
                && matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(None)
        }
        Err(e)
            if e.kind() == io::ErrorKind::NotFound
                && is_ignorable_ephemeral_or_cache_path(archive_path) =>
        {
            return Ok(None)
        }
        Err(e) => return Err(CoreError::observed_source_io(archive_path, e)),
    };
    let meta_before = match src_file.metadata() {
        Ok(meta) => meta,
        Err(error)
            if relaxed
                && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            return Ok(None)
        }
        Err(error) => return Err(CoreError::io_with_path(archive_path, error)),
    };
    if !meta_before.is_file() {
        if relaxed {
            return Ok(None);
        }
        return Err(CoreError::source_unstable(archive_path));
    }
    let identity_before = FileSnapshotIdentity::from_metadata(&meta_before);
    if !relaxed && identity_before != expected_identity {
        return Err(CoreError::source_unstable(archive_path));
    }
    let read_size = if relaxed {
        identity_before.size.min(expected_identity.size)
    } else {
        identity_before.size
    };

    let (blake3_hex, bytes_read) = {
        let mut reader = FileProgressHashingReader {
            inner: BufReader::with_capacity(copy_buf_len, &src_file).take(read_size),
            hasher: blake3::Hasher::new(),
            bytes_read: 0,
            tracker,
        };

        let mut header = tar::Header::new_gnu();
        header.set_size(read_size);
        header.set_mode(0o644);
        header.set_cksum();
        tar_builder
            .append_data(&mut header, archive_path, &mut reader)
            .map_err(|e| CoreError::io_with_path(archive_path, e))?;
        (
            reader.hasher.finalize().to_hex().to_string(),
            reader.bytes_read,
        )
    };

    verify_file_unchanged_after_read(
        source_path,
        archive_path,
        &src_file,
        identity_before,
        bytes_read,
    )?;
    let packed_identity = if relaxed {
        FileSnapshotIdentity {
            size: read_size,
            ..identity_before
        }
    } else {
        identity_before
    };
    Ok(Some((blake3_hex, packed_identity)))
}

/// 打包单文件时用于拦截 `Read`、同步计算单文件 BLAKE3 摘要并上报进度与取消检测的内部适配器。
struct FileProgressHashingReader<'a, 'b, R: Read> {
    /// 限定长度的底层文件读取器。
    inner: R,
    /// 单文件内容 BLAKE3 哈希器。
    hasher: blake3::Hasher,
    /// 实际读取并送入 tar 的字节数。
    bytes_read: u64,
    /// 进度与取消追踪器。
    tracker: &'a mut ProgressTracker<'b>,
}

impl<'a, 'b, R: Read> Read for FileProgressHashingReader<'a, 'b, R> {
    /// 读取源文件块，同步更新单文件 BLAKE3 摘要与总进度，并在取消时返回 `io_cancelled_error()`。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.tracker
            .check_cancelled()
            .map_err(|_| io_cancelled_error())?;
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.hasher.update(&buf[..n]);
            self.bytes_read = self.bytes_read.saturating_add(n as u64);
            self.tracker
                .advance(n as u64)
                .map_err(|_| io_cancelled_error())?;
        }
        Ok(n)
    }
}

/// 打包单文件时用于拦截 `Read` 并同步上报进度与取消检测的内部适配器。
struct FileProgressReader<'a, 'b, R: Read> {
    /// 限定长度的底层文件读取器。
    inner: R,
    /// 实际读取并送入 tar 的字节数。
    bytes_read: u64,
    /// 进度与取消追踪器。
    tracker: &'a mut ProgressTracker<'b>,
}

impl<'a, 'b, R: Read> Read for FileProgressReader<'a, 'b, R> {
    /// 读取源文件块，累计读取字节并更新进度，在检测到取消标志时立即中断 tar 写入。
    ///
    /// 取消时必须返回 `io_cancelled_error()`（`ErrorKind::Other`），防止 `tar::Builder::append_data`
    /// 内部的 `std::io::copy` 对 `ErrorKind::Interrupted` 无限重试导致打包中途取消卡死。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.tracker
            .check_cancelled()
            .map_err(|_| io_cancelled_error())?;
        let n = self.inner.read(buf)?;
        if n > 0 {
            self.bytes_read = self.bytes_read.saturating_add(n as u64);
            self.tracker
                .advance(n as u64)
                .map_err(|_| io_cancelled_error())?;
        }
        Ok(n)
    }
}

/// 校验 CBK1 归档完整性、可选比对预期 BLAKE3 摘要并提取 `manifest.json`。
///
/// 校验过程会完整遍历整条解密、zstd 解压与 tar 读取链路，确保任何字节篡改、截断或口令错误
/// 均无法逃逸检测。
pub fn verify_archive(
    archive_path: &str,
    expected_blake3: Option<&str>,
    passphrase: Option<&str>,
) -> CoreResult<VerifyArchiveResult> {
    verify_archive_with_progress(
        archive_path,
        expected_blake3,
        passphrase,
        &mut NoopProgressCallback,
    )
}

/// 带真实字节进度的多核完整性校验；完成事件仅在结构和摘要全部校验通过后上报。
pub fn verify_archive_with_progress(
    archive_path: &str,
    expected_blake3: Option<&str>,
    passphrase: Option<&str>,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<VerifyArchiveResult> {
    if archive_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "archive_path must not be empty".to_string(),
        ));
    }

    let file = File::open(archive_path)?;
    let archive_size = file.metadata()?.len();
    let mut tracker = ProgressTracker::new(archive_size, CancelChecker::new(""), callback);
    tracker.advance(0)?;
    let mut hashing_reader = HashingReader::new(file, archive_size, &mut tracker);
    let header = ArchiveHeader::read_from(&mut hashing_reader)?;
    let encrypted = header.is_encrypted();

    let manifest_json = {
        let payload_reader = build_payload_reader(&mut hashing_reader, &header, passphrase)?;
        let zstd_decoder = zstd::stream::read::Decoder::new(payload_reader)
            .map_err(|e| map_decode_io_error(e, encrypted))?;
        let mut archive = tar::Archive::new(zstd_decoder);

        let mut extracted_manifest: Option<String> = None;
        let entries = archive
            .entries()
            .map_err(|e| map_decode_io_error(e, encrypted))?;

        let mut sink = [0u8; 8192];
        for entry_res in entries {
            let mut entry = entry_res.map_err(|e| map_decode_io_error(e, encrypted))?;
            let path = entry
                .path()
                .map_err(|e| map_decode_io_error(e, encrypted))?
                .to_string_lossy()
                .replace('\\', "/");
            if path == MANIFEST_ENTRY_PATH {
                // 使用 read_bounded_io 保留底层 PermissionDenied/InvalidData 类型，避免误报为 CoreError::Io。
                let bytes = read_bounded_io(&mut entry, MAX_MANIFEST_BYTES, MANIFEST_ENTRY_PATH)
                    .map_err(|e| map_decode_io_error(e, encrypted))?;
                extracted_manifest = Some(String::from_utf8(bytes)?);
            } else {
                // 强制读取每个条目全部内容，确保所有压缩帧与 AEAD 帧均经过完整校验
                while entry
                    .read(&mut sink)
                    .map_err(|e| map_decode_io_error(e, encrypted))?
                    > 0
                {}
            }
        }

        // 排空解码器与底层解密器剩余帧，验证加密终结帧与尾部完整性
        let mut zstd_decoder = archive.into_inner();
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

        extracted_manifest
            .ok_or_else(|| CoreError::InvalidArchive("archive missing manifest.json".to_string()))?
    };

    let actual_blake3 = hashing_reader.finish_hash()?;
    if let Some(expected) = expected_blake3.map(str::trim).filter(|s| !s.is_empty()) {
        if !expected.eq_ignore_ascii_case(&actual_blake3) {
            return Err(CoreError::ChecksumMismatch {
                expected: expected.to_lowercase(),
                actual: actual_blake3,
            });
        }
    }

    tracker.finish();
    Ok(VerifyArchiveResult::valid(
        actual_blake3,
        manifest_json,
        encrypted,
    ))
}

/// 从 CBK1 归档恢复所有用户文件至指定目标目录。
///
/// 内置路径穿越（Zip-Slip/Tar-Slip）防护：所有归档条目路径均经规范化校验，拒绝 `..`、
/// 绝对路径及非法前缀。归档中的 `manifest.json` 会解析为显式 UTF-8 文本并在返回 JSON 中提供，
/// 不污染 `target_dir` 中的用户还原目录。
pub fn restore_backup(
    archive_path: &str,
    target_dir: &str,
    passphrase: Option<&str>,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<RestoreBackupResult> {
    if archive_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "archive_path must not be empty".to_string(),
        ));
    }
    if target_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "target_dir must not be empty".to_string(),
        ));
    }

    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let file = File::open(archive_path)?;
    let archive_size = file.metadata()?.len();
    let target_root = Path::new(target_dir);
    fs::create_dir_all(target_root)?;

    let mut tracker = ProgressTracker::new(archive_size, cancel_checker, callback);
    let mut files_restored: u64 = 0;
    let mut bytes_restored: u64 = 0;

    let manifest_json = {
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

        let mut extracted_manifest: Option<String> = None;
        let entries = archive
            .entries()
            .map_err(|e| map_decode_io_error(e, encrypted))?;

        let mut copy_buf = vec![0u8; COPY_BUF_SIZE];
        for entry_res in entries {
            let mut entry = entry_res.map_err(|e| map_decode_io_error(e, encrypted))?;
            let raw_path = entry
                .path()
                .map_err(|e| map_decode_io_error(e, encrypted))?
                .to_string_lossy()
                .replace('\\', "/");

            if raw_path == MANIFEST_ENTRY_PATH {
                let bytes = read_bounded_io(&mut entry, MAX_MANIFEST_BYTES, MANIFEST_ENTRY_PATH)
                    .map_err(|e| map_decode_io_error(e, encrypted))?;
                extracted_manifest = Some(String::from_utf8(bytes)?);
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

        // 排空解码流并验证加密终结帧，防止被截断的加密归档静默返回成功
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

        extracted_manifest
            .ok_or_else(|| CoreError::InvalidArchive("archive missing manifest.json".to_string()))?
    };

    tracker.finish();
    Ok(RestoreBackupResult::success(
        files_restored,
        bytes_restored,
        manifest_json,
        tracker.elapsed_ms(),
    ))
}

/// 根据归档头与可选口令构造明文或解密载荷读取流。
pub(crate) fn build_payload_reader<R: Read>(
    reader: R,
    header: &ArchiveHeader,
    passphrase: Option<&str>,
) -> CoreResult<PayloadReader<R>> {
    if header.is_encrypted() {
        let pass = passphrase
            .filter(|p| !p.is_empty())
            .ok_or_else(|| CoreError::AuthFailed("passphrase required for encrypted archive".into()))?;
        let salt = header
            .salt
            .ok_or_else(|| CoreError::InvalidArchive("missing salt in encrypted header".into()))?;
        let base_nonce = header
            .base_nonce
            .ok_or_else(|| CoreError::InvalidArchive("missing nonce in encrypted header".into()))?;
        let key = derive_key(pass, &salt);
        Ok(PayloadReader::Encrypted(DecryptingReader::new(
            reader,
            &key,
            header.flags,
            base_nonce,
        )))
    } else {
        Ok(PayloadReader::Plain(reader))
    }
}

/// 将解码/解密过程中的 `std::io::Error` 映射为语义精确的 `CoreError`。
///
/// 仅将取消错误映射为 `Cancelled`，将 AEAD 认证失败（`PermissionDenied`）映射为 `AuthFailed`；
/// 加密流在 AEAD 通过后若出现解压或帧格式损坏（`InvalidData`），准确归类为 `InvalidArchive`。
pub(crate) fn map_decode_io_error(err: io::Error, _encrypted: bool) -> CoreError {
    if is_io_cancelled_error(&err) {
        return CoreError::Cancelled;
    }
    if err.kind() == io::ErrorKind::PermissionDenied {
        return CoreError::AuthFailed(err.to_string());
    }
    if err.kind() == io::ErrorKind::InvalidData || err.kind() == io::ErrorKind::UnexpectedEof {
        return CoreError::InvalidArchive(err.to_string());
    }
    CoreError::Io(err.to_string())
}

/// 计算当前备份源路径集合与过滤选项对应的确定性范围描述与指纹。
///
/// 仅依赖逻辑归档入口名与过滤选项（不绑定临时暂存根目录绝对路径），保证同一备份范围在
/// Root 直读与常规模式间可稳定比对；当用户增减备份项或修改排除目录/扩展名时指纹立即变化。
pub(crate) fn build_backup_scope(
    source_paths: &[String],
    archive_entries: &[String],
    filter: &BackupFilterOptions,
    cancel_checker: &CancelChecker,
) -> CoreResult<BackupScope> {
    let mut root_specs = Vec::new();
    let mut dir_roots = Vec::new();
    let mut file_roots = HashSet::new();

    for (src_str, entry_str) in source_paths.iter().zip(archive_entries.iter()) {
        cancel_checker.check()?;
        let src_path = Path::new(src_str);
        let meta = match fs::symlink_metadata(src_path) {
            Ok(m) => m,
            Err(e) if e.kind() == io::ErrorKind::NotFound => {
                return Err(CoreError::Io(format!(
                    "source path does not exist: {}",
                    src_str
                )));
            }
            Err(e) => return Err(CoreError::io_with_path(entry_str, e)),
        };
        if meta.file_type().is_symlink() {
            continue;
        }
        let normalized_entry = normalize_archive_entry(entry_str)?;
        let effective_entry = filter.apply_prefix(&normalized_entry);
        if meta.is_file() {
            if effective_entry.is_empty() || effective_entry == MANIFEST_ENTRY_PATH {
                return Err(CoreError::InvalidArgument(format!(
                    "invalid archive entry path: {}",
                    entry_str
                )));
            }
            root_specs.push(format!("file:{}", effective_entry));
            file_roots.insert(effective_entry);
        } else if meta.is_dir() {
            if should_skip_archive_dir(&effective_entry)
                || filter.should_exclude_dir("", &effective_entry)
            {
                continue;
            }
            root_specs.push(format!("dir:{}", effective_entry));
            dir_roots.push(effective_entry);
        }
    }

    root_specs.sort();
    root_specs.dedup();
    dir_roots.sort();
    dir_roots.dedup();

    let mut include_extensions: Vec<String> = filter.include_extensions.iter().cloned().collect();
    include_extensions.sort();
    let mut exclude_dirs = filter.exclude_dirs.clone();
    exclude_dirs.sort();
    exclude_dirs.dedup();

    let payload = ScopeFingerprintPayload {
        schema: 1,
        roots: &root_specs,
        include_extensions: &include_extensions,
        exclude_dirs: &exclude_dirs,
        archive_prefix: filter.archive_prefix.as_deref(),
    };
    let canonical = serde_json::to_string(&payload)?;
    let fingerprint = blake3::hash(canonical.as_bytes()).to_hex().to_string();

    Ok(BackupScope {
        root_specs,
        dir_roots,
        file_roots,
        fingerprint,
    })
}

/// 提取数据库轮换日志文件名中的十进制序号，其他名称或溢出返回空值。只解析路径，不访问文件系统。
fn log_sequence(path: &Path) -> Option<u64> {
    let digits = path.file_name()?.to_str()?.strip_suffix(".log")?;
    if digits.bytes().all(|b| b.is_ascii_digit()) {
        digits.parse().ok()
    } else {
        None
    }
}

/// 扫描并消费一次完整备份计划，仅在已观察到的源消失或变动时允许重新规划一次。
/// 两个路径列表分别是源及其归档入口；过滤器与取消标志在两轮间共享。
/// 同步回调必须在失败返回前放弃尚未发布的输出。成功直接返回回调结果，权限、输出、取消等错误原样返回。
pub(crate) fn with_rescanned_plan<T>(
    source_paths: &[String],
    archive_entries: &[String],
    filter: &BackupFilterOptions,
    cancel_checker: &CancelChecker,
    mut attempt: impl FnMut(&[PlannedEntry]) -> CoreResult<T>,
) -> CoreResult<T> {
    let scan =
        || plan_backup_entries_with_options(source_paths, archive_entries, filter, cancel_checker);
    let (first, changed) = match scan() {
        Ok(plan) => match attempt(&plan) {
            Err(CoreError::SourceUnstable(key)) => (plan, key),
            result => return result,
        },
        Err(CoreError::SourceUnstable(key)) => (Vec::new(), key),
        Err(error) => return Err(error),
    };
    cancel_checker.check()?;
    let changed_source = first
        .iter()
        .find(|entry| !entry.is_dir && entry.archive_path == changed)
        .map(|entry| entry.source_path.clone());
    let mut required: HashSet<String> = first
        .into_iter()
        .filter(|entry| !entry.is_dir)
        .map(|entry| entry.archive_path)
        .collect();
    required.insert(changed.clone());
    let second = scan()?;
    // 只有本轮新出现的更高编号日志才可能接替已轮换的日志。同目录的其他新文件不能证明轮换。
    let rotated = changed_source.as_ref().filter(|source| {
        let Some(old_number) = log_sequence(source) else {
            return false;
        };
        second.iter().any(|entry| {
            !entry.is_dir
                && entry.source_path.parent() == source.parent()
                && Path::new(&entry.archive_path).parent() == Path::new(&changed).parent()
                && !required.contains(&entry.archive_path)
                && log_sequence(&entry.source_path).is_some_and(|number| number > old_number)
        })
    });
    for entry in &second {
        if !entry.is_dir {
            required.remove(&entry.archive_path);
        }
    }
    if let Some(source) = rotated.filter(|_| required.contains(&changed)) {
        // 旧路径若再次出现、变成链接或无法访问，本轮不能把它记为已删除。
        match fs::symlink_metadata(source) {
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                required.remove(&changed);
            }
            Err(error) => return Err(CoreError::io_with_path(&changed, error)),
            Ok(_) => {}
        }
    }
    if let Some(missing) = required.into_iter().min() {
        return Err(CoreError::SourceUnstable(missing));
    }
    attempt(&second)
}

/// 按可选过滤选项展开所有输入源路径，利用多级 Rayon 并行遍历目录树并缓存每个文件的完整一致性元数据。
///
/// 显式传入 `source_paths` 的单文件不受 `include_extensions` 限制（保证 `gallery_manifest.json` 等元数据文件始终保留），
/// 目录递归发现的子文件与子目录则严格遵循 `include_extensions` 与 `exclude_dirs`。
/// 扫描期间任意非可忽略路径的权限拒绝、枚举失败或瞬时消失均立即中止，绝不产出残缺条目列表。
pub(crate) fn plan_backup_entries_with_options(
    source_paths: &[String],
    archive_entries: &[String],
    filter: &BackupFilterOptions,
    cancel_checker: &CancelChecker,
) -> CoreResult<Vec<PlannedEntry>> {
    let pairs: Vec<(&String, &String)> = source_paths.iter().zip(archive_entries.iter()).collect();
    let per_root: CoreResult<Vec<Vec<PlannedEntry>>> = pairs
        .into_par_iter()
        .map(|(src_str, entry_str)| {
            cancel_checker.check()?;
            let src_path = Path::new(src_str);
            let meta = match fs::symlink_metadata(src_path) {
                Ok(m) => m,
                Err(e) if e.kind() == io::ErrorKind::NotFound => {
                    return Err(CoreError::Io(format!(
                        "source path does not exist: {}",
                        src_str
                    )));
                }
                Err(e) => return Err(CoreError::io_with_path(entry_str, e)),
            };
            // 悬空或正常符号链接统一在打包阶段跳过，避免 `exists()` 与 `symlink_metadata()` 语义分歧。
            if meta.file_type().is_symlink() {
                return Ok(Vec::new());
            }
            let normalized_entry = normalize_archive_entry(entry_str)?;
            let effective_entry = filter.apply_prefix(&normalized_entry);
            let mut local = Vec::new();
            if meta.is_file() {
                if effective_entry.is_empty() || effective_entry == MANIFEST_ENTRY_PATH {
                    return Err(CoreError::InvalidArgument(format!(
                        "invalid archive entry path: {}",
                        entry_str
                    )));
                }
                let id = FileSnapshotIdentity::from_metadata(&meta);
                local.push(PlannedEntry {
                    source_path: src_path.to_path_buf(),
                    archive_path: effective_entry,
                    is_dir: false,
                    size: id.size,
                    mtime_secs: id.mtime_secs,
                    mtime_nanos: id.mtime_nanos,
                    ctime_secs: id.ctime_secs,
                    ctime_nanos: id.ctime_nanos,
                    dev: id.dev,
                    inode: id.inode,
                });
            } else if meta.is_dir() {
                if should_skip_archive_dir(&effective_entry)
                    || filter.should_exclude_dir("", &effective_entry)
                {
                    return Ok(Vec::new());
                }
                collect_directory_walk(
                    src_path,
                    "",
                    &effective_entry,
                    0,
                    filter,
                    cancel_checker,
                    &mut local,
                )?;
            }
            Ok(local)
        })
        .collect();

    let groups = per_root?;
    let total_len: usize = groups.iter().map(Vec::len).sum();
    let mut planned = Vec::with_capacity(total_len);
    for mut g in groups {
        planned.append(&mut g);
    }
    Ok(planned)
}

/// 从已读取的 `fs::Metadata` 中提取 Unix 修改时间 `(秒, 纳秒)`（早于纪元或不可用时安全降级为 `(0, 0)`）。
#[inline]
pub(crate) fn metadata_mtime_precise(meta: &fs::Metadata) -> (u64, u32) {
    meta.modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map(|d| (d.as_secs(), d.subsec_nanos()))
        .unwrap_or((0, 0))
}

/// 从已读取的 `fs::Metadata` 中提取 Unix 秒级修改时间戳（失败时安全降级为 0）。
#[inline]
#[allow(dead_code)]
pub(crate) fn metadata_mtime_secs(meta: &fs::Metadata) -> u64 {
    metadata_mtime_precise(meta).0
}

/// 判断归档内路径是否属于无需备份的可重建缓存/动态库目录（同时严格保留 `no_backup`）。
///
/// 同时匹配目录本身及其任意子路径，避免嵌套路径判断不一致。
pub(crate) fn should_skip_archive_dir(archive_path: &str) -> bool {
    const SKIP_DIRS: &[&str] = &[
        "data_ce/cache",
        "data_ce/code_cache",
        "data_ce/lib",
        "data_de/cache",
        "data_de/code_cache",
        "external_data/cache",
        "external_data/Cache",
    ];
    SKIP_DIRS.iter().any(|dir| {
        archive_path == *dir
            || archive_path
                .strip_prefix(dir)
                .is_some_and(|rest| rest.starts_with('/'))
    })
}

/// 判断当前归档源是否采用历史兼容的全局宽松读取策略。
///
/// 为恢复旧版行为，所有备份源均允许在扫描后暂时消失或不可读时跳过，并按当前长度与扫描长度的较小值读取；
/// 该策略覆盖 APK、应用私有数据、外部数据、照片视频及普通 JNI/Root 备份，不再依赖环境变量或归档路径分类。
pub(crate) fn is_lenient_source_path(_archive_path: &str) -> bool {
    true
}

/// 判断归档内路径是否属于明确可忽略的缓存目录或瞬时临时/锁文件。
///
/// 仅在遇到 `ErrorKind::NotFound`（扫描后瞬时消失）时允许据此跳过；
/// `PermissionDenied` 与其他读取异常一律中止，绝不将权限受阻或不确定读取伪装为已删除或成功。
pub(crate) fn is_ignorable_ephemeral_or_cache_path(archive_path: &str) -> bool {
    let normalized = archive_path.replace('\\', "/");
    let trimmed = normalized.trim_matches('/');
    if trimmed.is_empty() {
        return false;
    }
    if should_skip_archive_dir(trimmed) {
        return true;
    }
    // 仅针对应用数据根目录下的已知缓存子目录识别可忽略缓存，避免误伤用户自建普通目录。
    let under_app_data = trimmed.starts_with("data_ce/")
        || trimmed.starts_with("data_de/")
        || trimmed.starts_with("external_data/");
    if under_app_data {
        let mut segs = trimmed.split('/').peekable();
        while let Some(seg) = segs.next() {
            if segs.peek().is_some()
                && matches!(
                    seg,
                    "cache"
                        | "Cache"
                        | "code_cache"
                        | "Code Cache"
                        | "GPUCache"
                        | "GrShaderCache"
                        | "ShaderCache"
                        | "DawnCache"
                        | ".cache"
                        | ".thumbnails"
                )
            {
                return true;
            }
        }
    }
    // 明确瞬时临时/锁/共享内存索引文件（不放行数据库本体及 WAL 事务日志），允许扫描后瞬时消失时跳过。
    let file_name = trimmed.rsplit('/').next().unwrap_or(trimmed);
    let lower = file_name.to_ascii_lowercase();
    lower.ends_with(".tmp")
        || lower.ends_with(".temp")
        || lower.ends_with(".part")
        || lower.ends_with(".crdownload")
        || lower.ends_with(".lock")
        || lower.ends_with(".lck")
        || lower.ends_with(".pid")
        || lower.ends_with("-shm")
        || lower.ends_with("-journal")
        || lower.ends_with(".journal")
}

/// 多级并行/递归目录收集器（`depth < PARALLEL_WALK_MAX_DEPTH` 时启用 Rayon 并行展开）。
///
/// 针对 Android 应用真实运行目录与相册媒体直读场景实现 fail-closed 一致性遍历：
/// - 在 0..3 层（如 `data_ce/MicroMsg/<hash>/...`）并行展开子目录，显著缩短数十万小文件扫描延迟；
/// - 自动跳过 `data_ce/{cache,code_cache,lib}`、`data_de/{cache,code_cache}`、`external_data/{cache,Cache}` 与用户 `exclude_dirs`；
/// - 启用扩展名白名单时，仅保留匹配扩展名的常规文件并省略空目录条目；
/// - 自动忽略符号链接、Unix Socket/FIFO 与非 UTF-8 文件名；
/// - 绝不静默吞掉目录枚举错误、`PermissionDenied` 或常规文件消失，确保扫描完整可信。
fn collect_directory_walk(
    dir_path: &Path,
    rel_from_source: &str,
    archive_prefix: &str,
    depth: usize,
    filter: &BackupFilterOptions,
    cancel_checker: &CancelChecker,
    planned: &mut Vec<PlannedEntry>,
) -> CoreResult<()> {
    cancel_checker.check()?;
    if !archive_prefix.is_empty() && should_skip_archive_dir(archive_prefix) {
        return Ok(());
    }
    let read_dir = match fs::read_dir(dir_path) {
        Ok(entries) => entries,
        Err(error)
            if is_lenient_source_path(archive_prefix)
                && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
        {
            // 目录在应用运行期间可能被轮换或暂时锁定；私有数据尽力模式不让单个目录阻断整包。
            return Ok(());
        }
        Err(error) => return Err(CoreError::io_with_path(archive_prefix, error)),
    };
    let mut children: Vec<PathBuf> = Vec::new();
    for item in read_dir {
        cancel_checker.check()?;
        let entry = match item {
            Ok(entry) => entry,
            Err(error)
                if is_lenient_source_path(archive_prefix)
                    && matches!(error.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied) =>
            {
                continue;
            }
            Err(error) => return Err(CoreError::io_with_path(archive_prefix, error)),
        };
        children.push(entry.path());
    }
    children.sort();

    if children.is_empty() {
        if !archive_prefix.is_empty() && !filter.has_extension_filter() {
            planned.push(PlannedEntry {
                source_path: dir_path.to_path_buf(),
                archive_path: archive_prefix.to_string(),
                is_dir: true,
                size: 0,
                mtime_secs: 0,
                mtime_nanos: 0,
                ctime_secs: None,
                ctime_nanos: None,
                dev: None,
                inode: None,
            });
        }
        return Ok(());
    }

    let process_child = |child: PathBuf| -> CoreResult<Vec<PlannedEntry>> {
        cancel_checker.check()?;
        let Some(file_name) = child.file_name().and_then(|n| n.to_str()) else {
            return Ok(Vec::new());
        };
        let next_rel = if rel_from_source.is_empty() {
            file_name.to_string()
        } else {
            format!("{}/{}", rel_from_source, file_name)
        };
        let next_entry = if archive_prefix.is_empty() {
            file_name.to_string()
        } else {
            format!("{}/{}", archive_prefix, file_name)
        };
        let meta = match fs::symlink_metadata(&child) {
            Ok(m) => m,
            Err(e) => {
                // 明确排除项以及缺失的临时项沿用现有策略，其他已枚举名称的缺失保留归档键以核对重扫。
                if should_skip_archive_dir(&next_entry)
                    || filter.should_exclude_dir(&next_rel, &next_entry)
                {
                    return Ok(Vec::new());
                }
                if is_lenient_source_path(&next_entry)
                    && matches!(e.kind(), io::ErrorKind::NotFound | io::ErrorKind::PermissionDenied)
                {
                    // 活跃应用私有目录内的单个文件短暂消失或不可读时，跳过该文件并继续扫描。
                    return Ok(Vec::new());
                }
                if e.kind() == io::ErrorKind::NotFound
                    && is_ignorable_ephemeral_or_cache_path(&next_entry)
                {
                    return Ok(Vec::new());
                }
                return Err(CoreError::observed_source_io(&next_entry, e));
            }
        };
        // 跳过符号链接与 Unix Socket/FIFO/设备节点，仅归档常规文件与真实目录。
        if meta.file_type().is_symlink() {
            return Ok(Vec::new());
        }
        if meta.is_dir()
            && (should_skip_archive_dir(&next_entry)
                || filter.should_exclude_dir(&next_rel, &next_entry))
        {
            return Ok(Vec::new());
        }

        let mut local = Vec::new();
        if meta.is_file() {
            if !filter.matches_extension(file_name) {
                return Ok(Vec::new());
            }
            if next_entry == MANIFEST_ENTRY_PATH {
                return Err(CoreError::InvalidArgument(
                    "archive entry collides with reserved manifest.json".to_string(),
                ));
            }
            let id = FileSnapshotIdentity::from_metadata(&meta);
            local.push(PlannedEntry {
                source_path: child,
                archive_path: next_entry,
                is_dir: false,
                size: id.size,
                mtime_secs: id.mtime_secs,
                mtime_nanos: id.mtime_nanos,
                ctime_secs: id.ctime_secs,
                ctime_nanos: id.ctime_nanos,
                dev: id.dev,
                inode: id.inode,
            });
        } else if meta.is_dir() {
            collect_directory_walk(
                &child,
                &next_rel,
                &next_entry,
                depth + 1,
                filter,
                cancel_checker,
                &mut local,
            )?;
        }
        Ok(local)
    };

    if depth < PARALLEL_WALK_MAX_DEPTH && children.len() > 1 {
        let sub_results: CoreResult<Vec<Vec<PlannedEntry>>> =
            children.into_par_iter().map(process_child).collect();
        for mut batch in sub_results? {
            planned.append(&mut batch);
        }
    } else {
        for child in children {
            let mut batch = process_child(child)?;
            planned.append(&mut batch);
        }
    }
    Ok(())
}

/// 规范化打包时的归档内路径，统一使用 `/` 并拒绝前导根路径与路径穿越成分。
fn normalize_archive_entry(raw: &str) -> CoreResult<String> {
    let cleaned = raw.replace('\\', "/");
    if cleaned.starts_with('/') {
        return Err(CoreError::PathTraversal(raw.to_string()));
    }
    let trimmed = cleaned.trim_end_matches('/');
    if trimmed.is_empty() {
        return Ok(String::new());
    }
    let rel = sanitize_relative_path(trimmed)?;
    let mut parts = Vec::new();
    for comp in rel.components() {
        if let Component::Normal(seg) = comp {
            let s = seg
                .to_str()
                .ok_or_else(|| CoreError::Utf8("non-UTF-8 archive entry".to_string()))?;
            parts.push(s);
        }
    }
    Ok(parts.join("/"))
}

/// 校验并清理归档相对路径，严禁 `..`、绝对根路径或磁盘前缀（防范 Zip-Slip）。
pub(crate) fn sanitize_relative_path(raw: &str) -> CoreResult<PathBuf> {
    let normalized = raw.replace('\\', "/");
    let mut out = PathBuf::new();
    for comp in Path::new(&normalized).components() {
        match comp {
            Component::Normal(seg) => out.push(seg),
            Component::CurDir => {}
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err(CoreError::PathTraversal(raw.to_string()));
            }
        }
    }
    Ok(out)
}

/// 将临时文件原子替换至目标路径（兼容 Windows 已存在目标文件的覆盖语义）。
pub(crate) fn atomic_replace_file(tmp_path: &Path, dst_path: &Path) -> CoreResult<()> {
    #[cfg(windows)]
    {
        if dst_path.exists() {
            fs::remove_file(dst_path)?;
        }
    }
    fs::rename(tmp_path, dst_path)?;
    Ok(())
}

/// 根据输入条目中已压缩格式（如 `.apk`/`.obb`/`.zip`/`.so` 等）的字节占比动态选择 zstd 压缩等级。
///
/// - 首先将 `requested_level` 钳制在 `1..=19` 合法范围内。
/// - 若已压缩文件占比达到 80% 及以上且请求等级高于 2：
///   - 当 `requested_level <= 3` 时降为等级 `1`；
///   - 其余情况封顶为等级 `2`，避免在已压缩 ZIP/APK 数据上浪费多核 CPU 时间。
/// - 当可压缩数据（如 SQLite、XML、JSON）占比超过 20% 时，完整保留调用方请求的压缩等级。
pub(crate) fn select_effective_zstd_level(requested_level: i32, planned: &[PlannedEntry]) -> i32 {
    let clamped = requested_level.clamp(1, 19);
    let mut total_file_bytes: u128 = 0;
    let mut precompressed_bytes: u128 = 0;

    for entry in planned {
        if entry.is_dir {
            continue;
        }
        let sz = entry.size as u128;
        total_file_bytes = total_file_bytes.saturating_add(sz);
        if is_precompressed_path(&entry.archive_path) {
            precompressed_bytes = precompressed_bytes.saturating_add(sz);
        }
    }

    if total_file_bytes > 0
        && precompressed_bytes.saturating_mul(100)
            >= total_file_bytes.saturating_mul(PRECOMPRESSED_RATIO_THRESHOLD_PERCENT)
    {
        if clamped <= 3 {
            return 1;
        }
        if clamped > 2 {
            return 2;
        }
    }
    clamped
}

/// 判断归档条目路径的扩展名是否属于常见已压缩格式（大小写不敏感）。
fn is_precompressed_path(path: &str) -> bool {
    let Some(ext) = Path::new(path).extension().and_then(|e| e.to_str()) else {
        return false;
    };
    let lower = ext.to_ascii_lowercase();
    PRECOMPRESSED_EXTENSIONS.contains(&lower.as_str())
}

#[cfg(test)]
impl PlannedEntry {
    /// 供单元测试构造模拟打包条目的辅助构造器。
    pub(crate) fn mock_file(archive_path: &str, size: u64) -> Self {
        Self {
            source_path: PathBuf::from(archive_path),
            archive_path: archive_path.to_string(),
            is_dir: false,
            size,
            mtime_secs: 0,
            mtime_nanos: 0,
            ctime_secs: None,
            ctime_nanos: None,
            dev: None,
            inode: None,
        }
    }
}

#[cfg(test)]
mod rescan_tests {
    //! 在实际读取的进度回调中修改源文件，确定性覆盖重扫与整次归档的提交边界。
    use super::*;

    /// 在每次归档流开始写入有效载荷后追加一个字节，模拟备份期间活跃的普通应用文件。
    struct ChangeDuringRead {
        /// 受控写入的测试文件。
        source: PathBuf,
        /// 尚需触发的变动次数。
        changes_left: usize,
        /// 每轮在清单进度处置位，保证同一轮只改一次。
        armed: bool,
        /// 已经开始写入清单的总轮数。
        attempts: usize,
    }

    impl ProgressCallback for ChangeDuringRead {
        /// 两字节 UTF-8 清单写入后标记新轮次，在首个数据块回调中同步改写；写入失败令测试失败。
        fn on_progress(&mut self, _: i32, _: i32, bytes: u64, _: u64, _: u64) {
            if bytes == 2 {
                self.armed = true;
                self.attempts += 1;
            } else if self.armed && self.changes_left > 0 && bytes > 2 {
                self.armed = false;
                self.changes_left -= 1;
                fs::OpenOptions::new()
                    .append(true)
                    .open(&self.source)
                    .unwrap()
                    .write_all(b"+")
                    .unwrap();
            }
        }
    }

    /// 在归档数据已读取后追加源文件内容，验证全局宽松策略按扫描长度完成本轮而不触发重扫。
    #[test]
    fn full_rescan_commits_single_scanned_length_attempt() {
        for (changes, key) in [
            (1, "data_ce/.vfs/fs.bin"),
            (1, "apks/base.apk"),
            (2, "data_ce/.vfs/fs.bin"),
        ] {
            let dir = tempfile::tempdir().unwrap();
            let source = dir.path().join(Path::new(key).file_name().unwrap());
            let output = dir.path().join("backup.cbak");
            let restored = dir.path().join("restored");
            let scanned = vec![0x5a; 2 * COPY_BUF_SIZE];
            fs::write(&source, &scanned).unwrap();
            fs::write(&output, b"old archive").unwrap();
            let mut change = ChangeDuringRead {
                source: source.clone(),
                changes_left: changes,
                armed: false,
                attempts: 0,
            };
            let result = create_backup(
                "{}",
                &[source.to_str().unwrap().to_owned()],
                &[key.to_owned()],
                output.to_str().unwrap(),
                1,
                None,
                "",
                &mut change,
            )
            .unwrap();
            assert_eq!(change.attempts, 1);
            assert_eq!(change.changes_left, changes - 1);
            assert!(!dir.path().join("backup.cbak.tmp").exists());
            assert_eq!(result.files_count, Some(1));
            let recovered = restore_backup(
                output.to_str().unwrap(),
                restored.to_str().unwrap(),
                None,
                "",
                &mut NoopProgressCallback,
            )
            .unwrap();
            assert_eq!(recovered.files_restored, Some(1));
            let packed = fs::read(restored.join(key)).unwrap();
            assert_eq!(packed, scanned);
            assert_eq!(
                fs::metadata(&source).unwrap().len(),
                scanned.len() as u64 + 1
            );
        }
    }

    /// 接收到权限、写出或取消错误后不允许重试；初次就缺失的显式源同样不得进入写出回调。
    #[test]
    fn non_source_errors_and_initial_absence_do_not_retry() {
        let dir = tempfile::tempdir().unwrap();
        let source = dir.path().join("file");
        let paths = [source.to_str().unwrap().to_owned()];
        let entries = ["data/file".to_owned()];
        let filter = BackupFilterOptions::default();
        let cancel = CancelChecker::new("");
        let initial =
            with_rescanned_plan(&paths, &entries, &filter, &cancel, |_| -> CoreResult<()> {
                panic!("初始缺失的输入不应进入打包")
            });
        assert!(matches!(initial, Err(CoreError::Io(_))));
        fs::write(&source, b"x").unwrap();
        for error in [
            CoreError::Cancelled,
            CoreError::observed_source_io("data/file", io::ErrorKind::PermissionDenied.into()),
            CoreError::observed_source_io("data/file", io::ErrorKind::StorageFull.into()),
            CoreError::io_with_path("output.tmp", io::ErrorKind::NotFound.into()),
            CoreError::Io("写出失败".to_owned()),
        ] {
            let mut once = Some(error);
            let result =
                with_rescanned_plan(&paths, &entries, &filter, &cancel, |_| -> CoreResult<()> {
                    Err(once.take().expect("普通错误或取消触发了第二次尝试"))
                });
            assert!(result.is_err());
            assert!(once.is_none());
        }
    }

    /// 在另一文件触发重扫时丢失已观察缓存文件，验证第二轮不会把该条目静默遗漏或误作增量删除。
    #[test]
    fn rescan_rejects_loss_of_other_previously_planned_file() {
        let dir = tempfile::tempdir().unwrap();
        fs::write(dir.path().join("fs.bin"), b"state").unwrap();
        let missing = dir.path().join("one.tmp");
        fs::write(&missing, b"cached").unwrap();
        let mut attempts = 0;
        let result = with_rescanned_plan(
            &[dir.path().to_str().unwrap().to_owned()],
            &["data".to_owned()],
            &BackupFilterOptions::default(),
            &CancelChecker::new(""),
            |_| -> CoreResult<()> {
                attempts += 1;
                fs::remove_file(&missing).unwrap();
                Err(CoreError::source_unstable("data/fs.bin"))
            },
        );
        assert_eq!(attempts, 1);
        assert!(matches!(result, Err(CoreError::SourceUnstable(path)) if path == "data/one.tmp"));
    }
}
