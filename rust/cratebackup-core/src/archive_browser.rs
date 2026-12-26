//! 归档内部文件浏览器与单文件精准提取模块。
//!
//! 透明兼容标准 `.cbak`（CBK1）归档与 FastCDC 快照 `.json` 文件：
//! - `archive_list_entries` 无需将载荷解压落盘即可快速列出全部内部文件与大小；
//! - `archive_extract_file` 仅定位并提取用户指定的单个文件，经严格路径穿越检查后通过
//!   `.tmp` 原子重命名落盘。

use std::fs::{self, File};
use std::io::{BufReader, BufWriter, Read, Write};
use std::path::{Path, PathBuf};

use serde::Serialize;

use crate::archive::{
    atomic_replace_file, build_payload_reader, map_decode_io_error, sanitize_relative_path,
    COPY_BUF_SIZE, MANIFEST_ENTRY_PATH,
};
use crate::cdc_vault::{read_and_verify_chunk, CdcSnapshot};
use crate::crypto::{ArchiveHeader, CBK1_MAGIC};
use crate::error::{CoreError, CoreResult};
use crate::fs_safe::{read_file_bounded, MAX_CDC_SNAPSHOT_BYTES};
use crate::incremental::INCREMENTAL_DELTA_ENTRY_PATH;

/// 归档内部单个文件/目录条目描述。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveEntryInfo {
    /// 归档内相对路径。
    pub path: String,
    /// 文件逻辑字节大小（目录为 0）。
    pub size: u64,
    /// 是否为目录。
    pub is_dir: bool,
}

/// 列出归档内部条目接口返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveListResult {
    /// 操作是否成功。
    pub ok: bool,
    /// 内部条目列表。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub entries: Option<Vec<ArchiveEntryInfo>>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ArchiveListResult {
    /// 根据核心错误构造列举失败结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            entries: None,
            error: Some(err.to_string()),
        }
    }
}

/// 单文件提取接口返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ArchiveExtractResult {
    /// 提取是否成功。
    pub ok: bool,
    /// 最终落盘的输出文件路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub output_path: Option<String>,
    /// 提取写入的字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_extracted: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl ArchiveExtractResult {
    /// 根据核心错误构造提取失败结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            output_path: None,
            bytes_extracted: None,
            error: Some(err.to_string()),
        }
    }
}

/// 列出 `.cbak` 归档或 CDC 快照 `.json` 内部的所有文件与目录条目（不向磁盘解压载荷）。
pub fn archive_list_entries(
    archive_path: &str,
    passphrase: Option<&str>,
) -> CoreResult<ArchiveListResult> {
    if archive_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "archive_path must not be empty".into(),
        ));
    }
    if is_cbk1_file(archive_path)? {
        list_cbk1_entries(archive_path, passphrase)
    } else {
        list_cdc_snapshot_entries(archive_path)
    }
}

/// 从 `.cbak` 归档或 CDC 快照 `.json` 中精准提取单个文件并原子落盘至 `output_path`。
pub fn archive_extract_file(
    archive_path: &str,
    entry_path: &str,
    output_path: &str,
    passphrase: Option<&str>,
) -> CoreResult<ArchiveExtractResult> {
    if archive_path.trim().is_empty() || entry_path.trim().is_empty() || output_path.trim().is_empty()
    {
        return Err(CoreError::InvalidArgument(
            "archive_path, entry_path, and output_path must not be empty".into(),
        ));
    }
    // 严格校验请求提取的条目路径，防范目录穿越
    let clean_rel = sanitize_relative_path(entry_path)?;
    let target_entry = clean_rel.to_string_lossy().replace('\\', "/");

    if is_cbk1_file(archive_path)? {
        extract_cbk1_entry(archive_path, &target_entry, output_path, passphrase)
    } else {
        extract_cdc_entry(archive_path, &target_entry, output_path)
    }
}

/// 读取文件前 4 字节判断是否为 `CBK1` 归档容器。
fn is_cbk1_file(path: &str) -> CoreResult<bool> {
    let mut file = File::open(path)?;
    let mut magic = [0u8; 4];
    let n = file.read(&mut magic)?;
    Ok(n == 4 && magic == CBK1_MAGIC)
}

/// 列出 CBK1 归档内所有用户文件与目录条目（跳过内部增量元数据文件）。
fn list_cbk1_entries(
    archive_path: &str,
    passphrase: Option<&str>,
) -> CoreResult<ArchiveListResult> {
    let file = File::open(archive_path)?;
    let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, file);
    let header = ArchiveHeader::read_from(&mut reader)?;
    let encrypted = header.is_encrypted();
    let payload_reader = build_payload_reader(&mut reader, &header, passphrase)?;
    let zstd_decoder = zstd::stream::read::Decoder::new(payload_reader)
        .map_err(|e| map_decode_io_error(e, encrypted))?;
    let mut archive = tar::Archive::new(zstd_decoder);

    let mut entries_out = Vec::new();
    let entries = archive
        .entries()
        .map_err(|e| map_decode_io_error(e, encrypted))?;
    for entry_res in entries {
        let entry = entry_res.map_err(|e| map_decode_io_error(e, encrypted))?;
        let raw_path = entry
            .path()
            .map_err(|e| map_decode_io_error(e, encrypted))?
            .to_string_lossy()
            .replace('\\', "/");
        if raw_path == MANIFEST_ENTRY_PATH || raw_path == INCREMENTAL_DELTA_ENTRY_PATH {
            continue;
        }
        let is_dir = entry.header().entry_type().is_dir();
        let size = if is_dir { 0 } else { entry.size() };
        entries_out.push(ArchiveEntryInfo {
            path: raw_path,
            size,
            is_dir,
        });
    }

    Ok(ArchiveListResult {
        ok: true,
        entries: Some(entries_out),
        error: None,
    })
}

/// 从 CDC 快照 JSON 直接列出所有文件与目录条目。
fn list_cdc_snapshot_entries(snapshot_path: &str) -> CoreResult<ArchiveListResult> {
    let raw = read_file_bounded(
        Path::new(snapshot_path),
        MAX_CDC_SNAPSHOT_BYTES,
        "CDC snapshot",
    )?;
    let text = String::from_utf8(raw)?;
    let snap: CdcSnapshot = serde_json::from_str(&text)?;
    let entries = snap
        .files
        .into_iter()
        .map(|f| ArchiveEntryInfo {
            path: f.path,
            size: f.size,
            is_dir: f.is_dir,
        })
        .collect();
    Ok(ArchiveListResult {
        ok: true,
        entries: Some(entries),
        error: None,
    })
}

/// 从 CBK1 归档中流式定位并原子提取单个文件。
fn extract_cbk1_entry(
    archive_path: &str,
    target_entry: &str,
    output_path: &str,
    passphrase: Option<&str>,
) -> CoreResult<ArchiveExtractResult> {
    let file = File::open(archive_path)?;
    let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, file);
    let header = ArchiveHeader::read_from(&mut reader)?;
    let encrypted = header.is_encrypted();
    let payload_reader = build_payload_reader(&mut reader, &header, passphrase)?;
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
        if raw_path != target_entry {
            continue;
        }
        if !entry.header().entry_type().is_file() {
            return Err(CoreError::InvalidArgument(format!(
                "requested entry is not a regular file: {}",
                target_entry
            )));
        }

        let dst = Path::new(output_path);
        if let Some(parent) = dst.parent() {
            if !parent.as_os_str().is_empty() {
                fs::create_dir_all(parent)?;
            }
        }
        let tmp = PathBuf::from(format!("{}.tmp", output_path));
        let _ = fs::remove_file(&tmp);

        let write_res: CoreResult<u64> = (|| {
            let mut out = BufWriter::with_capacity(COPY_BUF_SIZE, File::create(&tmp)?);
            let mut buf = vec![0u8; COPY_BUF_SIZE];
            let mut written: u64 = 0;
            loop {
                let n = entry
                    .read(&mut buf)
                    .map_err(|e| map_decode_io_error(e, encrypted))?;
                if n == 0 {
                    break;
                }
                out.write_all(&buf[..n])?;
                written = written.saturating_add(n as u64);
            }
            out.flush()?;
            let raw_f = out.into_inner().map_err(|e| CoreError::Io(e.to_string()))?;
            raw_f.sync_all()?;
            Ok(written)
        })();

        return match write_res {
            Ok(bytes_extracted) => {
                atomic_replace_file(&tmp, dst)?;
                Ok(ArchiveExtractResult {
                    ok: true,
                    output_path: Some(output_path.to_string()),
                    bytes_extracted: Some(bytes_extracted),
                    error: None,
                })
            }
            Err(err) => {
                let _ = fs::remove_file(&tmp);
                Err(err)
            }
        };
    }

    Err(CoreError::InvalidArgument(format!(
        "entry not found in archive: {}",
        target_entry
    )))
}

/// 从 CDC 快照与关联仓库中按分块校验并原子提取单个文件。
fn extract_cdc_entry(
    snapshot_path: &str,
    target_entry: &str,
    output_path: &str,
) -> CoreResult<ArchiveExtractResult> {
    let raw = read_file_bounded(
        Path::new(snapshot_path),
        MAX_CDC_SNAPSHOT_BYTES,
        "CDC snapshot",
    )?;
    let text = String::from_utf8(raw)?;
    let snap: CdcSnapshot = serde_json::from_str(&text)?;

    // 快照位于 <vaultDir>/snapshots/<id>.json，向上两级即为仓库根目录
    let snap_p = Path::new(snapshot_path);
    let vault_root = snap_p
        .parent()
        .and_then(|p| p.parent())
        .ok_or_else(|| CoreError::InvalidArchive("unable to resolve CDC vault root".into()))?;

    let record = snap
        .files
        .iter()
        .find(|f| f.path == target_entry)
        .ok_or_else(|| {
            CoreError::InvalidArgument(format!("entry not found in CDC snapshot: {}", target_entry))
        })?;
    if record.is_dir {
        return Err(CoreError::InvalidArgument(format!(
            "requested entry is a directory: {}",
            target_entry
        )));
    }

    let dst = Path::new(output_path);
    if let Some(parent) = dst.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp = PathBuf::from(format!("{}.tmp", output_path));
    let _ = fs::remove_file(&tmp);

    let write_res: CoreResult<u64> = (|| {
        let mut out = BufWriter::with_capacity(COPY_BUF_SIZE, File::create(&tmp)?);
        let mut written: u64 = 0;
        for hash in &record.chunk_hashes {
            let chunk = read_and_verify_chunk(vault_root, hash)?;
            out.write_all(&chunk)?;
            written = written.saturating_add(chunk.len() as u64);
        }
        out.flush()?;
        let raw_f = out.into_inner().map_err(|e| CoreError::Io(e.to_string()))?;
        raw_f.sync_all()?;
        Ok(written)
    })();

    match write_res {
        Ok(bytes_extracted) => {
            atomic_replace_file(&tmp, dst)?;
            Ok(ArchiveExtractResult {
                ok: true,
                output_path: Some(output_path.to_string()),
                bytes_extracted: Some(bytes_extracted),
                error: None,
            })
        }
        Err(err) => {
            let _ = fs::remove_file(&tmp);
            Err(err)
        }
    }
}
