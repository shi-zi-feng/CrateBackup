package io.cratebackup.app.data

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.PerformanceMode
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 随协程传递单个 CLI 的原生工作线程额度，跨 IO 调度不会污染其他任务的环境。
 *
 * @property threads 单个原生线程池允许的最大工作线程数。
 */
internal class NativeThreadBudget(val threads: Int) : AbstractCoroutineContextElement(Key) {
    /** 从任务上下文读取额度，独立导入与恢复不继承批处理参数。 */
    companion object Key : CoroutineContext.Key<NativeThreadBudget>
}

/**
 * 在进程内协调手动备份、定时备份、完整性校验与独占仓库的恢复批次。每批读取一次设置，系统压力只影响新任务。
 *
 * @param context 用于读取温控和内存状态，仅保留系统服务。
 * @param settings 本批设置快照。
 * @param verifying 为真时使用独立的校验上限和只读任务键。
 * @param restoring 仅供已取得仓库独占权的恢复批次使用，按包名互斥，不合并同包名的多份归档。
 */
class BatchConcurrency(
    context: Context,
    settings: BackupSettings,
    private val verifying: Boolean = false,
    private val restoring: Boolean = false
) {
    /** 进程内仅登记正在运行的项目，不在持锁期间访问系统服务或文件。 */
    private companion object {
        /** 按任务标识记录体积等级和授予的原生线程数，避免多个 CLI 各自占满全部核心。 */
        val sharedRunning = mutableMapOf<String, Pair<Int, Int>>()
        /** 释放名额时通知所有等待者，版本检查防止订阅前丢失唤醒。 */
        val sharedRevision = MutableStateFlow(0L)
    }

    /** 备份可能已领取名额并等待仓库，恢复若再等它归还名额就会死锁，故独占期间单独记账。 */
    private val running = if (restoring) mutableMapOf<String, Pair<Int, Int>>() else sharedRunning
    /** 与当前任务表配对的唤醒信号，批次退出后随实例释放。 */
    private val revision = if (restoring) MutableStateFlow(0L) else sharedRevision
    /** 仅恢复读取暂存卷剩余容量，避免低空间下并行展开多个副本。 */
    private val stagingVolume = if (restoring) context.cacheDir else null

    /** 由系统决定当前热状态，缺少服务时忽略该项。 */
    private val power = context.getSystemService(PowerManager::class.java)
    /** 读取系统内存压力，无需额外权限。 */
    private val memory = context.getSystemService(ActivityManager::class.java)
    /** 限制单批的最高并发；非本机共享目录和远程镜像优先降低随机读写。 */
    private val limit: Int = run {
        val configured = when {
            restoring -> settings.performance.restoreLimit
            verifying -> settings.performance.verifyLimit
            else -> settings.performance.backupLimit
        }
        val path = settings.backupDirPath
        val external = path.startsWith("/mnt/media_rw/") ||
            (path.startsWith("/storage/") && !path.startsWith("/storage/emulated/"))
        val mirror = !settings.backupDirTreeUri.isNullOrBlank() &&
            RootStoragePathResolver.resolve(settings.backupDirTreeUri) != path
        when {
            !restoring && !verifying && settings.cdcDedupeEnabled && !settings.encryptionEnabled -> 1
            mirror || external -> minOf(2, configured)
            else -> configured
        }
    }
    /** 省电模式还会约束单个归档的原生线程数。 */
    private val cores = if (settings.performance.mode == PerformanceMode.ECO) 1
        else Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    /**
     * 在 IO 线程上采样，不打断已经在写入的归档，服务不可用时保守执行。
     *
     * @return 当前设备允许的并发上限及原生线程预算。
     */
    private fun capacity(): Pair<Int, Int> = try {
        val info = ActivityManager.MemoryInfo()
        memory?.getMemoryInfo(info)
        val heat = power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val available = when {
            info.lowMemory || heat >= PowerManager.THERMAL_STATUS_SEVERE -> 1
            stagingVolume != null && stagingVolume.usableSpace < 2L * 1024 * 1024 * 1024 -> 1
            heat >= PowerManager.THERMAL_STATUS_MODERATE ||
                (info.threshold > 0 && info.availMem < info.threshold * 2) -> minOf(2, cores)
            heat >= PowerManager.THERMAL_STATUS_LIGHT -> maxOf(1, cores / 2)
            else -> cores
        }
        minOf(limit, available) to available
    } catch (_: RuntimeException) {
        1 to 1
    }

    /**
     * 选择尚未触及同体积并发上限的任务，大文件等待时允许小文件先执行。
     *
     * @param items 本批有限列表，按原始顺序优先领取。
     * @param key 纯函数，生成批次间稳定的项目标识。
     * @param bytes 纯函数，返回预估处理量，未知大小按大文件限制并发。
     * @param cancelled 外部停止标志，检查时不持有调度锁。
     * @param runItem 在 IO 协程执行的单项操作，失败和取消由调用方处理。
     * @return 所有工作协程结束后返回，异常或取消时始终释放已领取的名额。
     */
    suspend fun <T : Any> execute(
        items: List<T>,
        key: (T) -> String,
        bytes: (T) -> Long,
        cancelled: () -> Boolean = { false },
        runItem: suspend (T) -> Unit
    ) = coroutineScope {
        val prefix = if (verifying) "verify/" else "app/"
        // Android 各用户共享包安装状态。同包恢复按原顺序领取，不能因互斥键相同丢弃分身归档。
        val pending = (if (restoring) items else items.distinctBy(key)).map { item ->
            val size = bytes(item)
            val category = when {
                size >= 10L * 1024 * 1024 * 1024 -> 1
                size >= 2L * 1024 * 1024 * 1024 || size <= 0 -> 2
                size >= 500L * 1024 * 1024 -> 3
                size >= 100L * 1024 * 1024 -> 4
                else -> 8
            }
            Triple(item, prefix + key(item), category)
        }.toMutableList()
        repeat(minOf(limit, pending.size)) {
            launch(Dispatchers.IO) {
                while (!cancelled()) {
                    currentCoroutineContext().ensureActive()
                    val (allowed, cpu) = capacity()
                    val before = revision.value
                    var threads = 1
                    val task = synchronized(running) {
                        if (pending.isEmpty()) return@launch
                        val active = running.keys.count { it.startsWith(prefix) }
                        val free = cpu - running.values.sumOf { it.second }
                        val seen = if (restoring) HashSet<String>() else null
                        val index = if (active >= allowed || free <= 0) -1 else pending.indexOfFirst { candidate ->
                            seen?.add(candidate.second) != false && candidate.second !in running &&
                                running.values.count { it.first <= candidate.third } < candidate.third
                        }
                        if (index < 0) null else {
                            val selected = pending.removeAt(index)
                            // 同级大文件不能占满所有名额，为当前任务保留可用的压缩线程。
                            val otherKinds = pending.any { it.third != selected.third }
                            val workers = minOf(
                                allowed - active,
                                pending.size + 1,
                                if (otherKinds) allowed else (selected.third - active).coerceAtLeast(1)
                            )
                            // 恢复以流式解压为主，无需为单个大包预占所有压缩线程。
                            threads = if (restoring) 1 else (free / workers).coerceAtLeast(1)
                            running[selected.second] = selected.third to threads
                            selected
                        }
                    }
                    if (task == null) {
                        // 文件取消信号和温控下降不会触发名额释放，等待时也需要定期复核。
                        withTimeoutOrNull(750L) { revision.first { it != before } }
                        continue
                    }
                    try {
                        if (!cancelled()) withContext(NativeThreadBudget(threads)) { runItem(task.first) }
                    } finally {
                        synchronized(running) {
                            running.remove(task.second)
                            revision.value += 1
                        }
                    }
                }
            }
        }
    }
}
