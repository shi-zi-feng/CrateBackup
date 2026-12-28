//! CrateBackup Root 原生备份与相册恢复 CLI 执行入口。
//!
//! 打包为 `jniLibs/<abi>/libcratebackup_cli.so` 随 APK 自动解压至 `nativeLibraryDir`（带可执行权限）。
//! 在 Root 模式下由 `su --mount-master` 直接以 `uid=0` 启动，零拷贝流式读取目标应用的
//! `/data/user/<uid>/<pkg>`、`/data/user_de/<uid>/<pkg>` 与 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`，
//! 彻底省去 GB 级数据暂存拷贝、`chown -R` 与双倍磁盘 I/O 开销。

use std::env;
use std::fs;
use std::io::{self, Write};
use std::path::{Component, Path};
use std::process::ExitCode;

use cratebackup_core::archive::{
    create_backup_with_options, verify_archive_with_progress, BackupFilterOptions, CreateBackupResult,
    VerifyArchiveResult,
};
use cratebackup_core::cdc_vault::{
    cdc_create_snapshot_with_options, cdc_restore_snapshot, resolve_cdc_vault_from_snapshot,
    CdcCreateResult, CdcRestoreResult,
};
use cratebackup_core::error::{CoreError, CoreResult};
use cratebackup_core::incremental::{
    create_incremental_backup_with_options, IncrementalBackupResult,
};
use cratebackup_core::progress::ProgressCallback;
use serde::{Deserialize, Serialize};

mod media_restore;

/// 当前应用包名，用于严格限定 Root CDC 恢复目标只能落在应用自身私有暂存目录内。
#[cfg(any(target_os = "android", target_os = "linux"))]
const APP_PACKAGE_NAME: &str = "io.cratebackup.app";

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

/// 私有请求文件中的 Root CDC 按需恢复参数。
#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct RestoreCdcRequest {
    /// 原始 CDC 快照文件绝对路径。
    snapshot_path: String,
    /// 调用方新建且为空的应用私有暂存目录绝对路径。
    target_dir: String,
    /// 协作式取消标志文件路径（可为空字符串）。
    #[serde(default)]
    cancel_flag_path: String,
    /// 调用方应用 UID（用于校验暂存目录归属并禁止越界写入真实应用目录）。
    caller_uid: u32,
}

/// 判断命令行参数是否指定了 `--restore-cdc` 子命令。
fn is_restore_cdc_command(args: &[String]) -> bool {
    args.iter()
        .skip(1)
        .any(|arg| arg == "--restore-cdc" || arg.starts_with("--restore-cdc="))
}

/// 解析 `--restore-cdc` 子命令的请求 JSON 文件路径。
///
/// 优先支持跨人约定的 `--restore-cdc <request.json>` 与 `--restore-cdc=<request.json>`，
/// 同时兼容 `--restore-cdc --request <request.json>` 形式。
fn resolve_restore_cdc_request_path(args: &[String]) -> Option<String> {
    if let Some(req) = collect_cli_flag_values(args, "--request")
        .into_iter()
        .last()
    {
        if !req.trim().is_empty() {
            return Some(req);
        }
    }
    let mut i = 1usize;
    while i < args.len() {
        if args[i] == "--restore-cdc" {
            if let Some(next) = args.get(i + 1) {
                if !next.starts_with("--") && !next.trim().is_empty() {
                    return Some(next.clone());
                }
            }
        } else if let Some(val) = args[i].strip_prefix("--restore-cdc=") {
            if !val.trim().is_empty() {
                return Some(val.to_string());
            }
        }
        i += 1;
    }
    None
}

/// 校验路径必须为不含 `.`、`..` 或 NUL 字符的绝对路径。
fn validate_clean_absolute_path(path: &Path, err_msg: &str) -> CoreResult<()> {
    let raw = path
        .to_str()
        .ok_or_else(|| CoreError::InvalidArgument(err_msg.into()))?;
    if !path.is_absolute() || raw.contains('\0') {
        return Err(CoreError::InvalidArgument(err_msg.into()));
    }
    for comp in path.components() {
        match comp {
            Component::RootDir | Component::Normal(_) => {}
            Component::CurDir | Component::ParentDir | Component::Prefix(_) => {
                return Err(CoreError::InvalidArgument(err_msg.into()));
            }
        }
    }
    Ok(())
}

/// 判断给定绝对路径是否严格位于 `io.cratebackup.app` 应用私有目录下的子目录中（排除应用根目录本身）。
#[cfg(any(target_os = "android", target_os = "linux"))]
fn is_in_app_private_staging(path: &Path, user_id: u32) -> bool {
    let segments: Vec<&str> = path
        .components()
        .filter_map(|comp| match comp {
            Component::RootDir => None,
            Component::Normal(s) => s.to_str(),
            _ => Some("\0"),
        })
        .collect();
    if segments.contains(&"\0") {
        return false;
    }
    let uid_str = user_id.to_string();
    let in_internal_user = segments.len() >= 5
        && segments[0] == "data"
        && (segments[1] == "user" || segments[1] == "user_de")
        && segments[2] == uid_str
        && segments[3] == APP_PACKAGE_NAME;
    let in_legacy_data = user_id == 0
        && segments.len() >= 4
        && segments[0] == "data"
        && segments[1] == "data"
        && segments[2] == APP_PACKAGE_NAME;
    let in_external_private = segments.len() >= 7
        && ((segments[0] == "data" && segments[1] == "media" && segments[2] == uid_str)
            || (segments[0] == "storage"
                && segments[1] == "emulated"
                && segments[2] == uid_str))
        && segments[3] == "Android"
        && segments[4] == "data"
        && segments[5] == APP_PACKAGE_NAME;
    in_internal_user || in_legacy_data || in_external_private
}

/// 校验 Root CDC 恢复目标目录必须为调用方新建且空的私有暂存目录。
///
/// 在 Android/Linux 平台上通过 `openat(..., OFlags::DIRECTORY | OFlags::NOFOLLOW)` 原子打开目录描述符，
/// 核验属主与 `caller_uid` 一致、目录完全为空且规范化路径位于应用私有边界内，彻底禁止猜测或写入真实应用目录。
fn validate_cdc_restore_target_dir(target_dir: &Path, caller_uid: u32) -> CoreResult<()> {
    validate_clean_absolute_path(target_dir, "CDC 恢复目标目录路径无效")?;
    if caller_uid == 0 {
        return Err(CoreError::InvalidArgument("调用方 UID 无效".into()));
    }

    #[cfg(any(target_os = "android", target_os = "linux"))]
    {
        use rustix::fs::{fstat, openat, Dir, Mode, OFlags, CWD};

        #[cfg(target_os = "android")]
        {
            if caller_uid % 100_000 < 10_000 {
                return Err(CoreError::InvalidArgument("调用方应用 UID 无效".into()));
            }
        }
        let user_id = caller_uid / 100_000;
        let target_fd = openat(
            CWD,
            target_dir,
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC,
            Mode::empty(),
        )
        .map_err(|_| CoreError::InvalidArgument("CDC 恢复目标目录不存在或不是真实目录".into()))?;
        let stat = fstat(&target_fd)
            .map_err(|_| CoreError::InvalidArgument("无法读取 CDC 恢复目标目录属主".into()))?;
        if stat.st_uid != caller_uid {
            return Err(CoreError::InvalidArgument(
                "CDC 恢复目标目录属主与调用方 UID 不匹配".into(),
            ));
        }

        // 严格验证调用方新建的私有暂存目录当前完全为空，防止误覆盖已有应用数据。
        let dir_iter = Dir::read_from(&target_fd)
            .map_err(|_| CoreError::InvalidArgument("无法枚举 CDC 恢复目标目录".into()))?;
        for entry_res in dir_iter {
            let entry = entry_res
                .map_err(|_| CoreError::InvalidArgument("无法读取 CDC 恢复目标目录项".into()))?;
            if !matches!(entry.file_name().to_bytes(), b"." | b"..") {
                return Err(CoreError::InvalidArgument(
                    "CDC 恢复目标目录必须为空目录".into(),
                ));
            }
        }

        let canonical = fs::canonicalize(target_dir)
            .map_err(|_| CoreError::InvalidArgument("无法解析 CDC 恢复目标目录规范路径".into()))?;
        #[cfg(target_os = "android")]
        {
            if !is_in_app_private_staging(target_dir, user_id)
                || !is_in_app_private_staging(&canonical, user_id)
            {
                return Err(CoreError::InvalidArgument(
                    "CDC 恢复目标目录超出应用私有暂存边界".into(),
                ));
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let is_android_data_tree = canonical.starts_with("/data/user")
                || canonical.starts_with("/data/user_de")
                || canonical.starts_with("/data/data");
            if is_android_data_tree && !is_in_app_private_staging(&canonical, user_id) {
                return Err(CoreError::InvalidArgument(
                    "CDC 恢复目标目录超出应用私有暂存边界".into(),
                ));
            }
        }
    }

    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    {
        let meta = fs::symlink_metadata(target_dir)
            .map_err(|_| CoreError::InvalidArgument("CDC 恢复目标目录不存在".into()))?;
        if meta.file_type().is_symlink() || !meta.is_dir() {
            return Err(CoreError::InvalidArgument("CDC 恢复目标目录无效".into()));
        }
        let mut iter = fs::read_dir(target_dir)
            .map_err(|_| CoreError::InvalidArgument("无法读取 CDC 恢复目标目录".into()))?;
        if iter.next().is_some() {
            return Err(CoreError::InvalidArgument(
                "CDC 恢复目标目录必须为空目录".into(),
            ));
        }
    }

    Ok(())
}

/// 将 Root CDC 恢复过程中的底层错误收敛为不含敏感路径或用户数据的脱敏文案。
fn sanitize_cdc_restore_error(err: &CoreError) -> String {
    match err {
        CoreError::Cancelled => "cancelled".to_string(),
        CoreError::InvalidArgument(msg) => msg.clone(),
        CoreError::ChecksumMismatch { .. } => "去重分块完整性校验失败".to_string(),
        CoreError::InvalidArchive(_) => "去重快照格式无效或分块数据不完整".to_string(),
        CoreError::PathTraversal(_) => "检测到不安全的快照恢复路径".to_string(),
        CoreError::Utf8(_) | CoreError::Json(_) => "去重快照元数据解析失败".to_string(),
        CoreError::Io(_) => "去重快照读取或暂存写入失败".to_string(),
        _ => "去重快照恢复执行失败".to_string(),
    }
}

/// 执行 Root CDC 按需恢复核心流程：校验私有暂存目标、推导去重仓库并仅读取引用块逐块校验还原。
///
/// 不对恢复目标执行 `chown`/`chmod`（由调用方 Kotlin 仅针对本次私有暂存输出处理属主与权限）。
fn execute_restore_cdc(
    req: &RestoreCdcRequest,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CdcRestoreResult> {
    if req.snapshot_path.trim().is_empty() || req.target_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "CDC 恢复请求缺少必要路径参数".into(),
        ));
    }

    validate_clean_absolute_path(Path::new(&req.snapshot_path), "CDC 快照路径无效")?;
    validate_cdc_restore_target_dir(Path::new(&req.target_dir), req.caller_uid)?;

    let direct_snapshot_path = resolve_direct_storage_source_path(&req.snapshot_path);
    let snapshot_meta = fs::symlink_metadata(&direct_snapshot_path)
        .map_err(|_| CoreError::InvalidArgument("CDC 快照文件不存在或不可访问".into()))?;
    if snapshot_meta.file_type().is_symlink() || !snapshot_meta.is_file() {
        return Err(CoreError::InvalidArgument("CDC 快照路径不是有效文件".into()));
    }

    let vault_dir = resolve_cdc_vault_from_snapshot(Path::new(&direct_snapshot_path))?;
    let vault_dir_str = vault_dir
        .to_str()
        .ok_or_else(|| CoreError::Utf8("CDC 仓库路径包含无效 UTF-8 字符".into()))?;

    cdc_restore_snapshot(
        vault_dir_str,
        &direct_snapshot_path,
        &req.target_dir,
        &req.cancel_flag_path,
        callback,
    )
}

/// 同步解析 UTF-8 请求并执行 Root CDC 按需恢复，通过 `@@PROGRESS:` 实时上报进度、
/// `@@RESULT:` 输出单行结构化结果 JSON（失败文案脱敏，不含敏感信息）。
fn run_restore_cdc(raw: &str) -> ExitCode {
    let mut callback = StdoutProgressCallback;
    let result = match serde_json::from_str::<RestoreCdcRequest>(raw) {
        Ok(req) => match execute_restore_cdc(&req, &mut callback) {
            Ok(ok_res) => ok_res,
            Err(err) => CdcRestoreResult {
                ok: false,
                files_restored: None,
                bytes_restored: None,
                manifest_json: None,
                elapsed_ms: None,
                avg_speed_bytes_per_sec: None,
                error: Some(sanitize_cdc_restore_error(&err)),
                cancelled: Some(err.is_cancelled()),
            },
        },
        Err(_) => CdcRestoreResult {
            ok: false,
            files_restored: None,
            bytes_restored: None,
            manifest_json: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            error: Some("CDC 恢复请求 JSON 格式无效".to_string()),
            cancelled: Some(false),
        },
    };

    let Ok(json) = serde_json::to_string(&result) else {
        return ExitCode::from(6);
    };
    let mut out = io::stdout().lock();
    if writeln!(out, "{RESULT_PREFIX}{json}").is_err() || out.flush().is_err() {
        return ExitCode::from(7);
    }
    ExitCode::SUCCESS
}

/// CLI 主入口：从 UTF-8 请求文件读取任务，按参数执行备份、校验、CDC 恢复、相册恢复或共享目录操作。
///
/// `--restore-cdc <request.json>` 与 `--restore-media` 使用独立请求结构；备份可附带目录过滤参数。
/// 参数或 I/O 失败时返回非零退出码，执行结果通过标准输出回传。
fn main() -> ExitCode {
    let args: Vec<String> = env::args().collect();
    if is_restore_cdc_command(&args) {
        let Some(req_path) = resolve_restore_cdc_request_path(&args) else {
            eprintln!("missing --restore-cdc <request.json>");
            return ExitCode::from(2);
        };
        let raw = match fs::read_to_string(&req_path) {
            Ok(content) => content,
            Err(err) => {
                eprintln!("failed to read restore-cdc request: {err}");
                return ExitCode::from(3);
            }
        };
        return run_restore_cdc(&raw);
    }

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
