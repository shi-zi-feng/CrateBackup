package io.cratebackup.app.ui.screens

import android.app.role.RoleManager
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Contacts
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.domain.AppSortField
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveDependencyInspection
import io.cratebackup.app.domain.ArchiveDependencyInspector
import io.cratebackup.app.domain.ArchiveDependencyStatus
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.RestoreScope
import io.cratebackup.app.domain.SortDirection
import io.cratebackup.app.domain.VerifyState
import io.cratebackup.app.domain.extractFolderGroupLabel
import io.cratebackup.app.domain.filterByRestoreScope
import io.cratebackup.app.domain.isMediaArchive
import io.cratebackup.app.domain.isOtherExtendedArchive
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
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.viewmodel.CrateBackupUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 恢复明细页（第 3 步）的二级分类筛选枚举。
 *
 * 根据第 2 步选定的 [RestoreScope] 自动裁剪可见标签，避免展示与当前范围无关的空分类。
 *
 * @property label 胶囊展示文案。
 */
private enum class RestoreCategory(val label: String) {
    /** 当前范围内的全部归档。 */
    ALL("全部"),

    /** 仅应用归档。 */
    APPS("应用"),

    /** 仅相册照片与视频媒体归档。 */
    MEDIA("相册"),

    /** 仅其他扩展数据归档（联系人/短信/通话记录/Wi-Fi/桌面布局/笔记/录音）。 */
    EXTENDED("扩展"),

    /** 仅第三方用户应用归档。 */
    USER_APPS("用户"),

    /** 仅分身/多用户归档。 */
    CLONED("分身"),

    /** 仅系统应用归档。 */
    SYSTEM("系统")
}

/**
 * 列表行微徽章语义色调枚举，便于在不可变行模型中预计算并在组合期映射到四态主题颜色。
 */
private enum class RestoreBadgeTone {
    /** 成功/完整数据/校验通过语义。 */
    SUCCESS,

    /** 主题强调/锁定/增量语义。 */
    ACCENT,

    /** 青色/媒体/加密语义。 */
    CYAN,

    /** 紫色/分身/其他扩展数据语义。 */
    VIOLET,

    /** 危险/校验异常语义。 */
    DANGER,

    /** 中性辅助标签语义。 */
    NEUTRAL
}

/**
 * 预计算的列表行微徽章不可变数据模型。
 *
 * @property text 徽章短文案。
 * @property tone 徽章语义色调。
 */
@Immutable
private data class RestoreRowBadge(
    val text: String,
    val tone: RestoreBadgeTone
)

/**
 * 预计算的恢复列表单行不可变展示模型，消除 [LazyColumn] 滑动期间的重复字符串拼接、字节格式化与条件分支开销。
 *
 * @property id 归档唯一标识（用作稳定 `LazyColumn` key）。
 * @property archive 原始归档记录引用（用于点击浏览/改备注等回调）。
 * @property isExtendedData 是否为扩展数据归档。
 * @property isMediaArchive 是否为相册照片/视频媒体归档。
 * @property title 卡片主标题（应用名或扩展数据类型名）。
 * @property subtitleLine 预拼装的单行副标题（版本/包名/数据范围或目录/类型说明）。
 * @property sizeText 预格式化的归档体积文本。
 * @property noteText 非空时展示的备注摘要。
 * @property folderLabel 提取后的目录/来源分组标签（用于相册/扩展数据展示）。
 * @property badges 预裁剪的最多 3 个高价值微徽章，彻底替代重型 `FlowRow` 多次测量。
 * @property isLocked 是否已锁定防误删。
 * @property hasNote 是否已存在自定义备注。
 */
@Immutable
private data class RestoreArchiveRowModel(
    val id: String,
    val archive: ArchiveRecord,
    val isExtendedData: Boolean,
    val isMediaArchive: Boolean,
    val title: String,
    val subtitleLine: String,
    val sizeText: String,
    val noteText: String?,
    val folderLabel: String,
    val badges: List<RestoreRowBadge>,
    val isLocked: Boolean,
    val hasNote: Boolean
)

/**
 * 依据第 2 步选定的 [RestoreScope] 返回第 3 步工具栏应当展示的分类胶囊列表。
 *
 * @param scope 当前恢复范围。
 * @return 该范围下有意义的分类胶囊列表。
 */
private fun categoriesForScope(scope: RestoreScope): List<RestoreCategory> = when (scope) {
    RestoreScope.ALL -> listOf(
        RestoreCategory.ALL,
        RestoreCategory.APPS,
        RestoreCategory.MEDIA,
        RestoreCategory.EXTENDED,
        RestoreCategory.CLONED,
        RestoreCategory.SYSTEM
    )

    RestoreScope.APPS_ONLY -> listOf(
        RestoreCategory.ALL,
        RestoreCategory.USER_APPS,
        RestoreCategory.CLONED,
        RestoreCategory.SYSTEM
    )

    RestoreScope.MEDIA_ONLY -> listOf(RestoreCategory.ALL)
    RestoreScope.EXTENDED_ONLY -> listOf(RestoreCategory.ALL)
}

/**
 * 判断单条归档记录是否命中恢复明细页的二级分类筛选条件。
 *
 * @param archive 归档记录。
 * @param category 当前选中的二级分类。
 * @return 命中返回 `true`。
 */
private fun matchesRestoreCategory(archive: ArchiveRecord, category: RestoreCategory): Boolean = when (category) {
    RestoreCategory.ALL -> true
    RestoreCategory.APPS -> !archive.isExtendedData
    RestoreCategory.MEDIA -> archive.isMediaArchive()
    RestoreCategory.EXTENDED -> archive.isOtherExtendedArchive()
    RestoreCategory.USER_APPS -> !archive.isExtendedData && !archive.isSystemApp && archive.userId == 0
    RestoreCategory.CLONED -> !archive.isExtendedData && archive.userId != 0
    RestoreCategory.SYSTEM -> !archive.isExtendedData && archive.isSystemApp
}

/**
 * 将单条 [ArchiveRecord] 及其跨批次依赖诊断结果预计算为轻量、不可变的 [RestoreArchiveRowModel]。
 *
 * 徽章按风险与校验优先级排序，确保文件校验状态（`文件已校验` / `单文件已检` / `待校验` / `文件损坏`）
 * 与依赖有效性（`父链缺失` / `父链循环` / `父链不匹配` / `父链损坏` / `父链待校验`）始终优先呈现，
 * 避免被次要标签挤出单行显示范围。
 *
 * @param archive 原始归档记录。
 * @param dependency 该归档对应的跨批次依赖诊断结果，缺省时按单条记录退化展示。
 * @return 供 `LazyColumn` 直接渲染的不可变行模型。
 */
private fun buildRestoreRowModel(
    archive: ArchiveRecord,
    dependency: ArchiveDependencyInspection? = null
): RestoreArchiveRowModel {
    val isMedia = archive.isMediaArchive()
    val folderLabel = archive.extractFolderGroupLabel()
    val subtitleLine = when {
        isMedia -> "相册媒体 · 来源：$folderLabel"
        archive.isExtendedData -> {
            val typeLabel = archive.extendedDataType?.label ?: "扩展数据"
            "$typeLabel · 分组：$folderLabel"
        }

        else -> buildString {
            if (archive.versionName.isNotBlank()) {
                append("v")
                append(archive.versionName)
                append(" · ")
            }
            append(if (archive.includesPrivateData) "本体+完整数据" else "本体/外部数据")
            if (archive.isIncremental && archive.skippedFilesCount > 0) {
                append(" · 增量跳过")
                append(archive.skippedFilesCount)
                append("项")
            }
            if (archive.packageName.isNotBlank()) {
                append(" · ")
                append(archive.packageName)
            }
        }
    }

    // 优先展示文件校验状态与依赖有效性（最多 3 个高价值微徽章），单行 Row 一次性测量完毕。
    val badges = buildList(capacity = 6) {
        if (archive.verifiedState == VerifyState.CORRUPTED) {
            add(RestoreRowBadge("文件损坏", RestoreBadgeTone.DANGER))
        }
        when (dependency?.status) {
            ArchiveDependencyStatus.CHAIN_MISSING_PARENT ->
                add(RestoreRowBadge("父链缺失", RestoreBadgeTone.DANGER))
            ArchiveDependencyStatus.CHAIN_CYCLE ->
                add(RestoreRowBadge("父链循环", RestoreBadgeTone.DANGER))
            ArchiveDependencyStatus.CHAIN_MISMATCH ->
                add(RestoreRowBadge("父链不匹配", RestoreBadgeTone.DANGER))
            ArchiveDependencyStatus.CHAIN_CORRUPTED_ANCESTOR ->
                add(RestoreRowBadge("父链损坏", RestoreBadgeTone.DANGER))
            else -> Unit
        }

        when (archive.verifiedState) {
            VerifyState.VALID -> {
                val label = when {
                    archive.isIncremental -> "单文件已检"
                    archive.isCdcSnapshot -> "快照已校验"
                    else -> "文件已校验"
                }
                add(RestoreRowBadge(label, RestoreBadgeTone.SUCCESS))
            }
            VerifyState.VERIFYING -> add(RestoreRowBadge("校验中", RestoreBadgeTone.CYAN))
            VerifyState.UNKNOWN -> add(RestoreRowBadge("待校验", RestoreBadgeTone.NEUTRAL))
            VerifyState.CORRUPTED -> Unit
        }

        when {
            dependency?.status == ArchiveDependencyStatus.CHAIN_UNVERIFIED_ANCESTOR ->
                add(RestoreRowBadge("父链待校验", RestoreBadgeTone.ACCENT))
            dependency?.status == ArchiveDependencyStatus.CHAIN_VERIFIED ->
                add(RestoreRowBadge("父链已校验", RestoreBadgeTone.SUCCESS))
            archive.isCdcSnapshot ->
                add(RestoreRowBadge("块去重", RestoreBadgeTone.CYAN))
            archive.isIncremental -> {
                val incText = if (archive.skippedFilesCount > 0) "增量·跳过${archive.skippedFilesCount}项" else "增量"
                add(RestoreRowBadge(incText, RestoreBadgeTone.ACCENT))
            }
        }

        if (archive.isLocked) {
            add(RestoreRowBadge("已锁定", RestoreBadgeTone.ACCENT))
        }
        if (archive.encrypted) {
            add(RestoreRowBadge("加密", RestoreBadgeTone.CYAN))
        }
        if (isMedia) {
            add(RestoreRowBadge("照片与视频", RestoreBadgeTone.CYAN))
        } else if (archive.isExtendedData) {
            add(RestoreRowBadge(archive.extendedDataType?.label ?: "扩展数据", RestoreBadgeTone.VIOLET))
        } else if (archive.includesPrivateData && archive.preservesLoginMeta) {
            add(RestoreRowBadge("保登录态", RestoreBadgeTone.SUCCESS))
        }
        if (archive.userId != 0 && !archive.isExtendedData) {
            add(RestoreRowBadge(archive.userLabel, RestoreBadgeTone.VIOLET))
        } else if (archive.isSystemApp && !archive.isExtendedData) {
            add(RestoreRowBadge("系统", RestoreBadgeTone.NEUTRAL))
        }
    }.take(3)

    return RestoreArchiveRowModel(
        id = archive.id,
        archive = archive,
        isExtendedData = archive.isExtendedData,
        isMediaArchive = isMedia,
        title = archive.appName,
        subtitleLine = subtitleLine,
        sizeText = formatBytes(archive.archiveSizeBytes),
        noteText = archive.note.trim().takeIf { it.isNotEmpty() }?.let { "备注：$it" },
        folderLabel = folderLabel,
        badges = badges,
        isLocked = archive.isLocked,
        hasNote = archive.note.isNotBlank()
    )
}

/**
 * 根据扩展数据类型返回对应的矢量图标。
 *
 * 使用安全 `else` 兜底，兼容未来新增的独立照片/视频或其他扩展类型。
 *
 * @param type 扩展数据类型枚举。
 * @return 对应图标。
 */
@Suppress("DEPRECATION")
private fun iconForExtendedType(type: ExtendedDataType?): ImageVector = when (type) {
    ExtendedDataType.CONTACTS -> Icons.Rounded.Contacts
    ExtendedDataType.SMS -> Icons.Rounded.Sms
    ExtendedDataType.CALL_LOGS -> Icons.Rounded.Call
    ExtendedDataType.WIFI_CONFIG -> Icons.Rounded.Wifi
    ExtendedDataType.LAUNCHER_LAYOUT -> Icons.Rounded.Dashboard
    ExtendedDataType.NOTES -> Icons.Rounded.EditNote
    ExtendedDataType.RECORDINGS -> Icons.Rounded.Mic
    ExtendedDataType.FILES -> Icons.Rounded.Folder
    ExtendedDataType.PHOTOS -> Icons.Rounded.PhotoLibrary
    ExtendedDataType.VIDEOS -> Icons.Rounded.VideoLibrary
    ExtendedDataType.PHOTOS_VIDEOS -> Icons.Rounded.PhotoLibrary
    null -> Icons.Rounded.FolderOpen
}

/** 列表主内容区的互斥展示状态，供 `AnimatedContent` 平滑淡入淡出。 */
private enum class RestoreSelectionListState {
    /** 当前范围无任何归档与失败记录。 */
    SCOPE_EMPTY,

    /** 搜索或筛选后无匹配记录。 */
    FILTER_EMPTY,

    /** 正常展示列表内容。 */
    LIST
}

/**
 * 三步式专项恢复向导第 3 步「细选恢复明细」页面（向后兼容旧版直接调用签名）。
 *
 * 核心能力与性能优化：
 * - 顶部展示三步进度条（1 选批次 ✓ -> 2 选范围 ✓ -> 3 选明细 ●），支持点击第 2 步快速回退重选范围。
 * - 按 [restoreScope] 自动聚焦并过滤对应类别（全部 / 仅应用 / 仅相册照片与视频 / 仅其他扩展数据），
 *   并在提供 [onApplyScopeSelection] 时自动预选当前范围下的归档条目。
 * - 针对相册媒体与扩展数据提供清晰的目录/类型明细与可选文件夹/子类型快捷过滤。
 * - 开始恢复前先解释并申请 SMS 默认应用角色，再申请联系人与通话记录写权限；用户取消短信角色授权时不启动批次。
 * - 列表项采用预计算不可变 [RestoreArchiveRowModel]、单行扁平布局（移除每行 `FlowRow`）、
 *   无按压动画订阅的轻量卡片容器以及稳定的 `key` 与 `contentType`，确保大列表顺滑不掉帧。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回上一级（若未提供 [onBackToScope] 则返回纸箱仓库）。
 * @param onToggleArchive 切换单个归档勾选状态回调。
 * @param onBrowseArchive 打开归档内部文件浏览器回调。
 * @param onUpdateArchiveNote 更新单个归档自定义备注回调。
 * @param onToggleArchiveLock 切换单个归档锁定防误删状态回调。
 * @param onSelectAll 全选当前批次所有归档回调。
 * @param onClearSelection 清空当前批次勾选回调。
 * @param onRefreshArchives 刷新当前仓库与批次归档回调。
 * @param onConfirmStartRestore 以临时口令与可选文件恢复目录启动批量恢复的回调；所需系统角色和运行时写权限请求完成后触发。
 * @param restoreScope 第 2 步选定的恢复范围（默认 [RestoreScope.ALL] 保持向后兼容）。
 * @param onBackToScope 可选的返回第 2 步「选择恢复范围」回调（为空时沿用 [onNavigateBack]）。
 * @param onApplyScopeSelection 可选的按范围批量覆写勾选集合回调（提供后进入页与全选动作精准作用于当前范围）。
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
    onConfirmStartRestore: (passphraseOverride: String?, fileRestoreTarget: Uri?) -> Unit,
    restoreScope: RestoreScope = RestoreScope.ALL,
    onBackToScope: (() -> Unit)? = null,
    onApplyScopeSelection: ((Set<String>) -> Unit)? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotionEnabled()
    /** 暂存权限弹窗前的批量恢复参数，仅保存在当前界面内存中，避免把解密口令写入保存状态。 */
    var pendingRestoreStart by remember { mutableStateOf<Pair<String?, Uri?>?>(null) }
    /** 暂存系统短信角色授权前的恢复参数；授权取消时不得启动恢复任务。 */
    var pendingSmsRoleRestore by remember { mutableStateOf<Pair<String?, Uri?>?>(null) }
    /** 默认短信角色会改变系统短信收发路由，必须先由用户阅读风险说明并主动确认。 */
    var showSmsRolePrompt by remember { mutableStateOf(false) }
    /** 先申请联系人/通话记录写入权限，未授权项目仍由恢复服务返回具体权限失败结果。 */
    val restoreWritePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grantResults ->
        val pending = pendingRestoreStart
        pendingRestoreStart = null
        if (pending != null) {
            if (grantResults.values.any { !it }) {
                Toast.makeText(
                    context,
                    "部分写入权限未授予，对应联系人或通话记录归档可能无法恢复",
                    Toast.LENGTH_LONG
                ).show()
            }
            onConfirmStartRestore(pending.first, pending.second)
        }
    }
    val activeSession = remember(uiState.backupSessions, uiState.activeRestoreSessionId) {
        uiState.backupSessions.firstOrNull { it.sessionId == uiState.activeRestoreSessionId }
    }
    val sessionArchives = activeSession?.archives.orEmpty()
    val scopedArchives = remember(sessionArchives, restoreScope) {
        sessionArchives.filterByRestoreScope(restoreScope)
    }
    val scopedArchiveIds = remember(scopedArchives) {
        scopedArchives.mapTo(HashSet()) { it.id }
    }
    val failedApps = activeSession?.failedApps.orEmpty()

    // 默认按范围预选由 ViewModel.selectRestoreScope 单一所有者初始化，避免刷新或从归档浏览器返回时覆盖用户手动勾选。

    var restoreSearchQuery by rememberSaveable(activeSession?.sessionId, restoreScope) { mutableStateOf("") }
    var searchExpanded by rememberSaveable(activeSession?.sessionId, restoreScope) { mutableStateOf(false) }
    var selectedCategory by rememberSaveable(activeSession?.sessionId, restoreScope) {
        mutableStateOf(RestoreCategory.ALL)
    }
    var selectedFolderFilter by rememberSaveable(activeSession?.sessionId, restoreScope) {
        mutableStateOf<String?>(null)
    }
    var selectedExtendedTypeName by rememberSaveable(activeSession?.sessionId, restoreScope) {
        mutableStateOf<String?>(null)
    }
    var sortField by rememberSaveable(activeSession?.sessionId) { mutableStateOf(AppSortField.SIZE) }
    var sortDirection by rememberSaveable(activeSession?.sessionId) { mutableStateOf(SortDirection.DESC) }
    var showFilterSheet by remember { mutableStateOf(false) }

    val availableCategories = remember(restoreScope) { categoriesForScope(restoreScope) }
    val effectiveCategory = if (selectedCategory in availableCategories) selectedCategory else RestoreCategory.ALL

    val availableFolderLabels = remember(scopedArchives, restoreScope) {
        if (restoreScope == RestoreScope.MEDIA_ONLY || restoreScope == RestoreScope.EXTENDED_ONLY) {
            scopedArchives.map { it.extractFolderGroupLabel() }.distinct()
        } else {
            emptyList()
        }
    }
    val availableExtendedTypes = remember(scopedArchives, restoreScope) {
        if (restoreScope == RestoreScope.EXTENDED_ONLY) {
            scopedArchives.mapNotNull { it.extendedDataType }.distinct()
        } else {
            emptyList()
        }
    }

    val searchTerm = restoreSearchQuery.trim().lowercase()
    val categoryCounts = remember(scopedArchives, availableCategories) {
        availableCategories.associateWith { category ->
            scopedArchives.count { matchesRestoreCategory(it, category) }
        }
    }

    val dependencyById = remember(uiState.archives) {
        ArchiveDependencyInspector.inspectAll(uiState.archives)
    }

    val visibleRowModels = remember(
        scopedArchives,
        dependencyById,
        searchTerm,
        effectiveCategory,
        selectedFolderFilter,
        selectedExtendedTypeName,
        sortField,
        sortDirection
    ) {
        val filtered = scopedArchives.filter { archive ->
            val categoryMatch = matchesRestoreCategory(archive, effectiveCategory)
            val folderMatch = selectedFolderFilter == null ||
                archive.extractFolderGroupLabel() == selectedFolderFilter
            val extTypeMatch = selectedExtendedTypeName == null ||
                archive.extendedDataType?.name == selectedExtendedTypeName
            val queryMatch = searchTerm.isBlank() ||
                archive.appName.lowercase().contains(searchTerm) ||
                archive.packageName.lowercase().contains(searchTerm) ||
                archive.versionName.lowercase().contains(searchTerm) ||
                archive.note.lowercase().contains(searchTerm) ||
                archive.extractFolderGroupLabel().lowercase().contains(searchTerm)
            categoryMatch && folderMatch && extTypeMatch && queryMatch
        }
        val sorted = when (sortField) {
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
        sorted.map { archive -> buildRestoreRowModel(archive, dependencyById[archive.id]) }
    }

    val visibleFailedApps = remember(failedApps, searchTerm, effectiveCategory, restoreScope) {
        val showFailures = (restoreScope == RestoreScope.ALL || restoreScope == RestoreScope.APPS_ONLY) &&
            effectiveCategory == RestoreCategory.ALL
        if (!showFailures) {
            emptyList()
        } else if (searchTerm.isBlank()) {
            failedApps
        } else {
            failedApps.filter {
                it.appName.lowercase().contains(searchTerm) || it.packageName.lowercase().contains(searchTerm)
            }
        }
    }

    val appRows = remember(visibleRowModels) { visibleRowModels.filter { !it.isExtendedData } }
    val mediaRows = remember(visibleRowModels) { visibleRowModels.filter { it.isMediaArchive } }
    val otherExtRows = remember(visibleRowModels) {
        visibleRowModels.filter { it.isExtendedData && !it.isMediaArchive }
    }

    val selectedInScope = remember(scopedArchives, uiState.selectedRestoreIds) {
        scopedArchives.filter { it.id in uiState.selectedRestoreIds }
    }
    val selectedInScopeIds = remember(selectedInScope) {
        selectedInScope.mapTo(LinkedHashSet()) { it.id }
    }
    val allScopedSelected = scopedArchives.isNotEmpty() && selectedInScope.size == scopedArchives.size
    val selectedTotalBytes = remember(selectedInScope) {
        selectedInScope.sumOf { it.archiveSizeBytes }
    }
    val hasFileArchives = remember(selectedInScope) {
        selectedInScope.any { it.extendedDataType == ExtendedDataType.FILES }
    }
    /** 取得 SMS 角色后再申请联系人/通话写权限，保持所有敏感授权都由系统弹窗完成。 */
    val continueRestoreAfterSmsRole: (String?, Uri?) -> Unit = { passphrase, restoreTarget ->
        val requiredWritePermissions = buildList {
            if (selectedInScope.any { it.extendedDataType == ExtendedDataType.CONTACTS }) {
                add(Manifest.permission.WRITE_CONTACTS)
            }
            if (selectedInScope.any { it.extendedDataType == ExtendedDataType.CALL_LOGS }) {
                add(Manifest.permission.WRITE_CALL_LOG)
            }
        }.filter { permission ->
            context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
        }
        if (requiredWritePermissions.isEmpty()) {
            onConfirmStartRestore(passphrase, restoreTarget)
        } else {
            pendingRestoreStart = passphrase to restoreTarget
            restoreWritePermissionLauncher.launch(requiredWritePermissions.toTypedArray())
        }
    }
    /** 只有系统确认角色确已授予后才继续，取消或不符合资格均保持恢复未启动状态。 */
    val smsRoleRequestLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingSmsRoleRestore
        pendingSmsRoleRestore = null
        if (pending != null) {
            val roleManager = context.getSystemService(RoleManager::class.java)
            if (roleManager?.isRoleHeld(RoleManager.ROLE_SMS) == true) {
                continueRestoreAfterSmsRole(pending.first, pending.second)
            } else {
                Toast.makeText(context, "未获得默认短信应用角色，短信恢复尚未开始", Toast.LENGTH_LONG).show()
            }
        }
    }
    var fileRestoreTarget by rememberSaveable(activeSession?.sessionId) { mutableStateOf<Uri?>(null) }
    var fileRestoreFolderName by remember(activeSession?.sessionId) { mutableStateOf<String?>(null) }
    var fileRestoreTargetError by remember(activeSession?.sessionId) { mutableStateOf<String?>(null) }

    // 进程重建恢复 saved Uri 后，在 IO 线程复核目录可写授权并回填可读目录名，失效时自动回退原目录。
    LaunchedEffect(fileRestoreTarget) {
        val target = fileRestoreTarget
        if (target == null) {
            fileRestoreFolderName = null
            return@LaunchedEffect
        }
        val checkResult = withContext(Dispatchers.IO) {
            runCatching {
                val doc = DocumentFile.fromTreeUri(context, target)
                val writable = doc?.canWrite() == true
                val name = doc?.name?.takeIf { it.isNotBlank() }
                    ?: Uri.decode(target.lastPathSegment.orEmpty()).ifBlank { "所选目录" }
                writable to name
            }.getOrElse { false to "" }
        }
        if (checkResult.first) {
            fileRestoreFolderName = checkResult.second
        } else {
            fileRestoreTarget = null
            fileRestoreFolderName = null
            fileRestoreTargetError = "上次选择的目录授权已失效或不可写，已回退为原目录"
        }
    }

    val restoreDirectoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        coroutineScope.launch {
            val persisted = runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                true
            }.getOrDefault(false)
            val docCheck = withContext(Dispatchers.IO) {
                runCatching {
                    val doc = DocumentFile.fromTreeUri(context, uri)
                    val writable = doc?.canWrite() == true
                    val name = doc?.name?.takeIf { it.isNotBlank() }
                        ?: Uri.decode(uri.lastPathSegment.orEmpty()).ifBlank { "所选目录" }
                    writable to name
                }.getOrElse { false to "" }
            }
            if (!docCheck.first) {
                fileRestoreTarget = null
                fileRestoreFolderName = null
                fileRestoreTargetError = "所选目录不可写或未授予读写权限，请重新选择"
            } else {
                fileRestoreTarget = uri
                fileRestoreFolderName = docCheck.second
                fileRestoreTargetError = if (persisted) {
                    null
                } else {
                    "当前目录仅本次会话临时授权，应用重启后需重新选择"
                }
            }
        }
    }

    val selectScopedAll = {
        if (onApplyScopeSelection != null) {
            val outOfScopeSelected = uiState.selectedRestoreIds - scopedArchiveIds
            onApplyScopeSelection(outOfScopeSelected + scopedArchiveIds)
        } else {
            onSelectAll()
        }
    }
    val clearScopedSelection = {
        if (onApplyScopeSelection != null) {
            onApplyScopeSelection(uiState.selectedRestoreIds - scopedArchiveIds)
        } else {
            onClearSelection()
        }
    }
    val launchScopedRestore: (String?) -> Unit = { passphrase ->
        if (onApplyScopeSelection != null && uiState.selectedRestoreIds != selectedInScopeIds) {
            onApplyScopeSelection(selectedInScopeIds)
        }
        val restoreTarget = fileRestoreTarget.takeIf { hasFileArchives }
        val includesSmsArchive = selectedInScope.any { it.extendedDataType == ExtendedDataType.SMS }
        val roleManager = context.getSystemService(RoleManager::class.java)
        if (includesSmsArchive && roleManager?.isRoleHeld(RoleManager.ROLE_SMS) != true) {
            if (roleManager?.isRoleAvailable(RoleManager.ROLE_SMS) == true) {
                pendingSmsRoleRestore = passphrase to restoreTarget
                showSmsRolePrompt = true
            } else {
                Toast.makeText(context, "此设备当前无法申请默认短信应用角色，短信恢复尚未开始", Toast.LENGTH_LONG).show()
            }
        } else {
            continueRestoreAfterSmsRole(passphrase, restoreTarget)
        }
    }

    var showRootRestoreHint by remember { mutableStateOf(false) }
    var showPassphrasePrompt by remember { mutableStateOf(false) }
    var editingNoteTarget by remember { mutableStateOf<ArchiveRecord?>(null) }
    var noteDraft by remember { mutableStateOf("") }

    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU

    // 自定义快照备注编辑弹窗。
    val noteTarget = editingNoteTarget

    if (showSmsRolePrompt) {
        AlertDialog(
            onDismissRequest = {
                showSmsRolePrompt = false
                pendingSmsRoleRestore = null
            },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            title = {
                Text(
                    "恢复短信需要系统授权",
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onSurface
                )
            },
            text = {
                Text(
                    "Android 只允许默认短信应用写入短信库。继续后，系统会让你把 CrateBackup 临时设为默认短信应用。" +
                        "本应用目前只支持短信归档恢复，不提供完整短信/MMS 收发界面，期间可能影响新消息处理。" +
                        "恢复完成后，请在系统“默认应用 - 短信应用”中切回原短信应用。",
                    color = scheme.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSmsRolePrompt = false
                        val pending = pendingSmsRoleRestore
                        val roleManager = context.getSystemService(RoleManager::class.java)
                        if (pending == null) return@TextButton
                        if (roleManager?.isRoleHeld(RoleManager.ROLE_SMS) == true) {
                            pendingSmsRoleRestore = null
                            continueRestoreAfterSmsRole(pending.first, pending.second)
                        } else if (roleManager?.isRoleAvailable(RoleManager.ROLE_SMS) == true) {
                            smsRoleRequestLauncher.launch(roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS))
                        } else {
                            pendingSmsRoleRestore = null
                            Toast.makeText(context, "此设备当前无法申请默认短信应用角色", Toast.LENGTH_LONG).show()
                        }
                    }
                ) {
                    Text("继续并打开系统授权")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showSmsRolePrompt = false
                        pendingSmsRoleRestore = null
                    }
                ) {
                    Text("取消短信恢复")
                }
            }
        )
    }

    if (noteTarget != null) {
        AlertDialog(
            onDismissRequest = { editingNoteTarget = null },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            title = { Text("编辑快照备注", style = MaterialTheme.typography.titleLarge, color = scheme.onSurface) },
            text = {
                OutlinedTextField(
                    value = noteDraft,
                    onValueChange = { noteDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("例如：刷机前留档、DCIM/Camera") },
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
        val needsPassphrase = selectedInScope.any { it.encrypted } &&
            uiState.settings.defaultPassphrase.isBlank()
        if (needsPassphrase) {
            showPassphrasePrompt = true
        } else {
            launchScopedRestore(null)
        }
    }

    // Root / 私有数据批量恢复前的保登录态说明确认弹窗（四态主题高对比配色）。
    if (showRootRestoreHint) {
        AlertDialog(
            onDismissRequest = { showRootRestoreHint = false },
            containerColor = scheme.surfaceContainerHigh,
            shape = RoundedCornerShape(22.dp),
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Restore,
                    contentDescription = null,
                    tint = scheme.primary
                )
            },
            title = {
                Text(
                    text = "确认批量还原 ${selectedInScope.size} 项归档？",
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onSurface
                )
            },
            text = {
                Text(
                    text = "将自动还原所选应用本体、应用数据与登录状态及必要权限，尽可能保留原样。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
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
                launchScopedRestore(passphrase)
            }
        )
    }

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
                            text = if (restoreScope == RestoreScope.ALL) "全选本批次" else "全选当前范围",
                            containerColor = CrateColors.StampGreenLight,
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = {
                                selectScopedAll()
                                showFilterSheet = false
                            }
                        )
                        CartoonButton(
                            text = if (restoreScope == RestoreScope.ALL) "清空已选" else "清空当前范围",
                            containerColor = CrateColors.KraftPaperSurface,
                            enabled = selectedInScope.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                            shadowOffset = 2.dp,
                            onClick = {
                                clearScopedSelection()
                                showFilterSheet = false
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }

    val defaultPassphrase = uiState.settings.defaultPassphrase.ifBlank { null }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
    ) {
        // 1. 顶部导航栏：返回 + 批次标题/当前范围徽章 + 搜索切换 + 全选勾选框。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { (onBackToScope ?: onNavigateBack).invoke() }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = if (onBackToScope != null) "返回选择范围" else "返回仓库",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = activeSession?.label ?: "选择要恢复的明细",
                        style = MaterialTheme.typography.titleLarge.copy(
                            color = scheme.onBackground,
                            fontWeight = FontWeight.Black
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    AnimatedVisibility(
                        visible = restoreScope != RestoreScope.ALL,
                        enter = MotionTokens.badgePopEnter(reducedMotion),
                        exit = MotionTokens.badgePopExit(reducedMotion)
                    ) {
                        AnimatedContent(
                            targetState = restoreScope.badgeLabel,
                            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                            label = "restoreScopeBadgeLabel"
                        ) { label ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(semantics.accentContainer)
                                    .padding(horizontal = 7.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        color = semantics.onAccentContainer,
                                        fontWeight = FontWeight.ExtraBold
                                    )
                                )
                            }
                        }
                    }
                }
                Text(
                    text = "当前范围 ${scopedArchives.size} 项 · 已选 ${selectedInScope.size} 项",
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
                    contentDescription = if (allScopedSelected) "取消全选当前范围" else "全选当前范围"
                },
                enabled = scopedArchives.isNotEmpty(),
                onClick = {
                    if (allScopedSelected) clearScopedSelection() else selectScopedAll()
                }
            ) {
                RestoreSelectionCheckbox(checked = allScopedSelected, reducedMotion = reducedMotion)
            }
        }

        // 2. 三步式恢复向导顶部进度条：1 选批次 ✓ -> 2 选范围 ✓ -> 3 选明细 ●。
        RestoreWizardStepBar(
            currentStep = 3,
            onClickStep2 = onBackToScope
        )

        // 3. 平滑展开/收起搜索输入框。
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
                        text = when (restoreScope) {
                            RestoreScope.MEDIA_ONLY -> "搜索相册名称、文件夹或备注"
                            RestoreScope.EXTENDED_ONLY -> "搜索扩展数据类型、目录或备注"
                            else -> "搜索应用名、包名、版本号或备注"
                        },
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

        // 4. 顶部工具栏：按恢复范围动态展示分类 / 扩展子类型 / 文件夹过滤胶囊，右侧固定「筛选」与「刷新」。
        val sortTag = buildString {
            append(if (sortField == AppSortField.SIZE) "大小" else "名称")
            append(if (sortDirection == SortDirection.DESC) "↓" else "↑")
        }
        StickyFilterToolbar(
            filterLabel = "筛选 $sortTag",
            filterHighlighted = sortField != AppSortField.SIZE ||
                sortDirection != SortDirection.DESC ||
                selectedFolderFilter != null ||
                selectedExtendedTypeName != null,
            onFilterClick = { showFilterSheet = true },
            onRefreshClick = onRefreshArchives
        ) {
            when (restoreScope) {
                RestoreScope.MEDIA_ONLY -> {
                    item(key = "folder_all") {
                        CartoonChip(
                            text = "全部相册 ${scopedArchives.size}",
                            containerColor = if (selectedFolderFilter == null) {
                                CrateColors.TapeAmber
                            } else {
                                CrateColors.KraftPaperSurface
                            },
                            onClick = { selectedFolderFilter = null }
                        )
                    }
                    items(
                        items = availableFolderLabels,
                        key = { "folder_$it" }
                    ) { folder ->
                        CartoonChip(
                            text = folder,
                            icon = Icons.Rounded.Folder,
                            containerColor = if (selectedFolderFilter == folder) {
                                CrateColors.TapeAmber
                            } else {
                                CrateColors.KraftPaperSurface
                            },
                            onClick = {
                                selectedFolderFilter = if (selectedFolderFilter == folder) null else folder
                            }
                        )
                    }
                }

                RestoreScope.EXTENDED_ONLY -> {
                    item(key = "ext_all") {
                        CartoonChip(
                            text = "全部扩展 ${scopedArchives.size}",
                            containerColor = if (selectedExtendedTypeName == null && selectedFolderFilter == null) {
                                CrateColors.TapeAmber
                            } else {
                                CrateColors.KraftPaperSurface
                            },
                            onClick = {
                                selectedExtendedTypeName = null
                                selectedFolderFilter = null
                            }
                        )
                    }
                    items(
                        items = availableExtendedTypes,
                        key = { "ext_type_${it.name}" }
                    ) { extType ->
                        val selected = selectedExtendedTypeName == extType.name
                        CartoonChip(
                            text = extType.label,
                            containerColor = if (selected) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                            onClick = {
                                selectedExtendedTypeName = if (selected) null else extType.name
                            }
                        )
                    }
                    if (availableFolderLabels.size > 1) {
                        items(
                            items = availableFolderLabels,
                            key = { "ext_folder_$it" }
                        ) { folder ->
                            val selected = selectedFolderFilter == folder
                            CartoonChip(
                                text = folder,
                                icon = Icons.Rounded.Folder,
                                containerColor = if (selected) {
                                    CrateColors.StampGreenLight
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                onClick = {
                                    selectedFolderFilter = if (selected) null else folder
                                }
                            )
                        }
                    }
                }

                else -> {
                    items(
                        items = availableCategories,
                        key = { it.name }
                    ) { category ->
                        val count = categoryCounts[category] ?: 0
                        val selected = effectiveCategory == category
                        val chipLabel = if (count > 0) "${category.label} $count" else category.label
                        CartoonChip(
                            text = chipLabel,
                            containerColor = if (selected) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                            onClick = { selectedCategory = category }
                        )
                    }
                }
            }
        }

        // 5. 高性能竖版待恢复明细列表（预计算不可变模型 + 稳定 key/contentType + 无 FlowRow 与按压动画开销）。
        val listState = when {
            scopedArchives.isEmpty() && visibleFailedApps.isEmpty() -> RestoreSelectionListState.SCOPE_EMPTY
            visibleRowModels.isEmpty() && visibleFailedApps.isEmpty() -> RestoreSelectionListState.FILTER_EMPTY
            else -> RestoreSelectionListState.LIST
        }
        AnimatedContent(
            targetState = listState,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            label = "restoreSelectionListState"
        ) { state ->
            Box(modifier = Modifier.fillMaxSize()) {
                when (state) {
                    RestoreSelectionListState.SCOPE_EMPTY -> {
                        CartoonCard(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                            containerColor = CrateColors.KraftPaperSurface
                        ) {
                            Text(
                                text = "当前恢复范围内暂无可恢复的归档记录",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }

                    RestoreSelectionListState.FILTER_EMPTY -> {
                        CartoonCard(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                            containerColor = CrateColors.KraftPaperSurface
                        ) {
                            Text(
                                text = "没有匹配的归档或失败记录",
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }

                    RestoreSelectionListState.LIST -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (visibleFailedApps.isNotEmpty()) {
                                item(key = "hdr_failed_apps", contentType = "section_header") {
                                    RestoreSectionTitle(
                                        text = "备份失败 (${visibleFailedApps.size})",
                                        color = scheme.error,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                    )
                                }
                                itemsIndexed(
                                    items = visibleFailedApps,
                                    // 附加索引避免同批次内相同 appKey 的重试失败记录引发 key 冲突。
                                    key = { index, failure -> "failed_${index}_${failure.appKey}" },
                                    contentType = { _, _ -> "failed_app" }
                                ) { _, failure ->
                                    RestoreFailureCard(
                                        failure = failure,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                    )
                                }
                            }

                            if (appRows.isNotEmpty()) {
                                item(key = "hdr_apps", contentType = "section_header") {
                                    RestoreSectionTitle(
                                        text = "可恢复应用 (${appRows.size})",
                                        color = scheme.primary,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                    )
                                }
                                items(
                                    items = appRows,
                                    key = { it.id },
                                    contentType = { "app_archive" }
                                ) { rowModel ->
                                    RestoreArchiveRowCard(
                                        rowModel = rowModel,
                                        selected = rowModel.id in uiState.selectedRestoreIds,
                                        reducedMotion = reducedMotion,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring),
                                        onToggle = { onToggleArchive(rowModel.id) },
                                        onBrowse = { onBrowseArchive(rowModel.archive, defaultPassphrase) },
                                        onEditNote = {
                                            editingNoteTarget = rowModel.archive
                                            noteDraft = rowModel.archive.note
                                        },
                                        onToggleLock = { onToggleArchiveLock(rowModel.id) }
                                    )
                                }
                            }

                            if (mediaRows.isNotEmpty()) {
                                item(key = "hdr_media", contentType = "section_header") {
                                    RestoreSectionTitle(
                                        text = "相册照片与视频 (${mediaRows.size})",
                                        color = scheme.primary,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                    )
                                }
                                items(
                                    items = mediaRows,
                                    key = { it.id },
                                    contentType = { "media_archive" }
                                ) { rowModel ->
                                    RestoreArchiveRowCard(
                                        rowModel = rowModel,
                                        selected = rowModel.id in uiState.selectedRestoreIds,
                                        reducedMotion = reducedMotion,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring),
                                        onToggle = { onToggleArchive(rowModel.id) },
                                        onBrowse = { onBrowseArchive(rowModel.archive, defaultPassphrase) },
                                        onEditNote = {
                                            editingNoteTarget = rowModel.archive
                                            noteDraft = rowModel.archive.note
                                        },
                                        onToggleLock = { onToggleArchiveLock(rowModel.id) }
                                    )
                                }
                            }

                            if (otherExtRows.isNotEmpty()) {
                                item(key = "hdr_ext", contentType = "section_header") {
                                    RestoreSectionTitle(
                                        text = "其他扩展数据 (${otherExtRows.size})",
                                        color = scheme.primary,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring)
                                    )
                                }
                                items(
                                    items = otherExtRows,
                                    key = { it.id },
                                    contentType = { "extended_archive" }
                                ) { rowModel ->
                                    RestoreArchiveRowCard(
                                        rowModel = rowModel,
                                        selected = rowModel.id in uiState.selectedRestoreIds,
                                        reducedMotion = reducedMotion,
                                        modifier = Modifier.animateItem(placementSpec = MotionTokens.SmoothPlacementSpring),
                                        onToggle = { onToggleArchive(rowModel.id) },
                                        onBrowse = { onBrowseArchive(rowModel.archive, defaultPassphrase) },
                                        onEditNote = {
                                            editingNoteTarget = rowModel.archive
                                            noteDraft = rowModel.archive.note
                                        },
                                        onToggleLock = { onToggleArchiveLock(rowModel.id) }
                                    )
                                }
                            }

                            item(key = "restore_list_bottom_spacer", contentType = "spacer") {
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                        }
                    }
                }
            }
        }

        // 6. 底部常驻汇总与「开始恢复」主行动栏（完整适配四态主题）。
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = scheme.surfaceContainer,
            border = if (isMd3) {
                BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = 0.5f))
            } else {
                BorderStroke(2.dp, semantics.borderColor)
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AnimatedContent(
                        targetState = selectedInScope.size,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "restoreSelectedCount"
                    ) { count ->
                        Text(
                            text = "已选 $count / ${scopedArchives.size} 项",
                            style = MaterialTheme.typography.titleMedium.copy(
                                color = scheme.onSurface,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                    AnimatedContent(
                        targetState = selectedTotalBytes,
                        transitionSpec = {
                            MotionTokens.metricTickerSpec(
                                forward = targetState >= initialState,
                                reducedMotion = reducedMotion
                            )
                        },
                        label = "restoreSelectedBytes"
                    ) { bytes ->
                        Text(
                            text = "共 ${formatBytes(bytes)}",
                            style = MaterialTheme.typography.labelLarge.copy(
                                color = semantics.onSuccessContainer,
                                fontWeight = FontWeight.ExtraBold
                            )
                        )
                    }
                }

                AnimatedVisibility(
                    visible = hasFileArchives,
                    enter = MotionTokens.expandCollapseEnter(reducedMotion),
                    exit = MotionTokens.expandCollapseExit(reducedMotion)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val targetLabel = if (fileRestoreTarget == null) {
                                "文件恢复到原目录"
                            } else {
                                "文件恢复到：${fileRestoreFolderName ?: "所选目录"}"
                            }
                            AnimatedContent(
                                targetState = targetLabel,
                                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                                modifier = Modifier.weight(1f),
                                label = "fileRestoreTargetLabel"
                            ) { label ->
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            TextButton(onClick = { restoreDirectoryPicker.launch(null) }) { Text("另选目录") }
                            AnimatedVisibility(
                                visible = fileRestoreTarget != null,
                                enter = MotionTokens.badgePopEnter(reducedMotion),
                                exit = MotionTokens.badgePopExit(reducedMotion)
                            ) {
                                TextButton(
                                    onClick = {
                                        fileRestoreTarget = null
                                        fileRestoreFolderName = null
                                        fileRestoreTargetError = null
                                    }
                                ) { Text("用原目录") }
                            }
                        }
                        AnimatedVisibility(
                            visible = !fileRestoreTargetError.isNullOrBlank(),
                            enter = MotionTokens.expandCollapseEnter(reducedMotion),
                            exit = MotionTokens.expandCollapseExit(reducedMotion)
                        ) {
                            Text(
                                text = fileRestoreTargetError.orEmpty(),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.error
                            )
                        }
                    }
                }

                CartoonButton(
                    text = if (selectedInScope.isNotEmpty()) {
                        "开始拆箱恢复 (${selectedInScope.size})"
                    } else {
                        "请先勾选至少一个归档"
                    },
                    leadingIcon = Icons.Rounded.Restore,
                    enabled = selectedInScope.isNotEmpty(),
                    containerColor = if (isMd3) scheme.primary else CrateColors.AcrylicMint,
                    contentColor = if (isMd3) scheme.onPrimary else CrateColors.InkOutline,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        val hasRootPrivate = selectedInScope.any {
                            !it.isExtendedData && (it.backupMode == BackupMode.ROOT || it.includesPrivateData)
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

/**
 * 恢复明细列表的分组小标题。
 *
 * @param text 标题文案。
 * @param color 标题文字颜色。
 * @param modifier 外部布局修饰符。
 */
@Composable
private fun RestoreSectionTitle(
    text: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium.copy(
            color = color,
            fontWeight = FontWeight.ExtraBold
        ),
        modifier = modifier.padding(top = 4.dp, bottom = 2.dp)
    )
}

/**
 * 展示单条备份失败记录的错误提示卡片。
 *
 * @param failure 备份失败记录元数据。
 * @param modifier 外部布局修饰符。
 */
@Composable
private fun RestoreFailureCard(
    failure: BackupFailureRecord,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val shape = RoundedCornerShape(16.dp)
    val sanitizedReason = remember(failure.reason) {
        BackupFailureDetails.sanitizeFailureReason(failure.reason)
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = scheme.errorContainer.copy(alpha = 0.52f),
        border = if (isMd3) null else BorderStroke(1.5.dp, semantics.borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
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
                    color = scheme.onErrorContainer
                )
                Text(
                    text = "${failure.packageName} · ${failure.userLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onErrorContainer.copy(alpha = 0.82f)
                )
                Text(
                    text = "失败原因：$sanitizedReason",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onErrorContainer
                )
                if (failure.possibleCause.isNotBlank()) {
                    Text(
                        text = "可能原因：${failure.possibleCause}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onErrorContainer.copy(alpha = 0.9f)
                    )
                }
            }
        }
    }
}

/**
 * 恢复明细列表的高性能单行归档卡片。
 *
 * 性能优化设计：
 * - 不使用带按压弹簧动画订阅的 `CartoonCard(onClick = ...)`，避免每次滚动回收重建动画状态；
 * - 仅对背景/描边色与勾选/锁图标使用轻量状态过渡动画，保持高帧率；
 * - 不使用多遍测量的 `FlowRow`，改为单行副标题 + 最多 3 枚扁平微徽章的单遍 `Row`；
 * - 底部快捷操作栏采用轻量 `RestoreInlineActionChip`，减少嵌套 `Surface` 节点数量。
 *
 * @param rowModel 预计算的不可变行展示模型。
 * @param selected 当前行是否已勾选待恢复。
 * @param reducedMotion 是否开启减弱动效。
 * @param modifier 外部布局修饰符（供列表项重排动画透传）。
 * @param onToggle 切换勾选状态回调。
 * @param onBrowse 打开归档内部文件浏览器回调。
 * @param onEditNote 打开备注编辑弹窗回调。
 * @param onToggleLock 切换锁定防误删状态回调。
 */
@Composable
private fun RestoreArchiveRowCard(
    rowModel: RestoreArchiveRowModel,
    selected: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    onToggle: () -> Unit,
    onBrowse: () -> Unit,
    onEditNote: () -> Unit,
    onToggleLock: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val cardShape = RoundedCornerShape(if (isMd3) 18.dp else 16.dp)
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    val bgColor by animateColorAsState(
        targetValue = if (selected) {
            semantics.successContainer.copy(alpha = if (isMd3) 0.55f else 0.72f)
        } else {
            scheme.surfaceContainerLow
        },
        animationSpec = colorSpec,
        label = "restoreRowBg"
    )
    val borderColor by animateColorAsState(
        targetValue = when {
            isMd3 && selected -> scheme.primary.copy(alpha = 0.65f)
            isMd3 -> scheme.outlineVariant.copy(alpha = 0.45f)
            selected -> scheme.primary
            else -> semantics.borderColor
        },
        animationSpec = colorSpec,
        label = "restoreRowBorder"
    )
    val borderWidth = when {
        isMd3 && selected -> 1.5.dp
        isMd3 -> 1.dp
        else -> 1.8.dp
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(bgColor, cardShape)
            .border(BorderStroke(borderWidth, borderColor), cardShape)
            .clickable(onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (rowModel.isExtendedData) {
                    val iconBg = if (rowModel.isMediaArchive) {
                        semantics.cyanContainer
                    } else {
                        semantics.violetContainer
                    }
                    val iconFg = if (rowModel.isMediaArchive) {
                        semantics.onCyanContainer
                    } else {
                        semantics.onVioletContainer
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(iconBg),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = iconForExtendedType(rowModel.archive.extendedDataType),
                            contentDescription = rowModel.title,
                            tint = iconFg,
                            modifier = Modifier.size(23.dp)
                        )
                    }
                } else {
                    AppIconImage(
                        packageName = rowModel.archive.packageName,
                        contentDescription = rowModel.title,
                        size = 44.dp
                    )
                }

                Spacer(modifier = Modifier.width(11.dp))

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = rowModel.title,
                        style = MaterialTheme.typography.titleMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = rowModel.subtitleLine,
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (rowModel.noteText != null) {
                        Text(
                            text = rowModel.noteText,
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = scheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (rowModel.badges.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            rowModel.badges.forEach { badge ->
                                val (bg, fg) = when (badge.tone) {
                                    RestoreBadgeTone.SUCCESS -> semantics.successContainer to semantics.onSuccessContainer
                                    RestoreBadgeTone.ACCENT -> semantics.accentContainer to semantics.onAccentContainer
                                    RestoreBadgeTone.CYAN -> semantics.cyanContainer to semantics.onCyanContainer
                                    RestoreBadgeTone.VIOLET -> semantics.violetContainer to semantics.onVioletContainer
                                    RestoreBadgeTone.DANGER -> scheme.errorContainer to scheme.onErrorContainer
                                    RestoreBadgeTone.NEUTRAL -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
                                }
                                RestoreMicroTag(
                                    text = badge.text,
                                    bg = bg,
                                    fg = fg,
                                    maxWidth = 112.dp
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = rowModel.sizeText,
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = scheme.onSurface,
                            fontWeight = FontWeight.ExtraBold
                        )
                    )
                    RestoreSelectionCheckbox(checked = selected, reducedMotion = reducedMotion)
                }
            }

            HorizontalDivider(
                thickness = 0.8.dp,
                color = scheme.outlineVariant.copy(alpha = 0.45f)
            )

            // 轻量快照快捷工具栏：浏览内容 / 备注 / 锁定防误删。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RestoreInlineActionChip(
                    text = "浏览内容",
                    icon = Icons.Rounded.FolderOpen,
                    highlighted = false,
                    reducedMotion = reducedMotion,
                    onClick = onBrowse
                )
                RestoreInlineActionChip(
                    text = if (rowModel.hasNote) "改备注" else "备注",
                    icon = Icons.Rounded.EditNote,
                    highlighted = rowModel.hasNote,
                    reducedMotion = reducedMotion,
                    onClick = onEditNote
                )
                RestoreInlineActionChip(
                    text = if (rowModel.isLocked) "已锁定" else "锁定",
                    icon = if (rowModel.isLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    highlighted = rowModel.isLocked,
                    reducedMotion = reducedMotion,
                    onClick = onToggleLock
                )
            }
        }
    }
}

/**
 * 列表行底部使用的零 `Surface` 轻量快捷操作胶囊，兼顾四态主题对比度与滑动帧率。
 *
 * @param text 按钮短文案。
 * @param icon 前置矢量图标。
 * @param highlighted 是否使用强调高亮底色。
 * @param reducedMotion 是否开启减弱动效。
 * @param onClick 点击回调。
 */
@Composable
private fun RestoreInlineActionChip(
    text: String,
    icon: ImageVector,
    highlighted: Boolean,
    reducedMotion: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val shape = RoundedCornerShape(9.dp)
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    val bg by animateColorAsState(
        targetValue = if (highlighted) semantics.accentContainer else scheme.surfaceContainerHigh,
        animationSpec = colorSpec,
        label = "inlineActionBg"
    )
    val fg by animateColorAsState(
        targetValue = if (highlighted) semantics.onAccentContainer else scheme.onSurface,
        animationSpec = colorSpec,
        label = "inlineActionFg"
    )

    Row(
        modifier = Modifier
            .clip(shape)
            .background(bg, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        AnimatedContent(
            targetState = icon,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            label = "inlineActionIcon"
        ) { targetIcon ->
            Icon(
                imageVector = targetIcon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(13.dp)
            )
        }
        AnimatedContent(
            targetState = text,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            label = "inlineActionText"
        ) { targetText ->
            Text(
                text = targetText,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = fg,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 1
            )
        }
    }
}

/**
 * 恢复页顶部全选按钮与列表行共用的勾选方框。
 *
 * @param checked 是否已选中。
 * @param reducedMotion 是否开启减弱动效。
 */
@Composable
private fun RestoreSelectionCheckbox(
    checked: Boolean,
    reducedMotion: Boolean
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val boxShape = RoundedCornerShape(8.dp)
    val colorSpec = MotionTokens.colorSpec(reducedMotion = reducedMotion)
    val checkedBg = if (isMd3) scheme.primary else CrateColors.AcrylicMint
    val checkedFg = if (isMd3) scheme.onPrimary else CrateColors.InkOutline
    val boxBg by animateColorAsState(
        targetValue = if (checked) checkedBg else scheme.background,
        animationSpec = colorSpec,
        label = "restoreCheckboxBg"
    )
    val boxBorder by animateColorAsState(
        targetValue = if (checked) scheme.primary else semantics.borderColor,
        animationSpec = colorSpec,
        label = "restoreCheckboxBorder"
    )
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(boxShape)
            .background(boxBg)
            .border(
                width = if (isMd3) 1.5.dp else 2.dp,
                color = boxBorder,
                shape = boxShape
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
                contentDescription = "已勾选恢复",
                tint = checkedFg,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * 恢复选择行内的紧凑微标签，支持限制最大宽度并在超长时省略。
 *
 * @param text 标签文本。
 * @param bg 背景填充色。
 * @param fg 前景文字色。
 * @param maxWidth 可选最大宽度上限。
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
            .padding(horizontal = 6.dp, vertical = 2.dp),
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
