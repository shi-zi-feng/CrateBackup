//! 使用目录描述符恢复共享存储文件，防止特权进程跟随归档或目标中的符号链接。

use std::fs::File;
use std::io;
use std::path::{Component, Path};

use cratebackup_core::error::{CoreError, CoreResult};
use cratebackup_core::progress::CancelChecker;
use rustix::fd::OwnedFd;
use rustix::fs::{
    fchmod, fchown, fstat, linkat, mkdirat, openat, renameat_with, unlinkat, AtFlags, Gid, Mode,
    OFlags, RenameFlags, Uid, CWD,
};
use rustix::io::Errno;
use serde::Deserialize;

pub(super) mod root_files;

/// 同步媒体文件流复制时复用的缓冲区大小。
const COPY_BUFFER_BYTES: usize = 256 * 1024;

/// 来自应用私有临时文件的媒体恢复请求。
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    /// 解包后的照片或视频目录，父路径由应用解析，整个路径仍按无符号链接方式打开。
    source_dir: String,
    /// 归档媒体分类，限制源目录后缀为 photos 或 videos。
    kind: String,
    /// 当前应用所属的 Android 用户 ID，用于定位本用户的共享存储。
    user_id: u32,
    /// 应用已按恢复选项过滤过的归档相对文件路径。
    relative_paths: Vec<String>,
    /// 应用创建的协作式取消标志文件路径。
    cancel_flag_path: String,
}

/// 同步恢复一类媒体，并用回调逐个报告供 Android 扫描的相对文件路径。
///
/// raw 为应用发来的 UTF-8 JSON。回调在文件原子发布后执行。失败或取消时终止操作，已发布文件保留。
pub(super) fn restore(
    raw: &str,
    on_published: impl FnMut(&str) -> io::Result<()>,
) -> CoreResult<()> {
    let request: Request = serde_json::from_str(raw)?;
    let source = Path::new(&request.source_dir);
    if !matches!(request.kind.as_str(), "photos" | "videos")
        || !source.ends_with(Path::new("extended/gallery").join(&request.kind))
        || !source.is_absolute()
    {
        return Err(CoreError::InvalidArgument("相册载荷目录无效".into()));
    }
    let cancel = CancelChecker::new(&request.cancel_flag_path);
    cancel.check()?;

    // 共享存储直写使用当前用户的底层目录，扫描事件仅回传相对路径，由 Android 还原为可见路径。
    let target = format!("/data/media/{}", request.user_id);
    restore_files(
        source,
        Path::new(&target),
        &request.relative_paths,
        &cancel,
        on_published,
    )
}

/// 校验待恢复路径后，以固定缓冲区同步复制文件到指定存储根目录。
///
/// source 与 target 必须为绝对目录。paths 为选定的相对路径，cancel 指定取消信号，on_published 接收已落盘的相对路径。
/// 无效路径在任何写入前拒绝；复制失败或取消时关闭描述符并清理当前未发布文件。
fn restore_files(
    source: &Path,
    target: &Path,
    paths: &[String],
    cancel: &CancelChecker,
    mut on_published: impl FnMut(&str) -> io::Result<()>,
) -> CoreResult<()> {
    let paths = paths
        .iter()
        .map(|path| {
            super::split_media_path(path)
                .ok_or_else(|| CoreError::InvalidArgument("相册含不安全的恢复路径".into()))
        })
        .collect::<CoreResult<Vec<_>>>()?;
    let source = open_storage_root(source)?;
    let target = open_storage_root(target)?;
    let stat = fs_result(fstat(&target))?;
    let owner = (Uid::from_raw(stat.st_uid), Gid::from_raw(stat.st_gid));
    let mut buffer = vec![0; COPY_BUFFER_BYTES];

    for (parent, name) in paths {
        cancel.check()?;
        let from = open_directory(&source, Path::new(parent), None)?;
        let input = fs_result(openat(
            &from,
            name,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        ))?;
        let mut input = File::from(input);
        let metadata = input.metadata()?;
        if !metadata.is_file() {
            return Err(CoreError::InvalidArgument("相册载荷含非普通文件".into()));
        }
        let to = open_directory(&target, Path::new(parent), Some(owner))?;
        let published = publish_file(
            &mut input,
            &metadata,
            &to,
            name,
            owner,
            Mode::from_raw_mode(0o664),
            &mut buffer,
            cancel,
            10_000,
        )?
            .ok_or_else(|| CoreError::Io("相册文件重名过多".into()))?;
        if parent.is_empty() {
            on_published(&published)?;
        } else {
            on_published(&format!("{parent}/{published}"))?;
        }
    }
    Ok(())
}

/// 从系统根目录逐段打开给定绝对路径，同步返回持有目录的描述符。
///
/// 所有段都禁止跟随符号链接；目录不存在或不可访问时返回 I/O 错误。
pub(super) fn open_storage_root(path: &Path) -> CoreResult<OwnedFd> {
    let root = fs_result(openat(
        CWD,
        "/",
        OFlags::RDONLY | OFlags::DIRECTORY | OFlags::CLOEXEC,
        Mode::empty(),
    ))?;
    let relative = path
        .strip_prefix("/")
        .map_err(|_| CoreError::InvalidArgument("存储根目录必须使用绝对路径".into()))?;
    open_directory(&root, relative, None)
}

/// 以 root 描述符为边界逐段打开 relative，可按 owner 与默认共享存储权限（`0o775`）创建缺少的目标父目录。
///
/// 返回目标目录描述符。源目录不得新建，且每一段均禁止跟随符号链接。
/// 并发创建目录时重用对方已经创建的目录，避免修改已有目录的属主。
pub(super) fn open_directory(
    root: &OwnedFd,
    relative: &Path,
    owner: Option<(Uid, Gid)>,
) -> CoreResult<OwnedFd> {
    open_directory_with_mode(root, relative, owner, Mode::from_raw_mode(0o775))
}

/// 以 root 描述符为边界逐段打开 relative，可按指定属主与权限模式创建缺少的父目录。
///
/// 暂存到应用私有目录时应传入 `0o700`，发布到共享存储时传入 `0o775`。
pub(super) fn open_directory_with_mode(
    root: &OwnedFd,
    relative: &Path,
    owner: Option<(Uid, Gid)>,
    dir_mode: Mode,
) -> CoreResult<OwnedFd> {
    let flags = OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::CLOEXEC;
    let mut current = fs_result(openat(root, ".", flags, Mode::empty()))?;
    for component in relative.components() {
        let Component::Normal(name) = component else {
            return Err(CoreError::InvalidArgument("恢复目录含非法路径段".into()));
        };
        let opened = openat(&current, name, flags, Mode::empty());
        current = match (opened, owner) {
            (Err(Errno::NOENT), Some((uid, gid))) => {
                let created = match mkdirat(&current, name, dir_mode) {
                    Ok(()) => true,
                    Err(Errno::EXIST) => false,
                    Err(error) => return fs_result(Err(error)),
                };
                let directory = fs_result(openat(&current, name, flags, Mode::empty()))?;
                if created {
                    fs_result(fchown(&directory, Some(uid), Some(gid)))?;
                    fs_result(fchmod(&directory, dir_mode))?;
                }
                directory
            }
            (opened, _) => fs_result(opened)?,
        };
    }
    Ok(current)
}

/// 将 input 写入目标目录的隐藏临时文件，校验长度并原子发布。
///
/// metadata 提供原始长度和时间戳，owner 来自目标目录，file_mode 指定发布权限（私有暂存区 `0o600`、共享存储 `0o664`），
/// buffer 由调用方跨文件复用。max_candidates 为 1 时同名文件直接跳过，更多候选名允许追加序号。
/// 返回实际名称或无可用名称。取消、无可用名称或 I/O 失败时清理尚未发布的临时文件。
#[allow(clippy::too_many_arguments)]
pub(super) fn publish_file(
    input: &mut File,
    metadata: &std::fs::Metadata,
    target: &OwnedFd,
    name: &str,
    owner: (Uid, Gid),
    file_mode: Mode,
    buffer: &mut [u8],
    cancel: &CancelChecker,
    max_candidates: u32,
) -> CoreResult<Option<String>> {
    let temp_name = format!(".cratebackup-{:016x}.tmp", rand::random::<u64>());
    let output = fs_result(openat(
        target,
        temp_name.as_str(),
        OFlags::WRONLY | OFlags::CREATE | OFlags::EXCL | OFlags::NOFOLLOW | OFlags::CLOEXEC,
        Mode::from_raw_mode(0o600),
    ))?;
    let mut output = File::from(output);
    let result = (|| {
        let copied = super::copy_checked(input, &mut output, buffer, || cancel.check())?;
        if copied != metadata.len() {
            return Err(CoreError::Io("相册恢复字节数校验失败".into()));
        }
        fs_result(fchown(&output, Some(owner.0), Some(owner.1)))?;
        fs_result(fchmod(&output, file_mode))?;
        if let Ok(time) = metadata.modified() {
            // 未提供 EXIF 拍摄时间时，系统可用文件时间作为图库排序依据。
            output.set_modified(time)?;
        }
        output.sync_all()?;
        for index in 0..max_candidates {
            cancel.check()?;
            let candidate = if index == 0 {
                name.to_owned()
            } else {
                super::collision_name(name, index)
            };
            // 原子禁止覆盖，避免并行恢复或图库刚创建同名文件时丢失现有数据。
            match renameat_with(
                target,
                temp_name.as_str(),
                target,
                candidate.as_str(),
                RenameFlags::NOREPLACE,
            ) {
                Ok(()) => return Ok(Some(candidate)),
                Err(Errno::EXIST) => continue,
                // 部分旧内核或 FUSE/sdcardfs 挂载不支持 RENAME_NOREPLACE，降级到同样原子且防覆盖的 linkat+unlinkat。
                Err(Errno::INVAL | Errno::NOSYS | Errno::OPNOTSUPP) => {
                    match linkat(
                        target,
                        temp_name.as_str(),
                        target,
                        candidate.as_str(),
                        AtFlags::empty(),
                    ) {
                        Ok(()) => {
                            let _ = unlinkat(target, temp_name.as_str(), AtFlags::empty());
                            return Ok(Some(candidate));
                        }
                        Err(Errno::EXIST) => continue,
                        Err(error) => return fs_result(Err(error)),
                    }
                }
                Err(error) => return fs_result(Err(error)),
            }
        }
        Ok(None)
    })();
    if !matches!(result, Ok(Some(_))) {
        let _ = unlinkat(target, temp_name.as_str(), AtFlags::empty());
    }
    result
}

/// 将底层文件系统返回值转换为核心错误，保留系统错误类型且不拼接媒体文件路径。
pub(super) fn fs_result<T>(result: rustix::io::Result<T>) -> CoreResult<T> {
    result.map_err(|error| CoreError::from(io::Error::from(error)))
}

#[cfg(all(test, target_os = "linux"))]
mod tests {
    use std::fs;
    use std::os::unix::fs::symlink;

    use tempfile::tempdir;

    use super::*;

    /// 验证图库层级与相同文件名均被保留，并防止通过目标符号链接写到其它目录。
    #[test]
    fn restores_nested_files_without_overwriting_or_following_symlinks() {
        let source = tempdir().unwrap();
        let target = tempdir().unwrap();
        let unrelated = tempdir().unwrap();
        let picture = "Pictures/图集/a.jpg";
        let clip = "DCIM/Camera/b.mp4";
        fs::create_dir_all(source.path().join("Pictures/图集")).unwrap();
        fs::create_dir_all(source.path().join("DCIM/Camera")).unwrap();
        fs::create_dir_all(target.path().join("Pictures/图集")).unwrap();
        fs::write(source.path().join(picture), b"picture").unwrap();
        fs::write(source.path().join(clip), b"clip").unwrap();
        fs::write(target.path().join(picture), b"existing").unwrap();

        let mut published = Vec::new();
        restore_files(
            source.path(),
            target.path(),
            &[picture.into(), clip.into()],
            &CancelChecker::new(""),
            |path| {
                published.push(path.to_owned());
                Ok(())
            },
        )
        .unwrap();
        assert_eq!(published, ["Pictures/图集/a (1).jpg", clip]);
        assert_eq!(fs::read(target.path().join(picture)).unwrap(), b"existing");
        assert_eq!(
            fs::read(target.path().join(&published[0])).unwrap(),
            b"picture"
        );
        assert_eq!(fs::read(target.path().join(clip)).unwrap(), b"clip");

        fs::create_dir_all(source.path().join("outside")).unwrap();
        fs::write(source.path().join("outside/a.jpg"), b"picture").unwrap();
        symlink(unrelated.path(), target.path().join("outside")).unwrap();
        assert!(restore_files(
            source.path(),
            target.path(),
            &["outside/a.jpg".into()],
            &CancelChecker::new(""),
            |_| Ok(())
        )
        .is_err());
        assert!(fs::read_dir(unrelated.path()).unwrap().next().is_none());
    }
}
