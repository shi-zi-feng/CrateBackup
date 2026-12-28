package io.cratebackup.app.ui.screens

import io.cratebackup.app.data.RootStoragePathResolver
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.material3.Slider
import androidx.compose.runtime.mutableFloatStateOf
import kotlin.math.roundToInt
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.BuildConfig
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupMode
import io.cratebackup.app.domain.BackupSettings
import io.cratebackup.app.domain.CompressionLevel
import io.cratebackup.app.domain.PerformanceConfig
import io.cratebackup.app.domain.PerformanceMode
import io.cratebackup.app.domain.ScheduleBackupConfig
import io.cratebackup.app.domain.WorkshopConfig
import io.cratebackup.app.domain.WorkshopMode
import io.cratebackup.app.service.BatteryOptimizationHelper
import io.cratebackup.app.worker.ScheduledBackupWorker
import io.cratebackup.app.ui.components.CartoonButton
import io.cratebackup.app.ui.components.CartoonCard
import io.cratebackup.app.ui.components.CartoonChip
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import io.cratebackup.app.ui.util.AppLogReader
import kotlinx.coroutines.launch

/**
 * 只订阅性能配置，拖动期间局部更新，松手才持久化，避免频繁写入偏好。
 *
 * @param title 滑杆的操作名称。
 * @param value 最近持久化的并发上限。
 * @param onCommit 用户确认后在主线程回传一至八的整数。
 */
@Composable
private fun ConcurrencySlider(title: String, value: Int, onCommit: (Int) -> Unit) {
    var draft by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Column {
        Text(
            text = "$title · 最多 ${draft.roundToInt()} 个",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Slider(
            value = draft,
            onValueChange = { draft = it },
            onValueChangeFinished = { onCommit(draft.roundToInt().coerceIn(1, 8)) },
            valueRange = 1f..8f,
            steps = 6
        )
    }
}

/**
 * 工坊设置界面，适配卡通纸箱工坊与 Material Design 3 浅深色主题。
 *
 * 分组结构：
 * 1. **外观与体验**：界面主题风格实时切换（卡通纸箱工坊 / Material Design 3）与双色预览胶囊。
 * 2. **权限与备份模式**：Root / Shizuku / 无 Root 模式切换、权限状态检测与 Shizuku 授权入口。
 * 3. **存储与压缩引擎**：性能与并发、压缩等级、增量备份、CDC 去重、系统应用显示、备份目录与 SAF 镜像。
 * 4. **安全与自动化**：归档密码保护与默认口令、定时自动增量备份策略、后台保活守护与电池优化白名单。
 * 5. **传输与高级工具**：局域网互传 / FTP / 性能压测实验室统一入口卡片。
 *
 * 性能与状态约定：
 * - 采用 [LazyColumn] 并为每组设置稳定 `key` 与 `contentType`，静态分组卡片不订阅按压态动画；
 * - 仅接收设置页直接依赖的细粒度状态字段，隔离后台扫描与进度更新导致的无效重组。
 * - 进入页面时异步读取当前应用可见的有限 Logcat 记录，并允许用户手动刷新。
 *
 * @param settings 当前持久化的全局备份设置。
 * @param rootAvailable 当前设备是否检测到可用 Root 权限。
 * @param shizukuAvailable 当前设备是否检测到运行中的 Shizuku 服务。
 * @param shizukuGranted 当前应用是否已获得 Shizuku 授权。
 * @param batteryOptimizationIgnored 当前应用是否已加入系统电池优化白名单。
 * @param onUpdateThemeStyle 切换界面主题风格回调。
 * @param onUpdateShowMediaThumbnailsInAnimation 切换动画是否显示隐私模糊照片/视频缩略图回调。
 * @param onCheckRoot 重新检测 Root 权限回调。
 * @param onCheckShizuku 重新检测 Shizuku 服务状态回调。
 * @param onRequestShizukuPermission 请求 Shizuku 授权回调。
 * @param onUpdateBackupMode 切换备份模式回调。
 * @param onUpdateCompressionLevel 切换压缩等级回调。
 * @param onUpdatePerformance 在主线程提交用户修改的性能配置字段。
 * @param onUpdateWorkshop 提交恢复和校验舞台的展示偏好，与后台任务并发额度独立。
 * @param onUpdateEncryption 更新加密开关与默认口令回调。
 * @param onUpdateIncrementalEnabled 切换 Rust BLAKE3 增量备份开关回调。
 * @param onUpdateCdcDedupeEnabled 切换省空间块级去重仓开关回调。
 * @param onPruneCdcVault 触发冗余数据块清理回调。
 * @param onUpdateScheduleConfig 更新定时自动增量备份策略回调。
 * @param onUpdateKeepAliveEnabled 切换后台保活守护通知回调。
 * @param onUpdateIncludeSystemApps 切换是否显示系统应用回调。
 * @param onUpdateBackupDirectory 更新备份目录与 SAF Tree URI 回调。
 * @param onResetBackupDirectoryToDefault 恢复默认备份目录并清理 SAF 授权/缓存回调。
 * @param onOpenTransferHub 打开局域网互传 / FTP / 性能压测实验室回调。
 * @return 设置页 Compose 内容；备份目录选取通过参数回调交由上层处理。
 */
@Composable
fun SettingsScreen(
    settings: BackupSettings,
    rootAvailable: Boolean,
    shizukuAvailable: Boolean,
    shizukuGranted: Boolean,
    batteryOptimizationIgnored: Boolean,
    onUpdateThemeStyle: (AppThemeStyle) -> Unit,
    onCheckRoot: () -> Unit,
    onCheckShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onUpdateBackupMode: (BackupMode) -> Unit,
    onUpdateCompressionLevel: (CompressionLevel) -> Unit,
    onUpdatePerformance: ((PerformanceConfig) -> PerformanceConfig) -> Unit,
    onUpdateWorkshop: ((WorkshopConfig) -> WorkshopConfig) -> Unit,
    onUpdateEncryption: (enabled: Boolean, passphrase: String) -> Unit,
    onUpdateIncrementalEnabled: (Boolean) -> Unit,
    onUpdateCdcDedupeEnabled: (Boolean) -> Unit,
    onPruneCdcVault: () -> Unit,
    onUpdateScheduleConfig: (ScheduleBackupConfig) -> Unit,
    onUpdateKeepAliveEnabled: (Boolean) -> Unit,
    onUpdateIncludeSystemApps: (Boolean) -> Unit,
    onUpdateBackupDirectory: (dirPath: String, treeUri: String?) -> Unit,
    onOpenTransferHub: () -> Unit,
    onUpdateShowMediaThumbnailsInAnimation: (Boolean) -> Unit = {},
    onResetBackupDirectoryToDefault: () -> Unit = {}
) {
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val reducedMotion = rememberReducedMotionEnabled()

    var passphraseDraft by remember(settings.defaultPassphrase) {
        mutableStateOf(settings.defaultPassphrase)
    }
    var passphraseVisible by remember { mutableStateOf(false) }
    var recentLogLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var isLoadingLogs by remember { mutableStateOf(false) }
    var showLogsDialog by remember { mutableStateOf(false) }
    var showScheduleTimeDialog by remember { mutableStateOf(false) }
    val logRefreshScope = rememberCoroutineScope()
    val displayedLogLines = recentLogLines.takeLast(40).asReversed()

    val logExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        if (uri != null) {
            logRefreshScope.launch {
                val exported = AppLogReader.exportLogs(context, uri, recentLogLines)
                Toast.makeText(
                    context,
                    if (exported) "日志已导出为 TXT" else "日志导出失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    // 每次进入设置页预读一次；重新打开日志弹窗时自动刷新以呈现最新记录。
    LaunchedEffect(showLogsDialog) {
        if (showLogsDialog || recentLogLines.isEmpty()) {
            isLoadingLogs = true
            recentLogLines = AppLogReader.readRecentLogs()
            isLoadingLogs = false
        }
    }

    var showRootPicker by remember { mutableStateOf(false) }
    val dirPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) onUpdateBackupDirectory(settings.backupDirPath, uri.toString())
    }
    if (showRootPicker && settings.mode == BackupMode.ROOT && rootAvailable) {
        RootBackupDirectoryDialog(onDismiss = { showRootPicker = false }) { path ->
            showRootPicker = false
            onUpdateBackupDirectory(path, null)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(scheme.background),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "settings_header", contentType = "page_header") {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "工坊设置",
                    style = MaterialTheme.typography.headlineMedium,
                    color = scheme.onBackground
                )

            }
        }

        // ==================== 分组 1：外观与体验 ====================
        item(key = "group_appearance", contentType = "settings_group") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.Rounded.Palette,
                    title = "外观与体验",
                    subtitle = "界面主题风格与实时配色预览"
                )
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            ThemePreviewCapsule(
                                style = AppThemeStyle.CARTOON_CRAFT,
                                selected = settings.themeStyle == AppThemeStyle.CARTOON_CRAFT,
                                swatchPrimary = CrateColors.KraftPaperLight,
                                swatchAccent = CrateColors.TapeAmber,
                                swatchOutline = CrateColors.InkOutline,
                                subtitle = "牛皮纸与手绘墨线",
                                modifier = Modifier.weight(1f),
                                onClick = { onUpdateThemeStyle(AppThemeStyle.CARTOON_CRAFT) }
                            )
                            ThemePreviewCapsule(
                                style = AppThemeStyle.MATERIAL_YOU,
                                selected = settings.themeStyle == AppThemeStyle.MATERIAL_YOU,
                                swatchPrimary = Color(0xFF9DF2E5),
                                swatchAccent = Color(0xFF006A60),
                                swatchOutline = Color(0xFF4A635F),
                                subtitle = "莫奈动态取色",
                                modifier = Modifier.weight(1f),
                                onClick = { onUpdateThemeStyle(AppThemeStyle.MATERIAL_YOU) }
                            )
                        }

                        AnimatedContent(
                            targetState = settings.themeStyle,
                            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                            label = "settingsThemeDesc"
                        ) { activeTheme ->
                            Text(
                                text = if (activeTheme == AppThemeStyle.MATERIAL_YOU) {
                                    "当前为 Material Design 3：Android 12+ 自动启用莫奈动态取色并跟随系统浅/深色。"
                                } else {
                                    "当前为卡通纸箱工坊：温暖牛皮纸与深胡桃木纸箱双态自适应配色。"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }

                        SettingsGroupDivider()

                        // 打包/解包动画隐私缩略图开关（纯内存零落盘，适配四态主题）。
                        SettingsSwitchRow(
                            icon = Icons.Rounded.PhotoLibrary,
                            title = "动画显示模糊照片缩略图",
                            subtitle = "打包与解包相册时实时展示隐私模糊缩略图（零落盘），关闭后回退专属图标",
                            checked = settings.showMediaThumbnailsInAnimation,
                            onCheckedChange = onUpdateShowMediaThumbnailsInAnimation
                        )
                    }
                }
            }
        }

        item(key = "group_workshop", contentType = "settings_group") {
            val config = settings.workshop
            CartoonCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = CrateColors.CreamCard,
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("恢复与校验动画", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold)
                    WorkshopMode.entries.chunked(2).forEach { modes ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            modes.forEach { mode ->
                                CartoonButton(
                                    text = if (mode == WorkshopMode.SMART) "智能（默认）" else mode.label,
                                    containerColor = if (config.mode == mode) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                                    modifier = Modifier.weight(1f),
                                    shadowOffset = 2.dp,
                                    onClick = { onUpdateWorkshop { it.copy(mode = mode) } }
                                )
                            }
                        }
                    }
                    Text(
                        when (config.mode) {
                            WorkshopMode.SMART -> "任务较多时自动简化纸箱。工位只影响显示，不改变实际并发。"
                            WorkshopMode.FULL -> "保留体素、纸箱表情和扫描光效，耗电较高。"
                            WorkshopMode.SIMPLE -> "减少体素和光效，保留纸箱与进度。"
                            WorkshopMode.OFF -> "恢复和校验仅显示进度列表。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                    if (config.mode != WorkshopMode.OFF) {
                        var draft by remember(config.stations) { mutableFloatStateOf(config.stations.toFloat()) }
                        val count = draft.roundToInt()
                        Text(
                            text = if (count == 0) "最大动画工位数 · 自动" else "最大动画工位数 · $count",
                            color = scheme.onSurface
                        )
                        Slider(
                            value = draft,
                            onValueChange = { draft = it },
                            valueRange = 0f..8f,
                            steps = 7,
                            onValueChangeFinished = { onUpdateWorkshop { it.copy(stations = draft.roundToInt()) } }
                        )
                        SettingsSwitchRow(
                            title = "自动加速出库",
                            subtitle = "有新任务等待工位时，缩短已完成纸箱的退场时间",
                            checked = config.quickDispatch,
                            onCheckedChange = { enabled -> onUpdateWorkshop { it.copy(quickDispatch = enabled) } }
                        )
                        SettingsSwitchRow(
                            title = "发热时简化动画",
                            subtitle = "根据系统温控状态降低绘制频率和细节",
                            checked = config.simplifyWhenHot,
                            onCheckedChange = { enabled -> onUpdateWorkshop { it.copy(simplifyWhenHot = enabled) } }
                        )
                    }
                    SettingsSwitchRow(
                        title = "显示单项进度百分比",
                        subtitle = "在恢复和校验队列中显示每项任务的实际进度",
                        checked = config.showPercent,
                        onCheckedChange = { enabled -> onUpdateWorkshop { it.copy(showPercent = enabled) } }
                    )
                }
            }
        }

        // 在设置中保留授权诊断入口，允许从系统权限管理器返回后手动复核。
        // ==================== 分组 2：权限与备份模式 ====================
        item(key = "group_permissions", contentType = "settings_group") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.Rounded.AdminPanelSettings,
                    title = "权限与备份模式",
                    subtitle = "切换打包提权方式并检测 Root / Shizuku 环境"
                )
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "运行模式",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            CartoonChip(
                                text = "重新检测",
                                icon = Icons.Rounded.Refresh,
                                containerColor = CrateColors.KraftPaperSurface,
                                onClick = {
                                    onCheckRoot()
                                    onCheckShizuku()
                                }
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CartoonButton(
                                text = "Root",
                                containerColor = if (settings.mode == BackupMode.ROOT) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { onUpdateBackupMode(BackupMode.ROOT) }
                            )
                            CartoonButton(
                                text = "Shizuku",
                                containerColor = if (settings.mode == BackupMode.SHIZUKU) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { onUpdateBackupMode(BackupMode.SHIZUKU) }
                            )
                            CartoonButton(
                                text = "无 Root",
                                containerColor = if (settings.mode == BackupMode.NON_ROOT) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                modifier = Modifier.weight(1f),
                                shadowOffset = 2.dp,
                                onClick = { onUpdateBackupMode(BackupMode.NON_ROOT) }
                            )
                        }

                        AnimatedContent(
                            targetState = settings.mode,
                            transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                            label = "settingsModeDesc"
                        ) { activeMode ->
                            Text(
                                text = when (activeMode) {
                                    BackupMode.ROOT -> "Root 完整模式：备份应用本体、私有数据与登录状态及多用户分身。"
                                    BackupMode.SHIZUKU -> "Shizuku 增强模式：免 Root 静默装包并支持外部应用数据目录。"
                                    BackupMode.NON_ROOT -> "无 Root 轻享模式：备份应用安装包与可读外部文件。"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant
                            )
                        }

                        SettingsGroupDivider()

                        // 权限实时状态胶囊行。
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CartoonChip(
                                text = if (rootAvailable) "Root 已就绪" else "Root 未检测",
                                containerColor = if (rootAvailable) {
                                    CrateColors.StampGreenLight
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                onClick = onCheckRoot
                            )
                            CartoonChip(
                                text = when {
                                    shizukuGranted -> "Shizuku 已授权"
                                    shizukuAvailable -> "Shizuku 待授权"
                                    else -> "Shizuku 未运行"
                                },
                                containerColor = if (shizukuGranted) {
                                    CrateColors.StampGreenLight
                                } else if (shizukuAvailable) {
                                    CrateColors.TapeAmber
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                onClick = {
                                    if (shizukuAvailable && !shizukuGranted) {
                                        onRequestShizukuPermission()
                                    } else {
                                        onCheckShizuku()
                                    }
                                }
                            )
                        }

                        AnimatedVisibility(
                            visible = shizukuAvailable && !shizukuGranted,
                            enter = MotionTokens.expandCollapseEnter(reducedMotion),
                            exit = MotionTokens.expandCollapseExit(reducedMotion)
                        ) {
                            CartoonButton(
                                text = "立即请求 Shizuku 授权",
                                leadingIcon = Icons.Rounded.Bolt,
                                containerColor = CrateColors.StampGreenLight,
                                modifier = Modifier.fillMaxWidth(),
                                shadowOffset = 2.dp,
                                onClick = onRequestShizukuPermission
                            )
                        }
                    }
                }
            }
        }

        item(key = "group_performance", contentType = "settings_group") {
            val config = settings.performance
            CartoonCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = CrateColors.CreamCard,
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "性能与并发",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = scheme.onSurface
                    )
                    PerformanceMode.entries.chunked(2).forEach { modes ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            modes.forEach { mode ->
                                CartoonButton(
                                    text = if (mode == PerformanceMode.SMART) "智能（默认）" else mode.label,
                                    containerColor = if (config.mode == mode) CrateColors.TapeAmber else CrateColors.KraftPaperSurface,
                                    modifier = Modifier.weight(1f),
                                    shadowOffset = 2.dp,
                                    onClick = { onUpdatePerformance { it.copy(mode = mode) } }
                                )
                            }
                        }
                    }
                    if (config.mode == PerformanceMode.CUSTOM) {
                        ConcurrencySlider("同时备份应用", config.customBackup) { limit ->
                            onUpdatePerformance { it.copy(customBackup = limit) }
                        }
                        ConcurrencySlider("同时恢复应用", config.customRestore) { limit ->
                            onUpdatePerformance { it.copy(customRestore = limit) }
                        }
                        ConcurrencySlider("同时校验归档", config.customVerify) { limit ->
                            onUpdatePerformance { it.copy(customVerify = limit) }
                        }
                    } else {
                        Text(
                            text = "同时备份最多 ${config.backupLimit} 个应用，恢复最多 ${config.restoreLimit} 个应用，校验最多 ${config.verifyLimit} 个归档。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = scheme.onSurface
                        )
                    }
                    Text(
                        text = "下批任务生效，含定时备份。恢复时仅不同包名的应用可并发，同包名互斥，系统扩展数据独占执行，APK 安装短阶段串行；其余并发均受大文件、设备发热或内存等资源限制，去重仓写入逐项进行。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                }
            }
        }

        // ==================== 分组 3：存储与压缩引擎 ====================
        item(key = "group_storage_engine", contentType = "settings_group") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.Rounded.Storage,
                    title = "存储与压缩引擎",
                    subtitle = "Zstandard 压缩、BLAKE3 增量、块级去重与归档目录"
                )
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // 3.1 压缩等级选择。
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "压缩等级",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CompressionLevel.entries.forEach { level ->
                                    val selected = settings.compressionLevel == level
                                    val friendlyLabel = when (level) {
                                        CompressionLevel.FAST -> "极速"
                                        CompressionLevel.BALANCED -> "均衡"
                                        CompressionLevel.ULTRA -> "省空间"
                                    }
                                    CartoonButton(
                                        text = friendlyLabel,
                                        containerColor = if (selected) {
                                            CrateColors.TapeAmber
                                        } else {
                                            CrateColors.KraftPaperSurface
                                        },
                                        modifier = Modifier.weight(1f),
                                        shadowOffset = 2.dp,
                                        onClick = { onUpdateCompressionLevel(level) }
                                    )
                                }
                            }
                        }

                        SettingsGroupDivider()

                        // 3.2 BLAKE3 智能增量备份。
                        SettingsSwitchRow(
                            title = "BLAKE3 智能增量备份",
                            subtitle = "仅打包新增或变动文件并跳过未改动数据，还原时自动合并",
                            checked = settings.incrementalEnabled,
                            onCheckedChange = onUpdateIncrementalEnabled
                        )

                        SettingsGroupDivider()

                        // 3.3 CDC 块级去重仓与冗余清理。
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsSwitchRow(
                                title = "省空间块级去重仓 (CDC)",
                                subtitle = "多版本与多应用共享相同数据块，显著降低本地存储占用",
                                checked = settings.cdcDedupeEnabled,
                                onCheckedChange = onUpdateCdcDedupeEnabled
                            )
                            CartoonButton(
                                text = "清理冗余数据块",
                                leadingIcon = Icons.Rounded.CleaningServices,
                                containerColor = CrateColors.KraftPaperSurface,
                                shadowOffset = 2.dp,
                                onClick = onPruneCdcVault
                            )
                        }

                        SettingsGroupDivider()

                        // 3.4 系统应用显示开关。
                        SettingsSwitchRow(
                            title = "显示系统应用",
                            subtitle = "开启后应用选择列表将包含系统预装应用",
                            checked = settings.includeSystemApps,
                            onCheckedChange = onUpdateIncludeSystemApps
                        )

                        SettingsGroupDivider()

                        // 3.5 本地备份目录与 SAF 归档来源选择器。
                        val defaultDirPath = remember(context) {
                            (context.getExternalFilesDir("CrateBackups")
                                ?: java.io.File(context.filesDir, "CrateBackups")).absolutePath
                        }
                        val hasCustomSafUri = !settings.backupDirTreeUri.isNullOrBlank()
                        val isCustomLocalDir = settings.backupDirPath.isNotBlank() &&
                            settings.backupDirPath != defaultDirPath
                        val isUsingCustomDir = hasCustomSafUri || isCustomLocalDir
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "备份保存目录",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                color = scheme.onSurface
                            )
                            Text(
                                text = when {
                                    hasCustomSafUri && RootStoragePathResolver.resolve(settings.backupDirTreeUri) == settings.backupDirPath ->
                                        "Root 直写：${settings.backupDirPath}"
                                    hasCustomSafUri -> "已选择系统文档目录，使用 SAF 镜像"
                                    isCustomLocalDir -> "当前自定义目录：${settings.backupDirPath}"
                                    else -> "当前使用默认目录：${settings.backupDirPath.ifBlank { defaultDirPath }}"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = scheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CartoonButton(
                                    text = "系统选择",
                                    leadingIcon = Icons.Rounded.FolderOpen,
                                    containerColor = CrateColors.KraftPaperSurface,
                                    shadowOffset = 2.dp,
                                    modifier = Modifier.weight(1f),
                                    onClick = { dirPicker.launch(null) }
                                )
                                CartoonButton(
                                    text = "恢复默认目录",
                                    leadingIcon = Icons.Rounded.Refresh,
                                    containerColor = if (isUsingCustomDir) {
                                        scheme.secondaryContainer
                                    } else {
                                        scheme.surfaceVariant
                                    },
                                    contentColor = if (isUsingCustomDir) {
                                        scheme.onSecondaryContainer
                                    } else {
                                        scheme.onSurfaceVariant
                                    },
                                    enabled = isUsingCustomDir,
                                    shadowOffset = 2.dp,
                                    modifier = Modifier.weight(1f),
                                    onClick = onResetBackupDirectoryToDefault
                                )
                            }
                            if (settings.mode == BackupMode.ROOT) {
                                CartoonButton(
                                    text = "使用 Root 浏览内部存储",
                                    modifier = Modifier.fillMaxWidth(),
                                    containerColor = CrateColors.KraftPaperSurface,
                                    enabled = rootAvailable,
                                    onClick = { showRootPicker = true }
                                )
                            }
                            Text(
                                text = "保存前会检查目录读写能力。选择原备份目录可重新扫描 .cbak 文件。恢复默认目录会释放系统目录授权并清理缓存副本。",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // ==================== 分组 4：安全与自动化 ====================
        item(key = "group_security_automation", contentType = "settings_group") {
            val sched = settings.scheduleConfig
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.Rounded.Security,
                    title = "安全与自动化",
                    subtitle = "归档加密口令、定时增量策略与后台保活守护"
                )
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // 4.1 归档密码保护与默认口令。
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Lock,
                                title = "归档密码保护",
                                subtitle = "启用 ChaCha20-Poly1305 加密，防止归档隐私泄露",
                                checked = settings.encryptionEnabled,
                                onCheckedChange = { enabled ->
                                    onUpdateEncryption(enabled, passphraseDraft)
                                }
                            )
                            AnimatedVisibility(
                                visible = settings.encryptionEnabled,
                                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                                exit = MotionTokens.expandCollapseExit(reducedMotion)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedTextField(
                                        value = passphraseDraft,
                                        onValueChange = { passphraseDraft = it },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        label = { Text("默认加密口令（留空则打包时弹窗询问）") },
                                        visualTransformation = if (passphraseVisible) {
                                            VisualTransformation.None
                                        } else {
                                            PasswordVisualTransformation()
                                        },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                        trailingIcon = {
                                            IconButton(onClick = { passphraseVisible = !passphraseVisible }) {
                                                Icon(
                                                    imageVector = if (passphraseVisible) {
                                                        Icons.Rounded.VisibilityOff
                                                    } else {
                                                        Icons.Rounded.Visibility
                                                    },
                                                    contentDescription = if (passphraseVisible) "隐藏口令" else "显示口令"
                                                )
                                            }
                                        },
                                        shape = RoundedCornerShape(14.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = scheme.primary,
                                            unfocusedBorderColor = scheme.outlineVariant
                                        )
                                    )
                                    CartoonButton(
                                        text = "保存默认口令",
                                        leadingIcon = Icons.Rounded.Save,
                                        containerColor = CrateColors.KraftPaperSurface,
                                        shadowOffset = 2.dp,
                                        onClick = { onUpdateEncryption(true, passphraseDraft) }
                                    )
                                }
                            }
                        }

                        SettingsGroupDivider()

                        // 4.2 定时自动增量备份策略。
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Schedule,
                                title = "定时自动增量备份",
                                subtitle = if (sched.enabled) {
                                    "每天 ${sched.formattedTime()} 按条件静默执行增量备份并清理过期未锁定快照"
                                } else {
                                    "按条件静默执行增量备份并清理过期未锁定快照"
                                },
                                checked = sched.enabled,
                                onCheckedChange = { onUpdateScheduleConfig(sched.copy(enabled = it)) }
                            )
                            AnimatedVisibility(
                                visible = sched.enabled,
                                enter = MotionTokens.expandCollapseEnter(reducedMotion),
                                exit = MotionTokens.expandCollapseExit(reducedMotion)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = "执行时间：",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = scheme.onSurfaceVariant
                                        )
                                        CartoonChip(
                                            text = sched.formattedTime(),
                                            icon = Icons.Rounded.Schedule,
                                            containerColor = CrateColors.TapeAmber,
                                            onClick = { showScheduleTimeDialog = true }
                                        )
                                        Text(
                                            text = "点击修改",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                    // 当用户手动开启「仅夜间」但当前设定时刻不在 00:00..05:59 时给出醒目提示，避免被后台静默跳过。
                                    AnimatedVisibility(
                                        visible = sched.nightOnly && !ScheduledBackupWorker.isNightHour(sched.scheduledHour),
                                        enter = MotionTokens.expandCollapseEnter(reducedMotion),
                                        exit = MotionTokens.expandCollapseExit(reducedMotion)
                                    ) {
                                        Text(
                                            text = "提示：当前设定时间不在夜间 00:00–06:00 窗口内，任务将被跳过；可点击上方时间调整或关闭「仅夜间」。",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.error
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        CartoonChip(
                                            text = "仅充电",
                                            containerColor = if (sched.requireCharging) {
                                                CrateColors.TapeAmber
                                            } else {
                                                CrateColors.KraftPaperSurface
                                            },
                                            onClick = {
                                                onUpdateScheduleConfig(sched.copy(requireCharging = !sched.requireCharging))
                                            }
                                        )
                                        CartoonChip(
                                            text = "仅 Wi-Fi",
                                            containerColor = if (sched.requireWifi) {
                                                CrateColors.TapeAmber
                                            } else {
                                                CrateColors.KraftPaperSurface
                                            },
                                            onClick = {
                                                onUpdateScheduleConfig(sched.copy(requireWifi = !sched.requireWifi))
                                            }
                                        )
                                        CartoonChip(
                                            text = "仅夜间",
                                            containerColor = if (sched.nightOnly) {
                                                CrateColors.TapeAmber
                                            } else {
                                                CrateColors.KraftPaperSurface
                                            },
                                            onClick = {
                                                onUpdateScheduleConfig(sched.copy(nightOnly = !sched.nightOnly))
                                            }
                                        )
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = "保留最近份数：",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = scheme.onSurfaceVariant
                                        )
                                        listOf(3, 5, 10).forEach { keep ->
                                            CartoonChip(
                                                text = "${keep}份",
                                                containerColor = if (sched.maxRetainedSnapshots == keep) {
                                                    CrateColors.TapeAmber
                                                } else {
                                                    CrateColors.KraftPaperSurface
                                                },
                                                onClick = {
                                                    onUpdateScheduleConfig(sched.copy(maxRetainedSnapshots = keep))
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        SettingsGroupDivider()

                        // 4.3 后台保活守护与电池优化白名单。
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SettingsSwitchRow(
                                icon = Icons.Rounded.Shield,
                                title = "后台保活守护通知",
                                subtitle = "防止大文件打包与夜间定时任务被系统冻结或回收",
                                checked = settings.keepAliveConfig.enabled,
                                onCheckedChange = onUpdateKeepAliveEnabled
                            )
                            CartoonButton(
                                text = if (batteryOptimizationIgnored) {
                                    "已加入电池优化白名单"
                                } else {
                                    "申请忽略电池优化白名单"
                                },
                                leadingIcon = Icons.Rounded.BatteryChargingFull,
                                enabled = !batteryOptimizationIgnored,
                                containerColor = if (batteryOptimizationIgnored) {
                                    CrateColors.StampGreenLight
                                } else {
                                    CrateColors.KraftPaperSurface
                                },
                                shadowOffset = 2.dp,
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            BatteryOptimizationHelper.buildIgnoreBatteryOptimizationIntent(context)
                                        )
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }

        // ==================== 分组 5：传输与高级工具 ====================
        item(key = "group_transfer_tools", contentType = "settings_group") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.Rounded.SwapHoriz,
                    title = "传输与高级工具",
                    subtitle = "局域网互传、FTP / NAS 远程同步与性能压测"
                )
                CartoonCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = CrateColors.CreamCard,
                    onClick = onOpenTransferHub,
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(semantics.cyanContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.SwapHoriz,
                                    contentDescription = null,
                                    tint = semantics.onCyanContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "传输中心与性能压测实验室",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                    color = scheme.onSurface
                                )
                                Text(
                                    text = "局域网自动发现互传  FTP / WebDAV / SMB",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant
                                )
                            }
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "进入传输与高级工具",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }

        item(key = "settings_logs", contentType = "settings_group") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsGroupHeader(
                    icon = Icons.AutoMirrored.Rounded.ListAlt,
                    title = "运行日志与诊断",
                    subtitle = "查看当前应用进程可见的近期记录或导出文本"
                )
                CartoonCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(
                            animationSpec = if (reducedMotion) {
                                snap()
                            } else {
                                tween(durationMillis = MotionTokens.DURATION_STANDARD, easing = MotionTokens.SmoothMd3Easing)
                            }
                        ),
                    containerColor = CrateColors.CreamCard,
                    onClick = { showLogsDialog = true },
                    contentPadding = PaddingValues(14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(semantics.cyanContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.ListAlt,
                                    contentDescription = null,
                                    tint = semantics.onCyanContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(
                                    text = "运行日志",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.ExtraBold),
                                    color = scheme.onSurface
                                )
                                AnimatedContent(
                                    targetState = isLoadingLogs to recentLogLines.size,
                                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                                    label = "settingsLogSubtitle"
                                ) { (loading, count) ->
                                    Text(
                                        text = if (loading) "正在读取近期记录…" else "最近 $count 条应用记录 · 点击查看或导出 TXT",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = "打开运行日志",
                            tint = scheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }

        // 运行日志位于版本信息卡片之前，便于在设置页底部快速查阅。
        item(key = "settings_footer", contentType = "footer") {
            CartoonCard(
                modifier = Modifier.fillMaxWidth(),
                containerColor = CrateColors.KraftPaperSurface,
                contentPadding = PaddingValues(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "CrateBackup v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.titleMedium,
                        color = scheme.onSurface
                    )
                    Text(
                        text = "高级备份 · 安全、极速、温暖的本地备份工坊",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant
                    )
                }
            }
        }

        item(key = "settings_bottom_spacer", contentType = "spacer") {
            Spacer(modifier = Modifier.height(8.dp))
        }
    }

    if (showScheduleTimeDialog) {
        val currentSchedule = settings.scheduleConfig
        ScheduleTimePickerDialog(
            initialHour = currentSchedule.scheduledHour,
            initialMinute = currentSchedule.scheduledMinute,
            onDismiss = { showScheduleTimeDialog = false },
            onConfirm = { selectedHour, selectedMinute ->
                showScheduleTimeDialog = false
                // 若用户主动选择了白天时段（06:00..23:59），自动关闭「仅夜间」限制以免 Worker 静默跳过。
                val autoDisableNightOnly =
                    currentSchedule.nightOnly && !ScheduledBackupWorker.isNightHour(selectedHour)
                val updatedConfig = currentSchedule.copy(
                    scheduledHour = selectedHour,
                    scheduledMinute = selectedMinute,
                    nightOnly = if (autoDisableNightOnly) false else currentSchedule.nightOnly
                )
                onUpdateScheduleConfig(updatedConfig)
                if (autoDisableNightOnly) {
                    Toast.makeText(
                        context,
                        "已设为 ${updatedConfig.formattedTime()}，并自动关闭「仅夜间」限制",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
    }

    if (showLogsDialog) {
        // 仅在加载日志且未开启减弱动效时创建无限旋转动画，避免静止态空转消耗帧预算。
        val refreshRotation = if (isLoadingLogs && !reducedMotion) {
            val refreshSpinTransition = rememberInfiniteTransition(label = "logRefreshSpin")
            val animatedAngle by refreshSpinTransition.animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 900, easing = LinearEasing),
                    repeatMode = RepeatMode.Restart
                ),
                label = "logRefreshAngle"
            )
            animatedAngle
        } else {
            0f
        }
        val dialogStateKey = when {
            isLoadingLogs && displayedLogLines.isEmpty() -> "loading"
            displayedLogLines.isEmpty() -> "empty"
            else -> "content"
        }

        AlertDialog(
            onDismissRequest = { showLogsDialog = false },
            shape = RoundedCornerShape(22.dp),
            containerColor = scheme.surfaceContainerHigh,
            title = {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "运行日志",
                        style = MaterialTheme.typography.titleLarge,
                        color = scheme.onSurface
                    )
                    IconButton(
                        enabled = !isLoadingLogs,
                        onClick = {
                            logRefreshScope.launch {
                                isLoadingLogs = true
                                recentLogLines = AppLogReader.readRecentLogs()
                                isLoadingLogs = false
                            }
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新日志",
                            tint = scheme.onSurface,
                            modifier = Modifier.graphicsLayer {
                                rotationZ = refreshRotation
                            }
                        )
                    }
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (isLoadingLogs) {
                            "正在读取当前进程日志…"
                        } else {
                            "显示最近 ${displayedLogLines.size} 条 · 可导出最多 ${recentLogLines.size} 条"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant
                    )
                    AnimatedContent(
                        targetState = dialogStateKey,
                        transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                        label = "logsDialogContentState"
                    ) { stateKey ->
                        when (stateKey) {
                            "loading" -> Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(120.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "正在加载近期运行记录…",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant
                                )
                            }

                            "empty" -> Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(120.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "暂无可显示的应用日志",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = scheme.onSurfaceVariant
                                )
                            }

                            else -> Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 380.dp),
                                shape = RoundedCornerShape(14.dp),
                                color = scheme.surfaceContainerLow,
                                border = if (isMd3) null else BorderStroke(1.dp, semantics.borderColor.copy(alpha = 0.45f))
                            ) {
                                LazyColumn(
                                    contentPadding = PaddingValues(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    itemsIndexed(
                                        items = displayedLogLines,
                                        key = { index, line -> "${index}_${line.hashCode()}" }
                                    ) { _, line ->
                                        Text(
                                            text = line,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = FontFamily.Monospace
                                            ),
                                            color = scheme.onSurfaceVariant
                                        )
                                        HorizontalDivider(
                                            modifier = Modifier.padding(top = 6.dp),
                                            color = scheme.outlineVariant.copy(alpha = 0.35f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                CartoonButton(
                    text = "导出 TXT",
                    leadingIcon = Icons.Rounded.Download,
                    enabled = !isLoadingLogs && recentLogLines.isNotEmpty(),
                    containerColor = CrateColors.TapeAmber,
                    shadowOffset = 2.dp,
                    onClick = { logExportLauncher.launch("cratebackup-logs.txt") }
                )
            },
            dismissButton = {
                CartoonButton(
                    text = "关闭",
                    containerColor = CrateColors.KraftPaperSurface,
                    shadowOffset = 2.dp,
                    onClick = { showLogsDialog = false }
                )
            }
        )
    }
}

/**
 * 设置页 5 大分组统一的分类小标题（图标徽章 + 分组主标题 + 简短说明）。
 *
 * @param icon 分组矢量图标。
 * @param title 分组中文名称。
 * @param subtitle 分组简短说明。
 */
@Composable
private fun SettingsGroupHeader(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(scheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = scheme.onPrimaryContainer,
                modifier = Modifier.size(16.dp)
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(
                    color = scheme.onBackground,
                    fontWeight = FontWeight.Black
                )
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 分组卡片内部各项之间的柔和水平分割线。
 */
@Composable
private fun SettingsGroupDivider() {
    HorizontalDivider(
        thickness = 0.8.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    )
}

/**
 * 分组卡片内标准的「标题 + 说明 + Switch」紧凑配置行。
 *
 * @param title 配置项主标题。
 * @param subtitle 配置项功能说明。
 * @param checked 当前开关状态。
 * @param onCheckedChange 开关切换回调。
 * @param icon 可选前置矢量图标。
 */
@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    icon: ImageVector? = null
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = scheme.primary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(
                        color = scheme.onSurface,
                        fontWeight = FontWeight.ExtraBold
                    )
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

/**
 * 外观与体验分组中的主题风格直观预览胶囊（含双色色板缩略图与选中勾选标识）。
 *
 * @param style 主题风格枚举。
 * @param selected 当前是否已激活该主题。
 * @param swatchPrimary 主表面预览色。
 * @param swatchAccent 强调色预览点。
 * @param swatchOutline 描边色预览。
 * @param subtitle 主题风格短说明。
 * @param modifier 外部布局修饰符。
 * @param onClick 切换该主题回调。
 */
@Composable
private fun ThemePreviewCapsule(
    style: AppThemeStyle,
    selected: Boolean,
    swatchPrimary: Color,
    swatchAccent: Color,
    swatchOutline: Color,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val reducedMotion = rememberReducedMotionEnabled()
    val shape = RoundedCornerShape(14.dp)
    val targetBg = if (selected) {
        semantics.accentContainer.copy(alpha = if (isMd3) 0.72f else 0.9f)
    } else {
        scheme.surfaceContainer
    }
    val targetFg = if (selected) semantics.onAccentContainer else scheme.onSurface
    val targetSubtitleColor = if (selected) targetFg.copy(alpha = 0.82f) else scheme.onSurfaceVariant
    val bg by animateColorAsState(
        targetValue = targetBg,
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "themeCapsuleBg"
    )
    val fg by animateColorAsState(
        targetValue = targetFg,
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "themeCapsuleFg"
    )
    val subtitleColor by animateColorAsState(
        targetValue = targetSubtitleColor,
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "themeCapsuleSubtitle"
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.outlineVariant.copy(alpha = 0.65f),
        animationSpec = MotionTokens.colorSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
        label = "themeCapsuleBorderColor"
    )
    val borderWidth by animateDpAsState(
        targetValue = if (selected) 2.dp else 1.dp,
        animationSpec = MotionTokens.dpSpec(MotionTokens.DURATION_FAST, reducedMotion),
        label = "themeCapsuleBorderWidth"
    )

    Surface(
        modifier = modifier
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = bg,
        border = BorderStroke(borderWidth, borderColor)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(swatchPrimary)
                            .border(1.dp, swatchOutline, CircleShape)
                    )
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(swatchAccent)
                            .border(1.dp, swatchOutline, CircleShape)
                    )
                }
                AnimatedVisibility(
                    visible = selected,
                    enter = MotionTokens.badgePopEnter(reducedMotion),
                    exit = MotionTokens.badgePopExit(reducedMotion)
                ) {
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .clip(CircleShape)
                            .background(scheme.primary),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = "已选中",
                            tint = scheme.onPrimary,
                            modifier = Modifier.size(12.dp)
                        )
                    }
                }
            }
            Text(
                text = style.label,
                style = MaterialTheme.typography.labelLarge.copy(
                    color = fg,
                    fontWeight = FontWeight.ExtraBold
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = subtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * 定时自动增量备份执行时间选择对话框（24 小时制）。
 *
 * 采用 Material 3 [TimePicker] 并结合当前主题配色表，同时适配卡通纸箱工坊（浅/深色）与
 * Material Design 3（浅/深色）四态主题。
 *
 * @param initialHour 初始小时（`0..23`）。
 * @param initialMinute 初始分钟（`0..59`）。
 * @param onDismiss 关闭对话框回调（不保存修改）。
 * @param onConfirm 确认选择回调，参数依次为 `(hour, minute)`。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleTimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val timePickerState = rememberTimePickerState(
        initialHour = initialHour.coerceIn(0, 23),
        initialMinute = initialMinute.coerceIn(0, 59),
        is24Hour = true
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(22.dp),
        containerColor = scheme.surfaceContainerHigh,
        title = {
            Text(
                text = "设置定时备份时间",
                style = MaterialTheme.typography.titleLarge,
                color = scheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "选择每天尝试静默执行增量备份的时刻（24 小时制）",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant
                )
                TimePicker(
                    state = timePickerState,
                    colors = TimePickerDefaults.colors(
                        clockDialColor = scheme.surfaceContainerHighest,
                        selectorColor = scheme.primary,
                        containerColor = scheme.surfaceContainerHigh,
                        timeSelectorSelectedContainerColor = semantics.accentContainer,
                        timeSelectorSelectedContentColor = semantics.onAccentContainer,
                        timeSelectorUnselectedContainerColor = scheme.surfaceContainerHighest,
                        timeSelectorUnselectedContentColor = scheme.onSurface
                    )
                )
            }
        },
        confirmButton = {
            CartoonButton(
                text = "确定",
                containerColor = CrateColors.TapeAmber,
                shadowOffset = 2.dp,
                onClick = { onConfirm(timePickerState.hour, timePickerState.minute) }
            )
        },
        dismissButton = {
            CartoonButton(
                text = "取消",
                containerColor = CrateColors.KraftPaperSurface,
                shadowOffset = 2.dp,
                onClick = onDismiss
            )
        }
    )
}
