package io.cratebackup.app.ui.screens

import android.os.Environment
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.itemsIndexed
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
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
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

/** 归档浏览器主内容区的互斥展示状态，供 `AnimatedContent` 平滑切换。 */
private enum class ArchiveBrowserContentState {
    /** 正在读取归档目录。 */
    LOADING,

    /** 读取或校验失败。 */
    ERROR,

    /** 无匹配内部条目。 */
    EMPTY,

    /** 正常展示条目列表。 */
    LIST
}

/**
 * 校验并提取安全的单文件输出名称，拦截路径穿越字符与非法目录名。
 *
 * @param entryPath 归档内部原始相对路径。
 * @return 安全的文件名；若包含反斜杠、空字节、`..` 或 `.` 等风险片段则返回 `null`。
 */
private fun sanitizeExtractFileName(entryPath: String): String? {
    if (entryPath.contains('\\') || entryPath.contains('\u0000')) {
        return null
    }
    val segments = entryPath.split('/')
    if (segments.any { it == ".." || it == "." }) {
        return null
    }
    val rawName = segments.lastOrNull()?.trim().orEmpty()
    if (rawName.isEmpty() || rawName == "." || rawName == ".." || rawName.contains('/') || rawName.contains('\\')) {
        return null
    }
    return rawName
}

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
    val reducedMotion = rememberReducedMotionEnabled()

    val targetArchiveKey = remember(browser.targetArchive?.id, browser.targetArchive?.archivePath) {
        "${browser.targetArchive?.id.orEmpty()}|${browser.targetArchive?.archivePath.orEmpty()}"
    }
    var query by remember(targetArchiveKey) { mutableStateOf("") }
    var filteredEntries by remember(targetArchiveKey) { mutableStateOf(browser.entries) }
    var lastFilterQuery by remember(targetArchiveKey) { mutableStateOf("") }
    var extractValidationError by remember(targetArchiveKey) { mutableStateOf<String?>(null) }
    var displayedExtractedPath by remember(targetArchiveKey) { mutableStateOf("") }

    LaunchedEffect(browser.lastExtractedPath) {
        val latest = browser.lastExtractedPath
        if (!latest.isNullOrBlank()) {
            displayedExtractedPath = latest
        }
    }

    val defaultPassphrase = remember(uiState.settings.defaultPassphrase) {
        uiState.settings.defaultPassphrase.ifBlank { null }
    }
    val extractBaseDir = remember(context) {
        context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
    }

    // 搜索关键词变化时防抖，但条目列表刷新时保持当前关键词即时重滤，避免 180ms 内闪回未过滤列表。
    LaunchedEffect(browser.entries, query) {
        val trimmed = query.trim()
        val queryChanged = trimmed != lastFilterQuery
        if (trimmed.isEmpty()) {
            lastFilterQuery = ""
            filteredEntries = browser.entries
            return@LaunchedEffect
        }
        if (queryChanged) {
            delay(SEARCH_DEBOUNCE_MS)
            lastFilterQuery = trimmed
        }
        filteredEntries = withContext(Dispatchers.Default) {
            browser.entries.filter { it.path.contains(trimmed, ignoreCase = true) }
        }
    }

    val contentState = when {
        browser.isLoading -> ArchiveBrowserContentState.LOADING
        !browser.error.isNullOrBlank() -> ArchiveBrowserContentState.ERROR
        filteredEntries.isEmpty() -> ArchiveBrowserContentState.EMPTY
        else -> ArchiveBrowserContentState.LIST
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
            trailingIcon = {
                AnimatedVisibility(
                    visible = query.isNotEmpty(),
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    IconButton(onClick = { query = "" }) {
                        Icon(Icons.Rounded.Close, contentDescription = "清除")
                    }
                }
            },
            shape = RoundedCornerShape(14.dp)
        )

        AnimatedVisibility(
            visible = !extractValidationError.isNullOrBlank(),
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            CartoonCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                containerColor = CrateColors.DangerRedLight,
                contentPadding = PaddingValues(10.dp)
            ) {
                Text(
                    text = extractValidationError.orEmpty(),
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onErrorContainer
                )
            }
        }

        AnimatedVisibility(
            visible = !browser.lastExtractedPath.isNullOrBlank(),
            enter = MotionTokens.expandCollapseEnter(reducedMotion),
            exit = MotionTokens.expandCollapseExit(reducedMotion)
        ) {
            CartoonCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                containerColor = CrateColors.StampGreenLight,
                contentPadding = PaddingValues(10.dp)
            ) {
                Text(
                    text = "已提取至：$displayedExtractedPath",
                    style = MaterialTheme.typography.labelMedium,
                    color = semantics.onSuccessContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        AnimatedContent(
            targetState = contentState,
            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            label = "archiveBrowserContent"
        ) { state ->
            Box(modifier = Modifier.fillMaxSize()) {
                when (state) {
                    ArchiveBrowserContentState.LOADING -> {
                        Row(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 3.dp)
                            Text("正在读取归档目录...", style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    ArchiveBrowserContentState.ERROR -> {
                        CartoonCard(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(20.dp),
                            containerColor = CrateColors.DangerRedLight
                        ) {
                            Text(
                                text = browser.error.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onErrorContainer
                            )
                        }
                    }

                    ArchiveBrowserContentState.EMPTY -> {
                        Text(
                            text = "未找到匹配的内部文件",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }

                    ArchiveBrowserContentState.LIST -> {
                        val targetArchive = browser.targetArchive
                        val extractingPath = browser.extractingPath
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            itemsIndexed(
                                items = filteredEntries,
                                // 附加列表索引防止压缩包内存在重复条目路径时触发 LazyColumn key 冲突崩溃。
                                key = { index, entry -> "${index}:${if (entry.isDir) 'D' else 'F'}:${entry.path}" },
                                contentType = { _, entry -> if (entry.isDir) "dir_entry" else "file_entry" }
                            ) { _, entry ->
                                ArchiveEntryRow(
                                    entry = entry,
                                    isExtracting = extractingPath == entry.path,
                                    reducedMotion = reducedMotion,
                                    onExtractClick = {
                                        val archive = targetArchive ?: return@ArchiveEntryRow
                                        val safeName = sanitizeExtractFileName(entry.path)
                                        if (safeName == null) {
                                            extractValidationError = "已拒绝提取不安全的条目路径：${entry.path}"
                                            return@ArchiveEntryRow
                                        }
                                        // 不在主线程执行 mkdirs()，交由 ViewModel 在 Dispatchers.IO 上创建目录。
                                        val outDir = File(extractBaseDir, "CrateBackup/Extracted")
                                        val outFile = File(outDir, safeName)
                                        val normalizedBase = outDir.toPath().toAbsolutePath().normalize()
                                        val normalizedTarget = outFile.toPath().toAbsolutePath().normalize()
                                        if (!normalizedTarget.startsWith(normalizedBase)) {
                                            extractValidationError = "已拒绝提取越界的目标路径：${entry.path}"
                                            return@ArchiveEntryRow
                                        }
                                        extractValidationError = null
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
}

/**
 * 归档内部单个文件或目录的轻量展示行组件。
 *
 * 针对数千条目的长列表直接采用零阴影、零按压动画与零 `Surface` 嵌套的扁平容器，
 * 在保持四态主题（卡通浅/深、MD3 浅/深）视觉一致性的同时大幅降低滑动时的组合与绘制开销。
 *
 * @param entry 当前展示的归档内部文件或目录元数据。
 * @param isExtracting 该条目是否正处于提取中。
 * @param reducedMotion 是否开启减弱动效。
 * @param onExtractClick 点击「提取」按钮回调。
 */
@Composable
private fun ArchiveEntryRow(
    entry: ArchiveFileEntry,
    isExtracting: Boolean,
    reducedMotion: Boolean,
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
                AnimatedContent(
                    targetState = isExtracting,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "archiveExtractPillLabel"
                ) { extracting ->
                    Text(
                        text = if (extracting) "提取中..." else "提取",
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = semantics.onAccentContainer,
                            fontWeight = if (isMd3) FontWeight.SemiBold else FontWeight.Bold
                        )
                    )
                }
            }
        }
    }
}
