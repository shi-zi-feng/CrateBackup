//! CBK1 归档容器头格式与流式 ChaCha20-Poly1305 加解密模块。
//!
//! 容器布局如下：
//! - 魔数：4 字节固定为 `CBK1`
//! - 标志位：1 字节（`bit 0 = 0x01` 表示已启用加密，其余位保留为 0）
//! - 若未加密：紧随其后即为原始 zstd 压缩的 tar 字节流
//! - 若已加密：
//!   - 32 字节随机盐值（salt）
//!   - 12 字节随机基础随机数（base_nonce）
//!   - 若干个加密分帧，每帧结构为：
//!     - `ct_len: u32`（小端，含 16 字节 Poly1305 标签的密文长度）
//!     - `is_final: u8`（`0` 表示后续仍有帧，`1` 表示最终结束帧）
//!     - `ciphertext: [u8; ct_len]`
//!
//! 每帧使用独立的 `chunk_nonce = base_nonce ^ (chunk_index as le u64)` 与关联数据
//! `AAD = "CBK1" || flags || chunk_index_le || is_final`，既可防止分帧重排，
//! 也可在解密结束时严格检测归档截断攻击。

use std::io::{self, Read, Write};

use chacha20poly1305::aead::{Aead, Payload};
use chacha20poly1305::{ChaCha20Poly1305, KeyInit, Nonce};
use rand::rngs::OsRng;
use rand::RngCore;

use crate::error::{is_io_cancelled_error, CoreError, CoreResult};

/// CBK1 归档魔数前缀。
pub const CBK1_MAGIC: [u8; 4] = *b"CBK1";

/// 标志位：启用 ChaCha20-Poly1305 流式加密。
pub const FLAG_ENCRYPTED: u8 = 0x01;

/// 盐值长度（字节）。
pub const SALT_LEN: usize = 32;

/// ChaCha20-Poly1305 Nonce 长度（字节）。
pub const NONCE_LEN: usize = 12;

/// Poly1305 认证标签长度（字节）。
const AEAD_TAG_LEN: usize = 16;

/// 每个加密分帧的最大明文块大小（256 KiB，降低系统调用与 AEAD 分帧开销）。
const PLAINTEXT_CHUNK_SIZE: usize = 256 * 1024;

/// 单个加密分帧允许的最大密文长度（防止恶意损坏头导致超大内存分配）。
const MAX_CIPHERTEXT_FRAME_LEN: usize = PLAINTEXT_CHUNK_SIZE + AEAD_TAG_LEN + 1024;

/// 密钥派生域分离上下文标识。
const KDF_CONTEXT: &str = "CrateBackup CBK1 ChaCha20Poly1305 Key v1";

/// 密钥派生迭代轮数（兼顾移动端性能与抗离线暴力破解强度）。
const KDF_ITERATIONS: u32 = 32_768;

/// 已解析的 CBK1 归档头部元数据。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ArchiveHeader {
    /// 标志位字节。
    pub flags: u8,
    /// 若已加密，保存 32 字节随机盐值；明文模式为 `None`。
    pub salt: Option<[u8; SALT_LEN]>,
    /// 若已加密，保存 12 字节基础 Nonce；明文模式为 `None`。
    pub base_nonce: Option<[u8; NONCE_LEN]>,
}

impl ArchiveHeader {
    /// 构造明文模式的 CBK1 头部。
    pub fn plain() -> Self {
        Self {
            flags: 0,
            salt: None,
            base_nonce: None,
        }
    }

    /// 构造加密模式的 CBK1 头部，并使用操作系统安全随机源生成盐值与基础 Nonce。
    pub fn encrypted_random() -> Self {
        let mut salt = [0u8; SALT_LEN];
        let mut base_nonce = [0u8; NONCE_LEN];
        OsRng.fill_bytes(&mut salt);
        OsRng.fill_bytes(&mut base_nonce);
        Self {
            flags: FLAG_ENCRYPTED,
            salt: Some(salt),
            base_nonce: Some(base_nonce),
        }
    }

    /// 判断归档头是否标记为加密模式。
    pub fn is_encrypted(&self) -> bool {
        (self.flags & FLAG_ENCRYPTED) != 0
    }

    /// 将 CBK1 头部序列化写入目标输出流。
    pub fn write_to<W: Write>(&self, writer: &mut W) -> CoreResult<()> {
        writer.write_all(&CBK1_MAGIC)?;
        writer.write_all(&[self.flags])?;
        if self.is_encrypted() {
            let salt = self
                .salt
                .ok_or_else(|| CoreError::Internal("encrypted header missing salt".to_string()))?;
            let nonce = self
                .base_nonce
                .ok_or_else(|| CoreError::Internal("encrypted header missing nonce".to_string()))?;
            writer.write_all(&salt)?;
            writer.write_all(&nonce)?;
        }
        Ok(())
    }

    /// 从输入流读取并校验 CBK1 头部。
    ///
    /// 若魔数不匹配、保留标志位非零或文件提前结束，返回 `CoreError::InvalidArchive`；
    /// 若底层流因用户取消而中断，保留 `CoreError::Cancelled` 语义。
    pub fn read_from<R: Read>(reader: &mut R) -> CoreResult<Self> {
        let map_header_err = |err: io::Error, msg: &str| -> CoreError {
            if is_io_cancelled_error(&err) {
                CoreError::Cancelled
            } else {
                CoreError::InvalidArchive(msg.into())
            }
        };

        let mut magic = [0u8; 4];
        reader
            .read_exact(&mut magic)
            .map_err(|e| map_header_err(e, "truncated or unreadable CBK1 magic"))?;
        if magic != CBK1_MAGIC {
            return Err(CoreError::InvalidArchive(
                "invalid archive magic header (expected CBK1)".into(),
            ));
        }

        let mut flag_buf = [0u8; 1];
        reader
            .read_exact(&mut flag_buf)
            .map_err(|e| map_header_err(e, "truncated CBK1 flags"))?;
        let flags = flag_buf[0];
        if (flags & !FLAG_ENCRYPTED) != 0 {
            return Err(CoreError::InvalidArchive(format!(
                "unsupported CBK1 flags: 0x{:02x}",
                flags
            )));
        }

        if (flags & FLAG_ENCRYPTED) != 0 {
            let mut salt = [0u8; SALT_LEN];
            let mut base_nonce = [0u8; NONCE_LEN];
            reader
                .read_exact(&mut salt)
                .map_err(|e| map_header_err(e, "truncated CBK1 salt"))?;
            reader
                .read_exact(&mut base_nonce)
                .map_err(|e| map_header_err(e, "truncated CBK1 nonce"))?;
            Ok(Self {
                flags,
                salt: Some(salt),
                base_nonce: Some(base_nonce),
            })
        } else {
            Ok(Self {
                flags,
                salt: None,
                base_nonce: None,
            })
        }
    }
}

/// 从用户 UTF-8 口令与 32 字节随机盐值派生 32 字节对称加密密钥。
///
/// 采用域分离的 `blake3::derive_key` 初始化，再叠加多轮 `blake3::keyed_hash` 迭代拉伸，
/// 全纯 Rust 实现且无额外 C 依赖。调用方不得将口令或派生密钥输出至日志。
pub fn derive_key(passphrase: &str, salt: &[u8; SALT_LEN]) -> [u8; 32] {
    let pass_bytes = passphrase.as_bytes();
    let mut material = Vec::with_capacity(pass_bytes.len() + SALT_LEN + 4);
    material.extend_from_slice(&(pass_bytes.len() as u32).to_le_bytes());
    material.extend_from_slice(pass_bytes);
    material.extend_from_slice(salt);

    let mut key = blake3::derive_key(KDF_CONTEXT, &material);
    for round in 0..KDF_ITERATIONS {
        let mut input = [0u8; SALT_LEN + 4];
        input[..SALT_LEN].copy_from_slice(salt);
        input[SALT_LEN..].copy_from_slice(&round.to_le_bytes());
        key = *blake3::keyed_hash(&key, &input).as_bytes();
    }
    key
}

/// 为指定分片序号计算唯一的 12 字节 ChaCha20-Poly1305 Nonce。
///
/// 将 `chunk_index` 的 8 字节小端编码与 `base_nonce[4..12]` 按位异或，确保同一次归档内
/// 每个分帧绝不复用 Nonce。
fn derive_chunk_nonce(base_nonce: &[u8; NONCE_LEN], chunk_index: u64) -> [u8; NONCE_LEN] {
    let mut nonce = *base_nonce;
    let idx_bytes = chunk_index.to_le_bytes();
    for i in 0..8 {
        nonce[4 + i] ^= idx_bytes[i];
    }
    nonce
}

/// 构造单个加密分帧的关联认证数据（AAD），绑定魔数、标志位、分片序号与结束标志。
fn build_frame_aad(flags: u8, chunk_index: u64, is_final: u8) -> [u8; 14] {
    let mut aad = [0u8; 14];
    aad[0..4].copy_from_slice(&CBK1_MAGIC);
    aad[4] = flags;
    aad[5..13].copy_from_slice(&chunk_index.to_le_bytes());
    aad[13] = is_final;
    aad
}

/// 分帧流式 ChaCha20-Poly1305 加密写入器。
///
/// 内部缓冲明文至 256 KiB 后自动封装为一个独立认证分帧写入底层流；调用 `finish()` 时
/// 强制写出带有 `is_final = 1` 标记的终结帧，以供解密端检测截断篡改。
pub struct EncryptingWriter<W: Write> {
    /// 底层输出流。
    inner: W,
    /// 已初始化的 ChaCha20-Poly1305 加密器实例。
    cipher: ChaCha20Poly1305,
    /// 容器标志位，用于生成 AAD。
    flags: u8,
    /// 基础 Nonce。
    base_nonce: [u8; NONCE_LEN],
    /// 下一个待写入分帧的序号。
    chunk_index: u64,
    /// 明文累积缓冲区。
    buffer: Vec<u8>,
    /// 是否已完成终结帧写入。
    finished: bool,
}

impl<W: Write> EncryptingWriter<W> {
    /// 创建加密写入器。
    ///
    /// # 参数
    /// - `inner`: 已写入 CBK1 头部的底层输出流。
    /// - `key`: 通过 `derive_key` 派生的 32 字节密钥。
    /// - `flags`: CBK1 标志位。
    /// - `base_nonce`: CBK1 头部中的 12 字节基础 Nonce。
    pub fn new(inner: W, key: &[u8; 32], flags: u8, base_nonce: [u8; NONCE_LEN]) -> Self {
        let cipher = ChaCha20Poly1305::new(key.into());
        Self {
            inner,
            cipher,
            flags,
            base_nonce,
            chunk_index: 0,
            buffer: Vec::with_capacity(PLAINTEXT_CHUNK_SIZE),
            finished: false,
        }
    }

    /// 将当前缓冲区加密并作为一个分帧写入底层流。
    fn flush_frame(&mut self, is_final: bool) -> io::Result<()> {
        let final_flag: u8 = if is_final { 1 } else { 0 };
        let nonce_bytes = derive_chunk_nonce(&self.base_nonce, self.chunk_index);
        let aad = build_frame_aad(self.flags, self.chunk_index, final_flag);
        let ciphertext = self
            .cipher
            .encrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: &self.buffer,
                    aad: &aad,
                },
            )
            .map_err(|_| io::Error::new(io::ErrorKind::Other, "AEAD encryption failed"))?;

        let ct_len = ciphertext.len() as u32;
        self.inner.write_all(&ct_len.to_le_bytes())?;
        self.inner.write_all(&[final_flag])?;
        self.inner.write_all(&ciphertext)?;
        self.buffer.clear();
        self.chunk_index = self.chunk_index.wrapping_add(1);
        Ok(())
    }

    /// 结束加密流，写出最终的 `is_final = 1` 认证分帧并返回底层写入器。
    pub fn finish(mut self) -> io::Result<W> {
        if !self.finished {
            self.flush_frame(true)?;
            self.finished = true;
        }
        self.inner.flush()?;
        Ok(self.inner)
    }
}

impl<W: Write> Write for EncryptingWriter<W> {
    /// 写入明文字节，满 256 KiB 时自动加密并落盘为一个非终结分帧。
    fn write(&mut self, mut buf: &[u8]) -> io::Result<usize> {
        if self.finished {
            return Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "cannot write to finished EncryptingWriter",
            ));
        }
        let total = buf.len();
        while !buf.is_empty() {
            let space = PLAINTEXT_CHUNK_SIZE - self.buffer.len();
            let take = space.min(buf.len());
            self.buffer.extend_from_slice(&buf[..take]);
            buf = &buf[take..];
            if self.buffer.len() == PLAINTEXT_CHUNK_SIZE {
                self.flush_frame(false)?;
            }
        }
        Ok(total)
    }

    /// 刷新底层输出流（注意：不会提前发出终结帧，终结帧由 `finish()` 负责）。
    fn flush(&mut self) -> io::Result<()> {
        self.inner.flush()
    }
}

/// 分帧流式 ChaCha20-Poly1305 解密读取器。
///
/// 逐帧读取密文并校验 Poly1305 标签与 AAD；任何字节篡改、口令错误、分帧重排或截断
/// 都会立即返回 `io::ErrorKind::InvalidData` 错误，绝不向外吐出未认证明文。
pub struct DecryptingReader<R: Read> {
    /// 底层密文输入流。
    inner: R,
    /// ChaCha20-Poly1305 解密器实例。
    cipher: ChaCha20Poly1305,
    /// 容器标志位。
    flags: u8,
    /// 基础 Nonce。
    base_nonce: [u8; NONCE_LEN],
    /// 下一个预期读取的分帧序号。
    chunk_index: u64,
    /// 当前已认证明文缓冲。
    plaintext: Vec<u8>,
    /// 当前明文缓冲的已读偏移。
    offset: usize,
    /// 是否已收到 `is_final = 1` 的终结帧。
    eof_reached: bool,
}

impl<R: Read> DecryptingReader<R> {
    /// 创建解密读取器。
    pub fn new(inner: R, key: &[u8; 32], flags: u8, base_nonce: [u8; NONCE_LEN]) -> Self {
        let cipher = ChaCha20Poly1305::new(key.into());
        Self {
            inner,
            cipher,
            flags,
            base_nonce,
            chunk_index: 0,
            plaintext: Vec::new(),
            offset: 0,
            eof_reached: false,
        }
    }

    /// 读取并认证下一帧密文；若在收到终结帧后存在多余尾随字节，则判定为归档篡改。
    fn read_next_frame(&mut self) -> io::Result<bool> {
        if self.eof_reached {
            return Ok(false);
        }

        let mut header_buf = [0u8; 5];
        self.inner.read_exact(&mut header_buf).map_err(|err| {
            // 保留底层用户取消信号，避免上层把取消错误误报为认证失败。
            if is_io_cancelled_error(&err) {
                err
            } else {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "unexpected EOF before final encrypted frame",
                )
            }
        })?;

        let ct_len = u32::from_le_bytes([
            header_buf[0],
            header_buf[1],
            header_buf[2],
            header_buf[3],
        ]) as usize;
        let is_final = header_buf[4];

        if ct_len < AEAD_TAG_LEN || ct_len > MAX_CIPHERTEXT_FRAME_LEN {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid encrypted frame length",
            ));
        }
        if is_final != 0 && is_final != 1 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "invalid encrypted frame finality flag",
            ));
        }

        let mut ciphertext = vec![0u8; ct_len];
        self.inner.read_exact(&mut ciphertext).map_err(|err| {
            if is_io_cancelled_error(&err) {
                err
            } else {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "truncated encrypted frame payload",
                )
            }
        })?;

        let nonce_bytes = derive_chunk_nonce(&self.base_nonce, self.chunk_index);
        let aad = build_frame_aad(self.flags, self.chunk_index, is_final);
        let decrypted = self
            .cipher
            .decrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: &ciphertext,
                    aad: &aad,
                },
            )
            .map_err(|_| {
                io::Error::new(
                    io::ErrorKind::PermissionDenied,
                    "AEAD authentication failed (wrong passphrase or corrupted archive)",
                )
            })?;

        self.chunk_index = self.chunk_index.wrapping_add(1);
        self.plaintext = decrypted;
        self.offset = 0;

        if is_final == 1 {
            // 校验终结帧之后不存在多余尾随垃圾字节
            let mut trailing = [0u8; 1];
            match self.inner.read(&mut trailing) {
                Ok(0) => {
                    self.eof_reached = true;
                }
                Ok(_) => {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "unexpected trailing bytes after final encrypted frame",
                    ));
                }
                Err(e) => return Err(e),
            }
        }
        Ok(true)
    }

    /// 排空剩余未读数据以完成整条加密流的认证校验（供 verify 流程使用）。
    pub fn drain_to_end(&mut self) -> io::Result<()> {
        let mut sink = [0u8; 8192];
        while self.read(&mut sink)? > 0 {}
        Ok(())
    }
}

impl<R: Read> Read for DecryptingReader<R> {
    /// 读取已认证的明文字节；内部按帧按需解密。
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if buf.is_empty() {
            return Ok(0);
        }
        loop {
            if self.offset < self.plaintext.len() {
                let avail = self.plaintext.len() - self.offset;
                let take = avail.min(buf.len());
                buf[..take].copy_from_slice(&self.plaintext[self.offset..self.offset + take]);
                self.offset += take;
                return Ok(take);
            }
            if !self.read_next_frame()? {
                return Ok(0);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::error::io_cancelled_error;

    /// 模拟在读取指定字节数后返回取消错误的输入流。
    struct CancelAfterReader {
        /// 取消前允许透传的预设字节。
        prefix: Vec<u8>,
        /// 当前读取游标。
        pos: usize,
    }

    impl Read for CancelAfterReader {
        /// 在预设前缀耗尽后返回 `io_cancelled_error()`。
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if self.pos >= self.prefix.len() {
                return Err(io_cancelled_error());
            }
            let take = (self.prefix.len() - self.pos).min(buf.len());
            buf[..take].copy_from_slice(&self.prefix[self.pos..self.pos + take]);
            self.pos += take;
            Ok(take)
        }
    }

    /// 验证加密流读取帧头与帧体阶段遇到取消错误时原样透传取消语义，不被映射为认证失败。
    #[test]
    fn decrypting_reader_propagates_cancel_in_header_and_payload() {
        let key = [0x11u8; 32];
        let nonce = [0x22u8; NONCE_LEN];

        // 帧头读取即取消
        let mut dec_hdr = DecryptingReader::new(
            CancelAfterReader {
                prefix: Vec::new(),
                pos: 0,
            },
            &key,
            FLAG_ENCRYPTED,
            nonce,
        );
        let err_hdr = dec_hdr.read(&mut [0u8; 16]).expect_err("expected cancel");
        assert!(is_io_cancelled_error(&err_hdr));
        assert!(CoreError::from(err_hdr).is_cancelled());

        // 帧头完整（密文长度 32，is_final = 1），帧体读取中途取消
        let mut partial_frame = Vec::new();
        partial_frame.extend_from_slice(&32u32.to_le_bytes());
        partial_frame.push(1);
        partial_frame.extend_from_slice(&[0u8; 8]);
        let mut dec_body = DecryptingReader::new(
            CancelAfterReader {
                prefix: partial_frame,
                pos: 0,
            },
            &key,
            FLAG_ENCRYPTED,
            nonce,
        );
        let err_body = dec_body.read(&mut [0u8; 16]).expect_err("expected cancel");
        assert!(is_io_cancelled_error(&err_body));
        assert!(CoreError::from(err_body).is_cancelled());
    }
}
