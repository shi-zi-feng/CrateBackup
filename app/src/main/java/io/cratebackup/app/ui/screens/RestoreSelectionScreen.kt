package io.cratebackup.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.ui.components.AppIconImage
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.components.PassphraseDialog
import io.cratebackup.app.ui.components.StickyFilterToolbar
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.viewmodel.CrateBackupUiState

/**
 * 恢复应用选择页的顶部分类筛选枚举。
 */
private enum class RestoreCategory(val label: String) {
    /** 全部归档（含应用与扩展数据）。 */
    ALL("全部"),

    /** 仅应用归档。 */
    APPS("应用"),

    /** 仅扩展数据归档。 */
    EXTENDED("扩展"),

    /** 仅分身/多用户归档。 */
    CLONED("分身"),

    /** 仅系统应用归档。 */
    SYSTEM("系统")
}

/**
 * 判断单个归档记录是否命中恢复页分类筛选条件。
 *
 * @param archive 归档记录。
 * @param category 当前选中的恢复分类。
 * @return 命中返回 `true`。
 */
private fun matchesRestoreCategory(archive: ArchiveRecord, category: RestoreCategory): Boolean = when (category) {
    RestoreCategory.ALL -> true
    RestoreCategory.APPS -> !archive.isExtendedData
    RestoreCategory.EXTENDED -> archive.isExtendedData
    RestoreCategory.CLONED -> archive.userId != 0
    RestoreCategory.SYSTEM -> archive.isSystemApp
}

/**
 * 竖版恢复应用选择页（进入时默认全选所选备份批次中的全部应用）。
 *
 * 与备份应用选择页保持统一交互语言：
 * - 顶部导航栏集成返回、批次标题、可展开搜索框与全选勾选框。
 * - 顶栏工具条左侧为可横向滑动的分类胶囊，右侧固定「筛选排序」与紧凑「刷新」按钮。
 * - 每行归档卡片将版本号、包名、本体/数据状态及校验标签全部以胶囊排布在 [FlowRow] 中，防止超长版本号挤占数据。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回纸箱仓库批次列表回调。
 * @param onToggleArchive 切换单个归档勾选状态回调。
 * @param onBrowseArchive 打开归档内部文件浏览器回调。
 * @param onUpdateArchiveNote 更新单个归档自定义备注回调。
 * @param onToggleArchiveLock 切换单个归档锁定防误删状态回调。
 * @param onSelectAll 全选当前批次所有归档回调。
 * @param onClearSelection 清空当前批次勾选回调。
 * @param onRefreshArchives 刷新当前仓库与批次归档回调。
 * @param onConfirmStartRestore 确认启动批量恢复并跳转反向拆箱动画舞台回调。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RestoreSelectionScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onToggleArchive: (String) -> Unit,
    onBrowseArchive: (ArchiveRecord, String?) -> Unit,
    onUpdateArchiveNote: (archiveId: String, note: String) -> Unit,
    onToggleArchiveLock: (archiveId: String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onRefreshArchives: () -> Unit,
    onConfirmStartRestore: (passphraseOverride: String?) -> Unit
) {
    val activeSession = remember(uiState.backupSessions, uiState.activeRestoreSessionId) {
        uiState.backupSessions.firstOrNull { it.sessionId == uiState.activeRestoreSessionId }
    }
    val sessionArchives = activeSession?.archives.orEmpty()
    val failedApps = activeSession?.failedApps.orEmpty()

    var restoreSearchQuery by rememberSaveable(activeSession?.sessionId) { mutableStateOf("") }
    var searchExpanded by rememberSaveable(activeSession?.sessionId) { mutableStateOf(false) }
    var selectedCategory by rememberSaveable(activeSession?.sessionId) { mutableStateOf(RestoreCategory.ALL) }
    var sortField by rememberSaveable(activeSession?.sessionId) { mutableStateOf(AppSortField.SIZE) }
    var sortDirection by rememberSaveable(activeSession?.sessionId) { mutableStateOf(SortDirection.DESC) }
    var showFilterSheet by remember { mutableStateOf(false) }

    val searchTerm = restoreSearchQuery.trim().lowercase()
    val categoryCounts = remember(sessionArchives) {
        RestoreCategory.entries.associateWith { category ->
            sessionArchives.count { matchesRestoreCategory(it, category) }
        }
    }
    val visibleArchives = remember(sessionArchives, searchTerm, selectedCategory, sortField, sortDirection) {
        val filtered = sessionArchives.filter { archive ->
            matchesRestoreCategory(archive, selectedCategory) && (
                searchTerm.isBlank() ||
                    archive.appName.lowercase().contains(searchTerm) ||
                    archive.packageName.lowercase().contains(searchTerm) ||
                    archive.versionName.lowercase().contains(searchTerm)
                )
        }
        when (sortField) {
            AppSortField.SIZE -> if (sortDirection == SortDirection.DESC) {
                filtered.sortedByDescending { it.archiveSizeBytes }
            } else {
                filtered.sortedBy { it.archiveSizeBytes }
            }

            AppSortField.NAME -> if (sortDirection == SortDirection.DESC) {
                filtered.sortedByDescending { it.appName.lowercase() }
            } else {
                filtered.sortedBy { it.appName.lowercase() }
            }
        }
    }
    val visibleFailedApps = remember(failedApps, searchTerm, selectedCategory) {
        if (selectedCategory != RestoreCategory.ALL) {
            emptyList()
        } else if (searchTerm.isBlank()) {
            failedApps
        } else {
            failedApps.filter {
                it.appName.lowercase().contains(searchTerm) || it.packageName.lowercase().contains(searchTerm)
            }
        }
    }
    val selectedArchives = remember(sessionArchives, uiState.selectedRestoreIds) {
        sessionArchives.filter { it.id in uiState.selectedRestoreIds }
    }
    val allSessionSelected = sessionArchives.isNotEmpty() && selectedArchives.size == sessionArchives.size
    val selectedTotalBytes = remember(selectedArchives) {
        selectedArchives.sumOf { it.archiveSizeBytes }
    }

    var showRootRestoreHint by remember { mutableStateOf(false) }
    var showPassphrasePrompt by remember { mutableStateOf(false) }
    var editingNoteTarget by remember { mutableStateOf<ArchiveRecord?>(null) }
    var noteDraft by remember { mutableStateOf("") }

    // 自定义快照备注编辑弹窗。
    val noteTarget = editingNoteTarget
    if (noteTarget != null) {
        AlertDialog(
            onDismissRequest = { editingNoteTarget = null },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            title = { Text("编辑快照备注", style = MaterialTheme.typography.titleLarge) },
            text = {
                OutlinedTextField(
                    value = noteDraft,
                    onValueChange = { noteDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("例如：刷机前留档、重要版本") },
                    shape = RoundedCornerShape(14.dp)
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "保存备注",
                    containerColor = CrateColors.TapeAmber,
                    onClick = {
                        onUpdateArchiveNote(noteTarget.id, noteDraft.trim())
                        editingNoteTarget = null
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { editingNoteTarget = null }
                )
            }
        )
    }

    val proceedWithPassphraseCheck = {
        val needsPassphrase = selectedArchives.any { it.encrypted } &&
            uiState.settings.defaultPassphrase.isBlank()
        if (needsPassphrase) {
            showPassphrasePrompt = true
        } else {
            onConfirmStartRestore(null)
        }
    }

    // Root / 私有数据批量恢复前的保登录态说明确认弹窗。
    if (showRootRestoreHint) {
        AlertDialog(
            onDismissRequest = { showRootRestoreHint = false },
            containerColor = CrateColors.CreamCard,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Restore,
                    contentDescription = null,
                    tint = CrateColors.StampGreen
                )
            },
            title = {
                Text(
                    text = "确认批量还原 ${selectedArchives.size} 个应用？",
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = "将自动还原所选应用本体、应用数据与登录状态及必要权限，尽可能保留原样。",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                CartoonButton(
                    text = "立即开始恢复",
                    containerColor = CrateColors.TapeAmber,
                    onClick = {
                        showRootRestoreHint = false
                        proceedWithPassphraseCheck()
                    }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "取消",
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = { showRootRestoreHint = false }
                )
            }
        )
    }

    if (showPassphrasePrompt) {
        PassphraseDialog(
            title = "输入密码以批量恢复",
            subtitle = "所选归档包含密码保护文件，请输入备份密码。",
            confirmLabel = "开始恢复",
            onDismiss = { showPassphrasePrompt = false },
            onConfirm = { passphrase ->
                showPassphrasePrompt = false
                onConfirmStartRestore(passphrase)
            }
        )
    }

    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU

    // 恢复页筛选与排序底部弹窗。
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

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("排序方式", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSortField.entries.forEach { field ->
                            CartoonButton(
                                text = field.label,
                                containerColor = if (sortField == field) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { sortField = field }
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SortDirection.entries.forEach { dir ->
                            val label = if (dir == SortDirection.DESC) "降序 ↓" else "升序 ↑"
                            CartoonButton(
                                text = label,
                                containerColor = if (sortDirection == dir) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { sortDirection = dir }
                            )
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("批量勾选", style = MaterialTheme.typography.labelLarge, color = scheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CartoonButton(
                            text = "全选本批次",
                            containerColor = CrateColors.StampGreenLight,
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = {
                                onSelectAll()
                                showFilterSheet = false
                            }
                        )
                        CartoonButton(
                            text = "清空已选",
                            containerColor = CrateColors.KraftPaperSurface,
                            enabled = selectedArchives.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = {
                                onClearSelection()
                                showFilterSheet = false
                            }
                        )
                    }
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
        // 1. 顶部导航栏：返回 + 批次标题 + 搜索切换 + 全选勾选框（与备份页对齐）。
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
                    text = activeSession?.label ?: "选择要恢复的应用",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "本批次共 ${sessionArchives.size} 个归档 · 已选 ${selectedArchives.size} 个",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
            IconButton(onClick = { searchExpanded = !searchExpanded }) {
                Icon(
                    imageVector = if (searchExpanded) Icons.Rounded.Close else Icons.Rounded.Search,
                    contentDescription = "搜索归档",
                    tint = scheme.onBackground
                )
            }
            IconButton(
                modifier = Modifier.semantics {
                    contentDescription = if (allSessionSelected) "取消全选本批次" else "全选本批次"
                },
                enabled = sessionArchives.isNotEmpty(),
                onClick = {
                    if (allSessionSelected) onClearSelection() else onSelectAll()
                }
            ) {
                RestoreSelectionCheckbox(checked = allSessionSelected)
            }
        }

        // 2. 平滑展开/收起搜索输入框。
        AnimatedVisibility(
            visible = searchExpanded,
            enter = fadeIn(tween(200)) + expandVertically(spring(dampingRatio = 0.85f)),
            exit = fadeOut(tween(150)) + shrinkVertically(spring())
        ) {
            OutlinedTextField(
                value = restoreSearchQuery,
                onValueChange = { restoreSearchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                singleLine = true,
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
                        visible = restoreSearchQuery.isNotEmpty(),
                        enter = scaleIn() + fadeIn(),
                        exit = scaleOut() + fadeOut()
                    ) {
                        IconButton(onClick = { restoreSearchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清除搜索",
                                tint = scheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                },
                placeholder = {
                    Text(
                        text = "搜索应用名、包名或版本号",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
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
            append(if (sortField == AppSortField.SIZE) "大小" else "名称")
            append(if (sortDirection == SortDirection.DESC) "↓" else "↑")
        }
        StickyFilterToolbar(
            filterLabel = "筛选 $sortTag",
            filterHighlighted = sortField != AppSortField.SIZE || sortDirection != SortDirection.DESC,
            onFilterClick = { showFilterSheet = true },
            onRefreshClick = onRefreshArchives
        ) {
            items(
                items = RestoreCategory.entries,
                key = { it.name }
            ) { category ->
                val count = categoryCounts[category] ?: 0
                val selected = selectedCategory == category
                val chipLabel = if (count > 0) "${category.label} $count" else category.label
                CartoonChip(
                    text = chipLabel,
                    containerColor = if (selected) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                    onClick = { selectedCategory = category }
                )
            }
        }

        // 竖版待恢复归档列表。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            if (sessionArchives.isEmpty() && failedApps.isEmpty()) {
                CartoonCard(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    containerColor = CrateColors.KraftPaperSurface
                ) {
                    Text(
                        text = "该备份批次中暂无可恢复的归档记录",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            } else if (visibleArchives.isEmpty() && visibleFailedApps.isEmpty()) {
                CartoonCard(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    containerColor = CrateColors.KraftPaperSurface
                ) { Text("没有匹配的应用或失败记录", style = MaterialTheme.typography.bodyMedium) }
            } else {
                val appArchives = remember(visibleArchives) { visibleArchives.filter { !it.isExtendedData } }
                val extendedArchives = remember(visibleArchives) { visibleArchives.filter { it.isExtendedData } }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(9.dp)
                ) {
                    if (visibleFailedApps.isNotEmpty()) {
                        item(key = "hdr_failed_apps") {
                            Text(
                                text = "备份失败 (${visibleFailedApps.size})",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        items(visibleFailedApps, key = { "failed_${it.appKey}" }) { failure ->
                            RestoreFailureCard(failure)
                        }
                    }
                    if (appArchives.isNotEmpty()) {
                        item(key = "hdr_apps") {
                            Text(
                                text = "可恢复应用 (${appArchives.size})",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                    }
                    items(
                        items = appArchives,
                        key = { it.id }
                    ) { archive ->
                        RestoreArchiveRowCard(
                            archive = archive,
                            selected = archive.id in uiState.selectedRestoreIds,
                            onToggle = { onToggleArchive(archive.id) },
                            onBrowse = {
                                onBrowseArchive(
                                    archive,
                                    uiState.settings.defaultPassphrase.ifBlank { null }
                                )
                            },
                            onEditNote = {
                                editingNoteTarget = archive
                                noteDraft = archive.note
                            },
                            onToggleLock = { onToggleArchiveLock(archive.id) }
                        )
                    }
                    if (extendedArchives.isNotEmpty()) {
                        item(key = "hdr_ext") {
                            Text(
                                text = "扩展数据 (${extendedArchives.size})",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.ExtraBold
                                ),
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                    items(
                        items = extendedArchives,
                        key = { it.id }
                    ) { archive ->
                        RestoreArchiveRowCard(
                            archive = archive,
                            selected = archive.id in uiState.selectedRestoreIds,
                            onToggle = { onToggleArchive(archive.id) },
                            onBrowse = {
                                onBrowseArchive(
                                    archive,
                                    uiState.settings.defaultPassphrase.ifBlank { null }
                                )
                            },
                            onEditNote = {
                                editingNoteTarget = archive
                                noteDraft = archive.note
                            },
                            onToggleLock = { onToggleArchiveLock(archive.id) }
                        )
                    }
                }
            }
        }

        // 底部常驻汇总与「开始恢复」主行动栏。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(if (isMd3) MaterialTheme.colorScheme.surfaceContainer else CrateColors.KraftPaperSurface)
                .then(if (isMd3) Modifier else Modifier.border(width = 2.dp, color = CrateColors.InkOutline))
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "已选 ${selectedArchives.size} / ${sessionArchives.size} 个应用",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold)
                    )
                    Text(
                        text = "共 ${formatBytes(selectedTotalBytes)}",
                        style = MaterialTheme.typography.labelLarge.copy(
                            color = CrateColors.StampGreen,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                }

                CartoonButton(
                    text = if (selectedArchives.isNotEmpty()) {
                        "开始恢复 (${selectedArchives.size})"
                    } else {
                        "请先勾选至少一个归档"
                    },
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = selectedArchives.isNotEmpty(),
                    containerColor = CrateColors.AcrylicMint,
                    contentColor = CrateColors.InkOutline,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val hasRootPrivate = selectedArchives.any {
                            it.backupMode == BackupMode.ROOT || it.includesPrivateData
                        }
                        if (hasRootPrivate) {
                            showRootRestoreHint = true
                        } else {
                            proceedWithPassphraseCheck()
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun RestoreFailureCard(failure: BackupFailureRecord) {
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.42f),
        cornerRadius = 16.dp,
        shadowOffset = 2.dp,
        contentPadding = PaddingValues(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(11.dp)
        ) {
            AppIconImage(
                packageName = failure.packageName,
                contentDescription = failure.appName,
                size = 42.dp
            )
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = failure.appName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = "${failure.packageName} · ${failure.userLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.82f)
                )
                Text(
                    text = "失败原因：${failure.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                if (failure.possibleCause.isNotBlank()) {
                    Text(
                        text = "可能原因：${failure.possibleCause}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                    )
                }
            }
        }
    }
}

/**
 * 竖版恢复选择列表中的单行归档卡片。
 *
 * @param archive 归档记录。
 * @param selected 是否已勾选待恢复。
 * @param onToggle 切换勾选状态回调。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RestoreArchiveRowCard(
    archive: ArchiveRecord,
    selected: Boolean,
    onToggle: () -> Unit,
    onBrowse: () -> Unit,
    onEditNote: () -> Unit,
    onToggleLock: () -> Unit
) {
    CartoonCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (selected) {
            CrateColors.StampGreenLight.copy(alpha = 0.72f)
        } else {
            CrateColors.CreamCard
        },
        cornerRadius = 16.dp,
        shadowOffset = 2.5.dp,
        contentPadding = PaddingValues(11.dp),
        onClick = onToggle
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (archive.isExtendedData) {
                    val extIcon = when (archive.extendedDataType) {
                        ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
                        ExtendedDataType.SMS -> Icons.Rounded.Sms
                        ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
                        ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
                        ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.Dashboard
                        ExtendedDataType.NOTES -> Icons.Rounded.EditNote
                        ExtendedDataType.RECORDINGS -> Icons.Rounded.Mic
                        ExtendedDataType.PHOTOS -> Icons.Rounded.PhotoLibrary
                        ExtendedDataType.VIDEOS -> Icons.Rounded.PhotoLibrary
                        ExtendedDataType.PHOTOS_VIDEOS -> Icons.Rounded.PhotoLibrary
                        null -> Icons.Rounded.FolderOpen
                    }
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.tertiaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = extIcon,
                            contentDescription = archive.appName,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                } else {
                    AppIconImage(
                        packageName = archive.packageName,
                        contentDescription = archive.appName,
                        size = 46.dp
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = archive.appName,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (archive.note.isNotBlank()) {
                        Text(
                            text = "备注：${archive.note}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (archive.versionName.isNotBlank()) {
                            RestoreMicroTag(
                                text = "v${archive.versionName}",
                                bg = MaterialTheme.colorScheme.surfaceContainerHigh,
                                fg = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxWidth = 136.dp
                            )
                        }
                        if (!archive.isExtendedData) {
                            RestoreMicroTag(
                                text = if (archive.includesPrivateData) "本体 + 完整数据" else "本体 / 外部数据",
                                bg = if (archive.includesPrivateData) {
                                    CrateColors.StampGreenLight
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                fg = if (archive.includesPrivateData) {
                                    CrateColors.StampGreen
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                        if (archive.packageName.isNotBlank() && !archive.isExtendedData) {
                            RestoreMicroTag(
                                text = archive.packageName,
                                bg = MaterialTheme.colorScheme.surfaceContainerHigh,
                                fg = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxWidth = 164.dp
                            )
                        }
                        if (archive.isExtendedData) {
                            RestoreMicroTag(
                                text = "扩展数据",
                                bg = CrateColors.AcrylicCyan.copy(alpha = 0.35f),
                                fg = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (archive.isLocked) {
                            RestoreMicroTag(
                                text = "已锁定",
                                bg = CrateColors.TapeAmber,
                                fg = CrateColors.InkOutline
                            )
                        }
                        if (archive.isCdcSnapshot) {
                            RestoreMicroTag(
                                text = "省空间去重",
                                bg = CrateColors.StampGreenLight,
                                fg = CrateColors.StampGreen
                            )
                        }
                        if (archive.userId != 0) {
                            RestoreMicroTag(
                                text = archive.userLabel,
                                bg = CrateColors.AcrylicViolet.copy(alpha = 0.28f),
                                fg = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (archive.isSystemApp) {
                            RestoreMicroTag(
                                text = "系统",
                                bg = CrateColors.KraftPaperDeep,
                                fg = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (archive.includesPrivateData && archive.preservesLoginMeta) {
                            RestoreMicroTag(
                                text = "含完整数据·保登录态",
                                bg = CrateColors.StampGreenLight,
                                fg = CrateColors.StampGreen
                            )
                        }
                        if (archive.isIncremental) {
                            RestoreMicroTag(
                                text = if (archive.skippedFilesCount > 0) {
                                    "增量 · 跳过 ${archive.skippedFilesCount} 项"
                                } else {
                                    "增量"
                                },
                                bg = CrateColors.TapeAmber.copy(alpha = 0.45f),
                                fg = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (archive.encrypted) {
                            RestoreMicroTag(
                                text = "密码保护",
                                bg = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
                                fg = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        when (archive.verifiedState) {
                            VerifyState.VALID -> RestoreMicroTag(
                                text = "文件完好",
                                bg = CrateColors.StampGreenLight,
                                fg = CrateColors.StampGreen
                            )

                            VerifyState.CORRUPTED -> RestoreMicroTag(
                                text = "校验异常",
                                bg = CrateColors.DangerRedLight,
                                fg = CrateColors.DangerRed
                            )

                            VerifyState.VERIFYING -> RestoreMicroTag(
                                text = "校验中",
                                bg = CrateColors.AcrylicCyan.copy(alpha = 0.30f),
                                fg = MaterialTheme.colorScheme.onSurface
                            )

                            VerifyState.UNKNOWN -> Unit
                        }
                    }
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = formatBytes(archive.archiveSizeBytes),
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    val boxShape = RoundedCornerShape(8.dp)
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(boxShape)
                            .background(if (selected) CrateColors.AcrylicMint else MaterialTheme.colorScheme.background)
                            .border(2.dp, MaterialTheme.colorScheme.outline, boxShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (selected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = "已勾选恢复",
                                tint = CrateColors.InkOutline,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // 快照快捷工具栏：浏览内容 / 备注 / 锁定防误删。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CartoonChip(
                    text = "浏览内容",
                    icon = Icons.Rounded.FolderOpen,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = onBrowse
                )
                CartoonChip(
                    text = if (archive.note.isBlank()) "备注" else "改备注",
                    icon = Icons.Rounded.EditNote,
                    containerColor = CrateColors.KraftPaperSurface,
                    onClick = onEditNote
                )
                CartoonChip(
                    text = if (archive.isLocked) "已锁定" else "锁定",
                    icon = if (archive.isLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    containerColor = if (archive.isLocked) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                    onClick = onToggleLock
                )
            }
        }
    }
}

/**
 * 恢复页顶部全选按钮与列表行共用的勾选方框。
 *
 * @param checked 是否已选中。
 */
@Composable
private fun RestoreSelectionCheckbox(checked: Boolean) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val boxShape = RoundedCornerShape(8.dp)
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(boxShape)
            .background(if (checked) CrateColors.AcrylicMint else scheme.background)
            .border(
                width = if (isMd3) 1.5.dp else 2.dp,
                color = if (checked) scheme.primary else semantics.borderColor,
                shape = boxShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (checked) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "已勾选恢复",
                tint = CrateColors.InkOutline,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * 恢复选择行内的紧凑卡通微标签，支持限制最大宽度并在超长时省略。
 *
 * @param text 标签文本。
 * @param bg 背景填充色。
 * @param fg 前景文字色。
 * @param maxWidth 可选最大宽度上限（避免超长版本号或包名挤占后续胶囊）。
 */
@Composable
private fun RestoreMicroTag(
    text: String,
    bg: Color,
    fg: Color,
    maxWidth: Dp = Dp.Unspecified
) {
    val shape = RoundedCornerShape(6.dp)
    val sizeMod = if (maxWidth != Dp.Unspecified) {
        Modifier.widthIn(max = maxWidth)
    } else {
        Modifier
    }
    Box(
        modifier = sizeMod
            .clip(shape)
            .background(bg)
            .border(1.dp, CrateColors.InkOutline.copy(alpha = 0.55f), shape)
            .padding(horizontal = 5.dp, vertical = 1.5.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                color = fg,
                fontWeight = FontWeight.ExtraBold
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
