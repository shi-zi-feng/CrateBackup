//! 纯 Rust 高速被动模式（PASV/EPSV）FTP 客户端与进程内回环测试服务端。
//!
//! 严格基于标准库 `std::net::TcpStream` 实现 RFC 959 协议（零 C/OpenSSL 依赖），
//! 启用 `TCP_NODELAY` 与 256 KiB 流式缓冲，全程同步计算 BLAKE3 摘要并上报 64 分片进度，
//! 严禁在日志或错误消息中输出用户口令。

use std::fs::{self, File};
use std::io::{BufRead, BufReader, BufWriter, Read, Write};
use std::net::{SocketAddr, TcpListener, TcpStream, ToSocketAddrs};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::archive::{atomic_replace_file, COPY_BUF_SIZE};
use crate::error::{CoreError, CoreResult};
use crate::fs_safe::{read_line_bounded, MAX_CONTROL_LINE_BYTES};
use crate::incremental::compute_avg_speed;
use crate::progress::{CancelChecker, ProgressCallback, ProgressTracker};

/// FTP 连接与读写默认超时时间（15 秒）。
const FTP_TIMEOUT: Duration = Duration::from_secs(15);

/// FTP 多行响应允许读取的最大行数（防止异常服务端无限吐行耗尽内存）。
const MAX_FTP_REPLY_LINES: usize = 512;

/// 拒绝包含 `\r`、`\n` 或 `\0` 的 FTP 控制参数，防止命令注入。
fn reject_ftp_crlf(value: &str, field: &str) -> CoreResult<()> {
    if value.contains(['\r', '\n', '\0']) {
        return Err(CoreError::InvalidArgument(format!(
            "FTP {} contains illegal control characters",
            field
        )));
    }
    Ok(())
}

/// FTP 连通性测试返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FtpTestResult {
    /// 测试是否成功。
    pub ok: bool,
    /// 握手与认证总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub latency_ms: Option<u64>,
    /// 服务端返回的欢迎横幅（220 响应）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub server_banner: Option<String>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

impl FtpTestResult {
    /// 根据核心错误构造连接测试失败结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            latency_ms: None,
            server_banner: None,
            error: Some(err.to_string()),
        }
    }
}

/// FTP 上传/下载传输统计返回结构体。
#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FtpTransferResult {
    /// 传输是否成功。
    pub ok: bool,
    /// 实际传输字节数。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub bytes_transferred: Option<u64>,
    /// 总耗时（毫秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub elapsed_ms: Option<u64>,
    /// 平均传输速率（字节/秒）。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub avg_speed_bytes_per_sec: Option<u64>,
    /// 传输内容流式 BLAKE3 十六进制摘要。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub blake3: Option<String>,
    /// 上传成功时的远端完整路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub remote_path: Option<String>,
    /// 下载成功时的本地文件路径。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub local_path: Option<String>,
    /// 失败时的错误描述。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
    /// 失败是否由用户取消触发。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cancelled: Option<bool>,
}

impl FtpTransferResult {
    /// 根据核心错误构造传输失败或取消结果。
    pub fn from_error(err: &CoreError) -> Self {
        Self {
            ok: false,
            bytes_transferred: None,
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

/// 内部 FTP 控制通道会话封装。
struct FtpControlSession {
    /// 控制通道行缓冲读取器。
    reader: BufReader<TcpStream>,
    /// 控制通道写入流（克隆自同一 TCP 套接字）。
    writer: TcpStream,
    /// 目标主机地址字符串（用于回退数据通道连接）。
    host: String,
    /// 服务端欢迎横幅。
    banner: String,
}

impl FtpControlSession {
    /// 建立到 FTP 控制端口的 TCP 连接、读取 220 欢迎语并执行登录与二进制模式切换。
    fn connect_and_login(
        host: &str,
        port: u16,
        username: &str,
        password: &str,
    ) -> CoreResult<Self> {
        let trimmed_host = host.trim();
        if trimmed_host.is_empty() {
            return Err(CoreError::InvalidArgument("FTP host must not be empty".into()));
        }
        reject_ftp_crlf(trimmed_host, "host")?;
        let target_port = if port == 0 { 21 } else { port };
        let addr = resolve_first_addr(trimmed_host, target_port)?;
        let stream = TcpStream::connect_timeout(&addr, FTP_TIMEOUT)
            .map_err(|e| CoreError::Io(format!("FTP connect failed: {}", e)))?;
        stream.set_read_timeout(Some(FTP_TIMEOUT))?;
        stream.set_write_timeout(Some(FTP_TIMEOUT))?;
        let _ = stream.set_nodelay(true);

        let writer = stream.try_clone()?;
        let mut session = Self {
            reader: BufReader::new(stream),
            writer,
            host: trimmed_host.to_string(),
            banner: String::new(),
        };

        let (code, banner) = session.read_reply()?;
        if code != 220 {
            return Err(CoreError::Io(format!(
                "unexpected FTP greeting ({}): {}",
                code, banner
            )));
        }
        session.banner = banner;

        let effective_user = if username.trim().is_empty() {
            "anonymous"
        } else {
            username.trim()
        };
        reject_ftp_crlf(effective_user, "username")?;
        reject_ftp_crlf(password, "password")?;
        let (user_code, user_msg) = session.send_cmd(&format!("USER {}", effective_user))?;
        if user_code == 331 {
            // 严禁将 password 写入任何错误文本或日志
            let (pass_code, _) = session.send_cmd_secret("PASS", password)?;
            if pass_code != 230 {
                return Err(CoreError::AuthFailed(format!(
                    "FTP authentication failed (code {})",
                    pass_code
                )));
            }
        } else if user_code != 230 {
            return Err(CoreError::AuthFailed(format!(
                "FTP USER rejected ({}): {}",
                user_code, user_msg
            )));
        }

        let (type_code, type_msg) = session.send_cmd("TYPE I")?;
        if type_code != 200 {
            return Err(CoreError::Io(format!(
                "FTP TYPE I failed ({}): {}",
                type_code, type_msg
            )));
        }

        Ok(session)
    }

    /// 发送普通控制命令并读取完整响应（拒绝换行与空字符防止命令注入）。
    fn send_cmd(&mut self, cmd: &str) -> CoreResult<(u16, String)> {
        reject_ftp_crlf(cmd, "command")?;
        self.writer.write_all(cmd.as_bytes())?;
        self.writer.write_all(b"\r\n")?;
        self.writer.flush()?;
        self.read_reply()
    }

    /// 发送包含敏感口令的命令（例如 `PASS`），确保口令永不落入错误上下文且拒绝注入字符。
    fn send_cmd_secret(&mut self, verb: &str, secret: &str) -> CoreResult<(u16, String)> {
        reject_ftp_crlf(verb, "command")?;
        reject_ftp_crlf(secret, "secret")?;
        self.writer.write_all(verb.as_bytes())?;
        self.writer.write_all(b" ")?;
        self.writer.write_all(secret.as_bytes())?;
        self.writer.write_all(b"\r\n")?;
        self.writer.flush()?;
        self.read_reply()
    }

    /// 读取一条完整 RFC 959 响应（兼容单行 `220 OK` 与多行 `220-...` / `220 ...`），并限制行长与行数。
    fn read_reply(&mut self) -> CoreResult<(u16, String)> {
        let mut first_line = String::new();
        let n = read_line_bounded(&mut self.reader, &mut first_line, MAX_CONTROL_LINE_BYTES)?;
        if n == 0 {
            return Err(CoreError::Io("FTP control connection closed unexpectedly".into()));
        }
        let trimmed = first_line.trim_end_matches(['\r', '\n']);
        // 使用 UTF-8 安全的 get(..3)，避免多字节畸形回复（如 "1中"）触发切片 panic。
        let Some(code_str) = trimmed.get(..3) else {
            return Err(CoreError::Io(format!("malformed FTP reply: {}", trimmed)));
        };
        let code: u16 = code_str
            .parse()
            .map_err(|_| CoreError::Io(format!("invalid FTP status code: {}", trimmed)))?;
        let mut full_msg = trimmed.to_string();

        if trimmed.as_bytes().get(3) == Some(&b'-') {
            let end_prefix = format!("{} ", code);
            let mut lines_read = 1usize;
            loop {
                if lines_read >= MAX_FTP_REPLY_LINES {
                    return Err(CoreError::Io("FTP multi-line reply exceeded line limit".into()));
                }
                let mut line = String::new();
                let read_n = read_line_bounded(&mut self.reader, &mut line, MAX_CONTROL_LINE_BYTES)?;
                if read_n == 0 {
                    break;
                }
                lines_read += 1;
                let t = line.trim_end_matches(['\r', '\n']);
                full_msg.push('\n');
                full_msg.push_str(t);
                if t.starts_with(&end_prefix) {
                    break;
                }
            }
        }
        Ok((code, full_msg))
    }

    /// 确保远端目录存在并切换至该目录（逐级 `CWD`，不存在则 `MKD` 后再 `CWD`）。
    fn ensure_and_cwd(&mut self, remote_dir: &str) -> CoreResult<String> {
        reject_ftp_crlf(remote_dir, "remote_dir")?;
        let normalized = remote_dir.trim().replace('\\', "/");
        if normalized.is_empty() || normalized == "/" {
            let _ = self.send_cmd("CWD /");
            return Ok("/".to_string());
        }
        if normalized.starts_with('/') {
            let _ = self.send_cmd("CWD /");
        }
        let mut built = String::new();
        for seg in normalized.split('/').filter(|s| !s.is_empty() && *s != ".") {
            if seg == ".." {
                return Err(CoreError::PathTraversal(remote_dir.to_string()));
            }
            reject_ftp_crlf(seg, "remote_dir segment")?;
            let (cwd_code, _) = self.send_cmd(&format!("CWD {}", seg))?;
            if cwd_code != 250 {
                let _ = self.send_cmd(&format!("MKD {}", seg))?;
                let (retry_code, retry_msg) = self.send_cmd(&format!("CWD {}", seg))?;
                if retry_code != 250 {
                    return Err(CoreError::Io(format!(
                        "FTP CWD/MKD '{}' failed ({}): {}",
                        seg, retry_code, retry_msg
                    )));
                }
            }
            built.push('/');
            built.push_str(seg);
        }
        Ok(if built.is_empty() { "/".to_string() } else { built })
    }

    /// 优先尝试 `EPSV`，不支持时自动回退至 `PASV` 并建立高速数据通道 TCP 连接。
    fn open_passive_data_stream(&mut self) -> CoreResult<TcpStream> {
        // 先尝试 RFC 2428 EPSV
        let (epsv_code, epsv_msg) = self.send_cmd("EPSV")?;
        let data_addr = if epsv_code == 229 {
            let port = parse_epsv_port(&epsv_msg)?;
            resolve_first_addr(&self.host, port)?
        } else {
            let (pasv_code, pasv_msg) = self.send_cmd("PASV")?;
            if pasv_code != 227 {
                return Err(CoreError::Io(format!(
                    "FTP PASV failed ({}): {}",
                    pasv_code, pasv_msg
                )));
            }
            let (ip, port) = parse_pasv_addr(&pasv_msg)?;
            // 优先按服务端告知 IP 连接；若为 0.0.0.0 则回退至控制通道主机名
            let target_host = if ip == "0.0.0.0" {
                self.host.as_str()
            } else {
                ip.as_str()
            };
            resolve_first_addr(target_host, port)?
        };

        let data_stream = TcpStream::connect_timeout(&data_addr, FTP_TIMEOUT)
            .map_err(|e| CoreError::Io(format!("FTP data connect failed: {}", e)))?;
        data_stream.set_read_timeout(Some(FTP_TIMEOUT))?;
        data_stream.set_write_timeout(Some(FTP_TIMEOUT))?;
        let _ = data_stream.set_nodelay(true);
        Ok(data_stream)
    }

    /// 优雅退出控制连接。
    fn quit(mut self) {
        let _ = self.send_cmd("QUIT");
    }
}

/// 测试 FTP 服务器连通性、认证与目标目录可访问性。
pub fn ftp_test_connection(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_dir: &str,
) -> CoreResult<FtpTestResult> {
    let started = Instant::now();
    let mut session = FtpControlSession::connect_and_login(host, port, username, password)?;
    if !remote_dir.trim().is_empty() {
        let _ = session.ensure_and_cwd(remote_dir)?;
    }
    let banner = session.banner.clone();
    session.quit();
    Ok(FtpTestResult {
        ok: true,
        latency_ms: Some(started.elapsed().as_millis() as u64),
        server_banner: Some(banner),
        error: None,
    })
}

/// 使用 256 KiB 流式缓冲将本地文件上传至 FTP 服务器，同步计算 BLAKE3 并上报 64 分片进度。
#[allow(clippy::too_many_arguments)]
pub fn ftp_upload(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_dir: &str,
    local_file_path: &str,
    remote_file_name: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<FtpTransferResult> {
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;

    let local_path = Path::new(local_file_path);
    let file_size = fs::metadata(local_path)?.len();
    let clean_name = sanitize_ftp_filename(remote_file_name)?;

    let mut session = FtpControlSession::connect_and_login(host, port, username, password)?;
    let dir_path = session.ensure_and_cwd(remote_dir)?;
    let data_stream = session.open_passive_data_stream()?;

    let (stor_code, stor_msg) = session.send_cmd(&format!("STOR {}", clean_name))?;
    if stor_code != 150 && stor_code != 125 {
        session.quit();
        return Err(CoreError::Io(format!(
            "FTP STOR rejected ({}): {}",
            stor_code, stor_msg
        )));
    }

    let mut tracker = ProgressTracker::new(file_size, cancel_checker, callback);
    let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, File::open(local_path)?);
    let mut writer = BufWriter::with_capacity(COPY_BUF_SIZE, data_stream);
    let mut hasher = blake3::Hasher::new();
    let mut buf = vec![0u8; COPY_BUF_SIZE];
    let mut transferred: u64 = 0;

    loop {
        tracker.check_cancelled()?;
        let n = reader.read(&mut buf)?;
        if n == 0 {
            break;
        }
        writer.write_all(&buf[..n])?;
        hasher.update(&buf[..n]);
        transferred = transferred.saturating_add(n as u64);
        tracker.advance(n as u64)?;
    }
    writer.flush()?;
    drop(writer);

    let (done_code, done_msg) = session.read_reply()?;
    session.quit();
    if done_code != 226 && done_code != 250 {
        return Err(CoreError::Io(format!(
            "FTP STOR completion error ({}): {}",
            done_code, done_msg
        )));
    }

    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    let blake3_hex = hasher.finalize().to_hex().to_string();
    let remote_full = if dir_path == "/" {
        format!("/{}", clean_name)
    } else {
        format!("{}/{}", dir_path, clean_name)
    };

    Ok(FtpTransferResult {
        ok: true,
        bytes_transferred: Some(transferred),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(transferred, elapsed_ms)),
        blake3: Some(blake3_hex),
        remote_path: Some(remote_full),
        local_path: None,
        error: None,
        cancelled: None,
    })
}

/// 从 FTP 服务器以 256 KiB 流式缓冲下载文件至 `.tmp`，同步计算 BLAKE3 并在完成后原子重命名。
#[allow(clippy::too_many_arguments)]
pub fn ftp_download(
    host: &str,
    port: u16,
    username: &str,
    password: &str,
    remote_dir: &str,
    remote_file_name: &str,
    local_output_path: &str,
    cancel_flag_path: &str,
    callback: &mut dyn ProgressCallback,
) -> CoreResult<FtpTransferResult> {
    if local_output_path.trim().is_empty() {
        return Err(CoreError::InvalidArgument(
            "local_output_path must not be empty".into(),
        ));
    }
    let cancel_checker = CancelChecker::new(cancel_flag_path);
    cancel_checker.check()?;
    let clean_name = sanitize_ftp_filename(remote_file_name)?;

    let out_path = Path::new(local_output_path);
    if let Some(parent) = out_path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent)?;
        }
    }
    let tmp_path = PathBuf::from(format!("{}.tmp", local_output_path));
    let _ = fs::remove_file(&tmp_path);

    let mut session = FtpControlSession::connect_and_login(host, port, username, password)?;
    let _ = session.ensure_and_cwd(remote_dir)?;

    // 可选探测远端文件大小以支撑精确 64 分片进度
    let estimated_size = match session.send_cmd(&format!("SIZE {}", clean_name)) {
        Ok((213, msg)) => msg
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0),
        _ => 0,
    };

    let data_stream = session.open_passive_data_stream()?;
    let (retr_code, retr_msg) = session.send_cmd(&format!("RETR {}", clean_name))?;
    if retr_code != 150 && retr_code != 125 {
        session.quit();
        return Err(CoreError::Io(format!(
            "FTP RETR rejected ({}): {}",
            retr_code, retr_msg
        )));
    }

    let mut tracker = ProgressTracker::new(estimated_size, cancel_checker, callback);
    let download_res: CoreResult<(u64, String)> = (|| {
        let mut reader = BufReader::with_capacity(COPY_BUF_SIZE, data_stream);
        let file = File::create(&tmp_path)?;
        let mut writer = BufWriter::with_capacity(COPY_BUF_SIZE, file);
        let mut hasher = blake3::Hasher::new();
        let mut buf = vec![0u8; COPY_BUF_SIZE];
        let mut transferred: u64 = 0;

        loop {
            tracker.check_cancelled()?;
            let n = reader.read(&mut buf)?;
            if n == 0 {
                break;
            }
            writer.write_all(&buf[..n])?;
            hasher.update(&buf[..n]);
            transferred = transferred.saturating_add(n as u64);
            tracker.advance(n as u64)?;
        }
        writer.flush()?;
        let raw_file = writer
            .into_inner()
            .map_err(|e| CoreError::Io(e.to_string()))?;
        raw_file.sync_all()?;
        Ok((transferred, hasher.finalize().to_hex().to_string()))
    })();

    let (transferred, blake3_hex) = match download_res {
        Ok(v) => v,
        Err(err) => {
            let _ = fs::remove_file(&tmp_path);
            session.quit();
            return Err(err);
        }
    };

    let (done_code, done_msg) = session.read_reply()?;
    session.quit();
    if done_code != 226 && done_code != 250 {
        let _ = fs::remove_file(&tmp_path);
        return Err(CoreError::Io(format!(
            "FTP RETR completion error ({}): {}",
            done_code, done_msg
        )));
    }

    if let Err(err) = atomic_replace_file(&tmp_path, out_path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(err);
    }

    tracker.finish();
    let elapsed_ms = tracker.elapsed_ms();
    Ok(FtpTransferResult {
        ok: true,
        bytes_transferred: Some(transferred),
        elapsed_ms: Some(elapsed_ms),
        avg_speed_bytes_per_sec: Some(compute_avg_speed(transferred, elapsed_ms)),
        blake3: Some(blake3_hex),
        remote_path: None,
        local_path: Some(local_output_path.to_string()),
        error: None,
        cancelled: None,
    })
}

/// 解析主机名与端口为第一个可用 `SocketAddr`。
fn resolve_first_addr(host: &str, port: u16) -> CoreResult<SocketAddr> {
    (host, port)
        .to_socket_addrs()
        .map_err(|e| CoreError::Io(format!("DNS resolve failed for {}:{}: {}", host, port, e)))?
        .next()
        .ok_or_else(|| CoreError::Io(format!("no socket address found for {}:{}", host, port)))
}

/// 解析 RFC 2428 `229 Entering Extended Passive Mode (|||port|)` 响应中的端口号。
fn parse_epsv_port(reply: &str) -> CoreResult<u16> {
    let start = reply
        .find('(')
        .ok_or_else(|| CoreError::Io(format!("invalid EPSV reply: {}", reply)))?;
    let end = reply[start + 1..]
        .find(')')
        .ok_or_else(|| CoreError::Io(format!("invalid EPSV reply: {}", reply)))?;
    let inner = &reply[start + 1..start + 1 + end];
    let delim = inner
        .chars()
        .next()
        .ok_or_else(|| CoreError::Io(format!("empty EPSV tuple: {}", reply)))?;
    let parts: Vec<&str> = inner.split(delim).collect();
    if parts.len() < 4 {
        return Err(CoreError::Io(format!("malformed EPSV tuple: {}", reply)));
    }
    parts[3]
        .parse::<u16>()
        .map_err(|_| CoreError::Io(format!("invalid EPSV port in reply: {}", reply)))
}

/// 解析 RFC 959 `227 Entering Passive Mode (h1,h2,h3,h4,p1,p2)` 响应中的 IP 与端口。
fn parse_pasv_addr(reply: &str) -> CoreResult<(String, u16)> {
    let start = reply
        .find('(')
        .ok_or_else(|| CoreError::Io(format!("invalid PASV reply: {}", reply)))?;
    let end = reply[start + 1..]
        .find(')')
        .ok_or_else(|| CoreError::Io(format!("invalid PASV reply: {}", reply)))?;
    // 按 u8 解析每个八位字节与端口高低字节，严格拒绝 >255 并杜绝 u16 乘法溢出。
    let nums: Vec<u8> = reply[start + 1..start + 1 + end]
        .split(',')
        .map(|s| s.trim().parse::<u8>())
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| CoreError::Io(format!("invalid PASV numbers: {}", reply)))?;
    if nums.len() != 6 {
        return Err(CoreError::Io(format!("malformed PASV tuple: {}", reply)));
    }
    let ip = format!("{}.{}.{}.{}", nums[0], nums[1], nums[2], nums[3]);
    let port = (nums[4] as u16) * 256 + (nums[5] as u16);
    Ok((ip, port))
}

/// 校验 FTP 远端文件名，禁止路径分隔符、控制字符与目录穿越成分。
fn sanitize_ftp_filename(name: &str) -> CoreResult<String> {
    let trimmed = name.trim();
    if trimmed.is_empty()
        || trimmed == "."
        || trimmed == ".."
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains("..")
        || trimmed.contains(['\r', '\n', '\0'])
    {
        return Err(CoreError::PathTraversal(name.to_string()));
    }
    Ok(trimmed.to_string())
}

/// 进程内轻量回环 PASV/EPSV FTP 服务端（供基准测试与单元测试验证真实协议栈）。
///
/// 绑定在 `127.0.0.1:0`，在独立后台线程服务客户端连接，并在 `Drop` 时自动停止与回收线程。
pub(crate) struct LoopbackFtpServer {
    /// 服务端监听端口。
    pub(crate) port: u16,
    /// 停止信号标志。
    stop_flag: Arc<AtomicBool>,
    /// 后台监听线程句柄。
    handle: Option<JoinHandle<()>>,
}

impl LoopbackFtpServer {
    /// 在 `127.0.0.1:0` 启动绑定至指定根目录的回环 FTP 服务端。
    pub(crate) fn start(root_dir: PathBuf) -> CoreResult<Self> {
        fs::create_dir_all(&root_dir)?;
        let listener = TcpListener::bind("127.0.0.1:0")?;
        let port = listener.local_addr()?.port();
        listener.set_nonblocking(true)?;
        let stop_flag = Arc::new(AtomicBool::new(false));
        let stop_clone = Arc::clone(&stop_flag);

        let handle = thread::spawn(move || {
            while !stop_clone.load(Ordering::Relaxed) {
                match listener.accept() {
                    Ok((stream, _)) => {
                        let root_copy = root_dir.clone();
                        let _ = stream.set_nonblocking(false);
                        let _ = stream.set_nodelay(true);
                        let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
                        let _ = stream.set_write_timeout(Some(Duration::from_secs(10)));
                        thread::spawn(move || {
                            let _ = handle_loopback_ftp_client(stream, root_copy);
                        });
                    }
                    Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(5));
                    }
                    Err(_) => break,
                }
            }
        });

        Ok(Self {
            port,
            stop_flag,
            handle: Some(handle),
        })
    }
}

impl Drop for LoopbackFtpServer {
    /// 关闭后台回环 FTP 服务端线程。
    fn drop(&mut self) {
        self.stop_flag.store(true, Ordering::Relaxed);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

/// 处理单个回环 FTP 客户端会话（支持 `USER/PASS/TYPE/CWD/MKD/SIZE/EPSV/PASV/STOR/RETR/QUIT`）。
fn handle_loopback_ftp_client(stream: TcpStream, root_dir: PathBuf) -> std::io::Result<()> {
    let mut writer = stream.try_clone()?;
    let mut reader = BufReader::new(stream);
    let mut cwd = root_dir.clone();
    let mut data_listener: Option<TcpListener> = None;

    writer.write_all(b"220 CrateBackup Loopback FTP Ready\r\n")?;
    writer.flush()?;

    let mut line = String::new();
    loop {
        line.clear();
        if reader.read_line(&mut line)? == 0 {
            break;
        }
        let trimmed = line.trim_end_matches(['\r', '\n']);
        let (verb, arg) = match trimmed.find(' ') {
            Some(idx) => (trimmed[..idx].to_ascii_uppercase(), trimmed[idx + 1..].trim()),
            None => (trimmed.to_ascii_uppercase(), ""),
        };

        match verb.as_str() {
            "USER" => writer.write_all(b"331 Password required\r\n")?,
            "PASS" => writer.write_all(b"230 Logged in\r\n")?,
            "TYPE" => writer.write_all(b"200 Binary mode enabled\r\n")?,
            "PWD" => writer.write_all(b"257 \"/\"\r\n")?,
            "CWD" => {
                if arg == "/" || arg.is_empty() {
                    cwd = root_dir.clone();
                    writer.write_all(b"250 CWD ok\r\n")?;
                } else {
                    let next = cwd.join(arg);
                    if next.is_dir() {
                        cwd = next;
                        writer.write_all(b"250 CWD ok\r\n")?;
                    } else {
                        writer.write_all(b"550 Directory not found\r\n")?;
                    }
                }
            }
            "MKD" => {
                let target = cwd.join(arg);
                if fs::create_dir_all(&target).is_ok() {
                    writer.write_all(b"257 Directory created\r\n")?;
                } else {
                    writer.write_all(b"550 Failed to create directory\r\n")?;
                }
            }
            "SIZE" => {
                let target = cwd.join(arg);
                if let Ok(meta) = fs::metadata(&target) {
                    writer.write_all(format!("213 {}\r\n", meta.len()).as_bytes())?;
                } else {
                    writer.write_all(b"550 File not found\r\n")?;
                }
            }
            "EPSV" => {
                let dl = TcpListener::bind("127.0.0.1:0")?;
                let p = dl.local_addr()?.port();
                data_listener = Some(dl);
                writer.write_all(
                    format!("229 Entering Extended Passive Mode (|||{}|)\r\n", p).as_bytes(),
                )?;
            }
            "PASV" => {
                let dl = TcpListener::bind("127.0.0.1:0")?;
                let p = dl.local_addr()?.port();
                data_listener = Some(dl);
                writer.write_all(
                    format!(
                        "227 Entering Passive Mode (127,0,0,1,{},{})\r\n",
                        p / 256,
                        p % 256
                    )
                    .as_bytes(),
                )?;
            }
            "STOR" => {
                if let Some(dl) = data_listener.take() {
                    writer.write_all(b"150 Opening data connection\r\n")?;
                    writer.flush()?;
                    let (mut ds, _) = dl.accept()?;
                    let _ = ds.set_nodelay(true);
                    let mut out = BufWriter::with_capacity(COPY_BUF_SIZE, File::create(cwd.join(arg))?);
                    let mut buf = vec![0u8; COPY_BUF_SIZE];
                    loop {
                        let n = ds.read(&mut buf)?;
                        if n == 0 {
                            break;
                        }
                        out.write_all(&buf[..n])?;
                    }
                    out.flush()?;
                    writer.write_all(b"226 Transfer complete\r\n")?;
                } else {
                    writer.write_all(b"425 Use PASV/EPSV first\r\n")?;
                }
            }
            "RETR" => {
                if let Some(dl) = data_listener.take() {
                    let target = cwd.join(arg);
                    if let Ok(mut src) = File::open(&target) {
                        writer.write_all(b"150 Opening data connection\r\n")?;
                        writer.flush()?;
                        let (mut ds, _) = dl.accept()?;
                        let _ = ds.set_nodelay(true);
                        let mut buf = vec![0u8; COPY_BUF_SIZE];
                        loop {
                            let n = src.read(&mut buf)?;
                            if n == 0 {
                                break;
                            }
                            ds.write_all(&buf[..n])?;
                        }
                        ds.flush()?;
                        drop(ds);
                        writer.write_all(b"226 Transfer complete\r\n")?;
                    } else {
                        writer.write_all(b"550 File not found\r\n")?;
                    }
                } else {
                    writer.write_all(b"425 Use PASV/EPSV first\r\n")?;
                }
            }
            "QUIT" => {
                writer.write_all(b"221 Bye\r\n")?;
                writer.flush()?;
                break;
            }
            _ => writer.write_all(b"502 Command not implemented\r\n")?,
        }
        writer.flush()?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    /// 验证畸形多字节 UTF-8 FTP 响应不会触发切片 panic，而是返回结构化 I/O 错误。
    #[test]
    fn read_reply_handles_malformed_utf8_without_panic() {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().unwrap().port();
        let srv = thread::spawn(move || {
            if let Ok((mut s, _)) = listener.accept() {
                let _ = s.write_all("1中\r\n".as_bytes());
                let _ = s.flush();
            }
        });
        let stream = TcpStream::connect(("127.0.0.1", port)).expect("connect");
        let writer = stream.try_clone().expect("clone");
        let mut session = FtpControlSession {
            reader: BufReader::new(stream),
            writer,
            host: "127.0.0.1".to_string(),
            banner: String::new(),
        };
        let err = session.read_reply().expect_err("malformed reply must fail");
        assert!(matches!(err, CoreError::Io(_)));
        let _ = srv.join();
    }

    /// 验证 PASV 字节范围校验拒绝越界八位组并杜绝端口溢出，同时拒绝 CRLF/NUL 注入。
    #[test]
    fn parse_pasv_and_crlf_guards() {
        assert_eq!(
            parse_pasv_addr("227 Entering Passive Mode (127,0,0,1,19,136)").unwrap(),
            ("127.0.0.1".to_string(), 5000)
        );
        assert!(parse_pasv_addr("227 Entering Passive Mode (256,0,0,1,19,136)").is_err());
        assert!(parse_pasv_addr("227 Entering Passive Mode (127,0,0,1,300,1)").is_err());
        assert!(reject_ftp_crlf("user\r\nQUIT", "username").is_err());
        assert!(reject_ftp_crlf("pass\nDELE a", "password").is_err());
        assert!(sanitize_ftp_filename("bad\0name").is_err());
        assert!(sanitize_ftp_filename("bad\r\nSTOR evil").is_err());
    }
}
