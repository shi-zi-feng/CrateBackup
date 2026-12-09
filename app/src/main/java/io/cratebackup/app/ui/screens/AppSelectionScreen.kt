package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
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
 * @param onConfirmStartBackup 确认启动打包并跳转 2.5D 打包舞台回调。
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
    onConfirmStartBackup: (passphraseOverride: String?) -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isRootMode = uiState.settings.mode == BackupMode.ROOT

    var searchExpanded by remember { mutableStateOf(uiState.searchQuery.isNotEmpty()) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showPassphrasePrompt by remember { mutableStateOf(false) }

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

    if (showPassphrasePrompt) {
        PassphraseDialog(
            title = "输入本次备份密码",
            subtitle = "已开启密码保护且未保存默认密码，请输入本次归档密码。",
            confirmLabel = "开始打包",
            onDismiss = { showPassphrasePrompt = false },
            onConfirm = { passphrase ->
                showPassphrasePrompt = false
                onConfirmStartBackup(passphrase)
            }
        )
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
            IconButton(onClick = onRefreshApps) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "刷新应用列表",
                    tint = scheme.onBackground
                )
            }
        }

        // 2. 平滑展开/收起搜索输入框。
        AnimatedVisibility(
            visible = searchExpanded,
            enter = fadeIn(tween(200)) + expandVertically(spring(dampingRatio = 0.85f)),
            exit = fadeOut(tween(150)) + shrinkVertically(spring())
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
                        enter = scaleIn() + fadeIn(),
                        exit = scaleOut() + fadeOut()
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

        // 3. 单一清爽紧凑工具栏：分类胶囊 + 1 个「筛选排序」按钮 + 1 个「全选/清空」按钮。
        val sortTag = buildString {
            append(if (uiState.sortField == AppSortField.SIZE) "大小" else "名称")
            append(if (uiState.sortDirection == SortDirection.DESC) "↓" else "↑")
        }
        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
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
            item(key = "filter_sort_btn") {
                CartoonChip(
                    text = "筛选 $sortTag",
                    icon = Icons.Rounded.Tune,
                    containerColor = if (uiState.settings.incrementalEnabled) {
                        CrateColors.StampGreenLight
                    } else {
                        CrateColors.KraftPaperSurface
                    },
                    onClick = { showFilterSheet = true }
                )
            }
            item(key = "select_toggle_btn") {
                CartoonChip(
                    text = if (allVisibleSelected) "清空" else "全选",
                    icon = Icons.Rounded.SelectAll,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = {
                        if (allVisibleSelected) onClearSelection() else onSelectAllVisible()
                    }
                )
            }
        }

        // 4. 千级应用高性能竖版列表区域（带排序平滑动画）。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            when {
                uiState.isLoadingApps -> {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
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

                filteredAndSortedApps.isEmpty() -> {
                    CartoonCard(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 24.dp),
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
                                modifier = Modifier.animateItem(),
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
                                onToggleSelect = onToggleApp,
                                onToggleApk = onToggleAppApk,
                                onToggleData = onToggleAppData
                            )
                        }
                    }
                }
            }
        }

        // 5. 底部常驻汇总（带平滑数字过渡）与开始打包行动栏。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.surfaceContainer)
                .then(if (isMd3) Modifier else Modifier.border(width = 1.5.dp, color = semantics.borderColor))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AnimatedContent(
                        targetState = uiState.selectedPackages.size,
                        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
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
                        targetState = formatBytes(selectedEstimatedBytes),
                        transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                        label = "selectedSizeAnim"
                    ) { sizeText ->
                        Text(
                            text = "预估总大小 $sizeText",
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = scheme.primary,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }

                val selectedCount = uiState.selectedPackages.size
                CartoonButton(
                    text = if (selectedCount > 0) "开始打包 ($selectedCount)" else "请先勾选至少一个应用",
                    leadingIcon = Icons.Rounded.Inventory2,
                    enabled = selectedCount > 0,
                    containerColor = CrateColors.TapeAmber,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val needsPassphrase = uiState.settings.encryptionEnabled &&
                            uiState.settings.defaultPassphrase.isBlank()
                        if (needsPassphrase) {
                            showPassphrasePrompt = true
                        } else {
                            onConfirmStartBackup(null)
                        }
                    }
                )
            }
        }
    }
}

/**
 * 面向千级列表零卡顿优化的轻量级扁平应用选择行。
 */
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

    val rowBg = if (isSelected) {
        scheme.primaryContainer.copy(alpha = if (isMd3) 0.55f else 0.42f)
    } else {
        scheme.surfaceContainerLow
    }
    val shape = RoundedCornerShape(if (isMd3) 18.dp else 15.dp)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable { onToggleSelect(appKey) },
        shape = shape,
        color = rowBg,
        border = if (isMd3) {
            if (isSelected) BorderStroke(1.2.dp, scheme.primary.copy(alpha = 0.6f)) else null
        } else {
            BorderStroke(1.5.dp, semantics.borderColor)
        }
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

                Text(
                    text = "v$versionName · 本体 ${formatBytes(apkSizeBytes)} · 数据 $dataSizeText",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ScopeTogglePill(
                        label = "本体",
                        checked = includeApk,
                        onClick = { onToggleApk(appKey) }
                    )
                    ScopeTogglePill(
                        label = "数据",
                        checked = includeData,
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
                val checkShape = RoundedCornerShape(8.dp)
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(checkShape)
                        .background(if (isSelected) semantics.accentContainer else scheme.background)
                        .border(
                            width = if (isMd3) 1.5.dp else 2.dp,
                            color = if (isSelected) scheme.primary else semantics.borderColor,
                            shape = checkShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "已勾选",
                            tint = semantics.onAccentContainer,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 行内独立「本体 / 数据」微开关胶囊。
 */
@Composable
private fun ScopeTogglePill(
    label: String,
    checked: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val shape = RoundedCornerShape(7.dp)
    val bg = if (checked) semantics.successContainer else scheme.surfaceContainerHigh
    val fg = if (checked) semantics.onSuccessContainer else scheme.onSurfaceVariant

    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .border(
                width = 1.dp,
                color = if (checked) fg.copy(alpha = 0.55f) else scheme.outlineVariant,
                shape = shape
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 2.5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(11.dp)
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
