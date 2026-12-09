package com.wechatpro.phonebackup.storage

import java.io.File

/**
 * NAS sync over SMB (jcifs-ng). If the NAS also exposes WebDAV, prefer
 * WebDavStorage — it is simpler and needs no SMB client on the phone.
 * TODO: wire the jcifs-ng SMB client; do not report a successful sync
 * before then.
 */
class NasStorage(private val config: NasConfig) : RemoteStorage {
    override fun upload(archive: File): Result<Unit> =
        Result.failure(NotImplementedError("NAS (SMB) client not wired yet"))

    override fun download(name: String, dest: File): Result<Unit> =
        Result.failure(NotImplementedError("NAS (SMB) client not wired yet"))

    override fun listArchives(): Result<List<String>> =
        Result.failure(NotImplementedError("NAS (SMB) client not wired yet"))

    override fun testConnection(): Result<Unit> =
        Result.failure(NotImplementedError("NAS (SMB) client not wired yet"))
}
