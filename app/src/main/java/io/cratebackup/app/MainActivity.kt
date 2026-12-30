package io.cratebackup.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import io.cratebackup.app.service.RuntimePermissionHelper
import io.cratebackup.app.ui.CrateBackupApp
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * CrateBackup（高级备份）应用主入口 Activity。
 *
 * 启用沉浸式 Edge-to-Edge 显示并挂载顶层 [CrateBackupApp]（由根组件根据持久化主题实时驱动
 * 卡通纸箱工坊或 Material Design 3 深浅色主题），同时统一调度以下运行时权限申请：
 * - Android 13+ 通知权限（`POST_NOTIFICATIONS`）；
 * - 小米 HyperOS / MIUI 等定制 ROM 的应用列表权限（`com.android.permission.GET_INSTALLED_APPS`）；
 * - Android 17+ 本地网络权限（`android.permission.ACCESS_LOCAL_NETWORK`）。
 */
class MainActivity : ComponentActivity() {

    /** 通知与 ROM 应用列表权限首次授权完成后的刷新回调（由顶层 Compose 注册）。 */
    private var onInstalledAppsPermissionChanged: (() -> Unit)? = null

    /** 本地网络权限请求结果回调队列，合并并发请求避免覆盖丢失。 */
    private val pendingLocalNetworkCallbacks = mutableListOf<(Boolean) -> Unit>()

    /** 标记当前是否已有本地网络权限弹窗在途中，防止重复弹窗。 */
    private var isLocalNetworkRequestInFlight = false

    /** 可选 Wi-Fi Direct 权限请求结果回调队列，合并并发请求避免覆盖丢失。 */
    private val pendingWifiDirectCallbacks = mutableListOf<(Boolean) -> Unit>()

    /** 标记当前是否已有 Wi-Fi Direct 权限弹窗在途中，防止重复弹窗。 */
    private var isWifiDirectRequestInFlight = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d(TAG, "POST_NOTIFICATIONS 授权结果: $granted")
    }

    private val startupPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        Log.d(TAG, "启动权限批量申请结果: $results")
        val installedAppsGranted = results[RuntimePermissionHelper.PERMISSION_GET_INSTALLED_APPS] == true
        if (installedAppsGranted) {
            // 用户刚刚授予应用列表权限后立即通知上层重扫已安装应用，避免首屏仍为空列表。
            onInstalledAppsPermissionChanged?.invoke()
        }
    }

    private val localNetworkPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Log.d(TAG, "ACCESS_LOCAL_NETWORK 授权结果: $granted")
        isLocalNetworkRequestInFlight = false
        val callbacks = pendingLocalNetworkCallbacks.toList()
        pendingLocalNetworkCallbacks.clear()
        callbacks.forEach { it(granted) }
    }

    private val wifiDirectPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        Log.d(TAG, "Wi-Fi Direct 权限授权结果: $results")
        isWifiDirectRequestInFlight = false
        val callbacks = pendingWifiDirectCallbacks.toList()
        pendingWifiDirectCallbacks.clear()
        callbacks.forEach { it(allGranted) }
    }

    /** 系统安装器返回后完成挂起的恢复项，静态持有可跨 Activity 配置变更交付结果。 */
    private val systemApkInstallerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        pendingSystemApkInstall.getAndSet(null)?.complete(result.resultCode == Activity.RESULT_OK)
    }

    /**
     * 初始化沉浸式边到边显示并挂载 [CrateBackupApp]，随后在首次启动时自动申请缺失的通知与
     * 应用列表权限（每项权限仅自动弹窗一次，避免每次冷启动反复打扰用户）。
     *
     * @param savedInstanceState 系统重建保存的状态包。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CrateBackupApp(
                onInstallApk = ::installApkWithSystemInstaller
            )
        }
        // 在首帧挂载后检查缺失的通知/应用列表权限，确保平板等新装设备也能立即弹出授权引导。
        window.decorView.post {
            requestStartupPermissionsOnce()
        }
    }

    /**
     * 注册应用列表权限（`GET_INSTALLED_APPS`）被新授予时的刷新回调。
     *
     * @param callback 当用户在系统弹窗中允许读取应用列表时触发；传 `null` 解除绑定。
     */
    fun setOnInstalledAppsPermissionGrantedListener(callback: (() -> Unit)?) {
        onInstalledAppsPermissionChanged = callback
    }

    /**
     * 销毁时释放界面回调引用，防止持有过期组件实例造成内存泄漏。
     */
    override fun onDestroy() {
        onInstalledAppsPermissionChanged = null
        pendingLocalNetworkCallbacks.clear()
        isLocalNetworkRequestInFlight = false
        pendingWifiDirectCallbacks.clear()
        isWifiDirectRequestInFlight = false
        super.onDestroy()
    }

    /**
     * 首次启动时按需批量申请缺失的通知权限（API 33+）及定制 ROM 应用列表权限。
     *
     * 每项权限使用独立持久化标记，既确保平板新装后自动弹出，又防止拒绝后每次冷启动重复骚扰。
     */
    fun requestStartupPermissionsOnce() {
        val preferences = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        val candidates = RuntimePermissionHelper.collectStartupPermissionsToRequest(this)
        val toRequest = candidates.filter { perm ->
            when (perm) {
                Manifest.permission.POST_NOTIFICATIONS ->
                    !preferences.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)
                RuntimePermissionHelper.PERMISSION_GET_INSTALLED_APPS ->
                    !preferences.getBoolean(KEY_INSTALLED_APPS_PERMISSION_REQUESTED, false)
                else -> false
            }
        }
        if (toRequest.isEmpty()) return

        // 仅在系统启动器成功拉起权限弹窗后才持久化已请求标记，避免 launch() 异常导致永久跳过弹窗。
        runCatching {
            startupPermissionsLauncher.launch(toRequest.toTypedArray())
        }.onSuccess {
            val editor = preferences.edit()
            toRequest.forEach { perm ->
                when (perm) {
                    Manifest.permission.POST_NOTIFICATIONS ->
                        editor.putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true)
                    RuntimePermissionHelper.PERMISSION_GET_INSTALLED_APPS ->
                        editor.putBoolean(KEY_INSTALLED_APPS_PERMISSION_REQUESTED, true)
                }
            }
            // 使用 apply 异步落盘，避免在主线程首帧回调中触发同步磁盘 I/O。
            editor.apply()
        }.onFailure { err ->
            Log.w(TAG, "发起启动权限请求失败: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    /**
     * 在首次启动备份时请求一次 Android 13+ 通知权限（仅在 `launch()` 成功后记录已请求标记）。
     */
    fun requestNotificationPermissionOnceForBackup() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (RuntimePermissionHelper.isNotificationPermissionGranted(this)) return

        val preferences = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        if (preferences.getBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, false)) return

        runCatching {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }.onSuccess {
            preferences.edit().putBoolean(KEY_NOTIFICATION_PERMISSION_REQUESTED, true).apply()
        }.onFailure { err ->
            Log.w(TAG, "发起通知权限请求失败: ${err.javaClass.simpleName}: ${err.message}")
        }
    }

    /**
     * 在进入局域网互传或执行发现/接收/发送前检查并申请 Android 17+ 本地网络权限。
     *
     * 若当前系统无需该权限或已授予，则立即以 `true` 回调 [onResult]；
     * 并发请求自动并入等待队列，在用户选择后统一分发结果。
     *
     * @param onResult 权限检测或弹窗完成后的回调，`true` 表示允许访问本地网络。
     */
    fun ensureLocalNetworkPermission(onResult: (Boolean) -> Unit) {
        if (RuntimePermissionHelper.isLocalNetworkPermissionGranted(this)) {
            onResult(true)
            return
        }
        pendingLocalNetworkCallbacks.add(onResult)
        if (isLocalNetworkRequestInFlight) return

        isLocalNetworkRequestInFlight = true
        runCatching {
            localNetworkPermissionLauncher.launch(RuntimePermissionHelper.PERMISSION_ACCESS_LOCAL_NETWORK)
        }.onFailure { err ->
            Log.w(TAG, "发起本地网络权限请求失败: ${err.javaClass.simpleName}: ${err.message}")
            isLocalNetworkRequestInFlight = false
            val callbacks = pendingLocalNetworkCallbacks.toList()
            pendingLocalNetworkCallbacks.clear()
            callbacks.forEach { it(false) }
        }
    }

    /**
     * 在用户显式开启可选 Wi-Fi Direct 直连通道时按需申请 `NEARBY_WIFI_DEVICES`（及 Android 17 本地网络）权限。
     *
     * 默认不开启直连时绝不主动弹窗；并发请求自动合并排队并在授权后统一回调。
     *
     * @param onResult 授权检测完成回调，`true` 表示可继续启动 Wi-Fi Direct。
     */
    fun ensureWifiDirectPermissions(onResult: (Boolean) -> Unit) {
        val missing = RuntimePermissionHelper.collectWifiDirectPermissionsToRequest(this)
        if (missing.isEmpty()) {
            onResult(true)
            return
        }
        pendingWifiDirectCallbacks.add(onResult)
        if (isWifiDirectRequestInFlight) return

        isWifiDirectRequestInFlight = true
        runCatching {
            wifiDirectPermissionLauncher.launch(missing.toTypedArray())
        }.onFailure { err ->
            Log.w(TAG, "发起 Wi-Fi Direct 权限请求失败: ${err.javaClass.simpleName}: ${err.message}")
            isWifiDirectRequestInFlight = false
            val callbacks = pendingWifiDirectCallbacks.toList()
            pendingWifiDirectCallbacks.clear()
            callbacks.forEach { it(false) }
        }
    }

    /**
     * 使用系统安装器恢复单个 APK，并在系统返回成功或取消结果后结束挂起调用。
     *
     * Activity Result 启动在主线程执行，恢复协程可在后台线程等待，不阻塞界面；共享挂起结果
     * 允许系统页面期间发生的 Activity 重建仍把结果交给原恢复任务。一次只允许一个系统安装流程。
     *
     * @param apkFile 已解包并由 FileProvider 授权读取的 APK。
     * @return 仅系统返回 `RESULT_OK` 时为真；启动失败、安装失败或用户取消均为假。
     */
    @Suppress("DEPRECATION")
    suspend fun installApkWithSystemInstaller(apkFile: File): Boolean {
        val result = CompletableDeferred<Boolean>()
        val started = withContext(Dispatchers.Main.immediate) {
            if (!pendingSystemApkInstall.compareAndSet(null, result)) return@withContext false
            runCatching {
                val contentUri = FileProvider.getUriForFile(
                    this@MainActivity,
                    "${packageName}.fileprovider",
                    apkFile
                )
                // 通过返回结果确认安装是否完成，单凭启动系统安装页无法判定用户是否取消。
                val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                    setDataAndType(contentUri, "application/vnd.android.package-archive")
                    putExtra(Intent.EXTRA_RETURN_RESULT, true)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                systemApkInstallerLauncher.launch(intent)
                true
            }.getOrElse {
                pendingSystemApkInstall.compareAndSet(result, null)
                false
            }
        }
        if (!started) return false
        return result.await()
    }

    private companion object {
        /** 等待系统安装器最终结果的单槽协调器，避免并行弹出多个安装确认界面。 */
        val pendingSystemApkInstall = AtomicReference<CompletableDeferred<Boolean>?>(null)
        const val TAG = "CrateBackup.Perms"
        const val PREFERENCES_NAME = "cratebackup_runtime_permissions"
        const val KEY_NOTIFICATION_PERMISSION_REQUESTED = "post_notifications_requested"
        const val KEY_INSTALLED_APPS_PERMISSION_REQUESTED = "get_installed_apps_requested"
    }
}
