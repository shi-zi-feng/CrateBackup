package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.VerifyStage
import io.cratebackup.app.domain.VerifyUiState
import io.cratebackup.app.domain.VerifyIssue
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.RollingCapacityPair
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled

/**
 * 归档完整性校验（BLAKE3 X 光质检）2.5D 纸箱工厂动画舞台界面。
 *
 * 1. 顶部队列与中央门架使用同一归档的实际读取比例，允许乱序完成。
 * 2. 已通过显示绿章，明确损坏显示红章，认证及读取失败分别显示锁和警告。
 * 3. 底部呈现实时通过/未通过统计胶囊、校验数据量进度，以及「跳过动画」「取消校验」「返回首页 / 返回仓库」操作按钮。
 *
 * 舞台按固定队列逐箱播放，进度与结果按归档 ID 取自并发校验快照。页面离开后停止动画。
 *
 * @param verifyState 完整性校验任务状态快照。
 * @param onCancelVerify 取消正在进行的批量完整性校验回调。
 * @param onFinishGoHome 校验结束或用户返回首页回调。
 * @param onFinishBackToVault 校验结束返回纸箱仓库回调。
 */
@Composable
fun VerifyProgressStageScreen(
    verifyState: VerifyUiState,
    onCancelVerify: () -> Unit,
    onFinishGoHome: () -> Unit,
    onFinishBackToVault: () -> Unit
) {
    val batchArchives = if (verifyState.targetArchives.isNotEmpty()) {
        verifyState.targetArchives
    } else {
        remember(verifyState.currentArchive?.id) { listOfNotNull(verifyState.currentArchive) }
    }
    val choreographyItems = remember(batchArchives) {
        batchArchives.map { archive ->
            ChoreographyItem(
                key = archive.id,
                label = archive.appName,
                iconPixelGrid = archive.iconPixelGrid,
                accentColors = emptyList()
            )
        }
    }

    val isEngineFinished = verifyState.isEngineFinished || (
        !verifyState.isRunning && (
            verifyState.stage == VerifyStage.COMPLETED ||
                verifyState.stage == VerifyStage.CANCELLED
            )
        )

    var skipAnimation by remember(verifyState.isRunning) { mutableStateOf(false) }
    var isVisuallyFinished by remember { mutableStateOf(false) }
    var visualActiveId by remember { mutableStateOf<String?>(null) }
    var lastNonBlankMessage by remember { mutableStateOf(verifyState.message) }

    val carouselState = rememberLazyListState()
    val highlightId = visualActiveId ?: verifyState.currentArchive?.id
    val visualFraction = highlightId?.let { verifyState.activeFractions[it] } ?: 0f
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()
    val isCancelledEnd = verifyState.stage == VerifyStage.CANCELLED
    val hasUnfinished = isEngineFinished && verifyState.pendingOrSkippedCount > 0
    // 认证与读取失败可结束本轮扫描，但只有明确的内容损坏允许盖红章。
    val damagedIds = remember(verifyState.corruptedIds, verifyState.issues) {
        verifyState.corruptedIds.keys.filterTo(mutableSetOf()) { verifyState.issues[it] == VerifyIssue.DAMAGED }
    }
    val unconfirmedIds = remember(verifyState.corruptedIds, damagedIds) {
        verifyState.corruptedIds.keys - damagedIds
    }

    // 保留退场前最后一次有效状态文案，避免收起动画期间文本先被清空。
    LaunchedEffect(verifyState.message) {
        if (verifyState.message.isNotBlank()) {
            lastNonBlankMessage = verifyState.message
        }
    }

    // 自动平滑滚动至当前视觉 X 光质检中的归档卡片。
    LaunchedEffect(highlightId, batchArchives.size) {
        val targetId = highlightId ?: return@LaunchedEffect
        val idx = batchArchives.indexOfFirst { it.id == targetId }
        if (idx >= 0) {
            if (reducedMotion) carouselState.scrollToItem(idx) else carouselState.animateScrollToItem(idx)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 顶部状态栏。
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f, fill = false),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onFinishBackToVault) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回仓库",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                val titleText = when {
                    !isEngineFinished -> "正在校验"
                    verifyState.stage == VerifyStage.CANCELLED -> "完整性校验已取消"
                    verifyState.hasDamaged -> "发现归档内容损坏"
                    verifyState.hasUnconfirmed -> "部分归档未能确认"
                    verifyState.totalCount == 0 || verifyState.passedIds.size < verifyState.totalCount -> "校验未完成"
                    verifyState.dependencyWarningCount > 0 -> "文件通过·依赖需核查"
                    else -> "文件校验全部通过"
                }
                AnimatedContent(
                    targetState = titleText,
                    // 关闭尺寸裁剪以防垂直滚动切换时裁剪文字上下边缘。
                    transitionSpec = {
                        MotionTokens.metricTickerSpec(
                            forward = true,
                            reducedMotion = reducedMotion
                        ).using(SizeTransform(clip = false))
                    },
                    contentAlignment = Alignment.CenterStart,
                    label = "verifyStageTitle"
                ) { text ->
                    Text(
                        text = text,
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            val inspectedText = "已质检 ${verifyState.finishedCount}/${batchArchives.size}"
            AnimatedContent(
                targetState = inspectedText,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                contentAlignment = Alignment.CenterEnd,
                label = "verifyInspectedChip"
            ) { text ->
                CartoonChip(
                    text = text,
                    icon = Icons.Rounded.VerifiedUser,
                    containerColor = semantics.cyanContainer,
                    contentColor = semantics.onCyanContainer
                )
            }
        }

        // 1. 顶部待校验归档队列轮播（含蓝青色 X 光扫描条与通过/未通过徽标）。
        if (batchArchives.isNotEmpty()) {
            LazyRow(
                state = carouselState,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 2.dp)
            ) {
                items(
                    items = batchArchives,
                    key = { it.id }
                ) { archive ->
                    val isPassed = archive.id in verifyState.passedIds
                    val issue = verifyState.issues[archive.id]
                        ?: VerifyIssue.UNREADABLE.takeIf { archive.id in unconfirmedIds }
                    val isCurrent = !isVisuallyFinished && !isCancelledEnd && highlightId == archive.id
                    val progressPercent = verifyState.activeFractions[archive.id]
                        ?.takeIf { !isEngineFinished && !isPassed && issue == null }
                        ?.let { (it.coerceIn(0f, 1f) * 100f).toInt() } ?: -1
                    VerifyQueueCard(
                        archive = archive,
                        isCurrent = isCurrent,
                        progressPercent = progressPercent,
                        isPassed = isPassed,
                        issue = issue,
                        isBatchFinished = isEngineFinished,
                        reducedMotion = reducedMotion
                    )
                }
            }
        }

        // 2. 中央全尺寸 2.5D X 光质检流水线舞台 + 跳过动画悬浮胶囊。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            BackupStageCanvas(
                direction = ChoreographyDirection.VERIFY,
                items = choreographyItems,
                completedKeys = verifyState.passedIds,
                failedKeys = damagedIds,
                neutralTerminalKeys = unconfirmedIds,
                liveChunkIndex = (visualFraction.coerceIn(0f, 1f) * 64).toInt(),
                liveActiveKey = highlightId,
                isEngineFinished = isEngineFinished,
                skipAnimation = skipAnimation || isCancelledEnd || hasUnfinished,
                showBatchResult = !isCancelledEnd && !hasUnfinished &&
                    verifyState.dependencyWarningCount == 0 && verifyState.persistWarning.isNullOrBlank(),
                statusMessage = verifyState.message,
                onVisualStateChanged = { key, _, done ->
                    visualActiveId = key
                    isVisuallyFinished = done
                },
                modifier = Modifier.fillMaxSize()
            )

            // 后台已全部完成校验但质检动画仍在收尾时，提供一键跳过动画胶囊。
            androidx.compose.animation.AnimatedVisibility(
                visible = isEngineFinished && !isVisuallyFinished && !skipAnimation &&
                    !reducedMotion && !isCancelledEnd && !hasUnfinished,
                enter = stageSkipChipEnter(reducedMotion = reducedMotion),
                exit = stageSkipChipExit(reducedMotion = reducedMotion),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            ) {
                CartoonChip(
                    text = "跳过收尾动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.LaserCyan,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true }
                )
            }
        }

        // 3. 底部实时通过/未通过统计胶囊与操作按钮区。
        val fallbackTotal = remember(batchArchives) {
            batchArchives.sumOf { it.archiveSizeBytes }
        }
        val displayTotal = if (verifyState.totalBytes > 0L) verifyState.totalBytes else fallbackTotal
        val displayVerified = verifyState.bytesVerified.coerceAtLeast(0L)

        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 实时通过 / 未通过统计胶囊行。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val passedCount = verifyState.passedIds.size
                    val hasDamaged = verifyState.hasDamaged
                    val hasUnconfirmed = verifyState.hasUnconfirmed
                    val statusChipText = when {
                        hasDamaged && hasUnconfirmed -> "损坏 ${verifyState.damagedCount} · 待确认 ${verifyState.unconfirmedCount}"
                        hasDamaged -> "损坏 ${verifyState.damagedCount}"
                        verifyState.authFailedCount > 0 && verifyState.unreadableCount == 0 ->
                            "认证失败 ${verifyState.authFailedCount}"
                        verifyState.unreadableCount > 0 && verifyState.authFailedCount == 0 ->
                            "读取失败 ${verifyState.unreadableCount}"
                        hasUnconfirmed -> "待确认 ${verifyState.unconfirmedCount}"
                        isEngineFinished && verifyState.pendingOrSkippedCount > 0 ->
                            "未检 ${verifyState.pendingOrSkippedCount}"
                        else -> "异常 0"
                    }
                    val statusChipIcon = when {
                        !hasDamaged && verifyState.authFailedCount > 0 && verifyState.unreadableCount == 0 ->
                            Icons.Rounded.Lock
                        else -> Icons.Rounded.Error
                    }
                    val corruptedTargetBg = when {
                        hasDamaged -> MaterialTheme.colorScheme.errorContainer
                        hasUnconfirmed -> semantics.accentContainer
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    val corruptedTargetFg = when {
                        hasDamaged -> MaterialTheme.colorScheme.onErrorContainer
                        hasUnconfirmed -> semantics.onAccentContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val corruptedBg by animateColorAsState(
                        targetValue = corruptedTargetBg,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "verifyCorruptedChipBg"
                    )
                    val corruptedFg by animateColorAsState(
                        targetValue = corruptedTargetFg,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "verifyCorruptedChipFg"
                    )
                    AnimatedContent(
                        targetState = "通过 $passedCount",
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                        label = "verifyPassedChip"
                    ) { text ->
                        CartoonChip(
                            text = text,
                            icon = Icons.Rounded.CheckCircle,
                            containerColor = semantics.successContainer,
                            contentColor = semantics.onSuccessContainer
                        )
                    }
                    AnimatedContent(
                        targetState = statusChipText,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                        label = "verifyCorruptedChip"
                    ) { text ->
                        CartoonChip(
                            text = text,
                            icon = statusChipIcon,
                            containerColor = corruptedBg,
                            contentColor = corruptedFg
                        )
                    }
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        VerifyStatColumn(
                            label = "已校验 / 总计",
                            verifiedBytes = displayVerified,
                            totalBytes = displayTotal
                        )
                    }
                }

                AnimatedVisibility(
                    visible = verifyState.message.isNotBlank(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val displayMessage = verifyState.message.ifBlank { lastNonBlankMessage } +
                        if (verifyState.isRunning && verifyState.speedBytesPerSec > 0) {
                            " · ${formatBytes(verifyState.speedBytesPerSec)}/s"
                        } else ""
                    val targetMessageColor = when {
                        verifyState.hasDamaged || !verifyState.persistWarning.isNullOrBlank() ->
                            MaterialTheme.colorScheme.error
                        isEngineFinished && verifyState.stage == VerifyStage.COMPLETED &&
                            verifyState.allFilesPassed && verifyState.dependencyWarningCount == 0 ->
                            semantics.onSuccessContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val messageColor by animateColorAsState(
                        targetValue = targetMessageColor,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "verifyStatusColor"
                    )
                    Text(
                        text = displayMessage,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = messageColor,
                            fontWeight = if (isEngineFinished) FontWeight.Bold else FontWeight.Normal
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                AnimatedContent(
                    targetState = isEngineFinished,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                    label = "verifyBottomActions"
                ) { finished ->
                    if (!finished) {
                        CartoonButton(
                            text = "取消剩余校验",
                            leadingIcon = Icons.Rounded.Close,
                            containerColor = CrateColors.DangerRed,
                            contentColor = Color.White,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = onCancelVerify
                        )
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CartoonButton(
                                text = "返回首页",
                                leadingIcon = Icons.Rounded.Home,
                                containerColor = CrateColors.KraftPaperSurface,
                                modifier = Modifier.weight(1f),
                                onClick = onFinishGoHome
                            )
                            CartoonButton(
                                text = "返回仓库",
                                leadingIcon = Icons.Rounded.Archive,
                                containerColor = CrateColors.LaserCyan,
                                contentColor = CrateColors.InkOutline,
                                modifier = Modifier.weight(1f),
                                onClick = onFinishBackToVault
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 质检舞台顶部待校验队列中的单个归档卡片（带蓝青色 X 光扫频光束与通过/未通过角标）。
 *
 * 严格区分“文件完好”“单文件完好（增量）”“内容损坏”“认证失败”“读取失败”与未检出的“待校验”状态，
 * 避免将被跳过或未能确认的归档误显示为校验通过。
 *
 * @param archive 归档记录元数据。
 * @param isCurrent 是否为单队列正在演示的归档，只有该卡片播放 X 光扫频。
 * @param progressPercent 当前归档的整数百分比（`0..100`），非运行项为 `-1`。
 * @param isPassed 后端是否已判定单文件校验通过。
 * @param issue 仅明确损坏使用红章，认证与读取失败显示对应提示。
 * @param isBatchFinished 整批校验引擎是否已结束，用于将未执行项标注为待校验。
 * @param reducedMotion 系统或用户是否关闭动效。
 */
@Composable
private fun VerifyQueueCard(
    archive: ArchiveRecord,
    isCurrent: Boolean,
    progressPercent: Int,
    isPassed: Boolean,
    issue: VerifyIssue?,
    isBatchFinished: Boolean,
    reducedMotion: Boolean
) {
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    // 仅当前扫描项且未开启减弱动效时启用无限扫频，避免静止卡片或无障碍模式下消耗帧回调。
    val scanProgress = if (isCurrent && !reducedMotion) {
        val transition = rememberInfiniteTransition(label = "verifyXrayScan")
        val value by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 820, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "verifyBeamY"
        )
        value
    } else 0f
    val issueColor = when (issue) {
        VerifyIssue.DAMAGED -> CrateColors.DangerRed
        VerifyIssue.AUTHENTICATION -> CrateColors.TapeAmberDark
        else -> CrateColors.TapeAmber
    }

    val semantics = LocalCrateSemanticColors.current
    val scheme = MaterialTheme.colorScheme
    // 先解析为四态不透明语义色再做颜色插值，避免中间帧绕过 CartoonCard 的深浅色映射引发闪白。
    val currentCardBg = if (semantics.cyanContainer.alpha < 0.9f) {
        scheme.primaryContainer.copy(alpha = 0.52f).compositeOver(scheme.surfaceContainerLow)
    } else {
        semantics.cyanContainer
    }
    val targetBg = when {
        isCurrent -> currentCardBg
        issue == VerifyIssue.DAMAGED -> scheme.errorContainer
        isPassed -> semantics.successContainer
        else -> scheme.surfaceContainerLow
    }
    val targetBorderColor = when {
        isCurrent -> CrateColors.LaserCyan
        issue != null -> issueColor
        isPassed -> CrateColors.StampGreen
        else -> semantics.borderColor
    }
    val bg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = colorSpec,
        label = "verifyCardBg"
    )
    val borderColor by animateColorAsState(
        targetValue = targetBorderColor,
        animationSpec = colorSpec,
        label = "verifyCardBorder"
    )

    CartoonCard(
        modifier = Modifier
            .width(96.dp)
            .height(100.dp),
        containerColor = bg,
        borderColor = borderColor,
        cornerRadius = 15.dp,
        shadowOffset = 2.dp,
        contentPadding = PaddingValues(6.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawWithContent {
                    drawContent()
                    if (isCurrent && !reducedMotion) {
                        val beamY = size.height * scanProgress
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    CrateColors.LaserCyan.copy(alpha = 0.50f),
                                    Color.Transparent
                                ),
                                startY = (beamY - 16f).coerceAtLeast(0f),
                                endY = (beamY + 16f).coerceAtMost(size.height)
                            )
                        )
                        drawLine(
                            color = CrateColors.LaserCyan,
                            start = Offset(0f, beamY),
                            end = Offset(size.width, beamY),
                            strokeWidth = 3f
                        )
                    }
                }
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                AppIconImage(
                    packageName = archive.packageName,
                    contentDescription = archive.appName,
                    size = 42.dp
                )
                Text(
                    text = archive.appName,
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        issue != null -> issue.label
                        progressPercent >= 0 -> "校验中 $progressPercent%"
                        isPassed -> if (archive.isIncremental) "单文件完好" else "文件完好"
                        isBatchFinished -> "待校验"
                        archive.isExtendedData -> archive.extendedDataType?.label ?: "扩展数据"
                        else -> formatBytes(archive.archiveSizeBytes)
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // 拆分为互斥可见性动画，避免通过/未通过状态切换退场时徽章颜色闪烁。
            AnimatedVisibility(
                visible = issue != null,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(issueColor)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (issue) {
                            VerifyIssue.DAMAGED -> Icons.Rounded.Close
                            VerifyIssue.AUTHENTICATION -> Icons.Rounded.Lock
                            else -> Icons.Rounded.Error
                        },
                        contentDescription = issue?.label,
                        tint = if (issue == VerifyIssue.DAMAGED) Color.White else CrateColors.InkOutline,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
            AnimatedVisibility(
                visible = isPassed && issue == null,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(CrateColors.StampGreen)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CheckCircle,
                        contentDescription = "校验通过",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

/**
 * 质检舞台底部单列指标展示组件（数值变化采用垂直滚动过渡）。
 *
 * @param label 指标标题。
 * @param verifiedBytes 已校验字节数。
 * @param totalBytes 待校验总字节数。
 */
@Composable
private fun VerifyStatColumn(
    label: String,
    verifiedBytes: Long,
    totalBytes: Long
) {
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        RollingCapacityPair(verifiedBytes, totalBytes)
    }
}
