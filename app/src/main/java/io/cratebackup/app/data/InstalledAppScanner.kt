package io.cratebackup.app.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.cratebackup.app.domain.AppItem
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 扫描已安装应用后的综合结果。
 *
 * @property apps 扫描到的应用列表（包含主空间用户应用、系统应用以及 Root 模式下发现的多用户分身应用）。
 * @property availableUsers 当前设备检测到的 Android 用户空间列表（`userId` 到中文空间标签）。
 */
data class AppScanResult(
    val apps: List<AppItem>,
    val availableUsers: List<Pair<Int, String>>
)

/**
 * 已安装应用与多用户分身应用扫描器。
 *
 * 在 `Dispatchers.Default` 后台线程读取主空间（User 0）应用信息、提取图标亚克力色板；
 * 当设备具备 Root 权限时，进一步通过 [RootShellHelper] 枚举多用户空间（如 MIUI/HyperOS 999 分身、
 * 工作空间 10、三星双开等），将分身空间中安装的应用独立实例化为 `isClonedApp = true` 的 [AppItem]。
 *
 * @property context 应用上下文，用于访问 [PackageManager]。
 * @property rootShellHelper Root 多用户查询助手。
 */
class InstalledAppScanner(
    private val context: Context,
    private val rootShellHelper: RootShellHelper
) {

    /**
     * 扫描设备上的可备份应用列表与可用用户空间列表。
     *
     * @param includeSystemApps 是否包含主空间系统预装应用。
     * @param rootAvailable 当前设备是否具备可用的 Root 权限（决定是否扫描分身空间及标记 `hasPrivateData`）。
     * @return 包含完整应用列表与用户空间列表的 [AppScanResult]。
     */
    suspend fun scanInstalledApps(
        includeSystemApps: Boolean,
        rootAvailable: Boolean
    ): AppScanResult = withContext(Dispatchers.Default) {
        val pm = context.packageManager
        val packages: List<PackageInfo> = runCatching {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        }.getOrElse {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }

        val selfPackage = context.packageName
        val baseAppMap = LinkedHashMap<String, AppItem>(packages.size)
        val result = ArrayList<AppItem>(packages.size)

        for (pkgInfo in packages) {
            val appInfo = pkgInfo.applicationInfo ?: continue
            if (pkgInfo.packageName == selfPackage) continue

            val apkPaths = collectApkPaths(appInfo)
            if (apkPaths.isEmpty()) continue

            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0

            val estimatedSize = apkPaths.sumOf { path ->
                runCatching { File(path).length().coerceAtLeast(0L) }.getOrDefault(0L)
            }

            val appLabel = runCatching {
                pm.getApplicationLabel(appInfo).toString().trim()
            }.getOrDefault(pkgInfo.packageName).ifBlank { pkgInfo.packageName }

            val iconDrawable = runCatching { pm.getApplicationIcon(appInfo) }.getOrNull()
            val accentColors = AppIconPaletteExtractor.extractAccentColors(iconDrawable)

            val item = AppItem(
                packageName = pkgInfo.packageName,
                appName = appLabel,
                versionName = pkgInfo.versionName ?: "1.0",
                versionCode = pkgInfo.longVersionCode,
                apkPaths = apkPaths,
                estimatedSizeBytes = estimatedSize,
                isSystemApp = isSystem,
                accentColors = accentColors,
                userId = 0,
                userLabel = "主空间",
                isClonedApp = false,
                hasPrivateData = rootAvailable
            )
            baseAppMap[pkgInfo.packageName] = item
            if (!isSystem || includeSystemApps) {
                result.add(item)
            }
        }

        // Root 模式下枚举分身/工作资料等非零用户空间，并为其中安装的第三方应用生成独立分身卡片
        val availableUsers = if (rootAvailable) {
            rootShellHelper.listAndroidUsers()
        } else {
            listOf(0 to "主空间")
        }

        if (rootAvailable) {
            for ((uid, label) in availableUsers) {
                if (uid == 0) continue
                val clonedPackages = rootShellHelper.listPackagesForUser(uid)
                for (pkg in clonedPackages) {
                    if (pkg == selfPackage) continue
                    val base = baseAppMap[pkg] ?: continue
                    // 分身空间通常只关注用户应用（若用户开启包含系统应用，也允许展示）
                    if (base.isSystemApp && !includeSystemApps) continue
                    result.add(
                        base.copy(
                            userId = uid,
                            userLabel = label,
                            isClonedApp = true,
                            hasPrivateData = true
                        )
                    )
                }
            }
        }

        result.sortWith(compareBy<AppItem>({ it.appName.lowercase() }, { it.userId }))
        AppScanResult(apps = result, availableUsers = availableUsers)
    }

    /**
     * 收集指定应用的 `sourceDir` 及所有 `splitSourceDirs` 路径。
     *
     * @param appInfo 应用信息对象。
     * @return 去重且非空的 APK 绝对路径列表。
     */
    private fun collectApkPaths(appInfo: ApplicationInfo): List<String> {
        val paths = LinkedHashSet<String>()
        appInfo.sourceDir?.takeIf { it.isNotBlank() }?.let { paths.add(it) }
        appInfo.splitSourceDirs?.forEach { split ->
            if (!split.isNullOrBlank()) paths.add(split)
        }
        return paths.toList()
    }
}
