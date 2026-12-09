package io.cratebackup.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.ContextCompat
import io.cratebackup.app.ui.CrateBackupApp

/**
 * CrateBackup（高级备份）应用主入口 Activity。
 *
 * 启用沉浸式 Edge-to-Edge 显示并挂载顶层 [CrateBackupApp]（由根组件根据持久化主题实时驱动
 * 卡通纸箱工坊或 Material Design 3 深浅色主题）。
 */
class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* A denied notification permission does not prevent the backup itself. */ }

    /**
     * 初始化沉浸式边到边显示并挂载 [CrateBackupApp]。
     *
     * @param savedInstanceState 系统重建保存的状态包。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CrateBackupApp()
        }
    }

    /** Requests Android 13+ notification permission once when the first backup starts. */
    fun requestNotificationPermissionOnceForBackup() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return

        val preferences = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        if (preferences.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) return

        preferences.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).commit()
        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private companion object {
        const val PREFERENCES_NAME = "cratebackup_runtime_permissions"
        const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "post_notifications_requested"
    }
}
