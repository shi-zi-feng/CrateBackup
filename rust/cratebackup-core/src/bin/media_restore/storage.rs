//! 使用目录描述符恢复共享存储文件，防止特权进程跟随归档或目标中的符号链接。

use std::collections::{HashMap, HashSet};
use std::fs::File;
use std::io::{self, Read, Seek, SeekFrom};
use std::path::{Component, Path};

use cratebackup_core::error::{CoreError, CoreResult};
use cratebackup_core::progress::CancelChecker;
use rustix::fd::OwnedFd;
use rustix::fs::{
    fchmod, fchown, fstat, linkat, mkdirat, openat, renameat_with, statat, unlinkat, AtFlags, Dir,
    FileType, Gid, Mode, OFlags, RenameFlags, Uid, CWD,
};
use rustix::io::Errno;
use serde::Deserialize;

pub(super) mod root_files;

/// 表示 Root 相册恢复中实际发布与内容完全一致而跳过的文件数。
///
/// 第一个值为已发布的新文件数量，第二个值为与目标文件夹现有内容一致而跳过的数量。
pub(super) type RestoreSummary = (usize, usize);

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
/// @param raw 应用发来的 UTF-8 JSON 请求。
/// @param on_published 每个新文件原子发布后接收其共享存储相对路径的回调；重复跳过项不会触发回调。
/// @return 已发布的新文件数量与内容重复跳过数量组成的摘要。
/// @throws CoreError 当请求无效、文件读写失败、回调失败或协作式取消时返回错误；此前已发布文件保留。
///
/// 路径校验、摘要比较和文件复制在当前线程同步执行。只在相同目标目录且字节长度相同的文件之间
/// 比较完整 BLAKE3 摘要，避免把同一媒体在不同相册文件夹中的有意副本合并。
pub(super) fn restore(
    raw: &str,
    on_published: impl FnMut(&str) -> io::Result<()>,
) -> CoreResult<RestoreSummary> {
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

/// 校验待恢复路径、跳过同目录中的字节级重复媒体，并以固定缓冲区同步发布其余文件。
///
/// @param source 已解包媒体载荷的绝对目录。
/// @param target 当前 Android 用户的共享存储绝对目录。
/// @param paths 已按用户选择筛选出的归档相对路径。
/// @param cancel 按块检查的协作式取消状态。
/// @param on_published 每个成功发布文件的相对路径回调。
/// @return 已新增发布数量与相同字节内容跳过数量。
/// @throws CoreError 当路径不安全、文件读取或发布失败、回调失败或任务取消时返回错误。
///
/// 任何路径校验失败都会在目标写入前拒绝。摘要索引在一次恢复期间按目标目录和文件长度复用，
/// 发布失败或取消时关闭描述符并清理当前未发布的临时文件。
fn restore_files(
    source: &Path,
    target: &Path,
    paths: &[String],
    cancel: &CancelChecker,
    mut on_published: impl FnMut(&str) -> io::Result<()>,
) -> CoreResult<RestoreSummary> {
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
    let mut digests_by_folder_and_size: HashMap<(String, u64), HashSet<[u8; 32]>> = HashMap::new();
    let mut restored = 0usize;
    let mut skipped = 0usize;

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
        let digest_key = (parent.to_owned(), metadata.len());
        let source_digest = file_digest(&mut input, cancel)?;
        input.seek(SeekFrom::Start(0))?;
        if !digests_by_folder_and_size.contains_key(&digest_key) {
            // 文件长度先缩小候选范围，完整摘要再确认相等，防止误跳过同大小的不同媒体。
            let existing_digests = collect_existing_digests(&to, metadata.len(), cancel)?;
            digests_by_folder_and_size.insert(digest_key.clone(), existing_digests);
        }
        let known_digests = digests_by_folder_and_size
            .get_mut(&digest_key)
            .expect("刚刚初始化的文件夹摘要索引必须存在");
        if known_digests.contains(&source_digest) {
            skipped += 1;
            continue;
        }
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
        restored += 1;
        known_digests.insert(source_digest);
        if parent.is_empty() {
            on_published(&published)?;
        } else {
            on_published(&format!("{parent}/{published}"))?;
        }
    }
    Ok((restored, skipped))
}

/// 读取目标文件夹中长度相同的普通文件，并建立可复用的 BLAKE3 内容摘要集合。
///
/// @param directory 已通过目录描述符安全打开的共享存储目标文件夹。
/// @param expected_size 当前归档媒体的字节长度，只摘要长度相等的文件。
/// @param cancel 逐条目录项和逐缓冲区检查的取消状态。
/// @return 相同长度候选文件的 BLAKE3 摘要集合，读取错误或取消时返回错误。
/// @throws CoreError 当目录无法读取、文件流读取失败或任务取消时返回错误。
fn collect_existing_digests(
    directory: &OwnedFd,
    expected_size: u64,
    cancel: &CancelChecker,
) -> CoreResult<HashSet<[u8; 32]>> {
    let mut digests = HashSet::new();
    for entry in fs_result(Dir::read_from(directory))? {
        cancel.check()?;
        let entry = fs_result(entry)?;
        let name = entry.file_name();
        if matches!(name.to_bytes(), b"." | b"..") {
            continue;
        }
        match statat(directory, name, AtFlags::SYMLINK_NOFOLLOW) {
            Ok(metadata)
                if FileType::from_raw_mode(metadata.st_mode) == FileType::RegularFile
                    && metadata.st_size.max(0) as u64 == expected_size => {}
            Ok(_) | Err(Errno::NOENT) => continue,
            Err(error) => return fs_result(Err(error)),
        }
        let existing = fs_result(openat(
            directory,
            name,
            OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
            Mode::empty(),
        ))?;
        let mut existing = File::from(existing);
        digests.insert(file_digest(&mut existing, cancel)?);
    }
    Ok(digests)
}

/// 计算文件的 BLAKE3 摘要，供同一目标文件夹与相同长度的媒体内容去重。
///
/// @param input 调用方安全打开的普通文件；读取后文件位置停在末尾，发布前应复位。
/// @param cancel 按照固定缓冲区检查的取消状态。
/// @return 文件完整内容的 32 字节 BLAKE3 摘要。
/// @throws CoreError 当文件读取失败或任务取消时返回错误。
fn file_digest(input: &mut File, cancel: &CancelChecker) -> CoreResult<[u8; 32]> {
    let mut source_buffer = vec![0; COPY_BUFFER_BYTES];
    let mut hasher = blake3::Hasher::new();
    loop {
        cancel.check()?;
        let source_read = input.read(&mut source_buffer)?;
        if source_read == 0 {
            return Ok(*hasher.finalize().as_bytes());
        }
        hasher.update(&source_buffer[..source_read]);
    }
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

#[cfg(all(test, any(target_os = "linux", target_os = "android")))]
mod tests {
    use std::fs;
    use std::os::unix::fs::symlink;

    use tempfile::tempdir;

    use super::*;

    /// 验证相同字节的媒体只保留一份、不同字节的同名文件通过改名保留，并防止符号链接越界。
    #[test]
    fn restores_nested_media_skips_identical_bytes_and_keeps_changed_names() {
        let source = tempdir().unwrap();
        let target = tempdir().unwrap();
        let unrelated = tempdir().unwrap();
        let picture = "Pictures/图集/a.jpg";
        let same_picture = "Pictures/图集/另一名称.jpg";
        let clip = "DCIM/Camera/b.mp4";
        fs::create_dir_all(source.path().join("Pictures/图集")).unwrap();
        fs::create_dir_all(source.path().join("DCIM/Camera")).unwrap();
        fs::create_dir_all(target.path().join("Pictures/图集")).unwrap();
        fs::write(source.path().join(picture), b"picture").unwrap();
        fs::write(source.path().join(same_picture), b"picture").unwrap();
        fs::write(source.path().join(clip), b"clip").unwrap();
        fs::write(target.path().join(picture), b"changed").unwrap();

        let mut published = Vec::new();
        let summary = restore_files(
            source.path(),
            target.path(),
            &[picture.into(), same_picture.into(), clip.into()],
            &CancelChecker::new(""),
            |path| {
                published.push(path.to_owned());
                Ok(())
            },
        )
        .unwrap();
        assert_eq!(summary, (2, 1));
        assert_eq!(published, ["Pictures/图集/a (1).jpg", clip]);
        assert_eq!(fs::read(target.path().join(picture)).unwrap(), b"changed");
        assert_eq!(
            fs::read(target.path().join(&published[0])).unwrap(),
            b"picture"
        );
        assert_eq!(fs::read(target.path().join(clip)).unwrap(), b"clip");

        let mut published_again = Vec::new();
        let summary = restore_files(
            source.path(),
            target.path(),
            &[picture.into(), same_picture.into(), clip.into()],
            &CancelChecker::new(""),
            |path| {
                published_again.push(path.to_owned());
                Ok(())
            },
        )
        .unwrap();
        assert_eq!(summary, (0, 3));
        assert!(published_again.is_empty());
        assert!(!target.path().join("Pictures/图集/a (2).jpg").exists());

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
