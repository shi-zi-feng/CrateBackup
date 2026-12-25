package io.cratebackup.app.ui.screens

import android.widget.Toast
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Arrangement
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 累计添加多个目录到同一次备份。系统选择器每次返回一个目录，已加入的其他目录留在清单。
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
    var draft by rememberSaveable { mutableStateOf(UserFileBackup.encodeSelections(initialSelections)) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var rootBrowsing by rememberSaveable { mutableStateOf(false) }
    val selections = remember(draft) { UserFileBackup.decodeSelections(draft) }
    val editingSelection = remember(editing) { UserFileBackup.decodeSelections(editing).singleOrNull() }
    val rootShell = remember { RootShellHelper() }
    if (rootBrowsing) {
        RootStorageBrowser(
            rootShell = rootShell,
            onDismiss = { rootBrowsing = false },
            onConfirm = { path, name ->
                val selection = selections.firstOrNull { it.rootPath == path }
                    ?: UserFileBackup.Selection(null, name, emptySet(), path)
                editing = UserFileBackup.encodeSelections(listOf(selection))
                rootBrowsing = false
            }
        )
        return
    }
    val directoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                UserFileBackup.keepSourcePermission(context.contentResolver, uri)
                val selection = selections.firstOrNull { it.tree == uri }
                    ?: UserFileBackup.Selection(uri, "所选目录", emptySet())
                editing = UserFileBackup.encodeSelections(listOf(selection))
            } catch (_: SecurityException) {
                Toast.makeText(context, "无法保存目录授权，请重新选择", Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (editingSelection != null) {
        UserFileSourcePicker(
            selection = editingSelection,
            editingExisting = selections.any { it.location == editingSelection.location },
            rootShell = rootShell,
            onDismiss = { editing = null },
            onConfirm = { updated ->
                draft = UserFileBackup.encodeSelections(selections.filterNot { it.location == updated.location } + updated)
                editing = null
            }
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文件备份来源") },
        text = {
            Column {
                Text("添加一个或多个父目录，再勾选要一起备份的文件和子文件夹。")
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TextButton(
                        onClick = {
                            if (rootAvailable) {
                                rootBrowsing = true
                            } else {
                                directoryPicker.launch(null)
                            }
                        }
                    ) { Text("添加目录") }
                }
                LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                    items(selections, key = { it.location }) { selection ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(selection.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (selection.documentIds.isEmpty()) "整个目录" else "已选 ${selection.documentIds.size} 项",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            TextButton(onClick = {
                                editing = UserFileBackup.encodeSelections(listOf(selection))
                            }) { Text("编辑") }
                            TextButton(onClick = {
                                draft = UserFileBackup.encodeSelections(selections.filterNot { it.location == selection.location })
                            }) { Text("移除") }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = selections.isNotEmpty() || initialSelections.isNotEmpty(),
                onClick = { onConfirm(selections) }
            ) {
                Text(if (selections.isEmpty()) "清空来源" else "加入备份（${selections.size} 个目录）")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/**
 * 在单个来源中勾选文件或子目录。通过 IO 协程读取列表，取消只关闭当前来源编辑。
 *
 * @param selection 目录与原先勾选的直属项。
 * @param editingExisting 来源是否已加入本次备份。
 * @param rootShell Root 目录的特权执行器。
 * @param onDismiss 返回来源清单。
 * @param onConfirm 把此目录的更新结果交回来源清单。
 */
@Composable
private fun UserFileSourcePicker(
    selection: UserFileBackup.Selection,
    editingExisting: Boolean,
    rootShell: RootShellHelper,
    onDismiss: () -> Unit,
    onConfirm: (UserFileBackup.Selection) -> Unit
) {
    val context = LocalContext.current
    var checkedIds by rememberSaveable(selection.location) { mutableStateOf(ArrayList(selection.documentIds)) }
    var wholeFolder by rememberSaveable(selection.location) {
        mutableStateOf(editingExisting && selection.documentIds.isEmpty())
    }
    var folderName by remember(selection.location) { mutableStateOf(selection.name) }
    var documents by remember { mutableStateOf<List<UserFileBackup.SourceDocument>?>(null) }
    var folderError by remember { mutableStateOf(false) }

    LaunchedEffect(selection.location) {
        documents = null
        folderError = false
        try {
            val (name, items) = withContext(Dispatchers.IO) {
                val tree = selection.tree
                val entries = if (tree == null) RootStorageFiles.list(context, rootShell, selection.rootPath.orEmpty())
                    else UserFileBackup.listChildren(context.contentResolver, tree)
                val name = tree?.let { DocumentFile.fromTreeUri(context, it)?.name } ?: selection.name
                name to entries.sortedWith(compareByDescending<UserFileBackup.SourceDocument> { it.isDirectory }.thenBy { it.name })
            }
            folderName = name
            val availableIds = items.mapTo(HashSet()) { it.id }
            checkedIds = ArrayList(checkedIds.filter { it in availableIds })
            documents = items
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            folderError = true
        }
    }

    val entries = documents
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(folderName) },
        text = {
            Column {
                Text("勾选要备份的文件和子文件夹。勾选文件夹会包含它的全部内容。")
                when {
                    folderError -> Text("无法读取该目录，请检查授权后重新添加。", color = MaterialTheme.colorScheme.error)
                    entries == null -> CircularProgressIndicator()
                    entries.isEmpty() -> Text("此目录为空，加入后会保留该目录作为备份来源。")
                    else -> {
                        Row(
                            modifier = Modifier.fillMaxWidth().toggleable(wholeFolder, role = Role.Checkbox) {
                                wholeFolder = it
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(checked = wholeFolder, onCheckedChange = null)
                            Text("备份整个所选目录的内容")
                        }
                        val checkedSet = remember(checkedIds) { checkedIds.toSet() }
                        LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                            items(entries, key = { it.id }) { document ->
                                val checked = wholeFolder || document.id in checkedSet
                                Row(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                        .toggleable(checked, enabled = !wholeFolder, role = Role.Checkbox) { select ->
                                            checkedIds = ArrayList(checkedSet.toMutableSet().apply {
                                                if (select) add(document.id) else remove(document.id)
                                            })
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
        },
        confirmButton = {
            TextButton(
                enabled = entries != null && (entries.isEmpty() || wholeFolder || checkedIds.isNotEmpty()),
                onClick = {
                    val ids = if (wholeFolder) emptySet() else checkedIds.toSet()
                    onConfirm(selection.copy(name = folderName, documentIds = ids))
                }
            ) { Text("加入此目录") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

/**
 * 使用 Root 浏览器浏览应用用户空间内的共享存储目录，并返回用户选择的目录。
 *
 * @param rootShell 用于在共享存储挂载目录下安全枚举直属项目的特权命令执行器。
 * @param onDismiss 关闭目录浏览器并返回来源清单。
 * @param onConfirm 回传相对根目录路径和显示名称。
 */
@Composable
private fun RootStorageBrowser(
    rootShell: RootShellHelper,
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    val context = LocalContext.current
    var path by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<UserFileBackup.SourceDocument>?>(null) }
    var loadError by remember { mutableStateOf(false) }
    val name = path.substringAfterLast('/').ifBlank { "内部共享存储" }

    LaunchedEffect(path) {
        entries = null
        loadError = false
        try {
            entries = withContext(Dispatchers.IO) { RootStorageFiles.list(context, rootShell, path) }
                .sortedWith(compareByDescending<UserFileBackup.SourceDocument> { it.isDirectory }.thenBy { it.name })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadError = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(name) },
        text = {
            Column {
                if (path.isNotEmpty()) {
                    TextButton(onClick = { path = path.substringBeforeLast('/', "") }) { Text("返回上级目录") }
                }
                Text("进入任意可访问文件夹，点击“添加当前目录”加入备份。添加后可再次进入其他文件夹继续添加。")
                when {
                    loadError -> Text("Root 无法读取这个目录", color = MaterialTheme.colorScheme.error)
                    entries == null -> CircularProgressIndicator()
                    else -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(entries.orEmpty(), key = { it.id }) { document ->
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (document.isDirectory) "文件夹 · ${document.name}" else "${document.name} · ${Formatter.formatShortFileSize(context, document.size)}",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (document.isDirectory) {
                                    TextButton(onClick = {
                                        path = if (path.isEmpty()) document.name else "$path/${document.name}"
                                    }) { Text("进入") }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = entries != null, onClick = { onConfirm(path, name) }) {
                Text("添加当前目录")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
