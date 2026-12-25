//! 通过目录描述符读取和还原当前用户共享存储中经用户选择的目录。

use std::fs::File;
use std::path::Path;

use cratebackup_core::error::{CoreError, CoreResult};
use cratebackup_core::progress::CancelChecker;
use rustix::fd::OwnedFd;
use rustix::fs::{fstat, openat, statat, AtFlags, Dir, FileType, Gid, Mode, OFlags, Uid};
use rustix::io::Errno;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use super::{fs_result, open_directory, open_storage_root, publish_file, COPY_BUFFER_BYTES};

/// 应用私有任务文件。特权共享存储路径由用户 ID 决定，任务不接受外部目标路径。
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Request {
    /// 操作类型，可为 list、stage 或 restore。
    operation: String,
    /// 发起任务的 Android 用户 ID。
    user_id: u32,
    /// 按绝对路径定位的应用私有暂存或解包载荷目录。
    #[serde(default)]
    payload_dir: String,
    /// 相对于共享存储根的已选来源目录。
    #[serde(default)]
    base_path: String,
    /// 待备份的来源目录直属项名称。
    #[serde(default)]
    names: Vec<String>,
    /// 待恢复的相对路径及类型。
    #[serde(default)]
    entries: Vec<RestoreEntry>,
    /// 可选的取消标志文件。
    cancel_flag_path: String,
}

/// 共享存储目录内返回给界面的普通文件与目录元数据。
#[derive(Serialize)]
struct ListedEntry {
    /// 包含扩展名的原始文件名。
    name: String,
    /// 表示当前条目是可递归打包的目录。
    directory: bool,
    /// 普通文件的已知长度，目录为零。
    size: i64,
}

/// 已在应用中解包并检查过的共享存储条目。
#[derive(Deserialize)]
struct RestoreEntry {
    /// 相对于所选目录的路径。
    path: String,
    /// 为真时创建目录，为假时恢复普通文件。
    directory: bool,
}

/// 执行同步目录任务。只能访问当前用户共享存储根目录内的路径。
///
/// raw 是 UTF-8 JSON；列举返回直属项目，暂存返回状态，恢复返回计数及已发布路径。I/O 错误或取消由调用方收敛成结果。
pub(in crate::media_restore) fn run(raw: &str) -> CoreResult<Value> {
    let request: Request = serde_json::from_str(raw)?;
    let cancel = CancelChecker::new(&request.cancel_flag_path);
    cancel.check()?;
    let user_root = format!("/data/media/{}", request.user_id);
    let shared = open_storage_root(Path::new(&user_root))?;
    if !request.base_path.split('/').all(valid_segment_or_empty) {
        return Err(invalid("共享存储目录路径无效"));
    }
    if request.operation == "list" {
        let directory = open_directory(&shared, Path::new(&request.base_path), None)?;
        return Ok(json!({ "ok": true, "items": list(&directory, &cancel)? }));
    }

    let payload_path = Path::new(&request.payload_dir);
    let payload = open_storage_root(payload_path)?;
    match request.operation.as_str() {
        "stage" => {
            let source = open_directory(&shared, Path::new(&request.base_path), None)?;
            stage(&source, &payload, request.names, &cancel)?;
            Ok(json!({ "ok": true }))
        }
        "restore" => {
            let owner = directory_owner(&shared)?;
            let target = open_directory(&shared, Path::new(&request.base_path), Some(owner))?;
            restore(&payload, &target, &request.entries, owner, &cancel)
        }
        _ => Err(invalid("共享存储目录操作无效")),
    }
}

/// 枚举目录描述符的直属项。符号链接和特殊文件不属于可备份内容。
///
/// directory 是已安全打开的目录，cancel 用于条目之间的取消检查。返回 UTF-8 名称及类型，枚举错误向上传播。
fn list(directory: &OwnedFd, cancel: &CancelChecker) -> CoreResult<Vec<ListedEntry>> {
    let mut items = Vec::new();
    for entry in fs_result(Dir::read_from(directory))? {
        cancel.check()?;
        let entry = fs_result(entry)?;
        let raw_name = entry.file_name();
        if matches!(raw_name.to_bytes(), b"." | b"..") {
            continue;
        }
        let stat = fs_result(statat(directory, raw_name, AtFlags::SYMLINK_NOFOLLOW))?;
        let kind = FileType::from_raw_mode(stat.st_mode);
        if matches!(kind, FileType::Directory | FileType::RegularFile) {
            let name = raw_name.to_str().map_err(|_| invalid("共享存储目录含非 UTF-8 名称"))?;
            if !valid_segment(name) {
                return Err(invalid("共享存储目录含不支持的名称"));
            }
            items.push(ListedEntry {
                name: name.to_owned(),
                directory: kind == FileType::Directory,
                size: if kind == FileType::Directory { 0 } else { stat.st_size },
            });
        }
    }
    Ok(items)
}

/// 将选中的直属项暂存到应用私有目录，按需遍历其子目录并拒绝跟随符号链接。
///
/// source 和 payload 是已打开的源及目标目录，names 只允许单层名称。取消或失败时由应用清理暂存区。
fn stage(
    source: &OwnedFd,
    payload: &OwnedFd,
    names: Vec<String>,
    cancel: &CancelChecker,
) -> CoreResult<()> {
    if names.is_empty() || !names.iter().all(|name| valid_segment(name)) {
        return Err(invalid("共享存储目录选项无效"));
    }
    let owner = directory_owner(payload)?;
    let mut buffer = vec![0; COPY_BUFFER_BYTES];
    let mut pending = names;
    while let Some(relative) = pending.pop() {
        cancel.check()?;
        let (parent, name) = relative.rsplit_once('/').unwrap_or(("", relative.as_str()));
        let from = open_directory(source, Path::new(parent), None)?;
        let stat = fs_result(statat(&from, name, AtFlags::SYMLINK_NOFOLLOW))?;
        match FileType::from_raw_mode(stat.st_mode) {
            FileType::Directory => {
                let directory = open_directory(&from, Path::new(name), None)?;
                let children = list(&directory, cancel)?;
                open_directory(payload, Path::new(&relative), Some(owner))?;
                pending.extend(children.into_iter().map(|item| {
                    format!("{relative}/{}", item.name)
                }));
            }
            FileType::RegularFile => {
                let to = open_directory(payload, Path::new(parent), Some(owner))?;
                if copy_item(&from, &to, name, owner, &mut buffer, cancel)?.is_none() {
                    return Err(invalid("共享存储暂存项目重名"));
                }
            }
            _ => return Err(invalid("共享存储项目类型已改变")),
        }
    }
    Ok(())
}

/// 验证清单后逐项恢复文件与空目录，同名文件跳过。取消会终止当前复制并清理未发布文件。
///
/// payload、target 为已打开的目录，entries 为相对路径，owner 是共享存储属主。返回恢复统计及已发布路径。
fn restore(
    payload: &OwnedFd,
    target: &OwnedFd,
    entries: &[RestoreEntry],
    owner: (Uid, Gid),
    cancel: &CancelChecker,
) -> CoreResult<Value> {
    if !entries.iter().all(|entry| entry.path.split('/').all(valid_segment)) {
        return Err(invalid("共享存储恢复路径无效"));
    }
    let mut buffer = vec![0; COPY_BUFFER_BYTES];
    let mut restored = 0;
    let mut skipped = 0;
    let mut failed = 0;
    let mut published = Vec::new();
    for entry in entries {
        cancel.check()?;
        let (parent, name) = entry.path.rsplit_once('/').unwrap_or(("", entry.path.as_str()));
        let result: CoreResult<()> = (|| {
            let to = open_directory(target, Path::new(parent), Some(owner))?;
            if entry.directory {
                let existed = match statat(&to, name, AtFlags::SYMLINK_NOFOLLOW) {
                    Ok(_) => true,
                    Err(Errno::NOENT) => false,
                    Err(error) => return fs_result(Err(error)),
                };
                open_directory(&to, Path::new(name), Some(owner))?;
                if !existed {
                    restored += 1;
                }
                return Ok(());
            }
            match statat(&to, name, AtFlags::SYMLINK_NOFOLLOW) {
                Ok(stat) if FileType::from_raw_mode(stat.st_mode) == FileType::RegularFile => {
                    skipped += 1;
                    return Ok(());
                }
                Ok(_) => return Err(invalid("共享存储存在不同类型的同名项目")),
                Err(Errno::NOENT) => {}
                Err(error) => return fs_result(Err(error)),
            }
            let from = open_directory(payload, Path::new(parent), None)?;
            if copy_item(&from, &to, name, owner, &mut buffer, cancel)?.is_some() {
                restored += 1;
                published.push(&entry.path);
            } else {
                // 存在并发创建同名文件的可能，原子发布仍不覆盖已存在内容。
                skipped += 1;
            }
            Ok(())
        })();
        if let Err(error) = result {
            if error.is_cancelled() {
                return Err(error);
            }
            failed += 1;
        }
    }
    Ok(json!({ "ok": true, "restored": restored, "skipped": skipped, "failed": failed, "paths": published }))
}

/// 安全打开源文件并原子发布到目标目录。目标已存在时返回空值。
///
/// from、to 是已打开的目录，name 为单层路径，owner 指定新增文件属主，buffer 与 cancel 用于分块复制和取消。
fn copy_item(
    from: &OwnedFd,
    to: &OwnedFd,
    name: &str,
    owner: (Uid, Gid),
    buffer: &mut [u8],
    cancel: &CancelChecker,
) -> CoreResult<Option<String>> {
    let input = fs_result(openat(
        from,
        name,
        OFlags::RDONLY | OFlags::NOFOLLOW | OFlags::NONBLOCK | OFlags::CLOEXEC,
        Mode::empty(),
    ))?;
    let mut input = File::from(input);
    let metadata = input.metadata()?;
    if !metadata.is_file() {
        return Err(invalid("共享存储载荷含非普通文件"));
    }
    publish_file(&mut input, &metadata, to, name, owner, buffer, cancel, 1)
}

/// 从已打开的目录查询属主供新文件继承。查询失败时透传系统错误。
fn directory_owner(directory: &OwnedFd) -> CoreResult<(Uid, Gid)> {
    let stat = fs_result(fstat(directory))?;
    Ok((Uid::from_raw(stat.st_uid), Gid::from_raw(stat.st_gid)))
}

/// 检查名称是否是合法的单层 UTF-8 路径。
fn valid_segment(name: &str) -> bool {
    !name.is_empty() && !matches!(name, "." | "..") && !name.contains(['/', '\\', '\0'])
}

/// 允许目录根路径为空，同时校验其余各段可安全交给 openat。
///
/// segment 是 Rust Path 拆分所得的单层相对目录段。空值只用于共享存储根目录。
fn valid_segment_or_empty(segment: &str) -> bool {
    segment.is_empty() || valid_segment(segment)
}

/// 生成不包含用户路径的参数异常。
fn invalid(message: &str) -> CoreError {
    CoreError::InvalidArgument(message.into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::symlink;

    /// 打开测试创建的隔离目录。Android shell 可穿过 /data 的父目录，但没有列出其内容的权限。
    fn fixture_directory(path: &Path) -> OwnedFd {
        openat(
            rustix::fs::CWD,
            path,
            OFlags::RDONLY | OFlags::DIRECTORY | OFlags::NOFOLLOW,
            Mode::empty(),
        )
        .unwrap()
    }

    /// 验证选择的子目录、中文文件名与空目录能往返，重复恢复时保留目标中的同名文件。
    #[test]
    fn stages_selection_and_restores_without_overwrite() {
        let fixture = tempfile::tempdir().unwrap();
        let source = fixture.path().join("source");
        let payload = fixture.path().join("data");
        let target = fixture.path().join("target");
        fs::create_dir_all(source.join("项目/空目录")).unwrap();
        fs::create_dir(&payload).unwrap();
        fs::create_dir(&target).unwrap();
        fs::write(source.join("项目/文件.txt"), "备份内容".as_bytes()).unwrap();
        fs::write(source.join("未选.txt"), "保留".as_bytes()).unwrap();
        let source_fd = fixture_directory(&source);
        let payload_fd = fixture_directory(&payload);
        let target_fd = fixture_directory(&target);
        let cancel = CancelChecker::new("");
        stage(&source_fd, &payload_fd, vec!["项目".into()], &cancel).unwrap();
        assert!(!payload.join("未选.txt").exists());

        let entries = [
            RestoreEntry { path: "项目".into(), directory: true },
            RestoreEntry { path: "项目/空目录".into(), directory: true },
            RestoreEntry { path: "项目/文件.txt".into(), directory: false },
        ];
        let owner = directory_owner(&target_fd).unwrap();
        let status = restore(&payload_fd, &target_fd, &entries, owner, &cancel).unwrap();
        assert_eq!(status["restored"], 3);
        assert!(target.join("项目/空目录").is_dir());
        assert_eq!(fs::read_to_string(target.join("项目/文件.txt")).unwrap(), "备份内容");

        fs::write(target.join("项目/文件.txt"), "现有内容".as_bytes()).unwrap();
        let status = restore(&payload_fd, &target_fd, &entries, owner, &cancel).unwrap();
        assert_eq!(status["skipped"], 1);
        assert_eq!(fs::read_to_string(target.join("项目/文件.txt")).unwrap(), "现有内容");
    }

    /// 验证目标内指向其他位置的符号链接不能让恢复逃逸到选定目录之外。
    #[test]
    fn rejects_link_and_parent_traversal_during_restore() {
        let fixture = tempfile::tempdir().unwrap();
        let payload = fixture.path().join("data");
        let target = fixture.path().join("target");
        let outside = fixture.path().join("outside");
        fs::create_dir_all(payload.join("链接")).unwrap();
        fs::create_dir(&target).unwrap();
        fs::create_dir(&outside).unwrap();
        symlink(&outside, target.join("链接")).unwrap();
        fs::write(payload.join("链接/文件.txt"), "不能越界".as_bytes()).unwrap();
        let payload_fd = fixture_directory(&payload);
        let target_fd = fixture_directory(&target);
        let owner = directory_owner(&target_fd).unwrap();
        let cancel = CancelChecker::new("");
        let nested = [RestoreEntry { path: "链接/文件.txt".into(), directory: false }];
        assert_eq!(restore(&payload_fd, &target_fd, &nested, owner, &cancel).unwrap()["failed"], 1);
        let escaped = [RestoreEntry { path: "../outside/文件.txt".into(), directory: false }];
        assert!(restore(&payload_fd, &target_fd, &escaped, owner, &cancel).is_err());
        assert!(!outside.join("文件.txt").exists());
    }
}
