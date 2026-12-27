//! 将已经验证并解包的照片和视频按归档相对路径发布到 Android 共享存储。

#[cfg(any(target_os = "android", target_os = "linux"))]
mod storage;

/// 执行应用私有任务文件中的共享目录操作，仅输出供调用方读取的结构化结果。
///
/// raw 为 UTF-8 JSON 文本。读取或写入失败时输出受控状态，进程退出码表示结果是否成功传回。
pub(super) fn run_root_files(raw: &str) -> std::process::ExitCode {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let result = storage::root_files::run(raw);
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    let result: cratebackup_core::error::CoreResult<serde_json::Value> = {
        let _ = raw;
        Err(cratebackup_core::error::CoreError::InvalidArgument(
            "当前平台不支持 Android 共享存储目录".into(),
        ))
    };
    let status = result.unwrap_or_else(|error| {
        let cancelled = error.is_cancelled();
        if cancelled {
            serde_json::json!({
                "ok": false,
                "cancelled": true
            })
        } else {
            serde_json::json!({
                "ok": false,
                "cancelled": false,
                "error": sanitize_privileged_error(&error, "共享目录")
            })
        }
    });
    if emit(super::RESULT_PREFIX, &status.to_string()).is_ok() {
        std::process::ExitCode::SUCCESS
    } else {
        std::process::ExitCode::FAILURE
    }
}

use std::io::{self, Write};

use serde::Serialize;

/// 相册恢复 CLI 返回的脱敏状态，已发布文件通过逐行事件单独回传。
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct RestoreResult {
    /// 请求中的所有文件是否已发布或确认内容重复。
    ok: bool,
    /// 是否收到任务取消信号。
    cancelled: bool,
    /// 已发布的新文件数量；执行中途失败时不输出部分统计。
    #[serde(skip_serializing_if = "Option::is_none")]
    restored: Option<usize>,
    /// 目标文件夹已有内容完全一致而跳过的文件数量；执行中途失败时不输出部分统计。
    #[serde(skip_serializing_if = "Option::is_none")]
    skipped: Option<usize>,
    /// 失败时的脱敏原因描述（不含媒体文件路径），便于定位兼容问题。
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

/// 同步解析 UTF-8 任务、调用共享存储写入器，并输出最终状态。
///
/// @param raw 来自应用私有临时文件的 UTF-8 JSON 文本。
/// @return 结果行成功写入时返回成功退出码，否则返回失败退出码；业务失败通过结果行表达，避免泄露媒体路径。
///
/// 目录遍历、摘要计算与媒体发布均在当前线程同步执行。成功状态分别记录新增数和重复跳过数，
/// 中途失败不返回部分统计；取消由共享存储层按文件块检查并通过结果行报告。
pub(super) fn run(raw: &str) -> std::process::ExitCode {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    let result = storage::restore(raw, |path| {
        let json = serde_json::to_string(path).map_err(io::Error::other)?;
        emit("@@MEDIA:", &json)
    });
    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    let result: Result<(usize, usize), cratebackup_core::error::CoreError> = {
        let _ = raw;
        Err(cratebackup_core::error::CoreError::InvalidArgument(
            "当前平台不支持 Android 共享存储".into(),
        ))
    };
    let status = match result {
        Ok((restored, skipped)) => RestoreResult {
            ok: true,
            cancelled: false,
            restored: Some(restored),
            skipped: Some(skipped),
            error: None,
        },
        Err(error) => {
            let cancelled = error.is_cancelled();
            RestoreResult {
                ok: false,
                cancelled,
                restored: None,
                skipped: None,
                error: if cancelled {
                    None
                } else {
                    Some(sanitize_restore_error(&error))
                },
            }
        }
    };
    let json = serde_json::to_string(&status).expect("布尔状态可序列化为 JSON");
    if emit(super::RESULT_PREFIX, &json).is_ok() {
        std::process::ExitCode::SUCCESS
    } else {
        std::process::ExitCode::FAILURE
    }
}

/// 在标准输出写入并刷新一行 UTF-8 JSON，供应用及时读取。
///
/// prefix 表示事件类型，json 是已编码载荷。管道不可用时返回 I/O 错误以停止后续写入。
fn emit(prefix: &str, json: &str) -> io::Result<()> {
    let mut out = io::stdout().lock();
    writeln!(out, "{prefix}{json}")?;
    out.flush()
}

/// 将底层错误收敛为不含媒体文件路径的中文诊断摘要。
fn sanitize_restore_error(error: &cratebackup_core::error::CoreError) -> String {
    sanitize_privileged_error(error, "相册恢复")
}

/// 将特权存储操作错误收敛为不含用户路径的中文脱敏提示。
fn sanitize_privileged_error(
    error: &cratebackup_core::error::CoreError,
    action_label: &str,
) -> String {
    match error {
        cratebackup_core::error::CoreError::InvalidArgument(msg) => msg.clone(),
        cratebackup_core::error::CoreError::Io(_) => "共享存储读写失败".to_string(),
        cratebackup_core::error::CoreError::Cancelled => format!("{action_label}已取消"),
        _ => format!("{action_label}引擎执行失败"),
    }
}

/// 把归档相对路径拆成共享存储父目录和文件名。
///
/// relative 必须是 UTF-8 斜杠路径；失败时不返回任何路径，也不执行 I/O。拒绝应用专属目录和媒体屏蔽文件。
#[cfg(any(test, target_os = "android", target_os = "linux"))]
fn split_media_path(relative: &str) -> Option<(&str, &str)> {
    let (parent, file) = relative.rsplit_once('/').unwrap_or(("", relative));
    let mut parts = relative.split('/');
    let first = parts.next()?;
    let valid = |part: &str| {
        !part.is_empty() && part != "." && part != ".." && !part.contains(['\\', '\0'])
    };
    if first.eq_ignore_ascii_case("Android")
        && (!parent.contains('/')
            || !parts
                .clone()
                .next()
                .is_some_and(|part| part.eq_ignore_ascii_case("media")))
    {
        return None;
    }
    if !valid(first)
        || first.as_bytes().get(1) == Some(&b':')
        || !parts.all(valid)
        || file.eq_ignore_ascii_case(".nomedia")
    {
        return None;
    }
    Some((parent, file))
}

/// 在文件扩展名前附加重名序号。
///
/// 接受已校验的单段文件名和正整数序号，返回完整文件名；只运算 UTF-8 文本，不查询文件系统。
#[cfg(any(test, target_os = "android", target_os = "linux"))]
fn collision_name(name: &str, number: u32) -> String {
    match name.rsplit_once('.') {
        Some((stem, extension)) if !stem.is_empty() => format!("{stem} ({number}).{extension}"),
        _ => format!("{name} ({number})"),
    }
}

/// 以固定大小的缓冲区同步复制字节，并在开始、每次读取前和返回前检查取消。
///
/// 返回实际复制字节数；回调、读取或写入失败时传播原始错误，调用方负责删除未发布的临时文件。
#[cfg(any(test, target_os = "android", target_os = "linux"))]
fn copy_checked(
    input: &mut impl io::Read,
    output: &mut impl io::Write,
    buffer: &mut [u8],
    check_cancelled: impl Fn() -> cratebackup_core::error::CoreResult<()>,
) -> cratebackup_core::error::CoreResult<u64> {
    let mut copied = 0;
    loop {
        check_cancelled()?;
        let bytes = input.read(buffer)?;
        if bytes == 0 {
            return Ok(copied);
        }
        output.write_all(&buffer[..bytes])?;
        copied += bytes as u64;
    }
}

#[cfg(test)]
mod tests {
    use std::cell::Cell;

    use cratebackup_core::error::CoreError;

    use super::*;

    /// 验证 UTF-8 图集目录、存储根目录和 Android/media 保留原样，防止越界或误写应用私有数据。
    #[test]
    fn validates_original_album_paths() {
        assert_eq!(
            split_media_path("DCIM/相机/a.jpg"),
            Some(("DCIM/相机", "a.jpg"))
        );
        assert_eq!(split_media_path("clip.mp4"), Some(("", "clip.mp4")));
        assert_eq!(
            split_media_path("Android/media/io.demo/旅行/a.jpg"),
            Some(("Android/media/io.demo/旅行", "a.jpg"))
        );
        for invalid in [
            "",
            "/a.jpg",
            "../a.jpg",
            "DCIM/../a.jpg",
            "DCIM//a.jpg",
            "DCIM/./a.jpg",
            "C:/a.jpg",
            "DCIM\\Camera/a.jpg",
            "Android",
            "Android/media",
            "android/DATA/io.demo/a.jpg",
            "Android/obb/a.mp4",
            "DCIM/.NOMEDIA",
        ] {
            assert!(split_media_path(invalid).is_none());
        }
    }

    /// 验证同名文件保留扩展名，防止改名后图库无法通过扩展名识别媒体类型。
    #[test]
    fn keeps_extensions_on_collision() {
        assert_eq!(collision_name("旅行.照片.jpg", 2), "旅行.照片 (2).jpg");
        assert_eq!(collision_name("视频", 3), "视频 (3)");
    }

    /// 以小缓冲区验证字节原样复制，并防止大文件复制期间忽略取消。
    #[test]
    fn copies_bytes_and_cancels_between_buffers() {
        let data = b"image bytes";
        let mut copied = Vec::new();
        assert_eq!(
            copy_checked(&mut data.as_slice(), &mut copied, &mut [0; 4], || Ok(())).unwrap(),
            data.len() as u64
        );
        assert_eq!(copied, data);

        let checks = Cell::new(0);
        copied.clear();
        let result = copy_checked(&mut data.as_slice(), &mut copied, &mut [0; 4], || {
            checks.set(checks.get() + 1);
            if checks.get() > 1 {
                return Err(CoreError::Cancelled);
            }
            Ok(())
        });
        assert!(matches!(result, Err(CoreError::Cancelled)));
        assert_eq!(copied, &data[..4]);
    }
}
