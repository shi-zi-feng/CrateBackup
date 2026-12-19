package io.cratebackup.app.extended

import io.cratebackup.app.data.RootShellHelper
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** 通过 Root 将录音恢复到主空间小米录音机的外部应用目录。 */
internal object XiaomiRecordingRestore {
    /** 小米录音机的包名，用于查找主空间中的实际应用 UID。 */
    private const val RECORDER_PACKAGE = "com.android.soundrecorder"

    /** 与 `/storage/emulated/0` 对应的后台存储路径，沿用应用数据恢复使用的 Root 挂载命名空间。 */
    private const val STORAGE_ROOT = "/data/media/0"

    /**
     * 逐个将录音复制到目标文件系统的隐藏暂存目录，比较字节，授权给录音机后原子发布。
     * Root 命令在 IO 线程运行。同名文件保留，失败和取消时仅清理本次未发布的暂存内容。
     *
     * @param root 已获用户许可的特权执行器。
     * @param audioFiles 归档内已识别的普通音频文件。
     * @param shouldCancel 归档恢复的取消检测回调。
     * @return 成功发布的录音数量。
     * @throws IOException 当录音机未安装、Root 执行失败或落盘校验失败时抛出。
     * @throws CancellationException 当调用方取消时抛出。
     */
    suspend fun restore(root: RootShellHelper, audioFiles: List<File>, shouldCancel: () -> Boolean): Int {
        val androidData = "$STORAGE_ROOT/Android/data"
        val destination = "$STORAGE_ROOT/${RecordingRestoreDestinationResolver.XIAOMI_RELATIVE_PATH.trimEnd('/')}"
        val packageDirectory = "$androidData/$RECORDER_PACKAGE"
        val packages = root.execSu("pm list packages --user 0 -U $RECORDER_PACKAGE", 15_000L, shouldCancel)
        if (shouldCancel()) throw CancellationException("录音恢复已取消")
        if (!packages.isSuccess) throw IOException("无法通过 Root 查询小米录音机")
        val uid = packages.stdout.lineSequence()
            .firstOrNull { it.startsWith("package:$RECORDER_PACKAGE uid:") }
            ?.substringAfter(" uid:")
            ?.toIntOrNull()
            ?.takeIf { it > 0 } ?: throw IOException("主空间未安装小米录音机")

        val target = RootShellHelper.quoteShellArg(destination)
        val packageDir = RootShellHelper.quoteShellArg(packageDirectory)
        val parent = RootShellHelper.quoteShellArg(androidData)
        // 缺少目录时沿用 Android/data 的组和应用 UID。已存在的目录沿用录音机的配置。
        val setup = """
            set -e
            [ -d $parent ] && [ ! -L $parent ] || exit 1
            [ ! -L $packageDir ] && [ ! -L $target ] || exit 1
            if [ ! -d $packageDir ]; then
              mkdir -m 700 $packageDir
              chown "$uid:$(stat -c %g $parent)" $packageDir
              chmod 2700 $packageDir
            fi
            if [ ! -d $target ]; then
              mkdir -m 700 $target
              chown "$uid:$(stat -c %g $packageDir)" $target
              chmod 2700 $target
            fi
        """.trimIndent()
        if (!root.execSu(setup, 15_000L, shouldCancel).isSuccess) {
            if (shouldCancel()) throw CancellationException("录音恢复已取消")
            throw IOException("无法通过 Root 准备小米录音机目录")
        }

        for (file in audioFiles) {
            if (shouldCancel()) throw CancellationException("录音恢复已取消")
            val stage = "$destination/.cratebackup-${UUID.randomUUID()}"
            val command = buildCopyCommand(file, destination, stage, uid)
            var published = false
            try {
                val result = root.execSu(command, 600_000L, shouldCancel)
                published = result.isSuccess
                if (shouldCancel()) throw CancellationException("录音恢复已取消")
                if (!published) throw IOException("小米录音写入或校验失败")
            } finally {
                // 进程被强制中断时可能无法执行 shell trap，由调用方按本次唯一目录补做清理。
                if (!published) withContext(NonCancellable) {
                    root.execSu("rm -rf -- ${RootShellHelper.quoteShellArg(stage)}", 10_000L)
                }
            }
        }
        return audioFiles.size
    }

    /**
     * 生成单个录音的 Root 写入命令，所有文件路径和名称均作为引用过的参数处理。
     * 同卷硬链接以目标目录和暂存文件名为参数，由文件系统在原子操作中保护已存在的文件。
     *
     * @param file 待恢复的源音频，命令执行时要求为非空普通文件。
     * @param destination 固定的录音机目录。
     * @param stage 本次文件复制专用的隐藏暂存目录。
     * @param uid 目标录音机的应用 UID。
     * @return 可交给 Root 执行器的 shell 脚本，失败时以非零状态退出。
     */
    private fun buildCopyCommand(file: File, destination: String, stage: String, uid: Int): String {
        val dollar = '$'
        val name = ExtendedFileOperations.safeSegment(file.name)
        val lastDot = name.lastIndexOf('.')
        val extension = if (lastDot > 0) name.substring(lastDot) else ""
        // 同名时为数字后缀预留文件名空间。按 Unicode 字符截断，避免拆开代理项。
        val base = if (extension.isEmpty()) name else name.removeSuffix(extension)
        val stem = base.substring(0, base.offsetByCodePoints(0, minOf(48, base.codePointCount(0, base.length))))
        return """
            set -e
            source=${RootShellHelper.quoteShellArg(file.absolutePath)}
            target=${RootShellHelper.quoteShellArg(destination)}
            stage=${RootShellHelper.quoteShellArg(stage)}
            name=${RootShellHelper.quoteShellArg(name)}
            stem=${RootShellHelper.quoteShellArg(stem)}
            ext=${RootShellHelper.quoteShellArg(extension)}
            [ -f "${dollar}source" ] && [ ! -L "${dollar}source" ] && [ -s "${dollar}source" ] || exit 1
            [ -d "${dollar}target" ] && [ ! -L "${dollar}target" ] || exit 1
            mkdir -m 700 "${dollar}stage"
            trap 'rm -rf -- "${dollar}stage"' EXIT
            trap 'exit 1' HUP INT TERM
            temp="${dollar}stage/${dollar}name"
            cp -P -- "${dollar}source" "${dollar}temp"
            [ -f "${dollar}temp" ] && [ ! -L "${dollar}temp" ] || exit 1
            cmp -s "${dollar}source" "${dollar}temp"
            group=$(stat -c %g "${dollar}target")
            chown "$uid:${dollar}group" "${dollar}temp"
            chmod 600 "${dollar}temp"
            suffix=1
            while ! ln -- "${dollar}temp" "${dollar}target/${dollar}name" 2>/dev/null; do
              [ -e "${dollar}target/${dollar}name" ] || [ -L "${dollar}target/${dollar}name" ] || exit 1
              [ "${dollar}suffix" -le 10000 ] || exit 1
              name="${dollar}{stem}_${dollar}suffix${dollar}ext"
              mv -- "${dollar}temp" "${dollar}stage/${dollar}name"
              temp="${dollar}stage/${dollar}name"
              suffix=$((suffix + 1))
            done
        """.trimIndent()
    }
}
