package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveDependencyInspection
import io.cratebackup.app.domain.ArchiveDependencyInspector
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.ui.animation.CardboardPullToRefreshContainer
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.BackupFailureDetailDialog
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.components.formatTimestamp
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

/** 预览条溢出角标复用圆角形状，避免列表滚动重组时反复分配。 */
private val OverflowBadgeShape = RoundedCornerShape(10.dp)

/**
 * 线程局部按日分组格式化器缓存（按当前 [Locale] 自动重建），避免列表分组与重组时反复创建 [SimpleDateFormat]。
 */
private object DateSectionFormatterCache {
    private val localFormatter = ThreadLocal<Pair<Locale, SimpleDateFormat>>()

    /**
     * 获取当前线程对应 [Locale] 的 `yyyy-MM-dd` 日期格式化器。
     *
     * @return 线程局部复用的 [SimpleDateFormat]。
     */
    fun get(): SimpleDateFormat {
        val locale = Locale.getDefault()
        val cached = localFormatter.get()
        return if (cached != null && cached.first == locale) {
            cached.second
        } else {
            SimpleDateFormat("yyyy-MM-dd", locale).also {
                localFormatter.set(locale to it)
            }
        }
    }
}

/**
 * 将时间戳格式化为按日期分组的区块标题（当天自动附加「今天 · 」前缀）。
 *
 * 内部复用线程局部 [DateSectionFormatterCache]，支持传入预计算好的 [todayDayStr] 以在批量分组时避免重复计算当天日期。
 *
 * @param epochMs 毫秒级时间戳。
 * @param todayDayStr 可选预计算好的今日日期字符串（`yyyy-MM-dd`）；为 `null` 时现场格式化。
 * @return 例如 `"今天 · 2026-12-09"` 或 `"2026-12-08"`。
 */
internal fun formatDateSectionHeader(
    epochMs: Long,
    todayDayStr: String? = null
): String {
    val fmt = DateSectionFormatterCache.get()
    val dayStr = if (epochMs > 0L) fmt.format(Date(epochMs)) else "未知日期"
    val today = todayDayStr ?: fmt.format(Date())
    return if (dayStr == today) "今天 · $dayStr" else dayStr
}

/**
 * 单个备份批次卡片的预计算展示摘要，将多次集合遍历与时间/体积格式化收敛到单次 `remember(session, dependencyById)`。
 *
 * 严格区分“单文件校验状态”与“增量父链依赖有效性”，避免将待校验、跳过文件或依赖断裂的批次误标为完好。
 *
 * @property titleText 卡片主标题文本。
 * @property subtitleText 归档数量、体积与时间的汇总副标题文本。
 * @property verifiedValidCount 单文件已校验完好的归档数量。
 * @property pendingVerifyCount 仍处于 [VerifyState.UNKNOWN]（待校验）状态的归档数量。
 * @property corruptedCount 已判定为 [VerifyState.CORRUPTED]（内容损坏）的归档数量。
 * @property verifyingAny 是否存在正在校验中的归档。
 * @property hasLockedArchive 是否包含已锁定防误删的归档。
 * @property firstNote 批次内首条非空备注文本。
 * @property incrementalCount 增量归档数量。
 * @property cdcCount 块级去重（CDC）快照数量。
 * @property totalSkipped 增量归档累计跳过未变更文件数。
 * @property brokenDependencyCount 增量父链缺失、循环、不匹配或父归档已损坏的归档数量。
 * @property unverifiedDependencyCount 增量父链完整但仍有父归档待校验的归档数量。
 * @property previewApps 图标预览条最多展示的前 5 条归档记录。
 * @property overflowCount 超出 5 个预览图标后的剩余归档数量。
 */
private data class SessionCardSummary(
    val titleText: String,
    val subtitleText: String,
    val verifiedValidCount: Int,
    val pendingVerifyCount: Int,
    val corruptedCount: Int,
    val verifyingAny: Boolean,
    val hasLockedArchive: Boolean,
    val firstNote: String,
    val incrementalCount: Int,
    val cdcCount: Int,
    val totalSkipped: Int,
    val brokenDependencyCount: Int,
    val unverifiedDependencyCount: Int,
    val previewApps: List<ArchiveRecord>,
    val overflowCount: Int
)

/**
 * 纸箱仓库（按备份批次分组）界面。
 *
 * 以清爽的 **备份批次卡片（[BackupSession]）** 呈现历史打包记录：
 * - 每张卡片展示批次标题/时间、应用图标预览、应用数量、归档总大小、Root/无Root 标识与加密徽章。
 * - 点击批次卡片或「查看并恢复」进入竖版恢复应用选择页（默认全选该批次所有应用）。
 * - 支持对整批次一键执行 BLAKE3 完整性校验或删除整个批次。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onRefreshArchives 刷新本地归档列表回调。
 * @param onOpenSession 打开指定批次进入竖版恢复选择页回调。
 * @param onVerifySession 对指定批次全部归档执行 BLAKE3 校验回调。
 * @param onDeleteSession 删除指定批次全部归档回调。
 */
@Composable
fun ArchiveVaultScreen(
    uiState: CrateBackupUiState,
    onRefreshArchives: () -> Unit,
    onOpenSession: (sessionId: String) -> Unit,
    onVerifySession: (sessionId: String, passphrase: String?) -> Unit,
    onDeleteSession: (sessionId: String) -> Unit
) {
    var pendingVerifySession by remember { mutableStateOf<BackupSession?>(null) }
    var deleteConfirmSession by remember { mutableStateOf<BackupSession?>(null) }
    var failureDetailSession by remember { mutableStateOf<BackupSession?>(null) }
    var refreshTriggerToken by remember { mutableIntStateOf(0) }
    var isVaultRefreshing by remember { mutableStateOf(false) }
    val reducedMotion = rememberReducedMotionEnabled()

    // 保留最短刷新展示时长，避免极速扫描时刷新图标与下拉纸箱一闪而过。
    LaunchedEffect(refreshTriggerToken) {
        if (refreshTriggerToken > 0) {
            isVaultRefreshing = true
            delay(750L)
            isVaultRefreshing = false
        }
    }

    // 批次失败应用明细弹窗，无需进入恢复选择页即可直接查看未备份成功的软件与原因。
    val failureTarget = failureDetailSession
    if (failureTarget != null) {
        BackupFailureDetailDialog(
            title = "${failureTarget.label} · 失败明细",
            failures = failureTarget.failedApps,
            onDismiss = { failureDetailSession = null }
        )
    }

    // 加密批次校验口令弹窗。
    val verifyTarget = pendingVerifySession
    if (verifyTarget != null) {
        PassphraseDialog(
            title = "输入备份密码以校验",
            subtitle = "批次「${verifyTarget.label}」包含 ${verifyTarget.encryptedCount} 个密码保护归档，请输入密码。",
            confirmLabel = "开始完整性校验",
            onDismiss = { pendingVerifySession = null },
            onConfirm = { passphrase ->
                pendingVerifySession = null
                onVerifySession(verifyTarget.sessionId, passphrase)
            }
        )
    }

    // 删除批次二次确认弹窗（严格遵循四态主题表面与文字语义令牌，确保浅/深色及 MD3 均高对比可读）。
    val deleteTarget = deleteConfirmSession
    if (deleteTarget != null) {
        val scheme = MaterialTheme.colorScheme
        AlertDialog(
            onDismissRequest = { deleteConfirmSession = null },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    text = "确认删除此备份批次？",
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onSurface
                )
            },
            text = {
                Text(
                    text = "将永久删除「${deleteTarget.label}」内的 ${deleteTarget.archives.size} 个归档文件及 ${deleteTarget.failedApps.size} 条失败记录（共 ${formatBytes(deleteTarget.totalSizeBytes)}），操作不可撤销。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            },
            confirmButton = {
                // 保持传入 DangerRed 标记以触发 CartoonButton 内置的高对比 scheme.error / scheme.onError 危险态配色。
                CartoonButton(
                    text = "确认删除",
                    containerColor = CrateColors.DangerRed,
                    contentColor = Color.White,
                    onClick = {
                        deleteConfirmSession = null
                        onDeleteSession(deleteTarget.sessionId)
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { deleteConfirmSession = null }
                )
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 顶部标题与刷新按钮。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "纸箱仓库",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
                AnimatedContent(
                    targetState = uiState.backupSessions.size,
                    transitionSpec = {
                        MotionTokens.metricTickerSpec(
                            forward = targetState >= initialState,
                            reducedMotion = reducedMotion
                        )
                    },
                    label = "vaultSessionCountTicker"
                ) { count ->
                    CartoonChip(
                        text = "$count 个批次",
                        containerColor = CrateColors.KraftPaperSurface
                    )
                }
            }
            // 仅在主动刷新期间启动旋转动画，空闲时完全停止以消除后台帧开销。
            val refreshRotation = if (isVaultRefreshing && !reducedMotion) {
                val spinTransition = rememberInfiniteTransition(label = "vaultRefreshSpin")
                spinTransition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 800, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart
                    ),
                    label = "vaultRefreshRotation"
                ).value
            } else {
                0f
            }
            IconButton(
                onClick = {
                    refreshTriggerToken += 1
                    onRefreshArchives()
                }
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新仓库",
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.graphicsLayer { rotationZ = refreshRotation }
                )
            }
        }

        // 备份批次列表或空状态卡片。
        CardboardPullToRefreshContainer(
            isRefreshing = isVaultRefreshing,
            onRefresh = {
                refreshTriggerToken += 1
                onRefreshArchives()
            },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            AnimatedContent(
                targetState = uiState.backupSessions.isEmpty(),
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                modifier = Modifier.fillMaxSize(),
                label = "vaultContentState"
            ) { isEmpty ->
                if (isEmpty) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CartoonCard(
                            containerColor = CrateColors.KraftPaperSurface,
                            contentPadding = PaddingValues(24.dp)
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Inventory2,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(48.dp)
                                )
                                Text(
                                    text = "纸箱仓库空空如也",
                                    style = MaterialTheme.typography.titleLarge
                                )
                                Text(
                                    text = "前往「首页」点击「开始备份」挑选应用并打包，归档批次会自动入库到这里。",
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            }
                        }
                    }
                } else {
                    // 仅捕获是否配置了默认口令的布尔值，避免 LazyColumn 项闭包捕获整个 uiState 引发无谓重组。
                    val hasDefaultPassphrase = uiState.settings.defaultPassphrase.isNotBlank()
                    val dependencyById = remember(uiState.archives) {
                        ArchiveDependencyInspector.inspectAll(uiState.archives)
                    }
                    val sessionsByDate = remember(uiState.backupSessions) {
                        val todayStr = DateSectionFormatterCache.get().format(Date())
                        uiState.backupSessions.groupBy { formatDateSectionHeader(it.createdAtEpochMs, todayStr) }
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        contentPadding = PaddingValues(bottom = 12.dp)
                    ) {
                        sessionsByDate.forEach { (dateHeader, daySessions) ->
                            item(
                                key = "date_hdr_$dateHeader",
                                contentType = "date_header"
                            ) {
                                Text(
                                    text = dateHeader,
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.ExtraBold
                                    ),
                                    modifier = Modifier
                                        .animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                        .padding(top = 4.dp, bottom = 2.dp)
                                )
                            }
                            items(
                                items = daySessions,
                                key = { it.sessionId },
                                contentType = { "session_card" }
                            ) { session ->
                                BackupSessionCard(
                                    session = session,
                                    dependencyById = dependencyById,
                                    reducedMotion = reducedMotion,
                                    modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring),
                                    onOpenClick = { onOpenSession(session.sessionId) },
                                    onVerifyClick = {
                                        if (session.encryptedCount > 0 && !hasDefaultPassphrase) {
                                            pendingVerifySession = session
                                        } else {
                                            onVerifySession(session.sessionId, null)
                                        }
                                    },
                                    onViewFailuresClick = { failureDetailSession = session },
                                    onDeleteClick = { deleteConfirmSession = session }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 单个备份批次展示与操作卡片。
 *
 * @param session 备份批次聚合模型。
 * @param dependencyById 按归档 ID 预计算的跨批次依赖有效性诊断映射。
 * @param reducedMotion 是否开启减弱动效。
 * @param modifier 外部布局修饰符（供列表项重排动画透传）。
 * @param onOpenClick 点击打开批次进入恢复应用选择页回调。
 * @param onVerifyClick 点击批量 BLAKE3 校验回调。
 * @param onViewFailuresClick 点击查看该批次失败应用明细弹窗回调。
 * @param onDeleteClick 点击删除批次回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BackupSessionCard(
    session: BackupSession,
    dependencyById: Map<String, ArchiveDependencyInspection>,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    onOpenClick: () -> Unit,
    onVerifyClick: () -> Unit,
    onViewFailuresClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU

    // 单次遍历完成所有统计指标、依赖风险计数、预览切片与时间/容量文本格式化，彻底消除滑动重组期间的重复计算。
    val summary = remember(session, dependencyById) {
        var validCount = 0
        var pendingCount = 0
        var corruptedCount = 0
        var anyVerifying = false
        var locked = false
        var note = ""
        var incCount = 0
        var cdcCount = 0
        var skippedSum = 0
        var brokenDeps = 0
        var unverifiedDeps = 0
        for (rec in session.archives) {
            when (rec.verifiedState) {
                VerifyState.VALID -> validCount++
                VerifyState.UNKNOWN -> pendingCount++
                VerifyState.CORRUPTED -> corruptedCount++
                VerifyState.VERIFYING -> anyVerifying = true
            }
            if (rec.isLocked) locked = true
            if (note.isEmpty() && rec.note.isNotBlank()) note = rec.note
            if (rec.isIncremental) incCount++
            if (rec.isCdcSnapshot) cdcCount++
            skippedSum += rec.skippedFilesCount
            val dep = dependencyById[rec.id]
            if (dep?.isDependencyInvalid == true) {
                brokenDeps++
            } else if (dep?.requiresParentVerification == true) {
                unverifiedDeps++
            }
        }
        val formattedTime = formatTimestamp(session.createdAtEpochMs)
        val preview = if (session.archives.size <= 5) session.archives else session.archives.subList(0, 5)
        SessionCardSummary(
            titleText = session.label.ifBlank { formattedTime },
            subtitleText = buildString {
                append("${session.archives.size} 个归档")
                if (session.failedApps.isNotEmpty()) append(" · ${session.failedApps.size} 个失败")
                append(" · 共 ${formatBytes(session.totalSizeBytes)} · $formattedTime")
            },
            verifiedValidCount = validCount,
            pendingVerifyCount = pendingCount,
            corruptedCount = corruptedCount,
            verifyingAny = anyVerifying,
            hasLockedArchive = locked,
            firstNote = note,
            incrementalCount = incCount,
            cdcCount = cdcCount,
            totalSkipped = skippedSum,
            brokenDependencyCount = brokenDeps,
            unverifiedDependencyCount = unverifiedDeps,
            previewApps = preview,
            overflowCount = (session.archives.size - preview.size).coerceAtLeast(0)
        )
    }
    val allFilesVerified = summary.verifiedValidCount == session.archives.size &&
        session.archives.isNotEmpty() &&
        session.failedApps.isEmpty() &&
        !summary.verifyingAny
    val verifiedChipLabel = when {
        summary.incrementalCount == 0 && summary.cdcCount == 0 && summary.brokenDependencyCount == 0 -> "全部文件已校验"
        summary.brokenDependencyCount == 0 && summary.unverifiedDependencyCount == 0 && summary.cdcCount == 0 -> "文件与父链已校验"
        summary.cdcCount > 0 && summary.incrementalCount == 0 -> "快照与块已校验"
        else -> "本批文件已校验"
    }

    CartoonCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = CrateColors.CreamCard,
        onClick = onOpenClick,
        contentPadding = PaddingValues(14.dp)
    ) {
        Column(
            modifier = Modifier.animateContentSize(
                animationSpec = if (reducedMotion) {
                    snap()
                } else {
                    tween(durationMillis = MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing)
                }
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // 头部：批次标题、时间与删除按钮。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = summary.titleText,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = summary.subtitleText,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                IconButton(
                    onClick = onDeleteClick,
                    enabled = !summary.hasLockedArchive
                ) {
                    Icon(
                        imageVector = if (summary.hasLockedArchive) Icons.Rounded.Lock else Icons.Rounded.DeleteOutline,
                        contentDescription = if (summary.hasLockedArchive) "包含已锁定快照，不可删除" else "删除此备份批次",
                        tint = if (summary.hasLockedArchive) scheme.primary else scheme.error
                    )
                }
            }

            if (summary.firstNote.isNotBlank()) {
                Text(
                    text = "备注：${summary.firstNote}",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 应用图标横向缩略预览条（最多展示 5 个，超出显示 +N）。
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                summary.previewApps.forEach { rec ->
                    AppIconImage(
                        packageName = rec.packageName,
                        contentDescription = rec.appName,
                        size = 38.dp
                    )
                }
                if (summary.overflowCount > 0) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(OverflowBadgeShape)
                            .background(scheme.surfaceContainerHigh)
                            .then(
                                if (isMd3) {
                                    Modifier
                                } else {
                                    Modifier.border(1.5.dp, semantics.borderColor, OverflowBadgeShape)
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "+${summary.overflowCount}",
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = scheme.onSurface,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }
                if (summary.previewApps.isEmpty() && session.failedApps.isNotEmpty()) {
                    Text(
                        text = "${session.failedApps.size} 个应用备份失败",
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = scheme.error,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
            }

            // 批次特性标签行。
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CartoonChip(
                    text = if (session.backupMode == BackupMode.ROOT) "Root 全量" else "无 Root",
                    containerColor = if (session.backupMode == BackupMode.ROOT) {
                        CrateColors.StampGreenLight
                    } else {
                        CrateColors.TapeAmber.copy(alpha = 0.4f)
                    }
                )
                AnimatedVisibility(
                    visible = summary.hasLockedArchive,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "已锁定防误删",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.TapeAmber
                    )
                }
                AnimatedVisibility(
                    visible = session.encryptedCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "含加密 (${session.encryptedCount})",
                        icon = Icons.Rounded.Lock,
                        containerColor = CrateColors.AcrylicCyan.copy(alpha = 0.32f)
                    )
                }
                AnimatedVisibility(
                    visible = summary.incrementalCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = if (summary.totalSkipped > 0) "增量 · 跳过 ${summary.totalSkipped} 项" else "增量",
                        containerColor = CrateColors.TapeAmber
                    )
                }
                AnimatedVisibility(
                    visible = session.failedApps.isNotEmpty(),
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "失败 ${session.failedApps.size} 个 · 查看明细",
                        icon = Icons.Rounded.ErrorOutline,
                        containerColor = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer,
                        onClick = onViewFailuresClick
                    )
                }
                AnimatedVisibility(
                    visible = summary.corruptedCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "文件损坏 ${summary.corruptedCount} 项",
                        icon = Icons.Rounded.ErrorOutline,
                        containerColor = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer
                    )
                }
                AnimatedVisibility(
                    visible = summary.pendingVerifyCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "待校验 ${summary.pendingVerifyCount} 项",
                        containerColor = CrateColors.KraftPaperSurface
                    )
                }
                AnimatedVisibility(
                    visible = allFilesVerified,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = verifiedChipLabel,
                        icon = Icons.Rounded.Verified,
                        containerColor = CrateColors.StampGreenLight,
                        contentColor = CrateColors.StampGreen
                    )
                }
                AnimatedVisibility(
                    visible = !allFilesVerified &&
                        summary.verifiedValidCount > 0 &&
                        (summary.pendingVerifyCount > 0 || summary.corruptedCount > 0),
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "已检文件 ${summary.verifiedValidCount}/${session.archives.size}",
                        containerColor = CrateColors.StampGreenLight,
                        contentColor = CrateColors.StampGreen
                    )
                }
                AnimatedVisibility(
                    visible = summary.brokenDependencyCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "增量依赖异常 (${summary.brokenDependencyCount})",
                        icon = Icons.Rounded.ErrorOutline,
                        containerColor = scheme.errorContainer,
                        contentColor = scheme.onErrorContainer
                    )
                }
                AnimatedVisibility(
                    visible = summary.brokenDependencyCount == 0 && summary.unverifiedDependencyCount > 0,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    CartoonChip(
                        text = "父链待校验 (${summary.unverifiedDependencyCount})",
                        containerColor = CrateColors.TapeAmber.copy(alpha = 0.45f)
                    )
                }
            }

            // 底部行动按钮：完整性校验 + 查看并恢复（默认全选）。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                AnimatedContent(
                    targetState = summary.verifyingAny,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    modifier = Modifier.weight(1f),
                    label = "vaultVerifyButtonState"
                ) { verifying ->
                    CartoonButton(
                        text = if (verifying) "校验中..." else "完整性校验",
                        leadingIcon = Icons.Rounded.Verified,
                        enabled = !verifying && session.archives.isNotEmpty(),
                        containerColor = CrateColors.KraftPaperSurface,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onVerifyClick
                    )
                }
                CartoonButton(
                    text = "查看并恢复",
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = session.archives.isNotEmpty() || session.failedApps.isNotEmpty(),
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenClick
                )
            }
        }
    }
}
