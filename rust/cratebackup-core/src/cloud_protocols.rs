//! 纯 Rust 多协议云端/NAS 传输引擎（WebDAV）与统一断点续传检查点模块。
//!
//! 全纯 Rust 标准库 TCP 套接字实现（零 C-OpenSSL 依赖，确保 Android 3 ABI 稳定交叉编译）。
//! 当前仅启用 WebDAV (HTTP/1.1) 协议（支持 1 MiB 流式缓冲、`TCP_NODELAY`、断点续传检查点、
//! 响应长度与 chunked 完整性校验及 CRLF/路径注入防护）；未实现完整加密认证的明文 SFTP/SMB2
//! 路径已按 fail-closed 原则停用。

use std::fs::{self, File, OpenOptions};
use std::io::{BufReader, BufWriter, Read, Seek, SeekFrom, Write};
use std::net::{SocketAddr, TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::archive::{atomic_replace_file, COPY_BUF_SIZE};
use crate::error::{CoreError, CoreResult};
use crate::fs_safe::{read_file_bounded, read_line_bounded, MAX_CONTROL_LINE_BYTES};
use crate::incremental::{compute_avg_speed, compute_file_blake3};
use crate::progress::{CancelChecker, ProgressCallback, ProgressTracker};

/// 云端连接与读写超时（15 秒）。
const CLOUD_TIMEOUT: Duration = Duration::from_secs(15);

/// 断点续传检查点持久化间隔阈值（每传输 1 MiB 刷新一次 `.resume.json`）。
const CHECKPOINT_FLUSH_BYTES: u64 = 1024 * 1024;

/// `.resume.json` 检查点文件允许的最大读取字节数（1 MiB）。
const MAX_RESUME_CHECKPOINT_BYTES: u64 = 1024 * 1024;

/// 单条 HTTP 响应允许解析的最大响应头行数。
const MAX_HTTP_HEADERS: usize = 256;

/// 单个 HTTP chunked 分块允许声明的最大字节数（64 MiB）。
const MAX_CHUNK_SIZE_BYTES: u64 = 64 * 1024 * 1024;

/// 明文 SFTP 停用时的统一错误说明。
const SFTP_DISABLED_ERROR: &str =
    "明文 SFTP 模式已出于安全原因停用（当前版本尚未实现完整 SSH/SFTP 加密与凭据认证），请改用 WebDAV (HTTPS) 或局域网传输";

/// 明文 SMB2 停用时的统一错误说明。
const SMB_DISABLED_ERROR: &str =
    "明文 SMB2 模式已出于安全原因停用（当前版本尚未实现完整 SMB2/3 认证与 UTF-16LE 协议帧），请改用 WebDAV (HTTPS) 或局域网传输";

/// 统一断点续传检查点结构（供 WebDAV 与 LAN `CBL2` 共用）。
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResumeCheckpoint {
    /// 传输任务标识（通常由目标路径与文件名确定）。
    pub transfer_id: String,
    /// 文件逻辑总大小（字节）。
    pub file_size: u64,
    /// 已稳定落盘或对端确认的字节偏移量。
    pub offset_bytes: u64,
    /// 已通过校验的并行条带索引列表（供 `CBL2` 多流断点续传使用）。
    #[serde(default)]
    pub completed_stripes: Vec<usize>,
    /// 部分或阶段性 BLAKE3 摘要记录。
    #[serde(default)]
    pub blake3_partial: String,
}

/// 原子加载指定路径的 `.resume.json` 检查点；文件不存在、超限或损坏时安全返回 `None`。
pub(crate) fn load_resume_checkpoint(path: &str) -> Option<ResumeCheckpoint> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return None;
    }
    let raw = read_file_bounded(
        Path::new(trimmed),
        MAX_RESUME_CHECKPOINT_BYTES,
        "resume checkpoint",
    )
    .ok()?;
    let text = String::from_utf8(raw).ok()?;
    serde_json::from_str(&text).ok()
}

/// 将断点续传检查点以显式 UTF-8 JSON 原子写入 `path`（`.tmp` -> 重命名）。
pub(crate) fn save_resume_checkpoint(path: &str, cp: &ResumeCheckpoint) -> CoreResult<()> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return Ok(());
    }
    let dst = Path::new(trimmed);
    if let Some(parent) = dst.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp = PathBuf::from(format!("{}.tmp", trimmed));
    let bytes = serde_json::to_vec_pretty(cp)?;
    fs::write(&tmp, &bytes)?;
    atomic_replace_file(&tmp, dst)
}

/// 传输完成后清理不再需要的 `.resume.json` 检查点文件。
pub(crate) fn clear_resume_checkpoint(path: &str) {
    let trimmed = path.trim();
    if !trimmed.is_empty() {
        let _ = fs::remove_file(trimmed);
    }
}

/// 云端连通性测试返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudTestResult {
    /// 连通性测试是否成功。
    pub ok: bool,
    /// 使用的协议名称（`webdav` / `sftp` / `smb`）。
    pub protocol: String,
    /// 握手耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    /// 服务端协议版本或横幅信息。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub server_info: Option<String>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl CloudTestResult {
    /// 根据核心错误构造连通性测试失败结果。
    pub fn from_error(protocol: &str, err: &CoreError) -> Self {
        Self {
            ok: false,
            protocol: protocol.to_string(),
            latency_ms: None,
            server_info: None,
            error: Some(err.to_string()),
        }
    }
}

/// 云端上传/下载传输统计返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudTransferResult {
    /// 传输是否成功。
    pub ok: bool,
    /// 使用的协议名称。
    pub protocol: String,
    /// 本次及续传累计完成的文件总字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_transferred: Option<u64>,
    /// 本次从断点续传跳过的起始偏移字节数（0 表示全新传输）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub resumed_from_bytes: Option<u64>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均传输速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 完整文件的 BLAKE3 十六进制摘要。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 上传成功时的远端路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remote_path: Option<String>,
    /// 下载成功时的本地路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_path: Option<String>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl CloudTransferResult {
    /// 根据核心错误构造传输失败或取消结果。
    pub fn from_error(protocol: &str, err: &CoreError) -> Self {
        Self {
            ok: false,
            protocol: protocol.to_string(),
            bytes_transferred: None,
            resumed_from_bytes: None,
            elapsed_ms: None,
            avg_speed_bytes_per_sec: None,
            blake3: None,
            remote_path: None,
            local_path: None,
            error: Some(err.to_string()),
            cancelled: Some(err.is_cancelled()),
        }
    }
}

/// 测试 WebDAV 远端服务连通性；明文 SFTP/SMB2 直接返回 fail-closed 错误。
pub fn cloud_test_connection(
    protocol: &str,
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
) -> CoreResult<CloudTestResult> {
    let proto = protocol.trim().to_ascii_lowercase();
    let started = Instant::now();
    let info = match proto.as_str() {
        "webdav" => webdav_test(host, port, username, password, remote_path, use_tls)?,
        "sftp" => return Err(CoreError::InvalidArgument(SFTP_DISABLED_ERROR.into())),
        "smb" => return Err(CoreError::InvalidArgument(SMB_DISABLED_ERROR.into())),
        other => {
            return Err(CoreError::InvalidArgument(format!(
                "unsupported cloud protocol: {}",
                other
            )));
        }
    };
    Ok(CloudTestResult {
        ok: true,
        protocol: proto,
        latency_ms: Some(started.elapsed().as_millis() as u64),
        server_info: Some(info),
        error: None,
    })
}

/// 将本地文件上传至 WebDAV 远端（支持 `.resume.json` 断点续传与实时进度）。
///
/// 明文 SFTP/SMB2 直接返回 fail-closed 错误，避免在未加密 TCP 上忽略凭据或发送非标准帧。
#[allow(clippy::too_many_arguments)]
pub fn cloud_upload(
    protocol: &str,
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
    local_file_path: &str,
    remote_file_name: &str,
    resume_state_path: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CloudTransferResult> {
    let proto = protocol.trim().to_ascii_lowercase();
    match proto.as_str() {
        "webdav" => webdav_upload(
            host,
            port,
            username,
            password,
            remote_path,
            use_tls,
            local_file_path,
            remote_file_name,
            resume_state_path,
            cancel_flag_path,
            callback,
        ),
        "sftp" => Err(CoreError::InvalidArgument(SFTP_DISABLED_ERROR.into())),
        "smb" => Err(CoreError::InvalidArgument(SMB_DISABLED_ERROR.into())),
        other => Err(CoreError::InvalidArgument(format!(
            "unsupported cloud protocol: {}",
            other
        ))),
    }
}

/// 从 WebDAV 远端下载文件（支持断点续传、响应完整性核验与原子 `.tmp` 落盘）。
///
/// 明文 SFTP/SMB2 直接返回 fail-closed 错误。
#[allow(clippy::too_many_arguments)]
pub fn cloud_download(
    protocol: &str,
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
    remote_file_name: &str,
    local_output_path: &str,
    resume_state_path: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CloudTransferResult> {
    let proto = protocol.trim().to_ascii_lowercase();
    match proto.as_str() {
        "webdav" => webdav_download(
            host,
            port,
            username,
            password,
            remote_path,
            use_tls,
            remote_file_name,
            local_output_path,
            resume_state_path,
            cancel_flag_path,
            callback,
        ),
        "sftp" => Err(CoreError::InvalidArgument(SFTP_DISABLED_ERROR.into())),
        "smb" => Err(CoreError::InvalidArgument(SMB_DISABLED_ERROR.into())),
        other => Err(CoreError::InvalidArgument(format!(
            "unsupported cloud protocol: {}",
            other
        ))),
    }
}

// ============================================================================
// 纯 Rust WebDAV (HTTP/1.1) 实现
// ============================================================================

/// 拒绝 HTTP 请求头或请求行中的 `\r`、`\n`、`\0`（以及可选空白字符），防止 CRLF 注入。
fn reject_http_injection(value: &str, field: &str, reject_whitespace: bool) -> CoreResult<()> {
    if value.contains(['\r', '\n', '\0']) {
        return Err(CoreError::InvalidArgument(format!(
            "WebDAV {} contains illegal control characters",
            field
        )));
    }
    if reject_whitespace && value.chars().any(char::is_whitespace) {
        return Err(CoreError::InvalidArgument(format!(
            "WebDAV {} must not contain whitespace",
            field
        )));
    }
    Ok(())
}

/// 校验并规范化 WebDAV 远端目录路径（拒绝 CRLF、空字符、空白与 `..` 路径段）。
fn validate_remote_dir(remote_dir: &str) -> CoreResult<String> {
    reject_http_injection(remote_dir.trim(), "remote_path", true)?;
    let normalized = remote_dir.trim().replace('\\', "/");
    let trimmed = normalized.trim_matches('/');
    if trimmed.is_empty() {
        return Ok("/".to_string());
    }
    let mut segments = Vec::new();
    for seg in trimmed.split('/') {
        if seg.is_empty() || seg == "." {
            continue;
        }
        if seg == ".." {
            return Err(CoreError::PathTraversal(remote_dir.to_string()));
        }
        segments.push(seg);
    }
    if segments.is_empty() {
        Ok("/".to_string())
    } else {
        Ok(format!("/{}", segments.join("/")))
    }
}

/// 校验主机名并建立带 `TCP_NODELAY` 与 15s 超时的 TCP 连接。
fn connect_tcp(host: &str, port: u16) -> CoreResult<TcpStream> {
    let trimmed = host.trim();
    if trimmed.is_empty() {
        return Err(CoreError::InvalidArgument("host must not be empty".into()));
    }
    reject_http_injection(trimmed, "host", true)?;
    let addr: SocketAddr = (trimmed, port)
        .to_socket_addrs()
        .map_err(|e| CoreError::Io(format!("DNS resolve failed for {}:{}: {}", trimmed, port, e)))?
        .next()
        .ok_or_else(|| CoreError::Io(format!("no address resolved for {}:{}", trimmed, port)))?;
    let stream = TcpStream::connect_timeout(&addr, CLOUD_TIMEOUT)
        .map_err(|e| CoreError::Io(format!("TCP connect failed: {}", e)))?;
    stream.set_read_timeout(Some(CLOUD_TIMEOUT))?;
    stream.set_write_timeout(Some(CLOUD_TIMEOUT))?;
    let _ = stream.set_nodelay(true);
    Ok(stream)
}

/// 构造 HTTP Basic 认证头（内部编码，严禁将返回结果写入日志或错误文本）。
fn build_basic_auth_header(username: &str, password: &str) -> Option<String> {
    if username.is_empty() && password.is_empty() {
        return None;
    }
    let raw = format!("{}:{}", username, password);
    Some(format!("Authorization: Basic {}\r\n", base64_encode(raw.as_bytes())))
}

/// 纯 Rust 标准 Base64 编码实现（零外部依赖）。
fn base64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    let mut i = 0;
    while i < input.len() {
        let b0 = input[i] as u32;
        let b1 = if i + 1 < input.len() { input[i + 1] as u32 } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] as u32 } else { 0 };
        let triple = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((triple >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((triple >> 12) & 0x3F) as usize] as char);
        out.push(if i + 1 < input.len() {
            TABLE[((triple >> 6) & 0x3F) as usize] as char
        } else {
            '='
        });
        out.push(if i + 2 < input.len() {
            TABLE[(triple & 0x3F) as usize] as char
        } else {
            '='
        });
        i += 3;
    }
    out
}

/// 规范化 WebDAV 远端路径与文件名拼接，拒绝控制字符、空白及路径穿越。
fn join_remote_path(dir: &str, file_name: &str) -> CoreResult<String> {
    let clean_name = file_name.trim();
    reject_http_injection(clean_name, "remote_file_name", true)?;
    if clean_name.is_empty()
        || clean_name == "."
        || clean_name == ".."
        || clean_name.contains('/')
        || clean_name.contains('\\')
    {
        return Err(CoreError::PathTraversal(file_name.to_string()));
    }
    let clean_dir = validate_remote_dir(dir)?;
    if clean_dir == "/" {
        Ok(format!("/{}", clean_name))
    } else {
        Ok(format!("{}/{}", clean_dir, clean_name))
    }
}

/// 已解析的 HTTP/1.1 响应头摘要。
struct HttpResponseHead {
    /// HTTP 状态码。
    code: u16,
    /// 原始状态行（已去除行尾 CRLF）。
    status_line: String,
    /// 可选 `Content-Length` 值。
    content_length: Option<u64>,
    /// 是否启用了 `Transfer-Encoding: chunked`。
    is_chunked: bool,
    /// `Content-Range: bytes <start>-...` 中的起始字节偏移量。
    content_range_start: Option<u64>,
}

/// 读取 HTTP/1.1 响应状态码与头部（严格限制行长与头数量以防 OOM）。
fn read_http_response_head(
    stream: TcpStream,
) -> CoreResult<(HttpResponseHead, BufReader<TcpStream>)> {
    let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, stream);
    let mut status_line = String::new();
    if read_line_bounded(&mut reader, &mut status_line, MAX_CONTROL_LINE_BYTES)? == 0 {
        return Err(CoreError::Io("HTTP server closed connection".into()));
    }
    let status_trimmed = status_line.trim_end_matches(['\r', '\n']).to_string();
    let code: u16 = status_trimmed
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| CoreError::Io(format!("malformed HTTP status: {}", status_trimmed)))?;

    let mut content_length: Option<u64> = None;
    let mut is_chunked = false;
    let mut content_range_start: Option<u64> = None;
    let mut headers_read = 0usize;
    let mut line = String::new();
    loop {
        if headers_read >= MAX_HTTP_HEADERS {
            return Err(CoreError::Io("HTTP response exceeded header limit".into()));
        }
        let n = read_line_bounded(&mut reader, &mut line, MAX_CONTROL_LINE_BYTES)?;
        if n == 0 || line == "\r\n" || line == "\n" {
            break;
        }
        headers_read += 1;
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim();
            let val = v.trim();
            if key.eq_ignore_ascii_case("content-length") {
                content_length = val.parse::<u64>().ok();
            } else if key.eq_ignore_ascii_case("transfer-encoding") {
                if val
                    .split(',')
                    .any(|token| token.trim().eq_ignore_ascii_case("chunked"))
                {
                    is_chunked = true;
                }
            } else if key.eq_ignore_ascii_case("content-range") {
                if let Some(rest) = val.strip_prefix("bytes ") {
                    if let Some((start_s, _)) = rest.split_once('-') {
                        content_range_start = start_s.trim().parse::<u64>().ok();
                    }
                }
            }
        }
    }
    Ok((
        HttpResponseHead {
            code,
            status_line: status_trimmed,
            content_length,
            is_chunked,
            content_range_start,
        },
        reader,
    ))
}

/// 严格解码 HTTP/1.1 `Transfer-Encoding: chunked` 响应体并流式写入 `out_file`。
///
/// 若遇到提前 EOF、畸形分块长度、缺少分块尾部 CRLF 或缺失终止 `0\r\n` 帧，立即返回错误。
#[allow(clippy::too_many_arguments)]
fn read_chunked_to_file(
    reader: &mut BufReader<TcpStream>,
    out_file: &mut File,
    buf: &mut [u8],
    offset: &mut u64,
    since_cp: &mut u64,
    total_hint: u64,
    transfer_id: &str,
    resume_state_path: &str,
    tracker: &mut ProgressTracker<'_>,
) -> CoreResult<()> {
    let mut size_line = String::new();
    let mut crlf = [0u8; 2];
    loop {
        tracker.check_cancelled()?;
        let n = read_line_bounded(reader, &mut size_line, MAX_CONTROL_LINE_BYTES)?;
        if n == 0 {
            return Err(CoreError::Io("WebDAV chunked response truncated at chunk size".into()));
        }
        let hex_part = size_line
            .trim_end_matches(['\r', '\n'])
            .split(';')
            .next()
            .unwrap_or("")
            .trim();
        let chunk_len = u64::from_str_radix(hex_part, 16)
            .map_err(|_| CoreError::Io("malformed HTTP chunk size".into()))?;
        if chunk_len > MAX_CHUNK_SIZE_BYTES {
            return Err(CoreError::Io("HTTP chunk size exceeds safety limit".into()));
        }
        if chunk_len == 0 {
            // 消耗可选 trailer 头直至空行；若连接提前关闭则视为未完整结束。
            let mut trailer = String::new();
            let mut trailer_count = 0usize;
            loop {
                if trailer_count >= MAX_HTTP_HEADERS {
                    return Err(CoreError::Io("HTTP chunked trailer exceeded limit".into()));
                }
                let tn = read_line_bounded(reader, &mut trailer, MAX_CONTROL_LINE_BYTES)?;
                if tn == 0 {
                    return Err(CoreError::Io(
                        "WebDAV chunked response truncated before terminating CRLF".into(),
                    ));
                }
                if trailer == "\r\n" || trailer == "\n" {
                    return Ok(());
                }
                trailer_count += 1;
            }
        }
        let mut remaining = chunk_len;
        while remaining > 0 {
            tracker.check_cancelled()?;
            let want = (remaining as usize).min(buf.len());
            let read_n = reader.read(&mut buf[..want])?;
            if read_n == 0 {
                return Err(CoreError::Io("WebDAV chunked body truncated mid-chunk".into()));
            }
            out_file.write_all(&buf[..read_n])?;
            remaining -= read_n as u64;
            *offset = offset.saturating_add(read_n as u64);
            *since_cp = since_cp.saturating_add(read_n as u64);
            tracker.advance(read_n as u64)?;
            if *since_cp >= CHECKPOINT_FLUSH_BYTES {
                *since_cp = 0;
                let _ = save_resume_checkpoint(
                    resume_state_path,
                    &ResumeCheckpoint {
                        transfer_id: transfer_id.to_string(),
                        file_size: total_hint,
                        offset_bytes: *offset,
                        completed_stripes: Vec::new(),
                        blake3_partial: String::new(),
                    },
                );
            }
        }
        reader.read_exact(&mut crlf)?;
        if crlf != *b"\r\n" {
            return Err(CoreError::Io("malformed CRLF delimiter after HTTP chunk".into()));
        }
    }
}

/// 持久化 WebDAV 下载断点（仅当 `offset > 0` 且未超出已知总长时更新，避免写入越界断点）。
fn persist_download_checkpoint(
    resume_state_path: &str,
    transfer_id: &str,
    file_size: u64,
    offset: u64,
) {
    if offset == 0 || (file_size > 0 && offset >= file_size) {
        return;
    }
    let _ = save_resume_checkpoint(
        resume_state_path,
        &ResumeCheckpoint {
            transfer_id: transfer_id.to_string(),
            file_size,
            offset_bytes: offset,
            completed_stripes: Vec::new(),
            blake3_partial: String::new(),
        },
    );
}

/// 测试 WebDAV 远端可达性（`OPTIONS`）。
fn webdav_test(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
) -> CoreResult<String> {
    if use_tls {
        return Err(CoreError::InvalidArgument(
            "WebDAV HTTPS/TLS requires reverse proxy or HTTP local endpoint in pure-Rust mode"
                .into(),
        ));
    }
    let effective_port = if port == 0 { 80 } else { port };
    let host_clean = host.trim();
    let path = validate_remote_dir(remote_path)?;
    let mut stream = connect_tcp(host_clean, effective_port)?;
    let auth = build_basic_auth_header(username, password).unwrap_or_default();
    let req = format!(
        "OPTIONS {} HTTP/1.1\r\nHost: {}:{}\r\n{}Connection: close\r\n\r\n",
        path, host_clean, effective_port, auth
    );
    stream.write_all(req.as_bytes())?;
    stream.flush()?;
    let (head, _) = read_http_response_head(stream)?;
    if (200..400).contains(&head.code) || head.code == 405 {
        Ok(head.status_line)
    } else if head.code == 401 || head.code == 403 {
        Err(CoreError::AuthFailed(format!(
            "WebDAV auth failed ({})",
            head.code
        )))
    } else {
        Err(CoreError::Io(format!(
            "WebDAV OPTIONS failed: {}",
            head.status_line
        )))
    }
}

/// 向 WebDAV 发送 `HEAD` 请求探测远端已有文件大小（用于断点续传校验）。
fn webdav_head_size(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    full_path: &str,
) -> CoreResult<Option<u64>> {
    let host_clean = host.trim();
    reject_http_injection(full_path, "remote_path", true)?;
    let mut stream = connect_tcp(host_clean, port)?;
    let auth = build_basic_auth_header(username, password).unwrap_or_default();
    let req = format!(
        "HEAD {} HTTP/1.1\r\nHost: {}:{}\r\n{}Connection: close\r\n\r\n",
        full_path, host_clean, port, auth
    );
    stream.write_all(req.as_bytes())?;
    stream.flush()?;
    let (head, _) = read_http_response_head(stream)?;
    if head.code == 200 {
        Ok(head.content_length)
    } else {
        Ok(None)
    }
}

/// 逐级尝试 `MKCOL` 创建 WebDAV 目标目录（先校验路径无注入与 `..`）。
fn webdav_ensure_dir(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_dir: &str,
) -> CoreResult<()> {
    let host_clean = host.trim();
    let validated = validate_remote_dir(remote_dir)?;
    if validated == "/" {
        return Ok(());
    }
    let auth = build_basic_auth_header(username, password).unwrap_or_default();
    let mut prefix = String::new();
    for seg in validated.split('/').filter(|s| !s.is_empty()) {
        prefix.push('/');
        prefix.push_str(seg);
        if let Ok(mut stream) = connect_tcp(host_clean, port) {
            let req = format!(
                "MKCOL {} HTTP/1.1\r\nHost: {}:{}\r\n{}Connection: close\r\n\r\n",
                prefix, host_clean, port, auth
            );
            let _ = stream.write_all(req.as_bytes());
            let _ = stream.flush();
            let _ = read_http_response_head(stream);
        }
    }
    Ok(())
}

/// WebDAV 流式上传（支持 `HEAD` 探测 + `Content-Range` 断点续传 + `.resume.json` 持久化）。
#[allow(clippy::too_many_arguments)]
fn webdav_upload(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
    local_file_path: &str,
    remote_file_name: &str,
    resume_state_path: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CloudTransferResult> {
    if use_tls {
        return Err(CoreError::InvalidArgument(
            "WebDAV HTTPS/TLS requires reverse proxy or HTTP local endpoint in pure-Rust mode"
                .into(),
        ));
    }
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let host_clean = host.trim();
    let effective_port = if port == 0 { 80 } else { port };
    let full_remote = join_remote_path(remote_path, remote_file_name)?;
    let local_p = Path::new(local_file_path);
    let file_size = fs::metadata(local_p)?.len();
    let transfer_id = format!("webdav:up:{}:{}", host_clean, full_remote);

    webdav_ensure_dir(host_clean, effective_port, username, password, remote_path)?;

    // 确定安全断点偏移量：需同时满足本地检查点与远端 HEAD 大小一致
    let mut resume_offset: u64 = 0;
    if let Some(cp) = load_resume_checkpoint(resume_state_path) {
        if cp.transfer_id == transfer_id && cp.file_size == file_size && cp.offset_bytes < file_size
        {
            if let Ok(Some(remote_len)) =
                webdav_head_size(host_clean, effective_port, username, password, &full_remote)
            {
                resume_offset = cp.offset_bytes.min(remote_len);
            }
        }
    }

    let remaining = file_size.saturating_sub(resume_offset);
    let mut stream = connect_tcp(host_clean, effective_port)?;
    let auth = build_basic_auth_header(username, password).unwrap_or_default();
    let range_hdr = if resume_offset > 0 && remaining > 0 {
        format!(
            "Content-Range: bytes {}-{}/{}\r\n",
            resume_offset,
            file_size - 1,
            file_size
        )
    } else {
        String::new()
    };
    let req_head = format!(
        "PUT {} HTTP/1.1\r\nHost: {}:{}\r\n{}Content-Length: {}\r\n{}Connection: close\r\n\r\n",
        full_remote, host_clean, effective_port, auth, remaining, range_hdr
    );
    stream.write_all(req_head.as_bytes())?;

    let mut tracker = ProgressTracker::new(file_size, cancel_checker.clone(), callback);
    if resume_offset > 0 {
        tracker.advance(resume_offset)?;
    }

    let mut file = File::open(local_p)?;
    if resume_offset > 0 {
        file.seek(SeekFrom::Start(resume_offset))?;
    }
    let mut writer = BufWriter::with_capacity(COPY_BUF_SIZE, stream.try_clone()?);
    let mut buf = vec![0u8; COPY_BUF_SIZE];
    let mut offset = resume_offset;
    let mut since_cp: u64 = 0;

    while offset < file_size {
        tracker.check_cancelled()?;
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n])?;
        offset = offset.saturating_add(n as u64);
        since_cp = since_cp.saturating_add(n as u64);
        tracker.advance(n as u64)?;
        if since_cp >= CHECKPOINT_FLUSH_BYTES {
            since_cp = 0;
            let _ = save_resume_checkpoint(
                resume_state_path,
                &ResumeCheckpoint {
                    transfer_id: transfer_id.clone(),
                    file_size,
                    offset_bytes: offset,
                    completed_stripes: Vec::new(),
                    blake3_partial: String::new(),
                },
            );
        }
    }
    writer.flush()?;
    drop(writer);

    let (head, _) = read_http_response_head(stream)?;
    if !(200..300).contains(&head.code) {
        return Err(CoreError::Io(format!(
            "WebDAV PUT failed: {}",
            head.status_line
        )));
    }

    clear_resume_checkpoint(resume_state_path);
    let blake3_hex = compute_file_blake3(local_p, &mut buf, &cancel_checker)?;
    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    Ok(CloudTransferResult {
        ok: true,
        protocol: "webdav".to_string(),
        bytes_transferred: Some(file_size),
        resumed_from_bytes: Some(resume_offset),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(
            file_size.saturating_sub(resume_offset),
            elapsed_ms,
        )),
        blake3: Some(blake3_hex),
        remote_path: Some(full_remote),
        local_path: None,
        error: None,
        cancelled: None,
    })
}

/// WebDAV 流式下载（严格校验 `Content-Range`、chunked 结束帧与总字节数，失败时保留 `.tmp` 与检查点）。
#[allow(clippy::too_many_arguments)]
fn webdav_download(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_path: &str,
    use_tls: bool,
    remote_file_name: &str,
    local_output_path: &str,
    resume_state_path: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<CloudTransferResult> {
    if use_tls {
        return Err(CoreError::InvalidArgument(
            "WebDAV HTTPS/TLS requires reverse proxy or HTTP local endpoint in pure-Rust mode"
                .into(),
        ));
    }
    if local_output_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "local_output_path must not be empty".into(),
        ));
    }
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let host_clean = host.trim();
    let effective_port = if port == 0 { 80 } else { port };
    let full_remote = join_remote_path(remote_path, remote_file_name)?;
    let out_p = Path::new(local_output_path);
    if let Some(parent) = out_p.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp_p = PathBuf::from(format!("{}.tmp", local_output_path));
    let transfer_id = format!("webdav:down:{}:{}", host_clean, full_remote);

    let remote_total = webdav_head_size(host_clean, effective_port, username, password, &full_remote)?
        .unwrap_or(0);
    let mut resume_offset: u64 = 0;
    if tmp_p.exists() {
        let tmp_len = fs::metadata(&tmp_p)?.len();
        if let Some(cp) = load_resume_checkpoint(resume_state_path) {
            if cp.transfer_id == transfer_id
                && (remote_total == 0 || cp.file_size == remote_total)
                && tmp_len >= cp.offset_bytes
                && cp.offset_bytes > 0
                && (remote_total == 0 || cp.offset_bytes < remote_total)
            {
                resume_offset = cp.offset_bytes;
            }
        }
    }

    let mut stream = connect_tcp(host_clean, effective_port)?;
    let auth = build_basic_auth_header(username, password).unwrap_or_default();
    let range_hdr = if resume_offset > 0 {
        format!("Range: bytes={}-\r\n", resume_offset)
    } else {
        String::new()
    };
    let req = format!(
        "GET {} HTTP/1.1\r\nHost: {}:{}\r\n{}{}Connection: close\r\n\r\n",
        full_remote, host_clean, effective_port, auth, range_hdr
    );
    stream.write_all(req.as_bytes())?;
    stream.flush()?;

    let (head, mut reader) = read_http_response_head(stream)?;
    if head.code != 200 && head.code != 206 {
        return Err(CoreError::Io(format!(
            "WebDAV GET failed: {}",
            head.status_line
        )));
    }
    if head.code == 206 && resume_offset > 0 && head.content_range_start != Some(resume_offset) {
        return Err(CoreError::Io(
            "WebDAV 206 Content-Range start offset mismatch".into(),
        ));
    }
    if head.code == 200 {
        // 服务端不支持 Range 时安全回退为从头覆盖写入
        resume_offset = 0;
    }

    let expected_total: Option<u64> = if remote_total > 0 {
        Some(remote_total)
    } else if !head.is_chunked {
        head.content_length
            .map(|cl| resume_offset.saturating_add(cl))
    } else {
        None
    };

    if expected_total.is_none() && !head.is_chunked {
        return Err(CoreError::Io(
            "WebDAV response missing Content-Length and Transfer-Encoding: chunked".into(),
        ));
    }

    let progress_total = expected_total.unwrap_or(0);
    let mut out_file = if resume_offset > 0 {
        let mut f = OpenOptions::new().write(true).open(&tmp_p)?;
        f.set_len(resume_offset)?;
        f.seek(SeekFrom::Start(resume_offset))?;
        f
    } else {
        File::create(&tmp_p)?
    };

    let mut tracker = ProgressTracker::new(progress_total, cancel_checker.clone(), callback);
    if resume_offset > 0 {
        tracker.advance(resume_offset)?;
    }

    let mut buf = vec![0u8; COPY_BUF_SIZE];
    let mut offset = resume_offset;
    let mut since_cp: u64 = 0;

    let download_res: CoreResult<()> = (|| {
        if head.is_chunked {
            read_chunked_to_file(
                &mut reader,
                &mut out_file,
                &mut buf,
                &mut offset,
                &mut since_cp,
                progress_total,
                &transfer_id,
                resume_state_path,
                &mut tracker,
            )?;
        } else {
            loop {
                tracker.check_cancelled()?;
                let n = reader.read(&mut buf)?;
                if n == 0 {
                    break;
                }
                out_file.write_all(&buf[..n])?;
                offset = offset.saturating_add(n as u64);
                since_cp = since_cp.saturating_add(n as u64);
                tracker.advance(n as u64)?;
                if since_cp >= CHECKPOINT_FLUSH_BYTES {
                    since_cp = 0;
                    persist_download_checkpoint(
                        resume_state_path,
                        &transfer_id,
                        progress_total,
                        offset,
                    );
                }
            }
        }
        // 严格校验实际落盘偏移量与已知总长度一致，防止静默接受截断响应。
        if let Some(expected) = expected_total {
            if offset != expected {
                return Err(CoreError::Io(format!(
                    "WebDAV download truncated: received {} of {} bytes",
                    offset, expected
                )));
            }
        }
        Ok(())
    })();

    out_file.flush()?;
    out_file.sync_all()?;
    drop(out_file);

    if let Err(err) = download_res {
        // 失败或截断时保留 .tmp 与更新后的 .resume.json，绝不覆盖目标文件或清空断点。
        persist_download_checkpoint(resume_state_path, &transfer_id, progress_total, offset);
        return Err(err);
    }

    let blake3_hex = compute_file_blake3(&tmp_p, &mut buf, &cancel_checker)?;
    atomic_replace_file(&tmp_p, out_p)?;
    clear_resume_checkpoint(resume_state_path);

    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    Ok(CloudTransferResult {
        ok: true,
        protocol: "webdav".to_string(),
        bytes_transferred: Some(offset),
        resumed_from_bytes: Some(resume_offset),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(
            offset.saturating_sub(resume_offset),
            elapsed_ms,
        )),
        blake3: Some(blake3_hex),
        remote_path: None,
        local_path: Some(local_output_path.to_string()),
        error: None,
        cancelled: None,
    })
}

// ============================================================================
// 单元测试专用回环 WebDAV 服务端
// ============================================================================

#[cfg(test)]
pub(crate) mod loopback_servers {
    //! 单元测试专用进程内回环 WebDAV 服务端，验证断点续传、chunked 解码与截断保护。

    use std::fs::{self, File, OpenOptions};
    use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
    use std::net::{TcpListener, TcpStream};
    use std::path::PathBuf;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;
    use std::thread::{self, JoinHandle};
    use std::time::Duration;

    /// 进程内回环 WebDAV 服务端（支持 `OPTIONS/MKCOL/HEAD/PUT(Content-Range)/GET(Range)`）。
    pub(crate) struct LoopbackWebDavServer {
        /// 监听端口。
        pub(crate) port: u16,
        /// 停止标志。
        stop: Arc<AtomicBool>,
        /// 后台线程句柄。
        handle: Option<JoinHandle<()>>,
    }

    impl LoopbackWebDavServer {
        /// 启动绑定在 `127.0.0.1:0` 的回环 WebDAV 服务。
        pub(crate) fn start(root_dir: PathBuf) -> Self {
            fs::create_dir_all(&root_dir).unwrap();
            let listener = TcpListener::bind("127.0.0.1:0").unwrap();
            let port = listener.local_addr().unwrap().port();
            listener.set_nonblocking(true).unwrap();
            let stop = Arc::new(AtomicBool::new(false));
            let stop_c = Arc::clone(&stop);
            let handle = thread::spawn(move || {
                while !stop_c.load(Ordering::Relaxed) {
                    match listener.accept() {
                        Ok((stream, _)) => {
                            let root_c = root_dir.clone();
                            let _ = stream.set_nonblocking(false);
                            thread::spawn(move || {
                                let _ = handle_webdav_conn(stream, root_c);
                            });
                        }
                        Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                            thread::sleep(Duration::from_millis(5));
                        }
                        Err(_) => break,
                    }
                }
            });
            Self {
                port,
                stop,
                handle: Some(handle),
            }
        }
    }

    impl Drop for LoopbackWebDavServer {
        /// 停止并回收回环 WebDAV 服务线程。
        fn drop(&mut self) {
            self.stop.store(true, Ordering::Relaxed);
            if let Some(h) = self.handle.take() {
                let _ = h.join();
            }
        }
    }

    /// 处理单个回环 WebDAV HTTP/1.1 请求。
    fn handle_webdav_conn(stream: TcpStream, root: PathBuf) -> std::io::Result<()> {
        let mut writer = stream.try_clone()?;
        let mut reader = BufReader::new(stream);
        let mut req_line = String::new();
        if reader.read_line(&mut req_line)? == 0 {
            return Ok(());
        }
        let parts: Vec<&str> = req_line.split_whitespace().collect();
        if parts.len() < 2 {
            return Ok(());
        }
        let method = parts[0];
        let rel = parts[1].trim_start_matches('/');
        let target = root.join(rel);

        let mut content_len: usize = 0;
        let mut range_start: Option<u64> = None;
        let mut content_range_start: Option<u64> = None;
        loop {
            let mut line = String::new();
            let n = reader.read_line(&mut line)?;
            if n == 0 || line == "\r\n" || line == "\n" {
                break;
            }
            if let Some((k, v)) = line.split_once(':') {
                let kl = k.trim().to_ascii_lowercase();
                let vt = v.trim();
                if kl == "content-length" {
                    content_len = vt.parse().unwrap_or(0);
                } else if kl == "range" {
                    if let Some(rest) = vt.strip_prefix("bytes=") {
                        if let Some(start_s) = rest.split('-').next() {
                            range_start = start_s.parse().ok();
                        }
                    }
                } else if kl == "content-range" {
                    if let Some(rest) = vt.strip_prefix("bytes ") {
                        if let Some(start_s) = rest.split('-').next() {
                            content_range_start = start_s.parse().ok();
                        }
                    }
                }
            }
        }

        match method {
            "OPTIONS" => {
                writer.write_all(b"HTTP/1.1 200 OK\r\nDAV: 1, 2\r\nContent-Length: 0\r\n\r\n")?;
            }
            "MKCOL" => {
                let _ = fs::create_dir_all(&target);
                writer.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n")?;
            }
            "HEAD" => {
                if let Ok(meta) = fs::metadata(&target) {
                    writer.write_all(
                        format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", meta.len())
                            .as_bytes(),
                    )?;
                } else {
                    writer.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")?;
                }
            }
            "PUT" => {
                if let Some(p) = target.parent() {
                    let _ = fs::create_dir_all(p);
                }
                let mut body = vec![0u8; content_len];
                reader.read_exact(&mut body)?;
                let mut f = if let Some(off) = content_range_start {
                    let mut f = OpenOptions::new().create(true).write(true).open(&target)?;
                    f.seek(SeekFrom::Start(off))?;
                    f
                } else {
                    File::create(&target)?
                };
                f.write_all(&body)?;
                f.flush()?;
                writer.write_all(b"HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n")?;
            }
            "GET" => {
                if let Ok(mut f) = File::open(&target) {
                    let total = f.metadata()?.len();
                    let start = range_start.unwrap_or(0).min(total);
                    f.seek(SeekFrom::Start(start))?;
                    let mut data = Vec::new();
                    f.read_to_end(&mut data)?;
                    if range_start.is_some() {
                        let end = total.saturating_sub(1);
                        writer.write_all(
                            format!(
                                "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes {}-{}/{}\r\nContent-Length: {}\r\n\r\n",
                                start,
                                end,
                                total,
                                data.len()
                            )
                            .as_bytes(),
                        )?;
                    } else {
                        writer.write_all(
                            format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", data.len())
                                .as_bytes(),
                        )?;
                    }
                    writer.write_all(&data)?;
                } else {
                    writer.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")?;
                }
            }
            _ => {
                writer.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n")?;
            }
        }
        writer.flush()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;
    use crate::progress::NoopProgressCallback;

    /// 验证 WebDAV CRLF/NUL/空白/`..` 注入防护与明文 SFTP/SMB2 的 fail-closed 错误返回。
    #[test]
    fn rejects_crlf_traversal_and_disabled_plaintext_protocols() {
        assert!(join_remote_path("/CrateBackup", "a\r\nX-Inject: 1").is_err());
        assert!(join_remote_path("/CrateBackup", "bad name.cbak").is_err());
        assert!(validate_remote_dir("/CrateBackup/../secret").is_err());
        assert!(validate_remote_dir("/CrateBackup\r\nHost: evil").is_err());

        let sftp_err = cloud_test_connection("sftp", "127.0.0.1", 22, "u", "p", "/", false)
            .expect_err("SFTP plaintext must fail closed");
        assert!(sftp_err.to_string().contains("明文 SFTP"));

        let smb_err = cloud_test_connection("smb", "127.0.0.1", 445, "u", "p", "/", false)
            .expect_err("SMB plaintext must fail closed");
        assert!(smb_err.to_string().contains("明文 SMB2"));
    }

    /// 验证截断下载会报错并保留 `.tmp` 与 `.resume.json`，绝不覆盖目标文件或返回成功。
    #[test]
    fn truncated_webdav_download_preserves_checkpoint_and_target() {
        let temp = tempfile::tempdir().expect("tempdir");
        let out_file = temp.path().join("archive.cbak");
        let resume_file = temp.path().join("archive.cbak.resume.json");
        fs::write(&out_file, b"original-good-data").expect("seed target");

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().unwrap().port();
        let srv = thread::spawn(move || {
            for _ in 0..2 {
                let (mut s, _) = listener.accept().expect("accept");
                let mut req = [0u8; 512];
                let n = s.read(&mut req).expect("read req");
                let req_str = String::from_utf8_lossy(&req[..n]);
                if req_str.starts_with("HEAD ") {
                    let _ = s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n");
                } else {
                    let _ = s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n");
                    let _ = s.write_all(b"short-body");
                }
                let _ = s.flush();
            }
        });

        let mut noop = NoopProgressCallback;
        let err = cloud_download(
            "webdav",
            "127.0.0.1",
            port,
            "u",
            "p",
            "/dir",
            false,
            "archive.cbak",
            &out_file.to_string_lossy(),
            &resume_file.to_string_lossy(),
            "",
            &mut noop,
        )
        .expect_err("truncated download must fail");
        assert!(err.to_string().contains("truncated"));
        assert_eq!(fs::read(&out_file).unwrap(), b"original-good-data");
        assert!(resume_file.exists(), "resume checkpoint must be preserved");
        assert!(temp.path().join("archive.cbak.tmp").exists());
        let _ = srv.join();
    }

    /// 验证 WebDAV `Transfer-Encoding: chunked` 正常解码落盘，且缺失终止块时返回失败。
    #[test]
    fn webdav_chunked_download_decodes_complete_and_rejects_truncated() {
        let temp = tempfile::tempdir().expect("tempdir");

        // 1. 完整 chunked 响应成功还原
        let listener_ok = TcpListener::bind("127.0.0.1:0").expect("bind ok");
        let port_ok = listener_ok.local_addr().unwrap().port();
        let srv_ok = thread::spawn(move || {
            for _ in 0..2 {
                let (mut s, _) = listener_ok.accept().expect("accept");
                let mut req = [0u8; 512];
                let n = s.read(&mut req).expect("read req");
                let req_str = String::from_utf8_lossy(&req[..n]);
                if req_str.starts_with("HEAD ") {
                    let _ = s.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                } else {
                    let _ = s.write_all(
                        b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n",
                    );
                }
                let _ = s.flush();
            }
        });
        let out_ok = temp.path().join("chunked_ok.bin");
        let mut noop = NoopProgressCallback;
        let res = cloud_download(
            "webdav",
            "127.0.0.1",
            port_ok,
            "",
            "",
            "/dir",
            false,
            "chunked.bin",
            &out_ok.to_string_lossy(),
            "",
            "",
            &mut noop,
        )
        .expect("complete chunked download should succeed");
        assert!(res.ok);
        assert_eq!(fs::read(&out_ok).unwrap(), b"hello world");
        let _ = srv_ok.join();

        // 2. 缺失 `0\r\n\r\n` 终止块的 chunked 响应必须报错
        let listener_bad = TcpListener::bind("127.0.0.1:0").expect("bind bad");
        let port_bad = listener_bad.local_addr().unwrap().port();
        let srv_bad = thread::spawn(move || {
            for _ in 0..2 {
                let (mut s, _) = listener_bad.accept().expect("accept");
                let mut req = [0u8; 512];
                let n = s.read(&mut req).expect("read req");
                let req_str = String::from_utf8_lossy(&req[..n]);
                if req_str.starts_with("HEAD ") {
                    let _ = s.write_all(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                } else {
                    let _ = s.write_all(
                        b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n",
                    );
                }
                let _ = s.flush();
            }
        });
        let out_bad = temp.path().join("chunked_bad.bin");
        let err = cloud_download(
            "webdav",
            "127.0.0.1",
            port_bad,
            "",
            "",
            "/dir",
            false,
            "chunked.bin",
            &out_bad.to_string_lossy(),
            "",
            "",
            &mut noop,
        )
        .expect_err("truncated chunked download must fail");
        assert!(err.to_string().contains("truncated"));
        assert!(!out_bad.exists());
        let _ = srv_bad.join();
    }
}
