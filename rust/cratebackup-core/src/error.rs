//! 核心错误类型定义。
//!
//! 将 I/O、参数校验、归档格式、加解密认证、哈希校验与取消信号统一收口为结构化错误，
//! 确保所有错误消息均不泄露口令或敏感宿主数据，并可在 JNI 边界安全转换为 JSON。

use std::fmt;

/// 核心引擎统一结果类型别名。
pub type CoreResult<T> = Result<T, CoreError>;

/// CrateBackup 核心引擎错误枚举。
#[derive(Debug)]
pub enum CoreError {
    /// 文件系统或流式 I/O 错误。
    Io(String),
    /// 已观察到的备份源发生变化。保存完整归档键供重扫核对，面向用户展示时才脱敏。
    SourceUnstable(String),
    /// 调用方传入了无效参数（例如空路径或数组长度不匹配）。
    InvalidArgument(String),
    /// 归档头魔数、帧格式、压缩流或 tar 结构损坏。
    InvalidArchive(String),
    /// 加密归档缺少口令、口令错误或 AEAD 认证标签校验失败（防篡改）。
    AuthFailed(String),
    /// 归档文件整体 BLAKE3 校验和与预期值不一致。
    ChecksumMismatch {
        /// 调用方提供的期望 BLAKE3 十六进制摘要。
        expected: String,
        /// 实际计算得到的 BLAKE3 十六进制摘要。
        actual: String,
    },
    /// 用户通过取消标志文件主动中止了当前备份或恢复任务。
    Cancelled,
    /// 检测到目录穿越路径（如包含 `..` 或绝对根路径），已拒绝写入。
    PathTraversal(String),
    /// UTF-8 解码失败（例如损坏的 `manifest.json`）。
    Utf8(String),
    /// JSON 序列化或反序列化失败。
    Json(String),
    /// 内部未预期错误或跨边界 panic 捕获。
    Internal(String),
}

impl CoreError {
    /// 保存已观察源的归档相对路径，用于重扫时精确核对；不访问磁盘，不修改调用方的路径。
    pub(crate) fn source_unstable(archive_path: &str) -> Self {
        Self::SourceUnstable(archive_path.to_owned())
    }

    /// 分类已观察源路径的查询错误：明确路径的缺失允许重扫，其他 I/O 或取消错误按原语义返回。
    /// 参数为该源的归档键和文件系统错误，此函数不接收输出侧或首次打开显式输入的错误。
    pub(crate) fn observed_source_io(archive_path: &str, err: std::io::Error) -> Self {
        if !archive_path.is_empty() && err.kind() == std::io::ErrorKind::NotFound {
            Self::source_unstable(archive_path)
        } else {
            Self::io_with_path(archive_path, err)
        }
    }

    /// 判断当前错误是否由用户取消任务触发。
    ///
    /// 返回 `true` 表示任务被主动取消，调用方应据此设置返回 JSON 中的 `cancelled: true`。
    pub fn is_cancelled(&self) -> bool {
        matches!(self, CoreError::Cancelled)
    }

    /// 构造携带脱敏相对路径的 I/O 错误；若底层错误为取消信号则保留 `CoreError::Cancelled`。
    ///
    /// # 参数
    /// - `relative_path`: 归档内或脱敏后的相对路径（不包含宿主机敏感绝对前缀或口令）。
    /// - `err`: 原始标准库 I/O 错误。
    pub(crate) fn io_with_path(relative_path: &str, err: std::io::Error) -> Self {
        if is_io_cancelled_error(&err) {
            return CoreError::Cancelled;
        }
        let clean_path = sanitize_error_path(relative_path);
        if clean_path.is_empty() {
            CoreError::Io(err.to_string())
        } else {
            CoreError::Io(format!("{}: {}", clean_path, err))
        }
    }
}

/// 对写入错误消息的相对路径进行脱敏与规范化处理。
///
/// 统一将反斜杠转换为 `/`，剔除前导 `/` 与非法控制字符，并截断超长路径以防日志膨胀。
fn sanitize_error_path(raw: &str) -> String {
    let cleaned: String = raw
        .replace('\\', "/")
        .trim_start_matches('/')
        .chars()
        .filter(|c| !c.is_control())
        .collect();
    if cleaned.len() > 240 {
        let truncated: String = cleaned.chars().take(240).collect();
        format!("{}...", truncated)
    } else {
        cleaned
    }
}

impl fmt::Display for CoreError {
    /// 将错误格式化为面向调用方的简洁诊断文本（不包含任何口令或敏感内容）。
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CoreError::Io(msg) => write!(f, "I/O error: {}", msg),
            CoreError::SourceUnstable(path) => {
                write!(f, "备份期间源文件发生变化：{}", sanitize_error_path(path))
            }
            CoreError::InvalidArgument(msg) => write!(f, "Invalid argument: {}", msg),
            CoreError::InvalidArchive(msg) => write!(f, "Invalid archive: {}", msg),
            CoreError::AuthFailed(msg) => write!(f, "Authentication failed: {}", msg),
            CoreError::ChecksumMismatch { expected, actual } => {
                write!(
                    f,
                    "BLAKE3 checksum mismatch: expected {}, actual {}",
                    expected, actual
                )
            }
            CoreError::Cancelled => write!(f, "cancelled"),
            CoreError::PathTraversal(path) => {
                write!(f, "Unsafe archive entry path rejected: {}", path)
            }
            CoreError::Utf8(msg) => write!(f, "UTF-8 decode error: {}", msg),
            CoreError::Json(msg) => write!(f, "JSON error: {}", msg),
            CoreError::Internal(msg) => write!(f, "Internal error: {}", msg),
        }
    }
}

impl std::error::Error for CoreError {}

impl From<std::io::Error> for CoreError {
    /// 将标准库 `std::io::Error` 转换为 `CoreError::Io`。
    ///
    /// 若底层错误包装了 `CoreError::Cancelled`（使用非 `Interrupted` 的 `ErrorKind::Other` 以避免被
    /// `std::io::copy` / `read_exact` 误当作 `EINTR` 无限重试），则保留取消语义以免误判为普通 I/O 异常。
    fn from(err: std::io::Error) -> Self {
        if is_io_cancelled_error(&err) {
            return CoreError::Cancelled;
        }
        CoreError::Io(err.to_string())
    }
}

/// 构造用于中断流式 `Read`/`Write` 管线的标准取消 I/O 错误。
///
/// 必须使用 `std::io::ErrorKind::Other` 而非 `ErrorKind::Interrupted`：
/// Rust 标准库 `std::io::copy` 与 `Read::read_exact` 会对 `ErrorKind::Interrupted` 无限重试，
/// 若取消错误返回 `Interrupted` 将导致 `tar::Builder::append_data` 在取消瞬间陷入死循环。
pub(crate) fn io_cancelled_error() -> std::io::Error {
    std::io::Error::new(std::io::ErrorKind::Other, CoreError::Cancelled)
}

/// 判断 `std::io::Error` 是否表示由用户取消信号触发的中断。
///
/// 优先通过错误载荷 `downcast_ref::<CoreError>()` 精准识别，同时兼容旧版字符串标记。
pub(crate) fn is_io_cancelled_error(err: &std::io::Error) -> bool {
    if err
        .get_ref()
        .and_then(|inner| inner.downcast_ref::<CoreError>())
        .is_some_and(CoreError::is_cancelled)
    {
        return true;
    }
    (err.kind() == std::io::ErrorKind::Other || err.kind() == std::io::ErrorKind::Interrupted)
        && err.to_string() == "cancelled"
}

impl From<std::string::FromUtf8Error> for CoreError {
    /// 将 UTF-8 字节转字符串错误转换为 `CoreError::Utf8`。
    fn from(err: std::string::FromUtf8Error) -> Self {
        CoreError::Utf8(err.to_string())
    }
}

impl From<serde_json::Error> for CoreError {
    /// 将 `serde_json::Error` 转换为 `CoreError::Json`。
    fn from(err: serde_json::Error) -> Self {
        CoreError::Json(err.to_string())
    }
}
