package com.wechatpro.phonebackup

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wechatpro.phonebackup.backup.BackupScope
import com.wechatpro.phonebackup.root.RootChecker

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val rootAvailable = RootChecker.isRootAvailable()
        setContent {
            Column(Modifier.padding(16.dp)) {
                Text("PhoneBackup 0.1.0")
                Text(if (rootAvailable) "Root：可用" else "Root：不可用（请先获取 Root 权限）")
                Text("备份范围：")
                BackupScope.all.forEach { Text("- ${it.label}") }
                Text("存储：本地（先本地），可同步到 WebDAV / NAS（待接入）")
            }
        }
    }
}
