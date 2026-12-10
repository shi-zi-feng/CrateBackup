package io.cratebackup.app.ui.screens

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
    val batchArchives = remember(verifyState.targetArchives, verifyState.currentArchive) {
        if (verifyState.targetArchives.isNotEmpty()) {
            verifyState.targetArchives
        } else {
            listOfNotNull(verifyState.currentArchive)
        }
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

    val carouselState = rememberLazyListState()
    val highlightId = visualActiveId ?: verifyState.currentArchive?.id
    val semantics = LocalCrateSemanticColors.current

    // 自动平滑滚动至当前视觉 X 光质检中的归档卡片。
    LaunchedEffect(highlightId, batchArchives) {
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onFinishBackToVault) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "返回仓库",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Text(
                    text = when {
                        !isEngineFinished -> "BLAKE3 X 光质检中"
                        verifyState.stage == VerifyStage.CANCELLED -> "完整性校验已取消"
                        verifyState.corruptedIds.isNotEmpty() -> "发现损坏归档"
                        else -> "完整性校验全部通过"
                    },
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black)
                )
            }
            CartoonChip(
                text = "已质检 ${visualCompletedCount.coerceAtMost(batchArchives.size)}/${batchArchives.size}",
                icon = Icons.Rounded.VerifiedUser,
                containerColor = semantics.cyanContainer,
                contentColor = semantics.onCyanContainer
            )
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
            if (isEngineFinished && !isVisuallyFinished && !skipAnimation) {
                CartoonChip(
                    text = "后台已全部校验 · 跳过动画",
                    icon = Icons.Rounded.FastForward,
                    containerColor = CrateColors.LaserCyan,
                    contentColor = CrateColors.InkOutline,
                    onClick = { skipAnimation = true },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(12.dp)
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
                    CartoonChip(
                        text = "通过 ${verifyState.passedIds.size}",
                        icon = Icons.Rounded.CheckCircle,
                        containerColor = semantics.successContainer,
                        contentColor = semantics.onSuccessContainer
                    )
                    CartoonChip(
                        text = "损坏 ${verifyState.corruptedIds.size}",
                        icon = Icons.Rounded.Error,
                        containerColor = if (verifyState.corruptedIds.isNotEmpty()) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                        contentColor = if (verifyState.corruptedIds.isNotEmpty()) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        VerifyStatColumn(
                            label = "已校验 / 总计",
                            value = "${formatBytes(displayVerified)} / ${formatBytes(displayTotal)}"
                        )
                    }
                }

                if (verifyState.message.isNotBlank()) {
                    Text(
                        text = verifyState.message,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = when {
                                verifyState.corruptedIds.isNotEmpty() -> MaterialTheme.colorScheme.error
                                isEngineFinished && verifyState.stage == VerifyStage.COMPLETED -> semantics.onSuccessContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            fontWeight = if (isEngineFinished) FontWeight.Bold else FontWeight.Normal
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!isEngineFinished) {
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
    // 仅当前扫描项启用无限扫频动画，避免队列其余静止卡片消耗帧回调。
    val scanProgress = if (isCurrent) {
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
    val bg = when {
        isCurrent -> semantics.cyanContainer
        isCorrupted -> CrateColors.DangerRedLight
        isPassed -> CrateColors.StampGreenLight
        else -> CrateColors.CreamCard
    }
    val borderColor = when {
        isCurrent -> CrateColors.LaserCyan
        isCorrupted -> CrateColors.DangerRed
        isPassed -> CrateColors.StampGreen
        else -> semantics.borderColor
    }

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
                    if (isCurrent) {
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

            if (isPassed || isCorrupted) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp)
                        .clip(CircleShape)
                        .background(if (isCorrupted) CrateColors.DangerRed else CrateColors.StampGreen)
                        .border(1.5.dp, semantics.borderColor, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isCorrupted) Icons.Rounded.Close else Icons.Rounded.CheckCircle,
                        contentDescription = if (isCorrupted) "已损坏" else "校验通过",
                        tint = Color.White,
                        modifier = Modifier.size(11.dp)
                    )
                }
            }
        }
    }
}

/**
 * 质检舞台底部单列指标展示组件。
 *
 * @param label 指标标题。
 * @param value 指标数值。
 */
@Composable
private fun VerifyStatColumn(
    label: String,
    value: String
) {
    Column(horizontalAlignment = Alignment.End) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge.copy(
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.ExtraBold
            )
        )
    }
}
