//! CrateBackup Root 原生备份与相册恢复 CLI 执行入口。
//!
//! 打包为 `jniLibs/<abi>/libcratebackup_cli.so` 随 APK 自动解压至 `nativeLibraryDir`（带可执行权限）。
//! 在 Root 模式下由 `su --mount-master` 直接以 `uid=0` 启动，零拷贝流式读取目标应用的
//! `/data/user/<uid>/<pkg>`、`/data/user_de/<uid>/<pkg>` 与 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`，
//! 彻底省去 GB 级数据暂存拷贝、`chown -R` 与双倍磁盘 I/O 开销。

use std::env;
use std::fs;
use std::io::{self, Write};
use std::process::ExitCode;

use cratebackup_core::archive::{
    create_backup_with_options, verify_archive_with_progress, BackupFilterOptions, CreateBackupResult,
    VerifyArchiveResult,
};
use cratebackup_core::cdc_vault::{cdc_create_snapshot_with_options, CdcCreateResult};
use cratebackup_core::incremental::{
    create_incremental_backup_with_options, IncrementalBackupResult,
};
use cratebackup_core::progress::ProgressCallback;
use serde::{Deserialize, Serialize};

mod media_restore;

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
    /// 可选允许打包的媒体文件扩展名白名单（小写、有无前导 `.` 均可，仅作用于目录遍历）。
    #[serde(default)]
    include_extensions: Vec<String>,
    /// 可选排除的相对子目录路径列表（使用 `/` 分隔）。
    #[serde(default)]
    exclude_dirs: Vec<String>,
    /// 可选统一归档路径前缀（如 `extended/gallery/photos`）。
    #[serde(default)]
    archive_prefix: Option<String>,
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
    /// 上报普通进度事件（不含阶段标识）。
    fn on_progress(
        &mut self,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    ) {
        self.emit(
            None,
            chunk_index,
            total_chunks,
            bytes_processed,
            total_bytes,
            speed_bytes_per_sec,
        );
    }

    /// 上报携带阶段标签（如 `"comparing"` / `"packing"`）的实时进度事件。
    fn on_stage_progress(
        &mut self,
        stage: &str,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    ) {
        self.emit(
            Some(stage),
            chunk_index,
            total_chunks,
            bytes_processed,
            total_bytes,
            speed_bytes_per_sec,
        );
    }
}

impl StdoutProgressCallback {
    /// 将进度事件序列化为单行 UTF-8 JSON 并立即刷新到标准输出。
    fn emit(
        &self,
        stage: Option<&str>,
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
            stage,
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

/// 在 Root 环境下将源输入路径中的 `/storage/emulated/<uid>/...` 映射为 `/data/media/<uid>/...`
/// （仅当直通目标实际存在时切换，防止非标准挂载点导致路径丢失）。
fn resolve_direct_storage_source_path(path: &str) -> String {
    if let Some(rest) = path.strip_prefix("/storage/emulated/") {
        let candidate = format!("/data/media/{rest}");
        if std::path::Path::new("/data/media").is_dir() && std::path::Path::new(&candidate).exists()
        {
            return candidate;
        }
    }
    path.to_string()
}

/// 从命令行参数中提取所有指定开关的值（支持重复传入同一参数与 `--flag=value` 形式）。
fn collect_cli_flag_values(args: &[String], flag: &str) -> Vec<String> {
    let mut values = Vec::new();
    let eq_prefix = format!("{flag}=");
    let mut i = 1usize;
    while i < args.len() {
        if args[i] == flag {
            if let Some(next) = args.get(i + 1) {
                values.push(next.clone());
                i += 2;
                continue;
            }
        } else if let Some(val) = args[i].strip_prefix(&eq_prefix) {
            values.push(val.to_string());
        }
        i += 1;
    }
    values
}

/// 私有请求文件中的只读校验参数，敏感口令不进入命令行。
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct VerifyRequest {
    /// 已由应用按选定目录校验的归档路径。
    archive_path: String,
    /// 普通归档的 BLAKE3 摘要，或历史索引中的 CDC 快照 ID。
    expected: Option<String>,
    /// 解密普通归档的可选口令。
    passphrase: Option<String>,
    /// 指示本次输入为 CDC 快照。
    cdc: bool,
    /// 仅扫描导入时需要回传清单。
    include_manifest: bool,
}

/// 同步读取 UTF-8 请求 `raw`，只读校验普通归档或 CDC 分块，通过标准输出报告进度及结构化结果。
/// 请求格式或输出失败返回非零退出码，归档异常由结果对象传递，不回显凭据。
fn run_verify(raw: &str) -> ExitCode {
    let Ok(req) = serde_json::from_str::<VerifyRequest>(raw) else {
        return ExitCode::from(4);
    };
    let path = resolve_direct_storage_source_path(&req.archive_path);
    if !fs::symlink_metadata(&path).is_ok_and(|m| m.is_file()) {
        return ExitCode::from(5);
    }
    let mut callback = StdoutProgressCallback;
    let expected = req.expected.as_deref().filter(|s| !s.is_empty());
    let result = if req.cdc {
        cratebackup_core::cdc_vault::verify_cdc_snapshot(&path, expected, &mut callback)
            .map(|digest| VerifyArchiveResult::valid(digest, String::new(), false))
    } else {
        verify_archive_with_progress(&path, expected, req.passphrase.as_deref(), &mut callback)
    };
    let mut result = result.unwrap_or_else(|err| VerifyArchiveResult::from_error(&err));
    if !req.include_manifest {
        result.manifest_json = None;
    }
    let Ok(json) = serde_json::to_string(&result) else {
        return ExitCode::from(6);
    };
    if writeln!(io::stdout().lock(), "{RESULT_PREFIX}{json}").is_err() {
        return ExitCode::from(7);
    }
    ExitCode::SUCCESS
}

/// CLI 主入口：从 UTF-8 请求文件读取任务，按参数执行备份、校验、相册恢复或共享目录操作。
///
/// `--restore-media` 使用独立请求结构；备份可附带目录过滤参数。参数或 I/O 失败时返回非零退出码，执行结果通过标准输出回传。
fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    let req_path = collect_cli_flag_values(&args, "--request").into_iter().last();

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

    if args.get(1).is_some_and(|arg| arg == "--verify") {
        return run_verify(&raw);
    }
    if args.get(1).is_some_and(|arg| arg == "--restore-media") {
        return media_restore::run(&raw);
    }
    if args.get(1).is_some_and(|arg| arg == "--root-files") {
        return media_restore::run_root_files(&raw);
    }

    let req: CliBackupRequest = match serde_json::from_str(&raw) {
        Ok(parsed) => parsed,
        Err(err) => {
            eprintln!("invalid request json: {err}");
            return ExitCode::from(4);
        }
    };

    // 合并 JSON 请求与命令行可选过滤参数（CLI 显式参数优先覆盖 archivePrefix）
    let mut merged_include_exts = req.include_extensions.clone();
    merged_include_exts.extend(collect_cli_flag_values(&args, "--include-ext"));
    let mut merged_exclude_dirs = req.exclude_dirs.clone();
    merged_exclude_dirs.extend(collect_cli_flag_values(&args, "--exclude-dir"));
    let cli_archive_prefix = collect_cli_flag_values(&args, "--archive-prefix")
        .into_iter()
        .last();
    let effective_archive_prefix = cli_archive_prefix
        .as_deref()
        .or(req.archive_prefix.as_deref());

    let filter = match BackupFilterOptions::from_raw(
        &merged_include_exts,
        &merged_exclude_dirs,
        effective_archive_prefix,
    ) {
        Ok(f) => f,
        Err(err) => {
            let err_json = match req.mode.as_str() {
                "cdc" => serde_json::to_string(&CdcCreateResult::from_error(&err)),
                "incremental" => serde_json::to_string(&IncrementalBackupResult::from_error(&err)),
                _ => serde_json::to_string(&CreateBackupResult::from_error(&err)),
            }
            .unwrap_or_else(|_| "{\"ok\":false,\"error\":\"invalid filter options\"}".to_string());
            let mut out = io::stdout().lock();
            let _ = writeln!(out, "{RESULT_PREFIX}{err_json}");
            let _ = out.flush();
            return ExitCode::SUCCESS;
        }
    };

    let mut callback = StdoutProgressCallback;
    let pass_ref = req.passphrase.as_deref().filter(|p| !p.is_empty());
    let direct_source_paths: Vec<String> = req
        .source_paths
        .iter()
        .map(|p| resolve_direct_storage_source_path(p))
        .collect();
    let direct_output_path = resolve_direct_storage_path(&req.output_path);
    let direct_vault_dir = resolve_direct_storage_path(&req.vault_dir);
    let direct_new_index_path = resolve_direct_storage_path(&req.new_index_path);
    let direct_base_index_path = req.base_index_path.as_deref().map(resolve_direct_storage_path);

    let result_json = match req.mode.as_str() {
        "cdc" => {
            let mut res = match cdc_create_snapshot_with_options(
                &direct_vault_dir,
                &req.manifest_json,
                &direct_source_paths,
                &req.archive_entries,
                req.compression_level,
                &req.cancel_flag_path,
                &filter,
                &mut callback,
            ) {
                Ok(ok) => ok,
                Err(err) => CdcCreateResult::from_error(&err),
            };
            // 目录索引只保存用户选定的挂载路径，底层 /data/media 路径不能由普通应用直接访问。
            if let Some(id) = &res.snapshot_id {
                res.snapshot_path = Some(format!("{}/snapshots/{id}.json", req.vault_dir.trim_end_matches('/')));
            }
            serde_json::to_string(&res).unwrap_or_else(|_| "{\"ok\":false,\"error\":\"serialize failed\"}".to_string())
        }
        "incremental" => {
            let mut res = match create_incremental_backup_with_options(
                &req.manifest_json,
                &direct_source_paths,
                &req.archive_entries,
                direct_base_index_path.as_deref(),
                &direct_output_path,
                &direct_new_index_path,
                req.compression_level,
                pass_ref,
                &req.cancel_flag_path,
                &filter,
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
        "full" => {
            let mut res = match create_backup_with_options(
                &req.manifest_json,
                &direct_source_paths,
                &req.archive_entries,
                &direct_output_path,
                req.compression_level,
                pass_ref,
                &req.cancel_flag_path,
                &filter,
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
        other => {
            let err = cratebackup_core::error::CoreError::InvalidArgument(format!(
                "不支持的 CLI 备份模式: {other}"
            ));
            let res = CreateBackupResult::from_error(&err);
            serde_json::to_string(&res).unwrap_or_else(|_| "{\"ok\":false,\"error\":\"unsupported cli backup mode\"}".to_string())
        }
    };

    let mut out = io::stdout().lock();
    let _ = writeln!(out, "{RESULT_PREFIX}{result_json}");
    let _ = out.flush();
    ExitCode::SUCCESS
}
