//! 纯 Rust 合成负载生成器与 4 套件回环性能基准测试引擎。
//!
//! 在 `<work_dir>/bench_tmp` 中生成贴近真实 Android 应用数据分布的合成数据集
//! （`small_files`、`large_files`、`mixed`），分别压测：
//! - `local_full`：全量多线程 zstd + BLAKE3 备份与完整校验；
//! - `incremental`：基线快照 -> 变异约 5% 文件 -> 增量差分打包与校验；
//! - `ftp`：进程内回环 PASV/EPSV FTP 服务端（`127.0.0.1:0`）上传 + 下载 + BLAKE3 核对；
//! - `lan`：进程内回环 `CBL1` TCP 接收端（`127.0.0.1:0`）P2P 发送与 BLAKE3 核对。
//!
//! 使用 RAII 守卫确保无论正常结束、出错或被取消，所有临时合成数据均自动清理。

use std::fs::{self, File};
use std::io::{BufWriter, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::thread;
use std::time::Instant;

use serde::Serialize;

use crate::archive::{create_backup, verify_archive, COPY_BUF_SIZE};
use crate::error::{CoreError, CoreResult};
use crate::ftp_client::{ftp_download, ftp_upload, LoopbackFtpServer};
use crate::incremental::create_incremental_backup;
use crate::lan_transfer::{lan_receive_on_listener, lan_send_file};
use crate::progress::{CancelChecker, NoopProgressCallback, ProgressCallback, TOTAL_PROGRESS_CHUNKS};

/// 单项基准测试指标条目。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkEntry {
    /// 测试套件名（`local_full` / `incremental` / `ftp` / `lan`）。
    pub suite: String,
    /// 数据负载类型（`small_files` / `large_files` / `mixed`）。
    pub workload: String,
    /// 处理的文件数量。
    pub files_count: u64,
    /// 输入原始数据总字节数。
    pub total_bytes: u64,
    /// 输出归档或网络传输总字节数。
    pub output_bytes: u64,
    /// 核心操作耗时（毫秒）。
    pub elapsed_ms: u64,
    /// 吞吐速率（MB/s，按 1024*1024 字节 = 1 MiB 换算）。
    #[serde(rename = "throughputMBps")]
    pub throughput_mbps: f64,
    /// 压缩比（`outputBytes / totalBytes`）。
    pub compression_ratio: f64,
    /// 增量备份跳过的文件数（非增量套件为 0）。
    pub skipped_files: u64,
    /// 是否通过端到端 BLAKE3 完整性校验。
    pub blake3_verified: bool,
}

/// 基准测试套件汇总报告结构体（与 JNI JSON 契约一致）。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BenchmarkSuiteResult {
    /// 压测是否成功完成。
    pub ok: bool,
    /// 本次执行的规模挡位（`quick` 或 `standard`）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub scale: Option<String>,
    /// 全部子项累计总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub total_elapsed_ms: Option<u64>,
    /// 各项压测详细指标列表。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub results: Option<Vec<BenchmarkEntry>>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl BenchmarkSuiteResult {
    /// 根据核心错误构造失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            scale: None,
            total_elapsed_ms: None,
            results: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 临时基准目录 RAII 清理守卫，离开作用域时无条件删除 `<work_dir>/bench_tmp`。
struct BenchDirGuard {
    /// 需要清理的临时目录路径。
    dir: PathBuf,
}

impl Drop for BenchDirGuard {
    /// 递归删除合成测试目录，忽略已删除或权限导致的非致命错误。
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.dir);
    }
}

/// 合成数据集描述。
struct SyntheticDataset {
    /// 数据集根目录。
    data_dir: PathBuf,
    /// 生成的文件列表（用于增量测试按比例变异）。
    files: Vec<PathBuf>,
    /// 原始数据总字节数。
    total_bytes: u64,
}

/// 轻量确定性 XorShift64 伪随机数生成器（用于高速生成贴近真实的混合可压缩/不可压缩块）。
struct FastRng {
    /// 内部 64 位状态。
    state: u64,
}

impl FastRng {
    /// 使用非零种子初始化生成器。
    fn new(seed: u64) -> Self {
        Self {
            state: if seed == 0 { 0x9E37_79B9_7F4A_7C15 } else { seed },
        }
    }

    /// 生成下一个 64 位伪随机数。
    fn next_u64(&mut self) -> u64 {
        let mut x = self.state;
        x ^= x << 13;
        x ^= x >> 7;
        x ^= x << 17;
        self.state = x;
        x
    }

    /// 生成 `[min, max]` 闭区间内的伪随机字节长度。
    fn range_usize(&mut self, min: usize, max: usize) -> usize {
        if max <= min {
            return min;
        }
        min + (self.next_u64() as usize % (max - min + 1))
    }

    /// 将混合模式（前半可压缩结构化文本、后半高熵字节）填充至缓冲区。
    fn fill_realistic(&mut self, buf: &mut [u8], compressible: bool) {
        if compressible {
            let pattern = b"{\"cratebackup\":\"bench\",\"key\":\"pref_value_0123456789\",\"ok\":true}\n";
            let mut offset = 0;
            while offset < buf.len() {
                let take = pattern.len().min(buf.len() - offset);
                buf[offset..offset + take].copy_from_slice(&pattern[..take]);
                offset += take;
            }
            // 混入少量随机字节避免所有块完全重复
            if buf.len() >= 16 {
                let r = self.next_u64().to_le_bytes();
                buf[0..8].copy_from_slice(&r);
            }
        } else {
            let mut i = 0;
            while i + 8 <= buf.len() {
                let v = self.next_u64().to_le_bytes();
                buf[i..i + 8].copy_from_slice(&v);
                i += 8;
            }
            for byte in &mut buf[i..] {
                *byte = (self.next_u64() & 0xFF) as u8;
            }
        }
    }
}

/// 运行纯 Rust 合成工作负载与 4 套件性能基准测试。
///
/// # 参数
/// - `work_dir`: 可写临时工作目录（内部创建 `<work_dir>/bench_tmp` 并在退出时自动清理）。
/// - `suite`: `local_full` | `incremental` | `ftp` | `lan` | `all`。
/// - `workload`: `small_files` | `large_files` | `mixed` | `all`。
/// - `scale`: `quick` | `standard`。
/// - `cancel_flag_path`: 协作式取消标志文件路径。
/// - `callback`: 64 分片整体进度回调。
pub fn run_benchmark_suite(
    work_dir: &str,
    suite: &str,
    workload: &str,
    scale: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<BenchmarkSuiteResult> {
    if work_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "work_dir must not be empty".into(),
        ));
    }
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let suites = resolve_suites(suite)?;
    let workloads = resolve_workloads(workload)?;
    let norm_scale = match scale.trim().to_ascii_lowercase().as_str() {
        "standard" => "standard",
        _ => "quick",
    };

    let bench_root = Path::new(work_dir).join("bench_tmp");
    let _ = fs::remove_dir_all(&bench_root);
    fs::create_dir_all(&bench_root)?;
    let _guard = BenchDirGuard {
        dir: bench_root.clone(),
    };

    let started = Instant::now();
    let total_steps = (suites.len() * workloads.len()).max(1) as u64;
    let mut completed_steps: u64 = 0;
    let mut results: Vec<BenchmarkEntry> = Vec::new();

    for wl in &workloads {
        cancel_checker.check()?;
        let wl_root = bench_root.join(wl);
        let dataset = generate_workload(&wl_root, wl, norm_scale, &cancel_checker)?;

        // 供 ftp 与 lan 套件复用的基准归档（避免重复打包影响网络吞吐读数）
        let mut cached_archive: Option<(PathBuf, String, u64)> = None;

        for st in &suites {
            cancel_checker.check()?;
            let entry = match *st {
                "local_full" => {
                    let archive_path = wl_root.join("local_full.cbak");
                    let (entry, blake3_hex, arc_size) = run_local_full_suite(
                        wl,
                        &dataset,
                        &archive_path,
                        cancel_flag_path,
                    )?;
                    cached_archive = Some((archive_path, blake3_hex, arc_size));
                    entry
                }
                "incremental" => {
                    run_incremental_suite(wl, &wl_root, &dataset, cancel_flag_path)?
                }
                "ftp" => {
                    let (arc_path, expected_hash, arc_size) = ensure_bench_archive(
                        &mut cached_archive,
                        &wl_root,
                        &dataset,
                        cancel_flag_path,
                    )?;
                    run_ftp_suite(
                        wl,
                        &wl_root,
                        &arc_path,
                        &expected_hash,
                        arc_size,
                        cancel_flag_path,
                    )?
                }
                "lan" => {
                    let (arc_path, expected_hash, arc_size) = ensure_bench_archive(
                        &mut cached_archive,
                        &wl_root,
                        &dataset,
                        cancel_flag_path,
                    )?;
                    run_lan_suite(
                        wl,
                        &wl_root,
                        &arc_path,
                        &expected_hash,
                        arc_size,
                        cancel_flag_path,
                    )?
                }
                _ => continue,
            };

            results.push(entry);
            completed_steps += 1;
            let chunk = (((completed_steps as f64) / (total_steps as f64))
                * TOTAL_PROGRESS_CHUNKS as f64)
                .round() as i32;
            callback.on_progress(
                chunk.clamp(1, TOTAL_PROGRESS_CHUNKS - 1),
                TOTAL_PROGRESS_CHUNKS,
                completed_steps,
                total_steps,
                0,
            );
        }

        // 每个负载测完立即释放磁盘空间，避免手机低剩余空间爆盘
        let _ = fs::remove_dir_all(&wl_root);
    }

    callback.on_progress(
        TOTAL_PROGRESS_CHUNKS,
        TOTAL_PROGRESS_CHUNKS,
        total_steps,
        total_steps,
        0,
    );

    Ok(BenchmarkSuiteResult {
        ok: true,
        scale: Some(norm_scale.to_string()),
        total_elapsed_ms: Some(started.elapsed().as_millis() as u64),
        results: Some(results),
        error: None,
        cancelled: None,
    })
}

/// 解析待运行的测试套件列表。
fn resolve_suites(suite: &str) -> CoreResult<Vec<&'static str>> {
    match suite.trim().to_ascii_lowercase().as_str() {
        "" | "all" => Ok(vec!["local_full", "incremental", "ftp", "lan"]),
        "local_full" => Ok(vec!["local_full"]),
        "incremental" => Ok(vec!["incremental"]),
        "ftp" => Ok(vec!["ftp"]),
        "lan" => Ok(vec!["lan"]),
        other => Err(CoreError::InvalidArgument(format!(
            "unsupported benchmark suite: {}",
            other
        ))),
    }
}

/// 解析待运行的数据负载列表。
fn resolve_workloads(workload: &str) -> CoreResult<Vec<&'static str>> {
    match workload.trim().to_ascii_lowercase().as_str() {
        "" | "all" => Ok(vec!["small_files", "large_files", "mixed"]),
        "small_files" => Ok(vec!["small_files"]),
        "large_files" => Ok(vec!["large_files"]),
        "mixed" => Ok(vec!["mixed"]),
        other => Err(CoreError::InvalidArgument(format!(
            "unsupported benchmark workload: {}",
            other
        ))),
    }
}

/// 按指定负载与规模生成合成测试文件集合。
fn generate_workload(
    wl_root: &Path,
    workload: &str,
    scale: &str,
    cancel_checker: &CancelChecker,
) -> CoreResult<SyntheticDataset> {
    let data_dir = wl_root.join("dataset");
    fs::create_dir_all(&data_dir)?;
    let mut rng = FastRng::new(0xC0DE_BA5E_2026_1209);
    let mut files = Vec::new();
    let mut total_bytes: u64 = 0;

    let (small_count, small_min, small_max, large_count, large_size_mb) =
        match (workload, scale) {
            ("small_files", "standard") => (2000usize, 4 * 1024usize, 32 * 1024usize, 0usize, 0usize),
            ("small_files", _) => (500, 8 * 1024, 24 * 1024, 0, 0),
            ("large_files", "standard") => (0, 0, 0, 4, 64),
            ("large_files", _) => (0, 0, 0, 2, 32),
            ("mixed", "standard") => (500, 4 * 1024, 32 * 1024, 2, 32),
            _ => (300, 8 * 1024, 24 * 1024, 1, 32),
        };

    // 1. 生成小文件（分散至 16 个子目录模拟真实 SharedPrefs/DB/Cache 结构）
    let mut small_buf = vec![0u8; small_max.max(4096)];
    for i in 0..small_count {
        cancel_checker.check()?;
        let sub = data_dir.join(format!("shard_{:02}", i % 16));
        if i < 16 {
            fs::create_dir_all(&sub)?;
        }
        let sz = rng.range_usize(small_min, small_max);
        let compressible = (i % 4) != 0;
        rng.fill_realistic(&mut small_buf[..sz], compressible);
        let file_path = sub.join(format!("item_{:04}.dat", i));
        fs::write(&file_path, &small_buf[..sz])?;
        files.push(file_path);
        total_bytes = total_bytes.saturating_add(sz as u64);
    }

    // 2. 生成大文件（模拟 APK/OBB/媒体资源：256 KiB 流式写入避免大内存峰值）
    let mut chunk_buf = vec![0u8; COPY_BUF_SIZE];
    for j in 0..large_count {
        cancel_checker.check()?;
        let file_path = data_dir.join(format!("blob_{:02}.bin", j));
        let mut writer = BufWriter::with_capacity(COPY_BUF_SIZE, File::create(&file_path)?);
        let target_bytes = (large_size_mb as u64) * 1024 * 1024;
        let mut written: u64 = 0;
        let mut block_idx: u64 = 0;
        while written < target_bytes {
            cancel_checker.check()?;
            let to_write = ((target_bytes - written) as usize).min(chunk_buf.len());
            // 约 40% 可压缩段 + 60% 高熵段，贴近真实应用资源
            let compressible = (block_idx % 5) < 2;
            rng.fill_realistic(&mut chunk_buf[..to_write], compressible);
            writer.write_all(&chunk_buf[..to_write])?;
            written += to_write as u64;
            block_idx += 1;
        }
        writer.flush()?;
        files.push(file_path);
        total_bytes = total_bytes.saturating_add(target_bytes);
    }

    Ok(SyntheticDataset {
        data_dir,
        files,
        total_bytes,
    })
}

/// 确保已有基准 `.cbak` 文件可供 FTP/LAN 套件传输。
fn ensure_bench_archive(
    cached: &mut Option<(PathBuf, String, u64)>,
    wl_root: &Path,
    dataset: &SyntheticDataset,
    cancel_flag_path: &str,
) -> CoreResult<(PathBuf, String, u64)> {
    if let Some(ref existing) = cached {
        if existing.0.exists() {
            return Ok(existing.clone());
        }
    }
    let archive_path = wl_root.join("transfer_payload.cbak");
    let mut noop = NoopProgressCallback;
    let created = create_backup(
        r#"{"bench":"transfer_payload"}"#,
        &[dataset.data_dir.to_string_lossy().to_string()],
        &["data".to_string()],
        &archive_path.to_string_lossy(),
        6,
        None,
        cancel_flag_path,
        &mut noop,
    )?;
    let hash = created.blake3.unwrap_or_default();
    let sz = created.archive_size.unwrap_or(0);
    let tuple = (archive_path, hash, sz);
    *cached = Some(tuple.clone());
    Ok(tuple)
}

/// 执行 `local_full` 基准测试（全量备份 + BLAKE3 完整性校验）。
fn run_local_full_suite(
    workload: &str,
    dataset: &SyntheticDataset,
    archive_path: &Path,
    cancel_flag_path: &str,
) -> CoreResult<(BenchmarkEntry, String, u64)> {
    let mut noop = NoopProgressCallback;
    let started = Instant::now();
    let created = create_backup(
        r#"{"bench":"local_full"}"#,
        &[dataset.data_dir.to_string_lossy().to_string()],
        &["data".to_string()],
        &archive_path.to_string_lossy(),
        6,
        None,
        cancel_flag_path,
        &mut noop,
    )?;
    let elapsed_ms = started.elapsed().as_millis().max(1) as u64;
    let blake3_hex = created.blake3.clone().unwrap_or_default();
    let out_bytes = created.archive_size.unwrap_or(0);
    let verified = verify_archive(&archive_path.to_string_lossy(), Some(&blake3_hex), None)?;

    let entry = BenchmarkEntry {
        suite: "local_full".to_string(),
        workload: workload.to_string(),
        files_count: created.files_count.unwrap_or(dataset.files.len() as u64),
        total_bytes: dataset.total_bytes,
        output_bytes: out_bytes,
        elapsed_ms,
        throughput_mbps: calc_mbps(dataset.total_bytes, elapsed_ms),
        compression_ratio: calc_ratio(out_bytes, dataset.total_bytes),
        skipped_files: 0,
        blake3_verified: verified.ok && verified.valid,
    };
    Ok((entry, blake3_hex, out_bytes))
}

/// 执行 `incremental` 基准测试（建立基线 -> 变异约 5% 文件 -> 增量打包 + BLAKE3 校验）。
fn run_incremental_suite(
    workload: &str,
    wl_root: &Path,
    dataset: &SyntheticDataset,
    cancel_flag_path: &str,
) -> CoreResult<BenchmarkEntry> {
    let base_archive = wl_root.join("inc_base.cbak");
    let base_index = wl_root.join("inc_base.index.json");
    let delta_archive = wl_root.join("inc_delta.cbak");
    let delta_index = wl_root.join("inc_delta.index.json");
    let mut noop = NoopProgressCallback;

    // 1. 生成全量基线索引
    let _ = create_incremental_backup(
        r#"{"bench":"inc_base"}"#,
        &[dataset.data_dir.to_string_lossy().to_string()],
        &["data".to_string()],
        None,
        &base_archive.to_string_lossy(),
        &base_index.to_string_lossy(),
        6,
        None,
        cancel_flag_path,
        &mut noop,
    )?;

    // 2. 变异约 5% 文件（至少 1 个文件）模拟日常使用增量变更
    let mutate_count = (dataset.files.len() / 20).max(1);
    for path in dataset.files.iter().take(mutate_count) {
        let mut f = fs::OpenOptions::new().append(true).open(path)?;
        f.write_all(b"\nMUTATED_FOR_INCREMENTAL_BENCHMARK_2026\n")?;
        f.flush()?;
    }

    // 3. 计时执行增量差分扫描 + 打包
    let started = Instant::now();
    let inc = create_incremental_backup(
        r#"{"bench":"inc_delta"}"#,
        &[dataset.data_dir.to_string_lossy().to_string()],
        &["data".to_string()],
        Some(&base_index.to_string_lossy()),
        &delta_archive.to_string_lossy(),
        &delta_index.to_string_lossy(),
        6,
        None,
        cancel_flag_path,
        &mut noop,
    )?;
    let elapsed_ms = started.elapsed().as_millis().max(1) as u64;
    let blake3_hex = inc.blake3.clone().unwrap_or_default();
    let out_bytes = inc.archive_size.unwrap_or(0);
    let verified = verify_archive(&delta_archive.to_string_lossy(), Some(&blake3_hex), None)?;

    Ok(BenchmarkEntry {
        suite: "incremental".to_string(),
        workload: workload.to_string(),
        files_count: inc.files_count.unwrap_or(0),
        total_bytes: dataset.total_bytes,
        output_bytes: out_bytes,
        elapsed_ms,
        throughput_mbps: calc_mbps(dataset.total_bytes, elapsed_ms),
        compression_ratio: calc_ratio(out_bytes, dataset.total_bytes),
        skipped_files: inc.skipped_files.unwrap_or(0),
        blake3_verified: verified.ok && verified.valid,
    })
}

/// 执行 `ftp` 基准测试（进程内回环 PASV/EPSV FTP 服务器上传 + 下载 + BLAKE3 核对）。
fn run_ftp_suite(
    workload: &str,
    wl_root: &Path,
    archive_path: &Path,
    expected_blake3: &str,
    archive_size: u64,
    cancel_flag_path: &str,
) -> CoreResult<BenchmarkEntry> {
    let ftp_root = wl_root.join("ftp_srv");
    let server = LoopbackFtpServer::start(ftp_root)?;
    let download_path = wl_root.join("ftp_downloaded.cbak");
    let mut noop = NoopProgressCallback;

    let started = Instant::now();
    let up = ftp_upload(
        "127.0.0.1",
        server.port,
        "bench",
        "benchpass",
        "/CrateBackup",
        &archive_path.to_string_lossy(),
        "bench.cbak",
        cancel_flag_path,
        &mut noop,
    )?;
    let down = ftp_download(
        "127.0.0.1",
        server.port,
        "bench",
        "benchpass",
        "/CrateBackup",
        "bench.cbak",
        &download_path.to_string_lossy(),
        cancel_flag_path,
        &mut noop,
    )?;
    let elapsed_ms = started.elapsed().as_millis().max(1) as u64;

    let total_xfer = up.bytes_transferred.unwrap_or(0) + down.bytes_transferred.unwrap_or(0);
    let hash_ok = up.blake3.as_deref() == Some(expected_blake3)
        && down.blake3.as_deref() == Some(expected_blake3);

    Ok(BenchmarkEntry {
        suite: "ftp".to_string(),
        workload: workload.to_string(),
        files_count: 1,
        total_bytes: total_xfer,
        output_bytes: archive_size,
        elapsed_ms,
        throughput_mbps: calc_mbps(total_xfer, elapsed_ms),
        compression_ratio: 1.0,
        skipped_files: 0,
        blake3_verified: hash_ok,
    })
}

/// 执行 `lan` 基准测试（进程内回环 `CBL2` 并行多流 TCP 接收线程 + 发送端全链路传输 + BLAKE3 核对）。
fn run_lan_suite(
    workload: &str,
    wl_root: &Path,
    archive_path: &Path,
    _expected_blake3: &str,
    archive_size: u64,
    cancel_flag_path: &str,
) -> CoreResult<BenchmarkEntry> {
    let recv_dir = wl_root.join("lan_recv");
    fs::create_dir_all(&recv_dir)?;
    let listener = TcpListener::bind("127.0.0.1:0")?;
    let port = listener.local_addr()?.port();
    let pairing = "BENCH-PAIR-2026";
    let recv_dir_str = recv_dir.to_string_lossy().to_string();
    let cancel_copy = cancel_flag_path.to_string();

    let recv_handle = thread::spawn(move || {
        let mut noop = NoopProgressCallback;
        lan_receive_on_listener(
            listener,
            pairing,
            &recv_dir_str,
            15_000,
            &cancel_copy,
            &mut noop,
        )
    });

    let mut noop = NoopProgressCallback;
    let started = Instant::now();
    let send_res = lan_send_file(
        "127.0.0.1",
        port,
        pairing,
        &archive_path.to_string_lossy(),
        "bench_lan.cbak",
        cancel_flag_path,
        &mut noop,
    )?;
    let recv_res = recv_handle
        .join()
        .map_err(|_| CoreError::Internal("LAN loopback receiver thread panicked".into()))??;
    let elapsed_ms = started.elapsed().as_millis().max(1) as u64;

    let hash_ok = send_res.peer_ack == Some(true)
        && send_res.blake3.is_some()
        && send_res.blake3 == recv_res.blake3
        && recv_res.bytes_transferred == Some(archive_size);

    Ok(BenchmarkEntry {
        suite: "lan".to_string(),
        workload: workload.to_string(),
        files_count: 1,
        total_bytes: archive_size,
        output_bytes: recv_res.bytes_transferred.unwrap_or(0),
        elapsed_ms,
        throughput_mbps: calc_mbps(archive_size, elapsed_ms),
        compression_ratio: 1.0,
        skipped_files: 0,
        blake3_verified: hash_ok,
    })
}

/// 将字节数与毫秒耗时换算为保留 2 位小数的 MB/s（MiB/s）。
fn calc_mbps(bytes: u64, elapsed_ms: u64) -> f64 {
    let secs = (elapsed_ms.max(1) as f64) / 1000.0;
    let mb = (bytes as f64) / (1024.0 * 1024.0);
    ((mb / secs) * 100.0).round() / 100.0
}

/// 计算保留 3 位小数的压缩比。
fn calc_ratio(output_bytes: u64, total_bytes: u64) -> f64 {
    if total_bytes == 0 {
        return 1.0;
    }
    (((output_bytes as f64) / (total_bytes as f64)) * 1000.0).round() / 1000.0
}
