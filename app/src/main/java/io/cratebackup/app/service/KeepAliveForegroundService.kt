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
 * 采用低优先级静默通知渠道（无提示音、无震动、不显示角标）与 `START_STICKY` 重建策略，
 * 以 [ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC] 类型在后台保活，
 * 保障大体积应用归档、定时自动增量备份以及局域网/云端断点续传不易被系统回收。
 */
class KeepAliveForegroundService : Service() {

    private var currentStatusText: String = DEFAULT_STATUS_TEXT
    private var backupProgress: Int? = null
    private var backupProgressIndeterminate: Boolean = false
    private var backupTheme: AppThemeStyle = AppThemeStyle.CARTOON_CRAFT
    private var isForeground = false
    private var finishKeepAliveEnabled = false
    private val finishHandler = Handler(Looper.getMainLooper())
    private val clearFinishedBackup = Runnable {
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
     * 所有 `startForeground` 调用均包裹异常边界，避免 Android 12+ 后台启动限制引发进程崩溃。
     *
     * @param intent 控制指令与可选状态文本。
     * @param flags 系统启动标志位。
     * @param startId 本次启动请求标识。
     * @return 正常守护返回 [START_STICKY]，主动停止返回 [START_NOT_STICKY]。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                isRunning = false
                isStartRequested = false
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
                finishHandler.removeCallbacks(clearFinishedBackup)
                backupProgress = null
                backupProgressIndeterminate = false
                currentStatusText = intent.getStringExtra(EXTRA_STATUS_TEXT)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: DEFAULT_STATUS_TEXT
            }

            ACTION_START_BACKUP,
            ACTION_UPDATE_BACKUP_PROGRESS -> {
                finishHandler.removeCallbacks(clearFinishedBackup)
                finishKeepAliveEnabled = false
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
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        return START_STICKY
    }

    /** Publishes the service's single source of truth to its foreground notification. */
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

        /** Shows a terminal backup result briefly before returning to keep-alive or stopping. */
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
                isStartRequested = true
                true
            }.onFailure { err ->
                Log.w(TAG, "请求启动 KeepAliveForegroundService 失败: ${err.javaClass.simpleName}")
            }.getOrDefault(false)
        }

        /**
         * 在用户启动备份时开启带进度的前台通知。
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
            Log.w(TAG, "请求启动备份进度通知失败: ${err.javaClass.simpleName}")
        }.getOrDefault(false)

        /**
         * 刷新当前备份进度，通知大图与界面选择的主题风格保持一致。
         */
        fun updateBackupProgress(
            context: Context,
            statusText: String,
            progressFraction: Float,
            themeStyle: AppThemeStyle
        ) {
            if (!isRunning && !isStartRequested) {
                // The service may have been stopped while the backup continued. Re-promote it
                // with the latest progress instead of silently dropping this update.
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
                Log.w(TAG, "刷新备份进度通知失败: ${err.javaClass.simpleName}")
            }
        }

        /** Keeps the terminal result visible briefly, then restores keep-alive or removes the service. */
        fun finishBackupProgress(
            context: Context,
            statusText: String,
            themeStyle: AppThemeStyle,
            keepAliveEnabled: Boolean
        ) {
            runCatching {
                val appContext = context.applicationContext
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
                Log.w(TAG, "发布备份完成通知失败: ${err.javaClass.simpleName}")
            }
        }

        /** Backwards-compatible completion entry point. */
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
                Log.w(TAG, "刷新守护通知文案失败: ${err.javaClass.simpleName}")
            }
        }

        /**
         * 确保低打扰静默通知渠道已注册。
         *
         * @param context 应用上下文。
         */
        private fun ensureNotificationChannel(context: Context) {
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
