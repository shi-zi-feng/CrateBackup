package io.cratebackup.app.ui.screens

import android.text.format.Formatter
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.extended.RootStorageFiles
import io.cratebackup.app.extended.UserFileBackup
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 文件备份来源选择弹窗诊断日志标签（仅记录阶段与异常摘要，不输出私密路径）。 */
private const val TAG = "UserFileBackupPicker"

/**
 * 弹窗内部单容器多步骤视图枚举，用于驱动方向性水平滑入滑出转场。
 *
 * @property depth 视图层级深度（清单为 0，Root 浏览为 1，来源项细选为 2）。
 */
private enum class FilePickerStep(val depth: Int) {
    /** 已添加的备份来源清单页。 */
    LIST(0),

    /** Root 共享存储目录浏览页。 */
    ROOT_BROWSER(1),

    /** 单个来源目录内直属文件与子文件夹勾选页。 */
    SOURCE_EDIT(2)
}

/**
 * 计算共享存储相对路径的目录深度，用于判断浏览器前进或返回方向。
 *
 * @param relativePath 相对共享存储根目录的路径，空串表示根目录。
 * @return 根目录返回 0，每增加一级子目录递增 1。
 */
private fun relativePathDepth(relativePath: String): Int =
    if (relativePath.isEmpty()) 0 else relativePath.count { it == '/' } + 1

/**
 * 累计添加多个目录到同一次备份的单一容器弹窗。
 *
 * 通过单层 [AlertDialog] 配合 [AnimatedContent] 完成「来源清单 ↔ Root 浏览 ↔ 子项勾选」连续转场，
 * 避免切换步骤时销毁重建弹窗引发闪烁；Root 可用时仍保留系统 SAF 选择器作为并行入口与失败降级方案。
 *
 * @param initialSelections 上次保存的来源清单。
 * @param rootAvailable 当前设备是否可使用 Root 浏览共享存储。
 * @param onDismiss 关闭时保留此前确认的配置。
 * @param onConfirm 以一次回调提交全部来源及勾选项。
 */
@Composable
internal fun UserFileBackupPicker(
    initialSelections: List<UserFileBackup.Selection>,
    rootAvailable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (List<UserFileBackup.Selection>) -> Unit
) {
    val context = LocalContext.current
    val reducedMotion = rememberReducedMotionEnabled()
    val rootShell = remember { RootShellHelper() }

    var draft by rememberSaveable { mutableStateOf(UserFileBackup.encodeSelections(initialSelections)) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var rootBrowsing by rememberSaveable { mutableStateOf(false) }

    val selections = remember(draft) { UserFileBackup.decodeSelections(draft) }
    val editingSelection = remember(editing) { UserFileBackup.decodeSelections(editing).singleOrNull() }
    val currentStep = when {
        rootBrowsing -> FilePickerStep.ROOT_BROWSER
        editingSelection != null -> FilePickerStep.SOURCE_EDIT
        else -> FilePickerStep.LIST
    }

    // 用非快照引用缓存最近一次编辑中的来源，避免组合期间写 MutableState，同时确保退场滑出帧完整渲染。
    val lastEditingSelectionRef = remember { arrayOfNulls<UserFileBackup.Selection>(1) }
    if (editingSelection != null) {
        lastEditingSelectionRef[0] = editingSelection
    }
    val activeSelection = editingSelection ?: lastEditingSelectionRef[0]
    val activeLocation = activeSelection?.location.orEmpty()
    val editingExisting = remember(selections, activeLocation) {
        activeLocation.isNotEmpty() && selections.any { it.location == activeLocation }
    }

    // Root 浏览步骤状态（按路径映射存储结果，兼顾零旧数据闪现与子目录滑移退场帧完整显示）。
    var rootPath by rememberSaveable { mutableStateOf("") }
    var rootEntriesByPath by remember {
        mutableStateOf<Map<String, List<UserFileBackup.SourceDocument>>>(emptyMap())
    }
    var rootErrorPath by remember { mutableStateOf<String?>(null) }
    val rootDisplayName = rootPath.substringAfterLast('/').ifBlank { "内部共享存储" }

    // 单个来源直属项勾选步骤状态（按来源标识绑定结果并保留 rememberSaveable 草稿）。
    var checkedIds by rememberSaveable(activeLocation) {
        mutableStateOf(ArrayList(activeSelection?.documentIds.orEmpty()))
    }
    var wholeFolder by rememberSaveable(activeLocation) {
        mutableStateOf(editingExisting && activeSelection?.documentIds.isNullOrEmpty())
    }
    var sourceFolderName by remember(activeLocation) {
        mutableStateOf(activeSelection?.name.orEmpty())
    }
    var sourceEntriesByLocation by remember(activeLocation) {
        mutableStateOf<Pair<String, List<UserFileBackup.SourceDocument>>?>(null)
    }
    var sourceErrorLocation by remember(activeLocation) { mutableStateOf<String?>(null) }

    val directoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                UserFileBackup.keepSourcePermission(context.contentResolver, uri)
                val selection = selections.firstOrNull { it.tree == uri }
                    ?: UserFileBackup.Selection(uri, "所选目录", emptySet())
                editing = UserFileBackup.encodeSelections(listOf(selection))
                rootBrowsing = false
            } catch (error: SecurityException) {
                Log.w(TAG, "持久化 SAF 目录授权失败", error)
                Toast.makeText(context, "无法保存目录授权，请重新选择", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 进入 Root 浏览或路径变化时异步枚举目录直属项。
    LaunchedEffect(currentStep == FilePickerStep.ROOT_BROWSER, rootPath) {
        if (currentStep != FilePickerStep.ROOT_BROWSER) return@LaunchedEffect
        val targetPath = rootPath
        rootErrorPath = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                RootStorageFiles.list(context, rootShell, targetPath)
            }.sortedWith(compareByDescending<UserFileBackup.SourceDocument> { it.isDirectory }.thenBy { it.name })
            rootEntriesByPath = rootEntriesByPath + (targetPath to loaded)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Root 浏览共享存储目录失败（层级=${relativePathDepth(targetPath)}）", error)
            rootEntriesByPath = rootEntriesByPath - targetPath
            rootErrorPath = targetPath
        }
    }

    // 进入单来源勾选页或来源变化时异步加载直属文件与子文件夹。
    LaunchedEffect(currentStep == FilePickerStep.SOURCE_EDIT, editingSelection?.location) {
        val targetSelection = editingSelection ?: return@LaunchedEffect
        if (currentStep != FilePickerStep.SOURCE_EDIT) return@LaunchedEffect
        val targetLocation = targetSelection.location
        sourceEntriesByLocation = null
        sourceErrorLocation = null
        try {
            val (resolvedName, items) = withContext(Dispatchers.IO) {
                val tree = targetSelection.tree
                val entries = if (tree == null) {
                    RootStorageFiles.list(context, rootShell, targetSelection.rootPath.orEmpty())
                } else {
                    UserFileBackup.listChildren(context.contentResolver, tree)
                }
                val displayName = tree?.let { DocumentFile.fromTreeUri(context, it)?.name } ?: targetSelection.name
                displayName to entries.sortedWith(
                    compareByDescending<UserFileBackup.SourceDocument> { it.isDirectory }.thenBy { it.name }
                )
            }
            sourceFolderName = resolvedName
            val availableIds = items.mapTo(HashSet()) { it.id }
            checkedIds = ArrayList(checkedIds.filter { it in availableIds })
            sourceEntriesByLocation = targetLocation to items
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val mode = if (targetSelection.tree == null) "root" else "saf"
            Log.w(TAG, "读取备份来源目录内容失败（模式=$mode）", error)
            sourceErrorLocation = targetLocation
        }
    }

    val currentRootEntries = rootEntriesByPath[rootPath]
    val currentSourceEntries = sourceEntriesByLocation?.takeIf { it.first == activeLocation }?.second

    val dialogTitle = when (currentStep) {
        FilePickerStep.LIST -> "文件备份来源"
        FilePickerStep.ROOT_BROWSER -> rootDisplayName
        FilePickerStep.SOURCE_EDIT -> sourceFolderName.ifBlank { "所选目录" }
    }

    val handleStepDismiss: () -> Unit = {
        when (currentStep) {
            FilePickerStep.ROOT_BROWSER -> rootBrowsing = false
            FilePickerStep.SOURCE_EDIT -> editing = null
            FilePickerStep.LIST -> onDismiss()
        }
    }

    val confirmLabel = when (currentStep) {
        FilePickerStep.LIST -> if (selections.isEmpty()) "清空来源" else "加入备份（${selections.size} 个目录）"
        FilePickerStep.ROOT_BROWSER -> "添加当前目录"
        FilePickerStep.SOURCE_EDIT -> "加入此目录"
    }

    val confirmEnabled = when (currentStep) {
        FilePickerStep.LIST -> selections.isNotEmpty() || initialSelections.isNotEmpty()
        // 禁止直接选中共享存储根目录，避免备份体积极大或误将备份输出目录自身递归打包。
        FilePickerStep.ROOT_BROWSER -> currentRootEntries != null && rootPath.isNotEmpty()
        FilePickerStep.SOURCE_EDIT -> currentSourceEntries != null &&
            (currentSourceEntries.isEmpty() || wholeFolder || checkedIds.isNotEmpty())
    }

    AlertDialog(
        onDismissRequest = handleStepDismiss,
        title = {
            AnimatedContent(
                targetState = dialogTitle,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                label = "filePickerTitle"
            ) { title ->
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            AnimatedContent(
                targetState = currentStep,
                transitionSpec = {
                    MotionTokens.directionalHorizontalSlideSpec(
                        forward = targetState.depth >= initialState.depth,
                        reducedMotion = reducedMotion
                    )
                },
                modifier = Modifier.animateContentSize(
                    animationSpec = if (reducedMotion) {
                        snap()
                    } else {
                        tween(MotionTokens.DURATION_STANDARD, easing = MotionTokens.EmphasizedEasing)
                    }
                ),
                label = "filePickerStep"
            ) { step ->
                when (step) {
                    FilePickerStep.LIST -> {
                        UserFileListContent(
                            selections = selections,
                            rootAvailable = rootAvailable,
                            reducedMotion = reducedMotion,
                            onBrowseRoot = {
                                rootEntriesByPath = emptyMap()
                                rootErrorPath = null
                                rootPath = ""
                                rootBrowsing = true
                            },
                            onOpenSafPicker = { directoryPicker.launch(null) },
                            onEditSelection = { selection ->
                                editing = UserFileBackup.encodeSelections(listOf(selection))
                            },
                            onRemoveSelection = { selection ->
                                draft = UserFileBackup.encodeSelections(
                                    selections.filterNot { it.location == selection.location }
                                )
                            }
                        )
                    }

                    FilePickerStep.ROOT_BROWSER -> {
                        RootStorageBrowserContent(
                            path = rootPath,
                            entriesByPath = rootEntriesByPath,
                            errorPath = rootErrorPath,
                            reducedMotion = reducedMotion,
                            onNavigateUp = {
                                rootPath = rootPath.substringBeforeLast('/', "")
                            },
                            onEnterFolder = { folderName ->
                                rootPath = if (rootPath.isEmpty()) folderName else "$rootPath/$folderName"
                            },
                            onFallbackToSaf = {
                                rootBrowsing = false
                                directoryPicker.launch(null)
                            }
                        )
                    }

                    FilePickerStep.SOURCE_EDIT -> {
                        UserFileSourceContent(
                            selectionLocation = activeLocation,
                            entriesByLocation = sourceEntriesByLocation,
                            errorLocation = sourceErrorLocation,
                            wholeFolder = wholeFolder,
                            checkedIds = checkedIds,
                            reducedMotion = reducedMotion,
                            onToggleWholeFolder = { wholeFolder = it },
                            onToggleItem = { documentId, select ->
                                // 直接读取 MutableState 当前值而非重组前的 derived Set 快照，防止同帧连续点击丢失前一次勾选。
                                val updated = LinkedHashSet(checkedIds)
                                if (select) updated.add(documentId) else updated.remove(documentId)
                                checkedIds = ArrayList(updated)
                            }
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = confirmEnabled,
                onClick = {
                    when (currentStep) {
                        FilePickerStep.LIST -> onConfirm(selections)
                        FilePickerStep.ROOT_BROWSER -> {
                            val selection = selections.firstOrNull { it.rootPath == rootPath }
                                ?: UserFileBackup.Selection(null, rootDisplayName, emptySet(), rootPath)
                            editing = UserFileBackup.encodeSelections(listOf(selection))
                            rootBrowsing = false
                        }

                        FilePickerStep.SOURCE_EDIT -> {
                            val target = activeSelection ?: return@TextButton
                            val ids = if (wholeFolder) emptySet() else checkedIds.toSet()
                            val updated = target.copy(
                                name = sourceFolderName.ifBlank { target.name },
                                documentIds = ids
                            )
                            draft = UserFileBackup.encodeSelections(
                                selections.filterNot { it.location == updated.location } + updated
                            )
                            editing = null
                        }
                    }
                }
            ) {
                AnimatedContent(
                    targetState = confirmLabel,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "filePickerConfirmLabel"
                ) { text ->
                    Text(text)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = handleStepDismiss) {
                AnimatedContent(
                    targetState = if (currentStep == FilePickerStep.LIST) "取消" else "返回",
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "filePickerDismissLabel"
                ) { text ->
                    Text(text)
                }
            }
        }
    )
}

/**
 * 渲染已添加的文件备份来源清单及新增入口，Root 可用时同时提供 Root 浏览与系统 SAF 选择器。
 *
 * @param selections 当前已加入草稿的来源列表。
 * @param rootAvailable 当前是否可用 Root 浏览共享存储。
 * @param reducedMotion 是否启用减弱动效。
 * @param onBrowseRoot 打开 Root 目录浏览器回调。
 * @param onOpenSafPicker 拉起系统 SAF 目录选择器回调。
 * @param onEditSelection 进入指定来源的直属项勾选页回调。
 * @param onRemoveSelection 移除指定来源回调。
 */
@Composable
private fun UserFileListContent(
    selections: List<UserFileBackup.Selection>,
    rootAvailable: Boolean,
    reducedMotion: Boolean,
    onBrowseRoot: () -> Unit,
    onOpenSafPicker: () -> Unit,
    onEditSelection: (UserFileBackup.Selection) -> Unit,
    onRemoveSelection: (UserFileBackup.Selection) -> Unit
) {
    val itemFadeSpec = if (reducedMotion) {
        snap<Float>()
    } else {
        tween<Float>(MotionTokens.DURATION_FAST, easing = MotionTokens.SmoothMd3Easing)
    }
    val itemPlacementSpec = if (reducedMotion) snap() else MotionTokens.SmoothPlacementSpring

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("添加一个或多个父目录，再勾选要一起备份的文件和子文件夹。")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (rootAvailable) {
                TextButton(onClick = onBrowseRoot) { Text("Root 浏览目录") }
                TextButton(onClick = onOpenSafPicker) { Text("系统选择器") }
            } else {
                TextButton(onClick = onOpenSafPicker) { Text("添加目录") }
            }
        }
        LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
            items(selections, key = { it.location }) { selection ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem(
                            fadeInSpec = itemFadeSpec,
                            placementSpec = itemPlacementSpec,
                            fadeOutSpec = itemFadeSpec
                        ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(selection.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (selection.documentIds.isEmpty()) "整个目录" else "已选 ${selection.documentIds.size} 项",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = { onEditSelection(selection) }) { Text("编辑") }
                    TextButton(onClick = { onRemoveSelection(selection) }) { Text("移除") }
                }
            }
        }
    }
}

/**
 * 渲染单个来源目录下的直属文件与子文件夹勾选列表。
 *
 * @param selectionLocation 当前来源唯一标识，用于匹配加载结果并避免切页闪现旧数据。
 * @param entriesByLocation 与来源标识配对的异步目录列表。
 * @param errorLocation 最近一次读取失败的来源标识。
 * @param wholeFolder 是否整目录备份。
 * @param checkedIds 当前已勾选的直属项标识列表。
 * @param reducedMotion 是否启用减弱动效。
 * @param onToggleWholeFolder 切换整目录备份开关回调。
 * @param onToggleItem 切换单个直属项勾选状态回调。
 */
@Composable
private fun UserFileSourceContent(
    selectionLocation: String,
    entriesByLocation: Pair<String, List<UserFileBackup.SourceDocument>>?,
    errorLocation: String?,
    wholeFolder: Boolean,
    checkedIds: List<String>,
    reducedMotion: Boolean,
    onToggleWholeFolder: (Boolean) -> Unit,
    onToggleItem: (String, Boolean) -> Unit
) {
    val hasError = errorLocation == selectionLocation
    val entries = entriesByLocation?.takeIf { it.first == selectionLocation }?.second
    val viewState = when {
        hasError -> 0
        entries == null -> 1
        entries.isEmpty() -> 2
        else -> 3
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("勾选要备份的文件和子文件夹。勾选文件夹会包含它的全部内容。")
        AnimatedContent(
            targetState = viewState,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            label = "sourcePickerState"
        ) { state ->
            when (state) {
                0 -> Text(
                    text = "无法读取该目录，请检查授权后重新添加。",
                    color = MaterialTheme.colorScheme.error
                )

                1 -> CircularProgressIndicator()

                2 -> Text("此目录为空，加入后会保留该目录作为备份来源。")

                else -> {
                    val safeEntries = entries.orEmpty()
                    val checkedSet = remember(checkedIds) { checkedIds.toSet() }
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(wholeFolder, role = Role.Checkbox, onValueChange = onToggleWholeFolder),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = wholeFolder, onCheckedChange = null)
                            Text("备份整个所选目录的内容")
                        }
                        LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                            items(safeEntries, key = { it.id }) { document ->
                                val checked = wholeFolder || document.id in checkedSet
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = checked,
                                            enabled = !wholeFolder,
                                            role = Role.Checkbox
                                        ) { select ->
                                            onToggleItem(document.id, select)
                                        },
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null, enabled = !wholeFolder)
                                    Text(
                                        text = if (document.isDirectory) "${document.name}/" else document.name,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 渲染 Root 共享存储目录浏览器内容，支持子目录前进/返回方向性滑移、空目录提示与 SAF 失败降级。
 *
 * @param path 当前浏览的相对根目录路径，空串表示内部共享存储根目录。
 * @param entriesByPath 与路径绑定的异步直属项列表。
 * @param errorPath 最近一次读取失败的路径。
 * @param reducedMotion 是否启用减弱动效。
 * @param onNavigateUp 返回上级目录回调。
 * @param onEnterFolder 进入指定子目录回调。
 * @param onFallbackToSaf Root 读取失败时改用系统 SAF 选择器回调。
 */
@Composable
private fun RootStorageBrowserContent(
    path: String,
    entriesByPath: Map<String, List<UserFileBackup.SourceDocument>>,
    errorPath: String?,
    reducedMotion: Boolean,
    onNavigateUp: () -> Unit,
    onEnterFolder: (String) -> Unit,
    onFallbackToSaf: () -> Unit
) {
    val context = LocalContext.current

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        AnimatedVisibility(
            visible = path.isNotEmpty(),
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            TextButton(onClick = onNavigateUp) { Text("返回上级目录") }
        }
        Text("进入任意可访问文件夹，点击“添加当前目录”加入备份。添加后可再次进入其他文件夹继续添加。")
        AnimatedVisibility(
            visible = path.isEmpty(),
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            Text(
                text = "为避免体积极大或误包含备份目录自身，请先进入具体子文件夹后再添加。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        AnimatedContent(
            targetState = path,
            transitionSpec = {
                MotionTokens.directionalHorizontalSlideSpec(
                    forward = relativePathDepth(targetState) >= relativePathDepth(initialState),
                    reducedMotion = reducedMotion
                )
            },
            label = "rootBrowserPathSlide"
        ) { targetPath ->
            val hasError = errorPath == targetPath
            val entries = entriesByPath[targetPath]
            val paneState = when {
                hasError -> 0
                entries == null -> 1
                entries.isEmpty() -> 2
                else -> 3
            }

            AnimatedContent(
                targetState = paneState,
                transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                label = "rootBrowserPaneState"
            ) { state ->
                when (state) {
                    0 -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Root 无法读取这个目录", color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = onFallbackToSaf) { Text("改用系统选择器") }
                    }

                    1 -> CircularProgressIndicator()

                    2 -> Text(
                        text = if (targetPath.isEmpty()) {
                            "内部共享存储为空或暂不可读，可尝试改用系统选择器。"
                        } else {
                            "此目录为空，可返回上级目录或点击“添加当前目录”。"
                        }
                    )

                    else -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(entries.orEmpty(), key = { it.id }) { document ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (document.isDirectory) {
                                        "文件夹 · ${document.name}"
                                    } else {
                                        "${document.name} · ${Formatter.formatShortFileSize(context, document.size)}"
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (document.isDirectory) {
                                    TextButton(onClick = { onEnterFolder(document.name) }) {
                                        Text("进入")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
