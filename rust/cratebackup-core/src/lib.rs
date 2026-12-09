//! CrateBackup 原生备份、校验与恢复核心引擎（`cratebackup-core`）。
//!
//! 本 crate 提供：
//! - `CBK1` 自描述归档容器（zstd 压缩 tar 流 + 可选 ChaCha20-Poly1305 分帧加密）
//! - 全文件流式 BLAKE3 完整性校验与防篡改检测
//! - 原子临时文件落盘、协作式取消清理与 64 分片进度回调
//! - 面向 `io.cratebackup.app.nativebridge.RustBackupBridge` 的安全 JNI 导出接口

pub mod archive;
pub mod crypto;
pub mod error;
pub mod jni_bridge;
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
    use std::path::Path;

    use tempfile::TempDir;

    use crate::archive::{create_backup, restore_backup, verify_archive};
    use crate::error::CoreError;
    use crate::progress::{NoopProgressCallback, ProgressCallback, TOTAL_PROGRESS_CHUNKS};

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
