package io.cratebackup.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.cratebackup.app.MainActivity
import io.cratebackup.app.R
import io.cratebackup.app.domain.AppThemeStyle
import java.util.LinkedHashMap

/**
 * CrateBackup 后台守护前台服务（Keep-Alive Foreground Service）。
 *
 * 采用低优先级静默通知渠道（无提示音、无震动、不显示角标）并依据持久化保活开关决定重启策略：
 * 仅在用户显式启用后台守护时返回 `START_STICKY`，其余临时备份进度任务均返回 `START_NOT_STICKY`，
 * 避免进程被回收后误弹过期常驻通知。同时实现 Android 15+ [onTimeout] 超时优雅退出，防止触发配额崩溃。
 */
class KeepAliveForegroundService : Service() {

    private var currentStatusText: String = DEFAULT_STATUS_TEXT
    private var backupProgress: Int? = null
    private var backupProgressIndeterminate: Boolean = false
    private var backupTheme: AppThemeStyle = AppThemeStyle.CARTOON_CRAFT
    private var isForeground = false
    private var finishKeepAliveEnabled = false
    /** 标记当前是否正处于备份完成后的短暂结果展示窗口，用于忽略迟到的旧进度刷新。 */
    private var isWaitingFinishClear = false
    private val finishHandler = Handler(Looper.getMainLooper())
    private val clearFinishedBackup = Runnable {
        isWaitingFinishClear = false
        if (backupProgress == 100) {
            if (finishKeepAliveEnabled) {
                backupProgress = null
                currentStatusText = DEFAULT_STATUS_TEXT
                publishCurrentNotification()
            } else {
                if (isForeground) {
                    runCatching {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                }
                isForeground = false
                isRunning = false
                isStartRequested = false
                stopSelf()
            }
        }
    }

    /**
     * 服务创建时初始化低打扰静默通知渠道。
     */
    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel(this)
    }

    /**
     * 处理服务的启动、状态文案刷新与优雅停止指令。
     *
     * 所有 `startForeground` 调用均包裹异常边界，避免 Android 12+ 后台启动限制引发进程崩溃；
     * 当系统以 `intent == null` 重建服务且持久化保活开关为关闭时，立即退出并返回 [START_NOT_STICKY]。
     *
     * @param intent 控制指令与可选状态文本。
     * @param flags 系统启动标志位。
     * @param startId 本次启动请求标识。
     * @return 仅在后台守护持久化开启时返回 [START_STICKY]，其余场景返回 [START_NOT_STICKY]。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null && !isKeepAlivePersistedEnabled(this)) {
            isRunning = false
            isStartRequested = false
            isForeground = false
            isWaitingFinishClear = false
            runCatching {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                persistKeepAliveEnabled(this, false)
                isRunning = false
                isStartRequested = false
                isForeground = false
                isWaitingFinishClear = false
                finishHandler.removeCallbacks(clearFinishedBackup)
                runCatching {
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                }
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_UPDATE_STATUS -> {
                val nextText = intent.getStringExtra(EXTRA_STATUS_TEXT)?.trim()
                if (!nextText.isNullOrEmpty()) {
                    currentStatusText = nextText
                }
            }

            ACTION_START -> {
                persistKeepAliveEnabled(this, true)
                finishHandler.removeCallbacks(clearFinishedBackup)
                isWaitingFinishClear = false
                backupProgress = null
                backupProgressIndeterminate = false
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: DEFAULT_STATUS_TEXT
            }

            ACTION_START_BACKUP -> {
                finishHandler.removeCallbacks(clearFinishedBackup)
                isWaitingFinishClear = false
                finishKeepAliveEnabled = isKeepAlivePersistedEnabled(this)
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "正在备份应用..."
                backupProgress = intent.getIntExtra(EXTRA_PROGRESS, 0).coerceIn(0, 100)
                backupProgressIndeterminate = intent.getBooleanExtra(EXTRA_INDETERMINATE, false)
                backupTheme = AppThemeStyle.entries.firstOrNull {
                    it.name == intent.getStringExtra(EXTRA_THEME_STYLE)
                } ?: AppThemeStyle.CARTOON_CRAFT
            }

            ACTION_UPDATE_BACKUP_PROGRESS -> {
                // 完成通知短暂展示期间忽略迟到的旧进度包，双重防止完成态被覆写回 99% 进行中。
                if (isWaitingFinishClear && isForeground) {
                    return if (isKeepAlivePersistedEnabled(this)) START_STICKY else START_NOT_STICKY
                }
                finishHandler.removeCallbacks(clearFinishedBackup)
                isWaitingFinishClear = false
                finishKeepAliveEnabled = isKeepAlivePersistedEnabled(this)
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "正在备份应用..."
                backupProgress = intent.getIntExtra(EXTRA_PROGRESS, 0).coerceIn(0, 100)
                backupProgressIndeterminate = intent.getBooleanExtra(EXTRA_INDETERMINATE, false)
                backupTheme = AppThemeStyle.entries.firstOrNull {
                    it.name == intent.getStringExtra(EXTRA_THEME_STYLE)
                } ?: AppThemeStyle.CARTOON_CRAFT
            }

            ACTION_FINISH_BACKUP -> {
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: "备份已完成"
                backupProgress = 100
                backupProgressIndeterminate = false
                backupTheme = AppThemeStyle.entries.firstOrNull {
                    it.name == intent.getStringExtra(EXTRA_THEME_STYLE)
                } ?: backupTheme
                finishKeepAliveEnabled = intent.getBooleanExtra(EXTRA_KEEP_ALIVE, false)
                persistKeepAliveEnabled(this, finishKeepAliveEnabled)
                isWaitingFinishClear = true
                finishHandler.removeCallbacks(clearFinishedBackup)
                finishHandler.postDelayed(clearFinishedBackup, FINISHED_NOTIFICATION_HOLD_MS)
            }

            else -> {
                val nextText = intent?.getStringExtra(EXTRA_STATUS_TEXT)?.trim()
                if (!nextText.isNullOrEmpty()) {
                    currentStatusText = nextText
                }
            }
        }

        val notification = buildNotification(
            this,
            currentStatusText,
            backupProgress,
            backupProgressIndeterminate,
            backupTheme
        )
        val started = runCatching {
            if (!isForeground) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                isForeground = true
            } else {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIFICATION_ID, notification)
            }
            true
        }.onFailure { err ->
            Log.w(TAG, "启动后台守护前台通知失败: ${err.javaClass.simpleName}")
        }.getOrDefault(false)

        if (!started) {
            isRunning = false
            isStartRequested = false
            isForeground = false
            isWaitingFinishClear = false
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        return if (isKeepAlivePersistedEnabled(this)) START_STICKY else START_NOT_STICKY
    }

    /**
     * 响应 Android 15+ 前台服务 `dataSync` 运行时长配额超时回调。
     *
     * 立即停止前台状态并结束对应 `startId`，再发送一条可滑动关闭的提示通知，
     * 防止系统抛出 `RemoteServiceException` 导致进程崩溃。
     *
     * @param startId 触发超时的服务启动请求标识。
     * @param fgsType 触发超时的前台服务类型标志位。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "前台服务达到系统 dataSync 配额超时，优雅停止: fgsType=$fgsType startId=$startId")
        finishHandler.removeCallbacks(clearFinishedBackup)
        isWaitingFinishClear = false
        backupProgress = null
        backupProgressIndeterminate = false
        isForeground = false
        isRunning = false
        isStartRequested = false
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        runCatching {
            val timeoutNotification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_backup)
                .setContentTitle("后台守护已暂停")
                .setContentText(TIMEOUT_STATUS_TEXT)
                .setStyle(NotificationCompat.BigTextStyle().bigText(TIMEOUT_STATUS_TEXT))
                .setOngoing(false)
                .setAutoCancel(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.notify(TIMEOUT_NOTIFICATION_ID, timeoutNotification)
        }
        stopSelf(startId)
    }

    /** 将服务当前唯一状态源同步发布到前台通知。 */
    private fun publishCurrentNotification() {
        val notification = buildNotification(
            this,
            currentStatusText,
            backupProgress,
            backupProgressIndeterminate,
            backupTheme
        )
        runCatching {
            if (!isForeground) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                isForeground = true
            } else {
                (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIFICATION_ID, notification)
            }
            isRunning = true
        }.onFailure { error ->
            Log.w(TAG, "更新前台通知失败: ${error.javaClass.simpleName}")
            isForeground = false
            isRunning = false
            isStartRequested = false
            stopSelf()
        }
    }

    /**
     * 本服务为非绑定型启动服务，始终返回 `null`。
     *
     * @param intent 绑定意图。
     * @return `null`。
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 服务销毁时重置运行态标志位。
     */
    override fun onDestroy() {
        isRunning = false
        isStartRequested = false
        isForeground = false
        isWaitingFinishClear = false
        finishHandler.removeCallbacks(clearFinishedBackup)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "CrateBackup.KeepAlive"

        /**
         * 后台守护静默通知渠道 ID。
         */
        const val CHANNEL_ID = "cratebackup_keep_alive_channel"

        /**
         * 面向用户的通知渠道显示名称。
         */
        const val CHANNEL_NAME = "CrateBackup 后台守护"

        /**
         * 前台服务常驻通知 ID。
         */
        const val NOTIFICATION_ID = 4102

        /** 前台服务配额超时后的非驻留提示通知 ID。 */
        private const val TIMEOUT_NOTIFICATION_ID = 4103

        /** 记录用户是否开启后台守护的私有偏好文件名，供系统重建服务时免阻塞读取。 */
        private const val PREFS_NAME = "cratebackup_keep_alive_prefs"
        private const val KEY_KEEP_ALIVE_ENABLED = "keep_alive_enabled"
        private const val TIMEOUT_STATUS_TEXT = "已达到系统后台运行时长配额上限，守护服务已安全停止；下次打开应用或发起备份时将自动恢复。"

        /**
         * 启动前台守护服务的动作名。
         */
        const val ACTION_START = "io.cratebackup.app.service.action.START_KEEP_ALIVE"

        /**
         * 停止前台守护服务的动作名。
         */
        const val ACTION_STOP = "io.cratebackup.app.service.action.STOP_KEEP_ALIVE"

        /**
         * 动态更新前台通知状态文本的动作名。
         */
        const val ACTION_UPDATE_STATUS = "io.cratebackup.app.service.action.UPDATE_KEEP_ALIVE_STATUS"

        /** 启动备份进度通知并提升服务优先级，确保备份切入后台后仍可持续运行。 */
        const val ACTION_START_BACKUP = "io.cratebackup.app.service.action.START_BACKUP_PROGRESS"

        /** 更新备份进度通知。 */
        const val ACTION_UPDATE_BACKUP_PROGRESS = "io.cratebackup.app.service.action.UPDATE_BACKUP_PROGRESS"

        /** 短暂展示备份最终结果通知，随后恢复后台守护或停止服务。 */
        const val ACTION_FINISH_BACKUP = "io.cratebackup.app.service.action.FINISH_BACKUP"

        /**
         * 状态文本 Intent Extra 键名。
         */
        const val EXTRA_STATUS_TEXT = "extra_status_text"
        private const val EXTRA_PROGRESS = "extra_backup_progress"
        private const val EXTRA_INDETERMINATE = "extra_backup_indeterminate"
        private const val EXTRA_THEME_STYLE = "extra_theme_style"
        private const val EXTRA_KEEP_ALIVE = "extra_keep_alive"
        private const val FINISHED_NOTIFICATION_HOLD_MS = 1_500L

        /**
         * 默认前台守护状态提示文案。
         */
        const val DEFAULT_STATUS_TEXT = "后台守护已开启，保障大文件备份与自动任务稳定运行"

        /**
         * 当前进程内后台守护服务的存活状态标记。
         */
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var isStartRequested: Boolean = false

        /**
         * 启动后台守护前台服务。
         *
         * 在缺少通知权限或受系统后台启动限制时安全捕获异常并返回 `false`，不会导致宿主崩溃。
         *
         * @param context 应用或界面上下文。
         * @param statusText 可选初始通知正文文案。
         * @return 成功下发启动指令返回 `true`，失败返回 `false`。
         */
        fun start(context: Context, statusText: String = DEFAULT_STATUS_TEXT): Boolean {
            return runCatching {
                val appContext = context.applicationContext
                ensureNotificationChannel(appContext)
                val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                }
                ContextCompat.startForegroundService(appContext, intent)
                // 仅在前台服务成功拉起后再持久化保活开启状态，避免启动失败时遗留脏标记。
                persistKeepAliveEnabled(appContext, true)
                isStartRequested = true
                true
            }.onFailure { err ->
                isStartRequested = false
                Log.w(TAG, "请求启动 KeepAliveForegroundService 失败: ${err.javaClass.simpleName}")
            }.getOrDefault(false)
        }

        /**
         * 在用户启动备份时开启带进度的前台通知。
         *
         * @param context 应用或界面上下文。
         * @param statusText 当前备份进度摘要文案。
         * @param progressFraction 归一化进度（`0f..1f`）。
         * @param themeStyle 当前界面主题风格。
         * @return 成功下发前台启动指令返回 `true`，失败返回 `false`。
         */
        fun startBackupProgress(
            context: Context,
            statusText: String,
            progressFraction: Float,
            themeStyle: AppThemeStyle
        ): Boolean = runCatching {
            val appContext = context.applicationContext
            ensureNotificationChannel(appContext)
            val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_START_BACKUP
                putExtra(EXTRA_STATUS_TEXT, statusText)
                putExtra(EXTRA_PROGRESS, (progressFraction.coerceIn(0f, 1f) * 100).toInt())
                putExtra(EXTRA_INDETERMINATE, false)
                putExtra(EXTRA_THEME_STYLE, themeStyle.name)
            }
            ContextCompat.startForegroundService(appContext, intent)
            isStartRequested = true
            true
        }.onFailure { err ->
            isStartRequested = false
            Log.w(TAG, "请求启动备份进度通知失败: ${err.javaClass.simpleName}")
        }.getOrDefault(false)

        /**
         * 刷新当前备份进度，通知大图与界面选择的主题风格保持一致。
         *
         * @param context 应用或界面上下文。
         * @param statusText 最新备份进度文案。
         * @param progressFraction 归一化进度（`0f..1f`）。
         * @param themeStyle 当前界面主题风格。
         */
        fun updateBackupProgress(
            context: Context,
            statusText: String,
            progressFraction: Float,
            themeStyle: AppThemeStyle
        ) {
            if (!isRunning && !isStartRequested) {
                // 备份进行中服务可能已被系统回收或手动停止，此处重新拉起前台服务并上报最新进度，避免静默丢弃更新。
                startBackupProgress(context, statusText, progressFraction, themeStyle)
                return
            }
            runCatching {
                val appContext = context.applicationContext
                ensureNotificationChannel(appContext)
                val progress = (progressFraction.coerceIn(0f, 1f) * 100).toInt()
                val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                    action = ACTION_UPDATE_BACKUP_PROGRESS
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                    putExtra(EXTRA_PROGRESS, progress)
                    putExtra(EXTRA_INDETERMINATE, false)
                    putExtra(EXTRA_THEME_STYLE, themeStyle.name)
                }
                appContext.startService(intent)
            }.onFailure { err ->
                // 后台受限导致 startService 失败时复位乐观请求标记，避免后续状态更新被长期静默吞掉。
                isStartRequested = false
                isRunning = false
                Log.w(TAG, "刷新备份进度通知失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 短暂保留最终结果通知，随后按配置恢复后台守护常驻通知或移除前台服务。
         *
         * @param context 应用或界面上下文。
         * @param statusText 备份终态摘要文案。
         * @param themeStyle 当前界面主题风格。
         * @param keepAliveEnabled 是否在结果展示结束后继续保持后台守护服务。
         */
        fun finishBackupProgress(
            context: Context,
            statusText: String,
            themeStyle: AppThemeStyle,
            keepAliveEnabled: Boolean
        ) {
            runCatching {
                val appContext = context.applicationContext
                persistKeepAliveEnabled(appContext, keepAliveEnabled)
                val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                    action = ACTION_FINISH_BACKUP
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                    putExtra(EXTRA_THEME_STYLE, themeStyle.name)
                    putExtra(EXTRA_KEEP_ALIVE, keepAliveEnabled)
                }
                if (isRunning || isStartRequested) {
                    appContext.startService(intent)
                } else {
                    ensureNotificationChannel(appContext)
                    ContextCompat.startForegroundService(appContext, intent)
                    isStartRequested = true
                }
            }.onFailure { err ->
                isStartRequested = false
                isRunning = false
                Log.w(TAG, "发布备份完成通知失败: ${err.javaClass.simpleName}")
            }
        }

        /** 向后兼容的备份完成通知入口。 */
        fun completeBackupProgress(context: Context, keepAliveEnabled: Boolean) {
            finishBackupProgress(
                context,
                "备份已完成",
                AppThemeStyle.CARTOON_CRAFT,
                keepAliveEnabled
            )
        }

        /**
         * 优雅停止后台守护前台服务并移除常驻通知。
         *
         * @param context 应用或界面上下文。
         */
        fun stop(context: Context) {
            runCatching {
                val appContext = context.applicationContext
                persistKeepAliveEnabled(appContext, false)
                val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                    action = ACTION_STOP
                }
                appContext.stopService(intent)
                isRunning = false
                isStartRequested = false
            }.onFailure { err ->
                Log.w(TAG, "停止 KeepAliveForegroundService 失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 动态刷新常驻通知中的状态文本（仅在服务已运行时更新，避免在后台违规拉起前台服务）。
         *
         * @param context 应用或界面上下文。
         * @param statusText 最新的状态提示文本（严禁包含口令、密钥等敏感信息）。
         */
        fun updateStatus(context: Context, statusText: String) {
            if ((!isRunning && !isStartRequested) || statusText.isBlank()) return
            runCatching {
                val appContext = context.applicationContext
                ensureNotificationChannel(appContext)
                val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                    action = ACTION_UPDATE_STATUS
                    putExtra(EXTRA_STATUS_TEXT, statusText.trim())
                }
                appContext.startService(intent)
            }.onFailure { err ->
                isStartRequested = false
                isRunning = false
                Log.w(TAG, "刷新守护通知文案失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 将后台守护开关状态同步写入轻量私有偏好，供系统重启服务时快速判定是否沿用 `START_STICKY`。
         *
         * @param context 应用上下文。
         * @param enabled 是否开启持久化后台守护。
         */
        private fun persistKeepAliveEnabled(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_KEEP_ALIVE_ENABLED, enabled)
                .apply()
        }

        /**
         * 读取持久化后台守护开关状态。
         *
         * @param context 应用上下文。
         * @return 开启时返回 `true`，默认返回 `false`。
         */
        private fun isKeepAlivePersistedEnabled(context: Context): Boolean {
            return context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_KEEP_ALIVE_ENABLED, false)
        }

        /**
         * 确保低打扰静默通知渠道已注册（供 `ScheduledBackupWorker` 提升前台时复用）。
         *
         * @param context 应用上下文。
         */
        internal fun ensureNotificationChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing != null) return

            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持大文件备份、局域网/云端续传与夜间自动增量备份在后台稳定运行"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }

        /**
         * 构建低打扰常驻前台通知对象，点击后返回主界面 [MainActivity]。
         *
         * @param context 应用上下文。
         * @param statusText 当前通知正文文本。
         * @return 构建完成的 [Notification] 实例。
         */
        private fun buildNotification(
            context: Context,
            statusText: String,
            progress: Int? = null,
            indeterminate: Boolean = false,
            themeStyle: AppThemeStyle? = null
        ): Notification {
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_backup)
                .setContentTitle(
                    when {
                        progress == null -> CHANNEL_NAME
                        progress >= 100 -> "备份结果"
                        else -> "正在备份应用"
                    }
                )
                .setContentText(statusText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
                .setOngoing(progress == null || progress < 100)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
            if (progress != null && themeStyle != null) {
                builder
                    .setLargeIcon(createBackupArtwork(context, themeStyle))
                    .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            }
            return builder.build()
        }

        /**
         * 绘制与应用主界面一致的主题插画，供系统通知的大图区域显示。
         */
        private data class ArtworkKey(
            val themeStyle: AppThemeStyle,
            val darkMode: Boolean,
            val background: Int,
            val ink: Int,
            val box: Int,
            val tape: Int
        )

        private val artworkCache = object : LinkedHashMap<ArtworkKey, Bitmap>(4, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ArtworkKey, Bitmap>?): Boolean =
                size > 8
        }

        @Synchronized
        private fun createBackupArtwork(context: Context, themeStyle: AppThemeStyle): Bitmap {
            val darkMode = context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val isMaterial = themeStyle == AppThemeStyle.MATERIAL_YOU
            val background = when {
                isMaterial && darkMode -> systemPaletteColor(context, "system_neutral1_900", 0xFF101918.toInt())
                isMaterial -> systemPaletteColor(context, "system_neutral1_50", 0xFFF4FBF8.toInt())
                darkMode -> 0xFF211B17.toInt()
                else -> 0xFFFBF5EA.toInt()
            }
            val ink = when {
                isMaterial && darkMode -> systemPaletteColor(context, "system_accent1_200", 0xFF80D5C9.toInt())
                isMaterial -> systemPaletteColor(context, "system_accent1_800", 0xFF006A60.toInt())
                darkMode -> 0xFFF5E8D6.toInt()
                else -> 0xFF2C1F18.toInt()
            }
            val box = when {
                isMaterial && darkMode -> systemPaletteColor(context, "system_accent1_700", 0xFF005048.toInt())
                isMaterial -> systemPaletteColor(context, "system_accent1_500", 0xFF006A60.toInt())
                darkMode -> 0xFF604329.toInt()
                else -> 0xFFC98E52.toInt()
            }
            val tape = when {
                isMaterial && darkMode -> systemPaletteColor(context, "system_accent2_300", 0xFFB1CCC6.toInt())
                isMaterial -> systemPaletteColor(context, "system_accent2_100", 0xFFCCE8E2.toInt())
                darkMode -> 0xFFE6A83F.toInt()
                else -> 0xFFF2B749.toInt()
            }
            val key = ArtworkKey(themeStyle, darkMode, background, ink, box, tape)
            artworkCache[key]?.let { return it }

            val size = 192
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val isCartoon = !isMaterial
            val radius = if (isCartoon) 8f else 26f

            paint.color = background
            canvas.drawRoundRect(RectF(4f, 4f, 188f, 188f), 42f, 42f, paint)
            paint.color = box
            canvas.drawRoundRect(RectF(40f, 74f, 152f, 157f), radius, radius, paint)
            paint.color = ink
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = if (isCartoon) 7f else 3f
            canvas.drawRoundRect(RectF(40f, 74f, 152f, 157f), radius, radius, paint)

            val flap = Path().apply {
                moveTo(40f, 81f)
                lineTo(63f, 51f)
                lineTo(129f, 51f)
                lineTo(152f, 81f)
                close()
            }
            paint.style = Paint.Style.FILL
            paint.color = box
            canvas.drawPath(flap, paint)
            paint.style = Paint.Style.STROKE
            paint.color = ink
            paint.strokeWidth = if (isCartoon) 7f else 3f
            canvas.drawPath(flap, paint)
            paint.style = Paint.Style.FILL
            paint.color = tape
            canvas.drawRoundRect(RectF(84f, 53f, 108f, 156f), radius / 2f, radius / 2f, paint)
            artworkCache[key] = bitmap
            return bitmap
        }

        private fun systemPaletteColor(context: Context, name: String, fallback: Int): Int = runCatching {
            val id = context.resources.getIdentifier(name, "color", "android")
            if (id == 0) fallback else context.getColor(id)
        }.getOrDefault(fallback)
    }
}
