package io.cratebackup.app.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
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
 * 已安装应用与多用户分身应用扫描器（两阶段高性能架构）。
 *
 * - **第一阶段（极速列表加载）**：在 `Dispatchers.Default` 快速读取包元数据与 APK 体积，
 *   不解码任何应用图标也不提取 `iconPixelGrid`，确保即使设备安装上千个应用也能瞬间首屏展示；
 * - **按需图标色阵提取**：仅在用户真正点击「开始打包」时，对已勾选的应用懒加载提取 `accentColors` 与 4×4 `iconPixelGrid`。
 *
 * @property context 应用上下文，用于访问 [PackageManager]。
 * @property rootShellHelper Root 多用户查询助手。
 */
class InstalledAppScanner(
    private val context: Context,
    private val rootShellHelper: RootShellHelper
) {

    /**
     * 极速扫描设备上的可备份应用列表与可用用户空间列表（跳过图标位图解码）。
     *
     * @param includeSystemApps 是否包含主空间系统预装应用。
     * @param rootAvailable 当前设备是否具备可用的 Root 权限（决定是否扫描分身空间及将 `dataSizeBytes` 初始标记为 `-1L` 异步统计）。
     * @return 包含完整应用列表与用户空间列表的 [AppScanResult]。
     */
    suspend fun scanInstalledApps(
        includeSystemApps: Boolean,
        rootAvailable: Boolean
    ): AppScanResult = withContext(Dispatchers.Default) {
        val pm = context.packageManager
        val packages: List<PackageInfo> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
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

            val apkSize = apkPaths.sumOf { path ->
                runCatching { File(path).length().coerceAtLeast(0L) }.getOrDefault(0L)
            }

            val appLabel = runCatching {
                pm.getApplicationLabel(appInfo).toString().trim()
            }.getOrDefault(pkgInfo.packageName).ifBlank { pkgInfo.packageName }

            val item = AppItem(
                packageName = pkgInfo.packageName,
                appName = appLabel,
                versionName = pkgInfo.versionName ?: "1.0",
                versionCode = pkgInfo.longVersionCode,
                apkPaths = apkPaths,
                estimatedSizeBytes = apkSize,
                isSystemApp = isSystem,
                accentColors = AppIconPaletteExtractor.DEFAULT_ACRYLIC_PALETTE,
                userId = 0,
                userLabel = "主空间",
                isClonedApp = false,
                hasPrivateData = rootAvailable,
                iconPixelGrid = emptyList(),
                apkSizeBytes = apkSize,
                dataSizeBytes = if (rootAvailable) -1L else 0L
            )
            baseAppMap[pkgInfo.packageName] = item
            if (!isSystem || includeSystemApps) {
                result.add(item)
            }
        }

        // Root 模式下枚举分身/工作资料等非零用户空间，并为其中安装的应用生成独立分身卡片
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
                    if (base.isSystemApp && !includeSystemApps) continue
                    result.add(
                        base.copy(
                            userId = uid,
                            userLabel = label,
                            isClonedApp = true,
                            hasPrivateData = true,
                            dataSizeBytes = -1L
                        )
                    )
                }
            }
        }

        result.sortWith(compareBy<AppItem>({ it.appName.lowercase() }, { it.userId }))
        AppScanResult(apps = result, availableUsers = availableUsers)
    }

    /**
     * 仅为即将打包的已选应用懒加载提取真实主色板与 4×4 图标像素色阵，避免扫描阶段解码上千个图标拖慢首屏。
     *
     * 同一包名在主空间与分身空间共享同一缓存结果，不重复解码。
     *
     * @param selectedApps 用户勾选待打包的应用列表。
     * @return 已填充 `accentColors` 与 `iconPixelGrid` 的应用列表。
     */
    suspend fun enrichSelectedAppsIcons(selectedApps: List<AppItem>): List<AppItem> =
        withContext(Dispatchers.Default) {
            val pm = context.packageManager
            val cache = HashMap<String, Pair<List<Int>, List<Int>>>(selectedApps.size)
            selectedApps.map { app ->
                if (app.iconPixelGrid.size == 16) {
                    app
                } else {
                    val (palette, grid) = cache.getOrPut(app.packageName) {
                        val drawable = runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
                        val colors = AppIconPaletteExtractor.extractAccentColors(drawable)
                        val pixelGrid = AppIconPaletteExtractor.extractIconPixelGrid(drawable, gridSize = 4)
                        colors to pixelGrid
                    }
                    app.copy(accentColors = palette, iconPixelGrid = grid)
                }
            }
        }

    /**
     * 在无 Root 模式下尝试快速统计指定应用列表可读外部数据目录的大小（不可读时记为 `0L`）。
     *
     * @param apps 待统计的应用列表。
     * @return 以 `appKey` 为键、外部数据字节数为值的映射表。
     */
    suspend fun measureNonRootExternalDataSizes(apps: List<AppItem>): Map<String, Long> =
        withContext(Dispatchers.IO) {
            val sizes = HashMap<String, Long>(apps.size)
            for (app in apps) {
                val externalDir = File("/sdcard/Android/data/${app.packageName}/files")
                val bytes = if (externalDir.exists() && externalDir.isDirectory && externalDir.canRead()) {
                    computeDirectorySize(externalDir)
                } else {
                    0L
                }
                sizes[app.appKey] = bytes
            }
            sizes
        }

    /**
     * 递归累加目录内所有可读常规文件的 64 位字节总大小。
     *
     * @param dir 目标目录。
     * @return 目录总字节数。
     */
    private fun computeDirectorySize(dir: File): Long {
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    total += child.length().coerceAtLeast(0L)
                }
            }
        }
        return total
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
