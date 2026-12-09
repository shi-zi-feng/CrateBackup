package io.cratebackup.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.cratebackup.app.MainActivity
import io.cratebackup.app.R

/**
 * CrateBackup 后台守护前台服务（Keep-Alive Foreground Service）。
 *
 * 采用低优先级静默通知渠道（无提示音、无震动、不显示角标）与 `START_STICKY` 重建策略，
 * 以 [ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC] 类型在后台保活，
 * 保障大体积应用归档、定时自动增量备份以及局域网/云端断点续传不易被系统回收。
 */
class KeepAliveForegroundService : Service() {

    private var currentStatusText: String = DEFAULT_STATUS_TEXT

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

            else -> {
                val nextText = intent?.getStringExtra(EXTRA_STATUS_TEXT)?.trim()
                if (!nextText.isNullOrEmpty()) {
                    currentStatusText = nextText
                }
            }
        }

        val notification = buildNotification(this, currentStatusText)
        val started = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
            true
        }.onFailure { err ->
            Log.w(TAG, "启动后台守护前台通知失败: ${err.javaClass.simpleName}")
        }.getOrDefault(false)

        if (!started) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        return START_STICKY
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

        /**
         * 状态文本 Intent Extra 键名。
         */
        const val EXTRA_STATUS_TEXT = "extra_status_text"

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
                true
            }.onFailure { err ->
                Log.w(TAG, "请求启动 KeepAliveForegroundService 失败: ${err.javaClass.simpleName}")
            }.getOrDefault(false)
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
            if (!isRunning || statusText.isBlank()) return
            runCatching {
                val appContext = context.applicationContext
                ensureNotificationChannel(appContext)
                val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                manager?.notify(NOTIFICATION_ID, buildNotification(appContext, statusText.trim()))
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
        private fun buildNotification(context: Context, statusText: String): Notification {
            val openAppIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(CHANNEL_NAME)
                .setContentText(statusText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(statusText))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
                .build()
        }
    }
}
