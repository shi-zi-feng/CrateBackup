package io.cratebackup.app.data

import android.util.Log
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.VerifyState
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 纸箱仓库归档索引持久化存储。
 *
 * 负责在指定目录中以显式 `Charsets.UTF_8` 读写 `cratebackup_catalog.json`，
 * 采用“写入 `.tmp` 后原子重命名”策略避免中途断电导致索引损坏，并在加载时自动过滤已从磁盘移除的条目。
 *
 * @property indexFile 索引文件落盘路径。
 */
class ArchiveCatalogStore(private val indexFile: File) {

    /**
     * 读取当前已记录的所有归档条目，并按创建时间倒序返回。
     *
     * @param pruneMissing 若为 `true`，自动剔除普通文件路径上已不存在的归档记录；Root 外置卷路径会保留，
     *                     因为普通应用进程可能无法直接读取可移动存储的挂载点。
     * @return 按 [ArchiveRecord.createdAtEpochMs] 降序排列的归档列表。
     */
    suspend fun loadRecords(pruneMissing: Boolean = true): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val records = readRecordsUnsafe()
                val filtered = if (pruneMissing) {
                    records.filter { record ->
                        // 外置卷由 Root Rust CLI 直接写入，普通应用进程可能无法通过 File API 读取，
                        // 不能因为 Java 层看不到挂载卷就误删仍然有效的归档索引。
                        RootStoragePathResolver.isRootManagedPath(record.archivePath) ||
                            File(record.archivePath).exists()
                    }
                } else {
                    records
                }
                val sorted = filtered.sortedByDescending { it.createdAtEpochMs }
                if (pruneMissing && filtered.size != records.size) {
                    writeRecordsUnsafe(sorted)
                }
                sorted
            }
        }

    /**
     * 新增或按 [ArchiveRecord.id] 覆盖写入一条归档记录。
     *
     * @param record 待保存的归档记录。
     * @return 更新后的完整倒序归档列表。
     */
    suspend fun upsertRecord(record: ArchiveRecord): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val list = readRecordsUnsafe().toMutableList()
                val existingIdx = list.indexOfFirst { it.id == record.id }
                if (existingIdx >= 0) {
                    list[existingIdx] = record
                } else {
                    list.add(record)
                }
                val sorted = list.sortedByDescending { it.createdAtEpochMs }
                writeRecordsUnsafe(sorted)
                sorted
            }
        }

    /**
     * 更新指定归档的校验状态（例如 `VERIFYING` -> `VALID` 或 `CORRUPTED`）。
     *
     * @param archiveId 目标归档记录 ID。
     * @param verifyState 新的校验状态。
     * @return 更新后的完整倒序归档列表。
     */
    suspend fun updateVerifyState(
        archiveId: String,
        verifyState: VerifyState
    ): List<ArchiveRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val updated = readRecordsUnsafe().map { record ->
                if (record.id == archiveId) record.copy(verifiedState = verifyState) else record
            }.sortedByDescending { it.createdAtEpochMs }
            writeRecordsUnsafe(updated)
            updated
        }
    }

    /**
     * 一次持锁批量合并多个归档的校验状态并原子写回索引文件。
     *
     * 在单次 [mutex] 锁内重新读取最新磁盘索引，仅更新存在于 [verifyStates] 中且状态发生变化的条目，
     * 完整保留备注、锁定状态、增量父链及并发写入的其他归档元数据；若无有效变更则跳过整文件重写。
     * 任何读取或写盘异常均直接向上抛出，由调用方如实向用户提示。
     *
     * @param verifyStates 归档 ID 到最新校验状态的批量映射。
     * @return 合并后的完整倒序归档列表。
     * @throws java.io.IOException 索引读取或原子写回失败时抛出。
     */
    suspend fun updateVerifyStates(
        verifyStates: Map<String, VerifyState>
    ): List<ArchiveRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = readRecordsUnsafe()
            if (verifyStates.isEmpty()) {
                return@withLock current.sortedByDescending { it.createdAtEpochMs }
            }
            var changed = false
            val updated = current.map { record ->
                val nextState = verifyStates[record.id]
                if (nextState != null && record.verifiedState != nextState) {
                    changed = true
                    record.copy(verifiedState = nextState)
                } else {
                    record
                }
            }.sortedByDescending { it.createdAtEpochMs }
            if (changed) {
                writeRecordsUnsafe(updated)
            }
            updated
        }
    }

    /**
     * 更新指定归档的自定义备注文本并原子持久化。
     *
     * @param archiveId 目标归档 ID。
     * @param note 新的备注文本。
     * @return 更新后的完整倒序归档列表。
     */
    suspend fun updateNote(
        archiveId: String,
        note: String
    ): List<ArchiveRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val trimmed = note.trim()
            val updated = readRecordsUnsafe().map { record ->
                if (record.id == archiveId) record.copy(note = trimmed) else record
            }.sortedByDescending { it.createdAtEpochMs }
            writeRecordsUnsafe(updated)
            updated
        }
    }

    /**
     * 切换指定归档的锁定防误删状态并原子持久化。
     *
     * @param archiveId 目标归档 ID。
     * @return 更新后的完整倒序归档列表。
     */
    suspend fun toggleLock(archiveId: String): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = readRecordsUnsafe().map { record ->
                    if (record.id == archiveId) record.copy(isLocked = !record.isLocked) else record
                }.sortedByDescending { it.createdAtEpochMs }
                writeRecordsUnsafe(updated)
                updated
            }
        }

    /**
     * 从索引中删除指定归档记录。
     *
     * @param archiveId 待移除的归档 ID。
     * @return 删除后的完整倒序归档列表。
     */
    suspend fun removeRecord(archiveId: String): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val updated = readRecordsUnsafe()
                    .filterNot { it.id == archiveId }
                    .sortedByDescending { it.createdAtEpochMs }
                writeRecordsUnsafe(updated)
                updated
            }
        }

    /**
     * 批量从索引中移除满足给定 ID 集合的记录，并原子落盘。
     *
     * @param archiveIds 待移除的归档 ID 集合。
     * @return 更新后的完整倒序归档列表。
     */
    suspend fun removeRecords(archiveIds: Set<String>): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val previous = readRecordsUnsafe()
                val updated = if (archiveIds.isEmpty()) {
                    previous
                } else {
                    previous.filterNot { it.id in archiveIds }
                }.sortedByDescending { it.createdAtEpochMs }
                if (updated.size != previous.size) {
                    writeRecordsUnsafe(updated)
                }
                updated
            }
        }

    /**
     * 对索引中的全部归档记录执行逻辑去重，清理因 SAF 镜像重复导入产生的双份条目，并仅在存在重复时原子回写磁盘。
     *
     * @return 去重后的完整倒序归档列表。
     */
    suspend fun deduplicateRecords(): List<ArchiveRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val previous = readRecordsUnsafe()
                val (deduped, removedIds) = ArchiveImportSupport.deduplicateRecords(previous)
                if (removedIds.isNotEmpty()) {
                    writeRecordsUnsafe(deduped)
                }
                deduped
            }
        }

    /**
     * 在已持有 [mutex] 锁的前提下读取并反序列化索引文件。
     *
     * 若索引 JSON 损坏，会将其隔离转移为 `.corrupt-<时间戳>` 备份文件以保留现场，防止后续写入静默覆盖原索引；
     * 若隔离转移失败或发生底层 I/O 异常，则直接抛出异常阻止后续变更破坏磁盘文件。
     *
     * @return 索引中的全部记录；文件不存在或为空时返回空列表。
     * @throws java.io.IOException 读取索引失败或损坏文件无法安全隔离时抛出。
     */
    private fun readRecordsUnsafe(): List<ArchiveRecord> {
        if (!indexFile.exists() || !indexFile.isFile) return emptyList()
        val content = indexFile.readText(Charsets.UTF_8)
        if (content.isBlank()) return emptyList()
        return try {
            parseRecordsJson(content)
        } catch (error: JSONException) {
            quarantineCorruptIndexFile(error)
            emptyList()
        }
    }

    /**
     * 将解析失败的损坏索引文件安全隔离至同目录下的 `.corrupt-<时间戳>` 文件。
     *
     * @param cause 触发隔离的 JSON 解析异常。
     * @throws IllegalStateException 无法重命名隔离损坏文件时抛出，阻止后续写入覆写原文件。
     */
    private fun quarantineCorruptIndexFile(cause: JSONException) {
        val parentDir = indexFile.absoluteFile.parentFile
        val baseStamp = "${indexFile.name}.corrupt-${System.currentTimeMillis()}"
        var target = File(parentDir, baseStamp)
        var suffix = 1
        while (target.exists()) {
            target = File(parentDir, "${baseStamp}_$suffix")
            suffix++
        }
        try {
            try {
                Files.move(
                    indexFile.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(indexFile.toPath(), target.toPath())
            }
            runCatching {
                Log.w("CrateBackup.Catalog", "索引 JSON 损坏，已隔离备份至 ${target.name}")
            }
        } catch (moveError: Exception) {
            throw IllegalStateException("归档索引文件已损坏且无法隔离备份，已中止读取/写入以防数据丢失", moveError.apply {
                addSuppressed(cause)
            })
        }
    }

    /**
     * 在已持有 [mutex] 锁的前提下以原子替换方式持久化索引列表。
     *
     * 严禁在重命名完成前删除旧索引文件；写入临时文件后同步刷盘，再优先使用 `ATOMIC_MOVE` 覆盖目标文件，
     * 文件系统不支持原子重命名标记时退化为 `REPLACE_EXISTING`，任何失败均清理临时文件并向上抛出。
     *
     * @param records 待写入的归档记录列表。
     */
    private fun writeRecordsUnsafe(records: List<ArchiveRecord>) {
        val parentDir = indexFile.absoluteFile.parentFile
        if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs()) {
            throw IllegalStateException("无法创建归档索引目录: ${parentDir.absolutePath}")
        }
        val tmpFile = File(parentDir, "${indexFile.name}.tmp")
        val jsonText = serializeRecordsJson(records)
        var moved = false
        try {
            FileOutputStream(tmpFile).use { stream ->
                stream.write(jsonText.toByteArray(Charsets.UTF_8))
                stream.fd.sync()
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    indexFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                // 部分文件系统不支持 ATOMIC_MOVE，降级为普通 REPLACE_EXISTING 覆盖移动，仍不提前删除目标文件。
                Files.move(
                    tmpFile.toPath(),
                    indexFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            moved = true
        } finally {
            if (!moved) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    companion object {
        /** 同一进程的前台、后台和小组件共享索引及临时文件，必须串行执行完整读改写。 */
        private val mutex = Mutex()


        /**
         * 将归档记录列表序列化为 UTF-8 JSON 字符串（含多用户空间、系统应用与登录态元信息字段）。
         *
         * @param records 归档记录列表。
         * @return 格式化后的 JSON 数组文本。
         */
        fun serializeRecordsJson(records: List<ArchiveRecord>): String {
            val array = JSONArray()
            for (record in records) {
                val obj = JSONObject()
                obj.put("id", record.id)
                obj.put("packageName", record.packageName)
                obj.put("appName", record.appName)
                obj.put("versionName", record.versionName)
                obj.put("backupMode", record.backupMode.name)
                obj.put("archivePath", record.archivePath)
                obj.put("archiveSizeBytes", record.archiveSizeBytes)
                obj.put("blake3Hash", record.blake3Hash)
                obj.put("encrypted", record.encrypted)
                obj.put("createdAtEpochMs", record.createdAtEpochMs)
                obj.put("compressionLevel", record.compressionLevel.name)
                obj.put("verifiedState", record.verifiedState.name)
                obj.put("userId", record.userId)
                obj.put("userLabel", record.userLabel)
                obj.put("isSystemApp", record.isSystemApp)
                obj.put("includesPrivateData", record.includesPrivateData)
                obj.put("preservesLoginMeta", record.preservesLoginMeta)
                obj.put("sessionId", record.sessionId)
                obj.put("sessionLabel", record.sessionLabel)
                obj.put("includesApk", record.includesApk)
                obj.put("isIncremental", record.isIncremental)
                if (!record.parentArchiveId.isNullOrBlank()) {
                    obj.put("parentArchiveId", record.parentArchiveId)
                }
                if (!record.indexPath.isNullOrBlank()) {
                    obj.put("indexPath", record.indexPath)
                }
                obj.put("skippedFilesCount", record.skippedFilesCount)
                obj.put("note", record.note)
                obj.put("isLocked", record.isLocked)
                obj.put("isCdcSnapshot", record.isCdcSnapshot)
                obj.put("isExtendedData", record.isExtendedData)
                if (record.extendedDataType != null) {
                    obj.put("extendedDataType", record.extendedDataType.name)
                }
                if (record.iconPixelGrid.isNotEmpty()) {
                    val gridArray = JSONArray()
                    record.iconPixelGrid.forEach { gridArray.put(it) }
                    obj.put("iconPixelGrid", gridArray)
                }
                array.put(obj)
            }
            return array.toString(2)
        }

        /**
         * 在内存中解析 JSON 归档索引，兼容旧版媒体类型和 CDC 底层路径，无文件 I/O，非法 JSON 向上抛出。
         *
         * @param rawJson 原始 JSON 文本。
         * @return 成功解析的 [ArchiveRecord] 列表；旧版媒体归档按保留元信息归入扩展数据。
         */
        fun parseRecordsJson(rawJson: String): List<ArchiveRecord> {
            val array = JSONArray(rawJson)
            val result = ArrayList<ArchiveRecord>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val packageName = obj.optString("packageName", "")
                val appName = obj.optString("appName", packageName)
                val versionName = obj.optString("versionName", "1.0")
                val userLabel = obj.optString("userLabel", "主空间").ifBlank { "主空间" }
                val includesApk = obj.optBoolean("includesApk", true)
                // 旧版 CLI 曾把 CDC 快照保存为底层路径，转换回挂载路径以免普通进程误剪枝。
                val archivePath = RootStoragePathResolver.catalogPath(
                    obj.optString("archivePath", ""), obj.optBoolean("isCdcSnapshot", false)
                )
                if (id.isBlank() || packageName.isBlank() || archivePath.isBlank()) continue

                val mode = runCatching {
                    BackupMode.valueOf(obj.optString("backupMode", BackupMode.NON_ROOT.name))
                }.getOrDefault(BackupMode.NON_ROOT)

                val compression = runCatching {
                    CompressionLevel.valueOf(
                        obj.optString("compressionLevel", CompressionLevel.BALANCED.name)
                    )
                }.getOrDefault(CompressionLevel.BALANCED)

                val verifyState = runCatching {
                    VerifyState.valueOf(obj.optString("verifiedState", VerifyState.UNKNOWN.name))
                }.getOrDefault(VerifyState.UNKNOWN)

                val gridArray = obj.optJSONArray("iconPixelGrid")
                val iconPixelGrid = buildList {
                    if (gridArray != null) {
                        for (g in 0 until gridArray.length()) {
                            add(gridArray.optInt(g))
                        }
                    }
                }

                val parentId = if (obj.has("parentArchiveId") && !obj.isNull("parentArchiveId")) {
                    obj.optString("parentArchiveId", "").takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val idxPath = if (obj.has("indexPath") && !obj.isNull("indexPath")) {
                    obj.optString("indexPath", "").takeIf { it.isNotBlank() }
                } else {
                    null
                }

                val extType = if (obj.has("extendedDataType") && !obj.isNull("extendedDataType")) {
                    runCatching {
                        ExtendedDataType.valueOf(obj.optString("extendedDataType", ""))
                    }.getOrNull()
                } else {
                    null
                }
                val inferredExtendedType = ArchiveImportSupport.inferExtendedDataType(
                    packageName = packageName,
                    appName = appName,
                    versionName = versionName,
                    userLabel = userLabel,
                    includesApk = includesApk
                )

                result.add(
                    ArchiveRecord(
                        id = id,
                        packageName = packageName,
                        appName = appName,
                        versionName = versionName,
                        backupMode = mode,
                        archivePath = archivePath,
                        archiveSizeBytes = obj.optLong("archiveSizeBytes", 0L),
                        blake3Hash = obj.optString("blake3Hash", ""),
                        encrypted = obj.optBoolean("encrypted", false),
                        createdAtEpochMs = obj.optLong("createdAtEpochMs", 0L),
                        compressionLevel = compression,
                        verifiedState = verifyState,
                        userId = obj.optInt("userId", 0),
                        userLabel = userLabel,
                        isSystemApp = obj.optBoolean("isSystemApp", false),
                        includesPrivateData = obj.optBoolean("includesPrivateData", false),
                        preservesLoginMeta = obj.optBoolean("preservesLoginMeta", false),
                        sessionId = obj.optString("sessionId", ""),
                        sessionLabel = obj.optString("sessionLabel", ""),
                        iconPixelGrid = iconPixelGrid,
                        includesApk = includesApk,
                        isIncremental = obj.optBoolean("isIncremental", false),
                        parentArchiveId = parentId,
                        indexPath = idxPath,
                        skippedFilesCount = obj.optInt("skippedFilesCount", 0),
                        note = obj.optString("note", ""),
                        isLocked = obj.optBoolean("isLocked", false),
                        isCdcSnapshot = obj.optBoolean("isCdcSnapshot", false),
                        isExtendedData = obj.optBoolean("isExtendedData", false) || inferredExtendedType != null,
                        extendedDataType = extType ?: inferredExtendedType
                    )
                )
            }
            return result
        }
    }
}
