package io.cratebackup.app.note

import android.database.sqlite.SQLiteException
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.RootShellHelper.Companion.quoteShellArg
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 协调 Root 快照、SQLite 转换和目标应用内的原子主库交换。 */
internal object CrossBrandNoteRestore {
    /** 进程内串行化笔记恢复，确保两个归档使用不同时间点的真机快照。 */
    private val migrationLock = Mutex()

    /** SQLite 主库与可能参与事务恢复的日志文件后缀。 */
    private val sidecars = listOf("", "-wal", "-shm", "-journal")

    /**
     * 在归档根目录定位源库，兼容当前与旧备份的 CE 目录布局。
     * @param directory 已由原生归档引擎解包的目录。
     * @param vendor 通过归档清单包名识别出的厂商。
     * @return 普通文件形式的数据库，或空。
     */
    fun sourceDatabase(directory: File, vendor: NoteVendor): File? {
        val root = directory.canonicalFile
        return listOf("data_ce", "data").firstNotNullOfOrNull { relative ->
            val db = File(root, "$relative/databases/${vendor.databaseName}")
            if (!db.isFile || db.canonicalFile != db) return@firstNotNullOfOrNull null
            // 拒绝符号链接形式存在的 SQLite 附属日志，防止 SQLite 打开主库时跨目录读取。
            val sidecarUnsafe = sidecars.drop(1).any { suffix ->
                val sidecar = File(root, "$relative/databases/${vendor.databaseName}$suffix")
                sidecar.exists() && sidecar.canonicalFile != sidecar
            }
            db.takeUnless { sidecarUnsafe }
        }
    }

    /**
     * 将一个跨厂商归档恢复到主空间已安装的原厂笔记。取消只能发生在提交之前。
     * @param root 已配置的 Root 执行器。
     * @param directory 已解包的来源归档目录。
     * @param db 源数据库主文件。
     * @param source 源应用对应厂商。
     * @param target 当前设备对应厂商。
     * @param shouldCancel 用户取消检查。
     * @return 可安全呈现的迁移结果。
     * @throws IOException 当目标不存在、格式未知或发布失败时抛出。
     */
    suspend fun restore(
        root: RootShellHelper,
        directory: File,
        db: File,
        source: NoteVendor,
        target: NoteVendor,
        shouldCancel: () -> Boolean
    ): NoteWriteResult = migrationLock.withLock {
        val context = currentCoroutineContext()
        /** 在 SQL 行处理和 Root 提交前处理用户取消，避免留下半批写入。 */
        fun checkActive() {
            context.ensureActive()
            if (shouldCancel()) throw CancellationException("笔记迁移已取消")
        }
        if (source == target) throw NoteMigrationException("跨品牌笔记迁移需要不同的来源和目标")
        checkActive()
        val targetApp = target.packageName
        val targetDb = "/data/user/0/$targetApp/databases/${target.databaseName}"
        val version = root.execSu(
            "dumpsys package $targetApp | sed -n 's/^[[:space:]]*versionName=//p' | head -n 1",
            15_000L
        )
        if (!version.isSuccess || version.stdout.trim() != target.versionName) {
            throw NoteMigrationException("目标设备需安装受支持的${target.label}笔记 ${target.versionName}")
        }
        val user = root.execSu("am get-current-user", 10_000L)
        if (!user.isSuccess || user.stdout.trim() != "0") throw NoteMigrationException("请在手机主空间恢复笔记")

        val sourceNotes = try {
            NoteArchiveReader.read(directory, db, source, ::checkActive)
        } catch (_: SQLiteException) {
            // Android SQLite 的异常可能带出 SQL 字段或文件路径，统一为不含用户内容的提示。
            throw NoteMigrationException("无法读取备份中的笔记数据库")
        }
        if (sourceNotes.notes.isEmpty()) {
            return@withLock NoteWriteResult(0, 0, 0, 0, sourceNotes.locked, sourceNotes.unsupported, emptyList())
        }

        val token = UUID.randomUUID().toString()
        val work = File(directory, "note-restore-$token").canonicalFile
        val snapshot = File(work, "before")
        val output = File(work, "output")
        try {
            if (!snapshot.mkdirs() || !output.mkdirs()) throw NoteMigrationException("无法创建笔记迁移暂存目录")

            checkActive()
            val snapshotResult = root.execSu(snapshotCommand(targetApp, targetDb, snapshot), 90_000L)
            if (!snapshotResult.isSuccess) {
                if (snapshotResult.exitCode == 42) {
                    throw NoteMigrationException("检测到上次异常中断留下的回滚目录，请确认原厂笔记正常后清理回滚目录再重试")
                }
                throw NoteMigrationException("无法读取目标笔记数据库，请先在目标设备打开一次原厂笔记")
            }
            // 写副本前保留未经 SQLite 打开的原始文件，用于检测真机是否发生了并发修改。
            for (suffix in sidecars) {
                val name = target.databaseName + suffix
                val saved = File(snapshot, name)
                if (saved.isFile) saved.copyTo(File(output, name))
            }
            val converted = File(output, target.databaseName)
            val result = try {
                NoteDatabaseWriter.append(converted, target, sourceNotes, output, ::checkActive)
            } catch (_: SQLiteException) {
                throw NoteMigrationException("目标笔记数据库结构不兼容或转换校验失败")
            }
            if (result.active + result.trash == 0) return@withLock result
            if (sidecars.drop(1).any { File(output, target.databaseName + it).let { f -> f.isFile && f.length() > 0 } }) {
                throw NoteMigrationException("无法独立发布包含活动 SQLite 日志的笔记库")
            }

            val manifest = File(work, "media.tsv")
            manifest.bufferedWriter(Charsets.UTF_8).use { writer ->
                for (media in result.files) {
                    checkActive()
                    val cleanPath = media.path.split('/').all { it.matches(Regex("[A-Za-z0-9_.()-]+")) && it != "." && it != ".." }
                    if (!cleanPath || media.source.path.any { it == '\t' || it == '\r' || it == '\n' }) {
                        throw NoteMigrationException("笔记媒体暂存路径无效")
                    }
                    writer.append(media.source.path).append('\t').append(media.path).append('\n')
                }
            }

            checkActive()
            // 开始发布后由 Root 脚本在同一临界区恢复原文件，取消留到完整发布之后。
            val published = withContext(NonCancellable) {
                root.execSu(
                    publishCommand(target, targetDb, snapshot, converted, manifest, token),
                    300_000L
                )
            }
            if (!published.isSuccess) throw NoteMigrationException("目标笔记在迁移期间发生变化，或数据库和图片写入失败")
            result
        } finally {
            // 无论成功、失败或取消均在不可取消上下文清理暂存目录，避免直接调用或测试时残留敏感副本。
            withContext(NonCancellable) {
                work.deleteRecursively()
            }
        }
    }

    /**
     * 停止目标应用并将主库与日志复制进 CrateBackup 可读的沙箱。
     * @param app 经白名单验证的目标包名。
     * @param database 目标数据库路径。
     * @param stage 应用私有暂存目录。
     * @return 失败即非零退出的 Root 命令。
     */
    private fun snapshotCommand(app: String, database: String, stage: File): String {
        val d = '$'
        return """
            set -eu
            db=${quoteShellArg(database)}
            stage=${quoteShellArg(stage.path)}
            am force-stop --user 0 $app
            test -f "${d}db" && test ! -L "${d}db"
            if [ -e "${d}db.crate-note-rollback" ]; then exit 42; fi
            uidgid=${d}(stat -c '%u:%g' "${d}stage")
            for s in '' -wal -shm -journal; do
                file="${d}db${d}s"
                test ! -L "${d}file"
                if [ -f "${d}file" ]; then
                    name="${d}stage/${d}{file##*/}"
                    umask 077
                    cp "${d}file" "${d}name"
                    chown "${d}uidgid" "${d}name"
                    chmod 600 "${d}name"
                    restorecon "${d}name"
                    cmp -s "${d}file" "${d}name"
                fi
            done
        """.trimIndent()
    }

    /**
     * 生成目标快照复核、图片追加与原子主库替换的 Root 脚本。
     * @param target 目标设备的原厂笔记格式。
     * @param database 目标应用主库位置。
     * @param snapshot 未改动的目标快照。
     * @param converted 校验通过的转换副本。
     * @param manifest 已校验的本地图片文件到目标相对路径清单。
     * @param token 本次发布暂存文件的随机标识。
     * @return 在提交前失败时恢复原库的 shell 脚本。
     */
    private fun publishCommand(
        target: NoteVendor, database: String, snapshot: File, converted: File, manifest: File, token: String
    ): String {
        val d = '$'
        val files = when (target) {
            NoteVendor.XIAOMI -> "/data/user/0/${target.packageName}/files/attachment"
            NoteVendor.OPPO -> "/data/user/0/${target.packageName}/files"
            NoteVendor.VIVO -> "/data/media/0/Android/data/${target.packageName}/files/Pictures/.vivoNotes"
        }
        val base = if (target == NoteVendor.VIVO) "/data/media/0/Android/data" else "/data/user/0/${target.packageName}"
        val suffix = files.removePrefix("$base/")
        val mediaPermissions = when (target) {
            NoteVendor.XIAOMI -> "filemode=644; dirmode=700"
            NoteVendor.OPPO -> "filemode=600; dirmode=700"
            NoteVendor.VIVO -> """
                filemode=660; dirmode=2770
                media_owner="${d}{owner%%:*}:1078"
                media_label="u:object_r:media_rw_data_file:${d}{label#u:object_r:app_data_file:}"
            """.trimIndent()
        }
        return """
            set -eu
            db=${quoteShellArg(database)}
            snapshot=${quoteShellArg(snapshot.path)}
            converted=${quoteShellArg(converted.path)}
            manifest=${quoteShellArg(manifest.path)}
            token=${quoteShellArg(token)}
            base=${quoteShellArg(base)}
            relative=${quoteShellArg(suffix)}
            app=${target.packageName}
            rollback="${d}db.crate-note-rollback"
            next="${d}db.crate-note-${d}token"
            check_snapshot() {
                for s in '' -wal -shm -journal; do
                    original="${d}db${d}s"
                    saved="${d}snapshot/${d}{original##*/}"
                    test ! -L "${d}original" || return 1
                    if [ -f "${d}saved" ]; then
                        cmp -s "${d}original" "${d}saved" || return 1
                    else
                        test ! -e "${d}original" || return 1
                    fi
                done
            }
            am force-stop --user 0 "${d}app"
            check_snapshot
            umask 077
            mkdir "${d}rollback"
            started=0
            ok=0
            tmp=''
            cleanup() {
                set +e
                if [ -n "${d}tmp" ]; then rm -f "${d}tmp"; fi
                rm -f "${d}next"
                failed=0
                if [ "${d}started" = 1 ] && [ "${d}ok" = 0 ]; then
                    for s in '' -wal -shm -journal; do
                        if [ -f "${d}rollback/db${d}s" ]; then
                            mv -f "${d}rollback/db${d}s" "${d}db${d}s" || failed=1
                        else
                            rm -f "${d}db${d}s" || failed=1
                        fi
                    done
                    sync
                fi
                if [ "${d}ok" = 0 ] && [ -f "${d}rollback/photos" ]; then
                    while IFS= read -r published; do rm -f "${d}published"; done < "${d}rollback/photos"
                fi
                if [ "${d}failed" = 0 ]; then
                    rm -f "${d}rollback/db" "${d}rollback/db-wal" "${d}rollback/db-shm" "${d}rollback/db-journal" "${d}rollback/photos"
                    rmdir "${d}rollback"
                fi
            }
            trap cleanup EXIT
            trap 'exit 1' HUP INT TERM
            owner=${d}(stat -c '%u:%g' "${d}db")
            mode=${d}(stat -c '%a' "${d}db")
            label=${d}(ls -Zd "${d}db" | awk '{print ${d}1}')
            case "${d}label" in u:object_r:app_data_file:s0*) ;; *) exit 1 ;; esac
            media_owner="${d}owner"
            media_label="${d}label"
            $mediaPermissions
            cp "${d}converted" "${d}next"
            cmp -s "${d}converted" "${d}next"
            chown "${d}owner" "${d}next"
            chmod "${d}mode" "${d}next"
            chcon "${d}label" "${d}next"
            if [ -s "${d}manifest" ]; then
                test -d "${d}base" && test ! -L "${d}base"
                make_dirs() {
                    within="${d}1"
                    at="${d}base"
                    while [ -n "${d}within" ]; do
                        part="${d}{within%%/*}"
                        at="${d}at/${d}part"
                        if [ "${d}part" = "${d}within" ]; then within=''; else within="${d}{within#*/}"; fi
                        test ! -L "${d}at" || return 1
                        if [ ! -d "${d}at" ]; then
                            mkdir "${d}at" || return 1
                            chown "${d}media_owner" "${d}at" || return 1
                            chmod "${d}dirmode" "${d}at" || return 1
                            chcon "${d}media_label" "${d}at" || return 1
                        fi
                    done
                }
                tab=${d}(printf '\t')
                while IFS="${d}tab" read -r photo rel; do
                    path="${d}relative/${d}rel"
                    make_dirs "${d}{path%/*}"
                    dest="${d}base/${d}path"
                    test ! -L "${d}dest"
                    if [ -e "${d}dest" ]; then
                        cmp -s "${d}photo" "${d}dest"
                        continue
                    fi
                    tmp="${d}dest.crate-note-${d}token"
                    cp "${d}photo" "${d}tmp"
                    cmp -s "${d}photo" "${d}tmp"
                    chown "${d}media_owner" "${d}tmp"
                    chmod "${d}filemode" "${d}tmp"
                    chcon "${d}media_label" "${d}tmp"
                    ln "${d}tmp" "${d}dest"
                    printf '%s\n' "${d}dest" >> "${d}rollback/photos"
                    rm -f "${d}tmp"
                    tmp=''
                done < "${d}manifest"
            fi
            am force-stop --user 0 "${d}app"
            check_snapshot
            for s in '' -wal -shm -journal; do
                if [ -f "${d}db${d}s" ]; then ln "${d}db${d}s" "${d}rollback/db${d}s"; fi
            done
            sync
            started=1
            rm -f "${d}db-wal" "${d}db-shm" "${d}db-journal"
            mv -f "${d}next" "${d}db"
            cmp -s "${d}converted" "${d}db"
            sync
            ok=1
        """.trimIndent()
    }
}
