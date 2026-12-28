package io.cratebackup.app.ui.screens

import android.os.Process
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.data.RootStoragePathResolver
import io.cratebackup.app.extended.RootStorageFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 在系统选择器隐藏目录时，通过现有 Root 文件接口逐级浏览当前用户的内部共享存储。
 * 仅在 IO 调度器列出直属目录，离开页面或切换路径即取消旧查询，浏览期间不创建目录。
 *
 * @param onDismiss 关闭弹窗且不更改配置。
 * @param onSelected 将用户确认的子目录绝对路径交给上层探测，探测通过才允许保存。
 */
@Composable
internal fun RootBackupDirectoryDialog(onDismiss: () -> Unit, onSelected: (String) -> Unit) {
    val context = LocalContext.current
    val shell = remember { RootShellHelper() }
    val root = remember { "/storage/emulated/${Process.myUid() / 100_000}" }
    var relative by rememberSaveable { mutableStateOf("") }
    var child by rememberSaveable(relative) { mutableStateOf("") }
    var folders by remember(relative) { mutableStateOf<List<String>?>(null) }
    var failed by remember(relative) { mutableStateOf(false) }
    val current = if (relative.isEmpty()) root else "$root/$relative"
    val target = if (child.isEmpty()) current else "$current/$child"
    val valid = child == child.trim() && '/' !in child && RootStoragePathResolver.isRootManagedPath(target)

    LaunchedEffect(relative) {
        val path = relative
        try {
            folders = withContext(Dispatchers.IO) {
                RootStorageFiles.list(context, shell, path).asSequence()
                    .filter { it.isDirectory }
                    .map { it.name }
                    .filter { it.isNotEmpty() && '/' !in it && RootStoragePathResolver.isRootManagedPath("$current/$it") }
                    .sortedWith(String.CASE_INSENSITIVE_ORDER)
                    .toList()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择内部存储目录") },
        text = {
            Column {
                Text(current, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (relative.isNotEmpty()) {
                    TextButton(onClick = { relative = relative.substringBeforeLast('/', "") }) {
                        Text("返回上级目录")
                    }
                }
                val entries = folders
                when {
                    failed -> Text("无法列出目录，请检查 Root 授权。", color = MaterialTheme.colorScheme.error)
                    entries == null -> Text("正在读取目录…")
                    entries.isEmpty() -> Text("没有子目录")
                    else -> LazyColumn(Modifier.heightIn(max = 220.dp)) {
                        items(entries, key = { it }) { name ->
                            Text(
                                text = name,
                                modifier = Modifier.fillMaxWidth().clickable {
                                    relative = if (relative.isEmpty()) name else "$relative/$name"
                                }.padding(vertical = 12.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = child,
                    onValueChange = { child = it },
                    label = { Text("子目录名（可选）") },
                    singleLine = true,
                    isError = !valid,
                    supportingText = { Text("保存时创建缺少的子目录并检查读写权限。") }
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = folders != null && valid && target != root,
                onClick = { onSelected(target) }
            ) { Text("选择目录") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
