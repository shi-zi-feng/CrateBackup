package io.cratebackup.app.data

import android.content.Context
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.note.NoteVendor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

/**
 * 同一批次只获取一次仓库独占权。所有子任务连同失败回滚均结束后，才能放行备份、删除和回收。
 * @param context 应用上下文，仅用于创建调度策略。
 * @param settings 启动时固定的性能与存储设置，执行中不重读。
 */
internal class RestoreBatchScheduler(context: Context, settings: BackupSettings) {
    /** 恢复批次的并发预算，仅在独占仓库期间使用。 */
    private val policy = BatchConcurrency(context, settings, restoring = true)

    /**
     * 在 IO 协程调度普通应用，同包不同用户按领取顺序执行。扩展数据和可能写入别家应用的笔记迁移
     * 作为分界，前一组全部退出后才执行。等待仓库时可立即撤销，入场后只协作取消，避免打断回滚。
     * @param archives 按用户选择顺序排列、按归档 ID 去重的队列。
     * @param stop 用户取消信号，触发后不再领取任务。
     * @param runItem 已持有仓库独占权时的单项操作，禁止在内部重复申请仓库锁。
     * @return 所有在途项退出后返回，父协程的取消和未处理异常向上传播。
     */
    suspend fun execute(
        archives: List<ArchiveRecord>,
        stop: Deferred<Unit>,
        runItem: suspend (ArchiveRecord) -> Unit
    ): Unit = coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val work = launch {
            ArchiveOperationGate.exclusive {
                entered.complete(Unit)
                var start = 0
                for (end in 0..archives.size) {
                    if (stop.isCompleted) break
                    val barrier = archives.getOrNull(end)
                    if (barrier != null && !barrier.isExtendedData &&
                        NoteVendor.entries.none { it.packageName == barrier.packageName }
                    ) continue
                    if (start < end) {
                        policy.execute(
                            items = archives.subList(start, end),
                            key = { it.packageName },
                            bytes = { archive ->
                                // 快照清单和差异文件无法代表解包体积，外置卷也限制随机读取路数。
                                val path = archive.archivePath
                                val removable = path.startsWith("/mnt/media_rw/") ||
                                    (path.startsWith("/storage/") && !path.startsWith("/storage/emulated/"))
                                when {
                                    archive.isCdcSnapshot || archive.isIncremental -> 0L
                                    removable -> maxOf(archive.archiveSizeBytes, 2L * 1024 * 1024 * 1024)
                                    else -> archive.archiveSizeBytes
                                }
                            },
                            cancelled = { stop.isCompleted },
                            runItem = runItem
                        )
                    }
                    if (barrier != null && !stop.isCompleted) runItem(barrier)
                    start = end + 1
                }
            }
        }
        // 信号先到时，拿到锁的协程也会在首项前看到停止标记；进入后不强杀正在提交的事务。
        select<Unit> {
            entered.onAwait { }
            stop.onAwait { if (!entered.isCompleted) work.cancel() }
            work.onJoin { }
        }
        work.join()
    }
}
