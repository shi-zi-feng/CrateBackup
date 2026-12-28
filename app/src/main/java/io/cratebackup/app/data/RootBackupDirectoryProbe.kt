package io.cratebackup.app.data

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.annotation.Keep
import java.util.UUID

/**
 * 由 su 通过 app_process 加载的单次目录探针。独立进程只执行同步 I/O，不继承应用状态或打开的目录，
 * 每次调用持有自己的文件描述符，不共享临时文件名。入口通过类名调用，发布版须保留静态 main 方法。
 */
@Keep
internal object RootBackupDirectoryProbe {
    /** 只有清理完成才向调用方回传此固定标志，不回显路径、文件内容或异常。 */
    const val SUCCESS = "@@CRATE_DIRECTORY_OK"

    /** Android 支持的 Linux 架构均以此位表示 O_PATH，SDK 未公开该常量。 */
    private const val O_PATH = 0x200000

    /** 以描述符固定目录或文件本身，不解引用末段链接，也不打开设备或管道进行读写。 */
    private val pinFlags = O_PATH or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC

    /**
     * 在 Root 子进程主线程读取一次有结束标记的 UTF-8 请求，重新校验边界。任何异常都以无输出失败退出，
     * 避免 app_process 的默认异常处理器把文件名写入系统日志。
     *
     * @param args 不接收命令行路径，防止授权管理器记录用户目录。
     */
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.isNotEmpty() || Os.geteuid() != 0) return
        try {
            // 不等 su 转发 EOF。末尾空字节可区分合法请求和管道提前关闭留下的路径前缀。
            val reader = System.`in`.bufferedReader(Charsets.UTF_8)
            val deadline = reader.readLine()?.toLongOrNull() ?: return
            val request = reader.readLine() ?: return
            if (!request.endsWith('\u0000')) return
            val path = request.dropLast(1).trimEnd('/')
            val root = RootStoragePathResolver.managedVolumeRoot(path) ?: return
            if (path == root) return
            openDirectory(root, path, deadline).use { publicDirectory ->
                check(SystemClock.elapsedRealtime() < deadline)
                // 与 Rust CLI 的 resolve_direct_storage_path 保持一致。经共享卷创建目录以沿用
                // 系统属主，再逐段打开已存在的底层目录，绝不根据外部输入自行补建 /data 路径。
                if (root.startsWith("/storage/emulated/") && java.io.File("/data/media").isDirectory) {
                    val backing = "/data/media/" + path.removePrefix("/storage/emulated/")
                    openDirectory(backing, backing, deadline).use { directory ->
                        check(SystemClock.elapsedRealtime() < deadline)
                        probe("/proc/self/fd/${directory.fd}")
                    }
                } else {
                    probe("/proc/self/fd/${publicDirectory.fd}")
                }
            }
            System.out.println(SUCCESS)
        } catch (_: Exception) {
            // su 的退出码可能被包装器改写，调用方还会核对成功标志。
        }
    }

    /**
     * 在当前进程内逐级固定父目录，始终只相对已打开的描述符解析一个路径段。
     * 只允许补建卷根之后的选定子目录，不因卷未挂载而在空挂载点创建替代目录。
     *
     * @param root 不允许创建的路径前缀，底层存储使用完整目标路径以禁止补建任意一级。
     * @param path 位于该卷的规范绝对路径。
     * @param deadline 与调用进程共享的单调时钟截止毫秒值，过期后不再补建目录。
     * @return 由调用方关闭的目标目录描述符。遇到链接、非目录或其他 I/O 错误时关闭中间描述符并抛出异常。
     */
    private fun openDirectory(root: String, path: String, deadline: Long): ParcelFileDescriptor {
        val rootDepth = root.count { it == '/' }
        var parent = pinDirectory("/")
        try {
            path.drop(1).split('/').forEachIndexed { index, name ->
                // /proc/self/fd 的父级是本进程持有的内核引用。即使原目录改名，后续操作也不会转向替换它的链接。
                val child = "/proc/self/fd/${parent.fd}/$name"
                val next = try {
                    pinDirectory(child)
                } catch (missing: ErrnoException) {
                    if (missing.errno != OsConstants.ENOENT || index < rootDepth) throw missing
                    check(SystemClock.elapsedRealtime() < deadline)
                    try {
                        Os.mkdir(child, OsConstants.S_IRWXU or OsConstants.S_IRWXG)
                    } catch (race: ErrnoException) {
                        if (race.errno != OsConstants.EEXIST) throw race
                    }
                    // 并发创建的条目也必须重新以 O_NOFOLLOW 打开检查，不能信任 mkdir 返回时的目录状态。
                    pinDirectory(child)
                }
                parent.close()
                parent = next
            }
            return parent
        } catch (failure: Exception) {
            parent.close()
            throw failure
        }
    }

    /**
     * 同步打开单个目录。O_PATH 与 O_NOFOLLOW 同用时可能获得链接自身的描述符，必须再核对目录类型。
     *
     * @param path 根路径或相对固定父目录拼接的单个名字。
     * @return 供调用方持有并关闭的副本，原始描述符在成功和异常路径均关闭，非目录抛出异常。
     */
    private fun pinDirectory(path: String): ParcelFileDescriptor {
        val fd = Os.open(path, pinFlags, 0)
        try {
            check(OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
            return ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }

    /**
     * 以独占创建的文件验证写入、重新打开读取和同目录改名。无需硬链接、权限修改或目录 fsync，
     * 兼容由 FUSE 合成属主和模式位的共享卷。始终只清理身份仍与本次创建一致的名字。
     *
     * @param directory 已固定且在本方法结束前保持打开的目录描述符路径。
     * @throws Exception 同步读写、比较、重命名或清理任一步失败均由入口判定自检失败。
     */
    private fun probe(directory: String) {
        var name = "$directory/.crate-probe-${UUID.randomUUID()}"
        val payload = UUID.randomUUID().toString().toByteArray(Charsets.UTF_8)
        val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_WRONLY
        val writer = Os.open(name, flags, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        try {
            val created = Os.fstat(writer)
            try {
                check(Os.write(writer, payload, 0, payload.size) == payload.size)
                try {
                    Os.fsync(writer)
                } catch (unsupported: ErrnoException) {
                    // 部分 FUSE 实现不提供同步接口，仍需完成后续两次重开校验。真实写盘错误必须上报失败。
                    if (unsupported.errno != OsConstants.EINVAL && unsupported.errno != OsConstants.EOPNOTSUPP) {
                        throw unsupported
                    }
                }
                verify(name, created, payload)

                // 目标名在进程内临时生成，不由源名推导，也不通过命令行或日志暴露。仅明确不存在时才执行同目录改名。
                val target = "$directory/.crate-renamed-${UUID.randomUUID()}"
                try {
                    Os.lstat(target)
                    error("探针目标已被占用")
                } catch (missing: ErrnoException) {
                    if (missing.errno != OsConstants.ENOENT) throw missing
                }
                checkIdentity(created, Os.lstat(name))
                Os.rename(name, target)
                name = target
                verify(name, created, payload)
            } finally {
                // 持有原始描述符直至删除，防止被移走的条目释放 inode 后又被其他文件复用。
                checkIdentity(created, Os.lstat(name))
                Os.remove(name)
            }
        } finally {
            Os.close(writer)
        }
    }

    /**
     * 同步重新打开临时文件，核对身份后才读取，额外读取一个字节以识别尾部多余内容。
     *
     * @param name 本次创建或改名后的单个文件路径。
     * @param created 创建时从仍持有的写描述符获取的文件身份。
     * @param payload 写入的 UTF-8 字节序列。
     * @throws Exception 名字已被调换、无法读取或内容不一致时抛出，读取描述符在退出时关闭。
     */
    private fun verify(name: String, created: StructStat, payload: ByteArray) {
        checkIdentity(created, Os.lstat(name))
        val reader = Os.open(name, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            checkIdentity(created, Os.fstat(reader))
            val data = ByteArray(payload.size + 1)
            check(Os.fstat(reader).st_size == payload.size.toLong())
            check(Os.read(reader, data, 0, data.size) == payload.size)
            check(data.copyOf(payload.size).contentEquals(payload))
        } finally {
            Os.close(reader)
        }
    }

    /**
     * 只按内核文件身份与类型配对，不依赖 FUSE 的权限位或属主，无额外 I/O。
     *
     * @param created 独占创建时的文件状态。
     * @param actual 当前名字或重开描述符的文件状态。
     * @throws IllegalStateException 普通文件被替换或出现其他硬链接时拒绝继续操作。
     */
    private fun checkIdentity(created: StructStat, actual: StructStat) {
        check(OsConstants.S_ISREG(actual.st_mode) && actual.st_nlink == 1L)
        check(created.st_dev == actual.st_dev && created.st_ino == actual.st_ino)
    }
}
