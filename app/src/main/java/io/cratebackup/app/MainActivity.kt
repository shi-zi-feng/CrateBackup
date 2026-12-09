package io.cratebackup.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import io.cratebackup.app.ui.CrateBackupApp

/**
 * CrateBackup（高级备份）应用主入口 Activity。
 *
 * 启用沉浸式 Edge-to-Edge 显示并挂载顶层 [CrateBackupApp]（由根组件根据持久化主题实时驱动
 * 卡通纸箱工坊或 Material Design 3 深浅色主题）。
 */
class MainActivity : ComponentActivity() {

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
}
