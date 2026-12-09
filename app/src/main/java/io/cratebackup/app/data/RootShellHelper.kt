package io.cratebackup.app.data

import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Root Shell 命令执行结果。
 *
 * @property exitCode 进程退出码；超时或启动失败时为负数。
 * @property stdout 标准输出（UTF-8 解码）。
 * @property stderr 标准错误输出（UTF-8 解码）。
 * @property timedOut 是否因超时被强制终止。
 */
data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
) {
    /**
     * 命令是否正常退出（未超时且退出码为 0）。
     */
    val isSuccess: Boolean
        get() = !timedOut && exitCode == 0
}

/**
 * 外部存储子目录的暂存结果标记。
 *
 * @property hasData 是否成功暂存 `Android/data/<pkg>`。
 * @property hasObb 是否成功暂存 `Android/obb/<pkg>`。
 * @property hasMedia 是否成功暂存 `Android/media/<pkg>`。
 */
data class ExternalStageResult(
    val hasData: Boolean = false,
    val hasObb: Boolean = false,
    val hasMedia: Boolean = false
) {
    /**
     * 是否至少成功暂存了任意一个外部目录。
     */
    val hasAny: Boolean
        get() = hasData || hasObb || hasMedia
}

/**
 * Root 权限检测与多用户/系统应用特权操作助手。
 *
 * 负责通过 `su` 执行带超时保护的特权操作：
 * - 检测当前设备是否具备 `uid=0` 权限，并枚举所有 Android 用户空间（主空间、MIUI/HyperOS 999 分身、工作空间 10 等）；
 * - 备份前执行 `am force-stop --user <uid> <pkg>` 落盘 SQLite WAL/SHM 与 `shared_prefs`；
 * - 分别暂存 CE（`/data/user/<uid>/<pkg>`）、DE（`/data/user_de/<uid>/<pkg>`）与外部 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`；
 * - 采集已授予运行时权限与（仅限明文 XML 的）SSAID，绝不触碰或破坏 Android 12+ ABX 二进制 XML；
 * - 还原时按目标 `<uid>` 安装 Base+Split APK、恢复 CE/DE/外部数据、按 `stat -c '%u:%g'` 修复属主与 SELinux 上下文并重新授予权限。
 */
open class RootShellHelper {

    /**
     * 检测当前设备是否具备可用的 Root（`su`）权限。
     *
     * @param timeoutMs 超时毫秒数，默认 4000ms。
     * @return 当 `su -c id` 返回成功且输出包含 `uid=0` 时返回 `true`。
     */
    open suspend fun isRootAvailable(timeoutMs: Long = 4_000L): Boolean {
        val result = execSu("id", timeoutMs)
        return result.isSuccess && result.stdout.contains("uid=0")
    }

    /**
     * 枚举设备上所有活跃的 Android 用户空间（例如主空间 0、MIUI/HyperOS 分身 999、工作资料 10 等）。
     *
     * @return `(userId, 中文空间标签)` 列表，至少包含 `(0, "主空间")`。
     */
    open suspend fun listAndroidUsers(): List<Pair<Int, String>> {
        val result = execSu("pm list users", timeoutMs = 10_000L)
        if (!result.isSuccess || result.stdout.isBlank()) {
            return listOf(0 to "主空间")
        }
        return parsePmListUsers(result.stdout)
    }

    /**
     * 查询指定用户空间下已安装的全部应用包名集合。
     *
     * @param userId 目标 Android 用户 ID。
     * @return 该用户空间下的合法包名集合。
     */
    open suspend fun listPackagesForUser(userId: Int): Set<String> {
        if (userId < 0) return emptySet()
        val result = execSu("pm list packages --user $userId", timeoutMs = 15_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return emptySet()
        return parsePmListPackages(result.stdout)
    }

    /**
     * 备份前强制停止指定用户空间下的目标应用，确保 SQLite WAL/SHM 与 `shared_prefs` 完整刷盘。
     *
     * @param userId 目标用户 ID。
     * @param packageName 应用包名。
     * @return 命令执行结果。
     */
    open suspend fun forceStopPackage(userId: Int, packageName: String): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName)) {
            return ShellCommandResult(-1, "", "非法用户或包名参数")
        }
        val qPkg = quoteShellArg(packageName)
        return execSu("am force-stop --user $userId $qPkg", timeoutMs = 15_000L)
    }

    /**
     * 暂存目标应用在指定用户空间下的 Credential Encrypted (CE) 私有数据目录 `/data/user/<uid>/<pkg>`。
     *
     * 自动排除 `cache`、`code_cache`、`lib`、`no_backup` 等无需归档或可重建目录，并交还当前进程可读权限。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingDestDir 暂存输出目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 成功暂存且目录非空时返回 `true`。
     */
    open suspend fun stagePrivateDataCe(
        userId: Int,
        packageName: String,
        stagingDestDir: File,
        callerUid: Int
    ): Boolean {
        if (userId < 0 || !isValidPackageName(packageName)) return false
        val srcPath = "/data/user/$userId/$packageName"
        val script = buildStagePrivateDataCeScript(srcPath, stagingDestDir.absolutePath, callerUid)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && stagingDestDir.exists() && (stagingDestDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 暂存目标应用在指定用户空间下的 Device Encrypted (DE) 私有数据目录 `/data/user_de/<uid>/<pkg>`。
     *
     * 自动排除 `cache` 与 `code_cache` 子目录。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingDestDir DE 暂存输出目录。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 成功暂存且目录非空时返回 `true`。
     */
    open suspend fun stagePrivateDataDe(
        userId: Int,
        packageName: String,
        stagingDestDir: File,
        callerUid: Int
    ): Boolean {
        if (userId < 0 || !isValidPackageName(packageName)) return false
        val srcPath = "/data/user_de/$userId/$packageName"
        val script = buildStagePrivateDataDeScript(srcPath, stagingDestDir.absolutePath, callerUid)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && stagingDestDir.exists() && (stagingDestDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 暂存目标应用在 `/data/media/<uid>/Android/{data,obb,media}/<pkg>` 下的全部可读外部目录。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param stagingRootDir 外部数据暂存根目录（将在内部创建 `external_data`、`external_obb`、`external_media`）。
     * @param callerUid 当前 CrateBackup 进程的 UID。
     * @return 指示三类外部目录各自暂存状态的 [ExternalStageResult]。
     */
    open suspend fun stageExternalMediaDirs(
        userId: Int,
        packageName: String,
        stagingRootDir: File,
        callerUid: Int
    ): ExternalStageResult {
        if (userId < 0 || !isValidPackageName(packageName)) return ExternalStageResult()
        val dataDest = File(stagingRootDir, "external_data")
        val obbDest = File(stagingRootDir, "external_obb")
        val mediaDest = File(stagingRootDir, "external_media")

        val hasData = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/data/$packageName",
            destDir = dataDest,
            callerUid = callerUid,
            excludeCache = true
        )
        val hasObb = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/obb/$packageName",
            destDir = obbDest,
            callerUid = callerUid,
            excludeCache = false
        )
        val hasMedia = stageSingleExternalDir(
            srcPath = "/data/media/$userId/Android/media/$packageName",
            destDir = mediaDest,
            callerUid = callerUid,
            excludeCache = false
        )
        return ExternalStageResult(hasData = hasData, hasObb = hasObb, hasMedia = hasMedia)
    }

    /**
     * 通过 `dumpsys package <pkg>` 提取目标应用在指定用户空间中已授予的运行时权限列表。
     *
     * @param userId 目标用户 ID。
     * @param packageName 应用包名。
     * @return 已授予的权限名列表（例如 `android.permission.CAMERA`）。
     */
    open suspend fun queryGrantedRuntimePermissions(
        userId: Int,
        packageName: String
    ): List<String> {
        if (userId < 0 || !isValidPackageName(packageName)) return emptyList()
        val qPkg = quoteShellArg(packageName)
        val result = execSu("dumpsys package $qPkg", timeoutMs = 15_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return emptyList()
        return parseGrantedRuntimePermissions(result.stdout, userId)
    }

    /**
     * 安全尝试读取目标应用的明文 SSAID（仅当 `settings_ssaid.xml` 为明文 XML 时解析）。
     *
     * 在 Android 12+ 设备上 `settings_ssaid.xml` 通常为 ABX 二进制格式（以 `ABX\0` 开头），
     * 本方法严格检测文件头，若非明文 XML 则直接返回 `null`，绝不尝试解析或改写二进制 XML。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @return 可读明文 SSAID 字符串；不可读或为 ABX 二进制格式时返回 `null`。
     */
    open suspend fun readPlaintextSsaidOrNull(
        userId: Int,
        packageName: String
    ): String? {
        if (userId < 0 || !isValidPackageName(packageName)) return null
        val qPath = quoteShellArg("/data/system/users/$userId/settings_ssaid.xml")
        val script = "if [ -f $qPath ]; then head -c 4 $qPath | grep -q '<?xm' && cat $qPath; fi"
        val result = execSu(script, timeoutMs = 8_000L)
        if (!result.isSuccess || result.stdout.isBlank()) return null
        return parsePlaintextSsaid(result.stdout, packageName)
    }

    /**
     * 通过 Root 权限向指定用户空间静默安装单个或一组 Split APK。
     *
     * @param userId 目标安装用户 ID。
     * @param apkFiles 待安装的 APK 文件列表。
     * @return 命令执行结果。
     */
    open suspend fun installApksAsRoot(
        userId: Int,
        apkFiles: List<File>
    ): ShellCommandResult {
        if (userId < 0 || apkFiles.isEmpty()) {
            return ShellCommandResult(exitCode = -1, stdout = "", stderr = "未找到可安装的 APK 文件或用户 ID 无效")
        }
        val script = buildInstallApksScript(userId, apkFiles)
        return execSu(script, timeoutMs = 180_000L)
    }

    /**
     * 通过 Root 权限将解包出的 CE/DE 私有数据恢复到 `/data/user/<uid>/<pkg>` 与 `/data/user_de/<uid>/<pkg>`，
     * 并使用真实 `stat -c '%u:%g'` 修复两者属主及 SELinux 上下文（`restorecon -RF`）。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param unpackedCeDir 解包后的 CE 数据目录（`data_ce/` 或旧版 `data/`），可为 `null`。
     * @param unpackedDeDir 解包后的 DE 数据目录（`data_de/`），可为 `null`。
     * @return 命令执行结果。
     */
    open suspend fun restorePrivateDataCeAndDe(
        userId: Int,
        packageName: String,
        unpackedCeDir: File?,
        unpackedDeDir: File?
    ): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName)) {
            return ShellCommandResult(exitCode = -1, stdout = "", stderr = "非法用户或应用包名")
        }
        val ceExists = unpackedCeDir?.exists() == true
        val deExists = unpackedDeDir?.exists() == true
        if (!ceExists && !deExists) {
            return ShellCommandResult(exitCode = 0, stdout = "无 CE/DE 私有数据需要恢复", stderr = "")
        }
        val script = buildRestorePrivateDataScript(
            userId = userId,
            packageName = packageName,
            unpackedCeDirPath = unpackedCeDir?.takeIf { ceExists }?.absolutePath,
            unpackedDeDirPath = unpackedDeDir?.takeIf { deExists }?.absolutePath
        )
        return execSu(script, timeoutMs = 120_000L)
    }

    /**
     * 通过 Root 权限将解包出的外部数据目录恢复到 `/data/media/<uid>/Android/{data,obb,media}/<pkg>`。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param unpackedRootDir 解包根目录。
     * @return 命令执行结果。
     */
    open suspend fun restoreExternalMediaDirs(
        userId: Int,
        packageName: String,
        unpackedRootDir: File
    ): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName)) {
            return ShellCommandResult(exitCode = -1, stdout = "", stderr = "非法用户或应用包名")
        }
        val pairs = listOf(
            File(unpackedRootDir, "external_data") to "/data/media/$userId/Android/data/$packageName",
            File(unpackedRootDir, "external_obb") to "/data/media/$userId/Android/obb/$packageName",
            File(unpackedRootDir, "external_media") to "/data/media/$userId/Android/media/$packageName"
        ).filter { (src, _) -> src.exists() && src.isDirectory }

        if (pairs.isEmpty()) {
            return ShellCommandResult(exitCode = 0, stdout = "无外部数据需要恢复", stderr = "")
        }

        val script = pairs.joinToString(" && ") { (src, dst) ->
            val qSrc = quoteShellArg(src.absolutePath)
            val qDst = quoteShellArg(dst)
            "mkdir -p $qDst && cp -a $qSrc/. $qDst/"
        }
        return execSu(script, timeoutMs = 120_000L)
    }

    /**
     * 在还原完成后为目标用户空间重新授予归档清单中记录的运行时权限。
     *
     * 单条权限授予失败不会中断整体流程（部分系统版本可能已移除旧权限）。
     *
     * @param userId 目标用户 ID。
     * @param packageName 目标应用包名。
     * @param permissions 需要重新授予的权限列表。
     * @return 命令执行结果。
     */
    open suspend fun regrantRuntimePermissions(
        userId: Int,
        packageName: String,
        permissions: List<String>
    ): ShellCommandResult {
        if (userId < 0 || !isValidPackageName(packageName) || permissions.isEmpty()) {
            return ShellCommandResult(exitCode = 0, stdout = "", stderr = "")
        }
        val validPerms = permissions.filter { PERMISSION_REGEX.matches(it) }
        if (validPerms.isEmpty()) {
            return ShellCommandResult(exitCode = 0, stdout = "", stderr = "")
        }
        val qPkg = quoteShellArg(packageName)
        val script = validPerms.joinToString(" ; ") { perm ->
            "pm grant --user $userId $qPkg ${quoteShellArg(perm)} 2>/dev/null || true"
        }
        return execSu(script, timeoutMs = 30_000L)
    }

    /**
     * 暂存单个外部存储子目录的内部辅助方法。
     *
     * @param srcPath 源外部目录路径。
     * @param destDir 暂存目标目录。
     * @param callerUid 调用方应用 UID。
     * @param excludeCache 是否排除 `cache` 目录。
     * @return 暂存成功且非空时返回 `true`。
     */
    private suspend fun stageSingleExternalDir(
        srcPath: String,
        destDir: File,
        callerUid: Int,
        excludeCache: Boolean
    ): Boolean {
        val script = buildStageExternalDirScript(srcPath, destDir.absolutePath, callerUid, excludeCache)
        val result = execSu(script, timeoutMs = 120_000L)
        return result.isSuccess && destDir.exists() && (destDir.listFiles()?.isNotEmpty() == true)
    }

    /**
     * 在 `Dispatchers.IO` 线程池中执行单条 `su -c <command>` 命令，并带超时强制回收。
     *
     * @param command 需要在 root shell 中执行的命令脚本。
     * @param timeoutMs 最大等待时间（毫秒）。
     * @return 执行结果，包括退出码、UTF-8 输出与超时状态。
     */
    open suspend fun execSu(command: String, timeoutMs: Long = 30_000L): ShellCommandResult =
        withContext(Dispatchers.IO) {
            var process: Process? = null
            try {
                process = ProcessBuilder("su", "-c", command).start()
                val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    process.destroyForcibly()
                    return@withContext ShellCommandResult(
                        exitCode = -2,
                        stdout = "",
                        stderr = "Root 命令执行超时 (${timeoutMs}ms)",
                        timedOut = true
                    )
                }
                val stdout = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val stderr = process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                ShellCommandResult(
                    exitCode = process.exitValue(),
                    stdout = stdout.trim(),
                    stderr = stderr.trim(),
                    timedOut = false
                )
            } catch (t: Throwable) {
                process?.destroyForcibly()
                ShellCommandResult(
                    exitCode = -1,
                    stdout = "",
                    stderr = t.message ?: t.javaClass.simpleName,
                    timedOut = false
                )
            }
        }

    companion object {
        private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$")
        private val PERMISSION_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
        private val USER_INFO_REGEX = Regex("""UserInfo\{(\d+):([^:]*):([0-9a-fA-F]+)\}""")
        private val SETTING_TAG_REGEX = Regex("""<setting\b[^>]*>""")
        private val ATTR_PACKAGE_REGEX = Regex("""\bpackage="([^"]+)"""")
        private val ATTR_VALUE_REGEX = Regex("""\bvalue="([^"]+)"""")

        /**
         * 校验包名是否符合 Android 合法包名格式，防止命令注入风险。
         *
         * @param packageName 待校验的包名字符串。
         * @return 合法返回 `true`，否则返回 `false`。
         */
        fun isValidPackageName(packageName: String): Boolean {
            return PACKAGE_NAME_REGEX.matches(packageName)
        }

        /**
         * 使用 POSIX 单引号安全转义 Shell 参数，杜绝空格、元字符或路径注入问题。
         *
         * @param raw 原始路径或参数文本。
         * @return 安全包裹后的单引号参数。
         */
        fun quoteShellArg(raw: String): String {
            return "'" + raw.replace("'", "'\"'\"'") + "'"
        }

        /**
         * 解析 `pm list users` 输出为 `(userId, 中文空间标签)` 列表。
         *
         * 识别常见厂商分身方案：User 0 为 `"主空间"`，MIUI/HyperOS 999 / XSpace / Dual / Clone 为 `"分身 #<id>"`，
         * Work Profile（名称含 Work / 工作 或 flags 含 `0x20` 管理配置位）为 `"工作空间 #<id>"`。
         *
         * @param stdout `pm list users` 的标准输出文本。
         * @return 去重并按 `userId` 升序排列的用户空间列表，至少包含 `(0, "主空间")`。
         */
        fun parsePmListUsers(stdout: String): List<Pair<Int, String>> {
            val users = LinkedHashMap<Int, String>()
            users[0] = "主空间"
            USER_INFO_REGEX.findAll(stdout).forEach { match ->
                val uid = match.groupValues[1].toIntOrNull() ?: return@forEach
                val rawName = match.groupValues[2].trim()
                val flagsHex = match.groupValues[3]
                val flags = flagsHex.toLongOrNull(16) ?: 0L
                val label = formatUserLabel(uid, rawName, flags)
                users[uid] = label
            }
            return users.entries
                .sortedBy { it.key }
                .map { it.key to it.value }
        }

        /**
         * 将 Android 用户 ID、原始名称及标志位格式化为简洁的中文空间标签。
         *
         * @param userId Android 用户 ID。
         * @param rawName `UserInfo` 中的名称字段。
         * @param flags `UserInfo` 中的十六进制标志位。
         * @return 面向用户的中文空间名称。
         */
        fun formatUserLabel(userId: Int, rawName: String, flags: Long): String {
            if (userId == 0) return "主空间"
            val lower = rawName.lowercase()
            val isManagedProfile = (flags and 0x20L) != 0L ||
                lower.contains("work") ||
                rawName.contains("工作")
            val isExplicitClone = userId == 999 ||
                lower.contains("xspace") ||
                lower.contains("dual") ||
                lower.contains("clone") ||
                lower.contains("parallel") ||
                rawName.contains("分身") ||
                rawName.contains("双开")
            return when {
                isExplicitClone -> "分身 #$userId"
                isManagedProfile -> "工作空间 #$userId"
                else -> "分身 #$userId"
            }
        }

        /**
         * 解析 `pm list packages --user <uid>` 的输出为合法包名集合。
         *
         * @param stdout 命令标准输出。
         * @return 合法应用包名集合。
         */
        fun parsePmListPackages(stdout: String): Set<String> {
            val result = LinkedHashSet<String>()
            stdout.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("package:")) {
                    val pkg = trimmed.removePrefix("package:").trim()
                    if (isValidPackageName(pkg)) {
                        result.add(pkg)
                    }
                }
            }
            return result
        }

        /**
         * 从 `dumpsys package <pkg>` 输出中提取指定用户空间已授予的运行时权限列表。
         *
         * @param dumpsysOutput `dumpsys package` 输出全文。
         * @param userId 目标用户 ID。
         * @return 去重后的已授权运行时权限列表。
         */
        fun parseGrantedRuntimePermissions(dumpsysOutput: String, userId: Int): List<String> {
            val granted = LinkedHashSet<String>()
            var inTargetUserBlock = false
            var inRuntimePermsBlock = false
            val userHeader = "User $userId:"

            for (rawLine in dumpsysOutput.lineSequence()) {
                val trimmed = rawLine.trim()
                if (trimmed.startsWith("User ") && trimmed.contains(":")) {
                    inTargetUserBlock = trimmed.startsWith(userHeader)
                    inRuntimePermsBlock = false
                    continue
                }
                if (!inTargetUserBlock) continue

                if (trimmed == "runtime permissions:") {
                    inRuntimePermsBlock = true
                    continue
                }
                if (inRuntimePermsBlock) {
                    if (trimmed.isEmpty() || (!trimmed.contains("granted=") && trimmed.endsWith(":"))) {
                        inRuntimePermsBlock = false
                        continue
                    }
                    val colonIdx = trimmed.indexOf(':')
                    if (colonIdx > 0 && trimmed.contains("granted=true")) {
                        val perm = trimmed.substring(0, colonIdx).trim()
                        if (PERMISSION_REGEX.matches(perm)) {
                            granted.add(perm)
                        }
                    }
                }
            }
            return granted.toList()
        }

        /**
         * 从明文 XML 格式的 `settings_ssaid.xml` 中提取目标包名的 SSAID。
         *
         * 若内容不以 `<?xml` 开头（例如 Android 12+ 的 ABX 二进制格式），直接返回 `null`。
         *
         * @param xmlContent 文件文本内容。
         * @param packageName 目标应用包名。
         * @return 匹配到的 SSAID 值或 `null`。
         */
        fun parsePlaintextSsaid(xmlContent: String, packageName: String): String? {
            val trimmed = xmlContent.trimStart()
            if (!trimmed.startsWith("<?xml")) return null
            for (tagMatch in SETTING_TAG_REGEX.findAll(trimmed)) {
                val tag = tagMatch.value
                val pkg = ATTR_PACKAGE_REGEX.find(tag)?.groupValues?.getOrNull(1) ?: continue
                if (pkg == packageName) {
                    return ATTR_VALUE_REGEX.find(tag)?.groupValues?.getOrNull(1)
                        ?.takeIf { it.isNotBlank() }
                }
            }
            return null
        }

        /**
         * 构造暂存 CE 私有目录 `/data/user/<uid>/<pkg>` 的 Shell 脚本（排除 `cache`、`code_cache`、`lib`、`no_backup`）。
         *
         * @param srcPath 源 CE 路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStagePrivateDataCeScript(srcPath: String, destPath: String, callerUid: Int): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("cp -a $qSrc/. $qDest/ && ")
                append("rm -rf $qDest/cache $qDest/code_cache $qDest/lib $qDest/no_backup && ")
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest; ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造暂存 DE 私有目录 `/data/user_de/<uid>/<pkg>` 的 Shell 脚本（排除 `cache`、`code_cache`）。
         *
         * @param srcPath 源 DE 路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStagePrivateDataDeScript(srcPath: String, destPath: String, callerUid: Int): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("cp -a $qSrc/. $qDest/ && ")
                append("rm -rf $qDest/cache $qDest/code_cache && ")
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest; ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造暂存外部目录 `/data/media/<uid>/Android/{data,obb,media}/<pkg>` 的 Shell 脚本。
         *
         * @param srcPath 源外部目录路径。
         * @param destPath 暂存目标目录路径。
         * @param callerUid 调用方应用 UID。
         * @param excludeCache 是否排除 `cache` 目录。
         * @return 完整的安全 Shell 脚本。
         */
        fun buildStageExternalDirScript(
            srcPath: String,
            destPath: String,
            callerUid: Int,
            excludeCache: Boolean
        ): String {
            val qSrc = quoteShellArg(srcPath)
            val qDest = quoteShellArg(destPath)
            return buildString {
                append("if [ -d $qSrc ]; then ")
                append("mkdir -p $qDest && ")
                append("cp -a $qSrc/. $qDest/ && ")
                if (excludeCache) {
                    append("rm -rf $qDest/cache && ")
                }
                append("chown -R $callerUid:$callerUid $qDest && ")
                append("chmod -R u+rwX $qDest; ")
                append("else exit 1; fi")
            }
        }

        /**
         * 构造向指定用户空间静默安装单个或多个 Split APK 的 Shell 脚本。
         *
         * @param userId 目标用户 ID。
         * @param apkFiles APK 文件列表。
         * @return 安装命令脚本。
         */
        fun buildInstallApksScript(userId: Int, apkFiles: List<File>): String {
            if (apkFiles.size == 1) {
                val apk = quoteShellArg(apkFiles.first().absolutePath)
                return "pm install --user $userId -r -g $apk"
            }
            val totalSize = apkFiles.sumOf { it.length().coerceAtLeast(1L) }
            return buildString {
                append("SESSION=\$(pm install-create --user $userId -r -g -S $totalSize | grep -oE '[0-9]+' | head -n 1) && ")
                append("if [ -z \"\$SESSION\" ]; then exit 1; fi && ")
                apkFiles.forEachIndexed { idx, file ->
                    val qFile = quoteShellArg(file.absolutePath)
                    val size = file.length().coerceAtLeast(1L)
                    val entryName = quoteShellArg("split_$idx.apk")
                    append("pm install-write -S $size \"\$SESSION\" $entryName $qFile && ")
                }
                append("pm install-commit \"\$SESSION\"")
            }
        }

        /**
         * 构造恢复指定用户空间 CE 与 DE 私有数据并修复真实 `uid:gid` 属主与 SELinux 上下文的 Shell 脚本。
         *
         * @param userId 目标用户 ID。
         * @param packageName 目标应用包名。
         * @param unpackedCeDirPath 解包后的 CE 数据目录路径（可为 `null`）。
         * @param unpackedDeDirPath 解包后的 DE 数据目录路径（可为 `null`）。
         * @return 完整恢复脚本。
         */
        fun buildRestorePrivateDataScript(
            userId: Int,
            packageName: String,
            unpackedCeDirPath: String?,
            unpackedDeDirPath: String?
        ): String {
            val qPkg = quoteShellArg(packageName)
            val qCeDir = quoteShellArg("/data/user/$userId/$packageName")
            val qDeDir = quoteShellArg("/data/user_de/$userId/$packageName")
            return buildString {
                append("am force-stop --user $userId $qPkg ; ")
                append("APP_UID_GID=\$(stat -c '%u:%g' $qCeDir 2>/dev/null) && ")
                append("if [ -z \"\$APP_UID_GID\" ]; then exit 1; fi")
                if (!unpackedCeDirPath.isNullOrBlank()) {
                    val qCeSrc = quoteShellArg(unpackedCeDirPath)
                    append(" && cp -a $qCeSrc/. $qCeDir/")
                    append(" && chown -R \"\$APP_UID_GID\" $qCeDir")
                    append(" && (restorecon -RF $qCeDir 2>/dev/null || true)")
                }
                if (!unpackedDeDirPath.isNullOrBlank()) {
                    val qDeSrc = quoteShellArg(unpackedDeDirPath)
                    append(" && mkdir -p $qDeDir")
                    append(" && cp -a $qDeSrc/. $qDeDir/")
                    append(" && chown -R \"\$APP_UID_GID\" $qDeDir")
                    append(" && (restorecon -RF $qDeDir 2>/dev/null || true)")
                }
            }
        }
    }
}
