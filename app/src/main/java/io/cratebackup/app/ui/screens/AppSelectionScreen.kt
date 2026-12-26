package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppCategory
import io.cratebackup.app.domain.AppItem
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.StickyFilterToolbar
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 判断应用是否命中指定分类筛选条件。
 */
private fun matchesPickerCategory(app: AppItem, category: AppCategory): Boolean = when (category) {
    AppCategory.ALL -> true
    AppCategory.USER -> !app.isSystemApp && !app.isClonedApp
    AppCategory.CLONED -> app.isClonedApp
    AppCategory.SYSTEM -> app.isSystemApp
}

/**
 * 返回紧凑分类短标签，避免顶部栏冗长拥挤。
 */
private fun compactCategoryLabel(category: AppCategory, count: Int): String {
    val shortName = when (category) {
        AppCategory.ALL -> "全部"
        AppCategory.USER -> "用户"
        AppCategory.CLONED -> "分身"
        AppCategory.SYSTEM -> "系统"
    }
    return if (count > 0) "$shortName $count" else shortName
}

/**
 * 面向千级应用列表零卡顿优化的清爽竖版应用多选页面。
 *
 * 视觉与交互亮点：
 * - 顶部精简为 **单一紧凑工具行**：分类胶囊（全部/用户/分身/系统）+ 1 枚「筛选排序」按钮 + 1 枚「全选/清空」按钮。
 * - 点击「筛选排序」滑出平滑的 `ModalBottomSheet`，集中提供按大小/名称排序、升降序、批量设置本体/数据与智能增量备份开关。
 * - 搜索栏采用弹簧展开/收起过渡与清除按钮缩放动画；列表项支持 `Modifier.animateItem()` 排序平滑滑移。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回首页回调。
 * @param onSelectCategory 切换分类筛选回调。
 * @param onUpdateSortField 切换排序字段（按大小/按名称）回调。
 * @param onUpdateSortDirection 切换排序方向（降序/升序）回调。
 * @param onSearchQueryChange 更新搜索词回调。
 * @param onToggleApp 按 `app.appKey` 切换单个应用勾选状态回调。
 * @param onToggleAppApk 切换单个应用「本体」备份开关回调。
 * @param onToggleAppData 切换单个应用「数据」备份开关回调。
 * @param onApplyScopeToVisible 一键对当前可见应用批量设置本体/数据范围回调。
 * @param onUpdateIncrementalEnabled 切换智能增量备份开关回调。
 * @param onSelectAllVisible 全选当前分类及搜索条件下可见应用回调。
 * @param onClearSelection 清空已选应用回调。
 * @param onRefreshApps 重新扫描应用列表回调。
 * @param onNextStepToExtended 进入备份第 2 步「选择扩展数据（可选）」回调。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppSelectionScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onSelectCategory: (AppCategory) -> Unit,
    onUpdateSortField: (AppSortField) -> Unit,
    onUpdateSortDirection: (SortDirection) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleApp: (String) -> Unit,
    onToggleAppApk: (String) -> Unit,
    onToggleAppData: (String) -> Unit,
    onApplyScopeToVisible: (includeApk: Boolean, includeData: Boolean) -> Unit,
    onUpdateIncrementalEnabled: (Boolean) -> Unit,
    onSelectAllVisible: () -> Unit,
    onClearSelection: () -> Unit,
    onRefreshApps: () -> Unit,
    onNextStepToExtended: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isRootMode = uiState.settings.mode == BackupMode.ROOT
    val reducedMotion = rememberReducedMotionEnabled()

    var searchExpanded by remember { mutableStateOf(uiState.searchQuery.isNotEmpty()) }
    var showFilterSheet by remember { mutableStateOf(false) }

    val latestState by rememberUpdatedState(uiState)

    val categoryCounts by remember {
        derivedStateOf {
            val all = latestState.apps
            AppCategory.entries.associateWith { category ->
                all.count { matchesPickerCategory(it, category) }
            }
        }
    }

    val filteredAndSortedApps by remember {
        derivedStateOf {
            val state = latestState
            val q = state.searchQuery.trim()
            val filtered = state.apps.filter { app ->
                matchesPickerCategory(app, state.selectedCategory) && (
                    q.isEmpty() ||
                        app.appName.contains(q, ignoreCase = true) ||
                        app.packageName.contains(q, ignoreCase = true) ||
                        app.userLabel.contains(q, ignoreCase = true)
                    )
            }
            when (state.sortField) {
                AppSortField.SIZE -> {
                    if (state.sortDirection == SortDirection.DESC) {
                        filtered.sortedByDescending {
                            it.apkSizeBytes.coerceAtLeast(0L) + it.dataSizeBytes.coerceAtLeast(0L)
                        }
                    } else {
                        filtered.sortedBy {
                            it.apkSizeBytes.coerceAtLeast(0L) + it.dataSizeBytes.coerceAtLeast(0L)
                        }
                    }
                }

                AppSortField.NAME -> {
                    if (state.sortDirection == SortDirection.DESC) {
                        filtered.sortedByDescending { it.appName.lowercase() }
                    } else {
                        filtered.sortedBy { it.appName.lowercase() }
                    }
                }
            }
        }
    }

    val allVisibleSelected by remember {
        derivedStateOf {
            val visible = filteredAndSortedApps
            visible.isNotEmpty() && visible.all { it.appKey in latestState.selectedPackages }
        }
    }

    val selectedEstimatedBytes by remember {
        derivedStateOf {
            val state = latestState
            var total = 0L
            for (app in state.apps) {
                if (app.appKey in state.selectedPackages) {
                    val scope = state.scopeFor(app.appKey)
                    if (scope.includeApk) total += app.apkSizeBytes.coerceAtLeast(0L)
                    if (scope.includeData && app.dataSizeBytes > 0L) total += app.dataSizeBytes
                }
            }
            total
        }
    }

    val isMeasuringAnyData by remember {
        derivedStateOf { latestState.apps.any { it.dataSizeBytes < 0L } }
    }

    // 筛选、排序与批量策略底部弹窗。
    if (showFilterSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showFilterSheet = false },
            sheetState = sheetState,
            containerColor = scheme.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = "筛选与排序",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onSurface,
                        fontWeight = FontWeight.Black
                    )
                )

                // 排序方式 + 升降序。
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("排序方式", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSortField.entries.forEach { field ->
                            CartoonButton(
                                text = field.label,
                                containerColor = if (uiState.sortField == field) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { onUpdateSortField(field) }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SortDirection.entries.forEach { dir ->
                            val label = if (dir == SortDirection.DESC) "降序 ↓" else "升序 ↑"
                            CartoonButton(
                                text = label,
                                containerColor = if (uiState.sortDirection == dir) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { onUpdateSortDirection(dir) }
                            )
                        }
                    }
                }

                // 批量备份内容预设。
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("批量设置当前列表备份内容", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CartoonButton(
                            text = "本体 + 数据",
                            containerColor = CrateColors.StampGreenLight,
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = { onApplyScopeToVisible(true, true) }
                        )
                        CartoonButton(
                            text = "仅数据",
                            containerColor = CrateColors.KraftPaperSurface,
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = { onApplyScopeToVisible(false, true) }
                        )
                        CartoonButton(
                            text = "仅本体",
                            containerColor = CrateColors.KraftPaperSurface,
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = { onApplyScopeToVisible(true, false) }
                        )
                    }
                }

                // 智能增量备份开关。
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "智能增量备份",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = scheme.onSurface
                        )
                        Text(
                            text = "仅备份发生变动的文件，大幅缩短二次备份耗时",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = uiState.settings.incrementalEnabled,
                        onCheckedChange = onUpdateIncrementalEnabled
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
    ) {
        // 1. 顶部导航栏：返回 + 标题 + 搜索切换 + 刷新。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回首页",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "选择备份应用",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    )
                )
                Text(
                    text = if (isMeasuringAnyData) {
                        "正在后台统计应用数据大小..."
                    } else if (isRootMode) {
                        if (uiState.settings.incrementalEnabled) "完整备份 · 智能增量已开启" else "完整备份 · 可单选本体/数据"
                    } else {
                        "轻享备份 · 可单选本体/外部数据"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { searchExpanded = !searchExpanded }) {
                Icon(
                    imageVector = if (searchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                    contentDescription = "搜索应用",
                    tint = scheme.onBackground
                )
            }
            IconButton(
                modifier = Modifier.semantics {
                    // onClearSelection 会清空含筛选条件之外应用在内的全部已选记录，文案须与实际行为一致。
                    contentDescription = if (allVisibleSelected) "清空全部已选" else "全选当前列表"
                },
                enabled = filteredAndSortedApps.isNotEmpty() && !uiState.isLoadingApps,
                onClick = {
                    if (allVisibleSelected) onClearSelection() else onSelectAllVisible()
                }
            ) {
                AppSelectionCheckbox(
                    checked = allVisibleSelected,
                    reducedMotion = reducedMotion
                )
            }
        }

        // 2. 平滑展开/收起搜索输入框。
        AnimatedVisibility(
            visible = searchExpanded,
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = onSearchQueryChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                singleLine = true,
                placeholder = {
                    Text(
                        text = "搜索应用名、包名或分身",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = scheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                },
                trailingIcon = {
                    AnimatedVisibility(
                        visible = uiState.searchQuery.isNotEmpty(),
                        enter = MotionTokens.badgePopEnter(reducedMotion),
                        exit = MotionTokens.badgePopExit(reducedMotion)
                    ) {
                        IconButton(onClick = { onSearchQueryChange("") }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除搜索",
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = scheme.primary,
                    unfocusedBorderColor = scheme.outlineVariant,
                    focusedContainerColor = scheme.surfaceContainerLow,
                    unfocusedContainerColor = scheme.surfaceContainerLow,
                    focusedTextColor = scheme.onSurface,
                    unfocusedTextColor = scheme.onSurface
                )
            )
        }

        // 3. 顶部工具栏：左侧分类胶囊可横向滑动，右侧「筛选」与紧凑「刷新」按钮固定不动。
        val sortTag = buildString {
            append(if (uiState.sortField == AppSortField.SIZE) "大小" else "名称")
            append(if (uiState.sortDirection == SortDirection.DESC) "↓" else "↑")
        }
        StickyFilterToolbar(
            filterLabel = "筛选 $sortTag",
            filterHighlighted = uiState.settings.incrementalEnabled,
            onFilterClick = { showFilterSheet = true },
            onRefreshClick = onRefreshApps
        ) {
            items(
                items = AppCategory.entries,
                key = { it.name }
            ) { category ->
                val count = categoryCounts[category] ?: 0
                val selected = uiState.selectedCategory == category
                CartoonChip(
                    text = compactCategoryLabel(category, count),
                    containerColor = if (selected) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                    onClick = { onSelectCategory(category) }
                )
            }
        }

        // 4. 千级应用高性能竖版列表区域（带状态淡入淡出与排序平滑位移）。
        val listDisplayState = when {
            uiState.isLoadingApps -> 0
            filteredAndSortedApps.isEmpty() -> 1
            else -> 2
        }
        val itemFadeSpec = if (reducedMotion) {
            snap<Float>()
        } else {
            tween<Float>(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing)
        }
        val itemPlacementSpec = if (reducedMotion) snap() else MotionTokens.SmoothPlacementSpring

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            AnimatedContent(
                targetState = listDisplayState,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                contentAlignment = Alignment.Center,
                modifier = Modifier.fillMaxSize(),
                label = "appListDisplayState"
            ) { paneState ->
                when (paneState) {
                    0 -> {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(
                                color = scheme.primary,
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                text = "正在扫描设备应用...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }

                    1 -> {
                        CartoonCard(
                            modifier = Modifier.padding(horizontal = 24.dp),
                            containerColor = CrateColors.KraftPaperSurface
                        ) {
                            Text(
                                text = "当前分类或关键词下暂无匹配应用",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(
                                items = filteredAndSortedApps,
                                key = { it.appKey },
                                contentType = { "app_row" }
                            ) { app ->
                                val scope = uiState.scopeFor(app.appKey)
                                AppSelectionRow(
                                    modifier = Modifier.animateItem(
                                        fadeInSpec = itemFadeSpec,
                                        placementSpec = itemPlacementSpec,
                                        fadeOutSpec = itemFadeSpec
                                    ),
                                    appKey = app.appKey,
                                    appName = app.appName,
                                    packageName = app.packageName,
                                    versionName = app.versionName,
                                    userLabel = app.userLabel,
                                    isCloned = app.isClonedApp,
                                    isSystem = app.isSystemApp,
                                    apkSizeBytes = app.apkSizeBytes,
                                    dataSizeBytes = app.dataSizeBytes,
                                    isSelected = app.appKey in uiState.selectedPackages,
                                    includeApk = scope.includeApk,
                                    includeData = scope.includeData,
                                    reducedMotion = reducedMotion,
                                    onToggleSelect = onToggleApp,
                                    onToggleApk = onToggleAppApk,
                                    onToggleData = onToggleAppData
                                )
                            }
                        }
                    }
                }
            }
        }

        // 5. 底部常驻汇总（带平滑数字过渡）与下一步行动栏。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .then(if (isMd3) Modifier else Modifier.border(width = 1.5.dp, color = semantics.borderColor))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val selectedCount = uiState.selectedPackages.size
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AnimatedContent(
                        targetState = selectedCount,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "selectedCountAnim"
                    ) { count ->
                        Text(
                            text = "已选 $count 个应用",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = scheme.onSurface,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                    AnimatedContent(
                        targetState = selectedEstimatedBytes,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "selectedSizeAnim"
                    ) { bytes ->
                        Text(
                            text = "预估总大小 ${formatBytes(bytes)}",
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = scheme.primary,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }

                AnimatedLabelPrimaryButton(
                    label = if (selectedCount > 0) "下一步 · 扩展数据（已选 $selectedCount 个应用）" else "下一步 · 扩展数据",
                    leadingIcon = Icons.AutoMirrored.Rounded.ArrowForward,
                    reducedMotion = reducedMotion,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onNextStepToExtended
                )
            }
        }
    }
}

/**
 * 面向千级列表零卡顿优化的轻量级扁平应用选择行。
 *
 * 版本号、本体体积开关与数据体积开关统一以胶囊形式排布在 [FlowRow] 中，
 * 避免超长版本号截断或挤占本体与数据大小展示。
 * 选中态仅做轻量颜色插值，不在列表行上挂载按压位移或阴影动画，以保证千级列表滑动帧率。
 *
 * @param modifier 外部布局修饰符（包含 `animateItem`）。
 * @param appKey 多用户唯一应用标识。
 * @param appName 应用显示名。
 * @param packageName 应用包名。
 * @param versionName 应用版本号。
 * @param userLabel 所属分身或用户空间标签。
 * @param isCloned 是否为分身应用。
 * @param isSystem 是否为系统应用。
 * @param apkSizeBytes 安装包本体字节数。
 * @param dataSizeBytes 应用数据字节数（小于 0 表示后台统计中）。
 * @param isSelected 当前应用是否被勾选。
 * @param includeApk 是否包含应用本体。
 * @param includeData 是否包含应用数据。
 * @param reducedMotion 是否启用减弱动效。
 * @param onToggleSelect 切换整行勾选状态回调。
 * @param onToggleApk 切换本体范围回调。
 * @param onToggleData 切换数据范围回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppSelectionRow(
    modifier: Modifier = Modifier,
    appKey: String,
    appName: String,
    packageName: String,
    versionName: String,
    userLabel: String,
    isCloned: Boolean,
    isSystem: Boolean,
    apkSizeBytes: Long,
    dataSizeBytes: Long,
    isSelected: Boolean,
    includeApk: Boolean,
    includeData: Boolean,
    reducedMotion: Boolean,
    onToggleSelect: (String) -> Unit,
    onToggleApk: (String) -> Unit,
    onToggleData: (String) -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    val effectiveSize = (if (includeApk) apkSizeBytes.coerceAtLeast(0L) else 0L) +
        (if (includeData && dataSizeBytes > 0L) dataSizeBytes else 0L)
    val dataSizeText = if (dataSizeBytes < 0L) "统计中..." else formatBytes(dataSizeBytes)

    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_FAST,
        reducedMotion = reducedMotion
    )
    val rowBg by animateColorAsState(
        targetValue = if (isSelected) {
            scheme.primaryContainer.copy(alpha = if (isMd3) 0.55f else 0.42f)
        } else {
            scheme.surfaceContainerLow
        },
        animationSpec = colorSpec,
        label = "appRowBg"
    )
    // MD3 下未选中态保持透明描边，避免切换边框宽度引发内容轻微抖动。
    val rowBorderColor by animateColorAsState(
        targetValue = if (isMd3) {
            if (isSelected) scheme.primary.copy(alpha = 0.6f) else Color.Transparent
        } else {
            semantics.borderColor
        },
        animationSpec = colorSpec,
        label = "appRowBorder"
    )
    val shape = RoundedCornerShape(if (isMd3) 18.dp else 15.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable { onToggleSelect(appKey) },
        shape = shape,
        color = rowBg,
        border = BorderStroke(if (isMd3) 1.2.dp else 1.5.dp, rowBorderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 11.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIconImage(
                packageName = packageName,
                contentDescription = appName,
                size = 44.dp
            )
            Spacer(modifier = Modifier.width(11.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = appName,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isCloned) {
                        FlatTagPill(
                            text = userLabel,
                            bg = semantics.violetContainer,
                            fg = semantics.onVioletContainer
                        )
                    } else if (isSystem) {
                        FlatTagPill(
                            text = "系统",
                            bg = scheme.surfaceContainerHigh,
                            fg = scheme.onSurfaceVariant
                        )
                    }
                }

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    if (versionName.isNotBlank()) {
                        VersionMetaPill(versionText = "v$versionName")
                    }
                    ScopeTogglePill(
                        label = "本体 ${formatBytes(apkSizeBytes)}",
                        checked = includeApk,
                        reducedMotion = reducedMotion,
                        onClick = { onToggleApk(appKey) }
                    )
                    ScopeTogglePill(
                        label = "数据 $dataSizeText",
                        checked = includeData,
                        reducedMotion = reducedMotion,
                        onClick = { onToggleData(appKey) }
                    )
                }
            }

            Spacer(modifier = Modifier.width(8.dp))

            Column(
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = formatBytes(effectiveSize),
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = scheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                AppSelectionCheckbox(
                    checked = isSelected,
                    reducedMotion = reducedMotion
                )
            }
        }
    }
}

/**
 * 应用行与页面全选入口共用同款轻量勾选方框，选中态支持颜色渐变与印章式勾选弹入。
 *
 * @param checked 当前是否勾选。
 * @param reducedMotion 是否启用减弱动效。
 */
@Composable
private fun AppSelectionCheckbox(
    checked: Boolean,
    reducedMotion: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_FAST,
        reducedMotion = reducedMotion
    )
    val checkBg by animateColorAsState(
        targetValue = if (checked) semantics.accentContainer else scheme.background,
        animationSpec = colorSpec,
        label = "appCheckBg"
    )
    val checkBorder by animateColorAsState(
        targetValue = if (checked) scheme.primary else semantics.borderColor,
        animationSpec = colorSpec,
        label = "appCheckBorder"
    )
    val checkShape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(checkShape)
            .background(checkBg)
            .border(
                width = if (isMd3) 1.5.dp else 2.dp,
                color = checkBorder,
                shape = checkShape
            ),
        contentAlignment = Alignment.Center
    ) {
        AnimatedVisibility(
            visible = checked,
            enter = MotionTokens.badgePopEnter(reducedMotion),
            exit = MotionTokens.badgePopExit(reducedMotion)
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "已勾选",
                tint = semantics.onAccentContainer,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * 行内独立「本体 / 数据」微开关胶囊，切换时执行轻量配色插值与勾选图标展开过渡。
 *
 * @param label 胶囊显示文案。
 * @param checked 当前开关是否开启。
 * @param reducedMotion 是否启用减弱动效。
 * @param onClick 点击切换回调。
 */
@Composable
private fun ScopeTogglePill(
    label: String,
    checked: Boolean,
    reducedMotion: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val shape = RoundedCornerShape(7.dp)
    val colorSpec = MotionTokens.colorSpec(
        durationMillis = MotionTokens.DURATION_FAST,
        reducedMotion = reducedMotion
    )
    val targetFg = if (checked) semantics.onSuccessContainer else scheme.onSurfaceVariant
    val bg by animateColorAsState(
        targetValue = if (checked) semantics.successContainer else scheme.surfaceContainerHigh,
        animationSpec = colorSpec,
        label = "scopePillBg"
    )
    val fg by animateColorAsState(
        targetValue = targetFg,
        animationSpec = colorSpec,
        label = "scopePillFg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) targetFg.copy(alpha = 0.55f) else scheme.outlineVariant,
        animationSpec = colorSpec,
        label = "scopePillBorder"
    )

    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(width = 1.dp, color = borderColor, shape = shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AnimatedVisibility(
            visible = checked,
            enter = MotionTokens.badgePopEnter(reducedMotion) + if (reducedMotion) {
                EnterTransition.None
            } else {
                expandHorizontally(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing))
            },
            exit = MotionTokens.badgePopExit(reducedMotion) + if (reducedMotion) {
                ExitTransition.None
            } else {
                shrinkHorizontally(tween(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing))
            }
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = fg,
                modifier = Modifier
                    .padding(end = 3.dp)
                    .size(11.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                color = fg,
                fontWeight = FontWeight.Bold
            )
        )
    }
}

/**
 * 底部主行动按钮，保持外框、描边与按压手感常驻不闪烁，仅对文案执行平滑交叉淡入过渡。
 *
 * @param label 当前按钮文案。
 * @param leadingIcon 前置引导图标。
 * @param reducedMotion 是否启用减弱动效。
 * @param modifier 外部布局修饰符。
 * @param shadowOffset 卡通模式硬投影偏移量。
 * @param onClick 点击触发回调。
 */
@Composable
private fun AnimatedLabelPrimaryButton(
    label: String,
    leadingIcon: ImageVector,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    shadowOffset: Dp = 3.dp,
    onClick: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    if (isMd3) {
        Button(
            onClick = onClick,
            modifier = modifier,
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = scheme.primary,
                contentColor = scheme.onPrimary
            ),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Icon(imageVector = leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            AnimatedContent(
                targetState = label,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                contentAlignment = Alignment.Center,
                label = "md3NextStepLabel"
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                )
            }
        }
        return
    }

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressShift by animateDpAsState(
        targetValue = if (isPressed) shadowOffset else 0.dp,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressDpSpring,
        label = "nextStepButtonShift"
    )
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.97f else 1f,
        animationSpec = if (reducedMotion) snap() else MotionTokens.TactilePressSpring,
        label = "nextStepButtonScale"
    )
    val cornerRadius = 16.dp
    val shape = RoundedCornerShape(cornerRadius)
    val resolvedBg = semantics.accentContainer
    val resolvedContent = semantics.onAccentContainer
    val borderColor = semantics.borderColor
    val shadowColor = semantics.shadowColor

    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .padding(end = shadowOffset, bottom = shadowOffset)
            .drawBehind {
                val offsetPx = shadowOffset.toPx()
                val radiusPx = cornerRadius.toPx()
                drawRoundRect(
                    color = shadowColor,
                    topLeft = Offset(offsetPx, offsetPx),
                    size = size,
                    cornerRadius = CornerRadius(radiusPx, radiusPx)
                )
            }
            .offset(x = pressShift, y = pressShift)
            .clip(shape)
            .background(resolvedBg, shape)
            .border(2.dp, borderColor, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 16.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = resolvedContent,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            AnimatedContent(
                targetState = label,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                contentAlignment = Alignment.Center,
                label = "cartoonNextStepLabel"
            ) { text ->
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge.copy(
                        color = resolvedContent,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
            }
        }
    }
}

/**
 * 独立版本号只读胶囊，限制最大宽度并在超长时尾部省略，防止挤占本体/数据胶囊空间。
 *
 * @param versionText 格式化后的版本号文本（如 `v1.2.3`）。
 */
@Composable
private fun VersionMetaPill(versionText: String) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(7.dp)
    Box(
        modifier = Modifier
            .widthIn(max = 136.dp)
            .clip(shape)
            .background(scheme.surfaceContainerHigh)
            .border(width = 1.dp, color = scheme.outlineVariant, shape = shape)
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = versionText,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                color = scheme.onSurfaceVariant,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * 扁平只读微标签（分身空间 / 系统标识）。
 */
@Composable
private fun FlatTagPill(
    text: String,
    bg: Color,
    fg: Color
) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .padding(horizontal = 5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                color = fg,
                fontWeight = FontWeight.Bold
            ),
            maxLines = 1
        )
    }
}
