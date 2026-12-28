package io.cratebackup.app.shizuku

import android.content.pm.PackageManager
import android.util.Log
import io.cratebackup.app.data.ExternalStageResult
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.ShellCommandResult
import java.io.File
import java.lang.reflect.Method
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

/**
 * Shizuku 免 Root 增强模式助手。
 *
 * 在未获取 Root 权限的设备上借助 Shizuku（ADB Shell `uid=2000`）权限实现：
 * - 安全检测 Shizuku 服务可用性与授权状态（未安装或未启动 Shizuku Manager 时绝不崩溃）；
 * - 执行带超时保护与显式 UTF-8 解码的 Shizuku Shell 命令；
 * - 通过 `pm install-create` / `pm install-write` / `pm install-commit` 静默安装单个或整组 Split APKs；
 * - 无需 Root 即可暂存与还原受限外部目录 `/sdcard/Android/data/<pkg>`、`/sdcard/Android/obb/<pkg>` 与 `/sdcard/Android/media/<pkg>`。
 */
open class ShizukuShellHelper {

    /**
     * Shizuku 授权结果回调句柄，用于向外部隔离 `rikka.shizuku.Shizuku` SDK 类型。
     */
    private var permissionResultListener: Shizuku.OnRequestPermissionResultListener? = null

    /**
     * Shizuku Binder 上线回调句柄。
     */
    private var binderReceivedListener: Shizuku.OnBinderReceivedListener? = null

    /**
     * Shizuku Binder 断开回调句柄。
     */
    private var binderDeadListener: Shizuku.OnBinderDeadListener? = null

    /**
     * 注册 Shizuku 授权结果与 Binder 存活状态监听。
     *
     * 重复调用时会先注销旧监听，避免内存泄漏或重复回调；
     * 若当前环境未安装或初始化 Shizuku，所有异常均安全捕获并记录告警日志。
     *
     * @param onPermissionResult 授权弹窗返回后的回调，参数依次为请求码与是否已授予权限。
     * @param onBinderStateChanged Shizuku Binder 上线或断开时的回调。
     */
    open fun registerStateListeners(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderStateChanged: () -> Unit
    ) {
        unregisterStateListeners()
        val permListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            onPermissionResult(requestCode, grantResult == PackageManager.PERMISSION_GRANTED)
        }
        val receivedListener = Shizuku.OnBinderReceivedListener {
            onBinderStateChanged()
        }
        val deadListener = Shizuku.OnBinderDeadListener {
            onBinderStateChanged()
        }

        permissionResultListener = permListener
        binderReceivedListener = receivedListener
        binderDeadListener = deadListener

        runCatching {
            Shizuku.addRequestPermissionResultListener(permListener)
            Shizuku.addBinderReceivedListener(receivedListener)
            Shizuku.addBinderDeadListener(deadListener)
        }.onFailure { err ->
            Log.w(TAG, "注册 Shizuku 状态监听失败: ${err.javaClass.simpleName}")
        }
    }

    /**
     * 注销先前注册的 Shizuku 授权结果与 Binder 存活状态监听，释放引用防止泄漏。
     */
    open fun unregisterStateListeners() {
        permissionResultListener?.let { listener ->
            runCatching { Shizuku.removeRequestPermissionResultListener(listener) }
        }
        binderReceivedListener?.let { listener ->
            runCatching { Shizuku.removeBinderReceivedListener(listener) }
        }
        binderDeadListener?.let { listener ->
            runCatching { Shizuku.removeBinderDeadListener(listener) }
        }
        permissionResultListener = null
        binderReceivedListener = null
        binderDeadListener = null
    }

    /**
     * 检测 Shizuku Binder 服务是否处于存活可用状态。
     *
     * 若设备未安装 Shizuku 或服务未启动，严格捕获所有 [Throwable] 并返回 `false`。
     *
     * @return Shizuku 服务在线时返回 `true`，否则返回 `false`。
     */
    open fun isShizukuAvailable(): Boolean {
        return runCatching {
            Shizuku.pingBinder()
        }.getOrDefault(false)
    }

    /**
     * 检测当前应用是否已获得 Shizuku 授权。
     *
     * @return Shizuku 在线且当前版本支持并已授予权限时返回 `true`，否则返回 `false`。
     */
    open fun hasShizukuPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.isPreV11()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    /**
     * 触发 Shizuku 运行时权限申请弹窗。
     *
     * @param requestCode 权限回调请求码，默认使用 [DEFAULT_PERMISSION_REQUEST_CODE]。
     * @return 若成功发起授权请求（或已拥有权限）返回 `true`；Shizuku 不可用或异常时返回 `false`。
     */
    open fun requestShizukuPermission(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(requestCode)
            true
        }.onFailure { err ->
            Log.w(TAG, "请求 Shizuku 授权失败: ${err.javaClass.simpleName}")
        }.getOrDefault(false)
    }

    /**
     * 通过 Shizuku 执行单条 Shell 命令并带超时强制回收。
     *
     * 内部以反射兼容方式调用 `Shizuku.newProcess(String[], String[], String)`（Shizuku 13.x 中该方法为私有 API），
     * 并通过并行协程显式以 `Charsets.UTF_8` 消费标准输出与标准错误流，避免缓冲区写满死锁。
     *
     * @param command 需要在 Shizuku Shell 中执行的命令脚本。
     * @param timeoutMs 最大等待时间（毫秒），默认 30 秒。
     * @return 包含退出码、UTF-8 输出与超时状态的 [ShellCommandResult]。
     */
    open suspend fun execShizukuCommand(
        command: String,
        timeoutMs: Long = 30_000L
    ): ShellCommandResult = withContext(Dispatchers.IO) {
        if (!hasShizukuPermission()) {
            return@withContext ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = "Shizuku 服务不可用或尚未授权",
                timedOut = false
            )
        }

        var process: Process? = null
        try {
            process = invokeShizukuNewProcess(arrayOf("sh", "-c", command))
                ?: return@withContext ShellCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = "无法创建 Shizuku 远程进程",
                    timedOut = false
                )

            val activeProcess = process
            coroutineScope {
                val stdoutDeferred = async(Dispatchers.IO) {
                    runCatching {
                        activeProcess.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }.getOrDefault("")
                }
                val stderrDeferred = async(Dispatchers.IO) {
                    runCatching {
                        activeProcess.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    }.getOrDefault("")
                }

                val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(1L))
                var finished = false
                while (!finished) {
                    ensureActive()
                    val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime())
                    if (remainingMs <= 0L) break
                    finished = activeProcess.waitFor(minOf(remainingMs, PROCESS_POLL_INTERVAL_MS), TimeUnit.MILLISECONDS)
                }

                if (!finished) {
                    forceCloseProcess(activeProcess)
                    stdoutDeferred.cancel()
                    stderrDeferred.cancel()
                    return@coroutineScope ShellCommandResult(
                        exitCode = -2,
                        stdout = "",
                        stderr = "Shizuku 命令执行超时 (${timeoutMs}ms)",
                        timedOut = true
                    )
                }

                val stdout = stdoutDeferred.await().trim()
                val stderr = stderrDeferred.await().trim()
                ShellCommandResult(
                    exitCode = activeProcess.exitValue(),
                    stdout = stdout,
                    stderr = stderr,
                    timedOut = false
                )
            }
        } catch (ce: CancellationException) {
            process?.let(::forceCloseProcess)
            throw ce
        } catch (t: Throwable) {
            process?.let(::forceCloseProcess)
            Log.w(TAG, "Shizuku 命令执行异常: ${t.javaClass.simpleName}")
            ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = t.message ?: t.javaClass.simpleName,
                timedOut = false
            )
        }
    }

    /**
     * 强制销毁远程 Shizuku 进程并立即关闭三条管道流，防止孙进程继承管道导致阻塞读取无法退出。
     *
     * @param process 待回收的远程 [Process] 实例。
     */
    private fun forceCloseProcess(process: Process) {
        runCatching { process.destroyForcibly() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }

    /**
     * 通过 Shizuku 使用 `pm install-create` / `pm install-write` / `pm install-commit` 静默安装单个或一组 Split APKs。
     *
     * 若任意分片写入或提交失败，会自动执行 `pm install-abandon` 清理残留安装会话。
     *
     * @param apkFiles 待安装的 APK 文件列表（包含 `base.apk` 与全部 Split APKs）。
     * @return 静默安装提交成功返回 `true`，失败返回 `false`。
     */
    open suspend fun installApksSilently(apkFiles: List<File>): Boolean = withContext(Dispatchers.IO) {
        val validApks = apkFiles.filter { it.exists() && it.isFile && it.length() > 0L }
        if (validApks.isEmpty() || !hasShizukuPermission()) {
            return@withContext false
        }

        val totalSize = validApks.sumOf { it.length() }
        val createResult = execShizukuCommand(
            command = "pm install-create -r -S $totalSize",
            timeoutMs = 20_000L
        )
        val sessionId = parseInstallSessionId(createResult.stdout)
        if (!createResult.isSuccess || sessionId == null) {
            Log.w(TAG, "Shizuku 创建安装会话失败: code=${createResult.exitCode}")
            return@withContext false
        }

        try {
            validApks.forEachIndexed { index, apkFile ->
                val safeName = sanitizeSplitName(apkFile.name, index)
                val apkSize = apkFile.length()
                val quotedPath = RootShellHelper.quoteShellArg(apkFile.absolutePath)
                val quotedSplitName = RootShellHelper.quoteShellArg(safeName)

                // 优先直接传文件路径，若目标系统 pm 拒绝读取应用私有目录则通过重定向流写入
                val writeCmd = "pm install-write -S $apkSize $sessionId $quotedSplitName $quotedPath " +
                    "|| pm install-write -S $apkSize $sessionId $quotedSplitName - < $quotedPath"
                val writeResult = execShizukuCommand(writeCmd, timeoutMs = 120_000L)
                if (!writeResult.isSuccess) {
                    Log.w(TAG, "Shizuku 写入 Split APK 失败: idx=$index code=${writeResult.exitCode}")
                    abandonInstallSession(sessionId)
                    return@withContext false
                }
            }

            val commitResult = execShizukuCommand(
                command = "pm install-commit $sessionId",
                timeoutMs = 120_000L
            )
            val ok = commitResult.isSuccess &&
                commitResult.stdout.contains("Success", ignoreCase = true)
            if (!ok) {
                Log.w(TAG, "Shizuku 提交安装会话失败: code=${commitResult.exitCode}")
                abandonInstallSession(sessionId)
            }
            ok
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku 静默安装流程异常: ${t.javaClass.simpleName}")
            abandonInstallSession(sessionId)
            false
        }
    }

    /**
     * 通过 Shizuku 免 Root 暂存目标应用的外部存储目录（`Android/data/<pkg>`、`Android/obb/<pkg>` 及 `Android/media/<pkg>`）。
     *
     * 自动排除 `Android/data/<pkg>/cache` 与 `code_cache`，仅授予属主读写执行权限（避免 `a+rX` 导致私有数据全局可读）。
     *
     * @param packageName 目标应用包名（严格校验格式防止命令注入）。
     * @param stagingRoot 本次应用的临时暂存根目录（内部生成 `external_data`、`external_obb`、`external_media`）。
     * @return 指示三类外部目录暂存状态的 [ExternalStageResult]。
     */
    open suspend fun stageExternalAndroidDirs(
        packageName: String,
        stagingRoot: File
    ): ExternalStageResult = withContext(Dispatchers.IO) {
        if (!RootShellHelper.isValidPackageName(packageName) || !hasShizukuPermission()) {
            return@withContext ExternalStageResult()
        }

        val dataDest = File(stagingRoot, "external_data")
        val obbDest = File(stagingRoot, "external_obb")
        val mediaDest = File(stagingRoot, "external_media")

        val hasData = stageSingleExternalDir(
            srcPath = "/sdcard/Android/data/$packageName",
            destDir = dataDest,
            excludeCache = true
        )
        val hasObb = stageSingleExternalDir(
            srcPath = "/sdcard/Android/obb/$packageName",
            destDir = obbDest,
            excludeCache = false
        )
        val hasMedia = stageSingleExternalDir(
            srcPath = "/sdcard/Android/media/$packageName",
            destDir = mediaDest,
            excludeCache = false
        )

        ExternalStageResult(
            hasData = hasData,
            hasObb = hasObb,
            hasMedia = hasMedia
        )
    }

    /**
     * 通过 Shizuku 将解包后的外部存储目录恢复回 `/sdcard/Android/{data,obb,media}/<pkg>`。
     *
     * @param packageName 目标应用包名。
     * @param unpackedRootDir 归档解包根目录。
     * @return 命令执行结果。
     */
    open suspend fun restoreExternalAndroidDirs(
        packageName: String,
        unpackedRootDir: File
    ): ShellCommandResult = withContext(Dispatchers.IO) {
        if (!RootShellHelper.isValidPackageName(packageName)) {
            return@withContext ShellCommandResult(-1, "", "非法应用包名")
        }
        val pairs = listOf(
            File(unpackedRootDir, "external_data") to "/sdcard/Android/data/$packageName",
            File(unpackedRootDir, "external_obb") to "/sdcard/Android/obb/$packageName",
            File(unpackedRootDir, "external_media") to "/sdcard/Android/media/$packageName"
        ).filter { (src, _) -> src.exists() && src.isDirectory }

        if (pairs.isEmpty()) {
            return@withContext ShellCommandResult(0, "无外部目录需要恢复", "")
        }

        val script = pairs.joinToString(" && ") { (src, dst) ->
            val qSrc = RootShellHelper.quoteShellArg(src.absolutePath)
            val qDst = RootShellHelper.quoteShellArg(dst)
            "mkdir -p $qDst && cp -a $qSrc/. $qDst/"
        }
        execShizukuCommand(script, timeoutMs = 120_000L)
    }

    /**
     * 暂存单个外部存储子目录的内部实现。
     *
     * 严禁以 `|| true` 吞没 `cp -a` 错误：复制失败时立即清理半成品目录并返回 `false`。
     *
     * @param srcPath 源外部目录路径。
     * @param destDir 目标暂存目录。
     * @param excludeCache 是否排除 `cache` 与 `code_cache`。
     * @return 暂存成功且目标目录非空时返回 `true`。
     */
    private suspend fun stageSingleExternalDir(
        srcPath: String,
        destDir: File,
        excludeCache: Boolean
    ): Boolean {
        val qSrc = RootShellHelper.quoteShellArg(srcPath)
        val qDst = RootShellHelper.quoteShellArg(destDir.absolutePath)
        val pruneCache = if (excludeCache) {
            "rm -rf $qDst/cache $qDst/code_cache; "
        } else {
            ""
        }
        // 使用 u+rwX 替代 a+rX 防止暂存的私有数据变为全局可读，并通过显式 exit 保留 cp 失败状态。
        val script = "if [ ! -d $qSrc ]; then exit 0; fi; " +
            "rm -rf $qDst || exit 11; " +
            "mkdir -p $qDst || exit 12; " +
            "cp -a $qSrc/. $qDst/ || exit 13; " +
            "${pruneCache}chmod -R u+rwX $qDst 2>/dev/null || true"

        val result = execShizukuCommand(script, timeoutMs = 120_000L)
        if (!result.isSuccess) {
            Log.w(TAG, "Shizuku 暂存外部目录失败: code=${result.exitCode} timedOut=${result.timedOut}")
            runCatching { destDir.deleteRecursively() }
            return false
        }
        return destDir.exists() && (destDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 放弃未完成的 `pm` 安装会话，避免残留临时状态。
     *
     * @param sessionId 会话 ID。
     */
    private suspend fun abandonInstallSession(sessionId: Int) {
        runCatching {
            execShizukuCommand("pm install-abandon $sessionId", timeoutMs = 10_000L)
        }
    }

    /**
     * 通过反射安全调用 `Shizuku.newProcess(String[], String[], String)`。
     *
     * @param cmd 进程命令行数组。
     * @return 远程 [Process] 实例；反射不可用时返回 `null`。
     */
    private fun invokeShizukuNewProcess(cmd: Array<String>): Process? {
        val method = cachedNewProcessMethod ?: runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.getOrNull()?.also { cachedNewProcessMethod = it }
            ?: return null

        return method.invoke(null, cmd, null, null) as? Process
    }

    companion object {
        private const val TAG = "CrateBackup.Shizuku"

        /** 进程退出状态轮询间隔（毫秒），保证协程取消能迅速中断等待。 */
        private const val PROCESS_POLL_INTERVAL_MS = 200L

        /**
         * 默认 Shizuku 权限申请请求码。
         */
        const val DEFAULT_PERMISSION_REQUEST_CODE = 7101

        private val SESSION_ID_REGEX = Regex("""\[(\d+)\]""")
        private val SAFE_FILENAME_REGEX = Regex("""[^A-Za-z0-9._-]""")

        @Volatile
        private var cachedNewProcessMethod: Method? = null

        /**
         * 从 `pm install-create` 标准输出中解析整型安装会话 ID。
         *
         * 例如 `"Success: created install session [123456]"` -> `123456`。
         *
         * @param stdout `pm install-create` 标准输出。
         * @return 会话 ID；无法解析时返回 `null`。
         */
        fun parseInstallSessionId(stdout: String): Int? {
            return SESSION_ID_REGEX.find(stdout)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }

        /**
         * 将 APK 文件名规范化为安全的 `pm install-write` 分片名称。
         *
         * @param rawName 原始文件名。
         * @param index 分片序号。
         * @return 规范化后的安全分片名（以 `.apk` 结尾）。
         */
        fun sanitizeSplitName(rawName: String, index: Int): String {
            val cleaned = SAFE_FILENAME_REGEX.replace(rawName, "_").trim('_')
            val base = cleaned.ifBlank { "split_$index.apk" }
            return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
        }
    }
}
