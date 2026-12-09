package com.wechatpro.phonebackup.storage

import java.io.File

/** Local-first storage. Later: WebDAV / NAS behind the same interface. */
interface BackupStorage {
    fun backupDir(): File
    fun stagingDir(): File
    fun listArchives(): List<File>
}

class LocalStorage(private val rootDir: File) : BackupStorage {
    override fun backupDir(): File = File(rootDir, "PhoneBackup").apply { mkdirs() }
    override fun stagingDir(): File = File(rootDir, "PhoneBackup/.staging").apply { mkdirs() }
    override fun listArchives(): List<File> =
        backupDir().listFiles { f -> f.name.endsWith(".wxbak") }?.sortedByDescending { it.lastModified() } ?: emptyList()
}
