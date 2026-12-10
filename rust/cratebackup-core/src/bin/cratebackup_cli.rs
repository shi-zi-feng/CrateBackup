//! CrateBackup Root 零暂存原生 CLI 执行入口。
//!
//! 打包为 `jniLibs/<abi>/libcratebackup_cli.so` 随 APK 自动解压至 `nativeLibraryDir`（带可执行权限）。
//! 在 Root 模式下由 `su --mount-master` 直接以 `uid=0` 启动，零拷贝流式读取目标应用的
//! `/data/user/<uid>/<pkg>`、`/data/user_de/<uid>/<pkg>` 与 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`，
//! 彻底省去 GB 级数据暂存拷贝、`chown -R` 与双倍磁盘 I/O 开销。

use std::env;
use std::fs;
use std::io::{self, Write};
use std::process::ExitCode;

use cratebackup_core::archive::{create_backup, CreateBackupResult};
use cratebackup_core::cdc_vault::{cdc_create_snapshot, CdcCreateResult};
use cratebackup_core::incremental::{create_incremental_backup, IncrementalBackupResult};
use cratebackup_core::progress::ProgressCallback;
use serde::{Deserialize, Serialize};

/// 进度行前缀，供 Kotlin 层逐行解析实时驱动 UI 进度与速率。
const PROGRESS_PREFIX: &str = "@@PROGRESS:";

/// 结果行前缀，供 Kotlin 层在进程退出后解析结构化结果 JSON。
const RESULT_PREFIX: &str = "@@RESULT:";

/// 从临时 JSON 任务文件读取的 Root 打包请求参数（避免口令暴露在进程命令行）。
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct CliBackupRequest {
    /// 执行模式：`full` | `incremental` | `cdc`。
    mode: String,
    /// UTF-8 归档清单 JSON。
    manifest_json: String,
    /// 宿主机源文件/目录路径列表。
    source_paths: Vec<String>,
    /// 归档内部相对路径列表。
    archive_entries: Vec<String>,
    /// 输出归档路径（`full` 与 `incremental` 模式使用）。
    #[serde(default)]
    output_path: String,
    /// CDC 块级去重仓目录（`cdc` 模式使用）。
    #[serde(default)]
    vault_dir: String,
    /// 上一次基线索引路径（`incremental` 模式可选）。
    #[serde(default)]
    base_index_path: Option<String>,
    /// 本次新索引输出路径（`incremental` 模式使用）。
    #[serde(default)]
    new_index_path: String,
    /// zstd 压缩等级。
    compression_level: i32,
    /// 可选加密口令（严禁输出到日志或 stdout）。
    #[serde(default)]
    passphrase: Option<String>,
    /// 协作式取消标志文件路径。
    #[serde(default)]
    cancel_flag_path: String,
}

/// 实时输出到 `stdout` 的轻量进度载荷。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ProgressEvent<'a> {
    chunk_index: i32,
    total_chunks: i32,
    bytes_processed: u64,
    total_bytes: u64,
    speed_bytes_per_sec: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    stage: Option<&'a str>,
}

/// 将 Rust 核心进度回调实时序列化为单行 JSON 写入 `stdout` 并立即刷盘。
struct StdoutProgressCallback;

impl ProgressCallback for StdoutProgressCallback {
    fn on_progress(
        &mut self,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    ) {
        let evt = ProgressEvent {
            chunk_index,
            total_chunks,
            bytes_processed,
            total_bytes,
            speed_bytes_per_sec,
            stage: None,
        };
        if let Ok(json) = serde_json::to_string(&evt) {
            let mut out = io::stdout().lock();
            let _ = writeln!(out, "{PROGRESS_PREFIX}{json}");
            let _ = out.flush();
        }
    }
}

/// 在 Root 环境下将 Android 用户态 FUSE 路径 `/storage/emulated/<uid>/...` 映射为
/// 内核直通底层路径 `/data/media/<uid>/...`，绕过 FUSE 代理以获得 3~5 倍写盘吞吐提升。
fn resolve_direct_storage_path(path: &str) -> String {
    if let Some(rest) = path.strip_prefix("/storage/emulated/") {
        let candidate = format!("/data/media/{rest}");
        // 仅当 `/data/media` 挂载点真实存在时才切换直通路径，兼容非标准 ROM。
        if std::path::Path::new("/data/media").is_dir() {
            return candidate;
        }
    }
    path.to_string()
}

/// CLI 主入口：解析 `--request <json_path>` 并执行对应的零暂存原生备份流水线。
fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    let req_path = args
        .windows(2)
        .find(|w| w[0] == "--request")
        .map(|w| w[1].clone());

    let Some(req_path) = req_path else {
        eprintln!("missing --request <path>");
        return ExitCode::from(2);
    };

    let raw = match fs::read_to_string(&req_path) {
        Ok(content) => content,
        Err(err) => {
            eprintln!("failed to read request: {err}");
            return ExitCode::from(3);
        }
    };

    let req: CliBackupRequest = match serde_json::from_str(&raw) {
        Ok(parsed) => parsed,
        Err(err) => {
            eprintln!("invalid request json: {err}");
            return ExitCode::from(4);
        }
    };

    let mut callback = StdoutProgressCallback;
    let pass_ref = req.passphrase.as_deref().filter(|p| !p.is_empty());
    let direct_output_path = resolve_direct_storage_path(&req.output_path);
    let direct_vault_dir = resolve_direct_storage_path(&req.vault_dir);
    let direct_new_index_path = resolve_direct_storage_path(&req.new_index_path);
    let direct_base_index_path = req.base_index_path.as_deref().map(resolve_direct_storage_path);

    let result_json = match req.mode.as_str() {
        "cdc" => {
            let res = match cdc_create_snapshot(
                &direct_vault_dir,
                &req.manifest_json,
                &req.source_paths,
                &req.archive_entries,
                req.compression_level,
                &req.cancel_flag_path,
                &mut callback,
            ) {
                Ok(ok) => ok,
                Err(err) => CdcCreateResult::from_error(&err),
            };
            serde_json::to_string(&res).unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string())
        }
        "incremental" => {
            let mut res = match create_incremental_backup(
                &req.manifest_json,
                &req.source_paths,
                &req.archive_entries,
                direct_base_index_path.as_deref(),
                &direct_output_path,
                &direct_new_index_path,
                req.compression_level,
                pass_ref,
                &req.cancel_flag_path,
                &mut callback,
            ) {
                Ok(ok) => ok,
                Err(err) => IncrementalBackupResult::from_error(&err),
            };
            if res.ok && !req.output_path.is_empty() {
                res.archive_path = Some(req.output_path.clone());
            }
            serde_json::to_string(&res).unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string())
        }
        _ => {
            let mut res = match create_backup(
                &req.manifest_json,
                &req.source_paths,
                &req.archive_entries,
                &direct_output_path,
                req.compression_level,
                pass_ref,
                &req.cancel_flag_path,
                &mut callback,
            ) {
                Ok(ok) => ok,
                Err(err) => CreateBackupResult::from_error(&err),
            };
            if res.ok && !req.output_path.is_empty() {
                res.archive_path = Some(req.output_path.clone());
            }
            serde_json::to_string(&res).unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string())
        }
    };

    let mut out = io::stdout().lock();
    let _ = writeln!(out, "{RESULT_PREFIX}{result_json}");
    let _ = out.flush();
    ExitCode::SUCCESS
}
