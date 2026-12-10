//! 进度追踪与取消信号检测模块。
//!
//! 将字节级流式处理进度映射为 UI 所需的 64 格（4x4x4 亚克力体素立方体）进度索引，
//! 并按分片递进或 50ms 时间节流规则向回调推送速率与完成度，同时支持基于标志文件的协作式取消。

use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use crate::error::{CoreError, CoreResult};

/// 进度分片总数，对应 UI 端 4x4x4 亚克力体素方阵的 64 个切片。
pub const TOTAL_PROGRESS_CHUNKS: i32 = 64;

/// 同一分片内的最小回调节流间隔（毫秒）。
const PROGRESS_EMIT_INTERVAL_MS: u64 = 50;

/// 备份与恢复进度回调抽象接口。
///
/// 实现方负责将进度事件转发至 JNI 回调或测试收集器；回调本身不应阻塞流式 I/O 线程。
pub trait ProgressCallback {
    /// 上报一次进度更新。
    ///
    /// # 参数
    /// - `chunk_index`: 当前已完成的分片编号，范围 `0..=64`。
    /// - `total_chunks`: 总分片数，固定为 `64`。
    /// - `bytes_processed`: 累计已处理字节数。
    /// - `total_bytes`: 预估总字节数。
    /// - `speed_bytes_per_sec`: 当前平均吞吐速率（字节/秒）。
    fn on_progress(
        &mut self,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    );

    /// 上报携带阶段标签（如 `"comparing"`、`"packing"`）的进度更新。
    ///
    /// 默认实现直接回落至 `on_progress`，确保所有既有 JNI 与测试回调实现零破坏兼容；
    /// CLI 等支持阶段字段的实现可重写此方法将 `stage` 序列化输出。
    fn on_stage_progress(
        &mut self,
        _stage: &str,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    ) {
        self.on_progress(
            chunk_index,
            total_chunks,
            bytes_processed,
            total_bytes,
            speed_bytes_per_sec,
        );
    }
}

/// 空进度回调实现，用于无需进度通知的测试或无回调场景。
pub struct NoopProgressCallback;

impl ProgressCallback for NoopProgressCallback {
    /// 忽略所有进度事件，不产生任何副作用。
    fn on_progress(
        &mut self,
        _chunk_index: i32,
        _total_chunks: i32,
        _bytes_processed: u64,
        _total_bytes: u64,
        _speed_bytes_per_sec: u64,
    ) {
    }
}

/// 协作式取消标志检查器。
///
/// 通过检测调用方指定的取消标志文件是否存在来判断任务是否应立即中止。
#[derive(Clone, Debug)]
pub struct CancelChecker {
    /// 取消标志文件路径；为空时表示禁用取消检测。
    flag_path: Option<PathBuf>,
}

impl CancelChecker {
    /// 构造取消检查器。
    ///
    /// # 参数
    /// - `cancel_flag_path`: 取消标志文件路径；为空白字符串时不执行文件存在性检测。
    pub fn new(cancel_flag_path: &str) -> Self {
        let trimmed = cancel_flag_path.trim();
        let flag_path = if trimmed.is_empty() {
            None
        } else {
            Some(PathBuf::from(trimmed))
        };
        Self { flag_path }
    }

    /// 检查取消标志文件是否已创建。
    ///
    /// # 返回
    /// - 若检测到取消标志存在则返回 `Err(CoreError::Cancelled)`，否则返回 `Ok(())`。
    pub fn check(&self) -> CoreResult<()> {
        if let Some(ref path) = self.flag_path {
            if Path::new(path).exists() {
                return Err(CoreError::Cancelled);
            }
        }
        Ok(())
    }
}

/// 流式进度追踪器。
///
/// 负责累计已处理字节数、计算 0..=64 分片索引、估算吞吐速率，并在分片推进或超过
/// 50ms 间隔时通知 `ProgressCallback`。
pub struct ProgressTracker<'a> {
    /// 总字节数（至少按 1 处理以避免除零）。
    total_bytes: u64,
    /// 当前累计已处理字节数。
    bytes_processed: u64,
    /// 本阶段允许映射的最小分片编号（默认 `0`）。
    min_chunk: i32,
    /// 本阶段允许映射的最大分片编号（不含最终完成态 `64`，默认 `63`）。
    max_chunk: i32,
    /// 可选阶段标签（如 `"comparing"` / `"packing"`），为空时直接调用 `on_progress`。
    stage: Option<&'static str>,
    /// 上一次推送的分片编号（初始为 `-1` 以保证首次事件可发送）。
    last_chunk: i32,
    /// 任务开始时间戳，用于计算平均速度与总耗时。
    started_at: Instant,
    /// 上一次触发回调的时间戳，用于 50ms 节流。
    last_emit_at: Instant,
    /// 取消检查器。
    cancel_checker: CancelChecker,
    /// 外部进度回调引用。
    callback: &'a mut dyn ProgressCallback,
}

impl<'a> ProgressTracker<'a> {
    /// 创建覆盖全量 `0..=63`（完成态 `64`）分片范围的进度追踪器。
    ///
    /// # 参数
    /// - `total_bytes`: 预估需处理的总字节数。
    /// - `cancel_checker`: 协作式取消检查器。
    /// - `callback`: 进度回调接收者。
    pub fn new(
        total_bytes: u64,
        cancel_checker: CancelChecker,
        callback: &'a mut dyn ProgressCallback,
    ) -> Self {
        Self::new_ranged(
            total_bytes,
            0,
            TOTAL_PROGRESS_CHUNKS - 1,
            None,
            cancel_checker,
            callback,
        )
    }

    /// 创建指定分片区间与可选阶段名称的进度追踪器（用于比对与打包两阶段单调衔接）。
    ///
    /// # 参数
    /// - `total_bytes`: 本阶段预估总字节数。
    /// - `min_chunk`: 本阶段起始分片编号（会被钳制在 `0..=63`）。
    /// - `max_chunk`: 本阶段最高分片编号（会被钳制在 `min_chunk..=63`）。
    /// - `stage`: 可选阶段标识（如 `Some("comparing")`、`Some("packing")`）。
    /// - `cancel_checker`: 协作式取消检查器。
    /// - `callback`: 进度回调接收者。
    pub fn new_ranged(
        total_bytes: u64,
        min_chunk: i32,
        max_chunk: i32,
        stage: Option<&'static str>,
        cancel_checker: CancelChecker,
        callback: &'a mut dyn ProgressCallback,
    ) -> Self {
        let clamped_min = min_chunk.clamp(0, TOTAL_PROGRESS_CHUNKS - 1);
        let clamped_max = max_chunk.clamp(clamped_min, TOTAL_PROGRESS_CHUNKS - 1);
        let now = Instant::now();
        Self {
            total_bytes,
            bytes_processed: 0,
            min_chunk: clamped_min,
            max_chunk: clamped_max,
            stage,
            last_chunk: -1,
            started_at: now,
            last_emit_at: now,
            cancel_checker,
            callback,
        }
    }

    /// 检查是否已触发取消信号。
    pub fn check_cancelled(&self) -> CoreResult<()> {
        self.cancel_checker.check()
    }

    /// 推进已处理字节数，并在满足分片变化或时间间隔条件时上报进度。
    ///
    /// 每次推进前都会检测取消标志，确保大文件流式处理期间能及时响应取消。
    pub fn advance(&mut self, delta_bytes: u64) -> CoreResult<()> {
        self.cancel_checker.check()?;
        self.bytes_processed = self.bytes_processed.saturating_add(delta_bytes);
        let effective_total = self.total_bytes.max(self.bytes_processed);
        let chunk = compute_ranged_chunk_index(
            self.bytes_processed,
            effective_total,
            self.min_chunk,
            self.max_chunk,
        );
        let now = Instant::now();
        let elapsed_since_emit = now.saturating_duration_since(self.last_emit_at);
        if chunk > self.last_chunk
            || elapsed_since_emit >= Duration::from_millis(PROGRESS_EMIT_INTERVAL_MS)
        {
            let speed = self.compute_speed_bps(now);
            let clamped_chunk = chunk.clamp(self.min_chunk, self.max_chunk);
            self.last_chunk = clamped_chunk;
            self.last_emit_at = now;
            self.emit_event(clamped_chunk, self.bytes_processed, effective_total, speed);
        }
        Ok(())
    }

    /// 强制推送一次当前阶段进度事件（忽略 50ms 节流，用于阶段切换或阶段收尾）。
    pub fn emit_now(&mut self) {
        let now = Instant::now();
        let effective_total = self.total_bytes.max(self.bytes_processed);
        let chunk = compute_ranged_chunk_index(
            self.bytes_processed,
            effective_total,
            self.min_chunk,
            self.max_chunk,
        )
        .clamp(self.min_chunk, self.max_chunk);
        let speed = self.compute_speed_bps(now);
        self.last_chunk = chunk;
        self.last_emit_at = now;
        self.emit_event(chunk, self.bytes_processed, effective_total, speed);
    }

    /// 发出最终完成进度事件（`chunkIndex = 64`）。
    ///
    /// 应在整个备份或恢复原子提交成功后调用。
    pub fn finish(&mut self) {
        let now = Instant::now();
        let final_total = self.total_bytes.max(self.bytes_processed);
        let speed = self.compute_speed_bps(now);
        self.last_chunk = TOTAL_PROGRESS_CHUNKS;
        self.last_emit_at = now;
        self.emit_event(TOTAL_PROGRESS_CHUNKS, final_total, final_total, speed);
    }

    /// 将单次进度事件分发至回调（带阶段标签时走 `on_stage_progress`）。
    fn emit_event(&mut self, chunk: i32, processed: u64, total: u64, speed: u64) {
        if let Some(stage) = self.stage {
            self.callback
                .on_stage_progress(stage, chunk, TOTAL_PROGRESS_CHUNKS, processed, total, speed);
        } else {
            self.callback
                .on_progress(chunk, TOTAL_PROGRESS_CHUNKS, processed, total, speed);
        }
    }

    /// 返回自追踪器创建以来经过的毫秒数。
    pub fn elapsed_ms(&self) -> u64 {
        self.started_at.elapsed().as_millis() as u64
    }

    /// 根据起始时间与累计处理字节数估算平均吞吐速率（字节/秒）。
    fn compute_speed_bps(&self, now: Instant) -> u64 {
        let elapsed_secs = now.saturating_duration_since(self.started_at).as_secs_f64();
        if elapsed_secs <= 0.000_1 {
            self.bytes_processed
        } else {
            (self.bytes_processed as f64 / elapsed_secs) as u64
        }
    }
}

/// 将已处理字节数线性映射为 `[min_chunk, max_chunk]` 范围内的分片索引。
fn compute_ranged_chunk_index(processed: u64, total: u64, min_chunk: i32, max_chunk: i32) -> i32 {
    if total == 0 {
        return max_chunk;
    }
    let ratio = (processed.min(total) as f64) / (total as f64);
    let span = (max_chunk - min_chunk).max(0) as f64;
    let idx = min_chunk + (ratio * span).floor() as i32;
    idx.clamp(min_chunk, max_chunk)
}
