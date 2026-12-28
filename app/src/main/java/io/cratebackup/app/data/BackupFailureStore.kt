package io.cratebackup.app.data

import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 独立于归档目录的备份失败明细 JSON 索引存储。
 *
 * 设计意图：
 * - 允许保留“没有任何成功归档”的纯失败批次记录，避免失败信息随任务结束而丢失；
 * - 全部读写在 [Dispatchers.IO] 与内部 [Mutex] 保护下执行，确保并发双轨打包时写入原子且不丢记录；
 * - 文件读写显式指定 `UTF-8`（[Charsets.UTF_8]），并通过临时文件 + 原子替换避免半写入损坏。
 *
 * @property indexFile 失败索引 JSON 文件路径（通常位于 `filesDir/cratebackup_failures.json`）。
 */
class BackupFailureStore(private val indexFile: File) {
    /** 前台与定时任务共用同一失败索引，跨实例串行执行读改写。 */
    private companion object {
        /** 仅保护索引访问，不阻塞应用采集和压缩。 */
        val mutex = Mutex()
    }

    /**
     * 读取全部已持久化的备份失败记录（按创建时间倒序排列）。
     *
     * @return 失败记录列表；文件不存在或内容损坏时安全降级为空列表。
     */
    suspend fun loadRecords(): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock { readRecordsUnsafe().sortedByDescending { it.createdAtEpochMs } }
    }

    /**
     * 新增或覆盖指定批次与应用的失败记录（按 `(sessionId, appKey)` 唯一去重），并原子落盘。
     *
     * 写入前统一对失败原因执行敏感信息脱敏，避免密码或令牌落入本地索引文件。
     *
     * @param record 待写入的备份失败记录。
     * @return 更新后的完整失败记录列表（按创建时间倒序）。
     */
    suspend fun upsert(record: BackupFailureRecord): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        val sanitizedRecord = record.copy(
            reason = BackupFailureDetails.sanitizeFailureReason(record.reason),
            possibleCause = record.possibleCause.ifBlank {
                BackupFailureDetails.possibleCauseForReason(record.reason)
            }
        )
        mutex.withLock {
            val records = readRecordsUnsafe().toMutableList()
            val existing = records.indexOfFirst {
                it.sessionId == sanitizedRecord.sessionId && it.appKey == sanitizedRecord.appKey
            }
            if (existing >= 0) records[existing] = sanitizedRecord else records.add(sanitizedRecord)
            records.sortedByDescending { it.createdAtEpochMs }.also(::writeRecordsUnsafe)
        }
    }

    /**
     * 移除指定批次中单个应用的失败记录（例如用户重试成功后清理）。
     *
     * @param sessionId 备份批次唯一标识。
     * @param appKey 应用唯一键（通常为 `userId:packageName`）。
     * @return 清理后的完整失败记录列表（按创建时间倒序）。
     */
    suspend fun remove(sessionId: String, appKey: String): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = readRecordsUnsafe()
            val retained = previous.filterNot { it.sessionId == sessionId && it.appKey == appKey }
                .sortedByDescending { it.createdAtEpochMs }
            if (retained.size != previous.size) writeRecordsUnsafe(retained)
            retained
        }
    }

    /**
     * 移除指定批次的全部失败记录（例如用户在纸箱仓库中删除整批记录时调用）。
     *
     * @param sessionId 待删除的备份批次唯一标识。
     * @return 清理后的完整失败记录列表（按创建时间倒序）。
     */
    suspend fun removeSession(sessionId: String): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = readRecordsUnsafe()
            val retained = previous.filterNot { it.sessionId == sessionId }
                .sortedByDescending { it.createdAtEpochMs }
            if (retained.size != previous.size) writeRecordsUnsafe(retained)
            retained
        }
    }

    /**
     * 在持有 [mutex] 的前提下读取并解析 JSON 失败索引文件。
     *
     * 对缺失字段与未知枚举值提供向后兼容默认值；文件解析失败时降级返回空列表，不阻塞主流程。
     *
     * @return 解析出的失败记录列表。
     */
    private fun readRecordsUnsafe(): List<BackupFailureRecord> {
        if (!indexFile.isFile) return emptyList()
        return runCatching {
            val array = JSONArray(indexFile.readText(Charsets.UTF_8))
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val sessionId = item.optString("sessionId", "")
                    val appKey = item.optString("appKey", "")
                    if (sessionId.isBlank() || appKey.isBlank()) continue
                    val mode = runCatching {
                        BackupMode.valueOf(item.optString("backupMode", BackupMode.NON_ROOT.name))
                    }.getOrDefault(BackupMode.NON_ROOT)
                    val packageName = item.optString("packageName", "")
                    add(
                        BackupFailureRecord(
                            appKey = appKey,
                            packageName = packageName,
                            appName = item.optString("appName", packageName.ifBlank { "未知应用" }),
                            userId = item.optInt("userId", 0),
                            userLabel = item.optString("userLabel", "主空间"),
                            sessionId = sessionId,
                            sessionLabel = item.optString("sessionLabel", ""),
                            createdAtEpochMs = item.optLong("createdAtEpochMs", 0L),
                            backupMode = mode,
                            reason = item.optString("reason", "备份失败"),
                            possibleCause = item.optString("possibleCause", "请检查存储空间、权限或应用数据访问状态。")
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 在持有 [mutex] 的前提下将失败记录列表以 UTF-8 编码原子写入磁盘。
     *
     * 优先尝试 `ATOMIC_MOVE`，文件系统不支持时自动降级为 `REPLACE_EXISTING` 覆盖移动。
     *
     * @param records 待落盘的失败记录列表。
     */
    private fun writeRecordsUnsafe(records: List<BackupFailureRecord>) {
        indexFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val array = JSONArray()
        records.forEach { record ->
            array.put(
                JSONObject().apply {
                    put("appKey", record.appKey)
                    put("packageName", record.packageName)
                    put("appName", record.appName)
                    put("userId", record.userId)
                    put("userLabel", record.userLabel)
                    put("sessionId", record.sessionId)
                    put("sessionLabel", record.sessionLabel)
                    put("createdAtEpochMs", record.createdAtEpochMs)
                    put("backupMode", record.backupMode.name)
                    put("reason", record.reason)
                    put("possibleCause", record.possibleCause)
                }
            )
        }
        val tmp = File(indexFile.parentFile, "${indexFile.name}.tmp")
        tmp.writeText(array.toString(2), Charsets.UTF_8)
        try {
            Files.move(
                tmp.toPath(),
                indexFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
