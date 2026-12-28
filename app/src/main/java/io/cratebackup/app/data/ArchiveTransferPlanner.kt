package io.cratebackup.app.data

import io.cratebackup.app.domain.ArchiveDependencyInspector
import io.cratebackup.app.domain.ArchiveDependencyStatus
import io.cratebackup.app.domain.ArchiveRecord
import java.io.File

/**
 * 传输（云端 / FTP / 局域网）前的归档依赖与可读性预检结果。
 */
internal sealed interface ArchiveTransferPlan {
    /**
     * 预检通过：返回按依赖顺序去重后的可传输归档与本地文件清单，且绝不含静默跳过的选中项。
     *
     * @property items 待传输的 `(归档记录, 本地可读文件)` 有序列表。
     */
    data class Ready(val items: List<Pair<ArchiveRecord, File>>) : ArchiveTransferPlan

    /**
     * 预检阻止：存在父链异常、CDC 仅快照、不可读文件或当前通道无法重建依赖的归档。
     *
     * @property reason 面向用户的中文明确阻止原因（不含密码或敏感路径）。
     */
    data class Blocked(val reason: String) : ArchiveTransferPlan
}

/**
 * 云端 / FTP / 局域网发送前的统一归档父链解析与可读性预检器。
 *
 * 将三个传输入口的依赖检查收敛至单一入口，统一执行以下防错规则：
 * 1. 拒绝空选择；
 * 2. 阻止单独发送块级去重（CDC）快照，避免目标端缺少 `cdc_vault` 数据块而无法恢复；
 * 3. 统一解析所选增量归档的完整父链，明确拦截父链缺失、循环引用、属性不匹配或父归档损坏；
 * 4. 逐项检查选中归档及依赖父链文件的真实可读性（探测实际打开权限），杜绝 `mapNotNull` 静默跳过；
 * 5. 对不支持在目标端重建增量父链关系的单文件传输通道，明确限制发送增量归档并给出操作指引。
 */
internal object ArchiveTransferPlanner {

    /**
     * 在 IO 线程解析并校验本批次待传输归档列表。
     *
     * @param selectedArchives 用户选中的待传输归档列表。
     * @param catalogRecords 最新完整归档索引记录（用于解析跨批次增量父链）。
     * @param channelLabel 传输渠道中文名称（如 `"云端上传"`、`"FTP 上传"`、`"局域网发送"`）。
     * @param supportsIncrementalDependencyRebuild 目标通道与导入端是否支持完整重建增量父链依赖；
     *        当前单文件传输通道无法传递并重建 `parentArchiveId` 元数据，默认为 `false`。
     * @param fileResolver 将归档记录映射为本地 [File] 的解析函数。
     * @param readabilityCheck 校验本地文件是否真实存在且当前进程可直接读取的函数。
     * @return [ArchiveTransferPlan.Ready] 或 [ArchiveTransferPlan.Blocked]。
     */
    fun preparePlan(
        selectedArchives: List<ArchiveRecord>,
        catalogRecords: List<ArchiveRecord>,
        channelLabel: String,
        supportsIncrementalDependencyRebuild: Boolean = false,
        fileResolver: (ArchiveRecord) -> File = { File(it.archivePath) },
        readabilityCheck: (File) -> Boolean = ::isDirectlyReadableFile
    ): ArchiveTransferPlan {
        if (selectedArchives.isEmpty()) {
            return ArchiveTransferPlan.Blocked("请先选择至少一个待传输的归档")
        }

        // 以最新索引为准构建查找表，同时保底合并选中项，确保能跨批次追溯到历史全量基线。
        val recordsById = LinkedHashMap<String, ArchiveRecord>(catalogRecords.size + selectedArchives.size)
        for (record in catalogRecords) {
            recordsById[record.id] = record
        }
        for (selected in selectedArchives) {
            recordsById.putIfAbsent(selected.id, selected)
        }

        val orderedItems = ArrayList<Pair<ArchiveRecord, File>>(selectedArchives.size)
        val addedIds = HashSet<String>(selectedArchives.size)

        for (rawSelected in selectedArchives) {
            val selected = recordsById[rawSelected.id] ?: rawSelected
            val label = selected.appName.ifBlank { selected.packageName }

            if (selected.isCdcSnapshot) {
                return ArchiveTransferPlan.Blocked(
                    "无法$channelLabel：「$label」为块级去重（CDC）快照，仅发送快照文件无法在目标端重建数据块，已阻止传输；请改用全量归档"
                )
            }

            val inspection = ArchiveDependencyInspector.inspect(selected, recordsById)
            when (inspection.status) {
                ArchiveDependencyStatus.CDC_VAULT_DEPENDENT -> {
                    return ArchiveTransferPlan.Blocked(
                        "无法$channelLabel：「$label」依赖块级去重仓（CDC），仅发送快照无法在目标端重建数据块，已阻止传输；请改用全量归档"
                    )
                }

                ArchiveDependencyStatus.CHAIN_MISSING_PARENT -> {
                    return ArchiveTransferPlan.Blocked(
                        "无法$channelLabel：增量归档「$label」缺少完整父链基线，已阻止传输"
                    )
                }

                ArchiveDependencyStatus.CHAIN_CYCLE -> {
                    return ArchiveTransferPlan.Blocked(
                        "无法$channelLabel：增量归档「$label」存在循环父链依赖，已阻止传输"
                    )
                }

                ArchiveDependencyStatus.CHAIN_MISMATCH -> {
                    return ArchiveTransferPlan.Blocked(
                        "无法$channelLabel：增量归档「$label」父链所属应用、空间、类型或加密状态不匹配，已阻止传输"
                    )
                }

                ArchiveDependencyStatus.CHAIN_CORRUPTED_ANCESTOR -> {
                    return ArchiveTransferPlan.Blocked(
                        "无法$channelLabel：增量归档「$label」依赖的父归档已损坏，已阻止传输"
                    )
                }

                ArchiveDependencyStatus.CHAIN_VERIFIED,
                ArchiveDependencyStatus.CHAIN_UNVERIFIED_ANCESTOR -> {
                    // 先逐项核对整条已解析父链（含自身与全部祖先）的可读性，避免掩盖文件缺失或权限问题。
                    for (chainRecord in inspection.chain) {
                        val chainFile = fileResolver(chainRecord)
                        if (!readabilityCheck(chainFile)) {
                            val missingLabel = chainRecord.appName.ifBlank { chainRecord.packageName }
                            val reason = if (chainRecord.id == selected.id) {
                                "无法$channelLabel：无法读取所选增量归档「$missingLabel」，请检查文件是否存在及存储访问权限"
                            } else {
                                "无法$channelLabel：增量归档「$label」依赖的父归档「$missingLabel」不存在或不可读，已阻止传输"
                            }
                            return ArchiveTransferPlan.Blocked(reason)
                        }
                    }
                    if (!supportsIncrementalDependencyRebuild) {
                        return ArchiveTransferPlan.Blocked(
                            "无法$channelLabel：「$label」为增量归档（依赖共 ${inspection.chain.size} 份父链归档），当前单文件传输无法在目标端重建增量依赖，已限制发送；请改用全量归档传输"
                        )
                    }
                    for (chainRecord in inspection.chain) {
                        if (addedIds.add(chainRecord.id)) {
                            orderedItems.add(chainRecord to fileResolver(chainRecord))
                        }
                    }
                }

                ArchiveDependencyStatus.INDEPENDENT -> {
                    val file = fileResolver(selected)
                    if (!readabilityCheck(file)) {
                        return ArchiveTransferPlan.Blocked(
                            "无法$channelLabel：无法读取所选归档「$label」，请检查文件是否存在及存储访问权限"
                        )
                    }
                    if (addedIds.add(selected.id)) {
                        orderedItems.add(selected to file)
                    }
                }
            }
        }

        if (orderedItems.isEmpty()) {
            return ArchiveTransferPlan.Blocked("没有可$channelLabel 的有效归档文件")
        }
        return ArchiveTransferPlan.Ready(orderedItems)
    }

    /**
     * 检测本地归档文件是否真实存在、为普通文件且可被当前应用进程直接打开读取。
     *
     * 在 Android FUSE / 外置存储场景下仅判断 `exists()` / `isFile` 可能误放行无读取权限的文件，
     * 通过实际打开输入流探测可读性，避免进入原生 JNI 传输后才失败或静默跳过。
     *
     * @param file 待检测的归档文件。
     * @return 真实可直接读取时返回 `true`，否则返回 `false`。
     */
    fun isDirectlyReadableFile(file: File): Boolean {
        if (!file.exists() || !file.isFile || !file.canRead()) return false
        return runCatching {
            file.inputStream().use { true }
        }.getOrDefault(false)
    }
}
