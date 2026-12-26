//! 纯 Rust 局域网 P2P 极速多流分片传输协议（`CBL2`）与 UDP 广播自动发现模块。
//!
//! `CBL2` 并行分片传输架构（面向千兆/Wi-Fi 6/回环硬件带宽上限）：
//! - **4 MiB 大缓冲 + `TCP_NODELAY`**：大幅降低系统调用次数与内核拷贝开销；
//! - **4 路并发分片条带**：文件大小 `>= 4 MiB` 时自动拆分为 4 段连续区间，在 `std::thread::scope`
//!   中并发建立 4 条 TCP 数据流，结合定位 I/O（Unix `read_at`/`write_at`，Windows 独立句柄 `seek`）
//!   并行读写预分配的 `.tmp` 文件，避免锁竞争；
//! - **并行分片 BLAKE3 校验 + 瞬时重试**：每个条带流式边传边算 BLAKE3（零预读整文件开销），
//!   单片校验失败或网络瞬断自动重试最多 2 次，全部条带通过后合成确定性最终 BLAKE3 摘要并原子重命名；
//! - **零开销 50ms 原子进度节流**：工作线程仅对 `AtomicU64` 执行 `Relaxed` 累加，
//!   由原始 JNI 调用线程每 50ms 汇总一次回调 `(IIJJJ)V`，既保证 JNI 线程安全又不阻塞高速吞吐。

use std::collections::BTreeMap;
use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
#[cfg(not(unix))]
use std::io::{Seek, SeekFrom};
use std::net::{SocketAddr, TcpListener, TcpStream, ToSocketAddrs, UdpSocket};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};

use crate::archive::atomic_replace_file;
use crate::cloud_protocols::{
    clear_resume_checkpoint, load_resume_checkpoint, save_resume_checkpoint, ResumeCheckpoint,
};
use crate::error::{CoreError, CoreResult};
use crate::incremental::compute_avg_speed;
use crate::progress::{CancelChecker, ProgressCallback, TOTAL_PROGRESS_CHUNKS};

/// `CBL2` 控制通道握手魔数。
const CBL2_MAGIC: [u8; 4] = *b"CBL2";

/// `CBL2` 并行数据通道魔数。
const CBL2_DATA_MAGIC: [u8; 4] = *b"DATA";

/// `CBL2` 质询随机数长度（16 字节）。
const CHALLENGE_NONCE_LEN: usize = 16;

/// `CBL2` 会话令牌长度（16 字节，用于鉴权并行数据连接）。
const SESSION_ID_LEN: usize = 16;

/// 配对认证标签与 BLAKE3 摘要长度（32 字节）。
const HASH_LEN: usize = 32;

/// 启用 4 路并行分片传输的文件大小阈值（4 MiB）。
const PARALLEL_STRIPE_THRESHOLD: u64 = 4 * 1024 * 1024;

/// 启用 8 路并行分片传输的大文件大小阈值（32 MiB）。
const HIGH_PARALLEL_STRIPE_THRESHOLD: u64 = 32 * 1024 * 1024;

/// 大文件默认并行分片流数量（与 `skip_mask: u8` 的 8 位一一对应）。
const PARALLEL_STRIPE_COUNT: usize = 8;

/// 中等文件默认并行分片流数量。
const MEDIUM_PARALLEL_STRIPE_COUNT: usize = 4;

/// TCP 内核收发缓冲区目标大小（4 MiB，适配 Wi-Fi 6 高带宽延迟积）。
#[cfg(any(target_os = "linux", target_os = "android"))]
const LAN_SOCKET_BUF_BYTES: i32 = 4 * 1024 * 1024;

/// 同局域网免配对码直连协商令牌（仅当接收端显式允许免密直连时生效）。
const DIRECT_LAN_AUTH_TOKEN: &str = "__CBL2_DIRECT__";

/// 最大流式缓冲区大小（4 MiB）。
const MAX_LAN_BUF_SIZE: usize = 4 * 1024 * 1024;

/// 最小流式缓冲区大小（64 KiB）。
const MIN_LAN_BUF_SIZE: usize = 64 * 1024;

/// 单个条带遇到瞬时 I/O 错误或校验失败时的最大自动重试次数。
const MAX_STRIPE_RETRIES: usize = 2;

/// 局域网 UDP 发现广播端口。
pub const LAN_UDP_DISCOVERY_PORT: u16 = 45871;

/// UDP 发现信标魔数标识。
const UDP_BEACON_MAGIC: &str = "CBL1_BEACON";

/// 协议版本号（UDP 发现保持兼容版本 1，TCP 控制握手升级为 `CBL2`）。
const LAN_PROTOCOL_VERSION: u32 = 1;

/// 单个元数据 JSON 头的允许最大长度（64 KiB）。
const MAX_HEADER_JSON_LEN: usize = 64 * 1024;

/// TCP 传输默认超时（60 秒，适配大文件断点续传握手与高负载 UFS 落盘）。
const LAN_TCP_TIMEOUT: Duration = Duration::from_secs(60);

/// 接收端连续无任何新字节到达时的空闲停滞超时（60 秒，取代固定 120 秒总时长限制以支持任意 GB 级大文件）。
const LAN_IDLE_STALL_TIMEOUT: Duration = Duration::from_secs(60);

/// 进度回调最小节流间隔（50ms）。
const PROGRESS_POLL_INTERVAL: Duration = Duration::from_millis(50);

/// `CBL2` 控制通道传输元数据头 JSON 结构。
#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Cbl2FileHeader {
    /// 显示文件名（接收端仅提取安全基名）。
    file_name: String,
    /// 文件总字节数。
    file_size: u64,
    /// 协商的并行数据流数量（1 或 4）。
    stripe_count: u8,
}

/// 单个分片条带的字节区间描述。
#[derive(Clone, Copy, Debug)]
struct StripeRange {
    /// 条带序号（`0..stripe_count`）。
    index: usize,
    /// 起始文件偏移量（字节）。
    offset: u64,
    /// 当前条带长度（字节）。
    length: u64,
}

/// UDP 广播信标 JSON 载荷。
#[derive(Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct UdpBeaconPacket {
    /// 信标协议魔数（固定为 `CBL1_BEACON`）。
    magic: String,
    /// 协议版本号。
    protocol: u32,
    /// 广播端设备名称。
    device_name: String,
    /// 广播端正在监听的 TCP 接收端口。
    tcp_port: u16,
    /// 广播端是否允许同局域网免配对码直连（旧版信标缺省为 `false`）。
    #[serde(default)]
    direct_pair: bool,
}

/// 局域网发送文件返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LanSendResult {
    /// 发送是否成功。
    pub ok: bool,
    /// 发送总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_transferred: Option<u64>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均传输速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 最终确定性 BLAKE3 摘要（单流为文件直算摘要，多流为 4 条带摘要的 BLAKE3 树根）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 是否收到对端最终 `DONE` + 摘要一致确认。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub peer_ack: Option<bool>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl LanSendResult {
    /// 根据核心错误构造发送失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            bytes_transferred: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            blake3: None,
            peer_ack: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 局域网单次接收文件返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LanReceiveResult {
    /// 接收是否成功。
    pub ok: bool,
    /// 实际绑定的本地 TCP 监听端口。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bound_port: Option<u16>,
    /// 最终落盘的本地文件绝对路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub saved_file_path: Option<String>,
    /// 接收到的安全文件名。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub file_name: Option<String>,
    /// 接收总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_transferred: Option<u64>,
    /// 传输阶段耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均接收速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 接收端并行校验通过的最终 BLAKE3 摘要。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl LanReceiveResult {
    /// 根据核心错误构造接收失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            bound_port: None,
            saved_file_path: None,
            file_name: None,
            bytes_transferred: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            blake3: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// UDP 自动发现到的局域网对端设备信息。
#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DiscoveredLanPeer {
    /// 对端设备名称。
    pub device_name: String,
    /// 对端 IP 地址。
    pub host: String,
    /// 对端 TCP 接收监听端口。
    pub tcp_port: u16,
    /// 协议版本号。
    pub protocol: u32,
    /// 对端是否允许同局域网免配对码直连。
    #[serde(default)]
    pub direct_pair: bool,
}

/// UDP 自动发现结果返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LanDiscoverResult {
    /// 扫描是否成功完成。
    pub ok: bool,
    /// 去重后的局域网对端设备列表。
    pub peers: Vec<DiscoveredLanPeer>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl LanDiscoverResult {
    /// 根据核心错误构造扫描失败结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            peers: Vec::new(),
            error: Some(err.to_string()),
        }
    }
}

/// UDP 信标广播结果返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LanBroadcastResult {
    /// 广播是否正常结束。
    pub ok: bool,
    /// 成功发送的 UDP 广播包次数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub packets_sent: Option<u64>,
    /// 总广播持续时间（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 是否由用户取消提前停止。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl LanBroadcastResult {
    /// 根据核心错误构造广播失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            packets_sent: None,
            elapsed_ms: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 计算 `CBL2` 配对码认证标签：`BLAKE3(pairing_code_utf8 || nonce)`。
fn compute_pairing_auth(pairing_code: &str, nonce: &[u8; CHALLENGE_NONCE_LEN]) -> [u8; HASH_LEN] {
    let mut hasher = blake3::Hasher::new();
    hasher.update(pairing_code.as_bytes());
    hasher.update(nonce);
    *hasher.finalize().as_bytes()
}

/// 校验发送端认证标签是否匹配接收端允许的任一配对凭证（支持 `\n` 分隔的 6 位配对码与免密直连令牌）。
///
/// 自动忽略空候选行，避免空字符串或尾随换行意外放行空凭证认证。
fn verify_pairing_auth_spec(
    peer_auth: &[u8; HASH_LEN],
    nonce: &[u8; CHALLENGE_NONCE_LEN],
    pairing_code_spec: &str,
) -> bool {
    let mut matched = false;
    for candidate in pairing_code_spec.split('\n') {
        if candidate.is_empty() {
            continue;
        }
        let expected = compute_pairing_auth(candidate, nonce);
        if constant_time_eq_32(peer_auth, &expected) {
            matched = true;
        }
    }
    matched
}

/// 根据文件大小自适应选择并行条带数量（小文件单流避免握手开销，大文件最高 8 路打满无线通道）。
fn choose_stripe_count(file_size: u64) -> usize {
    if file_size >= HIGH_PARALLEL_STRIPE_THRESHOLD {
        PARALLEL_STRIPE_COUNT
    } else if file_size >= PARALLEL_STRIPE_THRESHOLD {
        MEDIUM_PARALLEL_STRIPE_COUNT
    } else {
        1
    }
}

/// 在 Linux / Android 平台上调大 TCP 收发缓冲区并关闭 Nagle，降低 Wi-Fi 6 高吞吐下的窗口停顿。
#[cfg(any(target_os = "linux", target_os = "android"))]
fn tune_tcp_stream(stream: &TcpStream) {
    use std::os::unix::io::AsRawFd;
    // Linux / Android 全架构统一常量：SOL_SOCKET=1，SO_SNDBUF=7，SO_RCVBUF=8。
    const SOL_SOCKET_LINUX: i32 = 1;
    const SO_SNDBUF_LINUX: i32 = 7;
    const SO_RCVBUF_LINUX: i32 = 8;
    extern "C" {
        fn setsockopt(
            fd: i32,
            level: i32,
            optname: i32,
            optval: *const std::ffi::c_void,
            optlen: u32,
        ) -> i32;
    }
    let _ = stream.set_nodelay(true);
    let fd = stream.as_raw_fd();
    let buf_bytes = LAN_SOCKET_BUF_BYTES;
    unsafe {
        let _ = setsockopt(
            fd,
            SOL_SOCKET_LINUX,
            SO_SNDBUF_LINUX,
            (&buf_bytes as *const i32).cast(),
            std::mem::size_of::<i32>() as u32,
        );
        let _ = setsockopt(
            fd,
            SOL_SOCKET_LINUX,
            SO_RCVBUF_LINUX,
            (&buf_bytes as *const i32).cast(),
            std::mem::size_of::<i32>() as u32,
        );
    }
}

/// 非 Linux / Android 平台仅设置 `TCP_NODELAY`，避免误用 Linux 专属套接字选项常量。
#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn tune_tcp_stream(stream: &TcpStream) {
    let _ = stream.set_nodelay(true);
}

/// 常量时间 32 字节比较，防止配对认证标签被时序侧信道探测。
fn constant_time_eq_32(a: &[u8; HASH_LEN], b: &[u8; HASH_LEN]) -> bool {
    let mut diff: u8 = 0;
    for i in 0..HASH_LEN {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

/// 常量时间 16 字节比较，用于校验并行数据通道的会话令牌。
fn constant_time_eq_16(a: &[u8; SESSION_ID_LEN], b: &[u8; SESSION_ID_LEN]) -> bool {
    let mut diff: u8 = 0;
    for i in 0..SESSION_ID_LEN {
        diff |= a[i] ^ b[i];
    }
    diff == 0
}

/// 将文件总长度切分为 `stripe_count` 个连续不重叠字节区间。
fn build_stripe_ranges(file_size: u64, stripe_count: usize) -> Vec<StripeRange> {
    let count = stripe_count.max(1);
    let base = file_size / (count as u64);
    let rem = file_size % (count as u64);
    let mut ranges = Vec::with_capacity(count);
    let mut offset: u64 = 0;
    for index in 0..count {
        let len = base + if (index as u64) < rem { 1 } else { 0 };
        ranges.push(StripeRange {
            index,
            offset,
            length: len,
        });
        offset = offset.saturating_add(len);
    }
    ranges
}

/// 将多个并行条带的 BLAKE3 摘要合成为一个确定性的最终 32 字节摘要。
///
/// 当仅使用单条带（小文件）时直接返回该条带原始 BLAKE3（即标准整文件 BLAKE3）；
/// 当使用 4 路并行条带时，按顺序归并所有条带摘要，免去二次全文件重读开销。
fn combine_stripe_digests(digests: &[[u8; HASH_LEN]]) -> [u8; HASH_LEN] {
    if digests.len() == 1 {
        return digests[0];
    }
    let mut hasher = blake3::Hasher::new();
    hasher.update(b"CBL2_FINAL");
    hasher.update(&[digests.len() as u8]);
    for d in digests {
        hasher.update(d);
    }
    *hasher.finalize().as_bytes()
}

/// 将 32 字节摘要编码为小写十六进制字符串。
fn hex_encode_32(bytes: &[u8; HASH_LEN]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(64);
    for &b in bytes {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0F) as usize] as char);
    }
    out
}

/// 在文件指定偏移处读取一段字节（Unix 使用无锁 `read_at`，Windows 使用独立文件句柄 `seek`）。
#[cfg(unix)]
fn read_chunk_at(file: &File, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
    use std::os::unix::fs::FileExt;
    file.read_at(buf, offset)
}

/// 在文件指定偏移处读取一段字节（非 Unix 平台回退至 `seek + read`）。
#[cfg(not(unix))]
fn read_chunk_at(file: &mut File, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
    file.seek(SeekFrom::Start(offset))?;
    file.read(buf)
}

/// 在文件指定偏移处完整写入一段字节（Unix 使用无锁 `write_at`，Windows 使用独立句柄 `seek`）。
#[cfg(unix)]
fn write_all_at(file: &File, mut offset: u64, mut data: &[u8]) -> std::io::Result<()> {
    use std::os::unix::fs::FileExt;
    while !data.is_empty() {
        let n = file.write_at(data, offset)?;
        if n == 0 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::WriteZero,
                "write_at returned 0",
            ));
        }
        offset = offset.saturating_add(n as u64);
        data = &data[n..];
    }
    Ok(())
}

/// 在文件指定偏移处完整写入一段字节（非 Unix 平台回退至 `seek + write_all`）。
#[cfg(not(unix))]
fn write_all_at(file: &mut File, offset: u64, data: &[u8]) -> std::io::Result<()> {
    file.seek(SeekFrom::Start(offset))?;
    file.write_all(data)
}

/// 通过 `CBL2` 并行多流协议向局域网接收端高速发送本地文件并等待最终 BLAKE3 确认。
pub fn lan_send_file(
    host: &str,
    port: u16,
    pairing_code: &str,
    local_file_path: &str,
    display_file_name: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<LanSendResult> {
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let local_path = Path::new(local_file_path);
    let file_size = fs::metadata(local_path)?.len();
    let safe_display_name = extract_safe_basename(display_file_name, local_path)?;
    let stripe_count: usize = choose_stripe_count(file_size);

    let addr = resolve_lan_addr(host, port)?;
    let mut ctrl = TcpStream::connect_timeout(&addr, LAN_TCP_TIMEOUT)
        .map_err(|e| CoreError::Io(format!("LAN connect failed: {}", e)))?;
    ctrl.set_read_timeout(Some(LAN_TCP_TIMEOUT))?;
    ctrl.set_write_timeout(Some(LAN_TCP_TIMEOUT))?;
    tune_tcp_stream(&ctrl);

    // 1. 读取接收端 `CBL2` 魔数与 16 字节随机质询
    let mut magic = [0u8; 4];
    ctrl.read_exact(&mut magic)?;
    if magic != CBL2_MAGIC {
        return Err(CoreError::InvalidArchive(
            "peer did not send CBL2 greeting".into(),
        ));
    }
    let mut nonce = [0u8; CHALLENGE_NONCE_LEN];
    ctrl.read_exact(&mut nonce)?;

    // 2. 发送配对认证标签与元数据头（无需预读整文件计算哈希；空串自动切换免配对码直连令牌）
    let effective_code = if pairing_code.trim().is_empty() {
        DIRECT_LAN_AUTH_TOKEN
    } else {
        pairing_code.trim()
    };
    let auth_tag = compute_pairing_auth(effective_code, &nonce);
    let header = Cbl2FileHeader {
        file_name: safe_display_name,
        file_size,
        stripe_count: stripe_count as u8,
    };
    let header_bytes = serde_json::to_vec(&header)?;
    let header_len = header_bytes.len() as u32;
    ctrl.write_all(&auth_tag)?;
    ctrl.write_all(&header_len.to_le_bytes())?;
    ctrl.write_all(&header_bytes)?;
    ctrl.flush()?;

    // 3. 读取接收端握手响应（`OK2\n` + session_id[16] + stripe_count[1]，或 `ERR_AUTH`）
    let mut resp_code = [0u8; 4];
    ctrl.read_exact(&mut resp_code)?;
    if &resp_code == b"ERR_" {
        let mut tail = [0u8; 16];
        let _ = ctrl.read(&mut tail);
        return Err(CoreError::AuthFailed(
            "peer rejected pairing code".to_string(),
        ));
    }
    if &resp_code != b"OK2\n" {
        return Err(CoreError::Io(format!(
            "unexpected CBL2 handshake response: {:?}",
            resp_code
        )));
    }
    let mut session_id = [0u8; SESSION_ID_LEN];
    ctrl.read_exact(&mut session_id)?;
    let mut peer_stripes = [0u8; 1];
    ctrl.read_exact(&mut peer_stripes)?;
    let active_stripes = (peer_stripes[0] as usize).clamp(1, PARALLEL_STRIPE_COUNT);
    let mut skip_mask_buf = [0u8; 1];
    ctrl.read_exact(&mut skip_mask_buf)?;
    let skip_mask = skip_mask_buf[0];
    let ranges = build_stripe_ranges(file_size, active_stripes);

    // 4. 在 `std::thread::scope` 中启动 N 路并发条带发送（自动跳过对端断点续传已完成条带）
    let started = Instant::now();
    let pre_completed_bytes: u64 = ranges
        .iter()
        .filter(|r| (skip_mask & (1u8 << r.index)) != 0)
        .map(|r| r.length)
        .sum();
    let transferred_atomic = Arc::new(AtomicU64::new(pre_completed_bytes));
    let cancel_atomic = Arc::new(AtomicBool::new(false));
    let done_workers = Arc::new(AtomicUsize::new(0));
    let digests_slot: Arc<Mutex<Vec<Option<[u8; HASH_LEN]>>>> =
        Arc::new(Mutex::new(vec![None; active_stripes]));
    let first_error: Arc<Mutex<Option<CoreError>>> = Arc::new(Mutex::new(None));

    #[cfg(unix)]
    let shared_src_file = Arc::new(File::open(local_path)?);

    let buf_size = (file_size / (active_stripes as u64).max(1))
        .clamp(MIN_LAN_BUF_SIZE as u64, MAX_LAN_BUF_SIZE as u64) as usize;

    thread::scope(|scope| {
        for range in &ranges {
            let range = *range;
            let already_done = (skip_mask & (1u8 << range.index)) != 0;
            let transferred = Arc::clone(&transferred_atomic);
            let cancelled = Arc::clone(&cancel_atomic);
            let done_ref = Arc::clone(&done_workers);
            let digests_ref = Arc::clone(&digests_slot);
            let err_ref = Arc::clone(&first_error);
            #[cfg(unix)]
            let src_file_ref = Arc::clone(&shared_src_file);
            #[cfg(not(unix))]
            let src_path_copy = local_path.to_path_buf();

            scope.spawn(move || {
                let outcome = if already_done {
                    // 对端已缓存并校验过该条带：本地仅快速计算该条带摘要用于最终一致性核对
                    #[cfg(unix)]
                    let res = hash_local_stripe_unix(&src_file_ref, range, buf_size);
                    #[cfg(not(unix))]
                    let res = hash_local_stripe_portable(&src_path_copy, range, buf_size);
                    res
                } else {
                    let mut attempt = 0usize;
                    loop {
                        if cancelled.load(Ordering::Relaxed) {
                            break Err(CoreError::Cancelled);
                        }
                        #[cfg(unix)]
                        let res = send_single_stripe_unix(
                            addr,
                            session_id,
                            range,
                            &src_file_ref,
                            buf_size,
                            &transferred,
                            &cancelled,
                        );
                        #[cfg(not(unix))]
                        let res = send_single_stripe_portable(
                            addr,
                            session_id,
                            range,
                            &src_path_copy,
                            buf_size,
                            &transferred,
                            &cancelled,
                        );
                        match res {
                            Ok(digest) => break Ok(digest),
                            Err(CoreError::Cancelled) => break Err(CoreError::Cancelled),
                            Err(err) => {
                                if attempt < MAX_STRIPE_RETRIES
                                    && !cancelled.load(Ordering::Relaxed)
                                {
                                    attempt += 1;
                                    thread::sleep(Duration::from_millis(30 * attempt as u64));
                                    continue;
                                }
                                break Err(err);
                            }
                        }
                    }
                };

                match outcome {
                    Ok(digest) => {
                        if let Ok(mut guard) = digests_ref.lock() {
                            guard[range.index] = Some(digest);
                        }
                    }
                    Err(err) => {
                        cancelled.store(true, Ordering::Relaxed);
                        if let Ok(mut guard) = err_ref.lock() {
                            if guard.is_none() {
                                *guard = Some(err);
                            }
                        }
                    }
                }
                done_ref.fetch_add(1, Ordering::Release);
            });
        }

        // 原始 JNI 线程每 50ms 轮询原子进度并计算平滑瞬时速率（零 JNI 跨线程风险）
        let mut last_chunk: i32 = -1;
        let mut last_bytes: u64 = pre_completed_bytes;
        let mut last_tick = Instant::now();
        let mut ema_speed: f64 = 0.0;
        while done_workers.load(Ordering::Acquire) < active_stripes {
            if cancel_checker.check().is_err() {
                cancel_atomic.store(true, Ordering::Relaxed);
            }
            let now = Instant::now();
            let current = transferred_atomic.load(Ordering::Relaxed).min(file_size);
            let dt = now.duration_since(last_tick).as_secs_f64();
            if dt >= 0.04 {
                let delta = current.saturating_sub(last_bytes) as f64;
                let instant_speed = delta / dt.max(0.001);
                ema_speed = if ema_speed <= 0.0 {
                    instant_speed
                } else {
                    ema_speed * 0.65 + instant_speed * 0.35
                };
                last_bytes = current;
                last_tick = now;
            }
            let chunk = compute_chunk_64(current, file_size).min(TOTAL_PROGRESS_CHUNKS - 1);
            let elapsed_secs = started.elapsed().as_secs_f64().max(0.001);
            let avg_fallback = current as f64 / elapsed_secs;
            let speed = if ema_speed > 0.0 { ema_speed } else { avg_fallback } as u64;
            if chunk != last_chunk || current > 0 {
                last_chunk = chunk;
                callback.on_progress(chunk, TOTAL_PROGRESS_CHUNKS, current, file_size, speed);
            }
            thread::sleep(PROGRESS_POLL_INTERVAL);
        }
    });

    if let Some(err) = first_error.lock().ok().and_then(|mut g| g.take()) {
        return Err(err);
    }
    cancel_checker.check()?;

    let digests: Vec<[u8; HASH_LEN]> = digests_slot
        .lock()
        .map_err(|_| CoreError::Internal("digest lock poisoned".into()))?
        .iter()
        .map(|d| d.ok_or_else(|| CoreError::Internal("missing stripe digest".into())))
        .collect::<CoreResult<Vec<_>>>()?;
    let local_final_hash = combine_stripe_digests(&digests);

    // 5. 等待接收端通过控制通道回送 `DONE` + 32 字节最终 BLAKE3 确认
    let mut done_magic = [0u8; 4];
    ctrl.read_exact(&mut done_magic)?;
    if &done_magic != b"DONE" {
        return Err(CoreError::Io(format!(
            "unexpected CBL2 completion frame: {:?}",
            done_magic
        )));
    }
    let mut peer_final_hash = [0u8; HASH_LEN];
    ctrl.read_exact(&mut peer_final_hash)?;
    if !constant_time_eq_32(&local_final_hash, &peer_final_hash) {
        return Err(CoreError::ChecksumMismatch {
            expected: hex_encode_32(&local_final_hash),
            actual: hex_encode_32(&peer_final_hash),
        });
    }

    let elapsed_ms = started.elapsed().as_millis() as u64;
    let avg_speed = compute_avg_speed(file_size, elapsed_ms);
    callback.on_progress(
        TOTAL_PROGRESS_CHUNKS,
        TOTAL_PROGRESS_CHUNKS,
        file_size,
        file_size,
        avg_speed,
    );

    Ok(LanSendResult {
        ok: true,
        bytes_transferred: Some(file_size),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(avg_speed),
        blake3: Some(hex_encode_32(&local_final_hash)),
        peer_ack: Some(true),
        error: None,
        cancelled: None,
    })
}

/// 发送单个条带（Unix 无锁 `read_at` 实现），返回该条带的 32 字节 BLAKE3 摘要。
#[cfg(unix)]
fn send_single_stripe_unix(
    addr: SocketAddr,
    session_id: [u8; SESSION_ID_LEN],
    range: StripeRange,
    src_file: &File,
    buf_size: usize,
    transferred: &AtomicU64,
    cancelled: &AtomicBool,
) -> CoreResult<[u8; HASH_LEN]> {
    let mut stream = open_data_stream(addr, session_id, range)?;
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;
    let mut local_sent: u64 = 0;

    while remaining > 0 {
        if cancelled.load(Ordering::Relaxed) {
            return Err(CoreError::Cancelled);
        }
        let to_read = (remaining as usize).min(buf.len());
        let n = read_chunk_at(src_file, pos, &mut buf[..to_read])?;
        if n == 0 {
            return Err(CoreError::Io("unexpected EOF reading source stripe".into()));
        }
        stream.write_all(&buf[..n])?;
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
        local_sent = local_sent.saturating_add(n as u64);
        transferred.fetch_add(n as u64, Ordering::Relaxed);
    }

    let digest = *hasher.finalize().as_bytes();
    stream.write_all(&digest)?;
    stream.flush()?;

    let mut ack = [0u8; 4];
    if stream.read_exact(&mut ack).is_err() || &ack != b"SOK\n" {
        // 重试前回滚本次条带已累加进度，避免进度条虚高
        let _ = transferred.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
            Some(v.saturating_sub(local_sent))
        });
        return Err(CoreError::Io(format!(
            "stripe {} rejected by peer",
            range.index
        )));
    }
    Ok(digest)
}

/// 发送单个条带（Windows/通用独立句柄 `seek` 实现），返回该条带的 32 字节 BLAKE3 摘要。
#[cfg(not(unix))]
fn send_single_stripe_portable(
    addr: SocketAddr,
    session_id: [u8; SESSION_ID_LEN],
    range: StripeRange,
    src_path: &Path,
    buf_size: usize,
    transferred: &AtomicU64,
    cancelled: &AtomicBool,
) -> CoreResult<[u8; HASH_LEN]> {
    let mut src_file = File::open(src_path)?;
    let mut stream = open_data_stream(addr, session_id, range)?;
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;
    let mut local_sent: u64 = 0;

    while remaining > 0 {
        if cancelled.load(Ordering::Relaxed) {
            return Err(CoreError::Cancelled);
        }
        let to_read = (remaining as usize).min(buf.len());
        let n = read_chunk_at(&mut src_file, pos, &mut buf[..to_read])?;
        if n == 0 {
            return Err(CoreError::Io("unexpected EOF reading source stripe".into()));
        }
        stream.write_all(&buf[..n])?;
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
        local_sent = local_sent.saturating_add(n as u64);
        transferred.fetch_add(n as u64, Ordering::Relaxed);
    }

    let digest = *hasher.finalize().as_bytes();
    stream.write_all(&digest)?;
    stream.flush()?;

    let mut ack = [0u8; 4];
    if stream.read_exact(&mut ack).is_err() || &ack != b"SOK\n" {
        let _ = transferred.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |v| {
            Some(v.saturating_sub(local_sent))
        });
        return Err(CoreError::Io(format!(
            "stripe {} rejected by peer",
            range.index
        )));
    }
    Ok(digest)
}

/// 仅在本地快速计算指定条带区间的 BLAKE3 摘要（Unix 无锁 `read_at`，用于断点续传跳过条带）。
#[cfg(unix)]
fn hash_local_stripe_unix(
    file: &File,
    range: StripeRange,
    buf_size: usize,
) -> CoreResult<[u8; HASH_LEN]> {
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        let n = read_chunk_at(file, pos, &mut buf[..to_read])?;
        if n == 0 {
            return Err(CoreError::Io("unexpected EOF hashing local stripe".into()));
        }
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
    }
    Ok(*hasher.finalize().as_bytes())
}

/// 仅在本地快速计算指定条带区间的 BLAKE3 摘要（非 Unix 平台 `seek` 实现）。
#[cfg(not(unix))]
fn hash_local_stripe_portable(
    path: &Path,
    range: StripeRange,
    buf_size: usize,
) -> CoreResult<[u8; HASH_LEN]> {
    let mut file = File::open(path)?;
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;
    while remaining > 0 {
        let to_read = (remaining as usize).min(buf.len());
        let n = read_chunk_at(&mut file, pos, &mut buf[..to_read])?;
        if n == 0 {
            return Err(CoreError::Io("unexpected EOF hashing local stripe".into()));
        }
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
    }
    Ok(*hasher.finalize().as_bytes())
}

/// 建立一条 `CBL2` 并行数据连接并写入 `DATA` 条带帧头。
fn open_data_stream(
    addr: SocketAddr,
    session_id: [u8; SESSION_ID_LEN],
    range: StripeRange,
) -> CoreResult<TcpStream> {
    let mut stream = TcpStream::connect_timeout(&addr, LAN_TCP_TIMEOUT)?;
    stream.set_read_timeout(Some(LAN_TCP_TIMEOUT))?;
    stream.set_write_timeout(Some(LAN_TCP_TIMEOUT))?;
    tune_tcp_stream(&stream);

    let mut header = [0u8; 37];
    header[0..4].copy_from_slice(&CBL2_DATA_MAGIC);
    header[4..20].copy_from_slice(&session_id);
    header[20] = range.index as u8;
    header[21..29].copy_from_slice(&range.offset.to_le_bytes());
    header[29..37].copy_from_slice(&range.length.to_le_bytes());
    stream.write_all(&header)?;
    Ok(stream)
}

/// 在 `0.0.0.0:bind_port` 上监听并接收一次 `CBL2` 并行多流局域网文件传输。
pub fn lan_receive_once(
    bind_port: u16,
    pairing_code: &str,
    save_dir: &str,
    timeout_ms: u64,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<LanReceiveResult> {
    let listener = TcpListener::bind(("0.0.0.0", bind_port))?;
    lan_receive_on_listener(
        listener,
        pairing_code,
        save_dir,
        timeout_ms,
        cancel_flag_path,
        callback,
    )
}

/// 在已绑定的 `TcpListener` 上执行单次 `CBL2` 多流接收（同时复用同一端口接收控制与并行数据流）。
pub(crate) fn lan_receive_on_listener(
    listener: TcpListener,
    pairing_code: &str,
    save_dir: &str,
    timeout_ms: u64,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<LanReceiveResult> {
    if save_dir.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "save_dir must not be empty".to_string(),
        ));
    }
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let bound_port = listener.local_addr()?.port();
    listener.set_nonblocking(true)?;
    let deadline = Instant::now() + Duration::from_millis(timeout_ms.max(100));

    // 1. 等待控制连接接入（忽略 0 字节探测连接与单次错误认证探测，防止单次伪造请求打断监听）
    let mut saw_auth_failure = false;
    let mut ctrl = loop {
        cancel_checker.check()?;
        let candidate = match listener.accept() {
            Ok((s, _)) => s,
            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                if Instant::now() >= deadline {
                    return if saw_auth_failure {
                        Err(CoreError::AuthFailed(
                            "LAN pairing code verification failed".to_string(),
                        ))
                    } else {
                        Err(CoreError::Io("LAN receive timed out waiting for peer".into()))
                    };
                }
                thread::sleep(Duration::from_millis(15));
                continue;
            }
            Err(e) => return Err(CoreError::Io(e.to_string())),
        };
        let _ = candidate.set_nonblocking(false);
        let _ = candidate.set_read_timeout(Some(LAN_TCP_TIMEOUT));
        let _ = candidate.set_write_timeout(Some(LAN_TCP_TIMEOUT));
        tune_tcp_stream(&candidate);

        // 2. 下发 `CBL2` 魔数与 16 字节随机质询
        let mut nonce = [0u8; CHALLENGE_NONCE_LEN];
        OsRng.fill_bytes(&mut nonce);
        let mut c = candidate;
        if c.write_all(&CBL2_MAGIC).is_err()
            || c.write_all(&nonce).is_err()
            || c.flush().is_err()
        {
            // 对端在质询阶段立即断开（如连通性探测），静默继续等待真实传输连接。
            continue;
        }

        // 3. 校验发送端配对认证标签（支持 6 位配对码与受信局域网免密直连令牌双模式）
        let mut peer_auth = [0u8; HASH_LEN];
        match c.read_exact(&mut peer_auth) {
            Ok(()) => {
                if !verify_pairing_auth_spec(&peer_auth, &nonce, pairing_code) {
                    let _ = c.write_all(b"ERR_AUTH\n");
                    let _ = c.flush();
                    saw_auth_failure = true;
                    // 拒绝单次错误凭证但保持监听，避免局域网内恶意探测直接终止接收会话。
                    continue;
                }
                break c;
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::UnexpectedEof
                    || e.kind() == std::io::ErrorKind::ConnectionReset
                    || e.kind() == std::io::ErrorKind::BrokenPipe =>
            {
                // 空探测连接关闭，不报错也不中断监听。
                continue;
            }
            Err(e) => return Err(CoreError::Io(e.to_string())),
        }
    };

    // 4. 解析元数据 JSON 头并预分配目标 `.tmp` 文件
    let mut len_buf = [0u8; 4];
    ctrl.read_exact(&mut len_buf)?;
    let header_len = u32::from_le_bytes(len_buf) as usize;
    if header_len == 0 || header_len > MAX_HEADER_JSON_LEN {
        return Err(CoreError::InvalidArchive(format!(
            "invalid CBL2 header length: {}",
            header_len
        )));
    }
    let mut header_bytes = vec![0u8; header_len];
    ctrl.read_exact(&mut header_bytes)?;
    let header_str = String::from_utf8(header_bytes)?;
    let header: Cbl2FileHeader = serde_json::from_str(&header_str)?;
    let safe_name = extract_safe_basename(&header.file_name, Path::new("received.cbak"))?;
    let stripe_count = (header.stripe_count as usize).clamp(1, PARALLEL_STRIPE_COUNT);
    let expected_ranges = build_stripe_ranges(header.file_size, stripe_count);

    let save_root = Path::new(save_dir);
    fs::create_dir_all(save_root)?;
    let final_path = save_root.join(&safe_name);
    let tmp_path = PathBuf::from(format!("{}.tmp", final_path.to_string_lossy()));
    let resume_path = format!("{}.resume.json", final_path.to_string_lossy());
    let transfer_id = format!("cbl2:{}:{}", safe_name, header.file_size);

    // 检测是否存在未完成的 CBL2 断点续传检查点与匹配长度的 `.tmp` 文件
    let mut initial_digests: Vec<Option<[u8; HASH_LEN]>> = vec![None; stripe_count];
    let mut skip_mask: u8 = 0;
    let mut initial_verified_count: usize = 0;
    let mut initial_received_bytes: u64 = 0;
    let can_resume = tmp_path.exists()
        && fs::metadata(&tmp_path).map(|m| m.len()).unwrap_or(0) == header.file_size
        && load_resume_checkpoint(&resume_path)
            .map(|cp| cp.transfer_id == transfer_id && cp.file_size == header.file_size)
            .unwrap_or(false);

    if can_resume {
        if let Some(cp) = load_resume_checkpoint(&resume_path) {
            let valid_indices = dedupe_stripe_indices(&cp.completed_stripes, stripe_count);
            #[cfg(unix)]
            {
                use rayon::prelude::*;
                let tmp_read = Arc::new(File::open(&tmp_path)?);
                // 并行校验去重后的断点续传已完成条带，避免 5GB 大文件单线程重算哈希拖慢握手超时。
                let computed: Vec<(usize, [u8; HASH_LEN])> = valid_indices
                    .par_iter()
                    .filter_map(|&idx| {
                        let r = expected_ranges[idx];
                        hash_local_stripe_unix(&tmp_read, r, MAX_LAN_BUF_SIZE)
                            .ok()
                            .map(|d| (idx, d))
                    })
                    .collect();
                for (idx, digest) in computed {
                    initial_digests[idx] = Some(digest);
                    skip_mask |= 1u8 << idx;
                    initial_verified_count += 1;
                    initial_received_bytes = initial_received_bytes.saturating_add(expected_ranges[idx].length);
                }
            }
            #[cfg(not(unix))]
            {
                for idx in valid_indices {
                    let r = expected_ranges[idx];
                    if let Ok(digest) = hash_local_stripe_portable(&tmp_path, r, MAX_LAN_BUF_SIZE) {
                        initial_digests[idx] = Some(digest);
                        skip_mask |= 1u8 << idx;
                        initial_verified_count += 1;
                        initial_received_bytes = initial_received_bytes.saturating_add(r.length);
                    }
                }
            }
        }
    } else {
        let _ = fs::remove_file(&tmp_path);
        clear_resume_checkpoint(&resume_path);
    }

    let prealloc = OpenOptions::new()
        .create(true)
        .truncate(!can_resume)
        .read(true)
        .write(true)
        .open(&tmp_path)?;
    prealloc.set_len(header.file_size)?;
    #[cfg(unix)]
    let shared_dst_file = Arc::new(prealloc);
    #[cfg(not(unix))]
    drop(prealloc);

    // 5. 生成会话令牌并下发 `OK2\n || session_id || stripe_count || skip_mask`
    let mut session_id = [0u8; SESSION_ID_LEN];
    OsRng.fill_bytes(&mut session_id);
    ctrl.write_all(b"OK2\n")?;
    ctrl.write_all(&session_id)?;
    ctrl.write_all(&[stripe_count as u8, skip_mask])?;
    ctrl.flush()?;

    // 6. 并行接收剩余条带数据流，原始 JNI 线程每 50ms 上报节流进度
    let started = Instant::now();
    let received_atomic = Arc::new(AtomicU64::new(initial_received_bytes));
    let cancel_atomic = Arc::new(AtomicBool::new(false));
    let verified_stripes = Arc::new(AtomicUsize::new(initial_verified_count));
    let digests_slot: Arc<Mutex<Vec<Option<[u8; HASH_LEN]>>>> =
        Arc::new(Mutex::new(initial_digests));
    let first_error: Arc<Mutex<Option<CoreError>>> = Arc::new(Mutex::new(None));
    let buf_size = (header.file_size / (stripe_count as u64).max(1))
        .clamp(MIN_LAN_BUF_SIZE as u64, MAX_LAN_BUF_SIZE as u64) as usize;
    let remaining_stripes = stripe_count.saturating_sub(initial_verified_count);
    let max_accepts = remaining_stripes * (MAX_STRIPE_RETRIES + 1);
    let max_inflight_workers = (stripe_count * 2 + 8).max(16);
    let authed_attempts = Arc::new(AtomicUsize::new(0));
    let inflight_workers = Arc::new(AtomicUsize::new(0));
    let mut last_progress_bytes: u64 = initial_received_bytes;
    let mut last_progress_at = Instant::now();
    let mut last_speed_bytes: u64 = initial_received_bytes;
    let mut last_speed_at = Instant::now();
    let mut ema_recv_speed: f64 = 0.0;

    thread::scope(|scope| {
        let mut last_emit = Instant::now();
        let mut last_chunk: i32 = -1;

        while verified_stripes.load(Ordering::Acquire) < stripe_count {
            if cancel_checker.check().is_err() {
                cancel_atomic.store(true, Ordering::Relaxed);
                if let Ok(mut g) = first_error.lock() {
                    if g.is_none() {
                        *g = Some(CoreError::Cancelled);
                    }
                }
                break;
            }
            let current_now = received_atomic.load(Ordering::Relaxed);
            if current_now > last_progress_bytes {
                last_progress_bytes = current_now;
                last_progress_at = Instant::now();
            } else if last_progress_at.elapsed() >= LAN_IDLE_STALL_TIMEOUT {
                // 仅在连续 60 秒没有任何新数据到达时才判为停滞超时，支持任意 GB 级大文件完整传输。
                cancel_atomic.store(true, Ordering::Relaxed);
                if let Ok(mut g) = first_error.lock() {
                    if g.is_none() {
                        *g = Some(CoreError::Io("CBL2 transfer stalled (no data for 60s)".into()));
                    }
                }
                break;
            }
            if first_error.lock().ok().and_then(|g| g.as_ref().map(|_| ())).is_some() {
                break;
            }

            // 仅统计通过 session_id 鉴权的连接消耗重试预算；并发上限防止未鉴权连接洪水耗尽线程。
            let mut accepted_any = false;
            while authed_attempts.load(Ordering::Acquire) < max_accepts
                && inflight_workers.load(Ordering::Acquire) < max_inflight_workers
            {
                match listener.accept() {
                    Ok((data_stream, _)) => {
                        accepted_any = true;
                        inflight_workers.fetch_add(1, Ordering::AcqRel);
                        let ranges_ref = &expected_ranges;
                        let recv_atomic = Arc::clone(&received_atomic);
                        let cancel_ref = Arc::clone(&cancel_atomic);
                        let verified_ref = Arc::clone(&verified_stripes);
                        let digests_ref = Arc::clone(&digests_slot);
                        let err_ref = Arc::clone(&first_error);
                        let authed_ref = Arc::clone(&authed_attempts);
                        let inflight_ref = Arc::clone(&inflight_workers);
                        #[cfg(unix)]
                        let dst_file_ref = Arc::clone(&shared_dst_file);
                        #[cfg(not(unix))]
                        let tmp_path_copy = tmp_path.clone();

                        scope.spawn(move || {
                            struct InflightGuard(Arc<AtomicUsize>);
                            impl Drop for InflightGuard {
                                fn drop(&mut self) {
                                    self.0.fetch_sub(1, Ordering::Release);
                                }
                            }
                            let _inflight_guard = InflightGuard(inflight_ref);

                            let mut stream = data_stream;
                            let range = match read_and_validate_data_header(
                                &mut stream,
                                session_id,
                                ranges_ref,
                            ) {
                                Ok(r) => r,
                                Err(_) => {
                                    // 未通过会话令牌鉴权的连接直接丢弃，不消耗重试配额也不中断会话。
                                    return;
                                }
                            };
                            let attempt_num = authed_ref.fetch_add(1, Ordering::AcqRel) + 1;
                            let is_final_attempt = attempt_num >= max_accepts;

                            #[cfg(unix)]
                            let res = receive_single_stripe_body_unix(
                                stream,
                                range,
                                &dst_file_ref,
                                buf_size,
                                &recv_atomic,
                                &cancel_ref,
                            );
                            #[cfg(not(unix))]
                            let res = receive_single_stripe_body_portable(
                                stream,
                                range,
                                &tmp_path_copy,
                                buf_size,
                                &recv_atomic,
                                &cancel_ref,
                            );

                            match res {
                                Ok((idx, digest)) => {
                                    if let Ok(mut guard) = digests_ref.lock() {
                                        if guard[idx].is_none() {
                                            guard[idx] = Some(digest);
                                            verified_ref.fetch_add(1, Ordering::Release);
                                        }
                                    }
                                }
                                Err(err) => {
                                    if is_final_attempt && !cancel_ref.load(Ordering::Relaxed) {
                                        if let Ok(mut g) = err_ref.lock() {
                                            if g.is_none() {
                                                *g = Some(err);
                                            }
                                        }
                                    }
                                }
                            }
                        });
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        break;
                    }
                    Err(e) => {
                        cancel_atomic.store(true, Ordering::Relaxed);
                        if let Ok(mut g) = first_error.lock() {
                            if g.is_none() {
                                *g = Some(CoreError::Io(e.to_string()));
                            }
                        }
                        break;
                    }
                }
            }
            if !accepted_any {
                thread::sleep(Duration::from_millis(1));
            }

            if last_emit.elapsed() >= PROGRESS_POLL_INTERVAL {
                let now = Instant::now();
                last_emit = now;
                let current = received_atomic
                    .load(Ordering::Relaxed)
                    .min(header.file_size);
                let dt = now.duration_since(last_speed_at).as_secs_f64();
                if dt >= 0.04 {
                    let delta = current.saturating_sub(last_speed_bytes) as f64;
                    let instant_speed = delta / dt.max(0.001);
                    ema_recv_speed = if ema_recv_speed <= 0.0 {
                        instant_speed
                    } else {
                        ema_recv_speed * 0.72 + instant_speed * 0.28
                    };
                    last_speed_bytes = current;
                    last_speed_at = now;
                }
                let chunk = compute_chunk_64(current, header.file_size)
                    .min(TOTAL_PROGRESS_CHUNKS - 1);
                let elapsed_secs = started.elapsed().as_secs_f64().max(0.001);
                let speed = if ema_recv_speed > 0.0 {
                    ema_recv_speed
                } else {
                    current as f64 / elapsed_secs
                } as u64;
                if chunk != last_chunk || current > 0 {
                    last_chunk = chunk;
                    callback.on_progress(
                        chunk,
                        TOTAL_PROGRESS_CHUNKS,
                        current,
                        header.file_size,
                        speed,
                    );
                }
            }
        }
    });

    // 若全部条带均已通过校验，即使早先触发过非取消告警也直接落盘交付，绝不丢弃完整文件。
    let all_stripes_done = verified_stripes.load(Ordering::Acquire) >= stripe_count;
    if !all_stripes_done {
        if let Some(err) = first_error.lock().ok().and_then(|mut g| g.take()) {
        // 中断时持久化已完成条带检查点，保留 `.tmp` 供重连续传
        if let Ok(guard) = digests_slot.lock() {
            let done_list: Vec<usize> = guard
                .iter()
                .enumerate()
                .filter_map(|(i, d)| d.map(|_| i))
                .collect();
            if !done_list.is_empty() {
                let _ = save_resume_checkpoint(
                    &resume_path,
                    &ResumeCheckpoint {
                        transfer_id,
                        file_size: header.file_size,
                        offset_bytes: received_atomic.load(Ordering::Relaxed),
                        completed_stripes: done_list,
                        blake3_partial: String::new(),
                    },
                );
            } else {
                let _ = fs::remove_file(&tmp_path);
            }
        }
        return Err(err);
        }
    }

    let digests: Vec<[u8; HASH_LEN]> = match digests_slot
        .lock()
        .map_err(|_| CoreError::Internal("digest lock poisoned".into()))
    {
        Ok(guard) => {
            let mut out = Vec::with_capacity(stripe_count);
            for slot in guard.iter() {
                match slot {
                    Some(d) => out.push(*d),
                    None => {
                        let _ = fs::remove_file(&tmp_path);
                        return Err(CoreError::InvalidArchive(
                            "incomplete CBL2 stripes received".into(),
                        ));
                    }
                }
            }
            out
        }
        Err(e) => {
            let _ = fs::remove_file(&tmp_path);
            return Err(e);
        }
    };

    // 仅刷写文件内容数据（fdatasync），跳过无关元数据刷新以降低 Android UFS 落盘延迟。
    #[cfg(unix)]
    {
        shared_dst_file.sync_data()?;
        drop(shared_dst_file);
    }
    #[cfg(not(unix))]
    {
        let sync_f = OpenOptions::new().write(true).open(&tmp_path)?;
        sync_f.sync_data()?;
    }

    if let Err(err) = atomic_replace_file(&tmp_path, &final_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }
    clear_resume_checkpoint(&resume_path);

    let final_hash = combine_stripe_digests(&digests);
    let _ = ctrl.write_all(b"DONE");
    let _ = ctrl.write_all(&final_hash);
    let _ = ctrl.flush();

    let elapsed_ms = started.elapsed().as_millis() as u64;
    let avg_speed = compute_avg_speed(header.file_size, elapsed_ms);
    callback.on_progress(
        TOTAL_PROGRESS_CHUNKS,
        TOTAL_PROGRESS_CHUNKS,
        header.file_size,
        header.file_size,
        avg_speed,
    );

    Ok(LanReceiveResult {
        ok: true,
        bound_port: Some(bound_port),
        saved_file_path: Some(final_path.to_string_lossy().to_string()),
        file_name: Some(safe_name),
        bytes_transferred: Some(header.file_size),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(avg_speed),
        blake3: Some(hex_encode_32(&final_hash)),
        error: None,
        cancelled: None,
    })
}

/// 接收并校验已通过会话鉴权的单个并行条带载荷（Unix 无锁 `write_at` 实现）。
#[cfg(unix)]
fn receive_single_stripe_body_unix(
    mut stream: TcpStream,
    range: StripeRange,
    dst_file: &File,
    buf_size: usize,
    received_atomic: &AtomicU64,
    cancelled: &AtomicBool,
) -> CoreResult<(usize, [u8; HASH_LEN])> {
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;

    while remaining > 0 {
        if cancelled.load(Ordering::Relaxed) {
            return Err(CoreError::Cancelled);
        }
        let to_read = (remaining as usize).min(buf.len());
        let n = stream.read(&mut buf[..to_read])?;
        if n == 0 {
            let _ = stream.write_all(b"SERR");
            return Err(CoreError::InvalidArchive("truncated CBL2 stripe".into()));
        }
        write_all_at(dst_file, pos, &buf[..n])?;
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
        received_atomic.fetch_add(n as u64, Ordering::Relaxed);
    }

    let mut sender_digest = [0u8; HASH_LEN];
    stream.read_exact(&mut sender_digest)?;
    let local_digest = *hasher.finalize().as_bytes();
    if !constant_time_eq_32(&sender_digest, &local_digest) {
        let _ = stream.write_all(b"SERR");
        let _ = stream.flush();
        return Err(CoreError::ChecksumMismatch {
            expected: hex_encode_32(&sender_digest),
            actual: hex_encode_32(&local_digest),
        });
    }
    stream.write_all(b"SOK\n")?;
    stream.flush()?;
    Ok((range.index, local_digest))
}

/// 接收并校验已通过会话鉴权的单个并行条带载荷（Windows/通用独立句柄 `seek` 实现）。
#[cfg(not(unix))]
fn receive_single_stripe_body_portable(
    mut stream: TcpStream,
    range: StripeRange,
    tmp_path: &Path,
    buf_size: usize,
    received_atomic: &AtomicU64,
    cancelled: &AtomicBool,
) -> CoreResult<(usize, [u8; HASH_LEN])> {
    let mut dst_file = OpenOptions::new().write(true).open(tmp_path)?;
    let mut buf = vec![0u8; buf_size];
    let mut hasher = blake3::Hasher::new();
    let mut remaining = range.length;
    let mut pos = range.offset;

    while remaining > 0 {
        if cancelled.load(Ordering::Relaxed) {
            return Err(CoreError::Cancelled);
        }
        let to_read = (remaining as usize).min(buf.len());
        let n = stream.read(&mut buf[..to_read])?;
        if n == 0 {
            let _ = stream.write_all(b"SERR");
            return Err(CoreError::InvalidArchive("truncated CBL2 stripe".into()));
        }
        write_all_at(&mut dst_file, pos, &buf[..n])?;
        hasher.update(&buf[..n]);
        pos = pos.saturating_add(n as u64);
        remaining = remaining.saturating_sub(n as u64);
        received_atomic.fetch_add(n as u64, Ordering::Relaxed);
    }

    let mut sender_digest = [0u8; HASH_LEN];
    stream.read_exact(&mut sender_digest)?;
    let local_digest = *hasher.finalize().as_bytes();
    if !constant_time_eq_32(&sender_digest, &local_digest) {
        let _ = stream.write_all(b"SERR");
        let _ = stream.flush();
        return Err(CoreError::ChecksumMismatch {
            expected: hex_encode_32(&sender_digest),
            actual: hex_encode_32(&local_digest),
        });
    }
    stream.write_all(b"SOK\n")?;
    stream.flush()?;
    Ok((range.index, local_digest))
}

/// 对检查点中的已完成条带索引去重并过滤越界项，防止重复计入 `initial_verified_count`。
fn dedupe_stripe_indices(raw_indices: &[usize], stripe_count: usize) -> Vec<usize> {
    let mut seen_mask: u8 = 0;
    let mut unique = Vec::new();
    for &idx in raw_indices {
        if idx < stripe_count && idx < 8 {
            let bit = 1u8 << idx;
            if (seen_mask & bit) == 0 {
                seen_mask |= bit;
                unique.push(idx);
            }
        }
    }
    unique
}

/// 读取并校验 `CBL2` 数据连接帧头（魔数、会话令牌、条带索引与区间范围）。
fn read_and_validate_data_header(
    stream: &mut TcpStream,
    expected_session: [u8; SESSION_ID_LEN],
    expected_ranges: &[StripeRange],
) -> CoreResult<StripeRange> {
    stream.set_nonblocking(false)?;
    stream.set_read_timeout(Some(LAN_TCP_TIMEOUT))?;
    stream.set_write_timeout(Some(LAN_TCP_TIMEOUT))?;
    tune_tcp_stream(&stream);

    let mut hdr = [0u8; 37];
    stream.read_exact(&mut hdr)?;
    if hdr[0..4] != CBL2_DATA_MAGIC {
        return Err(CoreError::InvalidArchive("invalid CBL2 data magic".into()));
    }
    let mut sess = [0u8; SESSION_ID_LEN];
    sess.copy_from_slice(&hdr[4..20]);
    if !constant_time_eq_16(&sess, &expected_session) {
        return Err(CoreError::AuthFailed("invalid CBL2 session token".into()));
    }
    let idx = hdr[20] as usize;
    let offset = u64::from_le_bytes(hdr[21..29].try_into().unwrap());
    let length = u64::from_le_bytes(hdr[29..37].try_into().unwrap());
    let expected = expected_ranges
        .get(idx)
        .ok_or_else(|| CoreError::InvalidArchive("stripe index out of bounds".into()))?;
    if expected.offset != offset || expected.length != length {
        return Err(CoreError::InvalidArchive("stripe range mismatch".into()));
    }
    Ok(*expected)
}

/// 在局域网 UDP 端口 `45871` 上周期性发送 `CBL1_BEACON` 设备广播包。
pub fn lan_broadcast_beacon(
    device_name: &str,
    tcp_port: u16,
    duration_ms: u64,
    cancel_flag_path: &str,
) -> CoreResult<LanBroadcastResult> {
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let socket = UdpSocket::bind("0.0.0.0:0")?;
    socket.set_broadcast(true)?;

    let packet = UdpBeaconPacket {
        magic: UDP_BEACON_MAGIC.to_string(),
        protocol: LAN_PROTOCOL_VERSION,
        device_name: if device_name.trim().is_empty() {
            "CrateBackup".to_string()
        } else {
            device_name.trim().to_string()
        },
        tcp_port,
        direct_pair: true,
    };
    let payload = serde_json::to_vec(&packet)?;
    let target = SocketAddr::from(([255, 255, 255, 255], LAN_UDP_DISCOVERY_PORT));

    let started = Instant::now();
    let deadline = started + Duration::from_millis(duration_ms.max(200));
    let mut packets_sent: u64 = 0;
    let mut last_send_err: Option<std::io::Error> = None;

    while Instant::now() < deadline {
        cancel_checker.check()?;
        match socket.send_to(&payload, target) {
            Ok(_) => {
                packets_sent = packets_sent.saturating_add(1);
            }
            Err(err) => {
                last_send_err = Some(err);
            }
        }
        let step_end = (Instant::now() + Duration::from_millis(400)).min(deadline);
        while Instant::now() < step_end {
            cancel_checker.check()?;
            thread::sleep(Duration::from_millis(50));
        }
    }

    if packets_sent == 0 {
        if let Some(err) = last_send_err {
            return Err(CoreError::Io(format!("UDP beacon broadcast failed: {}", err)));
        }
    }

    Ok(LanBroadcastResult {
        ok: true,
        packets_sent: Some(packets_sent),
        elapsed_ms: Some(started.elapsed().as_millis() as u64),
        error: None,
        cancelled: None,
    })
}

/// 在局域网 UDP 端口 `45871` 上监听并收集所有 `CBL1_BEACON` 对端设备信息。
pub fn lan_discover_udp(timeout_ms: u64) -> CoreResult<LanDiscoverResult> {
    let socket = UdpSocket::bind(("0.0.0.0", LAN_UDP_DISCOVERY_PORT))?;
    socket.set_broadcast(true)?;
    socket.set_read_timeout(Some(Duration::from_millis(200)))?;

    let deadline = Instant::now() + Duration::from_millis(timeout_ms.clamp(200, 15_000));
    let mut peers_map: BTreeMap<(String, u16), DiscoveredLanPeer> = BTreeMap::new();
    let mut buf = [0u8; 2048];

    while Instant::now() < deadline {
        match socket.recv_from(&mut buf) {
            Ok((n, src_addr)) => {
                if let Ok(text) = std::str::from_utf8(&buf[..n]) {
                    if let Ok(beacon) = serde_json::from_str::<UdpBeaconPacket>(text) {
                        if beacon.magic == UDP_BEACON_MAGIC && beacon.tcp_port > 0 {
                            let host = src_addr.ip().to_string();
                            let key = (host.clone(), beacon.tcp_port);
                            peers_map.insert(
                                key,
                                DiscoveredLanPeer {
                                    device_name: beacon.device_name,
                                    host,
                                    tcp_port: beacon.tcp_port,
                                    protocol: beacon.protocol,
                                    direct_pair: beacon.direct_pair,
                                },
                            );
                        }
                    }
                }
            }
            Err(ref e)
                if e.kind() == std::io::ErrorKind::WouldBlock
                    || e.kind() == std::io::ErrorKind::TimedOut => {}
            Err(_) => break,
        }
    }

    Ok(LanDiscoverResult {
        ok: true,
        peers: peers_map.into_values().collect(),
        error: None,
    })
}

/// 将已传输字节数映射为 `0..=64` 分片编号。
fn compute_chunk_64(processed: u64, total: u64) -> i32 {
    if total == 0 {
        return TOTAL_PROGRESS_CHUNKS;
    }
    let ratio = (processed.min(total) as f64) / (total as f64);
    ((ratio * TOTAL_PROGRESS_CHUNKS as f64).floor() as i32).clamp(0, TOTAL_PROGRESS_CHUNKS)
}

/// 解析目标局域网主机与端口。
fn resolve_lan_addr(host: &str, port: u16) -> CoreResult<SocketAddr> {
    let trimmed = host.trim();
    if trimmed.is_empty() || port == 0 {
        return Err(CoreError::InvalidArgument(
            "LAN host and port must be valid".into(),
        ));
    }
    (trimmed, port)
        .to_socket_addrs()
        .map_err(|e| CoreError::Io(format!("LAN resolve failed: {}", e)))?
        .next()
        .ok_or_else(|| CoreError::Io(format!("unable to resolve LAN host {}", trimmed)))
}

/// 从给定文件名中提取安全的纯文件名（剔除路径成分并禁止 `..`）。
fn extract_safe_basename(raw_name: &str, fallback_path: &Path) -> CoreResult<String> {
    let candidate = if raw_name.trim().is_empty() {
        fallback_path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("transfer.cbak")
    } else {
        raw_name.trim()
    };
    let normalized = candidate.replace('\\', "/");
    let base = normalized.rsplit('/').next().unwrap_or("").trim();
    if base.is_empty() || base == "." || base == ".." || base.contains("..") {
        return Err(CoreError::PathTraversal(candidate.to_string()));
    }
    Ok(base.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 验证配对凭证支持单码校验与换行分隔的双模式（6 位配对码 + 免密直连令牌）校验。
    #[test]
    fn verify_pairing_auth_spec_accepts_pin_and_direct_token() {
        let nonce = [7u8; CHALLENGE_NONCE_LEN];
        let pin_tag = compute_pairing_auth("831097", &nonce);
        let direct_tag = compute_pairing_auth(DIRECT_LAN_AUTH_TOKEN, &nonce);
        let wrong_tag = compute_pairing_auth("000000", &nonce);

        let dual_spec = format!("831097\n{}", DIRECT_LAN_AUTH_TOKEN);
        assert!(verify_pairing_auth_spec(&pin_tag, &nonce, &dual_spec));
        assert!(verify_pairing_auth_spec(&direct_tag, &nonce, &dual_spec));
        assert!(!verify_pairing_auth_spec(&wrong_tag, &nonce, &dual_spec));

        // 关闭免密直连后仅接受精确 6 位配对码。
        assert!(verify_pairing_auth_spec(&pin_tag, &nonce, "831097"));
        assert!(!verify_pairing_auth_spec(&direct_tag, &nonce, "831097"));

        // 空规范或尾随换行不得接受空凭证。
        let empty_tag = compute_pairing_auth("", &nonce);
        assert!(!verify_pairing_auth_spec(&empty_tag, &nonce, ""));
        assert!(!verify_pairing_auth_spec(&empty_tag, &nonce, "831097\n"));
        assert!(!verify_pairing_auth_spec(&empty_tag, &nonce, "\n\n"));
    }

    /// 验证检查点条带去重能过滤重复与越界索引，防止虚增已完成条带计数。
    #[test]
    fn dedupe_stripe_indices_removes_duplicates_and_out_of_range() {
        assert_eq!(dedupe_stripe_indices(&[0, 1, 1, 2, 0, 99, 8], 4), vec![0, 1, 2]);
        assert_eq!(dedupe_stripe_indices(&[3, 3, 3], 4), vec![3]);
        assert!(dedupe_stripe_indices(&[4, 5], 4).is_empty());
    }

    /// 验证自适应条带数量按文件大小分级（小文件 1、中等 4、大文件 8）。
    #[test]
    fn choose_stripe_count_scales_with_file_size() {
        assert_eq!(choose_stripe_count(1024), 1);
        assert_eq!(choose_stripe_count(4 * 1024 * 1024), 4);
        assert_eq!(choose_stripe_count(32 * 1024 * 1024), 8);
    }
}
