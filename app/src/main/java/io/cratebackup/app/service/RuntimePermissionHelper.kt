package io.cratebackup.app.service

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import androidx.core.content.ContextCompat
import io.cratebackup.app.MainActivity

/**
 * 运行时关键权限检测与请求清单构建助手。
 *
 * 统一封装以下系统与 ROM 级动态权限判断，避免散落在 UI 与 ViewModel 中硬编码：
 * - Android 13+（API 33+）通知权限：`android.permission.POST_NOTIFICATIONS`；
 * - Android 17+（API 37+）本地网络权限：`android.permission.ACCESS_LOCAL_NETWORK`（局域网 mDNS/UDP/TCP 必选）；
 * - 小米 HyperOS / MIUI 等定制 ROM 的危险权限：`com.android.permission.GET_INSTALLED_APPS`。
 */
object RuntimePermissionHelper {

    /** Android 17（API 37）新增的本地网络访问运行时权限名。 */
    const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

    /** 小米 HyperOS / MIUI 等定制 ROM 用于读取已安装应用列表的危险权限名。 */
    const val PERMISSION_GET_INSTALLED_APPS = "com.android.permission.GET_INSTALLED_APPS"

    /**
     * 判断当前设备是否需要申请 Android 17+ 本地网络访问权限。
     *
     * @return 当前系统 API >= 37 返回 `true`，否则返回 `false`。
     */
    fun requiresLocalNetworkPermission(): Boolean = Build.VERSION.SDK_INT >= 37

    /**
     * 判断当前应用是否已具备通知发送权限。
     *
     * Android 12L 及以下无需运行时申请，直接返回 `true`。
     *
     * @param context 应用或界面上下文。
     * @return 已授权或无需申请时返回 `true`。
     */
    fun isNotificationPermissionGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 判断当前应用是否已具备本地网络访问权限（用于局域网 NSD/UDP 发现与 TCP 直连传输）。
     *
     * Android 16 及以下无需运行时申请，直接返回 `true`。
     *
     * @param context 应用或界面上下文。
     * @return 已授权或无需申请时返回 `true`。
     */
    fun isLocalNetworkPermissionGranted(context: Context): Boolean {
        if (!requiresLocalNetworkPermission()) return true
        return ContextCompat.checkSelfPermission(
            context,
            PERMISSION_ACCESS_LOCAL_NETWORK
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 检测当前 ROM 是否将 `com.android.permission.GET_INSTALLED_APPS` 定义为可动态申请的危险权限。
     *
     * 原生 Android 与未定义该权限的厂商 ROM 上返回 `false`，避免触发无效的系统权限请求。
     *
     * @param context 应用或界面上下文。
     * @return 若存在且保护级别为 `dangerous` 返回 `true`，否则返回 `false`。
     */
    fun isInstalledAppsPermissionSupported(context: Context): Boolean {
        return runCatching {
            val info = context.packageManager.getPermissionInfo(PERMISSION_GET_INSTALLED_APPS, 0)
            // 使用 baseProtection（旧版保护级别掩码）判断是否为可弹窗申请的危险权限。
            info.protection == PermissionInfo.PROTECTION_DANGEROUS
        }.getOrDefault(false)
    }

    /**
     * 判断当前应用是否已具备读取已安装应用列表的自定义 ROM 权限。
     *
     * 若当前系统不支持 `com.android.permission.GET_INSTALLED_APPS` 危险权限，则视作已满足（返回 `true`）。
     *
     * @param context 应用或界面上下文。
     * @return 已授权或系统无需该权限时返回 `true`。
     */
    fun isInstalledAppsPermissionGranted(context: Context): Boolean {
        if (!isInstalledAppsPermissionSupported(context)) return true
        return ContextCompat.checkSelfPermission(
            context,
            PERMISSION_GET_INSTALLED_APPS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 收集应用启动阶段需要主动检查并申请的缺失运行时权限列表（通知权限 + 应用列表权限）。
     *
     * @param context 应用或界面上下文。
     * @return 待申请的权限名称列表，全部已就绪时返回空列表。
     */
    fun collectStartupPermissionsToRequest(context: Context): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isNotificationPermissionGranted(context)) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (isInstalledAppsPermissionSupported(context) && !isInstalledAppsPermissionGranted(context)) {
            add(PERMISSION_GET_INSTALLED_APPS)
        }
    }

    /**
     * 判断当前应用是否已具备可选 Wi-Fi Direct（P2P）直连所需的 `NEARBY_WIFI_DEVICES` 权限。
     *
     * Android 12L 及以下无需运行时申请，直接返回 `true`。
     *
     * @param context 应用或界面上下文。
     * @return 已授权或无需申请时返回 `true`。
     */
    fun isNearbyWifiPermissionGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.NEARBY_WIFI_DEVICES
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 收集局域网发现与互传前缺失的本地网络运行时权限列表。
     *
     * @param context 应用或界面上下文。
     * @return Android 17+ 未授权时返回 `[ACCESS_LOCAL_NETWORK]`，否则返回空列表。
     */
    fun collectLocalNetworkPermissionsToRequest(context: Context): List<String> = buildList {
        if (requiresLocalNetworkPermission() && !isLocalNetworkPermissionGranted(context)) {
            add(PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    /**
     * 收集开启可选 Wi-Fi Direct 直连通道前需要申请的运行时权限列表。
     *
     * @param context 应用或界面上下文。
     * @return Android 13+ 未授权时返回 `[NEARBY_WIFI_DEVICES]`，否则返回空列表。
     */
    fun collectWifiDirectPermissionsToRequest(context: Context): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isNearbyWifiPermissionGranted(context)) {
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (requiresLocalNetworkPermission() && !isLocalNetworkPermissionGranted(context)) {
            add(PERMISSION_ACCESS_LOCAL_NETWORK)
        }
    }

    /**
     * 沿 [ContextWrapper] 链向上解析宿主 [MainActivity] 实例。
     *
     * @param context Compose `LocalContext.current` 或任意界面上下文。
     * @return 对应的 [MainActivity]，非 Activity 上下文返回 `null`。
     */
    fun findMainActivity(context: Context): MainActivity? {
        var candidate: Context = context
        while (candidate is ContextWrapper) {
            if (candidate is MainActivity) return candidate
            val base = candidate.baseContext
            if (base === candidate) break
            candidate = base
        }
        return candidate as? MainActivity
    }
}
