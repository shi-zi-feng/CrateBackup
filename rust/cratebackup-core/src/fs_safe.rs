//! 跨平台安全文件系统与有界读取辅助模块。
//!
//! 集中收口以下底层安全边界：
//! - 还原与删除时的防符号链接逃逸操作（Android/Linux 端使用 `openat(..., OFlags::NOFOLLOW)` 与
//!   `unlinkat` 目录描述符遍历消除 TOCTOU；其他平台逐级执行 `symlink_metadata()` 校验）；
//! - 面向清单、增量索引、CDC 快照与控制通道行的有界读取，避免异常载荷触发 OOM。

use std::fs::{self, File};
use std::io::{self, BufRead, Read};
use std::path::{Component, Path};

use crate::error::{CoreError, CoreResult};

/// 归档内置 `manifest.json` 的最大允许读取字节数（16 MiB）。
pub(crate) const MAX_MANIFEST_BYTES: u64 = 16 * 1024 * 1024;

/// 增量索引与 `incremental_delta.json` 的最大允许读取字节数（64 MiB）。
pub(crate) const MAX_DELTA_BYTES: u64 = 64 * 1024 * 1024;

/// CDC 快照元数据 JSON 的最大允许读取字节数（128 MiB）。
pub(crate) const MAX_CDC_SNAPSHOT_BYTES: u64 = 128 * 1024 * 1024;

/// HTTP/FTP 控制通道单行响应的最大允许字节数（16 KiB）。
pub(crate) const MAX_CONTROL_LINE_BYTES: usize = 16 * 1024;

/// 以字节上限从输入流读取全部内容，保留底层 `io::Error` 类型（供解密与解码层区分取消、认证失败与损坏）。
///
/// # 参数
/// - `reader`: 待读取的底层流。
/// - `max_bytes`: 允许的最大字节数上限。
/// - `label`: 诊断错误中使用的脱敏数据名称（不含敏感内容）。
pub(crate) fn read_bounded_io<R: Read>(
    reader: R,
    max_bytes: u64,
    label: &str,
) -> io::Result<Vec<u8>> {
    let limit = max_bytes.saturating_add(1);
    let mut buf = Vec::new();
    reader.take(limit).read_to_end(&mut buf)?;
    if buf.len() as u64 > max_bytes {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            format!("{} exceeds maximum allowed size ({} bytes)", label, max_bytes),
        ));
    }
    Ok(buf)
}

/// 以字节上限从输入流读取全部内容，超限时返回 `CoreError::InvalidArchive`。
///
/// # 参数
/// - `reader`: 待读取的底层流。
/// - `max_bytes`: 允许的最大字节数上限。
/// - `label`: 诊断错误中使用的脱敏数据名称（不含敏感内容）。
pub(crate) fn read_bounded<R: Read>(
    reader: R,
    max_bytes: u64,
    label: &str,
) -> CoreResult<Vec<u8>> {
    read_bounded_io(reader, max_bytes, label).map_err(|err| {
        if err.kind() == io::ErrorKind::InvalidData {
            CoreError::InvalidArchive(err.to_string())
        } else {
            CoreError::from(err)
        }
    })
}

/// 在给定字节上限内读取本地常规文件，提前拒绝超大文件以防内存耗尽。
///
/// # 参数
/// - `path`: 待读取的文件路径。
/// - `max_bytes`: 允许的最大文件大小（字节）。
/// - `label`: 诊断错误中使用的脱敏名称。
pub(crate) fn read_file_bounded(path: &Path, max_bytes: u64, label: &str) -> CoreResult<Vec<u8>> {
    let file = File::open(path)?;
    let meta = file.metadata()?;
    if meta.len() > max_bytes {
        return Err(CoreError::InvalidArchive(format!(
            "{} exceeds maximum allowed size ({} bytes)",
            label, max_bytes
        )));
    }
    read_bounded(file, max_bytes, label)
}

/// 从带缓冲读取器读取单行 UTF-8 文本，并严格限制最大字节数防止恶意无换行输入耗尽内存。
///
/// # 参数
/// - `reader`: 行缓冲读取器。
/// - `out`: 输出字符串缓冲（调用前会被清空）。
/// - `max_bytes`: 单行允许的最大字节数。
///
/// # 返回
/// 实际读取的字节数（返回 `0` 表示遇到 EOF）；超限或非 UTF-8 返回 `io::ErrorKind::InvalidData`。
pub(crate) fn read_line_bounded<R: BufRead>(
    reader: &mut R,
    out: &mut String,
    max_bytes: usize,
) -> io::Result<usize> {
    out.clear();
    let mut raw = Vec::new();
    let mut total = 0usize;
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            break;
        }
        let newline_pos = available.iter().position(|&b| b == b'\n');
        let take = newline_pos.map_or(available.len(), |pos| pos + 1);
        total = total.saturating_add(take);
        if total > max_bytes {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "control line exceeds maximum allowed length",
            ));
        }
        raw.extend_from_slice(&available[..take]);
        reader.consume(take);
        if newline_pos.is_some() {
            break;
        }
    }
    if total == 0 {
        return Ok(0);
    }
    let text = String::from_utf8(raw)
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "control line is not valid UTF-8"))?;
    *out = text;
    Ok(total)
}

/// 逐段安全创建相对目录，禁止跟随 `root` 内部的任何符号链接。
///
/// # 参数
/// - `root`: 已存在的还原目标根目录（允许根目录自身或其祖先路径包含系统符号链接）。
/// - `rel`: 已通过 `sanitize_relative_path` 校验的相对目录路径。
#[cfg(any(target_os = "android", target_os = "linux"))]
pub(crate) fn ensure_dir_no_symlink(root: &Path, rel: &Path) -> CoreResult<()> {
    let root_fd = open_root_dir(root)?;
    let _ = open_or_create_dir_no_follow(&root_fd, rel)?;
    Ok(())
}

/// 在 `root` 下逐段安全创建相对父目录并创建/截断常规文件，原子拒绝任何符号链接或非普通文件。
///
/// # 参数
/// - `root`: 已存在的还原目标根目录。
/// - `rel`: 已通过 `sanitize_relative_path` 校验的相对文件路径。
#[cfg(any(target_os = "android", target_os = "linux"))]
pub(crate) fn create_file_no_symlink(root: &Path, rel: &Path) -> CoreResult<File> {
    use rustix::fs::{openat, statat, AtFlags, FileType, Mode, OFlags};
    use rustix::io::Errno;

    let file_name = rel
        .file_name()
        .ok_or_else(|| CoreError::PathTraversal(rel.to_string_lossy().to_string()))?;
    let parent_rel = rel.parent().unwrap_or_else(|| Path::new(""));
    let root_fd = open_root_dir(root)?;
    let parent_fd = open_or_create_dir_no_follow(&root_fd, parent_rel)?;

    // 若目标名已存在且为符号链接或非普通文件，立即拒绝写入以防覆盖外部目标或阻塞在 FIFO。
    match statat(&parent_fd, file_name, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(stat) => {
            if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
                return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
            }
        }
        Err(Errno::NOENT) => {}
        Err(err) => return Err(io::Error::from(err).into()),
    }

    let fd = openat(
        &parent_fd,
        file_name,
        OFlags::WRONLY | OFlags::CREATE | OFlags::TRUNC | OFlags::NOFOLLOW | OFlags::CLOEXEC,
        Mode::from_raw_mode(0o644),
    )
    .map_err(|err| {
        if err == Errno::LOOP {
            CoreError::PathTraversal(rel.to_string_lossy().to_string())
        } else {
            CoreError::from(io::Error::from(err))
        }
    })?;
    let file = File::from(fd);
    if !file.metadata()?.is_file() {
        return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
    }
    Ok(file)
}

/// 在 `root` 下安全删除相对路径对应的常规文件，禁止跟随路径上或末尾的符号链接。
///
/// # 返回
/// 实际删除了常规文件返回 `Ok(true)`；目标不存在或不是常规文件返回 `Ok(false)`；
/// 若祖先目录为符号链接则返回 `CoreError::PathTraversal`。
#[cfg(any(target_os = "android", target_os = "linux"))]
pub(crate) fn remove_file_no_symlink(root: &Path, rel: &Path) -> CoreResult<bool> {
    use rustix::fs::{statat, unlinkat, AtFlags, FileType};
    use rustix::io::Errno;

    let file_name = match rel.file_name() {
        Some(name) => name,
        None => return Ok(false),
    };
    let parent_rel = rel.parent().unwrap_or_else(|| Path::new(""));
    let root_fd = match open_root_dir_existing(root)? {
        Some(fd) => fd,
        None => return Ok(false),
    };
    let Some(parent_fd) = open_existing_dir_no_follow(&root_fd, parent_rel)? else {
        return Ok(false);
    };
    match statat(&parent_fd, file_name, AtFlags::SYMLINK_NOFOLLOW) {
        Ok(stat) => {
            if FileType::from_raw_mode(stat.st_mode) != FileType::RegularFile {
                return Ok(false);
            }
        }
        Err(Errno::NOENT) => return Ok(false),
        Err(err) => return Err(io::Error::from(err).into()),
    }
    match unlinkat(&parent_fd, file_name, AtFlags::empty()) {
        Ok(()) => Ok(true),
        Err(Errno::NOENT) => Ok(false),
        Err(err) => Err(io::Error::from(err).into()),
    }
}

/// 在 Linux/Android 上打开还原根目录（允许根目录祖先路径为系统符号链接，如 `/data/data`）。
#[cfg(any(target_os = "android", target_os = "linux"))]
fn open_root_dir(root: &Path) -> CoreResult<rustix::fd::OwnedFd> {
    use rustix::fs::{openat, Mode, OFlags, CWD};
    fs::create_dir_all(root)?;
    openat(
        CWD,
        root,
        OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
    )
    .map_err(|err| CoreError::from(io::Error::from(err)))
}

/// 仅打开已存在的还原根目录；若目录不存在返回 `Ok(None)`。
#[cfg(any(target_os = "android", target_os = "linux"))]
fn open_root_dir_existing(root: &Path) -> CoreResult<Option<rustix::fd::OwnedFd>> {
    use rustix::fs::{openat, Mode, OFlags, CWD};
    use rustix::io::Errno;
    match openat(
        CWD,
        root,
        OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
    ) {
        Ok(fd) => Ok(Some(fd)),
        Err(Errno::NOENT) => Ok(None),
        Err(err) => Err(CoreError::from(io::Error::from(err))),
    }
}

/// 基于 `root_fd` 逐段打开或创建子目录，所有段均强制携带 `OFlags::NOFOLLOW`。
#[cfg(any(target_os = "android", target_os = "linux"))]
fn open_or_create_dir_no_follow(
    root_fd: &rustix::fd::OwnedFd,
    rel: &Path,
) -> CoreResult<rustix::fd::OwnedFd> {
    use rustix::fs::{mkdirat, openat, Mode, OFlags};
    use rustix::io::Errno;

    let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    let mut current = openat(root_fd, ".", flags, Mode::empty())
        .map_err(|err| CoreError::from(io::Error::from(err)))?;
    for comp in rel.components() {
        let Component::Normal(name) = comp else {
            return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
        };
        current = match openat(&current, name, flags, Mode::empty()) {
            Ok(fd) => fd,
            Err(Errno::NOENT) => {
                match mkdirat(&current, name, Mode::from_raw_mode(0o755)) {
                    Ok(()) | Err(Errno::EXIST) => {}
                    Err(err) => return Err(io::Error::from(err).into()),
                }
                openat(&current, name, flags, Mode::empty()).map_err(|err| {
                    if err == Errno::LOOP || err == Errno::NOTDIR {
                        CoreError::PathTraversal(rel.to_string_lossy().to_string())
                    } else {
                        CoreError::from(io::Error::from(err))
                    }
                })?
            }
            Err(Errno::LOOP) | Err(Errno::NOTDIR) => {
                return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
            }
            Err(err) => return Err(io::Error::from(err).into()),
        };
    }
    Ok(current)
}

/// 基于 `root_fd` 逐段打开已存在的子目录；遇到 `ENOENT` 返回 `Ok(None)`，遇到符号链接拒绝逃逸。
#[cfg(any(target_os = "android", target_os = "linux"))]
fn open_existing_dir_no_follow(
    root_fd: &rustix::fd::OwnedFd,
    rel: &Path,
) -> CoreResult<Option<rustix::fd::OwnedFd>> {
    use rustix::fs::{openat, Mode, OFlags};
    use rustix::io::Errno;

    let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    let mut current = openat(root_fd, ".", flags, Mode::empty())
        .map_err(|err| CoreError::from(io::Error::from(err)))?;
    for comp in rel.components() {
        let Component::Normal(name) = comp else {
            return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
        };
        current = match openat(&current, name, flags, Mode::empty()) {
            Ok(fd) => fd,
            Err(Errno::NOENT) => return Ok(None),
            Err(Errno::LOOP) | Err(Errno::NOTDIR) => {
                return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
            }
            Err(err) => return Err(io::Error::from(err).into()),
        };
    }
    Ok(Some(current))
}

/// 非 Linux 平台回退：逐段通过 `symlink_metadata()` 校验并创建相对目录，禁止跟随符号链接。
#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub(crate) fn ensure_dir_no_symlink(root: &Path, rel: &Path) -> CoreResult<()> {
    fs::create_dir_all(root)?;
    let mut current = root.to_path_buf();
    for comp in rel.components() {
        let Component::Normal(name) = comp else {
            return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
        };
        current.push(name);
        match fs::symlink_metadata(&current) {
            Ok(meta) => {
                if meta.file_type().is_symlink() || !meta.is_dir() {
                    return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
                }
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                fs::create_dir(&current)?;
            }
            Err(err) => return Err(err.into()),
        }
    }
    Ok(())
}

/// 非 Linux 平台回退：逐段校验父目录及目标自身非符号链接后创建/截断常规文件。
#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub(crate) fn create_file_no_symlink(root: &Path, rel: &Path) -> CoreResult<File> {
    let parent_rel = rel.parent().unwrap_or_else(|| Path::new(""));
    ensure_dir_no_symlink(root, parent_rel)?;
    let file_name = rel
        .file_name()
        .ok_or_else(|| CoreError::PathTraversal(rel.to_string_lossy().to_string()))?;
    let dest = root.join(parent_rel).join(file_name);
    match fs::symlink_metadata(&dest) {
        Ok(meta) => {
            if meta.file_type().is_symlink() || !meta.is_file() {
                return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
            }
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => {}
        Err(err) => return Err(err.into()),
    }
    std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .open(&dest)
        .map_err(Into::into)
}

/// 非 Linux 平台回退：逐段校验祖先非符号链接，仅当末尾为常规文件时执行删除。
#[cfg(not(any(target_os = "android", target_os = "linux")))]
pub(crate) fn remove_file_no_symlink(root: &Path, rel: &Path) -> CoreResult<bool> {
    let Some(file_name) = rel.file_name() else {
        return Ok(false);
    };
    let parent_rel = rel.parent().unwrap_or_else(|| Path::new(""));
    let mut current = root.to_path_buf();
    if !current.exists() {
        return Ok(false);
    }
    for comp in parent_rel.components() {
        let Component::Normal(name) = comp else {
            return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
        };
        current.push(name);
        match fs::symlink_metadata(&current) {
            Ok(meta) => {
                if meta.file_type().is_symlink() {
                    return Err(CoreError::PathTraversal(rel.to_string_lossy().to_string()));
                }
                if !meta.is_dir() {
                    return Ok(false);
                }
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => return Ok(false),
            Err(err) => return Err(err.into()),
        }
    }
    current.push(file_name);
    match fs::symlink_metadata(&current) {
        Ok(meta) => {
            if meta.file_type().is_symlink() || !meta.is_file() {
                return Ok(false);
            }
            fs::remove_file(&current)?;
            Ok(true)
        }
        Err(err) if err.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(err) => Err(err.into()),
    }
}
