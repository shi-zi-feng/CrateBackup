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
import io.cratebackup.app.ui.animation.BackupStageCanvas
import io.cratebackup.app.ui.animation.ChoreographyDirection
import io.cratebackup.app.ui.animation.ChoreographyItem
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled

/**
 * 归档完整性校验（BLAKE3 X 光质检）2.5D 纸箱工厂动画舞台界面。
 *
 * 复用与打包/恢复同一套 2.5D 多工位纸箱流水线工厂渲染体系：
 * 1. 顶部横向 `LazyRow` 展示本次待校验归档队列，自动滚动至当前视觉质检项并呈现蓝青色 X 光扫频光束。
 * 2. 中央全尺寸 2.5D 舞台运行 [ChoreographyDirection.VERIFY] 质检流水线：
 *    已封纸箱沿传送带滑入 -> 穿过 BLAKE3 蓝青色 X 光扫描门架（半透明透视内部 4×4×4 体素块逐层校验） ->
 *    校验通过盖绿色「VERIFIED」印章并滑出，损坏则盖红色「CORRUPTED」警示章并分流标记。
 * 3. 底部呈现实时通过/损坏统计胶囊、校验数据量进度，以及「跳过动画」「取消校验」「返回首页 / 返回仓库」操作按钮。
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

    var skipAnimation by remember { mutableStateOf(false) }
    var visualActiveId by remember { mutableStateOf<String?>(null) }
    var visualCompletedCount by remember { mutableIntStateOf(0) }
    var isVisuallyFinished by remember { mutableStateOf(false) }
    var lastNonBlankMessage by remember { mutableStateOf(verifyState.message) }

    val carouselState = rememberLazyListState()
    val highlightId = visualActiveId ?: verifyState.currentArchive?.id
    val semantics = LocalCrateSemanticColors.current
    val reducedMotion = rememberReducedMotionEnabled()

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
            carouselState.animateScrollToItem(index = idx)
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
                    verifyState.corruptedIds.isNotEmpty() -> "发现损坏归档"
                    else -> "完整性校验全部通过"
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
            val inspectedText = "已质检 ${visualCompletedCount.coerceAtMost(batchArchives.size)}/${batchArchives.size}"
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

        // 1. 顶部待校验归档队列轮播（含蓝青色 X 光扫描条与通过/损坏徽标）。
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
                    val isCurrent = !isVisuallyFinished && highlightId == archive.id
                    val isPassed = archive.id in verifyState.passedIds
                    val isCorrupted = archive.id in verifyState.corruptedIds

                    VerifyQueueCard(
                        archive = archive,
                        isCurrent = isCurrent,
                        isPassed = isPassed,
                        isCorrupted = isCorrupted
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
                failedKeys = verifyState.corruptedIds.keys,
                liveChunkIndex = (verifyState.progressFraction * 64f).toInt().coerceIn(0, 64),
                liveActiveKey = verifyState.currentArchive?.id,
                isEngineFinished = isEngineFinished,
                skipAnimation = skipAnimation,
                statusMessage = verifyState.message,
                onVisualStateChanged = { key, doneCount, done ->
                    visualActiveId = key
                    visualCompletedCount = doneCount
                    isVisuallyFinished = done
                },
                modifier = Modifier.fillMaxSize()
            )

            // 后台已全部完成校验但质检动画仍在收尾时，提供一键跳过动画胶囊。
            androidx.compose.animation.AnimatedVisibility(
                visible = isEngineFinished && !isVisuallyFinished && !skipAnimation,
                enter = stageSkipChipEnter(reducedMotion = reducedMotion),
                exit = stageSkipChipExit(reducedMotion = reducedMotion),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
            ) {
                CartoonChip(
                    text = "后台已全部校验 · 跳过动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.LaserCyan,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true }
                )
            }
        }

        // 3. 底部实时通过/损坏统计胶囊与操作按钮区。
        val fallbackTotal = remember(batchArchives) {
            batchArchives.sumOf { it.archiveSizeBytes }
        }
        val displayTotal = if (verifyState.totalBytes > 0L) verifyState.totalBytes else fallbackTotal
        val displayVerified = when {
            verifyState.bytesVerified > 0L -> verifyState.bytesVerified
            isEngineFinished && verifyState.stage == VerifyStage.COMPLETED -> displayTotal
            else -> 0L
        }

        CartoonCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = CrateColors.CreamCard,
            contentPadding = PaddingValues(14.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // 实时通过 / 损坏统计胶囊行。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val passedCount = verifyState.passedIds.size
                    val corruptedCount = verifyState.corruptedIds.size
                    val hasCorrupted = corruptedCount > 0
                    val corruptedTargetBg = if (hasCorrupted) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    val corruptedTargetFg = if (hasCorrupted) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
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
                        targetState = "损坏 $corruptedCount",
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                        label = "verifyCorruptedChip"
                    ) { text ->
                        CartoonChip(
                            text = text,
                            icon = Icons.Rounded.Error,
                            containerColor = corruptedBg,
                            contentColor = corruptedFg
                        )
                    }
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        VerifyStatColumn(
                            label = "已校验 / 总计",
                            value = "${formatBytes(displayVerified)} / ${formatBytes(displayTotal)}"
                        )
                    }
                }

                AnimatedVisibility(
                    visible = verifyState.message.isNotBlank(),
                    enter = MotionTokens.expandCollapseEnter(reducedMotion = reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion = reducedMotion)
                ) {
                    val displayMessage = verifyState.message.ifBlank { lastNonBlankMessage }
                    val targetMessageColor = when {
                        verifyState.corruptedIds.isNotEmpty() -> MaterialTheme.colorScheme.error
                        isEngineFinished && verifyState.stage == VerifyStage.COMPLETED -> semantics.onSuccessContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val messageColor by animateColorAsState(
                        targetValue = targetMessageColor,
                        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
                        label = "verifyStatusColor"
                    )
                    AnimatedContent(
                        targetState = displayMessage,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion = reducedMotion) },
                        label = "verifyStatusText"
                    ) { text ->
                        Text(
                            text = text,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                color = messageColor,
                                fontWeight = if (isEngineFinished) FontWeight.Bold else FontWeight.Normal
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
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
 * 质检舞台顶部待校验队列中的单个归档卡片（带蓝青色 X 光扫频光束与通过/损坏角标）。
 *
 * @param archive 归档记录元数据。
 * @param isCurrent 是否为当前正在 X 光扫描的归档。
 * @param isPassed 后端是否已判定校验通过。
 * @param isCorrupted 后端是否已判定损坏。
 */
@Composable
private fun VerifyQueueCard(
    archive: ArchiveRecord,
    isCurrent: Boolean,
    isPassed: Boolean,
    isCorrupted: Boolean
) {
    val reducedMotion = rememberReducedMotionEnabled()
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
    } else {
        0f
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
        isCorrupted -> scheme.errorContainer
        isPassed -> semantics.successContainer
        else -> scheme.surfaceContainerLow
    }
    val targetBorderColor = when {
        isCurrent -> CrateColors.LaserCyan
        isCorrupted -> CrateColors.DangerRed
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

            // 拆分为互斥可见性动画，避免通过/损坏状态切换退场时徽章颜色闪烁。
            AnimatedVisibility(
                visible = isCorrupted,
                enter = MotionTokens.badgePopEnter(reducedMotion = reducedMotion),
                exit = MotionTokens.badgePopExit(reducedMotion = reducedMotion),
                modifier = Modifier.align(Alignment.TopEnd)
            ) {
                Box(
                    modifier = Modifier
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(CrateColors.DangerRed)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "已损坏",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
            AnimatedVisibility(
                visible = isPassed && !isCorrupted,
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
 * @param value 指标数值。
 */
@Composable
private fun VerifyStatColumn(
    label: String,
    value: String
) {
    val reducedMotion = rememberReducedMotionEnabled()
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        AnimatedContent(
            targetState = value,
            transitionSpec = {
                MotionTokens.metricTickerSpec(
                    forward = true,
                    reducedMotion = reducedMotion
                ).using(SizeTransform(clip = false))
            },
            contentAlignment = Alignment.CenterEnd,
            label = "verifyStatValue"
        ) { text ->
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.ExtraBold
                )
            )
        }
    }
}
