package io.cratebackup.app.data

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

/** Stores failed backup items separately from archive records, including batches with no successful archives. */
class BackupFailureStore(private val indexFile: File) {
    private val mutex = Mutex()

    suspend fun loadRecords(): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock { readRecordsUnsafe().sortedByDescending { it.createdAtEpochMs } }
    }

    suspend fun upsert(record: BackupFailureRecord): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val records = readRecordsUnsafe().toMutableList()
            val existing = records.indexOfFirst { it.sessionId == record.sessionId && it.appKey == record.appKey }
            if (existing >= 0) records[existing] = record else records.add(record)
            records.sortedByDescending { it.createdAtEpochMs }.also(::writeRecordsUnsafe)
        }
    }

    suspend fun remove(sessionId: String, appKey: String): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = readRecordsUnsafe()
            val retained = previous.filterNot { it.sessionId == sessionId && it.appKey == appKey }
                .sortedByDescending { it.createdAtEpochMs }
            if (retained.size != previous.size) writeRecordsUnsafe(retained)
            retained
        }
    }

    suspend fun removeSession(sessionId: String): List<BackupFailureRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val previous = readRecordsUnsafe()
            val retained = previous.filterNot { it.sessionId == sessionId }
                .sortedByDescending { it.createdAtEpochMs }
            if (retained.size != previous.size) writeRecordsUnsafe(retained)
            retained
        }
    }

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
                    add(
                        BackupFailureRecord(
                            appKey = appKey,
                            packageName = item.optString("packageName", ""),
                            appName = item.optString("appName", item.optString("packageName", "未知应用")),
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
