package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupSession
import io.cratebackup.app.domain.RestoreScope
import io.cratebackup.app.domain.RestoreScopeStats
import io.cratebackup.app.domain.RestoreScopeSummary
import io.cratebackup.app.domain.buildRestoreScopeSummary
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled

/**
 * 三步式专项恢复向导的顶部步骤指示条（供第 2 步「选择恢复范围」与第 3 步「细选恢复明细」复用）。
 *
 * 完整适配四态主题（卡通纸箱工坊浅/深色、Material Design 3 浅/深色）：
 * - 已完成步骤显示实心勾选圆点（✓）；
 * - 当前步骤显示主题强调高亮圆点（●）；
 * - 待进行步骤显示弱化描边编号。
 *
 * @param currentStep 当前所处步骤编号（`2` 表示选范围，`3` 表示选明细）。
 * @param modifier 外部布局修饰符。
 * @param onClickStep2 可选点击第 2 步回退回调（仅在 `currentStep == 3` 且提供回调时生效）。
 */
@Composable
fun RestoreWizardStepBar(
    currentStep: Int,
    modifier: Modifier = Modifier,
    onClickStep2: (() -> Unit)? = null
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val reducedMotion = rememberReducedMotionEnabled()
    val containerShape = RoundedCornerShape(if (isMd3) 16.dp else 14.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        shape = containerShape,
        color = scheme.surfaceContainerLow,
        border = if (isMd3) {
            BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.6f))
        } else {
            BorderStroke(1.5.dp, semantics.borderColor)
        }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            WizardStepNode(
                stepNumber = 1,
                label = "选批次",
                completed = currentStep > 1,
                active = currentStep == 1,
                reducedMotion = reducedMotion,
                onClick = null
            )
            WizardStepConnector(completed = currentStep > 1, reducedMotion = reducedMotion)
            WizardStepNode(
                stepNumber = 2,
                label = "选范围",
                completed = currentStep > 2,
                active = currentStep == 2,
                reducedMotion = reducedMotion,
                onClick = if (currentStep == 3) onClickStep2 else null
            )
            WizardStepConnector(completed = currentStep > 2, reducedMotion = reducedMotion)
            WizardStepNode(
                stepNumber = 3,
                label = "选明细",
                completed = currentStep > 3,
                active = currentStep == 3,
                reducedMotion = reducedMotion,
                onClick = null
            )
        }
    }
}

/**
 * 步骤进度条中的单个步骤节点（圆点 + 中文标签）。
 *
 * @param stepNumber 步骤序号（1..3）。
 * @param label 步骤中文名称。
 * @param completed 是否已完成。
 * @param active 是否为当前激活步骤。
 * @param reducedMotion 是否开启减弱动效。
 * @param onClick 可选点击回调（用于在第 3 步快速回到第 2 步重选范围）。
 */
@Composable
private fun WizardStepNode(
    stepNumber: Int,
    label: String,
    completed: Boolean,
    active: Boolean,
    reducedMotion: Boolean,
    onClick: (() -> Unit)?
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    val badgeBg by animateColorAsState(
        targetValue = when {
            completed -> semantics.successContainer
            active -> semantics.accentContainer
            else -> scheme.surfaceContainerHigh
        },
        animationSpec = colorSpec,
        label = "wizardStepBadgeBg"
    )
    val badgeFg by animateColorAsState(
        targetValue = when {
            completed -> semantics.onSuccessContainer
            active -> semantics.onAccentContainer
            else -> scheme.onSurfaceVariant
        },
        animationSpec = colorSpec,
        label = "wizardStepBadgeFg"
    )
    val badgeBorder by animateColorAsState(
        targetValue = if (active || completed) badgeFg.copy(alpha = 0.55f) else scheme.outlineVariant,
        animationSpec = colorSpec,
        label = "wizardStepBadgeBorder"
    )
    val textColor by animateColorAsState(
        targetValue = when {
            active -> scheme.onSurface
            completed -> scheme.onSurface
            else -> scheme.onSurfaceVariant
        },
        animationSpec = colorSpec,
        label = "wizardStepLabelColor"
    )

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(badgeBg)
                .border(
                    width = 1.dp,
                    color = badgeBorder,
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            AnimatedContent(
                targetState = completed,
                transitionSpec = {
                    MotionTokens.badgePopEnter(reducedMotion) togetherWith
                        MotionTokens.badgePopExit(reducedMotion)
                },
                label = "wizardStepIconState"
            ) { isCompleted ->
                if (isCompleted) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "$label 已完成",
                        tint = badgeFg,
                        modifier = Modifier.size(13.dp)
                    )
                } else {
                    Text(
                        text = stepNumber.toString(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            color = badgeFg,
                            fontWeight = FontWeight.Black
                        )
                    )
                }
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                color = textColor,
                fontWeight = if (active) FontWeight.ExtraBold else FontWeight.SemiBold
            ),
            maxLines = 1
        )
    }
}

/**
 * 步骤节点之间的水平连接线。
 *
 * @param completed 左侧步骤是否已完成（已完成时采用强调色高亮）。
 * @param reducedMotion 是否开启减弱动效。
 */
@Composable
private fun WizardStepConnector(
    completed: Boolean,
    reducedMotion: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val lineColor by animateColorAsState(
        targetValue = if (completed) scheme.primary.copy(alpha = 0.7f) else scheme.outlineVariant.copy(alpha = 0.5f),
        animationSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion),
        label = "wizardStepConnectorColor"
    )
    Box(
        modifier = Modifier
            .width(18.dp)
            .height(2.dp)
            .clip(RoundedCornerShape(1.dp))
            .background(lineColor)
    )
}

/**
 * 三步式专项恢复向导第 2 步「选择恢复范围」页面。
 *
 * 展示当前选中备份批次的四张大视觉分类卡片：
 * 1. 「全部恢复」（应用 + 相册照片视频 + 其他扩展数据）
 * 2. 「仅恢复应用」（仅选该批次中的应用归档）
 * 3. 「仅恢复相册照片与视频」（无媒体归档时自动置灰并提示）
 * 4. 「仅恢复其他扩展数据」（联系人/短信/通话记录/Wi-Fi/桌面布局/笔记/录音，无则置灰提示）
 *
 * 点击任意可用卡片后立即进入第 3 步 [RestoreSelectionScreen] 并按所选范围预过滤与预选。
 *
 * @param session 当前选定的历史备份批次快照（若尚未加载或已被删除则为空态提示）。
 * @param onNavigateBack 返回第 1 步纸箱仓库批次列表回调。
 * @param onSelectScope 用户选定恢复范围后进入第 3 步明细页的回调。
 */
@Composable
fun RestoreScopeScreen(
    session: BackupSession?,
    onNavigateBack: () -> Unit,
    onSelectScope: (RestoreScope) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotionEnabled()
    val archives = session?.archives.orEmpty()
    val summary = remember(archives) { archives.buildRestoreScopeSummary() }
    val scopeCards = remember(summary) {
        RestoreScope.entries.map { scope -> scope to summary.statsFor(scope) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // 顶部导航栏：返回仓库 + 批次标题与总量摘要。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回仓库",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "选择恢复范围",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (session != null) {
                        "${session.label} · 共 ${summary.totalCount} 项 · ${formatBytes(summary.totalBytes)}"
                    } else {
                        "未找到对应的备份批次"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        // 三步式进度条：1 选批次 ✓ -> 2 选范围 ● -> 3 选明细。
        RestoreWizardStepBar(currentStep = 2)

        AnimatedContent(
            targetState = session == null || archives.isEmpty(),
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            label = "restoreScopeContent"
        ) { isEmpty ->
            if (isEmpty) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    CartoonCard(
                        modifier = Modifier.padding(24.dp),
                        containerColor = CrateColors.KraftPaperSurface
                    ) {
                        Text(
                            text = "该备份批次中暂无可恢复的归档记录，请返回选择其他批次。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    item(key = "scope_intro", contentType = "intro") {
                        Text(
                            text = "请选择本次要恢复的内容类型，点击后可在下一步精细勾选具体条目：",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 2.dp)
                        )
                    }

                    items(
                        items = scopeCards,
                        key = { (scope, _) -> scope.name },
                        contentType = { "scope_card" }
                    ) { (scope, stats) ->
                        RestoreScopeOptionCard(
                            scope = scope,
                            stats = stats,
                            summary = summary,
                            onClick = { onSelectScope(scope) }
                        )
                    }

                    item(key = "scope_bottom_spacer", contentType = "spacer") {
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                }
            }
        }
    }
}

/**
 * 恢复范围选择页中的单张大视觉分类卡片。
 *
 * 当该分类在当前批次下无可用归档时自动以低对比灰态呈现并禁用点击，
 * 并展示清晰的「本批次暂无此类归档」提示文案。
 *
 * @param scope 恢复范围枚举。
 * @param stats 该范围的数量与体积统计。
 * @param summary 批次完整汇总模型（用于补充扩展数据子类别摘要）。
 * @param onClick 点击可用卡片时的回调。
 */
@Composable
private fun RestoreScopeOptionCard(
    scope: RestoreScope,
    stats: RestoreScopeStats,
    summary: RestoreScopeSummary,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU

    val iconVector: ImageVector = when (scope) {
        RestoreScope.ALL -> Icons.Rounded.Inventory2
        RestoreScope.APPS_ONLY -> Icons.Rounded.Apps
        RestoreScope.MEDIA_ONLY -> Icons.Rounded.PhotoLibrary
        RestoreScope.EXTENDED_ONLY -> Icons.Rounded.Extension
    }
    val (iconBg, iconTint) = when {
        !stats.available -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
        scope == RestoreScope.ALL -> semantics.accentContainer to semantics.onAccentContainer
        scope == RestoreScope.APPS_ONLY -> semantics.successContainer to semantics.onSuccessContainer
        scope == RestoreScope.MEDIA_ONLY -> semantics.cyanContainer to semantics.onCyanContainer
        else -> semantics.violetContainer to semantics.onVioletContainer
    }
    val detailHint = remember(scope, stats, summary) {
        when {
            !stats.available -> when (scope) {
                RestoreScope.MEDIA_ONLY -> "本批次未包含相册照片与视频归档"
                RestoreScope.EXTENDED_ONLY -> "本批次未包含联系人、短信、Wi-Fi 等扩展数据"
                RestoreScope.APPS_ONLY -> "本批次未包含应用程序归档"
                RestoreScope.ALL -> "本批次暂无可恢复归档"
            }

            scope == RestoreScope.EXTENDED_ONLY && summary.extendedTypeCounts.isNotEmpty() -> {
                val labels = summary.extendedTypeCounts.entries.joinToString("、") { (type, count) ->
                    if (count > 1) "${type.label}×$count" else type.label
                }
                "包含：$labels"
            }

            else -> scope.subtitle
        }
    }

    CartoonCard(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (stats.available) 1f else 0.56f)
            .semantics {
                contentDescription = if (stats.available) {
                    "${scope.title}，共 ${stats.itemCount} 项，总计 ${formatBytes(stats.totalBytes)}"
                } else {
                    "${scope.title}，不可用，$detailHint"
                }
            },
        containerColor = if (stats.available) CrateColors.CreamCard else CrateColors.KraftPaperSurface,
        cornerRadius = 20.dp,
        shadowOffset = if (stats.available) 3.dp else 1.5.dp,
        contentPadding = PaddingValues(15.dp),
        onClick = if (stats.available) onClick else null
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(iconBg)
                    .then(
                        if (isMd3) {
                            Modifier
                        } else {
                            Modifier.border(1.5.dp, semantics.borderColor.copy(alpha = 0.7f), RoundedCornerShape(16.dp))
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = iconVector,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(28.dp)
                )
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = scope.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    ScopeCountBadge(
                        text = if (stats.available) "${stats.itemCount} 项" else "无归档",
                        bg = if (stats.available) iconBg else scheme.surfaceContainerHigh,
                        fg = if (stats.available) iconTint else scheme.onSurfaceVariant
                    )
                }

                Text(
                    text = detailHint,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Text(
                    text = if (stats.available) {
                        "预计体积 ${formatBytes(stats.totalBytes)}"
                    } else {
                        "不可选 · 该范围暂无数据"
                    },
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = if (stats.available) scheme.primary else semantics.mutedText,
                        fontWeight = FontWeight.Bold
                    )
                )
            }

            if (stats.available) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = "进入下一步",
                    tint = scheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

/**
 * 范围卡片右上角的轻量条目计数徽章。
 *
 * @param text 展示文本。
 * @param bg 背景填充色。
 * @param fg 文字前景色。
 */
@Composable
private fun ScopeCountBadge(
    text: String,
    bg: Color,
    fg: Color
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .padding(horizontal = 7.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                color = fg,
                fontWeight = FontWeight.ExtraBold
            ),
            maxLines = 1
        )
    }
}
