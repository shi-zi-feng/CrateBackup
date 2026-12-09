package io.cratebackup.app

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.cratebackup.app.ui.CrateBackupApp
import io.cratebackup.app.ui.theme.CrateBackupTheme

/**
 * CrateBackup（高级备份）应用主入口 Activity。
 *
 * 采用沉浸式 Edge-to-Edge 浅色系统栏配置以贴合温暖牛皮纸视觉主题，
 * 仅负责平台生命周期装配与 Jetpack Compose 根视图挂载。
 */
class MainActivity : ComponentActivity() {

    /**
     * 初始化沉浸式边到边显示并挂载 [CrateBackupTheme] 与 [CrateBackupApp]。
     *
     * @param savedInstanceState 系统重建保存的状态包。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                scrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                scrim = Color.TRANSPARENT,
                darkScrim = Color.TRANSPARENT
            )
        )
        setContent {
            CrateBackupTheme {
                CrateBackupApp()
            }
        }
    }
}
