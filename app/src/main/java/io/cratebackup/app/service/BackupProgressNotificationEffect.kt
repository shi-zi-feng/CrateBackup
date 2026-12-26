package io.cratebackup.app.service

import android.content.Context
import android.content.ContextWrapper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import io.cratebackup.app.MainActivity
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val NOTIFICATION_UPDATE_INTERVAL_MS = 500L

/** 保持单个前台通知与批量备份实时进度及最终结束状态同步。 */
@Composable
fun BackupProgressNotificationEffect(viewModel: CrateBackupViewModel) {
    val context = LocalContext.current

    LaunchedEffect(viewModel, context) {
        var notificationStarted = false
        var lastPublishedAt = 0L
        var pendingSnapshot: BackupNotificationSnapshot? = null
        var flushJob: Job? = null

        viewModel.uiState
            .map { state ->
                val backup = state.activeBackup
                val themeStyle = state.settings.themeStyle
                val appName = backup.currentApp?.appName
                val batchPercent = (backup.batchProgressFraction.coerceIn(0f, 1f) * 100)
                    .roundToInt()
                    .coerceIn(0, 100)
                val themeLabel = when (themeStyle) {
                    AppThemeStyle.CARTOON_CRAFT -> "卡通纸箱工坊"
                    AppThemeStyle.MATERIAL_YOU -> "Material Design 3"
                }
                val statusText = buildString {
                    append(themeLabel)
                    if (backup.totalApps > 0) {
                        append(" · ${backup.currentIndex.coerceAtLeast(1)}/${backup.totalApps}")
                    }
                    if (!appName.isNullOrBlank()) append(" · $appName")
                    if (backup.statusMessage.isNotBlank()) append(" · ${backup.statusMessage}")
                    append(" · $batchPercent%")
                }

                BackupNotificationSnapshot(
                    isRunning = backup.isRunning,
                    statusText = statusText,
                    progressFraction = batchPercent / 100f,
                    themeStyle = themeStyle
                )
            }
            .distinctUntilChanged()
            .collect { snapshot ->
                if (snapshot.isRunning) {
                    if (!notificationStarted) {
                        context.findMainActivity()?.requestNotificationPermissionOnceForBackup()
                        notificationStarted = KeepAliveForegroundService.startBackupProgress(
                            context = context.applicationContext,
                            statusText = snapshot.statusText,
                            progressFraction = snapshot.progressFraction,
                            themeStyle = snapshot.themeStyle
                        )
                        if (notificationStarted) lastPublishedAt = SystemClock.elapsedRealtime()
                    } else {
                        pendingSnapshot = snapshot
                        val remaining = NOTIFICATION_UPDATE_INTERVAL_MS -
                            (SystemClock.elapsedRealtime() - lastPublishedAt)
                        if (remaining <= 0L) {
                            KeepAliveForegroundService.updateBackupProgress(
                                context.applicationContext,
                                snapshot.statusText,
                                snapshot.progressFraction,
                                snapshot.themeStyle
                            )
                            lastPublishedAt = SystemClock.elapsedRealtime()
                            pendingSnapshot = null
                        } else if (flushJob == null) {
                            flushJob = launch {
                                delay(remaining)
                                val latest = pendingSnapshot
                                pendingSnapshot = null
                                flushJob = null
                                if (latest != null && notificationStarted && latest.isRunning) {
                                    KeepAliveForegroundService.updateBackupProgress(
                                        context.applicationContext,
                                        latest.statusText,
                                        latest.progressFraction,
                                        latest.themeStyle
                                    )
                                    lastPublishedAt = SystemClock.elapsedRealtime()
                                }
                            }
                        }
                    }
                } else {
                    // 备份退出运行态时立即取消尚未触发的延迟刷新并重置状态，避免过期 99% 进度覆盖终态完成通知。
                    flushJob?.cancel()
                    flushJob = null
                    pendingSnapshot = null
                    notificationStarted = false
                }
            }
    }
}

/**
 * 沿 [ContextWrapper] 包装链向上查找宿主 [MainActivity]。
 *
 * @return 找到时返回 [MainActivity] 实例，否则返回 `null`。
 */
private fun Context.findMainActivity(): MainActivity? {
    var candidate: Context = this
    while (candidate is ContextWrapper) {
        if (candidate is MainActivity) return candidate
        val base = candidate.baseContext
        if (base === candidate) break
        candidate = base
    }
    return candidate as? MainActivity
}

/**
 * 备份进度前台通知的不可变节流快照。
 *
 * @property isRunning 当前批量备份是否仍处于运行中。
 * @property statusText 通知展示的进度摘要文案。
 * @property progressFraction 归一化总进度比例（`0f..1f`）。
 * @property themeStyle 当前界面主题风格，用于匹配通知大图配色。
 */
private data class BackupNotificationSnapshot(
    val isRunning: Boolean,
    val statusText: String,
    val progressFraction: Float,
    val themeStyle: AppThemeStyle
)
