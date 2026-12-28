package io.cratebackup.app.domain

/**
 * 归档的跨文件依赖有效性状态枚举。
 *
 * 用于与单文件校验状态 [VerifyState] 明确解耦：单文件 BLAKE3 / AEAD 校验通过仅说明当前归档文件本身完好，
 * 增量归档是否可恢复或安全迁移还取决于完整父链的存在性、一致性以及父归档的校验状态。
 */
enum class ArchiveDependencyStatus {
    /** 独立全量归档，不依赖其他父归档或块级去重仓。 */
    INDEPENDENT,

    /** 块级去重（CDC）快照，依赖同卷 `cdc_vault` 数据块仓库，不能仅靠单个快照文件独立迁移。 */
    CDC_VAULT_DEPENDENT,

    /** 增量归档父链结构完整（已追溯至全量基线）且链路中全部父归档均已校验通过。 */
    CHAIN_VERIFIED,

    /** 增量归档父链结构完整，但链路中至少有一个父归档仍处于待校验或校验中状态。 */
    CHAIN_UNVERIFIED_ANCESTOR,

    /** 增量归档父链结构完整，但链路中至少有一个父归档已被判定为内容损坏。 */
    CHAIN_CORRUPTED_ANCESTOR,

    /** 增量归档缺少父归档或未能追溯至全量基线，依赖链已断裂。 */
    CHAIN_MISSING_PARENT,

    /** 增量归档父链存在循环引用，无法构造合法恢复顺序。 */
    CHAIN_CYCLE,

    /** 增量归档父链所属应用、用户空间、扩展数据类型或加密状态不一致，或错误引用了 CDC 快照。 */
    CHAIN_MISMATCH
}

/**
 * 单条归档的依赖有效性诊断结果。
 *
 * @property status 依赖有效性枚举状态。
 * @property chain 当父链有效时按 `[基线, ..., 目标归档]` 有序排列的完整链路；断裂时包含已回溯的局部记录。
 * @property detailMessage 面向用户或调用方的简洁中文诊断说明（不含敏感路径与口令）。
 */
data class ArchiveDependencyInspection(
    val status: ArchiveDependencyStatus,
    val chain: List<ArchiveRecord>,
    val detailMessage: String
) {
    /**
     * 父链是否在结构层面损坏（缺失、循环或元数据不匹配）。
     */
    val isStructurallyBroken: Boolean
        get() = status == ArchiveDependencyStatus.CHAIN_MISSING_PARENT ||
            status == ArchiveDependencyStatus.CHAIN_CYCLE ||
            status == ArchiveDependencyStatus.CHAIN_MISMATCH

    /**
     * 依赖是否已明确失效（结构断裂或存在已损坏的祖先归档）。
     */
    val isDependencyInvalid: Boolean
        get() = isStructurallyBroken || status == ArchiveDependencyStatus.CHAIN_CORRUPTED_ANCESTOR

    /**
     * 父链结构完整但尚有父归档处于待校验状态（不能等同于整链已校验完好）。
     */
    val requiresParentVerification: Boolean
        get() = status == ArchiveDependencyStatus.CHAIN_UNVERIFIED_ANCESTOR

    /**
     * 依赖层面是否存在需提醒用户的风险（失效或父链待校验）。
     */
    val hasDependencyRisk: Boolean
        get() = isDependencyInvalid || requiresParentVerification
}

/**
 * 归档父链与依赖有效性纯内存检测器。
 *
 * 仅依据内存中的归档索引元数据执行只读遍历，不触发任何磁盘或网络 I/O，
 * 可在主线程 UI 记忆化计算、批量校验汇总与传输预检之间安全复用。
 */
object ArchiveDependencyInspector {

    /**
     * 基于完整归档索引列表诊断全部归档的依赖有效性，返回按归档 ID 索引的映射表。
     *
     * @param allRecords 仓库中的全部归档记录（含跨批次历史基线）。
     * @return 以 [ArchiveRecord.id] 为键的 [ArchiveDependencyInspection] 映射。
     */
    fun inspectAll(allRecords: List<ArchiveRecord>): Map<String, ArchiveDependencyInspection> {
        if (allRecords.isEmpty()) return emptyMap()
        val byId = allRecords.associateBy { it.id }
        val result = LinkedHashMap<String, ArchiveDependencyInspection>(allRecords.size)
        for (record in allRecords) {
            result[record.id] = inspect(record, byId)
        }
        return result
    }

    /**
     * 基于完整归档列表诊断单条目标归档的依赖有效性。
     *
     * @param target 待诊断的目标归档记录。
     * @param allRecords 仓库中的全部归档记录。
     * @return 该归档的依赖有效性诊断结果。
     */
    fun inspect(
        target: ArchiveRecord,
        allRecords: List<ArchiveRecord>
    ): ArchiveDependencyInspection = inspect(target, allRecords.associateBy { it.id })

    /**
     * 基于按 ID 建好索引的归档映射表诊断单条目标归档的依赖有效性。
     *
     * 严格校验以下边界条件：
     * - CDC 快照不可作为增量链节点；
     * - 非增量全量归档不得残留 `parentArchiveId`；
     * - 增量归档必须经无环父链回溯到同应用、同用户空间、同扩展数据类型、同加密状态的全量基线；
     * - 区分祖先归档“已校验完好”“待校验/校验中”与“已损坏”三种状态。
     *
     * @param target 待诊断的目标归档记录。
     * @param allRecordsById 归档 ID 到记录对象的查找表。
     * @return 该归档的依赖有效性诊断结果。
     */
    fun inspect(
        target: ArchiveRecord,
        allRecordsById: Map<String, ArchiveRecord>
    ): ArchiveDependencyInspection {
        if (target.isCdcSnapshot) {
            if (target.isIncremental || !target.parentArchiveId.isNullOrBlank()) {
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_MISMATCH,
                    chain = listOf(target),
                    detailMessage = "块级去重快照不应包含增量父链引用"
                )
            }
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.CDC_VAULT_DEPENDENT,
                chain = listOf(target),
                detailMessage = "依赖同卷去重数据块仓（cdc_vault）"
            )
        }

        if (!target.isIncremental && target.parentArchiveId.isNullOrBlank()) {
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.INDEPENDENT,
                chain = listOf(target),
                detailMessage = "独立全量归档，无外部父链依赖"
            )
        }

        if (!target.isIncremental && !target.parentArchiveId.isNullOrBlank()) {
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.CHAIN_MISMATCH,
                chain = listOf(target),
                detailMessage = "全量归档包含异常父链引用"
            )
        }

        if (target.parentArchiveId.isNullOrBlank()) {
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.CHAIN_MISSING_PARENT,
                chain = listOf(target),
                detailMessage = "增量归档缺少父归档引用"
            )
        }

        val chain = ArrayList<ArchiveRecord>()
        val visited = HashSet<String>()
        var current = target
        while (true) {
            if (!visited.add(current.id)) {
                chain.reverse()
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_CYCLE,
                    chain = chain,
                    detailMessage = "增量父链存在循环引用"
                )
            }
            chain.add(current)

            val parentId = current.parentArchiveId
            if (parentId.isNullOrBlank()) {
                if (current.isIncremental) {
                    chain.reverse()
                    return ArchiveDependencyInspection(
                        status = ArchiveDependencyStatus.CHAIN_MISSING_PARENT,
                        chain = chain,
                        detailMessage = "增量父链未追溯到全量基线归档"
                    )
                }
                break
            }

            if (!current.isIncremental) {
                chain.reverse()
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_MISMATCH,
                    chain = chain,
                    detailMessage = "父链中的全量基线包含异常父引用"
                )
            }

            val parent = allRecordsById[parentId] ?: run {
                chain.reverse()
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_MISSING_PARENT,
                    chain = chain,
                    detailMessage = "增量父链缺少父归档，无法构成完整恢复链"
                )
            }

            if (parent.id in visited) {
                chain.reverse()
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_CYCLE,
                    chain = chain,
                    detailMessage = "增量父链存在循环引用"
                )
            }

            if (!matchesChainMetadata(target, parent)) {
                chain.reverse()
                return ArchiveDependencyInspection(
                    status = ArchiveDependencyStatus.CHAIN_MISMATCH,
                    chain = chain,
                    detailMessage = "增量父链的应用、用户空间、类型或加密属性不匹配"
                )
            }

            current = parent
        }

        chain.reverse()
        val ancestors = chain.dropLast(1)
        if (ancestors.any { it.verifiedState == VerifyState.CORRUPTED }) {
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.CHAIN_CORRUPTED_ANCESTOR,
                chain = chain,
                detailMessage = "父链中存在已损坏的依赖归档"
            )
        }
        if (ancestors.any { it.verifiedState != VerifyState.VALID }) {
            return ArchiveDependencyInspection(
                status = ArchiveDependencyStatus.CHAIN_UNVERIFIED_ANCESTOR,
                chain = chain,
                detailMessage = "父链结构完整（共 ${chain.size} 份），但部分父归档仍待校验"
            )
        }
        return ArchiveDependencyInspection(
            status = ArchiveDependencyStatus.CHAIN_VERIFIED,
            chain = chain,
            detailMessage = "父链完整（共 ${chain.size} 份）且父归档均已校验"
        )
    }

    /**
     * 校验祖先归档与目标增量归档的关键归属和加密属性是否完全匹配。
     *
     * @param target 目标增量归档。
     * @param ancestor 父链中的祖先归档。
     * @return 全部关键属性匹配且非 CDC 快照时返回 `true`。
     */
    private fun matchesChainMetadata(target: ArchiveRecord, ancestor: ArchiveRecord): Boolean =
        !ancestor.isCdcSnapshot &&
            ancestor.userId == target.userId &&
            ancestor.packageName == target.packageName &&
            ancestor.isExtendedData == target.isExtendedData &&
            ancestor.extendedDataType == target.extendedDataType &&
            ancestor.encrypted == target.encrypted
}
