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
    /// 判断当前错误是否由用户取消任务触发。
    ///
    /// 返回 `true` 表示任务被主动取消，调用方应据此设置返回 JSON 中的 `cancelled: true`。
    pub fn is_cancelled(&self) -> bool {
        matches!(self, CoreError::Cancelled)
    }
}

impl fmt::Display for CoreError {
    /// 将错误格式化为面向调用方的简洁诊断文本（不包含任何口令或敏感内容）。
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            CoreError::Io(msg) => write!(f, "I/O error: {}", msg),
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
    /// 若底层错误包装了 `CoreError::Cancelled`，则保留取消语义以免误判为普通 I/O 异常。
    fn from(err: std::io::Error) -> Self {
        if err.kind() == std::io::ErrorKind::Interrupted && err.to_string() == "cancelled" {
            return CoreError::Cancelled;
        }
        CoreError::Io(err.to_string())
    }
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
