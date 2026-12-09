package com.wechatpro.phonebackup.backup

import com.wechatpro.phonebackup.storage.LocalStorage
import java.io.File

/**
 * Backup flow (same discipline as WeChatBackup):
 * 1. snapshot / stop target app if needed (Root scopes)
 * 2. copy to a staging dir, never straight into the final archive
 * 3. Rust engine packs + compresses + encrypts + hashes -> .wxbak
 * 4. verify the finished archive before marking it usable
 * 5. restore only after verification, with a rollback point first
 */
data class BackupManifest(
    val appVersion: String,
    val createdAtEpochMs: Long,
    val scopes: List<String>,
    val files: List<BackupFileEntry>
)

data class BackupFileEntry(val path: String, val size: Long, val sha256: String)

interface BackupEngine {
    fun backup(scopes: List<BackupScope>, password: CharArray?, outputDir: File): Result<File>
    fun verify(archive: File): Result<Boolean>
    fun restore(archive: File, password: CharArray?, scopes: List<BackupScope>): Result<Unit>
}

class LocalBackupEngine(private val storage: LocalStorage) : BackupEngine {
    override fun backup(scopes: List<BackupScope>, password: CharArray?, outputDir: File): Result<File> {
        // TODO: wire to Rust JNI (libphone_backup.so) once the native engine lands.
        // For now this is the contract + staging layout; do not fake a successful backup.
        return Result.failure(NotImplementedError("Rust archive engine not wired yet"))
    }

    override fun verify(archive: File): Result<Boolean> =
        Result.failure(NotImplementedError("Rust verify not wired yet"))

    override fun restore(archive: File, password: CharArray?, scopes: List<BackupScope>): Result<Unit> =
        Result.failure(NotImplementedError("Restore with rollback point not wired yet"))
}
