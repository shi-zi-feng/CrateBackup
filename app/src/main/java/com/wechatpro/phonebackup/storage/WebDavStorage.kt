package com.wechatpro.phonebackup.storage

import java.io.File

/**
 * Remote copy of a local .wxbak archive. Local-first discipline: an archive
 * is only synced after it was created and verified locally; the remote copy
 * is a replica, never the source of truth.
 */
interface RemoteStorage {
    fun upload(archive: File): Result<Unit>
    fun download(name: String, dest: File): Result<Unit>
    fun listArchives(): Result<List<String>>
    fun testConnection(): Result<Unit>
}

/**
 * WebDAV sync (own server / NAS WebDAV). Implementation plan: OkHttp,
 * Basic auth, PUT upload, GET download, PROPFIND list, MKCOL create dir.
 * After upload, re-verify with a HEAD/GET + manifest SHA-256 check.
 * TODO: wire the OkHttp client; do not report a successful sync before then.
 */
class WebDavStorage(private val config: WebDavConfig) : RemoteStorage {
    override fun upload(archive: File): Result<Unit> =
        Result.failure(NotImplementedError("WebDAV client not wired yet"))

    override fun download(name: String, dest: File): Result<Unit> =
        Result.failure(NotImplementedError("WebDAV client not wired yet"))

    override fun listArchives(): Result<List<String>> =
        Result.failure(NotImplementedError("WebDAV client not wired yet"))

    override fun testConnection(): Result<Unit> =
        Result.failure(NotImplementedError("WebDAV client not wired yet"))
}
