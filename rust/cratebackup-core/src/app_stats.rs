//! 高性能应用数据体积统计与多源系统数据融合引擎。
//!
//! 本模块将原本在 Kotlin 层通过全盘 `du -sk` 或递归 `File.listFiles()` 实现的低效统计
//! 统一收口到 Rust 原生层，并优先复用 Android 系统「设置」已维护的底层存储配额统计数据：
//! 1. **实时系统配额（`storage_stats_manager`）**：复用 Android `StorageStatsManager`
//!    （底层由 `installd` 调用内核 `quotactl` O(1) 读取，零目录遍历）；
//! 2. **系统预计算缓存（`diskstats_cache`）**：直接由 Rust `serde_json` 毫秒级解析
//!    `/data/system/diskstats_cache.json`（即 `dumpsys diskstats` 对应数据源）；
//! 3. **定点分身兜底（`du_scoped_fallback`）**：仅针对无法通过主用户配额读取的分身空间
//!    （如 MIUI/HyperOS User 999）定点 `du -sk` 输出进行 64 位无溢出累加；
//! 4. **多线程原生遍历兜底（`rust_fs_walk`）**：无 Root 且未授予使用情况访问权限时，
//!    使用 Rust 多线程并发统计外部可读目录体积，替代低效的 JVM 递归遍历。

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::time::Instant;

use serde::{Deserialize, Serialize};

use crate::error::{CoreError, CoreResult};

/// 单条来自 Android `StorageStatsManager` 的实时应用存储统计记录。
#[derive(Debug, Clone, Deserialize)]
pub struct StorageStatsInput {
    /// Android 用户空间 ID（主空间为 `0`）。
    pub user_id: i32,
    /// 应用包名。
    pub package_name: String,
    /// 系统统计的应用本体大小（APK + OAT/ODEX，字节）。
    #[serde(default)]
    pub app_bytes: u64,
    /// 系统统计的应用总数据大小（含用户数据、外部数据与缓存，字节）。
    #[serde(default)]
    pub data_bytes: u64,
    /// 系统统计的应用缓存大小（字节）。
    #[serde(default)]
    pub cache_bytes: u64,
}

/// 非 Root 无使用情况权限时，需要 Rust 多线程直接扫描的目录任务。
#[derive(Debug, Clone, Deserialize)]
pub struct FallbackDirInput {
    /// 应用唯一键（格式 `"$userId:$packageName"`）。
    pub app_key: String,
    /// 待累加统计的目录绝对路径列表。
    #[serde(default)]
    pub paths: Vec<String>,
}

/// 传入 Rust 统计聚合引擎的完整 JSON 请求载荷。
#[derive(Debug, Clone, Default, Deserialize)]
pub struct AppStatsAggregateRequest {
    /// 来自 `StorageStatsManager` 的实时系统统计列表（最高优先级）。
    #[serde(default)]
    pub storage_stats: Vec<StorageStatsInput>,
    /// `/data/system/diskstats_cache.json` 的原始 UTF-8 JSON 文本（第二优先级，覆盖主用户 0）。
    #[serde(default)]
    pub diskstats_cache_json: Option<String>,
    /// 仅针对分身空间或缺失包执行定点 `du -sk` 的标准输出文本（第三优先级）。
    #[serde(default)]
    pub du_fallback_stdout: Option<String>,
    /// 非 Root 兜底场景下由 Rust 原生多线程统计的目录列表（第四优先级）。
    #[serde(default)]
    pub fallback_dirs: Vec<FallbackDirInput>,
}

/// 单个应用聚合后的存储统计条目。
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct AppDataStatItem {
    /// 应用唯一键（格式 `"$userId:$packageName"`）。
    pub app_key: String,
    /// 系统统计的应用本体大小（字节；未知时为 `0`）。
    pub app_bytes: u64,
    /// 应用总数据大小（字节，与系统设置「存储占用」数据口径一致）。
    pub data_bytes: u64,
    /// 应用缓存大小（字节；未知时为 `0`）。
    pub cache_bytes: u64,
    /// 扣除缓存后的净用户数据大小（`data_bytes.saturating_sub(cache_bytes)`）。
    pub net_data_bytes: u64,
    /// 数据来源标识：`storage_stats_manager`、`diskstats_cache`、`du_scoped_fallback` 或 `rust_fs_walk`。
    pub source: String,
}

/// Rust 应用数据体积统计引擎的统一 JSON 响应结构。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppStatsAggregateResult {
    /// 统计聚合流程是否成功执行。
    pub ok: bool,
    /// Rust 侧解析与聚合总耗时（毫秒）。
    pub elapsed_ms: u64,
    /// 成功产出统计结果的应用总数。
    pub total_apps: usize,
    /// 命中 `StorageStatsManager` 实时内核配额的应用数量。
    pub storage_stats_hits: usize,
    /// 命中 `/data/system/diskstats_cache.json` 系统缓存的应用数量。
    pub diskstats_cache_hits: usize,
    /// 命中定点 `du -sk` 兜底解析的应用数量。
    pub du_fallback_hits: usize,
    /// 命中 Rust 原生多线程目录遍历兜底的应用数量。
    pub rust_walk_hits: usize,
    /// 若解析了 `diskstats_cache.json`，记录其中的系统快照时间戳（毫秒）；否则为 `None`。
    pub diskstats_query_time: Option<i64>,
    /// 按 `app_key` 聚合后的最终统计条目列表。
    pub items: Vec<AppDataStatItem>,
    /// 失败时的可读错误描述；成功时为 `None`。
    pub error: Option<String>,
}

/// Android `/data/system/diskstats_cache.json` 的精简反序列化结构。
#[derive(Debug, Clone, Deserialize)]
struct RawDiskStatsCache {
    /// 系统上次更新磁盘统计缓存的时间戳（毫秒）。
    #[serde(rename = "queryTime", default)]
    query_time: Option<i64>,
    /// 与各体积数组下标一一对应的应用包名列表。
    #[serde(rename = "packageNames", default)]
    package_names: Vec<String>,
    /// 各应用本体大小列表（字节）。
    #[serde(rename = "appSizes", default)]
    app_sizes: Vec<u64>,
    /// 各应用数据大小列表（字节，含缓存）。
    #[serde(rename = "appDataSizes", default)]
    app_data_sizes: Vec<u64>,
    /// 各应用缓存大小列表（字节）。
    #[serde(rename = "cacheSizes", default)]
    cache_sizes: Vec<u64>,
}

/// 聚合来自多个系统统计源与应用兜底目录的体积数据，输出统一的 64 位字节统计结果。
///
/// 合并优先级从高到低依次为：
/// 1. `storage_stats_manager`（实时系统配额，与设置页完全同步）
/// 2. `diskstats_cache`（系统预计算缓存文件，毫秒级覆盖全机主空间应用）
/// 3. `du_scoped_fallback`（定点分身空间 `du -sk` 输出解析）
/// 4. `rust_fs_walk`（非 Root 无权限时的 Rust 多线程目录统计）
///
/// # 参数
/// - `request_json`: UTF-8 编码的 [`AppStatsAggregateRequest`] JSON 文本。
///
/// # 返回
/// 包含各应用字节数与命中来源统计的 [`AppStatsAggregateResult`]。
pub fn aggregate_app_data_stats(request_json: &str) -> CoreResult<AppStatsAggregateResult> {
    let started = Instant::now();
    let req: AppStatsAggregateRequest = serde_json::from_str(request_json).map_err(|err| {
        CoreError::InvalidArgument(format!("解析应用统计请求 JSON 失败: {err}"))
    })?;

    let mut merged: HashMap<String, AppDataStatItem> = HashMap::new();
    let mut storage_stats_hits = 0usize;
    let mut diskstats_cache_hits = 0usize;
    let mut du_fallback_hits = 0usize;
    let mut rust_walk_hits = 0usize;
    let mut diskstats_query_time: Option<i64> = None;

    // 1. 优先写入 Android StorageStatsManager 实时配额数据（最高精度与实时性）
    for entry in req.storage_stats {
        if entry.user_id < 0 || !is_valid_package_name(&entry.package_name) {
            continue;
        }
        let app_key = format!("{}:{}", entry.user_id, entry.package_name);
        let net_data = entry.data_bytes.saturating_sub(entry.cache_bytes);
        if merged
            .insert(
                app_key.clone(),
                AppDataStatItem {
                    app_key,
                    app_bytes: entry.app_bytes,
                    data_bytes: entry.data_bytes,
                    cache_bytes: entry.cache_bytes,
                    net_data_bytes: net_data,
                    source: "storage_stats_manager".to_string(),
                },
            )
            .is_none()
        {
            storage_stats_hits += 1;
        }
    }

    // 2. 使用系统预计算的 /data/system/diskstats_cache.json 补齐主空间 (user 0) 缺失项
    if let Some(raw_cache) = req.diskstats_cache_json.as_deref() {
        let trimmed = raw_cache.trim();
        if !trimmed.is_empty() {
            if let Ok(parsed) = serde_json::from_str::<RawDiskStatsCache>(trimmed) {
                diskstats_query_time = parsed.query_time;
                for (idx, pkg) in parsed.package_names.iter().enumerate() {
                    if !is_valid_package_name(pkg) {
                        continue;
                    }
                    let app_key = format!("0:{pkg}");
                    if merged.contains_key(&app_key) {
                        continue;
                    }
                    let app_bytes = parsed.app_sizes.get(idx).copied().unwrap_or(0);
                    let data_bytes = parsed.app_data_sizes.get(idx).copied().unwrap_or(0);
                    let cache_bytes = parsed.cache_sizes.get(idx).copied().unwrap_or(0);
                    let net_data = data_bytes.saturating_sub(cache_bytes);
                    merged.insert(
                        app_key.clone(),
                        AppDataStatItem {
                            app_key,
                            app_bytes,
                            data_bytes,
                            cache_bytes,
                            net_data_bytes: net_data,
                            source: "diskstats_cache".to_string(),
                        },
                    );
                    diskstats_cache_hits += 1;
                }
            }
        }
    }

    // 3. 解析定点分身空间（如 User 999）或缺失包的 du -sk 输出
    if let Some(du_stdout) = req.du_fallback_stdout.as_deref() {
        if !du_stdout.trim().is_empty() {
            let du_map = parse_du_sk_output(du_stdout);
            for (app_key, total_bytes) in du_map {
                if merged.contains_key(&app_key) {
                    continue;
                }
                merged.insert(
                    app_key.clone(),
                    AppDataStatItem {
                        app_key,
                        app_bytes: 0,
                        data_bytes: total_bytes,
                        cache_bytes: 0,
                        net_data_bytes: total_bytes,
                        source: "du_scoped_fallback".to_string(),
                    },
                );
                du_fallback_hits += 1;
            }
        }
    }

    // 4. 非 Root 且无使用情况访问权限时，使用 Rust 多线程直接遍历可读目录兜底
    let mut seen_walk_keys = std::collections::HashSet::new();
    let pending_walk: Vec<FallbackDirInput> = req
        .fallback_dirs
        .into_iter()
        .filter(|task| {
            !task.app_key.is_empty()
                && !merged.contains_key(&task.app_key)
                && seen_walk_keys.insert(task.app_key.clone())
        })
        .collect();
    if !pending_walk.is_empty() {
        let walked = measure_fallback_dirs_parallel(&pending_walk);
        for (app_key, total_bytes) in walked {
            if merged
                .insert(
                    app_key.clone(),
                    AppDataStatItem {
                        app_key,
                        app_bytes: 0,
                        data_bytes: total_bytes,
                        cache_bytes: 0,
                        net_data_bytes: total_bytes,
                        source: "rust_fs_walk".to_string(),
                    },
                )
                .is_none()
            {
                rust_walk_hits += 1;
            }
        }
    }

    let mut items: Vec<AppDataStatItem> = merged.into_values().collect();
    items.sort_by(|a, b| a.app_key.cmp(&b.app_key));
    let total_apps = items.len();

    Ok(AppStatsAggregateResult {
        ok: true,
        elapsed_ms: started.elapsed().as_millis() as u64,
        total_apps,
        storage_stats_hits,
        diskstats_cache_hits,
        du_fallback_hits,
        rust_walk_hits,
        diskstats_query_time,
        items,
        error: None,
    })
}

/// 解析 `du -sk` 标准输出为 `"$userId:$packageName" -> 总字节数` 映射表。
///
/// 全程采用 64 位 `u64::saturating_mul(1024)` 与 `saturating_add`，杜绝 30GB+/100GB+ 大应用溢出，
/// 仅接受标准 CE (`/data/user/<uid>/<pkg>`)、DE (`/data/user_de/<uid>/<pkg>`) 与外部存储
/// (`/data/media/<uid>/Android/{data,obb,media}/<pkg>`) 路径。
///
/// # 参数
/// - `stdout`: `du -sk` 命令的标准输出文本。
///
/// # 返回
/// 按 `app_key` 累加后的 64 位字节数映射表。
pub fn parse_du_sk_output(stdout: &str) -> HashMap<String, u64> {
    let mut totals: HashMap<String, u64> = HashMap::new();
    for raw_line in stdout.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let Some(split_idx) = line.find(|c: char| c == '\t' || c == ' ') else {
            continue;
        };
        let Ok(kib) = line[..split_idx].trim().parse::<u64>() else {
            continue;
        };
        let path = line[split_idx..].trim().trim_end_matches('/');
        let Some((uid, pkg)) = extract_uid_and_pkg_from_data_path(path) else {
            continue;
        };
        let key = format!("{uid}:{pkg}");
        let bytes = kib.saturating_mul(1024);
        let entry = totals.entry(key).or_insert(0);
        *entry = entry.saturating_add(bytes);
    }
    totals
}

/// 从 Android 数据目录绝对路径中提取 `(user_id, package_name)`。
///
/// 支持以下五类合法路径：
/// - `/data/user/<uid>/<pkg>`
/// - `/data/user_de/<uid>/<pkg>`
/// - `/data/media/<uid>/Android/data/<pkg>`
/// - `/data/media/<uid>/Android/obb/<pkg>`
/// - `/data/media/<uid>/Android/media/<pkg>`
///
/// # 参数
/// - `path`: 已去除末尾斜杠的目录绝对路径。
///
/// # 返回
/// 解析成功时返回 `Some((uid, package_name))`，否则返回 `None`。
fn extract_uid_and_pkg_from_data_path(path: &str) -> Option<(u32, &str)> {
    let parts: Vec<&str> = path.split('/').filter(|s| !s.is_empty()).collect();
    if parts.len() == 4 && parts[0] == "data" && (parts[1] == "user" || parts[1] == "user_de") {
        let uid = parts[2].parse::<u32>().ok()?;
        let pkg = parts[3];
        if is_valid_package_name(pkg) {
            return Some((uid, pkg));
        }
        return None;
    }
    if parts.len() == 6
        && parts[0] == "data"
        && parts[1] == "media"
        && parts[3] == "Android"
        && matches!(parts[4], "data" | "obb" | "media")
    {
        let uid = parts[2].parse::<u32>().ok()?;
        let pkg = parts[5];
        if is_valid_package_name(pkg) {
            return Some((uid, pkg));
        }
    }
    None
}

/// 校验字符串是否为合法的 Android 应用包名（至少两段，仅含字母、数字与下划线）。
///
/// # 参数
/// - `pkg`: 待校验包名。
///
/// # 返回
/// 符合 Android 包名规范返回 `true`，否则返回 `false`。
pub fn is_valid_package_name(pkg: &str) -> bool {
    if pkg.is_empty() || !pkg.contains('.') {
        return false;
    }
    let mut segments = pkg.split('.');
    let Some(first) = segments.next() else {
        return false;
    };
    if !first.starts_with(|c: char| c.is_ascii_alphabetic())
        || !first.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
    {
        return false;
    }
    let mut has_more = false;
    for seg in segments {
        has_more = true;
        if seg.is_empty() || !seg.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_') {
            return false;
        }
    }
    has_more
}

/// 使用有界多线程池并发统计一组兜底目录列表的字节总大小。
///
/// 最多启动 4 个工作线程，通过无锁原子下标领取任务，避免无界开线程冲击设备 I/O。
///
/// # 参数
/// - `tasks`: 待统计的应用目录任务列表。
///
/// # 返回
/// `(app_key, 总字节数)` 列表。
fn measure_fallback_dirs_parallel(tasks: &[FallbackDirInput]) -> Vec<(String, u64)> {
    let worker_count = std::thread::available_parallelism()
        .map(|n| n.get().clamp(1, 4))
        .unwrap_or(2)
        .min(tasks.len());

    if worker_count <= 1 {
        return tasks
            .iter()
            .map(|t| (t.app_key.clone(), measure_paths_bytes(&t.paths)))
            .collect();
    }

    let next_idx = AtomicUsize::new(0);
    let mut results = Vec::with_capacity(tasks.len());
    std::thread::scope(|scope| {
        let mut handles = Vec::with_capacity(worker_count);
        for _ in 0..worker_count {
            let next_ref = &next_idx;
            handles.push(scope.spawn(move || {
                let mut local = Vec::new();
                loop {
                    let idx = next_ref.fetch_add(1, Ordering::Relaxed);
                    if idx >= tasks.len() {
                        break;
                    }
                    let task = &tasks[idx];
                    let bytes = measure_paths_bytes(&task.paths);
                    local.push((task.app_key.clone(), bytes));
                }
                local
            }));
        }
        for handle in handles {
            if let Ok(local) = handle.join() {
                results.extend(local);
            }
        }
    });
    results
}

/// 迭代统计多个文件或目录路径的常规文件总字节数（跳过符号链接以防死循环）。
///
/// # 参数
/// - `paths`: 待统计的文件或目录路径列表。
///
/// # 返回
/// 累加后的 64 位总字节数；不可读或不存在的路径安全记为 `0`。
fn measure_paths_bytes(paths: &[String]) -> u64 {
    let mut total: u64 = 0;
    let mut stack: Vec<PathBuf> = paths.iter().map(PathBuf::from).collect();
    while let Some(current) = stack.pop() {
        let Ok(meta) = fs::symlink_metadata(&current) else {
            continue;
        };
        let ft = meta.file_type();
        if ft.is_symlink() {
            continue;
        }
        if ft.is_file() {
            total = total.saturating_add(meta.len());
        } else if ft.is_dir() {
            let Ok(entries) = fs::read_dir(&current) else {
                continue;
            };
            for entry in entries.flatten() {
                stack.push(entry.path());
            }
        }
    }
    total
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    /// 验证 `diskstats_cache.json` 解析、64 位大体积防溢出及与 `StorageStatsManager` 的优先级合并。
    ///
    /// 回归风险：30GB+ 大应用发生 32 位整型溢出，或低优先级缓存覆盖实时系统配额数据。
    #[test]
    fn test_aggregate_priority_and_large_64bit_sizes() {
        let diskstats_json = r#"{
            "queryTime": 1796841941438,
            "packageNames": ["com.tencent.mm", "com.example.cached", "bad;pkg"],
            "appSizes": [1057863680, 50000000, 100],
            "appDataSizes": [26912043008, 35000000000, 200],
            "cacheSizes": [901865472, 1000000000, 50]
        }"#;

        let req = serde_json::json!({
            "storage_stats": [
                {
                    "user_id": 0,
                    "package_name": "com.tencent.mm",
                    "app_bytes": 1060000000u64,
                    "data_bytes": 27720000000u64,
                    "cache_bytes": 800000000u64
                }
            ],
            "diskstats_cache_json": diskstats_json,
            "du_fallback_stdout": "4372863\t/data/user/999/com.tencent.mm\n77191\t/data/media/999/Android/data/com.tencent.mm\n100\t/data/user/0/com.tencent.mm\n"
        });

        let res = aggregate_app_data_stats(&req.to_string()).expect("aggregate should succeed");
        assert!(res.ok);
        assert_eq!(res.storage_stats_hits, 1);
        assert_eq!(res.diskstats_cache_hits, 1);
        assert_eq!(res.du_fallback_hits, 1);
        assert_eq!(res.rust_walk_hits, 0);
        assert_eq!(res.diskstats_query_time, Some(1796841941438));
        assert_eq!(res.total_apps, 3);

        let by_key: HashMap<String, AppDataStatItem> = res
            .items
            .into_iter()
            .map(|item| (item.app_key.clone(), item))
            .collect();

        // 主空间微信命中实时 StorageStatsManager，不被旧缓存或 du 覆盖
        let mm_main = &by_key["0:com.tencent.mm"];
        assert_eq!(mm_main.source, "storage_stats_manager");
        assert_eq!(mm_main.data_bytes, 27_720_000_000);
        assert_eq!(mm_main.net_data_bytes, 26_920_000_000);

        // 未出现在 StorageStatsManager 的应用自动命中 diskstats_cache（且支持 35GB > u32::MAX）
        let cached = &by_key["0:com.example.cached"];
        assert_eq!(cached.source, "diskstats_cache");
        assert_eq!(cached.data_bytes, 35_000_000_000);
        assert_eq!(cached.net_data_bytes, 34_000_000_000);

        // 分身空间 999 命中定点 du 解析并正确累加 CE + 外部目录
        let mm_clone = &by_key["999:com.tencent.mm"];
        assert_eq!(mm_clone.source, "du_scoped_fallback");
        assert_eq!(mm_clone.data_bytes, (4_372_863u64 + 77_191u64) * 1024);
    }

    /// 验证非 Root 无权限兜底路径下，Rust 多线程并发遍历能准确统计目录总字节数。
    ///
    /// 回归风险：目录递归遗漏嵌套子目录、错误跳过合法文件或并发汇总丢项。
    #[test]
    fn test_rust_parallel_fallback_directory_walk() {
        let temp = TempDir::new().expect("tempdir");
        let dir_a = temp.path().join("app_a");
        let dir_a_sub = dir_a.join("nested");
        let dir_b = temp.path().join("app_b");
        fs::create_dir_all(&dir_a_sub).expect("mkdir a");
        fs::create_dir_all(&dir_b).expect("mkdir b");
        fs::write(dir_a.join("f1.bin"), vec![1u8; 4096]).expect("write f1");
        fs::write(dir_a_sub.join("f2.bin"), vec![2u8; 8192]).expect("write f2");
        fs::write(dir_b.join("f3.bin"), vec![3u8; 16384]).expect("write f3");

        let req = serde_json::json!({
            "fallback_dirs": [
                {
                    "app_key": "0:com.demo.alpha",
                    "paths": [dir_a.to_string_lossy().to_string()]
                },
                {
                    "app_key": "0:com.demo.beta",
                    "paths": [dir_b.to_string_lossy().to_string()]
                }
            ]
        });

        let res = aggregate_app_data_stats(&req.to_string()).expect("walk should succeed");
        assert!(res.ok);
        assert_eq!(res.rust_walk_hits, 2);
        let by_key: HashMap<String, u64> = res
            .items
            .into_iter()
            .map(|item| (item.app_key, item.data_bytes))
            .collect();
        assert_eq!(by_key["0:com.demo.alpha"], 4096 + 8192);
        assert_eq!(by_key["0:com.demo.beta"], 16384);
    }
}
