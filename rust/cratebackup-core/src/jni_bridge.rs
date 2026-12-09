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
use crate::benchmark::{run_benchmark_suite, BenchmarkSuiteResult};
use crate::error::{CoreError, CoreResult};
use crate::ftp_client::{
    ftp_download, ftp_test_connection, ftp_upload, FtpTestResult, FtpTransferResult,
};
use crate::incremental::{
    create_incremental_backup, restore_incremental_chain, IncrementalBackupResult,
    IncrementalRestoreResult,
};
use crate::lan_transfer::{
    lan_broadcast_beacon, lan_discover_udp, lan_receive_once, lan_send_file, LanBroadcastResult,
    LanDiscoverResult, LanReceiveResult, LanSendResult,
};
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

/// JNI 入口：创建基于 BLAKE3 文件指纹的增量备份（无基线时自动生成全量基线与索引）。
///
/// 对应 Kotlin 签名：
/// `nativeCreateIncrementalBackup(manifestJson: String, sourcePaths: Array<String>,
/// archiveEntries: Array<String>, baseIndexPath: String?, outputPath: String,
/// indexOutputPath: String, compressionLevel: Int, passphrase: String?,
/// cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCreateIncrementalBackup<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    manifest_json: JString<'local>,
    source_paths: JObjectArray<'local>,
    archive_entries: JObjectArray<'local>,
    base_index_path: JString<'local>,
    output_path: JString<'local>,
    index_output_path: JString<'local>,
    compression_level: jint,
    passphrase: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<IncrementalBackupResult> {
            let manifest = read_required_jstring(&mut env, &manifest_json, "manifestJson")?;
            let sources = read_jstring_array(&mut env, &source_paths, "sourcePaths")?;
            let entries = read_jstring_array(&mut env, &archive_entries, "archiveEntries")?;
            let base_idx = read_optional_jstring(&mut env, &base_index_path)?;
            let out = read_required_jstring(&mut env, &output_path, "outputPath")?;
            let idx_out = read_optional_jstring(&mut env, &index_output_path)?.unwrap_or_default();
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                create_incremental_backup(
                    &manifest,
                    &sources,
                    &entries,
                    base_idx.as_deref(),
                    &out,
                    &idx_out,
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
                create_incremental_backup(
                    &manifest,
                    &sources,
                    &entries,
                    base_idx.as_deref(),
                    &out,
                    &idx_out,
                    compression_level,
                    pass.as_deref(),
                    &cancel_path,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => IncrementalBackupResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&IncrementalBackupResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeCreateIncrementalBackup".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：按序回放增量归档链并应用删除清单还原至目标目录。
///
/// 对应 Kotlin 签名：
/// `nativeRestoreIncrementalChain(chainArchivePaths: Array<String>, targetDir: String,
/// passphrase: String?, cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeRestoreIncrementalChain<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    chain_archive_paths: JObjectArray<'local>,
    target_dir: JString<'local>,
    passphrase: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<IncrementalRestoreResult> {
            let chain = read_jstring_array(&mut env, &chain_archive_paths, "chainArchivePaths")?;
            let target = read_required_jstring(&mut env, &target_dir, "targetDir")?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                restore_incremental_chain(&chain, &target, pass.as_deref(), &cancel_path, &mut noop)
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                restore_incremental_chain(
                    &chain,
                    &target,
                    pass.as_deref(),
                    &cancel_path,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => IncrementalRestoreResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&IncrementalRestoreResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeRestoreIncrementalChain".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：测试纯 Rust FTP 客户端连通性、认证与目录权限。
///
/// 对应 Kotlin 签名：
/// `nativeFtpTestConnection(host: String, port: Int, username: String, password: String,
/// remoteDir: String): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeFtpTestConnection<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_dir: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<FtpTestResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_dir)?.unwrap_or_default();
            let port_u16 = u16::try_from(port).unwrap_or(21);
            ftp_test_connection(&host_s, port_u16, &user_s, &pass_s, &dir_s)
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => FtpTestResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&FtpTestResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeFtpTestConnection".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：使用 256 KiB 缓冲通过被动 FTP 上传本地归档并上报实时进度与 BLAKE3。
///
/// 对应 Kotlin 签名：
/// `nativeFtpUpload(host: String, port: Int, username: String, password: String,
/// remoteDir: String, localFilePath: String, remoteFileName: String, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeFtpUpload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_dir: JString<'local>,
    local_file_path: JString<'local>,
    remote_file_name: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<FtpTransferResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_dir)?.unwrap_or_default();
            let local_s = read_required_jstring(&mut env, &local_file_path, "localFilePath")?;
            let remote_s = read_required_jstring(&mut env, &remote_file_name, "remoteFileName")?;
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = u16::try_from(port).unwrap_or(21);

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                ftp_upload(
                    &host_s, port_u16, &user_s, &pass_s, &dir_s, &local_s, &remote_s, &cancel_s,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                ftp_upload(
                    &host_s, port_u16, &user_s, &pass_s, &dir_s, &local_s, &remote_s, &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => FtpTransferResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&FtpTransferResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeFtpUpload".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：通过被动 FTP 下载远端归档至临时文件并原子落盘，同步返回 BLAKE3 与速率统计。
///
/// 对应 Kotlin 签名：
/// `nativeFtpDownload(host: String, port: Int, username: String, password: String,
/// remoteDir: String, remoteFileName: String, localOutputPath: String, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeFtpDownload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_dir: JString<'local>,
    remote_file_name: JString<'local>,
    local_output_path: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<FtpTransferResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_dir)?.unwrap_or_default();
            let remote_s = read_required_jstring(&mut env, &remote_file_name, "remoteFileName")?;
            let out_s = read_required_jstring(&mut env, &local_output_path, "localOutputPath")?;
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = u16::try_from(port).unwrap_or(21);

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                ftp_download(
                    &host_s, port_u16, &user_s, &pass_s, &dir_s, &remote_s, &out_s, &cancel_s,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                ftp_download(
                    &host_s, port_u16, &user_s, &pass_s, &dir_s, &remote_s, &out_s, &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => FtpTransferResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&FtpTransferResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeFtpDownload".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：通过局域网 `CBL1` P2P 协议向目标对端发送文件。
///
/// 对应 Kotlin 签名：
/// `nativeLanSendFile(host: String, port: Int, pairingCode: String, localFilePath: String,
/// displayFileName: String, cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeLanSendFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    host: JString<'local>,
    port: jint,
    pairing_code: JString<'local>,
    local_file_path: JString<'local>,
    display_file_name: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<LanSendResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let pair_s = read_optional_jstring(&mut env, &pairing_code)?.unwrap_or_default();
            let local_s = read_required_jstring(&mut env, &local_file_path, "localFilePath")?;
            let name_s = read_optional_jstring(&mut env, &display_file_name)?.unwrap_or_default();
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = u16::try_from(port).unwrap_or(0);

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                lan_send_file(
                    &host_s, port_u16, &pair_s, &local_s, &name_s, &cancel_s, &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                lan_send_file(
                    &host_s, port_u16, &pair_s, &local_s, &name_s, &cancel_s, &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => LanSendResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&LanSendResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeLanSendFile".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：监听本地 TCP 端口并接收一次 `CBL1` 局域网文件传输。
///
/// 对应 Kotlin 签名：
/// `nativeLanReceiveOnce(bindPort: Int, pairingCode: String, saveDir: String, timeoutMs: Long,
/// cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeLanReceiveOnce<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    bind_port: jint,
    pairing_code: JString<'local>,
    save_dir: JString<'local>,
    timeout_ms: jlong,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<LanReceiveResult> {
            let pair_s = read_optional_jstring(&mut env, &pairing_code)?.unwrap_or_default();
            let dir_s = read_required_jstring(&mut env, &save_dir, "saveDir")?;
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = u16::try_from(bind_port).unwrap_or(0);
            let timeout_u64 = u64::try_from(timeout_ms.max(100)).unwrap_or(30_000);

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                lan_receive_once(
                    port_u16, &pair_s, &dir_s, timeout_u64, &cancel_s, &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                lan_receive_once(
                    port_u16,
                    &pair_s,
                    &dir_s,
                    timeout_u64,
                    &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => LanReceiveResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&LanReceiveResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeLanReceiveOnce".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：在 UDP 端口 `45871` 上监听局域网设备广播并返回去重对端列表 JSON。
///
/// 对应 Kotlin 签名：`nativeLanDiscoverUdp(timeoutMs: Long): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeLanDiscoverUdp<
    'local,
>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    timeout_ms: jlong,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let timeout_u64 = u64::try_from(timeout_ms.max(200)).unwrap_or(2_500);
        let result = match lan_discover_udp(timeout_u64) {
            Ok(ok_res) => ok_res,
            Err(err) => LanDiscoverResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&LanDiscoverResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeLanDiscoverUdp".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：向局域网 UDP 端口 `45871` 持续发送本机 `CBL1_BEACON` 发现信标。
///
/// 对应 Kotlin 签名：
/// `nativeLanBroadcastBeacon(deviceName: String, tcpPort: Int, durationMs: Long,
/// cancelFlagPath: String): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeLanBroadcastBeacon<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    device_name: JString<'local>,
    tcp_port: jint,
    duration_ms: jlong,
    cancel_flag_path: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<LanBroadcastResult> {
            let name_s = read_optional_jstring(&mut env, &device_name)?.unwrap_or_default();
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = u16::try_from(tcp_port).unwrap_or(0);
            let dur_u64 = u64::try_from(duration_ms.max(200)).unwrap_or(10_000);
            lan_broadcast_beacon(&name_s, port_u16, dur_u64, &cancel_s)
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => LanBroadcastResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&LanBroadcastResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeLanBroadcastBeacon".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：执行纯 Rust 合成数据集 + 4 套件回环性能基准测试。
///
/// 对应 Kotlin 签名：
/// `nativeRunBenchmarkSuite(workDir: String, suite: String, workload: String, scale: String,
/// cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeRunBenchmarkSuite<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    work_dir: JString<'local>,
    suite: JString<'local>,
    workload: JString<'local>,
    scale: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<BenchmarkSuiteResult> {
            let work_s = read_required_jstring(&mut env, &work_dir, "workDir")?;
            let suite_s = read_optional_jstring(&mut env, &suite)?.unwrap_or_else(|| "all".into());
            let workload_s =
                read_optional_jstring(&mut env, &workload)?.unwrap_or_else(|| "all".into());
            let scale_s =
                read_optional_jstring(&mut env, &scale)?.unwrap_or_else(|| "quick".into());
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                run_benchmark_suite(&work_s, &suite_s, &workload_s, &scale_s, &cancel_s, &mut noop)
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                run_benchmark_suite(
                    &work_s,
                    &suite_s,
                    &workload_s,
                    &scale_s,
                    &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => BenchmarkSuiteResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&BenchmarkSuiteResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeRunBenchmarkSuite".to_string(),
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
