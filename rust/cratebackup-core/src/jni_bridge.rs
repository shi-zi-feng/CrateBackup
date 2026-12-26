//! Android JNI 桥接层（对应 Kotlin 类 `io.cratebackup.app.nativebridge.RustBackupBridge`）。
//!
//! 所有导出函数均包裹在 `std::panic::catch_unwind` 中，确保任何 Rust 异常都不会跨越 FFI 边界
//! 导致宿主进程崩溃；同时严格遵循显式 UTF-8 编码，绝不在日志或错误消息中输出用户口令。

use std::panic::{catch_unwind, AssertUnwindSafe};

use jni::objects::{JClass, JObject, JObjectArray, JString, JValue};
use jni::sys::{jboolean, jint, jlong, jstring};
use jni::JNIEnv;

use crate::app_stats::{aggregate_app_data_stats, AppStatsAggregateResult};
use crate::archive::{
    create_backup, restore_backup, verify_archive, verify_archive_with_progress, CreateBackupResult,
    RestoreBackupResult, VerifyArchiveResult,
};
use crate::archive_browser::{
    archive_extract_file, archive_list_entries, ArchiveExtractResult, ArchiveListResult,
};
use crate::benchmark::{run_benchmark_suite, BenchmarkSuiteResult};
use crate::cdc_vault::{
    cdc_create_snapshot, cdc_prune_vault, cdc_restore_snapshot, CdcCreateResult, CdcPruneResult,
    CdcRestoreResult,
};
use crate::cloud_protocols::{
    cloud_download, cloud_test_connection, cloud_upload, CloudTestResult, CloudTransferResult,
};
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
use crate::note_codec::{
    digest_file, transform_note_payload, DigestFileResult, NoteTransformResult,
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

/// JNI 入口：聚合来自系统设置（`StorageStatsManager` / `diskstats_cache.json`）与应用兜底源的数据体积统计。
///
/// 对应 Kotlin 签名：`nativeAggregateAppDataStats(requestJson: String): String`。
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeAggregateAppDataStats<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    request_json: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<AppStatsAggregateResult> {
            let req = read_required_jstring(&mut env, &request_json, "requestJson")?;
            aggregate_app_data_stats(&req)
        })();

        match exec {
            Ok(result) => serialize_result(&result),
            Err(err) => serialize_result(&AppStatsAggregateResult {
                ok: false,
                elapsed_ms: 0,
                total_apps: 0,
                storage_stats_hits: 0,
                diskstats_cache_hits: 0,
                du_fallback_hits: 0,
                rust_walk_hits: 0,
                diskstats_query_time: None,
                items: Vec::new(),
                error: Some(err.to_string()),
            }),
        }
    }))
    .unwrap_or_else(|_| {
        serialize_result(&AppStatsAggregateResult {
            ok: false,
            elapsed_ms: 0,
            total_apps: 0,
            storage_stats_hits: 0,
            diskstats_cache_hits: 0,
            du_fallback_hits: 0,
            rust_walk_hits: 0,
            diskstats_query_time: None,
            items: Vec::new(),
            error: Some("原生应用统计引擎发生未预期 panic".to_string()),
        })
    });

    to_jstring_safe(env, &json_output)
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

/// JNI 入口：带字节进度的多核校验。保留旧入口以兼容现有调用者。
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeVerifyArchiveWithProgress<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    expected_blake3: JString<'local>,
    passphrase: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<VerifyArchiveResult> {
            let path = read_required_jstring(&mut env, &archive_path, "archivePath")?;
            let expected = read_optional_jstring(&mut env, &expected_blake3)?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            if callback.is_null() {
                verify_archive(&path, expected.as_deref(), pass.as_deref())
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                verify_archive_with_progress(
                    &path,
                    expected.as_deref(),
                    pass.as_deref(),
                    &mut jni_cb,
                )
            }
        })();
        serialize_result(&match exec {
            Ok(result) => result,
            Err(error) => VerifyArchiveResult::from_error(&error),
        })
    }))
    .unwrap_or_else(|_| {
        serialize_result(&VerifyArchiveResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeVerifyArchiveWithProgress".to_string(),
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
            let port_u16 = parse_jni_port(port)?;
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
            let port_u16 = parse_jni_port(port)?;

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
            let port_u16 = parse_jni_port(port)?;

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
            let port_u16 = parse_jni_port(port)?;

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
            let port_u16 = parse_jni_port(bind_port)?;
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
            let port_u16 = parse_jni_port(tcp_port)?;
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

/// JNI 入口：创建 FastCDC 块级去重备份快照。
///
/// 对应 Kotlin 签名：
/// `nativeCdcCreateSnapshot(vaultDir: String, manifestJson: String, sourcePaths: Array<String>,
/// archiveEntries: Array<String>, compressionLevel: Int, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCdcCreateSnapshot<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    vault_dir: JString<'local>,
    manifest_json: JString<'local>,
    source_paths: JObjectArray<'local>,
    archive_entries: JObjectArray<'local>,
    compression_level: jint,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<CdcCreateResult> {
            let vault = read_required_jstring(&mut env, &vault_dir, "vaultDir")?;
            let manifest = read_required_jstring(&mut env, &manifest_json, "manifestJson")?;
            let sources = read_jstring_array(&mut env, &source_paths, "sourcePaths")?;
            let entries = read_jstring_array(&mut env, &archive_entries, "archiveEntries")?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                cdc_create_snapshot(
                    &vault,
                    &manifest,
                    &sources,
                    &entries,
                    compression_level,
                    &cancel_path,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                cdc_create_snapshot(
                    &vault,
                    &manifest,
                    &sources,
                    &entries,
                    compression_level,
                    &cancel_path,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CdcCreateResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CdcCreateResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeCdcCreateSnapshot".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：从 FastCDC 去重仓库与快照 JSON 还原所有文件。
///
/// 对应 Kotlin 签名：
/// `nativeCdcRestoreSnapshot(vaultDir: String, snapshotPath: String, targetDir: String,
/// cancelFlagPath: String, callback: BackupProgressCallback): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCdcRestoreSnapshot<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    vault_dir: JString<'local>,
    snapshot_path: JString<'local>,
    target_dir: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<CdcRestoreResult> {
            let vault = read_required_jstring(&mut env, &vault_dir, "vaultDir")?;
            let snap = read_required_jstring(&mut env, &snapshot_path, "snapshotPath")?;
            let target = read_required_jstring(&mut env, &target_dir, "targetDir")?;
            let cancel_path =
                read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                cdc_restore_snapshot(&vault, &snap, &target, &cancel_path, &mut noop)
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                cdc_restore_snapshot(&vault, &snap, &target, &cancel_path, &mut jni_cb)
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CdcRestoreResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CdcRestoreResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeCdcRestoreSnapshot".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：回收 FastCDC 去重仓库中不再被保留快照引用的孤立块文件。
///
/// 对应 Kotlin 签名：
/// `nativeCdcPruneVault(vaultDir: String, keepSnapshotPaths: Array<String>): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCdcPruneVault<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    vault_dir: JString<'local>,
    keep_snapshot_paths: JObjectArray<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<CdcPruneResult> {
            let vault = read_required_jstring(&mut env, &vault_dir, "vaultDir")?;
            let keep = read_jstring_array(&mut env, &keep_snapshot_paths, "keepSnapshotPaths")?;
            cdc_prune_vault(&vault, &keep)
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CdcPruneResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CdcPruneResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeCdcPruneVault".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：无需解压落盘即可列出 `.cbak` 归档或 CDC 快照内部全部文件条目。
///
/// 对应 Kotlin 签名：
/// `nativeArchiveListEntries(archivePath: String, passphrase: String?): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeArchiveListEntries<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    passphrase: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<ArchiveListResult> {
            let path = read_required_jstring(&mut env, &archive_path, "archivePath")?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            archive_list_entries(&path, pass.as_deref())
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => ArchiveListResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&ArchiveListResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeArchiveListEntries".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：从 `.cbak` 归档或 CDC 快照中精准提取单个文件并原子落盘。
///
/// 对应 Kotlin 签名：
/// `nativeArchiveExtractFile(archivePath: String, entryPath: String, outputPath: String,
/// passphrase: String?): String`
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeArchiveExtractFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive_path: JString<'local>,
    entry_path: JString<'local>,
    output_path: JString<'local>,
    passphrase: JString<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let exec = (|| -> CoreResult<ArchiveExtractResult> {
            let path = read_required_jstring(&mut env, &archive_path, "archivePath")?;
            let entry = read_required_jstring(&mut env, &entry_path, "entryPath")?;
            let out = read_required_jstring(&mut env, &output_path, "outputPath")?;
            let pass = read_optional_jstring(&mut env, &passphrase)?;
            archive_extract_file(&path, &entry, &out, pass.as_deref())
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => ArchiveExtractResult::from_error(&err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&ArchiveExtractResult::from_error(&CoreError::Internal(
            "unexpected native panic in nativeArchiveExtractFile".to_string(),
        )))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：测试 WebDAV / SFTP / SMB 远端服务连通性。
///
/// 对应 Kotlin 签名：
/// `nativeCloudTestConnection(protocol: String, host: String, port: Int, username: String,
/// password: String, remotePath: String, useTls: Boolean): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCloudTestConnection<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    protocol: JString<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_path: JString<'local>,
    use_tls: jboolean,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let proto_s = read_optional_jstring(&mut env, &protocol)
            .ok()
            .flatten()
            .unwrap_or_else(|| "webdav".to_string());
        let exec = (|| -> CoreResult<CloudTestResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_path)?.unwrap_or_default();
            let port_u16 = parse_jni_port(port)?;
            cloud_test_connection(
                &proto_s,
                &host_s,
                port_u16,
                &user_s,
                &pass_s,
                &dir_s,
                use_tls != 0,
            )
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CloudTestResult::from_error(&proto_s, &err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CloudTestResult::from_error(
            "unknown",
            &CoreError::Internal("unexpected native panic in nativeCloudTestConnection".into()),
        ))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：通过 WebDAV / SFTP / SMB 上传文件（支持 `.resume.json` 断点续传与实时进度）。
///
/// 对应 Kotlin 签名：
/// `nativeCloudUpload(protocol: String, host: String, port: Int, username: String,
/// password: String, remotePath: String, useTls: Boolean, localFilePath: String,
/// remoteFileName: String, resumeStatePath: String, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCloudUpload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    protocol: JString<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_path: JString<'local>,
    use_tls: jboolean,
    local_file_path: JString<'local>,
    remote_file_name: JString<'local>,
    resume_state_path: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let proto_s = read_optional_jstring(&mut env, &protocol)
            .ok()
            .flatten()
            .unwrap_or_else(|| "webdav".to_string());
        let exec = (|| -> CoreResult<CloudTransferResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_path)?.unwrap_or_default();
            let local_s = read_required_jstring(&mut env, &local_file_path, "localFilePath")?;
            let remote_s = read_required_jstring(&mut env, &remote_file_name, "remoteFileName")?;
            let resume_s = read_optional_jstring(&mut env, &resume_state_path)?.unwrap_or_default();
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = parse_jni_port(port)?;

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                cloud_upload(
                    &proto_s,
                    &host_s,
                    port_u16,
                    &user_s,
                    &pass_s,
                    &dir_s,
                    use_tls != 0,
                    &local_s,
                    &remote_s,
                    &resume_s,
                    &cancel_s,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                cloud_upload(
                    &proto_s,
                    &host_s,
                    port_u16,
                    &user_s,
                    &pass_s,
                    &dir_s,
                    use_tls != 0,
                    &local_s,
                    &remote_s,
                    &resume_s,
                    &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CloudTransferResult::from_error(&proto_s, &err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CloudTransferResult::from_error(
            "unknown",
            &CoreError::Internal("unexpected native panic in nativeCloudUpload".into()),
        ))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：通过 WebDAV / SFTP / SMB 下载文件（支持 `.resume.json` 断点续传与原子落盘）。
///
/// 对应 Kotlin 签名：
/// `nativeCloudDownload(protocol: String, host: String, port: Int, username: String,
/// password: String, remotePath: String, useTls: Boolean, remoteFileName: String,
/// localOutputPath: String, resumeStatePath: String, cancelFlagPath: String,
/// callback: BackupProgressCallback): String`
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeCloudDownload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    protocol: JString<'local>,
    host: JString<'local>,
    port: jint,
    username: JString<'local>,
    password: JString<'local>,
    remote_path: JString<'local>,
    use_tls: jboolean,
    remote_file_name: JString<'local>,
    local_output_path: JString<'local>,
    resume_state_path: JString<'local>,
    cancel_flag_path: JString<'local>,
    callback: JObject<'local>,
) -> jstring {
    let json_output = catch_unwind(AssertUnwindSafe(|| {
        let proto_s = read_optional_jstring(&mut env, &protocol)
            .ok()
            .flatten()
            .unwrap_or_else(|| "webdav".to_string());
        let exec = (|| -> CoreResult<CloudTransferResult> {
            let host_s = read_required_jstring(&mut env, &host, "host")?;
            let user_s = read_optional_jstring(&mut env, &username)?.unwrap_or_default();
            let pass_s = read_optional_jstring(&mut env, &password)?.unwrap_or_default();
            let dir_s = read_optional_jstring(&mut env, &remote_path)?.unwrap_or_default();
            let remote_s = read_required_jstring(&mut env, &remote_file_name, "remoteFileName")?;
            let out_s = read_required_jstring(&mut env, &local_output_path, "localOutputPath")?;
            let resume_s = read_optional_jstring(&mut env, &resume_state_path)?.unwrap_or_default();
            let cancel_s = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
            let port_u16 = parse_jni_port(port)?;

            if callback.is_null() {
                let mut noop = NoopProgressCallback;
                cloud_download(
                    &proto_s,
                    &host_s,
                    port_u16,
                    &user_s,
                    &pass_s,
                    &dir_s,
                    use_tls != 0,
                    &remote_s,
                    &out_s,
                    &resume_s,
                    &cancel_s,
                    &mut noop,
                )
            } else {
                let mut jni_cb = JniProgressCallback {
                    env: &mut env,
                    callback_obj: &callback,
                };
                cloud_download(
                    &proto_s,
                    &host_s,
                    port_u16,
                    &user_s,
                    &pass_s,
                    &dir_s,
                    use_tls != 0,
                    &remote_s,
                    &out_s,
                    &resume_s,
                    &cancel_s,
                    &mut jni_cb,
                )
            }
        })();

        let result = match exec {
            Ok(ok_res) => ok_res,
            Err(err) => CloudTransferResult::from_error(&proto_s, &err),
        };
        serialize_result(&result)
    }))
    .unwrap_or_else(|_| {
        serialize_result(&CloudTransferResult::from_error(
            "unknown",
            &CoreError::Internal("unexpected native panic in nativeCloudDownload".into()),
        ))
    });

    to_jstring_safe(env, &json_output)
}

/// JNI 入口：按 256 KiB 分块流式计算文件摘要（支持 `blake3` / `sha1` / `md5` / `sha256`）并响应取消。
///
/// 对应 Kotlin 签名：`nativeDigestFile(filePath: String, algorithm: String, cancelFlagPath: String): String`。
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeDigestFile<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    file_path: JString<'local>,
    algorithm: JString<'local>,
    cancel_flag_path: JString<'local>,
) -> jstring {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        let path = read_required_jstring(&mut env, &file_path, "filePath")?;
        let algo = read_required_jstring(&mut env, &algorithm, "algorithm")?;
        let cancel_flag = read_optional_jstring(&mut env, &cancel_flag_path)?.unwrap_or_default();
        digest_file(&path, &algo, &cancel_flag)
    }));

    let result = match outcome {
        Ok(Ok((digest, bytes_read))) => DigestFileResult::success(digest, bytes_read),
        Ok(Err(err)) => DigestFileResult::failure(err),
        Err(_) => DigestFileResult::failure(CoreError::Io("原生文件摘要计算发生内部异常".to_string())),
    };
    to_jstring_safe(env, &serialize_result(&result))
}

/// JNI 入口：执行跨品牌笔记正文解析、HTML 安全转义、占位标记剥离与目标富文本编码。
///
/// 对应 Kotlin 签名：`nativeTransformNotePayload(requestJson: String): String`。
#[no_mangle]
pub extern "system" fn Java_io_cratebackup_app_nativebridge_RustBackupBridge_nativeTransformNotePayload<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    request_json: JString<'local>,
) -> jstring {
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        let req = read_required_jstring(&mut env, &request_json, "requestJson")?;
        Ok::<NoteTransformResult, CoreError>(transform_note_payload(&req))
    }));

    let result = match outcome {
        Ok(Ok(res)) => res,
        Ok(Err(err)) => NoteTransformResult::invalid(err.to_string()),
        Err(_) => NoteTransformResult::invalid("原生笔记正文转换发生内部异常".to_string()),
    };
    to_jstring_safe(env, &serialize_result(&result))
}

/// 校验并转换 JNI 传入的端口整数（允许 `0..=65535`，拒绝越界值而非静默回退默认端口）。
fn parse_jni_port(port: jint) -> CoreResult<u16> {
    u16::try_from(port)
        .map_err(|_| CoreError::InvalidArgument(format!("invalid port: {}", port)))
}

/// 清理挂起的 JVM 异常，避免后续 JNI 调用触发 CheckJNI 中止或未定义行为。
fn clear_pending_exception(env: &mut JNIEnv<'_>) {
    if env.exception_check().unwrap_or(false) {
        let _ = env.exception_clear();
    }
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
    match env.get_string(value) {
        Ok(jstr) => Ok(jstr.into()),
        Err(e) => {
            clear_pending_exception(env);
            Err(CoreError::InvalidArgument(format!(
                "failed to read {}: {}",
                field_name, e
            )))
        }
    }
}

/// 读取可空的 JNI 字符串参数；若为 `null` 则返回 `Ok(None)`。
fn read_optional_jstring(
    env: &mut JNIEnv<'_>,
    value: &JString<'_>,
) -> CoreResult<Option<String>> {
    if value.is_null() {
        return Ok(None);
    }
    match env.get_string(value) {
        Ok(jstr) => Ok(Some(jstr.into())),
        Err(e) => {
            clear_pending_exception(env);
            Err(CoreError::InvalidArgument(format!(
                "failed to read optional string: {}",
                e
            )))
        }
    }
}

/// 读取 JNI `String[]` 数组并转换为 `Vec<String>`。
///
/// 每轮迭代使用 `with_local_frame` 自动回收局部引用，防止大文件数组触发 JNI 局部引用表溢出。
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
    let len = match env.get_array_length(array) {
        Ok(n) => n,
        Err(e) => {
            clear_pending_exception(env);
            return Err(CoreError::InvalidArgument(format!(
                "failed to get {} length: {}",
                field_name, e
            )));
        }
    };
    let mut out = Vec::with_capacity(len.max(0) as usize);
    for idx in 0..len {
        let item_res = env.with_local_frame(8, |env| -> jni::errors::Result<CoreResult<String>> {
            let elem = env.get_object_array_element(array, idx)?;
            if elem.is_null() {
                return Ok(Err(CoreError::InvalidArgument(format!(
                    "{}[{}] must not be null",
                    field_name, idx
                ))));
            }
            let jstr = JString::from(elem);
            let text: String = env.get_string(&jstr)?.into();
            Ok(Ok(text))
        });
        match item_res {
            Ok(Ok(text)) => out.push(text),
            Ok(Err(err)) => return Err(err),
            Err(e) => {
                clear_pending_exception(env);
                return Err(CoreError::InvalidArgument(format!(
                    "failed to read {}[{}]: {}",
                    field_name, idx, e
                )));
            }
        }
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

/// 安全构造返回给 JVM 的 `jstring`；首次分配失败时清除异常并尝试返回最小兜底 JSON。
fn to_jstring_safe(mut env: JNIEnv<'_>, text: &str) -> jstring {
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => {
            clear_pending_exception(&mut env);
            match env.new_string("{\"ok\":false,\"error\":\"JNI string allocation failed\"}") {
                Ok(fallback) => fallback.into_raw(),
                Err(_) => {
                    clear_pending_exception(&mut env);
                    std::ptr::null_mut()
                }
            }
        }
    }
}
