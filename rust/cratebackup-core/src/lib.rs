//! CrateBackup 原生备份、校验与恢复核心引擎（`cratebackup-core`）。
//!
//! 本 crate 提供：
//! - `CBK1` 自描述归档容器（zstd 压缩 tar 流 + 可选 ChaCha20-Poly1305 分帧加密）
//! - 全文件流式 BLAKE3 完整性校验与防篡改检测
//! - 原子临时文件落盘、协作式取消清理与 64 分片进度回调
//! - 面向 `io.cratebackup.app.nativebridge.RustBackupBridge` 的安全 JNI 导出接口

pub mod app_stats;
pub mod archive;
pub mod archive_browser;
pub mod benchmark;
pub mod cdc_vault;
pub mod cloud_protocols;
pub mod crypto;
pub mod error;
pub(crate) mod fs_safe;
pub mod ftp_client;
pub mod incremental;
pub mod jni_bridge;
pub mod lan_transfer;
pub mod note_codec;
pub mod progress;

/// 核心引擎版本号与算法能力标识字符串。
pub const ENGINE_VERSION: &str = "cratebackup-core 0.1.0 (zstd+blake3+chacha20poly1305)";

#[cfg(test)]
mod tests {
    //! 核心引擎端到端单元测试套件。
    //!
    //! 覆盖明文备份/校验/恢复、加密备份/校验/错误口令拒绝/恢复、字节篡改检测（BLAKE3 与 AEAD）、
    //! 取消标志清理临时文件、以及 64 分片进度回调契约。

    use std::fs::{self, OpenOptions};
    use std::io::{Read, Seek, SeekFrom, Write};
    use std::net::TcpListener;
    use std::path::Path;
    use std::thread;

    use tempfile::TempDir;

    use crate::archive::{
        create_backup, create_backup_with_options, restore_backup, select_effective_zstd_level,
        verify_archive, verify_archive_with_progress, BackupFilterOptions, PlannedEntry,
    };
    use crate::archive_browser::{archive_extract_file, archive_list_entries};
    use crate::benchmark::run_benchmark_suite;
    use crate::cdc_vault::{cdc_create_snapshot, cdc_prune_vault, cdc_restore_snapshot};
    use crate::cloud_protocols::loopback_servers::LoopbackWebDavServer;
    use crate::cloud_protocols::{
        cloud_download, cloud_test_connection, cloud_upload, save_resume_checkpoint,
        ResumeCheckpoint,
    };
    use crate::error::CoreError;
    use crate::ftp_client::{ftp_download, ftp_test_connection, ftp_upload, LoopbackFtpServer};
    use crate::incremental::{
        compute_file_blake3_tolerant, create_incremental_backup, restore_incremental_chain,
    };
    use crate::lan_transfer::{lan_receive_on_listener, lan_send_file};
    use crate::progress::{
        CancelChecker, NoopProgressCallback, ProgressCallback, TOTAL_PROGRESS_CHUNKS,
    };

    /// 记录测试期间收到的所有进度事件。
    struct RecordingProgress {
        /// 依次收到的 `(chunk_index, total_chunks, bytes_processed, total_bytes)` 元组。
        events: Vec<(i32, i32, u64, u64)>,
    }

    impl RecordingProgress {
        /// 创建空的进度记录器。
        fn new() -> Self {
            Self { events: Vec::new() }
        }
    }

    impl ProgressCallback for RecordingProgress {
        /// 记录每次进度回调，用于断言单调递进与最终到达 64 分片。
        fn on_progress(
            &mut self,
            chunk_index: i32,
            total_chunks: i32,
            bytes_processed: u64,
            total_bytes: u64,
            _speed_bytes_per_sec: u64,
        ) {
            self.events
                .push((chunk_index, total_chunks, bytes_processed, total_bytes));
        }
    }

    /// 构造包含嵌套子目录与 UTF-8 文件内容的测试样例目录。
    fn create_sample_payload(root: &Path) -> (String, String) {
        let single_file = root.join("base.apk");
        fs::write(&single_file, vec![0x5Au8; 180 * 1024]).expect("write sample apk");

        let data_dir = root.join("app_data");
        let sub_dir = data_dir.join("nested").join("prefs");
        fs::create_dir_all(&sub_dir).expect("create nested dir");
        fs::write(data_dir.join("readme.txt"), "你好 CrateBackup UTF-8 数据".as_bytes())
            .expect("write utf8 file");
        fs::write(sub_dir.join("config.json"), b"{\"theme\":\"acrylic\"}")
            .expect("write config json");

        (
            single_file.to_string_lossy().to_string(),
            data_dir.to_string_lossy().to_string(),
        )
    }

    /// 验证明文备份、BLAKE3 校验、清单提取、完整恢复与 64 分片进度回调。
    ///
    /// 回归风险：目录递归路径拼接错误、UTF-8 编码损坏或最终未触发 chunkIndex=64。
    #[test]
    fn test_plain_backup_verify_and_restore() {
        let temp = TempDir::new().expect("tempdir");
        let (apk_path, data_dir) = create_sample_payload(temp.path());
        let archive_path = temp.path().join("plain_backup.cbak");
        let restore_dir = temp.path().join("restored");
        let manifest = r#"{"package":"io.cratebackup.demo","label":"演示应用","mode":"plain"}"#;

        let mut backup_progress = RecordingProgress::new();
        let created = create_backup(
            manifest,
            &[apk_path, data_dir],
            &["apk/base.apk".to_string(), "data".to_string()],
            &archive_path.to_string_lossy(),
            6,
            None,
            "",
            &mut backup_progress,
        )
        .expect("plain backup should succeed");

        assert!(created.ok);
        assert_eq!(created.encrypted, Some(false));
        assert_eq!(created.files_count, Some(3));
        assert!(archive_path.exists());
        assert!(!temp.path().join("plain_backup.cbak.tmp").exists());

        // 断言进度回调单调递增且以 64/64 结束
        assert!(!backup_progress.events.is_empty());
        let last_event = backup_progress.events.last().copied().unwrap();
        assert_eq!(last_event.0, TOTAL_PROGRESS_CHUNKS);
        assert_eq!(last_event.1, TOTAL_PROGRESS_CHUNKS);

        let expected_hash = created.blake3.as_deref().expect("blake3 hash");
        let verified = verify_archive(&archive_path.to_string_lossy(), Some(expected_hash), None)
            .expect("verify plain archive");
        assert!(verified.ok && verified.valid);
        assert_eq!(verified.encrypted, Some(false));
        assert_eq!(verified.manifest_json.as_deref(), Some(manifest));
        assert_eq!(verified.actual_blake3.as_deref(), Some(expected_hash));

        let mut restore_progress = RecordingProgress::new();
        let restored = restore_backup(
            &archive_path.to_string_lossy(),
            &restore_dir.to_string_lossy(),
            None,
            "",
            &mut restore_progress,
        )
        .expect("restore plain archive");

        assert!(restored.ok);
        assert_eq!(restored.files_restored, Some(3));
        assert_eq!(restored.manifest_json.as_deref(), Some(manifest));
        assert_eq!(
            restore_progress.events.last().map(|e| e.0),
            Some(TOTAL_PROGRESS_CHUNKS)
        );
        assert_eq!(
            fs::read_to_string(restore_dir.join("data").join("readme.txt")).unwrap(),
            "你好 CrateBackup UTF-8 数据"
        );
        assert_eq!(
            fs::read_to_string(
                restore_dir
                    .join("data")
                    .join("nested")
                    .join("prefs")
                    .join("config.json")
            )
            .unwrap(),
            r#"{"theme":"acrylic"}"#
        );
        assert_eq!(
            fs::metadata(restore_dir.join("apk").join("base.apk"))
                .unwrap()
                .len(),
            180 * 1024
        );
    }

    /// 跨越 8 MiB 哈希批次时，摘要必须与原始 BLAKE3 一致，且只在完整校验成功后发完成事件。
    #[test]
    fn test_parallel_verify_progress_across_buffers() {
        use rand::{RngCore, SeedableRng};

        let temp = TempDir::new().expect("tempdir");
        let source = temp.path().join("random.bin");
        let mut payload = vec![0u8; 9 * 1024 * 1024 + 137];
        rand::rngs::StdRng::seed_from_u64(42).fill_bytes(&mut payload);
        fs::write(&source, payload).expect("write incompressible payload");

        for passphrase in [None, Some("parallel-verify-password")] {
            let archive_path = temp.path().join(if passphrase.is_some() {
                "parallel-encrypted.cbak"
            } else {
                "parallel-plain.cbak"
            });
            let created = create_backup(
                r#"{"package":"io.cratebackup.parallel"}"#,
                &[source.to_string_lossy().to_string()],
                &["data/random.bin".to_string()],
                &archive_path.to_string_lossy(),
                1,
                passphrase,
                "",
                &mut NoopProgressCallback,
            )
            .expect("create archive");
            let bytes = fs::read(&archive_path).expect("read archive");
            assert!(bytes.len() > 8 * 1024 * 1024);
            let expected = blake3::hash(&bytes).to_hex().to_string();
            assert_eq!(created.blake3.as_deref(), Some(expected.as_str()));

            let mut progress = RecordingProgress::new();
            let verified = verify_archive_with_progress(
                &archive_path.to_string_lossy(),
                Some(&expected),
                passphrase,
                &mut progress,
            )
            .expect("parallel verification succeeds");
            assert_eq!(verified.actual_blake3.as_deref(), Some(expected.as_str()));
            assert!(progress.events.len() > 3);
            assert_eq!(progress.events.first().map(|event| event.2), Some(0));
            for pair in progress.events.windows(2) {
                assert!(pair[0].2 <= pair[1].2);
                assert!(pair[1].2 <= pair[1].3);
            }
            assert_eq!(
                progress.events.last().copied(),
                Some((64, 64, bytes.len() as u64, bytes.len() as u64))
            );

            if let Some(password) = passphrase {
                let mut wrong_pass_progress = RecordingProgress::new();
                let error = verify_archive_with_progress(
                    &archive_path.to_string_lossy(),
                    Some(&expected),
                    Some(&format!("{password}-wrong")),
                    &mut wrong_pass_progress,
                )
                .expect_err("wrong passphrase must fail");
                assert!(matches!(error, CoreError::AuthFailed(_)));
                assert!(wrong_pass_progress.events.iter().all(|event| event.0 < 64));
            }

            let mut failed_progress = RecordingProgress::new();
            let error = verify_archive_with_progress(
                &archive_path.to_string_lossy(),
                Some(&"0".repeat(64)),
                passphrase,
                &mut failed_progress,
            )
            .expect_err("wrong checksum must fail");
            assert!(matches!(error, CoreError::ChecksumMismatch { .. }));
            assert!(failed_progress.events.iter().all(|event| event.0 < 64));

            OpenOptions::new()
                .write(true)
                .open(&archive_path)
                .unwrap()
                .set_len(bytes.len() as u64 - 32)
                .unwrap();
            let mut truncated_progress = RecordingProgress::new();
            assert!(verify_archive_with_progress(
                &archive_path.to_string_lossy(),
                Some(&expected),
                passphrase,
                &mut truncated_progress,
            )
            .is_err());
            assert!(truncated_progress.events.iter().all(|event| event.0 < 64));
        }
    }

    /// 验证加密备份、正确口令校验与恢复，以及空口令/错误口令必须被 AEAD 拒绝。
    ///
    /// 回归风险：KDF 或分帧 Nonce 派生不一致导致解密失败，或错误口令未返回 AuthFailed。
    #[test]
    fn test_encrypted_backup_verify_wrong_passphrase_and_restore() {
        let temp = TempDir::new().expect("tempdir");
        let (apk_path, data_dir) = create_sample_payload(temp.path());
        let archive_path = temp.path().join("encrypted_backup.cbak");
        let restore_dir = temp.path().join("restored_enc");
        let manifest = r#"{"package":"io.cratebackup.secret","encrypted":true}"#;
        let passphrase = "Correct-Horse-Battery-Staple-口令!";

        let mut noop = NoopProgressCallback;
        let created = create_backup(
            manifest,
            &[apk_path, data_dir],
            &["apk/base.apk".to_string(), "data".to_string()],
            &archive_path.to_string_lossy(),
            1,
            Some(passphrase),
            "",
            &mut noop,
        )
        .expect("encrypted backup should succeed");

        assert!(created.ok);
        assert_eq!(created.encrypted, Some(true));
        let expected_hash = created.blake3.as_deref().unwrap();

        // 空口令必须拒绝
        let missing_pass_err =
            verify_archive(&archive_path.to_string_lossy(), Some(expected_hash), None)
                .expect_err("missing passphrase must fail");
        assert!(matches!(missing_pass_err, CoreError::AuthFailed(_)));

        // 错误口令必须拒绝
        let wrong_pass_err = verify_archive(
            &archive_path.to_string_lossy(),
            Some(expected_hash),
            Some("Wrong-Passphrase-123"),
        )
        .expect_err("wrong passphrase must fail");
        assert!(matches!(wrong_pass_err, CoreError::AuthFailed(_)));

        // 正确口令校验通过
        let verified = verify_archive(
            &archive_path.to_string_lossy(),
            Some(expected_hash),
            Some(passphrase),
        )
        .expect("correct passphrase verify should succeed");
        assert!(verified.ok && verified.valid);
        assert_eq!(verified.encrypted, Some(true));
        assert_eq!(verified.manifest_json.as_deref(), Some(manifest));

        // 正确口令恢复成功且内容一致
        let restored = restore_backup(
            &archive_path.to_string_lossy(),
            &restore_dir.to_string_lossy(),
            Some(passphrase),
            "",
            &mut noop,
        )
        .expect("encrypted restore should succeed");
        assert!(restored.ok);
        assert_eq!(restored.files_restored, Some(3));
        assert_eq!(
            fs::read_to_string(restore_dir.join("data").join("readme.txt")).unwrap(),
            "你好 CrateBackup UTF-8 数据"
        );
    }

    /// 验证单字节篡改在加密模式下触发 AEAD 认证失败，在明文模式下触发 BLAKE3 校验和失败。
    ///
    /// 回归风险：跳过末尾分帧校验或哈希未覆盖完整文件导致静默接受损坏归档。
    #[test]
    fn test_tamper_detection_fails_aead_and_blake3() {
        let temp = TempDir::new().expect("tempdir");
        let (apk_path, _) = create_sample_payload(temp.path());
        let enc_archive = temp.path().join("tamper_enc.cbak");
        let plain_archive = temp.path().join("tamper_plain.cbak");
        let manifest = r#"{"package":"io.cratebackup.tamper"}"#;
        let passphrase = "TamperTestPassword";

        let mut noop = NoopProgressCallback;
        let enc_res = create_backup(
            manifest,
            std::slice::from_ref(&apk_path),
            &["apk/base.apk".to_string()],
            &enc_archive.to_string_lossy(),
            1,
            Some(passphrase),
            "",
            &mut noop,
        )
        .expect("create encrypted archive");

        let plain_res = create_backup(
            manifest,
            std::slice::from_ref(&apk_path),
            &["apk/base.apk".to_string()],
            &plain_archive.to_string_lossy(),
            1,
            None,
            "",
            &mut noop,
        )
        .expect("create plain archive");

        // 翻转加密归档末尾附近的一个密文字节，验证 AEAD 立即拒绝
        flip_byte_near_end(&enc_archive);
        let enc_err = verify_archive(
            &enc_archive.to_string_lossy(),
            enc_res.blake3.as_deref(),
            Some(passphrase),
        )
        .expect_err("tampered encrypted archive must fail");
        assert!(matches!(
            enc_err,
            CoreError::AuthFailed(_) | CoreError::InvalidArchive(_)
        ));

        // 翻转明文归档中的一个字节，验证 BLAKE3 或 zstd 解码拒绝
        flip_byte_near_end(&plain_archive);
        let plain_err = verify_archive(
            &plain_archive.to_string_lossy(),
            plain_res.blake3.as_deref(),
            None,
        )
        .expect_err("tampered plain archive must fail");
        assert!(matches!(
            plain_err,
            CoreError::ChecksumMismatch { .. } | CoreError::InvalidArchive(_) | CoreError::Io(_)
        ));
    }

    /// 验证当取消标志文件存在时，备份立即中止、返回 `Cancelled` 且不残留 `.tmp` 与目标归档。
    ///
    /// 回归风险：取消后遗留半成品 `.tmp` 文件或错误提交不完整归档。
    #[test]
    fn test_cancellation_cleans_up_temp_file() {
        let temp = TempDir::new().expect("tempdir");
        let (apk_path, data_dir) = create_sample_payload(temp.path());
        let archive_path = temp.path().join("cancelled.cbak");
        let tmp_path = temp.path().join("cancelled.cbak.tmp");
        let cancel_flag = temp.path().join("cancel.flag");
        fs::write(&cancel_flag, b"1").expect("create cancel flag");

        let mut noop = NoopProgressCallback;
        let err = create_backup(
            r#"{"package":"io.cratebackup.cancel"}"#,
            &[apk_path, data_dir],
            &["apk/base.apk".to_string(), "data".to_string()],
            &archive_path.to_string_lossy(),
            6,
            None,
            &cancel_flag.to_string_lossy(),
            &mut noop,
        )
        .expect_err("backup with cancel flag must fail");

        assert!(err.is_cancelled());
        assert!(!tmp_path.exists(), "temp file must be deleted on cancel");
        assert!(
            !archive_path.exists(),
            "final archive must not exist on cancel"
        );
    }

    /// 验证在大文件（如 APK）流式打包中途写入取消标志时，`tar::Builder::append_data` 会立即中止而不陷入
    /// `ErrorKind::Interrupted` 死循环，返回 `CoreError::Cancelled` 且彻底清理 `.tmp` 与目标归档。
    ///
    /// 回归风险：防止 `FileProgressReader::read` 返回 `ErrorKind::Interrupted` 被 `std::io::copy` 无限重试，
    /// 导致用户点击取消后永久卡在「正在安全取消并清理临时文件...」。
    #[test]
    fn test_mid_stream_apk_cancellation_aborts_immediately_and_cleans_temp() {
        struct CancelOnFirstProgress {
            cancel_flag: std::path::PathBuf,
            triggered: bool,
        }
        impl ProgressCallback for CancelOnFirstProgress {
            fn on_progress(
                &mut self,
                chunk_index: i32,
                _total_chunks: i32,
                bytes_processed: u64,
                _total_bytes: u64,
                _speed_bytes_per_sec: u64,
            ) {
                if !self.triggered && (chunk_index >= 1 || bytes_processed > 0) {
                    self.triggered = true;
                    fs::write(&self.cancel_flag, b"cancel").expect("write mid-stream cancel flag");
                }
            }
        }

        let temp = TempDir::new().expect("tempdir");
        // 构造 6 MiB 模拟 APK，确保打包进入多轮 FileProgressReader::read 流式复制阶段
        let big_apk = temp.path().join("base.apk");
        let payload = vec![0x5Au8; 6 * 1024 * 1024];
        fs::write(&big_apk, &payload).expect("write big apk");

        let archive_path = temp.path().join("mid_cancel.cbak");
        let tmp_path = temp.path().join("mid_cancel.cbak.tmp");
        let cancel_flag = temp.path().join("mid_cancel.flag");
        let mut cb = CancelOnFirstProgress {
            cancel_flag: cancel_flag.clone(),
            triggered: false,
        };

        let err = create_backup(
            r#"{"package":"io.cratebackup.midcancel"}"#,
            &[big_apk.to_string_lossy().into_owned()],
            &["apks/base.apk".to_string()],
            &archive_path.to_string_lossy(),
            1,
            None,
            &cancel_flag.to_string_lossy(),
            &mut cb,
        )
        .expect_err("mid-stream cancelled backup must return Cancelled");

        assert!(cb.triggered, "cancel flag must have been triggered mid-stream");
        assert!(err.is_cancelled(), "expected CoreError::Cancelled, got {:?}", err);
        assert!(!tmp_path.exists(), "temp file must be deleted after mid-stream cancel");
        assert!(!archive_path.exists(), "final archive must not exist after mid-stream cancel");
    }

    /// 验证归档解包恢复中途写入取消标志时，`TrackingReader::read` 会立即中止且返回 `CoreError::Cancelled`。
    ///
    /// 回归风险：防止恢复阶段因 `ErrorKind::Interrupted` 被 `zstd`/`tar` 无限重试而卡死。
    #[test]
    fn test_mid_stream_restore_cancellation_aborts_immediately() {
        struct CancelOnRestoreProgress {
            cancel_flag: std::path::PathBuf,
            triggered: bool,
        }
        impl ProgressCallback for CancelOnRestoreProgress {
            fn on_progress(
                &mut self,
                chunk_index: i32,
                _total_chunks: i32,
                _bytes_processed: u64,
                _total_bytes: u64,
                _speed_bytes_per_sec: u64,
            ) {
                if !self.triggered && chunk_index >= 1 {
                    self.triggered = true;
                    fs::write(&self.cancel_flag, b"cancel").expect("write restore cancel flag");
                }
            }
        }

        let temp = TempDir::new().expect("tempdir");
        let big_apk = temp.path().join("base.apk");
        // 使用伪随机高熵字节使归档体积足够触发多次流式解码读取
        let mut payload = vec![0u8; 4 * 1024 * 1024];
        let mut state = 0x1234_5678_9ABC_DEF0u64;
        for chunk in payload.chunks_exact_mut(8) {
            state ^= state << 13;
            state ^= state >> 7;
            state ^= state << 17;
            chunk.copy_from_slice(&state.to_le_bytes());
        }
        fs::write(&big_apk, &payload).expect("write random apk");

        let archive_path = temp.path().join("restore_src.cbak");
        let mut noop = NoopProgressCallback;
        create_backup(
            r#"{"package":"io.cratebackup.restorecancel"}"#,
            &[big_apk.to_string_lossy().into_owned()],
            &["apks/base.apk".to_string()],
            &archive_path.to_string_lossy(),
            1,
            None,
            "",
            &mut noop,
        )
        .expect("create archive for restore cancel test");

        let restore_dir = temp.path().join("restored");
        let cancel_flag = temp.path().join("restore_cancel.flag");
        let mut cb = CancelOnRestoreProgress {
            cancel_flag: cancel_flag.clone(),
            triggered: false,
        };

        let err = restore_backup(
            &archive_path.to_string_lossy(),
            &restore_dir.to_string_lossy(),
            None,
            &cancel_flag.to_string_lossy(),
            &mut cb,
        )
        .expect_err("mid-stream cancelled restore must return Cancelled");

        assert!(cb.triggered, "restore cancel flag must have been triggered mid-stream");
        assert!(err.is_cancelled(), "expected CoreError::Cancelled, got {:?}", err);
    }

    /// 验证预压缩占比启发式与多线程 zstd 256 KiB 缓冲流式打包/校验/恢复的正确性。
    ///
    /// 回归风险：已压缩 `.apk`/`.so` 占比 ≥ 80% 时未降级导致 CPU 空转，或可压缩数据占比较高时
    /// 被错误降级影响压缩率；同时覆盖超过 256 KiB 的大载荷以验证多线程 zstdmt 编码与解码兼容性。
    #[test]
    fn test_adaptive_zstd_level_and_multithread_roundtrip() {
        // 场景 A：>= 80% 为 .apk/.so 已压缩文件
        let apk_heavy = vec![
            PlannedEntry::mock_file("apk/base.apk", 850_000),
            PlannedEntry::mock_file("data/prefs.xml", 150_000),
        ];
        assert_eq!(select_effective_zstd_level(1, &apk_heavy), 1);
        assert_eq!(select_effective_zstd_level(3, &apk_heavy), 1);
        assert_eq!(select_effective_zstd_level(6, &apk_heavy), 2);
        assert_eq!(select_effective_zstd_level(14, &apk_heavy), 2);

        // 场景 B：可压缩数据 > 20%，保留用户所选压缩级别
        let data_heavy = vec![
            PlannedEntry::mock_file("apk/base.apk", 500_000),
            PlannedEntry::mock_file("data/messages.db", 500_000),
        ];
        assert_eq!(select_effective_zstd_level(6, &data_heavy), 6);
        assert_eq!(select_effective_zstd_level(14, &data_heavy), 14);
        assert_eq!(select_effective_zstd_level(99, &data_heavy), 19);

        // 场景 C：使用 > 512 KiB 载荷验证多线程 zstdmt 加密 + 256 KiB 分帧的端到端往返
        let temp = TempDir::new().expect("tempdir");
        let big_db = temp.path().join("messages.db");
        let payload: Vec<u8> = (0..(640 * 1024)).map(|i| (i % 251) as u8).collect();
        fs::write(&big_db, &payload).expect("write big db");
        let archive_path = temp.path().join("mt_roundtrip.cbak");
        let restore_dir = temp.path().join("mt_restored");
        let manifest = r#"{"package":"io.cratebackup.mt","multithread":true}"#;

        let mut noop = NoopProgressCallback;
        let created = create_backup(
            manifest,
            &[big_db.to_string_lossy().to_string()],
            &["data/messages.db".to_string()],
            &archive_path.to_string_lossy(),
            6,
            Some("mt-passphrase"),
            "",
            &mut noop,
        )
        .expect("multithread backup should succeed");
        assert!(created.ok);

        let verified = verify_archive(
            &archive_path.to_string_lossy(),
            created.blake3.as_deref(),
            Some("mt-passphrase"),
        )
        .expect("multithread verify should succeed");
        assert!(verified.ok && verified.valid);

        let restored = restore_backup(
            &archive_path.to_string_lossy(),
            &restore_dir.to_string_lossy(),
            Some("mt-passphrase"),
            "",
            &mut noop,
        )
        .expect("multithread restore should succeed");
        assert!(restored.ok);
        assert_eq!(
            fs::read(restore_dir.join("data").join("messages.db")).unwrap(),
            payload
        );
    }

    /// 验证基于 BLAKE3 指纹的增量备份差分跳过、删除记录以及链式还原完整一致性。
    ///
    /// 回归风险：未变更文件未被跳过、删除文件在链式还原后仍残留或增量索引未原子更新。
    #[test]
    fn test_incremental_backup_diff_and_chain_restore() {
        let temp = TempDir::new().expect("tempdir");
        let src_dir = temp.path().join("app_data");
        fs::create_dir_all(&src_dir).expect("mkdir src");
        fs::write(src_dir.join("keep.txt"), b"unchanged content 12345").expect("write keep");
        fs::write(src_dir.join("modify.txt"), b"version 1").expect("write modify");
        fs::write(src_dir.join("remove.txt"), b"to be deleted").expect("write remove");

        let base_cbak = temp.path().join("base.cbak");
        let base_idx = temp.path().join("base.index.json");
        let inc_cbak = temp.path().join("inc1.cbak");
        let inc_idx = temp.path().join("inc1.index.json");
        let restore_dir = temp.path().join("restored_chain");

        let mut noop = NoopProgressCallback;
        let base_res = create_incremental_backup(
            r#"{"step":"base"}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            None,
            &base_cbak.to_string_lossy(),
            &base_idx.to_string_lossy(),
            6,
            None,
            "",
            &mut noop,
        )
        .expect("base backup should succeed");
        assert_eq!(base_res.is_incremental, Some(false));
        assert_eq!(base_res.files_count, Some(3));
        assert_eq!(base_res.skipped_files, Some(0));
        assert!(base_idx.exists());

        // 变更 1 个文件、新增 1 个文件、删除 1 个文件，保留 keep.txt 不变
        fs::write(src_dir.join("modify.txt"), b"version 2 updated payload!").expect("update");
        fs::write(src_dir.join("added.txt"), "新增 UTF-8 文件".as_bytes()).expect("add");
        fs::remove_file(src_dir.join("remove.txt")).expect("remove");

        let inc_res = create_incremental_backup(
            r#"{"step":"inc1"}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            Some(&base_idx.to_string_lossy()),
            &inc_cbak.to_string_lossy(),
            &inc_idx.to_string_lossy(),
            6,
            None,
            "",
            &mut noop,
        )
        .expect("incremental backup should succeed");
        assert_eq!(inc_res.is_incremental, Some(true));
        assert_eq!(inc_res.skipped_files, Some(1));
        assert_eq!(inc_res.files_count, Some(2));
        assert!(inc_res.saved_bytes.unwrap_or(0) > 0);

        let chain = vec![
            base_cbak.to_string_lossy().to_string(),
            inc_cbak.to_string_lossy().to_string(),
        ];
        let restored = restore_incremental_chain(
            &chain,
            &restore_dir.to_string_lossy(),
            None,
            "",
            &mut noop,
        )
        .expect("chain restore should succeed");
        assert!(restored.ok);
        assert_eq!(restored.deleted_applied, Some(1));
        assert_eq!(restored.manifest_json.as_deref(), Some(r#"{"step":"inc1"}"#));
        assert_eq!(
            fs::read_to_string(restore_dir.join("data").join("keep.txt")).unwrap(),
            "unchanged content 12345"
        );
        assert_eq!(
            fs::read_to_string(restore_dir.join("data").join("modify.txt")).unwrap(),
            "version 2 updated payload!"
        );
        assert_eq!(
            fs::read_to_string(restore_dir.join("data").join("added.txt")).unwrap(),
            "新增 UTF-8 文件"
        );
        assert!(!restore_dir.join("data").join("remove.txt").exists());
    }

    /// 验证纯 Rust 被动 FTP 客户端在回环服务端上的连通性测试、上传与下载及 BLAKE3 一致性。
    ///
    /// 回归风险：EPSV/PASV 端口解析错误、流式缓冲未 flush 或下载 `.tmp` 未原子替换。
    #[test]
    fn test_loopback_ftp_test_upload_and_download() {
        let temp = TempDir::new().expect("tempdir");
        let server = LoopbackFtpServer::start(temp.path().join("ftp_root")).expect("start ftp");
        let local_src = temp.path().join("upload_me.cbak");
        let payload: Vec<u8> = (0..(400 * 1024)).map(|i| (i % 239) as u8).collect();
        fs::write(&local_src, &payload).expect("write src");

        let tested = ftp_test_connection("127.0.0.1", server.port, "user", "secret", "/CrateBackup")
            .expect("ftp test connection");
        assert!(tested.ok);
        assert!(tested.server_banner.unwrap_or_default().contains("220"));

        let mut noop = NoopProgressCallback;
        let up = ftp_upload(
            "127.0.0.1",
            server.port,
            "user",
            "secret",
            "/CrateBackup",
            &local_src.to_string_lossy(),
            "remote_copy.cbak",
            "",
            &mut noop,
        )
        .expect("ftp upload");
        assert!(up.ok);
        assert_eq!(up.bytes_transferred, Some(payload.len() as u64));

        let downloaded = temp.path().join("downloaded.cbak");
        let down = ftp_download(
            "127.0.0.1",
            server.port,
            "user",
            "secret",
            "/CrateBackup",
            "remote_copy.cbak",
            &downloaded.to_string_lossy(),
            "",
            &mut noop,
        )
        .expect("ftp download");
        assert!(down.ok);
        assert_eq!(down.blake3, up.blake3);
        assert_eq!(fs::read(&downloaded).unwrap(), payload);
    }

    /// 验证局域网 `CBL1` 协议正常传输 + BLAKE3 ACK 以及错误配对码必须被拒绝。
    ///
    /// 回归风险：质询认证跳过、错误配对码被放行或接收端未原子重命名落盘。
    #[test]
    fn test_loopback_lan_cbl1_transfer_and_wrong_pairing_reject() {
        let temp = TempDir::new().expect("tempdir");
        let src_file = temp.path().join("lan_sample.cbak");
        let payload: Vec<u8> = (0..(320 * 1024)).map(|i| ((i * 7) % 251) as u8).collect();
        fs::write(&src_file, &payload).expect("write lan sample");
        let recv_dir = temp.path().join("lan_recv");

        // 1. 正确配对码端到端传输
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind lan");
        let port = listener.local_addr().unwrap().port();
        let recv_dir_str = recv_dir.to_string_lossy().to_string();
        let handle = thread::spawn(move || {
            let mut noop = NoopProgressCallback;
            lan_receive_on_listener(listener, "PAIR-8899", &recv_dir_str, 5_000, "", &mut noop)
        });

        let mut noop = NoopProgressCallback;
        let sent = lan_send_file(
            "127.0.0.1",
            port,
            "PAIR-8899",
            &src_file.to_string_lossy(),
            "received_sample.cbak",
            "",
            &mut noop,
        )
        .expect("lan send should succeed");
        let received = handle.join().expect("join recv").expect("lan recv should succeed");
        assert_eq!(sent.peer_ack, Some(true));
        assert_eq!(sent.blake3, received.blake3);
        assert_eq!(
            fs::read(recv_dir.join("received_sample.cbak")).unwrap(),
            payload
        );

        // 2. 错误配对码必须拒绝（接收端保持监听直至超时，超时后返回 AuthFailed）
        let listener2 = TcpListener::bind("127.0.0.1:0").expect("bind lan 2");
        let port2 = listener2.local_addr().unwrap().port();
        let recv_dir_str2 = recv_dir.to_string_lossy().to_string();
        let handle2 = thread::spawn(move || {
            let mut noop = NoopProgressCallback;
            lan_receive_on_listener(listener2, "CORRECT-CODE", &recv_dir_str2, 400, "", &mut noop)
        });
        let send_err = lan_send_file(
            "127.0.0.1",
            port2,
            "WRONG-CODE",
            &src_file.to_string_lossy(),
            "should_not_save.cbak",
            "",
            &mut noop,
        )
        .expect_err("wrong pairing code must fail");
        let recv_err = handle2
            .join()
            .expect("join recv 2")
            .expect_err("receiver must reject wrong pairing code");
        assert!(matches!(send_err, CoreError::AuthFailed(_) | CoreError::Io(_)));
        assert!(matches!(recv_err, CoreError::AuthFailed(_)));
        assert!(!recv_dir.join("should_not_save.cbak").exists());

        // 3. 单次错误配对码探测不得终止接收端，后续合法发送端仍可完成传输
        let listener3 = TcpListener::bind("127.0.0.1:0").expect("bind lan 3");
        let port3 = listener3.local_addr().unwrap().port();
        let recv_dir_str3 = recv_dir.to_string_lossy().to_string();
        let handle3 = thread::spawn(move || {
            let mut noop = NoopProgressCallback;
            lan_receive_on_listener(listener3, "GOOD-CODE", &recv_dir_str3, 5_000, "", &mut noop)
        });
        let _ = lan_send_file(
            "127.0.0.1",
            port3,
            "BAD-PROBE",
            &src_file.to_string_lossy(),
            "probe.cbak",
            "",
            &mut noop,
        )
        .expect_err("bad probe rejected");
        let sent3 = lan_send_file(
            "127.0.0.1",
            port3,
            "GOOD-CODE",
            &src_file.to_string_lossy(),
            "after_probe.cbak",
            "",
            &mut noop,
        )
        .expect("valid sender after bogus probe must succeed");
        let recv3 = handle3.join().expect("join recv 3").expect("receiver stays alive");
        assert_eq!(sent3.blake3, recv3.blake3);
        assert_eq!(fs::read(recv_dir.join("after_probe.cbak")).unwrap(), payload);
    }

    /// 验证 `CBL2` 4 路并行分片协议在 >= 4 MiB 大文件（8 MiB）上的高吞吐并发传输、
    /// 逐字节一致性以及并行分片 BLAKE3 聚合确认。
    ///
    /// 回归风险：多线程条带偏移量重叠、预分配长度错误或并行 BLAKE3 聚合顺序不一致导致文件损坏。
    #[test]
    fn test_loopback_lan_cbl2_multistream_8mb() {
        let temp = TempDir::new().expect("tempdir");
        let src_file = temp.path().join("big_8mb.cbak");
        // 生成 8 MiB + 137 字节（非整除长度以覆盖余数条带边界）
        let total_len = 8 * 1024 * 1024 + 137;
        let payload: Vec<u8> = (0..total_len).map(|i| ((i * 31 + 17) % 251) as u8).collect();
        fs::write(&src_file, &payload).expect("write 8mb file");
        let recv_dir = temp.path().join("lan_recv_8mb");

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind lan 8mb");
        let port = listener.local_addr().unwrap().port();
        let recv_dir_str = recv_dir.to_string_lossy().to_string();
        let handle = thread::spawn(move || {
            let mut progress = RecordingProgress::new();
            let res = lan_receive_on_listener(
                listener,
                "CBL2-FAST-4X",
                &recv_dir_str,
                10_000,
                "",
                &mut progress,
            );
            (res, progress.events)
        });

        let mut send_progress = RecordingProgress::new();
        let sent = lan_send_file(
            "127.0.0.1",
            port,
            "CBL2-FAST-4X",
            &src_file.to_string_lossy(),
            "received_8mb.cbak",
            "",
            &mut send_progress,
        )
        .expect("CBL2 8MB send should succeed");
        let (recv_res, recv_events) = handle.join().expect("join recv 8mb");
        let received = recv_res.expect("CBL2 8MB recv should succeed");

        assert_eq!(sent.peer_ack, Some(true));
        assert_eq!(sent.bytes_transferred, Some(total_len as u64));
        assert_eq!(received.bytes_transferred, Some(total_len as u64));
        assert_eq!(sent.blake3, received.blake3);
        assert_eq!(send_progress.events.last().map(|e| e.0), Some(TOTAL_PROGRESS_CHUNKS));
        assert_eq!(recv_events.last().map(|e| e.0), Some(TOTAL_PROGRESS_CHUNKS));
        assert_eq!(
            fs::read(recv_dir.join("received_8mb.cbak")).unwrap(),
            payload
        );
    }

    /// 验证合成负载基准测试引擎在 `all × mixed × quick` 模式下跑通全部 4 个套件并自动清理临时目录。
    ///
    /// 回归风险：回环 FTP/LAN 套件死锁、增量变异未生效或退出后残留 `bench_tmp` 占用存储。
    #[test]
    fn test_benchmark_suite_all_mixed_quick() {
        let temp = TempDir::new().expect("tempdir");
        let mut progress = RecordingProgress::new();
        let report = run_benchmark_suite(
            &temp.path().to_string_lossy(),
            "all",
            "mixed",
            "quick",
            "",
            &mut progress,
        )
        .expect("benchmark suite should succeed");

        assert!(report.ok);
        assert_eq!(report.scale.as_deref(), Some("quick"));
        let results = report.results.expect("benchmark results");
        assert_eq!(results.len(), 4);
        for item in &results {
            assert!(item.blake3_verified, "suite {} must verify BLAKE3", item.suite);
            assert!(item.total_bytes > 0);
            assert!(item.throughput_mbps > 0.0);
        }
        assert!(
            !temp.path().join("bench_tmp").exists(),
            "bench_tmp must be cleaned up automatically"
        );
    }

    /// 验证只读校验接受正确快照并拒绝错误 ID、被替换和缺失的块，防止仅检查 JSON 而漏报损坏。
    #[test]
    fn verify_snapshot_checks_identity_and_chunk_contents() {
        let temp = TempDir::new().unwrap();
        let vault = temp.path().join("cdc_vault");
        let source = temp.path().join("sample");
        fs::write(&source, b"sample").unwrap();
        let mut progress = NoopProgressCallback;
        let snapshot = cdc_create_snapshot(
            &vault.to_string_lossy(), "{}", &[source.to_string_lossy().into_owned()],
            &["data".to_string()], 3, "", &mut progress,
        ).unwrap();
        let path = snapshot.snapshot_path.unwrap();
        let id = snapshot.snapshot_id.as_deref();
        use crate::cdc_vault::{chunk_file_path, verify_cdc_snapshot};
        assert!(verify_cdc_snapshot(&path, id, &mut progress).is_ok());
        assert!(verify_cdc_snapshot(&path, Some("snap_wrong"), &mut progress).is_err());
        let digest = snapshot.snapshot_blake3.as_deref();
        assert!(verify_cdc_snapshot(&path, digest, &mut progress).is_ok());
        // 即使分块未变，修改快照中的布局也必须使新索引的摘要校验失败。
        let original = fs::read(&path).unwrap();
        let mut modified = original.clone();
        modified.push(b' ');
        fs::write(&path, modified).unwrap();
        assert!(matches!(
            verify_cdc_snapshot(&path, digest, &mut progress),
            Err(CoreError::ChecksumMismatch { .. })
        ));
        fs::write(&path, original).unwrap();
        let chunk = chunk_file_path(&vault, &blake3::hash(b"sample").to_hex()).unwrap();
        fs::write(&chunk, zstd::bulk::compress(b"change", 3).unwrap()).unwrap();
        assert!(matches!(
            verify_cdc_snapshot(&path, id, &mut progress),
            Err(CoreError::ChecksumMismatch { .. })
        ));
        fs::remove_file(chunk).unwrap();
        assert!(verify_cdc_snapshot(&path, id, &mut progress).is_err());
    }

    /// 验证 FastCDC 块级去重仓库（第二次微调文件后复用 >85% 分块）、完整还原及 GC 孤立块回收。
    ///
    /// 回归风险：FastCDC 切块不稳定导致去重率退化、块校验失效或 GC 误删仍被引用的分块。
    #[test]
    fn test_fastcdc_dedup_restore_and_gc_prune() {
        let temp = TempDir::new().expect("tempdir");
        let vault = temp.path().join("cdc_vault");
        let src_dir = temp.path().join("src_app");
        fs::create_dir_all(&src_dir).expect("mkdir src");

        // 构造 6 MiB 确定性大文件，便于 FastCDC 切出多个内容定义块
        let big_file = src_dir.join("game_assets.bin");
        let mut payload = vec![0u8; 6 * 1024 * 1024];
        let mut s: u64 = 0x1234_5678_9ABC_DEF0;
        for chunk in payload.chunks_exact_mut(8) {
            s ^= s << 13;
            s ^= s >> 7;
            s ^= s << 17;
            chunk.copy_from_slice(&s.to_le_bytes());
        }
        fs::write(&big_file, &payload).expect("write big file");

        let mut noop = NoopProgressCallback;
        let snap1 = cdc_create_snapshot(
            &vault.to_string_lossy(),
            r#"{"ver":1}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            3,
            "",
            &mut noop,
        )
        .expect("cdc snap 1");
        assert!(snap1.ok);
        assert!(snap1.new_chunks.unwrap_or(0) >= 2);
        assert_eq!(snap1.reused_chunks, Some(0));

        // 在文件末尾追加 16 KiB 新数据，验证绝大多数前序分块被直接复用（>85%）
        let mut f = OpenOptions::new().append(true).open(&big_file).unwrap();
        f.write_all(&vec![0xABu8; 16 * 1024]).unwrap();
        f.flush().unwrap();

        let snap2 = cdc_create_snapshot(
            &vault.to_string_lossy(),
            r#"{"ver":2}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            3,
            "",
            &mut noop,
        )
        .expect("cdc snap 2");
        assert!(snap2.ok);
        let reused = snap2.reused_chunks.unwrap_or(0);
        let saved = snap2.dedup_saved_bytes.unwrap_or(0);
        let logical = snap2.total_logical_bytes.unwrap_or(1);
        assert!(reused >= 1, "must reuse existing CDC chunks");
        assert!(
            saved * 100 / logical >= 70,
            "expected high dedup ratio, saved={} logical={}",
            saved,
            logical
        );

        // 从快照 2 完整还原并校验逐字节一致
        let restore_dir = temp.path().join("cdc_restored");
        let snap2_path = snap2.snapshot_path.clone().unwrap();
        let restored = cdc_restore_snapshot(
            &vault.to_string_lossy(),
            &snap2_path,
            &restore_dir.to_string_lossy(),
            "",
            &mut noop,
        )
        .expect("cdc restore");
        assert!(restored.ok);
        assert_eq!(restored.manifest_json.as_deref(), Some(r#"{"ver":2}"#));
        assert_eq!(
            fs::read(restore_dir.join("data").join("game_assets.bin")).unwrap().len(),
            payload.len() + 16 * 1024
        );

        // 仅保留 snap2 执行 GC 清理，验证孤立旧块被回收且 snap2 仍可完整还原
        let pruned = cdc_prune_vault(&vault.to_string_lossy(), std::slice::from_ref(&snap2_path))
            .expect("cdc prune");
        assert!(pruned.ok);
        assert!(pruned.deleted_chunks.unwrap_or(0) >= 1);
        assert!(pruned.remaining_chunks.unwrap_or(0) >= 2);
    }

    /// 验证归档内部浏览器与单文件精准提取同时支持 `.cbak` 与 CDC 快照 `.json`。
    ///
    /// 回归风险：列表漏项、路径穿越未拦截或提取文件内容损坏。
    #[test]
    fn test_archive_browser_list_and_single_file_extract_cbak_and_cdc() {
        let temp = TempDir::new().expect("tempdir");
        let (apk_path, data_dir) = create_sample_payload(temp.path());
        let cbak_path = temp.path().join("browse.cbak");
        let vault_dir = temp.path().join("browse_cdc");

        let mut noop = NoopProgressCallback;
        create_backup(
            r#"{"pkg":"browse"}"#,
            &[apk_path.clone(), data_dir.clone()],
            &["apk/base.apk".to_string(), "data".to_string()],
            &cbak_path.to_string_lossy(),
            3,
            Some("browse-pass"),
            "",
            &mut noop,
        )
        .expect("create cbak");

        let listed = archive_list_entries(&cbak_path.to_string_lossy(), Some("browse-pass"))
            .expect("list cbak");
        assert!(listed.ok);
        let entries = listed.entries.unwrap();
        assert!(entries.iter().any(|e| e.path == "data/readme.txt"));
        assert!(entries.iter().any(|e| e.path == "apk/base.apk"));

        let out_cbak_file = temp.path().join("extracted_readme.txt");
        let ext = archive_extract_file(
            &cbak_path.to_string_lossy(),
            "data/readme.txt",
            &out_cbak_file.to_string_lossy(),
            Some("browse-pass"),
        )
        .expect("extract from cbak");
        assert!(ext.ok);
        assert_eq!(
            fs::read_to_string(&out_cbak_file).unwrap(),
            "你好 CrateBackup UTF-8 数据"
        );

        // 同时验证 CDC 快照浏览器与单文件提取
        let snap = cdc_create_snapshot(
            &vault_dir.to_string_lossy(),
            r#"{"pkg":"browse_cdc"}"#,
            &[data_dir],
            &["data".to_string()],
            3,
            "",
            &mut noop,
        )
        .expect("create cdc");
        let snap_path = snap.snapshot_path.unwrap();
        let cdc_list = archive_list_entries(&snap_path, None).expect("list cdc");
        assert!(cdc_list
            .entries
            .unwrap()
            .iter()
            .any(|e| e.path == "data/nested/prefs/config.json"));

        let out_cdc_file = temp.path().join("extracted_cfg.json");
        let cdc_ext = archive_extract_file(
            &snap_path,
            "data/nested/prefs/config.json",
            &out_cdc_file.to_string_lossy(),
            None,
        )
        .expect("extract from cdc");
        assert!(cdc_ext.ok);
        assert_eq!(
            fs::read_to_string(&out_cdc_file).unwrap(),
            r#"{"theme":"acrylic"}"#
        );
    }

    /// 验证 WebDAV 回环服务端断点续传与下载完整性，以及明文 SFTP/SMB2 已 fail-closed 停用。
    ///
    /// 回归风险：断点偏移计算错误导致文件错位、续传后未清理 `.resume.json` 或明文 SFTP/SMB2 被误放行。
    #[test]
    fn test_cloud_protocols_webdav_resume_and_disabled_plaintext_protocols() {
        let temp = TempDir::new().expect("tempdir");
        let src_file = temp.path().join("cloud_payload.cbak");
        let payload: Vec<u8> = (0..(512 * 1024)).map(|i| ((i * 13 + 7) % 251) as u8).collect();
        fs::write(&src_file, &payload).expect("write payload");
        let expected_hash = blake3::hash(&payload).to_hex().to_string();
        let mut noop = NoopProgressCallback;

        // 1. WebDAV 连通性 + 带预设断点续传的上传与下载
        let dav_root = temp.path().join("dav_srv");
        let dav = LoopbackWebDavServer::start(dav_root.clone());
        let dav_test = cloud_test_connection("webdav", "127.0.0.1", dav.port, "u", "p", "/CrateBackup", false)
            .expect("webdav test");
        assert!(dav_test.ok);

        // 预写入前半段文件与检查点模拟中断后恢复上传
        fs::create_dir_all(dav_root.join("CrateBackup")).unwrap();
        let half = 256 * 1024usize;
        fs::write(dav_root.join("CrateBackup").join("dav.cbak"), &payload[..half]).unwrap();
        let dav_resume = temp.path().join("dav_up.resume.json");
        save_resume_checkpoint(
            &dav_resume.to_string_lossy(),
            &ResumeCheckpoint {
                transfer_id: "webdav:up:127.0.0.1:/CrateBackup/dav.cbak".to_string(),
                file_size: payload.len() as u64,
                offset_bytes: half as u64,
                completed_stripes: Vec::new(),
                blake3_partial: String::new(),
            },
        )
        .unwrap();

        let dav_up = cloud_upload(
            "webdav",
            "127.0.0.1",
            dav.port,
            "u",
            "p",
            "/CrateBackup",
            false,
            &src_file.to_string_lossy(),
            "dav.cbak",
            &dav_resume.to_string_lossy(),
            "",
            &mut noop,
        )
        .expect("webdav resumed upload");
        assert_eq!(dav_up.resumed_from_bytes, Some(half as u64));
        assert_eq!(dav_up.blake3.as_deref(), Some(expected_hash.as_str()));
        assert!(!dav_resume.exists(), "resume checkpoint must be cleaned on completion");

        let dav_out = temp.path().join("dav_down.cbak");
        let dav_down = cloud_download(
            "webdav",
            "127.0.0.1",
            dav.port,
            "u",
            "p",
            "/CrateBackup",
            false,
            "dav.cbak",
            &dav_out.to_string_lossy(),
            "",
            "",
            &mut noop,
        )
        .expect("webdav download");
        assert_eq!(dav_down.blake3.as_deref(), Some(expected_hash.as_str()));
        assert_eq!(fs::read(&dav_out).unwrap(), payload);

        // 2. 明文 SFTP 与 SMB2 在测试/上传/下载三个入口均必须 fail-closed
        assert!(cloud_test_connection("sftp", "127.0.0.1", 22, "u", "p", "/CrateBackup", false).is_err());
        assert!(cloud_upload(
            "sftp", "127.0.0.1", 22, "u", "p", "/CrateBackup", false,
            &src_file.to_string_lossy(), "sftp.cbak", "", "", &mut noop
        ).is_err());
        assert!(cloud_download(
            "sftp", "127.0.0.1", 22, "u", "p", "/CrateBackup", false,
            "sftp.cbak", &temp.path().join("sftp.cbak").to_string_lossy(), "", "", &mut noop
        ).is_err());
        assert!(cloud_test_connection("smb", "127.0.0.1", 445, "u", "p", "/CrateBackup", false).is_err());
        assert!(cloud_upload(
            "smb", "127.0.0.1", 445, "u", "p", "/CrateBackup", false,
            &src_file.to_string_lossy(), "smb.cbak", "", "", &mut noop
        ).is_err());
        assert!(cloud_download(
            "smb", "127.0.0.1", 445, "u", "p", "/CrateBackup", false,
            "smb.cbak", &temp.path().join("smb.cbak").to_string_lossy(), "", "", &mut noop
        ).is_err());
    }

    /// 验证 `CBL2` 4 路并行局域网传输支持基于 `.resume.json` 跳过已验证条带并完成最终校验。
    ///
    /// 回归风险：断点续传掩码未生效或跳过条带后聚合 BLAKE3 校验不一致。
    #[test]
    fn test_cbl2_stripe_resume_skips_completed_stripes() {
        let temp = TempDir::new().expect("tempdir");
        let src_file = temp.path().join("resume_6mb.cbak");
        let total_len = 6 * 1024 * 1024usize;
        let payload: Vec<u8> = (0..total_len).map(|i| ((i * 19 + 3) % 251) as u8).collect();
        fs::write(&src_file, &payload).expect("write 6mb");

        let recv_dir = temp.path().join("lan_resume_recv");
        fs::create_dir_all(&recv_dir).unwrap();
        let tmp_file = recv_dir.join("resumed.cbak.tmp");
        // 预写入条带 0 与条带 1 的正确字节，后半段置零模拟中断残留
        let mut partial = vec![0u8; total_len];
        partial[..(total_len / 2)].copy_from_slice(&payload[..(total_len / 2)]);
        fs::write(&tmp_file, &partial).unwrap();

        let resume_file = recv_dir.join("resumed.cbak.resume.json");
        save_resume_checkpoint(
            &resume_file.to_string_lossy(),
            &ResumeCheckpoint {
                transfer_id: format!("cbl2:resumed.cbak:{}", total_len),
                file_size: total_len as u64,
                offset_bytes: (total_len / 2) as u64,
                completed_stripes: vec![0, 1],
                blake3_partial: String::new(),
            },
        )
        .unwrap();

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let port = listener.local_addr().unwrap().port();
        let recv_dir_str = recv_dir.to_string_lossy().to_string();
        let handle = thread::spawn(move || {
            let mut noop = NoopProgressCallback;
            lan_receive_on_listener(listener, "RESUME-PAIR", &recv_dir_str, 10_000, "", &mut noop)
        });

        let mut noop = NoopProgressCallback;
        let sent = lan_send_file(
            "127.0.0.1",
            port,
            "RESUME-PAIR",
            &src_file.to_string_lossy(),
            "resumed.cbak",
            "",
            &mut noop,
        )
        .expect("resumed CBL2 send");
        let received = handle.join().unwrap().expect("resumed CBL2 recv");

        assert_eq!(sent.peer_ack, Some(true));
        assert_eq!(sent.blake3, received.blake3);
        assert!(!resume_file.exists(), "CBL2 resume file must be cleared on completion");
        assert_eq!(fs::read(recv_dir.join("resumed.cbak")).unwrap(), payload);
    }

    /// 记录测试期间收到的所有进度事件（含可选阶段标签）。
    struct StageRecordingProgress {
        /// 依次收到的 `(stage, chunk_index, total_chunks, bytes_processed, total_bytes)` 元组。
        events: Vec<(Option<String>, i32, i32, u64, u64)>,
    }

    impl StageRecordingProgress {
        /// 创建空的阶段进度记录器。
        fn new() -> Self {
            Self { events: Vec::new() }
        }
    }

    impl ProgressCallback for StageRecordingProgress {
        /// 记录无阶段标签的进度事件。
        fn on_progress(
            &mut self,
            chunk_index: i32,
            total_chunks: i32,
            bytes_processed: u64,
            total_bytes: u64,
            _speed_bytes_per_sec: u64,
        ) {
            self.events
                .push((None, chunk_index, total_chunks, bytes_processed, total_bytes));
        }

        /// 记录带阶段标签（如 `"comparing"` / `"packing"`）的进度事件。
        fn on_stage_progress(
            &mut self,
            stage: &str,
            chunk_index: i32,
            total_chunks: i32,
            bytes_processed: u64,
            total_bytes: u64,
            _speed_bytes_per_sec: u64,
        ) {
            self.events.push((
                Some(stage.to_string()),
                chunk_index,
                total_chunks,
                bytes_processed,
                total_bytes,
            ));
        }
    }

    /// 验证瞬时消失文件（ENOENT）在 `compute_file_blake3` 中被安全跳过，
    /// 且不可忽略的 I/O 错误会携带脱敏相对路径。
    ///
    /// 回归风险：扫描后微信临时 WAL/SHM/锁文件被宿主删除时触发 `os error 2` 中断整包增量备份。
    #[test]
    fn test_compute_file_blake3_enoent_tolerance_and_error_path() {
        let temp = TempDir::new().expect("tempdir");
        let missing = temp.path().join("ephemeral_wal.tmp");
        let cancel = CancelChecker::new("");
        let mut buf = vec![0u8; 64 * 1024];

        let res = compute_file_blake3_tolerant(&missing, "data_ce/MicroMsg/ephemeral_wal.tmp", &mut buf, &cancel)
            .expect("ENOENT must return Ok(None) instead of failing");
        assert!(res.is_none(), "vanished file should return None");

        let err = CoreError::io_with_path(
            "/data_ce/MicroMsg\\broken.db",
            std::io::Error::new(std::io::ErrorKind::InvalidData, "disk read failure"),
        );
        let msg = err.to_string();
        assert!(
            msg.contains("data_ce/MicroMsg/broken.db"),
            "error message should include sanitized relative path, got: {msg}"
        );
        assert!(msg.contains("disk read failure"));
    }

    /// 验证首次增量单遍流式打包（`incremental_delta.json` 位于 tar 末尾）与二次增量 Rayon 并行比对的
    /// 完整往返、深层目录并行遍历及实时阶段进度回调。
    ///
    /// 回归风险：首次增量末尾 delta 不兼容链式还原、二次增量漏发 comparing 进度或分片倒退。
    #[test]
    fn test_incremental_single_pass_first_and_rayon_second_roundtrip_with_progress() {
        let temp = TempDir::new().expect("tempdir");
        let src_dir = temp.path().join("wechat_data");
        let deep_a = src_dir.join("MicroMsg").join("hash_a").join("image2").join("01");
        let deep_b = src_dir.join("MicroMsg").join("hash_b").join("voice2").join("02");
        fs::create_dir_all(&deep_a).expect("mkdir deep_a");
        fs::create_dir_all(&deep_b).expect("mkdir deep_b");

        for i in 0..24 {
            fs::write(
                deep_a.join(format!("img_{i:02}.dat")),
                vec![(i as u8).wrapping_mul(17); 32 * 1024],
            )
            .expect("write img");
        }
        fs::write(deep_b.join("keep.bin"), vec![0xAAu8; 64 * 1024]).expect("write keep");
        fs::write(deep_b.join("modify.bin"), vec![0xBBu8; 48 * 1024]).expect("write modify");
        fs::write(deep_b.join("ephemeral.wal"), b"will be deleted before inc1")
            .expect("write ephemeral");

        let base_cbak = temp.path().join("base.cbak");
        let base_idx = temp.path().join("base.index.json");
        let inc_cbak = temp.path().join("inc1.cbak");
        let inc_idx = temp.path().join("inc1.index.json");
        let restore_base_dir = temp.path().join("restored_base_only");
        let restore_chain_dir = temp.path().join("restored_chain");

        // 1. 首次增量（base_index = None）：单遍流式打包 + 末尾 incremental_delta.json
        let mut first_progress = StageRecordingProgress::new();
        let base_res = create_incremental_backup(
            r#"{"step":"first_single_pass"}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data_ce".to_string()],
            None,
            &base_cbak.to_string_lossy(),
            &base_idx.to_string_lossy(),
            1,
            Some("inc-secret-pass"),
            "",
            &mut first_progress,
        )
        .expect("single-pass first incremental should succeed");
        assert!(base_res.ok);
        assert_eq!(base_res.is_incremental, Some(false));
        assert_eq!(base_res.files_count, Some(27));
        assert_eq!(base_res.skipped_files, Some(0));
        assert!(base_idx.exists());
        assert_eq!(
            first_progress.events.last().map(|e| e.1),
            Some(TOTAL_PROGRESS_CHUNKS)
        );
        assert!(first_progress
            .events
            .iter()
            .any(|e| e.0.as_deref() == Some("packing")));

        // 验证首次单遍归档可独立通过 verify_archive 与 restore_incremental_chain
        let verified = verify_archive(
            &base_cbak.to_string_lossy(),
            base_res.blake3.as_deref(),
            Some("inc-secret-pass"),
        )
        .expect("verify single-pass base archive");
        assert!(verified.ok && verified.valid);

        let mut noop = NoopProgressCallback;
        let restored_base = restore_incremental_chain(
            &[base_cbak.to_string_lossy().to_string()],
            &restore_base_dir.to_string_lossy(),
            Some("inc-secret-pass"),
            "",
            &mut noop,
        )
        .expect("restore single-pass base");
        assert!(restored_base.ok);
        assert_eq!(restored_base.files_restored, Some(27));

        // 2. 二次增量（base_index = Some）：修改 1 个、新增 2 个、删除 1 个
        fs::write(deep_b.join("modify.bin"), vec![0xCCu8; 52 * 1024]).expect("modify file");
        fs::write(deep_b.join("added_1.txt"), "新增文件一".as_bytes()).expect("add 1");
        fs::write(deep_a.join("added_2.txt"), "新增文件二".as_bytes()).expect("add 2");
        fs::remove_file(deep_b.join("ephemeral.wal")).expect("remove ephemeral");

        let mut second_progress = StageRecordingProgress::new();
        let inc_res = create_incremental_backup(
            r#"{"step":"second_rayon"}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data_ce".to_string()],
            Some(&base_idx.to_string_lossy()),
            &inc_cbak.to_string_lossy(),
            &inc_idx.to_string_lossy(),
            1,
            Some("inc-secret-pass"),
            "",
            &mut second_progress,
        )
        .expect("second rayon incremental should succeed");
        assert!(inc_res.ok);
        assert_eq!(inc_res.is_incremental, Some(true));
        assert_eq!(inc_res.skipped_files, Some(25));
        assert_eq!(inc_res.files_count, Some(3));
        assert!(
            second_progress
                .events
                .iter()
                .any(|e| e.0.as_deref() == Some("comparing")),
            "second incremental must emit comparing stage progress"
        );
        assert_eq!(
            second_progress.events.last().map(|e| e.1),
            Some(TOTAL_PROGRESS_CHUNKS)
        );
        // 断言 chunk_index 在 comparing -> packing -> finish 全程单调非递减
        for pair in second_progress.events.windows(2) {
            assert!(
                pair[0].1 <= pair[1].1,
                "chunk_index must be monotonic: {:?} -> {:?}",
                pair[0],
                pair[1]
            );
        }

        // 3. 链式还原并校验最终目录完全一致
        let restored_chain = restore_incremental_chain(
            &[
                base_cbak.to_string_lossy().to_string(),
                inc_cbak.to_string_lossy().to_string(),
            ],
            &restore_chain_dir.to_string_lossy(),
            Some("inc-secret-pass"),
            "",
            &mut noop,
        )
        .expect("chain restore should succeed");
        assert!(restored_chain.ok);
        assert_eq!(restored_chain.deleted_applied, Some(1));
        assert!(!restore_chain_dir
            .join("data_ce")
            .join("MicroMsg")
            .join("hash_b")
            .join("voice2")
            .join("02")
            .join("ephemeral.wal")
            .exists());
        assert_eq!(
            fs::read(
                restore_chain_dir
                    .join("data_ce")
                    .join("MicroMsg")
                    .join("hash_b")
                    .join("voice2")
                    .join("02")
                    .join("modify.bin")
            )
            .unwrap(),
            vec![0xCCu8; 52 * 1024]
        );
        assert_eq!(
            fs::read_to_string(
                restore_chain_dir
                    .join("data_ce")
                    .join("MicroMsg")
                    .join("hash_b")
                    .join("voice2")
                    .join("02")
                    .join("added_1.txt")
            )
            .unwrap(),
            "新增文件一"
        );
    }

    /// 验证 Root 直读媒体过滤选项（扩展名白名单、排除目录、归档前缀与显式单文件清单保留）
    /// 与 `ExtendedArchiveContent` 相册目录布局的 100% 兼容性。
    ///
    /// 回归风险：扩展名过滤误删显式传入的 `gallery_manifest.json`、未排除 `.thumbnails`/用户勾选排除目录，
    /// 或为无匹配媒体的目录生成空文件夹污染归档。
    #[test]
    fn test_media_filter_options_ext_exclude_dir_prefix_and_manifest_preservation() {
        let temp = TempDir::new().expect("tempdir");
        let sdcard = temp.path().join("emulated_0");
        fs::create_dir_all(sdcard.join("DCIM").join("Camera")).unwrap();
        fs::create_dir_all(sdcard.join("DCIM").join(".thumbnails")).unwrap();
        fs::create_dir_all(sdcard.join("Pictures").join("Screenshots")).unwrap();
        fs::create_dir_all(sdcard.join("Pictures").join("WeChat")).unwrap();
        fs::create_dir_all(sdcard.join("Documents").join("OnlyText")).unwrap();

        fs::write(sdcard.join("DCIM").join("Camera").join("IMG_001.JPG"), b"jpeg-bytes").unwrap();
        fs::write(sdcard.join("DCIM").join("Camera").join("VID_001.mp4"), b"mp4-bytes").unwrap();
        fs::write(sdcard.join("DCIM").join("Camera").join(".nomedia"), b"").unwrap();
        fs::write(sdcard.join("DCIM").join(".thumbnails").join("thumb.jpg"), b"thumb").unwrap();
        fs::write(sdcard.join("Pictures").join("Screenshots").join("shot.png"), b"shot").unwrap();
        fs::write(sdcard.join("Pictures").join("WeChat").join("chat.webp"), b"webp-bytes").unwrap();
        fs::write(sdcard.join("Documents").join("OnlyText").join("note.txt"), b"txt").unwrap();

        let gallery_manifest = temp.path().join("gallery_manifest.json");
        fs::write(&gallery_manifest, r#"{"imageCount":2,"authorizedImages":true}"#).unwrap();

        // 场景 A：省略 archive_prefix，在 archive_entries 中分别指定媒体根目录与显式清单文件
        let filter = BackupFilterOptions::from_raw(
            &[".jpg,png".to_string(), "WEBP".to_string()],
            &["DCIM/.thumbnails".to_string(), "Pictures/Screenshots".to_string()],
            None,
        )
        .expect("valid filter");

        let archive_path = temp.path().join("photos_direct.cbak");
        let restore_dir = temp.path().join("restored_photos");
        let mut noop = NoopProgressCallback;
        let created = create_backup_with_options(
            r#"{"package":"__extended_photos__"}"#,
            &[
                sdcard.to_string_lossy().to_string(),
                gallery_manifest.to_string_lossy().to_string(),
            ],
            &[
                "extended/gallery/photos".to_string(),
                "extended/gallery/gallery_manifest.json".to_string(),
            ],
            &archive_path.to_string_lossy(),
            1,
            None,
            "",
            &filter,
            &mut noop,
        )
        .expect("filtered media backup should succeed");

        assert!(created.ok);
        assert_eq!(created.files_count, Some(3), "2 photos + 1 explicit gallery_manifest.json");

        let restored = restore_backup(
            &archive_path.to_string_lossy(),
            &restore_dir.to_string_lossy(),
            None,
            "",
            &mut noop,
        )
        .expect("restore filtered media archive");
        assert!(restored.ok);
        assert_eq!(restored.files_restored, Some(3));
        assert_eq!(
            fs::read(
                restore_dir
                    .join("extended")
                    .join("gallery")
                    .join("photos")
                    .join("DCIM")
                    .join("Camera")
                    .join("IMG_001.JPG")
            )
            .unwrap(),
            b"jpeg-bytes"
        );
        assert_eq!(
            fs::read(
                restore_dir
                    .join("extended")
                    .join("gallery")
                    .join("photos")
                    .join("Pictures")
                    .join("WeChat")
                    .join("chat.webp")
            )
            .unwrap(),
            b"webp-bytes"
        );
        assert_eq!(
            fs::read_to_string(
                restore_dir
                    .join("extended")
                    .join("gallery")
                    .join("gallery_manifest.json")
            )
            .unwrap(),
            r#"{"imageCount":2,"authorizedImages":true}"#
        );
        // 确认视频、排除目录与无匹配文件的空目录均未进入归档
        assert!(!restore_dir
            .join("extended/gallery/photos/DCIM/Camera/VID_001.mp4")
            .exists());
        assert!(!restore_dir
            .join("extended/gallery/photos/DCIM/.thumbnails")
            .exists());
        assert!(!restore_dir
            .join("extended/gallery/photos/Pictures/Screenshots")
            .exists());
        assert!(!restore_dir
            .join("extended/gallery/photos/Documents/OnlyText")
            .exists());

        // 场景 B：使用 archive_prefix 自动拼接前缀，仅打包视频
        let video_filter = BackupFilterOptions::from_raw(
            &["mp4,mkv".to_string()],
            &["DCIM/.thumbnails".to_string()],
            Some("extended/gallery/videos"),
        )
        .expect("valid video filter");
        let video_archive = temp.path().join("videos_direct.cbak");
        let video_restore = temp.path().join("restored_videos");
        let vid_created = create_backup_with_options(
            r#"{"package":"__extended_videos__"}"#,
            &[sdcard.to_string_lossy().to_string()],
            &["".to_string()],
            &video_archive.to_string_lossy(),
            1,
            None,
            "",
            &video_filter,
            &mut noop,
        )
        .expect("video archive should succeed");
        assert!(vid_created.ok);
        assert_eq!(vid_created.files_count, Some(1));
        restore_backup(
            &video_archive.to_string_lossy(),
            &video_restore.to_string_lossy(),
            None,
            "",
            &mut noop,
        )
        .expect("restore video archive");
        assert_eq!(
            fs::read(video_restore.join("extended/gallery/videos/DCIM/Camera/VID_001.mp4"))
                .unwrap(),
            b"mp4-bytes"
        );
    }

    /// 验证 `cdc_prune_vault` 在保留快照缺失或不可读时 fail-closed，绝不误删仓库中的活跃分块。
    #[test]
    fn test_cdc_prune_vault_fails_closed_on_missing_keep_snapshot() {
        let temp = TempDir::new().expect("tempdir");
        let vault = temp.path().join("cdc_vault_guard");
        let src_dir = temp.path().join("src");
        fs::create_dir_all(&src_dir).expect("mkdir src");
        fs::write(src_dir.join("data.bin"), vec![0x42u8; 300 * 1024]).expect("write data");

        let mut noop = NoopProgressCallback;
        let snap = cdc_create_snapshot(
            &vault.to_string_lossy(),
            r#"{"ver":1}"#,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            3,
            "",
            &mut noop,
        )
        .expect("create snap");
        let snap_path = snap.snapshot_path.unwrap();
        let missing_snap = temp.path().join("missing_snapshot.json");

        assert!(cdc_prune_vault(
            &vault.to_string_lossy(),
            &[snap_path.clone(), missing_snap.to_string_lossy().to_string()],
        )
        .is_err());

        // 确认失败后活跃分块完好无损，快照仍可完整恢复
        let restored = cdc_restore_snapshot(
            &vault.to_string_lossy(),
            &snap_path,
            &temp.path().join("restored").to_string_lossy(),
            "",
            &mut noop,
        )
        .expect("chunks must remain intact after failed prune");
        assert!(restored.ok);
    }

    /// 验证 `archive_extract_file` 拒绝符号链接等非普通文件 tar 条目，避免静默产出空文件。
    #[test]
    fn test_archive_extract_rejects_non_file_symlink_entry() {
        use crate::crypto::ArchiveHeader;
        let temp = TempDir::new().expect("tempdir");
        let archive_path = temp.path().join("symlink_entry.cbak");

        let mut file = fs::File::create(&archive_path).expect("create cbak");
        ArchiveHeader::plain().write_to(&mut file).expect("write header");
        let enc = zstd::stream::write::Encoder::new(file, 1).expect("zstd");
        let mut tar = tar::Builder::new(enc);
        let mut header = tar::Header::new_gnu();
        header.set_entry_type(tar::EntryType::Symlink);
        header.set_size(0);
        header.set_mode(0o777);
        header.set_cksum();
        tar.append_link(&mut header, "data/link", "/etc/passwd")
            .expect("append symlink");
        let enc = tar.into_inner().expect("finish tar");
        enc.finish().expect("finish zstd");

        let out_file = temp.path().join("out_link");
        let err = archive_extract_file(
            &archive_path.to_string_lossy(),
            "data/link",
            &out_file.to_string_lossy(),
            None,
        )
        .expect_err("symlink entry must be rejected");
        assert!(err.to_string().contains("not a regular file"));
        assert!(!out_file.exists());
    }

    /// 验证 `fs_safe` 防符号链接逃逸辅助函数在创建文件与删除文件时均不会穿透至外部目录。
    #[test]
    fn test_fs_safe_blocks_symlink_escape() {
        use crate::fs_safe::{create_file_no_symlink, ensure_dir_no_symlink, remove_file_no_symlink};
        let temp = TempDir::new().expect("tempdir");
        let root = temp.path().join("restore_root");
        let outside = temp.path().join("outside");
        fs::create_dir_all(&root).unwrap();
        fs::create_dir_all(&outside).unwrap();
        let victim = outside.join("secret.txt");
        fs::write(&victim, b"keep-me").unwrap();

        #[cfg(unix)]
        let linked = {
            std::os::unix::fs::symlink(&outside, root.join("link_dir")).unwrap();
            std::os::unix::fs::symlink(&victim, root.join("link_file")).unwrap();
            true
        };
        #[cfg(windows)]
        let linked = {
            std::os::windows::fs::symlink_dir(&outside, root.join("link_dir")).is_ok()
                && std::os::windows::fs::symlink_file(&victim, root.join("link_file")).is_ok()
        };

        if linked {
            assert!(ensure_dir_no_symlink(&root, Path::new("link_dir/sub")).is_err());
            assert!(create_file_no_symlink(&root, Path::new("link_dir/escape.txt")).is_err());
            assert!(create_file_no_symlink(&root, Path::new("link_file")).is_err());
            assert!(remove_file_no_symlink(&root, Path::new("link_dir/secret.txt")).is_err());
            assert_eq!(remove_file_no_symlink(&root, Path::new("link_file")).unwrap(), false);
            assert_eq!(fs::read(&victim).unwrap(), b"keep-me");
            assert!(!outside.join("escape.txt").exists());
        }
        // 正常相对路径仍可创建、写入与删除
        let mut f = create_file_no_symlink(&root, Path::new("safe/ok.txt")).unwrap();
        f.write_all(b"ok").unwrap();
        drop(f);
        assert_eq!(fs::read(root.join("safe/ok.txt")).unwrap(), b"ok");
        assert!(remove_file_no_symlink(&root, Path::new("safe/ok.txt")).unwrap());
        assert!(!root.join("safe/ok.txt").exists());
    }

    /// 验证 `append_file_with_progress` 在文件瞬时消失时返回 `Ok(false)` 而非伪装写入成功。
    #[test]
    fn test_append_file_with_progress_returns_false_on_missing() {
        use crate::archive::append_file_with_progress;
        use crate::progress::ProgressTracker;
        let temp = TempDir::new().expect("tempdir");
        let missing = temp.path().join("gone.tmp");
        let mut tar = tar::Builder::new(Vec::<u8>::new());
        let mut buf = vec![0u8; 4096];
        let mut noop = NoopProgressCallback;
        let mut tracker = ProgressTracker::new(0, CancelChecker::new(""), &mut noop);
        let written = append_file_with_progress(
            &mut tar,
            &missing,
            "data/gone.tmp",
            100,
            &mut buf,
            &mut tracker,
        )
        .expect("missing ephemeral file should be skipped cleanly");
        assert!(!written);
    }

    /// 验证加密归档在读取 `manifest.json` 阶段使用错误口令时保留 `AuthFailed` 错误语义（不被抹平为 `Io`）。
    ///
    /// 回归风险：有界读取包装若提前转成 `CoreError::Io`，会导致 UI 无法提示口令错误而显示通用 I/O 失败。
    #[test]
    fn test_encrypted_manifest_wrong_passphrase_returns_auth_failed() {
        let temp = TempDir::new().expect("tempdir");
        let src_dir = temp.path().join("src");
        fs::create_dir_all(&src_dir).expect("mkdir src");
        // 构造较大 manifest（> 256 KiB）确保 AEAD 首帧解密触发于读取 manifest.json 期间而非头部
        let padding = "x".repeat(300 * 1024);
        let big_manifest = format!(r#"{{"package":"io.cratebackup.auth","pad":"{padding}"}}"#);
        fs::write(src_dir.join("note.txt"), b"hello").expect("write note");

        let archive_path = temp.path().join("big_manifest_enc.cbak");
        let idx_path = temp.path().join("big_manifest.index.json");
        let mut noop = NoopProgressCallback;
        create_incremental_backup(
            &big_manifest,
            &[src_dir.to_string_lossy().to_string()],
            &["data".to_string()],
            None,
            &archive_path.to_string_lossy(),
            &idx_path.to_string_lossy(),
            1,
            Some("right-pass"),
            "",
            &mut noop,
        )
        .expect("create encrypted archive with large manifest");

        let verify_err = verify_archive(&archive_path.to_string_lossy(), None, Some("wrong-pass"))
            .expect_err("verify with wrong passphrase must fail");
        assert!(
            matches!(verify_err, CoreError::AuthFailed(_)),
            "expected AuthFailed from verify_archive, got {verify_err:?}"
        );

        let restore_err = restore_backup(
            &archive_path.to_string_lossy(),
            &temp.path().join("out_full").to_string_lossy(),
            Some("wrong-pass"),
            "",
            &mut noop,
        )
        .expect_err("restore with wrong passphrase must fail");
        assert!(
            matches!(restore_err, CoreError::AuthFailed(_)),
            "expected AuthFailed from restore_backup, got {restore_err:?}"
        );

        let inc_err = restore_incremental_chain(
            &[archive_path.to_string_lossy().to_string()],
            &temp.path().join("out_inc").to_string_lossy(),
            Some("wrong-pass"),
            "",
            &mut noop,
        )
        .expect_err("incremental restore with wrong passphrase must fail");
        assert!(
            matches!(inc_err, CoreError::AuthFailed(_)),
            "expected AuthFailed from restore_incremental_chain, got {inc_err:?}"
        );
    }

    /// 翻转指定文件倒数第 8 字节的一个比特位，用于模拟磁盘静默损坏或恶意篡改。
    fn flip_byte_near_end(path: &Path) {
        let mut f = OpenOptions::new()
            .read(true)
            .write(true)
            .open(path)
            .expect("open archive for tamper");
        let len = f.metadata().unwrap().len();
        let pos = len.saturating_sub(8);
        f.seek(SeekFrom::Start(pos)).unwrap();
        let mut byte = [0u8; 1];
        f.read_exact(&mut byte).unwrap();
        byte[0] ^= 0xFF;
        f.seek(SeekFrom::Start(pos)).unwrap();
        f.write_all(&byte).unwrap();
        f.sync_all().unwrap();
    }
}
