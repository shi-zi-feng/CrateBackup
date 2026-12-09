//! Android JNI 桥接层（对应 Kotlin 类 `io.cratebackup.app.nativebridge.RustBackupBridge`）。
//!
//! 所有导出函数均包裹在 `std::panic::catch_unwind` 中，确保任何 Rust 异常都不会跨越 FFI 边界
//! 导致宿主进程崩溃；同时严格遵循显式 UTF-8 编码，绝不在日志或错误消息中输出用户口令。

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;

use crate::archive::{
    create_backup, restore_backup, verify_archive, CreateBackupResult, RestoreBackupResult,
    VerifyArchiveResult,
};
use crate::error::{CoreError, CoreResult};
use crate::progress::{NoopProgressCallback, ProgressCallback};
use crate::ENGINE_VERSION;

/// 基于 JNI `BackupProgressCallback` 对象的进度转发器。
///
/// 每次回调通过 `(IIJJJ)V` 签名调用 Java/Kotlin 侧 `onProgress(chunkIndex, totalChunks,
/// bytesProcessed, totalBytes, speedBytesPerSec)`；若 JVM 侧抛出异常则立即清除并忽略，
/// 避免中断核心归档流水线。
struct JniProgressCallback<'local, 'env> {
    /// 当前线程绑定的 JNI 环境引用。
    env: &'env mut JNIEnv<'local>,
    /// Java/Kotlin 进度回调对象引用。
    callback_obj: &'env JObject<'local>,
}

impl<'local, 'env> ProgressCallback for JniProgressCallback<'local, 'env> {
    /// 将核心引擎的 64 分片进度事件转发给 Android UI 层回调。
    fn on_progress(
        &mut self,
        chunk_index: i32,
        total_chunks: i32,
        bytes_processed: u64,
        total_bytes: u64,
        speed_bytes_per_sec: u64,
    ) {
        if self.callback_obj.is_null() {
            return;
        }
        let args = [
            JValue::Int(chunk_index as jint),
            JValue::Int(total_chunks as jint),
            JValue::Long(bytes_processed as jlong),
            JValue::Long(total_bytes as jlong),
            JValue::Long(speed_bytes_per_sec as jlong),
        ];
        if self
            .env
            .call_method(self.callback_obj, "onProgress", "(IIJJJ)V", &args)
            .is_err()
        {
            // 若回调层抛出异常，清理挂起异常以保证后续 JNI 调用与原生流水线安全
            let _ = self.env.exception_clear();
        }
    }
}

/// 返回核心引擎版本字符串：`"cratebackup-core 0.1.0 (zstd+blake3+chacha20poly1305)"`。
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeVersion<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    to_jstring_safe(env, ENGINE_VERSION)
}

/// JNI 入口：创建压缩/可选加密的 CBK1 备份归档文件并返回结果 JSON。
///
/// 对应 Kotlin 签名：
/// `nativeCreateBackup(manifestJson: String, sourcePaths: Array<String>, archiveEntries: Array<String>,
/// outputPath: String, compressionLevel: Int, passphrase: String?, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCreateBackup<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    manifest_json: JString<'local>,
    source_paths: JObjectArray<'local>,
    archive_entries: JObjectArray<'local>,
    output_path: JString<'local>,
    compression_level: jint,
    passphrase: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<CreateBackupResult> {
            let manifest = read_required_jstring(&mut env, &manifest_json, "manifestJson")?;
            let sources = read_jstring_array(&mut env, &source_paths, "sourcePaths")?;
            let entries = read_jstring_array(&mut env, &archive_entries, "archiveEntries")?;
            let out = read_required_jstring(&mut env, &output_path, "outputPath")?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                create_backup(
                    &manifest,
                    &sources,
                    &entries,
                    &out,
                    compression_level,
                    pass.as_deref(),
                    &cancel_path,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                create_backup(
                    &manifest,
                    &sources,
                    &entries,
                    &out,
                    compression_level,
                    pass.as_deref(),
                    &cancel_path,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CreateBackupResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CreateBackupResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeCreateBackup".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：校验 CBK1 归档完整性、可选验证 BLAKE3 摘要并提取 `manifest.json`。
///
/// 对应 Kotlin 签名：
/// `nativeVerifyArchive(archivePath: String, expectedBlake3: String?, passphrase: String?): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeVerifyArchive<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    expected_blake3: JString<'local>,
    passphrase: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<VerifyArchiveResult> {
            let path = read_required_jstring(&mut env, &archive_path, "archivePath")?;
            let expected = read_optional_jstring(&mut env, &expected_blake3)?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            verify_archive(&path, expected.as_deref(), pass.as_deref())
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => VerifyArchiveResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&VerifyArchiveResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeVerifyArchive".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：从 CBK1 归档恢复文件至目标目录并上报 64 分片进度。
///
/// 对应 Kotlin 签名：
/// `nativeRestoreBackup(archivePath: String, targetDir: String, passphrase: String?,
/// cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeRestoreBackup<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    target_dir: JString<'local>,
    passphrase: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<RestoreBackupResult> {
            let path = read_required_jstring(&mut env, &archive_path, "archivePath")?;
            let target = read_required_jstring(&mut env, &target_dir, "targetDir")?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                restore_backup(&path, &target, pass.as_deref(), &cancel_path, &mut noop)
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                restore_backup(&path, &target, pass.as_deref(), &cancel_path, &mut jni_cb)
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => RestoreBackupResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&RestoreBackupResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeRestoreBackup".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// 读取必填的 JNI 字符串参数并转换为 Rust UTF-8 `String`。
fn read_required_jstring(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
    field_name: &str,
) -> CoreResult<String> {
    if value.is_null() {
        return Err(CoreError::InvalidArgument(format!(
            "{} must not be null",
            field_name
        )));
    }
    let jstr = env
        .get_string(value)
        .map_err(|e| CoreError::InvalidArgument(format!("failed to read {}: {}", field_name, e)))?;
    Ok(jstr.into())
}

/// 读取可空的 JNI 字符串参数；若为 `null` 则返回 `Ok(None)`。
fn read_optional_jstring(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
) -> CoreResult<Option<String>> {
    if value.is_null() {
        return Ok(None);
    }
    let jstr = env
        .get_string(value)
        .map_err(|e| CoreError::InvalidArgument(format!("failed to read optional string: {}", e)))?;
    Ok(Some(jstr.into()))
}

/// 读取 JNI `String[]` 数组并转换为 `Vec<String>`。
fn read_jstring_array(
    env: &mut JNIEnv<'_>,
    array: &JObjectArray<'_>,
    field_name: &str,
) -> CoreResult<Vec<String>> {
    if array.is_null() {
        return Err(CoreError::InvalidArgument(format!(
            "{} must not be null",
            field_name
        )));
    }
    let len = env
        .get_array_length(array)
        .map_err(|e| CoreError::InvalidArgument(format!("failed to get {} length: {}", field_name, e)))?;
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for idx in 0..len {
        let elem = env.get_object_array_element(array, idx).map_err(|e| {
            CoreError::InvalidArgument(format!("failed to read {}[{}]: {}", field_name, idx, e))
        })?;
        if elem.is_null() {
            return Err(CoreError::InvalidArgument(format!(
                "{}[{}] must not be null",
                field_name, idx
            )));
        }
        let jstr = JString::from(elem);
        let text: String = env
            .get_string(&jstr)
            .map_err(|e| {
                CoreError::InvalidArgument(format!(
                    "failed to decode {}[{}]: {}",
                    field_name, idx, e
                ))
            })?
            .into();
        out.push(text);
    }
    Ok(out)
}

/// 将任意可序列化结果结构体编码为 UTF-8 JSON 字符串，编码失败时退回安全兜底 JSON。
fn serialize_result<T: serde::Serialize>(value: &T) -> String {
    serde_json::to_string(value).unwrap_or_else(|_| {
        "{\"ok\":false,\"error\":\"failed to serialize native response\",\"cancelled\":false}"
            .to_string()
    })
}

/// 安全构造返回给 JVM 的 `jstring`，若分配失败返回空指针而非 panic。
fn to_jstring_safe(env: JNIEnv<'_>, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
