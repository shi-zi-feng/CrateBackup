package io.cratebackup.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 统一引导、设置与后台任务的备份目录检查，避免以应用 UID 的可见性推断 Root 能力。 */
internal object BackupDirectoryAccess {
    /** 在界面展示固定提示，不拼接文档 URI、用户路径或底层命令输出。 */
    const val UNAVAILABLE = "备份目录读写检查未通过，请确认存储已挂载、Root 已授权，或重新选择目录"

    /**
     * 在 IO 调度器核对目标。Root 可探测本地卷直写，普通权限及 Shizuku 使用应用目录和获准的 SAF 镜像。
     * @param context 应用上下文。
     * @param shell 当前会话的超级用户操作助手。
     * @param directPath 内置选择器指定的共享目录，未选择时为空。
     * @param treeUri 系统选择器返回的目录树，优先于本地路径。
     * @param mode 本次保存目录所使用的运行模式。
     * @return 可保存的本地输出路径，授权或探测失败返回 null，取消向上传播。
     */
    suspend fun prepare(
        context: Context,
        shell: RootShellHelper,
        directPath: String?,
        treeUri: String?,
        mode: BackupMode
    ): String? = withContext(Dispatchers.IO) {
        try {
            val local = if (treeUri.isNullOrBlank()) directPath else RootStoragePathResolver.resolve(treeUri)
            if (mode == BackupMode.ROOT && local != null) {
                // ColorOS 文档提供方可能错误上报写权限，直接使用与打包相同的特权身份核对所选子目录。
                val volume = RootStoragePathResolver.managedVolumeRoot(local) ?: return@withContext null
                return@withContext local.takeIf { it != volume && it == it.trim() && shell.probeBackupDirectory(it) }
            }
            if (!treeUri.isNullOrBlank()) {
                val uri = Uri.parse(treeUri)
                val tree = DocumentFile.fromTreeUri(context, uri) ?: return@withContext null
                if (!tree.isDirectory || !tree.canRead() || !tree.canWrite()) return@withContext null
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            // 从自定义目录切换到文档提供方时，镜像源必须回到应用目录，避免继续写入上一个卷。
            SettingsRepository(context).defaultBackupDirPath()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 每批启动前检查一次共享目录，避免为每个应用重复启动特权进程。
     * @param context 用于识别应用专属默认目录。
     * @param shell 执行真实写入检查的 Root 助手。
     * @param settings 本次任务不可变的配置快照。
     * @return 默认目录可写或共享目录通过检查时返回真，卷丢失、路径错配及访问异常时返回假。
     */
    suspend fun ready(context: Context, shell: RootShellHelper, settings: BackupSettings): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val path = settings.backupDirPath
                if (path == SettingsRepository(context).defaultBackupDirPath()) {
                    val dir = java.io.File(path)
                    return@withContext dir.isDirectory && dir.canWrite()
                }
                if (settings.mode != BackupMode.ROOT) {
                    // 兼容旧版本保存在应用可写目录中的配置，免 Root 工作流不调用 su。
                    val dir = java.io.File(path)
                    return@withContext dir.isDirectory && dir.canWrite()
                }
                val tree = settings.backupDirTreeUri
                if (!tree.isNullOrBlank() && RootStoragePathResolver.resolve(tree) != path) return@withContext false
                val volume = RootStoragePathResolver.managedVolumeRoot(path) ?: return@withContext false
                path != volume && shell.probeBackupDirectory(path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
}
