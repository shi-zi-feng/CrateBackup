package io.cratebackup.app.ui.screens

import android.os.Environment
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.ArchiveFileEntry
import io.cratebackup.app.domain.ArchiveRecord
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.formatBytes
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.viewmodel.CrateBackupUiState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 归档内部文件行复用圆角形状，避免数千条目滚动时重复分配形状对象。 */
private val ArchiveEntryRowShape = RoundedCornerShape(12.dp)

/** 行内轻量「提取」按钮复用圆角形状。 */
private val ExtractPillShape = RoundedCornerShape(10.dp)

/** 搜索过滤防抖间隔（毫秒），防止连续输入时在数千条目上高频重建列表。 */
private const val SEARCH_DEBOUNCE_MS = 180L

/**
 * 归档内部内容浏览器与单文件提取界面。
 *
 * 无需解包整个归档即可实时浏览压缩包或去重快照内部的所有目录与文件，
 * 支持按路径关键词搜索并将任意单个文件一键提取到本地下载目录。
 *
 * @param uiState 全局 UI 状态快照。
 * @param onNavigateBack 返回上一页回调。
 * @param onExtractFile 提取单个内部文件回调（归档记录、内部路径、目标本地路径、可选密码）。
 */
@Composable
fun ArchiveBrowserScreen(
    uiState: CrateBackupUiState,
    onNavigateBack: () -> Unit,
    onExtractFile: (ArchiveRecord, String, String, String?) -> Unit
) {
    val context = LocalContext.current
    val browser = uiState.archiveBrowserState
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current

    var query by remember { mutableStateOf("") }
    var filteredEntries by remember(browser.entries) { mutableStateOf(browser.entries) }
    val defaultPassphrase = remember(uiState.settings.defaultPassphrase) {
        uiState.settings.defaultPassphrase.ifBlank { null }
    }
    val extractBaseDir = remember(context) {
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
    }

    // 搜索关键词防抖并切至后台默认线程池过滤，避免数千条归档文件在主线程阻塞掉帧。
    LaunchedEffect(browser.entries, query) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            filteredEntries = browser.entries
            return@LaunchedEffect
        }
        delay(SEARCH_DEBOUNCE_MS)
        filteredEntries = withContext(Dispatchers.Default) {
            browser.entries.filter { it.path.contains(trimmed, ignoreCase = true) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onNavigateBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = scheme.onBackground
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = browser.targetArchive?.appName ?: "归档内容浏览",
                    style = MaterialTheme.typography.titleLarge.copy(
                        color = scheme.onBackground,
                        fontWeight = FontWeight.Black
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (query.isBlank()) {
                        "共 ${browser.entries.size} 个内部条目 · 可按需提取单个文件"
                    } else {
                        "匹配 ${filteredEntries.size} / ${browser.entries.size} 个条目 · 可按需提取单个文件"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
            }
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            singleLine = true,
            placeholder = { Text("搜索内部文件路径...") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            trailingIcon = if (query.isNotEmpty()) {
                {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Rounded.Close, contentDescription = "清除")
                    }
                }
            } else {
                null
            },
            shape = RoundedCornerShape(14.dp)
        )

        if (!browser.lastExtractedPath.isNullOrBlank()) {
            CartoonCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                containerColor = CrateColors.StampGreenLight,
                contentPadding = PaddingValues(10.dp)
            ) {
                Text(
                    text = "已提取至：${browser.lastExtractedPath}",
                    style = MaterialTheme.typography.labelMedium,
                    color = semantics.onSuccessContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            when {
                browser.isLoading -> {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 3.dp)
                        Text("正在读取归档目录...", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                !browser.error.isNullOrBlank() -> {
                    CartoonCard(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(20.dp),
                        containerColor = CrateColors.DangerRedLight
                    ) {
                        Text(
                            text = browser.error,
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onErrorContainer
                        )
                    }
                }

                filteredEntries.isEmpty() -> {
                    Text(
                        text = "未找到匹配的内部文件",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }

                else -> {
                    val targetArchive = browser.targetArchive
                    val extractingPath = browser.extractingPath
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(
                            items = filteredEntries,
                            key = { entry -> "${if (entry.isDir) 'D' else 'F'}:${entry.path}" },
                            contentType = { entry -> if (entry.isDir) "dir_entry" else "file_entry" }
                        ) { entry ->
                            ArchiveEntryRow(
                                entry = entry,
                                isExtracting = extractingPath == entry.path,
                                onExtractClick = {
                                    val archive = targetArchive ?: return@ArchiveEntryRow
                                    val outDir = File(extractBaseDir, "CrateBackup/Extracted").apply { mkdirs() }
                                    val safeName = entry.path.substringAfterLast('/').ifBlank { "extracted_file" }
                                    val outFile = File(outDir, safeName)
                                    onExtractFile(
                                        archive,
                                        entry.path,
                                        outFile.absolutePath,
                                        defaultPassphrase
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 归档内部单个文件或目录的轻量展示行组件。
 *
 * 针对数千条目的长列表直接采用零阴影、零按压动画与零 `Surface` 嵌套的扁平容器，
 * 在保持四态主题（卡通浅/深、MD3 浅/深）视觉一致性的同时大幅降低滑动时的组合与绘制开销。
 *
 * @param entry 当前展示的归档内部文件或目录元数据。
 * @param isExtracting 该条目是否正处于提取中。
 * @param onExtractClick 点击「提取」按钮回调。
 */
@Composable
private fun ArchiveEntryRow(
    entry: ArchiveFileEntry,
    isExtracting: Boolean,
    onExtractClick: () -> Unit
) {
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val formattedSize = remember(entry.size, entry.isDir) {
        if (entry.isDir) "" else formatBytes(entry.size)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(scheme.surfaceContainerLow, ArchiveEntryRowShape)
            .then(
                if (isMd3) {
                    Modifier
                } else {
                    Modifier.border(1.5.dp, semantics.borderColor, ArchiveEntryRowShape)
                }
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (entry.isDir) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
            contentDescription = null,
            tint = if (entry.isDir) scheme.primary else scheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.path,
                style = MaterialTheme.typography.bodyMedium.copy(
                    color = scheme.onSurface,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (formattedSize.isNotEmpty()) {
                Text(
                    text = formattedSize,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant
                )
            }
        }
        if (!entry.isDir) {
            Spacer(modifier = Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .clip(ExtractPillShape)
                    .background(semantics.accentContainer, ExtractPillShape)
                    .then(
                        if (isMd3) {
                            Modifier
                        } else {
                            Modifier.border(1.dp, semantics.borderColor, ExtractPillShape)
                        }
                    )
                    .then(if (!isExtracting) Modifier.clickable(onClick = onExtractClick) else Modifier)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Download,
                    contentDescription = null,
                    tint = semantics.onAccentContainer,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = if (isExtracting) "提取中..." else "提取",
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = semantics.onAccentContainer,
                        fontWeight = if (isMd3) FontWeight.SemiBold else FontWeight.Bold
                    )
                )
            }
        }
    }
}
