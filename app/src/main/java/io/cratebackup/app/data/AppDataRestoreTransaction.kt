package io.cratebackup.app.data

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/**
 * 为 CE、DE 和应用外部目录提供统一提交点。仓库独占期间执行，设备端日志只记录分区阶段及目录身份。
 * @property shell 使用全局挂载命名空间的 Root 命令执行器。
 * @property userId 已核对的 Android 用户号。
 * @property packageName 已与清单核对的应用包名。
 */
internal class AppDataRestoreTransaction(
    private val shell: RootShellHelper,
    private val userId: Int,
    private val packageName: String
) {
    /** 禁止停止和替换当前运行的备份应用。 */
    private val allowed = userId >= 0 && RootShellHelper.isValidPackageName(packageName) &&
        packageName != io.cratebackup.app.BuildConfig.APPLICATION_ID

    /**
     * 安装 APK 前收尾上次中断的事务。已提交的仅清理旧树，未提交的按逆序回滚。
     * @return 没有残留或成功收尾时为真，目录身份变化、权限异常或其他进程仍在运行时拒绝继续。
     */
    suspend fun recover(): Boolean = allowed && shell.execSu(
        script("recover"), timeoutMs = 300_000L
    ).isSuccess

    /**
     * 在 IO 协程准备同卷副本，再切换子项。提交前异常、超时或取消都尝试回滚。
     * @param sources 分区名到私有解包目录的映射，未包含的分区保持原状。
     * @param cancelCheck 可选取消信号，取消后撤销许可文件，让脚本在切换边界主动退出。
     * @return 仅提交后返回成功，回滚失败保留日志和旧树供下次恢复使用。
     */
    suspend fun execute(
        sources: Map<String, File>,
        cancelCheck: (() -> Boolean)?
    ): ShellCommandResult = withContext(Dispatchers.IO) {
        if (!allowed || sources.any { (kind, dir) ->
                kind !in setOf("ce", "de", "data", "obb", "media") ||
                    !dir.isDirectory || Files.isSymbolicLink(dir.toPath())
            }
        ) return@withContext failure("应用身份或恢复目录无效")
        if (sources.isEmpty()) return@withContext ShellCommandResult(0, "", "")
        val caller = currentCoroutineContext()
        val timeout = RootShellHelper.estimateRestoreTimeoutMs(sources.values.toList())
        if (cancelCheck?.invoke() == true) return@withContext failure("已取消还原")
        val lease = File.createTempFile("restore_", ".active", sources.values.first().parentFile)
        var committed = false
        var recovered = false
        val result: ShellCommandResult
        try {
            // 强杀 su 不一定终止正在执行的 mv 或 cp，撤销许可后等待脚本退出再回滚。
            val applied = withContext(NonCancellable) {
                shell.execSu(
                    command = script("apply", sources, lease),
                    timeoutMs = timeout,
                    cancelCheck = {
                        if (!caller.isActive || cancelCheck?.invoke() == true) lease.delete()
                        false
                    },
                    onStdoutLine = null
                )
            }
            caller.ensureActive()
            result = when {
                !lease.exists() || cancelCheck?.invoke() == true -> failure("已取消还原")
                applied.exitCode == 41 -> failure("恢复空间不足，请释放设备存储空间")
                applied.exitCode == 42 -> failure("应用未安装、用户未解锁或目录属主不匹配")
                applied.exitCode == 43 -> failure("无法设置应用数据权限或 SELinux 标签")
                !applied.isSuccess -> failure("应用数据切换失败，请检查 Root 权限和可用空间")
                else -> {
                    // 原子改名为提交点，清理中断后再次进入时只清理已提交事务的旧树。
                    val finish = withContext(NonCancellable) {
                        shell.execSu(script("commit"), timeoutMs = 300_000L)
                    }
                    committed = finish.isSuccess || finish.stdout.lineSequence().any { it == "@@COMMITTED" }
                    if (committed) ShellCommandResult(0, "", "") else failure("未能提交应用数据")
                }
            }
        } finally {
            lease.delete()
            if (!committed) recovered = withContext(NonCancellable) { recover() }
        }
        if (!committed && !recovered) failure("未能确认事务回滚，请勿启动目标应用，检查 Root 授权后重试还原")
        else result
    }

    /**
     * 仅返回脱敏的固定提示，不把系统错误和路径传到界面。
     * @param message 中文提示。
     * @return 失败结果。
     */
    private fun failure(message: String) = ShellCommandResult(-1, "", message)

    /**
     * 为旧版脚本构造接口保留同步调用方式。所有命令在同一个 Root Shell 内依次执行。
     * @param sources 由兼容接口映射的固定分区和源目录。
     * @return 成功提交或失败回滚的脚本，非法参数返回失败命令。
     */
    fun standalone(sources: Map<String, File>): String {
        if (!allowed || sources.keys.any { it !in setOf("ce", "de", "data", "obb", "media") }) return "exit 40"
        if (sources.isEmpty()) return "exit 0"
        return "(\n${script("apply", sources)}\n) && (\n${script("commit")}\n) || " +
            "{ (\n${script("recover")}\n); exit 40; }"
    }

    /**
     * 生成固定分区的事务命令。只移动应用根目录下的条目，保留根目录、系统缓存目录和库链接。
     * 各分区先保存旧树，再发布新树。回滚先移走新数据并删除发布标记，重复执行不会删除已还原的旧文件。
     * 事务日志通过同目录改名发布目录身份。若挂载暂不可见，则保留日志供下次恢复。
     * @param action 内部恢复、应用或提交阶段。
     * @param sources 私有解包目录，目标路径不从归档或日志解析。
     * @param lease 应用阶段的私有取消许可文件。
     * @return Android 系统 Shell 命令，遇到不确定状态立即停止。
     */
    private fun script(action: String, sources: Map<String, File> = emptyMap(), lease: File? = null): String {
        val pkg = RootShellHelper.quoteShellArg(packageName)
        val permit = RootShellHelper.quoteShellArg(lease?.absolutePath.orEmpty())
        val prepare = sources.entries.joinToString("\n") { (key, file) ->
            "prepare $key ${RootShellHelper.quoteShellArg(file.absolutePath)} || exit 40"
        }
        // 事务日志与进程锁位于系统掌管的 DE 父目录。缓存被回收时自动撤销切换许可。
        return """
            umask 077
            user=$userId
            pkg=$pkg
            lease=$permit
            action=$action
            base=/data/user_de/${'$'}user
            journal="${'$'}base/.cratebackup-${'$'}pkg.txn"
            lock="${'$'}journal.lock"
            [ -d "${'$'}base" ] && [ ! -L "${'$'}base" ] || exit 42
            if [ "${'$'}action" = recover ] && [ ! -e "${'$'}journal" ] && [ ! -L "${'$'}journal" ] && [ ! -L "${'$'}lock" ]; then exit 0; fi
            if [ -L "${'$'}lock" ]; then
                pid=${'$'}(readlink "${'$'}lock") || exit 40
                case "${'$'}pid" in ''|*[!0-9]*) exit 40;; esac
                kill -0 "${'$'}pid" 2>/dev/null && exit 40
                rm -- "${'$'}lock" || exit 40
            fi
            ln -s "${'$'}${'$'}" "${'$'}lock" || exit 40
            trap 'rm -f -- "${'$'}lock"' EXIT
            select_tree() {
                kind=${'$'}1
                case "${'$'}kind" in
                    ce) parent=/data/user/${'$'}user ;;
                    de) parent=${'$'}base ;;
                    data|obb|media) parent=/data/media/${'$'}user/Android/${'$'}kind ;;
                    *) exit 40 ;;
                esac
                dst="${'$'}parent/${'$'}pkg"
                slot="${'$'}parent/.cratebackup-${'$'}pkg.stage"
                mark="${'$'}journal/${'$'}kind"
                [ -d "${'$'}parent" ] && [ ! -L "${'$'}parent" ] && [ ! -L "${'$'}dst" ] && [ ! -L "${'$'}slot" ] || exit 42
            }
            identity() {
                stat -c '%d:%i:%u:%g' "${'$'}1"
            }
            # 将指定目录和 stat 格式生成的非空身份发布到日志标记。临时文件与标记同卷，失败后保留日志。
            record_identity() {
                recorded_identity=${'$'}(stat -c "${'$'}1" "${'$'}2") || exit 40
                [ -n "${'$'}recorded_identity" ] || exit 40
                printf '%s\n' "${'$'}recorded_identity" >"${'$'}3.tmp" && mv -- "${'$'}3.tmp" "${'$'}3" || exit 40
            }
            match_slot() {
                [ -d "${'$'}slot" ] && [ "${'$'}(identity "${'$'}slot")" = "${'$'}(cat "${'$'}mark.slot")" ] &&
                    [ "${'$'}(stat -c '%u:%a' "${'$'}slot")" = 0:700 ] || exit 40
            }
            match_target() {
                [ -d "${'$'}dst" ] && [ "${'$'}(identity "${'$'}dst")" = "${'$'}(cat "${'$'}mark.target")" ] || exit 42
            }
            active() {
                [ "${'$'}action" != apply ] || [ -z "${'$'}lease" ] || [ -f "${'$'}lease" ] || exit 44
            }
            move_entries() {
                from=${'$'}1
                to=${'$'}2
                [ -d "${'$'}from" ] && [ -d "${'$'}to" ] && [ ! -L "${'$'}from" ] && [ ! -L "${'$'}to" ] || exit 40
                [ "${'$'}(stat -c %d "${'$'}from")" = "${'$'}(stat -c %d "${'$'}to")" ] || exit 40
                ls -A "${'$'}from" >/dev/null || exit 40
                for entry in "${'$'}from"/* "${'$'}from"/.[!.]* "${'$'}from"/..?*; do
                    [ -e "${'$'}entry" ] || [ -L "${'$'}entry" ] || continue
                    active
                    name=${'$'}{entry##*/}
                    case "${'$'}kind:${'$'}name" in ce:lib|de:lib|ce:cache|de:cache|ce:code_cache|de:code_cache) continue;; esac
                    [ ! -e "${'$'}to/${'$'}name" ] && [ ! -L "${'$'}to/${'$'}name" ] || exit 40
                    mv -- "${'$'}entry" "${'$'}to/${'$'}name" || exit 40
                done
            }
            prepare() {
                active
                select_tree "${'$'}1"
                src=${'$'}2
                [ -d "${'$'}src" ] && [ ! -L "${'$'}src" ] && [ ! -e "${'$'}slot" ] || exit 40
                unsafe=${'$'}(find "${'$'}src" ! -type f ! -type d -print) || exit 40
                [ -z "${'$'}unsafe" ] || exit 40
                required=${'$'}(du -sk "${'$'}src" | awk 'NR==1 {print ${'$'}1}')
                free=${'$'}(df -k "${'$'}parent" | awk 'END {print ${'$'}4}')
                [ -n "${'$'}required" ] && [ -n "${'$'}free" ] && [ "${'$'}free" -gt "${'$'}((required + 16384))" ] || exit 41
                # 在创建固定暂存路径前记录父目录身份，恢复时可区分原目录和挂载后露出的占位目录。
                record_identity '%d:%i' "${'$'}parent" "${'$'}mark.preparing"
                mkdir -m 700 "${'$'}slot" && chmod 700 "${'$'}slot" || exit 40
                record_identity '%d:%i:%u:%g' "${'$'}slot" "${'$'}mark.slot"
                match_slot
                mkdir "${'$'}slot/new" "${'$'}slot/old" "${'$'}slot/discard" || exit 40
                if [ ! -d "${'$'}dst" ]; then
                    case "${'$'}kind" in ce|de) exit 42;; esac
                    gid=${'$'}(stat -c %g "${'$'}parent") || exit 42
                    # 目标目录尚未存在时先记录创建意图，避免 mkdir 后进程退出留下孤立目录。
                    touch "${'$'}mark.created" || exit 40
                    mkdir -m 700 "${'$'}dst" || exit 42
                    record_identity '%d:%i' "${'$'}dst" "${'$'}mark.created_id"
                    chown "${'$'}appuid:${'$'}gid" "${'$'}dst" && chmod 2770 "${'$'}dst" && restorecon -F "${'$'}dst" || exit 43
                fi
                record_identity '%d:%i:%u:%g' "${'$'}dst" "${'$'}mark.target"
                owner=${'$'}(stat -c '%u:%g' "${'$'}dst") || exit 42
                label=${'$'}(ls -Zd "${'$'}dst" | awk '{print ${'$'}1}')
                case "${'$'}label" in u:object_r:*:s0*) ;; *) exit 43;; esac
                case "${'$'}kind" in
                    ce|de) [ "${'$'}{owner%:*}" = "${'$'}appuid" ] || exit 42; mode='u+rwX,go-rwx' ;;
                    *) [ "${'$'}{owner%:*}" != 0 ] || exit 42; mode='ug+rwX,o-rwx' ;;
                esac
                cp -R -- "${'$'}src/." "${'$'}slot/new/" || exit 40
                active
                case "${'$'}kind" in ce|de) rm -rf -- "${'$'}slot/new/lib" "${'$'}slot/new/cache" "${'$'}slot/new/code_cache" || exit 40;; esac
                [ -n "${'$'}(ls -A "${'$'}slot/new")" ] || exit 40
                chown -R "${'$'}owner" "${'$'}slot/new" && chmod -R "${'$'}mode" "${'$'}slot/new" || exit 43
                chcon -R "${'$'}label" "${'$'}slot/new" || exit 43
            }
            settle() {
                [ -d "${'$'}journal" ] && [ ! -L "${'$'}journal" ] && [ "${'$'}(stat -c '%u:%a' "${'$'}journal")" = 0:700 ] || exit 40
                if [ -f "${'$'}journal/pending" ]; then
                    am force-stop --user "${'$'}user" "${'$'}pkg" || exit 42
                    for key in media obb data de ce; do
                        [ -f "${'$'}journal/${'$'}key.moving" ] || continue
                        select_tree "${'$'}key"
                        match_slot
                        match_target
                        if [ -f "${'$'}mark.publishing" ]; then
                            move_entries "${'$'}dst" "${'$'}slot/discard"
                            rm -- "${'$'}mark.publishing" || exit 40
                        fi
                        move_entries "${'$'}slot/old" "${'$'}dst"
                        rm -- "${'$'}mark.moving" || exit 40
                    done
                    rm -- "${'$'}journal/pending" || exit 40
                fi
                for key in media obb data de ce; do
                    [ -f "${'$'}journal/${'$'}key.slot" ] || [ -f "${'$'}journal/${'$'}key.preparing" ] || continue
                    select_tree "${'$'}key"
                    # 暂不可见或已替换的父目录也可能在之后重新挂载。遇到这类状态须保留事务日志。
                    if [ -s "${'$'}mark.preparing" ]; then
                        [ "${'$'}(stat -c '%d:%i' "${'$'}parent")" = "${'$'}(cat "${'$'}mark.preparing")" ] || exit 42
                    fi
                    if [ -f "${'$'}mark.preparing" ] && [ ! -s "${'$'}mark.slot" ]; then
                        # 暂存身份写入完成前尚未搬移数据。仅回收 root 创建的空目录，兼容旧版空身份文件。
                        if [ -e "${'$'}slot" ]; then
                            [ -d "${'$'}slot" ] && [ ! -L "${'$'}slot" ] || exit 40
                            [ "${'$'}(stat -c '%u:%a' "${'$'}slot")" = 0:700 ] || exit 40
                            rmdir "${'$'}slot" || exit 40
                        fi
                        rm -f -- "${'$'}mark.slot" "${'$'}mark.preparing" || exit 40
                        continue
                    fi
                    [ -s "${'$'}mark.slot" ] || exit 40
                    if [ ! -f "${'$'}journal/committed" ] && [ -f "${'$'}mark.created" ] && [ -d "${'$'}dst" ]; then
                        if [ -s "${'$'}mark.target" ]; then
                            match_target
                        elif [ -s "${'$'}mark.created_id" ]; then
                            [ "${'$'}(stat -c '%d:%i' "${'$'}dst")" = "${'$'}(cat "${'$'}mark.created_id")" ] || exit 42
                        else
                            # 尚无 inode 记录时目录还未交给目标应用，只允许删除 root 独占的空目录。
                            [ "${'$'}(stat -c '%u:%a' "${'$'}dst")" = 0:700 ] || exit 42
                        fi
                        rmdir "${'$'}dst" || exit 40
                    fi
                    if [ -e "${'$'}slot" ]; then
                        match_slot
                        rm -rf -- "${'$'}slot" || exit 40
                    fi
                    # 先移除准备标记，清理中断后仍可使用暂存身份收尾。
                    rm -f -- "${'$'}mark.preparing" "${'$'}mark.slot" || exit 40
                done
                rm -rf -- "${'$'}journal" || exit 40
            }
            case "${'$'}action" in
                recover)
                    if [ -e "${'$'}journal" ] || [ -L "${'$'}journal" ]; then settle; fi
                    exit 0 ;;
                commit)
                    [ -f "${'$'}journal/ready" ] && [ ! -L "${'$'}journal" ] || exit 40
                    mv -- "${'$'}journal/pending" "${'$'}journal/committed" || exit 40
                    echo '@@COMMITTED'
                    settle
                    exit 0 ;;
                apply) ;;
                *) exit 40 ;;
            esac
            if [ -e "${'$'}journal" ] || [ -L "${'$'}journal" ]; then action=recover; settle; action=apply; fi
            appuid=${'$'}(pm list packages -U --user "${'$'}user" "${'$'}pkg" | awk -v p="package:${'$'}pkg" '${'$'}1==p {sub(/^uid:/,"",${'$'}2); print ${'$'}2}')
            case "${'$'}appuid" in ''|*[!0-9]*|0) exit 42;; esac
            am force-stop --user "${'$'}user" "${'$'}pkg" || exit 42
            mkdir -m 700 "${'$'}journal" && chmod 700 "${'$'}journal" && touch "${'$'}journal/pending" || exit 40
            $prepare
            for key in ce de data obb media; do
                [ -f "${'$'}journal/${'$'}key.slot" ] || continue
                select_tree "${'$'}key"
                match_slot
                match_target
                touch "${'$'}mark.moving" || exit 40
                move_entries "${'$'}dst" "${'$'}slot/old"
            done
            for key in ce de data obb media; do
                [ -f "${'$'}journal/${'$'}key.moving" ] || continue
                select_tree "${'$'}key"
                match_slot
                match_target
                touch "${'$'}mark.publishing" || exit 40
                move_entries "${'$'}slot/new" "${'$'}dst"
            done
            active
            touch "${'$'}journal/ready" || exit 40
        """.trimIndent()
    }
}
