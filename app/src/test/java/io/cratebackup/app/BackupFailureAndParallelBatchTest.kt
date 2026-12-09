package io.cratebackup.app

import io.cratebackup.app.data.BackupFailureStore
import io.cratebackup.app.domain.AppBackupScope
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupFailureAndParallelBatchTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun failureStore_roundTripsFailureOnlySessionAndDeletesWholeBatch() = runTest {
        val store = BackupFailureStore(File(tempFolder.root, "catalog-failures.json"))
        val record = BackupFailureRecord(
            appKey = "0:com.example.bad",
            packageName = "com.example.bad",
            appName = "故障应用",
            userId = 0,
            userLabel = "主空间",
            sessionId = "batch_failed",
            sessionLabel = "失败批次",
            createdAtEpochMs = 123L,
            backupMode = BackupMode.ROOT,
            reason = "permission denied",
            possibleCause = "Root access was denied"
        )

        val restored = BackupFailureStore(File(tempFolder.root, "catalog-failures.json"))
        assertEquals(listOf(record), store.upsert(record))
        assertEquals(listOf(record), restored.loadRecords())
        val failureSession = CrateBackupViewModel.groupArchivesIntoSessions(emptyList(), restored.loadRecords())
        assertEquals(1, failureSession.size)
        assertEquals(emptyList<Any>(), failureSession.single().archives)
        assertEquals(listOf(record), failureSession.single().failedApps)
        assertEquals(emptyList<BackupFailureRecord>(), restored.removeSession("batch_failed"))
        assertTrue(restored.loadRecords().isEmpty())
    }

    @Test
    fun failureStore_concurrentUpsertsRemainUniqueAndDurable() = runTest {
        val file = File(tempFolder.root, "concurrent-failures.json")
        val store = BackupFailureStore(file)
        val records = (0 until 24).map { index ->
            BackupFailureRecord(
                appKey = "0:com.example.app$index",
                packageName = "com.example.app$index",
                appName = "应用 $index",
                userId = 0,
                userLabel = "主空间",
                sessionId = "parallel-batch",
                sessionLabel = "并发批次",
                createdAtEpochMs = index.toLong(),
                backupMode = BackupMode.NON_ROOT,
                reason = "采集失败 $index",
                possibleCause = "检查授权 $index"
            )
        }

        records.map { record -> async { store.upsert(record) } }.awaitAll()
        val reloaded = BackupFailureStore(file).loadRecords()
        assertEquals(records.toSet(), reloaded.toSet())
        assertEquals(records.size, reloaded.map { it.appKey }.distinct().size)
    }

    @Test
    fun smallAppBatching_capsParallelismAndSerializesUnknownOrLargeSizes() {
        fun app(name: String, apkSize: Long, dataSize: Long = 0L) = AppItem(
            packageName = "com.example.$name",
            appName = name,
            versionName = "1",
            versionCode = 1L,
            apkPaths = listOf("/$name.apk"),
            estimatedSizeBytes = apkSize + dataSize,
            isSystemApp = false,
            accentColors = emptyList(),
            apkSizeBytes = apkSize,
            dataSizeBytes = dataSize
        )

        val small = (1..7).map { app("small$it", 5L * 1024 * 1024) }
        val unknown = app("unknown", 5L * 1024 * 1024, -1L)
        val exactlyThreshold = app("threshold", 100L * 1024 * 1024)
        val smallAfterUnknown = app("after", 5L * 1024 * 1024)
        val apps = small + unknown + exactlyThreshold + smallAfterUnknown
        val batches = CrateBackupViewModel.buildBackupBatches(
            apps,
            apps.associate { it.appKey to AppBackupScope(includeApk = true, includeData = it.dataSizeBytes != 0L) },
            maxParallel = 3
        )

        assertEquals(listOf(3, 3, 1, 1, 1, 1), batches.map { it.size })
        assertEquals(small[6].appKey, batches[2].single().appKey)
        assertEquals(unknown.appKey, batches[3].single().appKey)
        assertEquals(exactlyThreshold.appKey, batches[4].single().appKey)
        assertEquals(smallAfterUnknown.appKey, batches[5].single().appKey)
        assertTrue(batches.all { it.size <= 3 })
        assertEquals(4, CrateBackupViewModel.buildBackupBatches(small, emptyMap(), maxParallel = 9).first().size)
        assertEquals(1, CrateBackupViewModel.buildBackupBatches(small, emptyMap(), allowSmallAppParallelism = false).first().size)
    }
}
