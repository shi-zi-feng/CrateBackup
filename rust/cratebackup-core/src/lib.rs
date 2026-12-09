//! CrateBackup 原生备份、校验与恢复核心引擎（`cratebackup-core`）。
//!
//! 本 crate 提供：
//! - `CBK1` 自描述归档容器（zstd 压缩 tar 流 + 可选 ChaCha20-Poly1305 分帧加密）
//! - 全文件流式 BLAKE3 完整性校验与防篡改检测
//! - 原子临时文件落盘、协作式取消清理与 64 分片进度回调
//! - 面向 `io.cratebackup.app.nativebridge.RustBackupBridge` 的安全 JNI 导出接口

pub mod archive;
pub mod benchmark;
pub mod crypto;
pub mod error;
pub mod ftp_client;
pub mod incremental;
pub mod jni_bridge;
pub mod lan_transfer;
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
        create_backup, restore_backup, select_effective_zstd_level, verify_archive, PlannedEntry,
    };
    use crate::benchmark::run_benchmark_suite;
    use crate::error::CoreError;
    use crate::ftp_client::{ftp_download, ftp_test_connection, ftp_upload, LoopbackFtpServer};
    use crate::incremental::{create_incremental_backup, restore_incremental_chain};
    use crate::lan_transfer::{lan_receive_on_listener, lan_send_file};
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

        // 2. 错误配对码必须拒绝
        let listener2 = TcpListener::bind("127.0.0.1:0").expect("bind lan 2");
        let port2 = listener2.local_addr().unwrap().port();
        let recv_dir_str2 = recv_dir.to_string_lossy().to_string();
        let handle2 = thread::spawn(move || {
            let mut noop = NoopProgressCallback;
            lan_receive_on_listener(listener2, "CORRECT-CODE", &recv_dir_str2, 5_000, "", &mut noop)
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
