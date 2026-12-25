package io.cratebackup.app.extended

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.core.content.ContextCompat
import io.cratebackup.app.data.AppIconPaletteExtractor
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.ExtendedVisualFrame
import io.cratebackup.app.domain.MediaKind
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * 扩展数据类型的视觉规格元数据，定义 2.5D 打包/解包动画舞台与队列卡片所需的配色板、默认 4×4 像素色阵与语义标签。
 *
 * @property type 对应的扩展数据类型枚举。
 * @property badgeLabel 动画舞台预览框内展示的简短中文类别徽标（如 `"照片"`、`"视频"`、`"联系人"`）。
 * @property primaryColor 主强调色（不透明 ARGB 整数）。
 * @property secondaryColor 次强调色（不透明 ARGB 整数）。
 * @property accentColors 包含 4 个不透明 ARGB 高亮色的配色板，用于驱动亚克力体素块与快车道纸箱。
 * @property defaultPixelGrid 专属 4×4（16 格行优先）不透明 ARGB 像素色阵，用于非媒体类型或缩略图关闭时的兜底展示。
 * @property isMedia 是否为支持实时采样模糊缩略图的相册媒体类型。
 * @property isVideo 是否为视频类型（用于在预览框与队列卡片右下角叠加播放角标）。
 */
data class ExtendedVisualSpec(
    val type: ExtendedDataType,
    val badgeLabel: String,
    val primaryColor: Int,
    val secondaryColor: Int,
    val accentColors: List<Int>,
    val defaultPixelGrid: List<Int>,
    val isMedia: Boolean,
    val isVideo: Boolean
)

/**
 * 扩展数据动画视觉提供器（纯内存零落盘实现）。
 *
 * 核心职责：
 * 1. 为全部 10 种 [ExtendedDataType] 提供专属视觉规格 [ExtendedVisualSpec]、配色板与 4×4 默认像素色阵；
 * 2. 在**打包阶段**从设备 MediaStore 按用户勾选文件夹实时采样最多 4~6 张代表照片或视频关键帧；
 * 3. 在**解包阶段**从已解压出的临时目录或文件列表实时采样最多 4~6 张代表照片或视频关键帧；
 * 4. 对所有采样画面在内存中执行「降采样 + 多遍可分离盒式隐私模糊 + 4×4 真实色阵提取」，
 *    确保人物面部与文字细节不可辨认但保留色彩轮廓氛围，全程**严禁写入任何磁盘缩略图文件**；
 * 5. 在权限不足、无匹配媒体、解码失败或设置开关关闭时，安全降级返回对应类型的默认 4×4 配色帧（`blurredBitmap = null`），
 *    不抛出未捕获异常，也不阻塞主线程。
 */
object ExtendedAnimationVisualProvider {

    /** 最终输出到动画舞台与队列卡片的模糊缩略图边长（像素，96×96 ARGB_8888 约 36 KiB）。 */
    const val THUMBNAIL_SIZE_PX: Int = 96

    /** 每次采样默认返回的最大帧数上限。 */
    const val DEFAULT_MAX_FRAMES: Int = 6

    /** 解码阶段目标边长（控制 `inSampleSize`，避免大图 OOM）。 */
    private const val DECODE_TARGET_PX: Int = 144

    /** 隐私模糊计算工作画布边长（48×48 上执行 2 遍半径 4 盒式模糊后双线性放大至 96×96，隐私保护强且耗时 <1ms）。 */
    private const val WORK_SIZE_PX: Int = 48

    /** 盒式模糊半径（像素，作用在 [WORK_SIZE_PX] 尺度上）。 */
    private const val BLUR_RADIUS_PX: Int = 4

    /** 盒式模糊迭代遍数（2 遍近似三角核，过渡柔和无块状伪影）。 */
    private const val BLUR_PASSES: Int = 2

    /** MediaStore 单次采样最多扫描的候选行上限，保证大相册下毫秒级返回。 */
    private const val MAX_MEDIA_STORE_SCAN_ROWS: Int = 240

    /** 解包目录递归扫描的最大文件数上限，防止极端大目录拖慢解包动画启动。 */
    private const val MAX_EXTRACTED_SCAN_FILES: Int = 480

    /** 像素网格边长（4×4 = 16 格）。 */
    private const val PIXEL_GRID_SIZE: Int = 4

    /**
     * 全部 [ExtendedDataType] 的静态视觉规格注册表（10 种类型全覆盖，含历史兼容项 `PHOTOS_VIDEOS`）。
     */
    @Suppress("DEPRECATION")
    private val VISUAL_SPECS: Map<ExtendedDataType, ExtendedVisualSpec> = mapOf(
        ExtendedDataType.CONTACTS to buildSpec(
            type = ExtendedDataType.CONTACTS,
            badgeLabel = "联系人",
            accentColors = listOf(0xFF38BDF8.toInt(), 0xFF0284C7.toInt(), 0xFF7DD3FC.toInt(), 0xFFF59E0B.toInt()),
            // 4×4 人物名片剪影：天空蓝底 + 暖琥珀头像徽章轮廓
            pattern = intArrayOf(
                0, 2, 2, 0,
                2, 3, 3, 2,
                1, 3, 3, 1,
                1, 0, 0, 1
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.SMS to buildSpec(
            type = ExtendedDataType.SMS,
            badgeLabel = "短信",
            accentColors = listOf(0xFF34D399.toInt(), 0xFF059669.toInt(), 0xFF6EE7B7.toInt(), 0xFFFDE68A.toInt()),
            // 4×4 对话气泡纹样：薄荷绿气泡与亮黄文本线条
            pattern = intArrayOf(
                1, 0, 0, 1,
                0, 3, 3, 2,
                0, 2, 3, 0,
                1, 2, 1, 1
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.CALL_LOGS to buildSpec(
            type = ExtendedDataType.CALL_LOGS,
            badgeLabel = "通话",
            accentColors = listOf(0xFF2DD4BF.toInt(), 0xFF0D9488.toInt(), 0xFF5EEAD4.toInt(), 0xFF38BDF8.toInt()),
            // 4×4 话筒斜向波纹：青碧色系与通话电波
            pattern = intArrayOf(
                1, 2, 3, 3,
                0, 2, 2, 3,
                0, 0, 2, 1,
                1, 0, 0, 1
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.WIFI_CONFIG to buildSpec(
            type = ExtendedDataType.WIFI_CONFIG,
            badgeLabel = "Wi-Fi",
            accentColors = listOf(0xFF6366F1.toInt(), 0xFF4338CA.toInt(), 0xFF818CF8.toInt(), 0xFF38BDF8.toInt()),
            // 4×4 扇形信号波纹：靛蓝底 + 亮青信号弧
            pattern = intArrayOf(
                3, 3, 3, 3,
                2, 0, 0, 2,
                1, 2, 2, 1,
                1, 3, 3, 1
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.LAUNCHER_LAYOUT to buildSpec(
            type = ExtendedDataType.LAUNCHER_LAYOUT,
            badgeLabel = "桌面",
            accentColors = listOf(0xFFA855F7.toInt(), 0xFF7E22CE.toInt(), 0xFFC084FC.toInt(), 0xFFF472B6.toInt()),
            // 4×4 桌面网格图标阵列：薰衣草紫与洋红棋盘格
            pattern = intArrayOf(
                0, 3, 0, 2,
                2, 1, 3, 1,
                3, 0, 2, 0,
                1, 2, 1, 3
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.NOTES to buildSpec(
            type = ExtendedDataType.NOTES,
            badgeLabel = "笔记",
            accentColors = listOf(0xFFF59E0B.toInt(), 0xFFD97706.toInt(), 0xFFFCD34D.toInt(), 0xFFFB923C.toInt()),
            // 4×4 便签纸页横线：暖琥珀与蜂蜜金
            pattern = intArrayOf(
                1, 1, 1, 3,
                2, 0, 0, 2,
                2, 3, 0, 2,
                0, 2, 2, 0
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.RECORDINGS to buildSpec(
            type = ExtendedDataType.RECORDINGS,
            badgeLabel = "录音",
            accentColors = listOf(0xFFF43F5E.toInt(), 0xFFE11D48.toInt(), 0xFFFB7185.toInt(), 0xFFFDA4AF.toInt()),
            // 4×4 声波柱状纹样：珊瑚红与绯红波形
            pattern = intArrayOf(
                1, 2, 0, 1,
                2, 3, 3, 2,
                0, 3, 3, 0,
                1, 0, 2, 1
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.FILES to buildSpec(
            type = ExtendedDataType.FILES,
            badgeLabel = "文件",
            accentColors = listOf(0xFFBA7433.toInt(), 0xFFE5B275.toInt(), 0xFFF4D39D.toInt(), 0xFF79542E.toInt()),
            pattern = intArrayOf(
                1, 1, 0, 0,
                2, 2, 2, 2,
                2, 1, 1, 2,
                3, 3, 3, 3
            ),
            isMedia = false,
            isVideo = false
        ),
        ExtendedDataType.PHOTOS to buildSpec(
            type = ExtendedDataType.PHOTOS,
            badgeLabel = "照片",
            accentColors = listOf(0xFFFF7A59.toInt(), 0xFF38BDF8.toInt(), 0xFFFBBF24.toInt(), 0xFF34D399.toInt()),
            // 4×4 风景明信片配色：晴空蓝、落日金、珊瑚橙与草地绿
            pattern = intArrayOf(
                1, 1, 2, 2,
                1, 2, 0, 0,
                0, 0, 3, 3,
                3, 3, 3, 0
            ),
            isMedia = true,
            isVideo = false
        ),
        ExtendedDataType.VIDEOS to buildSpec(
            type = ExtendedDataType.VIDEOS,
            badgeLabel = "视频",
            accentColors = listOf(0xFFEC4899.toInt(), 0xFF8B5CF6.toInt(), 0xFF38BDF8.toInt(), 0xFFF59E0B.toInt()),
            // 4×4 胶片放映机配色：品红、幻紫与胶片青金
            pattern = intArrayOf(
                1, 0, 0, 1,
                1, 2, 3, 1,
                0, 2, 3, 2,
                1, 0, 2, 1
            ),
            isMedia = true,
            isVideo = true
        ),
        ExtendedDataType.PHOTOS_VIDEOS to buildSpec(
            type = ExtendedDataType.PHOTOS_VIDEOS,
            badgeLabel = "相册",
            accentColors = listOf(0xFFFF7A59.toInt(), 0xFF8B5CF6.toInt(), 0xFF38BDF8.toInt(), 0xFFF59E0B.toInt()),
            // 4×4 历史兼容相册混排配色
            pattern = intArrayOf(
                2, 2, 3, 1,
                2, 0, 0, 1,
                0, 3, 1, 1,
                0, 0, 2, 3
            ),
            isMedia = true,
            isVideo = false
        )
    )

    /**
     * 获取指定扩展数据类型的专属视觉规格元数据。
     *
     * @param type 目标扩展数据类型。
     * @return 对应的 [ExtendedVisualSpec]（保证永不为空）。
     */
    fun visualSpec(type: ExtendedDataType): ExtendedVisualSpec =
        VISUAL_SPECS[type] ?: VISUAL_SPECS.getValue(ExtendedDataType.PHOTOS)

    /**
     * 获取指定扩展数据类型的专属 4×4（16 格行优先）不透明 ARGB 默认像素色阵。
     *
     * @param type 目标扩展数据类型。
     * @return 长度为 16 的不透明 ARGB 颜色列表。
     */
    fun defaultPixelGrid(type: ExtendedDataType): List<Int> = visualSpec(type).defaultPixelGrid

    /**
     * 获取指定扩展数据类型的专属高亮配色板（4 个不透明 ARGB 颜色）。
     *
     * @param type 目标扩展数据类型。
     * @return 长度为 4 的不透明 ARGB 颜色列表。
     */
    fun defaultAccentColors(type: ExtendedDataType): List<Int> = visualSpec(type).accentColors

    /**
     * 生成指定扩展数据类型的标准舞台任务唯一键，与 ViewModel 及编排队列保持严格一致。
     *
     * 格式为 `"0:ext.<lowercase_name>"`，例如 `"0:ext.photos"`、`"0:ext.contacts"`。
     *
     * @param type 目标扩展数据类型。
     * @return 规范化后的舞台唯一键字符串。
     */
    fun extendedStageKey(type: ExtendedDataType): String =
        "0:ext.${type.name.lowercase(Locale.ROOT)}"

    /**
     * 构造指定扩展数据类型的默认降级视觉帧列表（仅 1 帧，无模糊位图，携带专属 4×4 色阵）。
     *
     * @param type 目标扩展数据类型。
     * @return 包含 1 个默认 [ExtendedVisualFrame] 的不可变列表。
     */
    fun defaultFallbackFrames(type: ExtendedDataType): List<ExtendedVisualFrame> {
        val spec = visualSpec(type)
        return listOf(
            ExtendedVisualFrame(
                pixelGrid = spec.defaultPixelGrid,
                blurredBitmap = null,
                isVideo = spec.isVideo,
                sourceLabel = spec.badgeLabel
            )
        )
    }

    /**
     * 打包阶段：从设备 MediaStore 实时采样指定扩展类型的隐私模糊缩略图帧（零落盘，全内存操作）。
     *
     * 行为与降级契约：
     * - 仅在 [showThumbnails] 为 `true` 且 [type] 为相册媒体类型（`PHOTOS` / `VIDEOS` / `PHOTOS_VIDEOS`）时访问 MediaStore；
     * - 支持按用户勾选的文件夹白名单 [selectedFolders] 与排除集 [excludedFolders] 过滤，与备份引擎口径一致；
     * - 权限不足、无匹配媒体、或单个文件解码异常时，安全跳过并最终降级返回 [defaultFallbackFrames]，绝不抛出未捕获异常；
     * - 协程取消时会立即响应 [CancellationException] 停止后续解码，不浪费 I/O。
     *
     * @param context 应用上下文，用于检查权限与访问 [android.content.ContentResolver]。
     * @param type 目标扩展数据类型。
     * @param showThumbnails 是否开启「动画显示模糊照片缩略图」设置开关。
     * @param selectedFolders 可选的已勾选文件夹相对路径白名单；为 `null` 时回退到 [excludedFolders] 排除模式。
     * @param excludedFolders 用户主动取消勾选的文件夹相对路径集合。
     * @param maxFrames 最多采样的代表帧数（默认 6，自动钳位至 `1..6`）。
     * @return 至少包含 1 帧的 [ExtendedVisualFrame] 列表。
     */
    @Suppress("DEPRECATION")
    suspend fun sampleMediaStoreFrames(
        context: Context,
        type: ExtendedDataType,
        showThumbnails: Boolean,
        selectedFolders: Set<String>? = null,
        excludedFolders: Set<String> = emptySet(),
        maxFrames: Int = DEFAULT_MAX_FRAMES
    ): List<ExtendedVisualFrame> {
        if (!showThumbnails || !type.isMediaType) {
            return defaultFallbackFrames(type)
        }
        val safeMax = maxFrames.coerceIn(1, DEFAULT_MAX_FRAMES)
        return withContext(Dispatchers.IO) {
            try {
                val appContext = context.applicationContext
                val sampled = when (type) {
                    ExtendedDataType.PHOTOS -> sampleSingleMediaKindFromStore(
                        context = appContext,
                        kind = MediaKind.PHOTOS,
                        selectedFolders = selectedFolders,
                        excludedFolders = excludedFolders,
                        maxFrames = safeMax
                    )

                    ExtendedDataType.VIDEOS -> sampleSingleMediaKindFromStore(
                        context = appContext,
                        kind = MediaKind.VIDEOS,
                        selectedFolders = selectedFolders,
                        excludedFolders = excludedFolders,
                        maxFrames = safeMax
                    )

                    ExtendedDataType.PHOTOS_VIDEOS -> {
                        val photoBudget = (safeMax + 1) / 2
                        val videoBudget = (safeMax - photoBudget).coerceAtLeast(1)
                        val photos = sampleSingleMediaKindFromStore(
                            context = appContext,
                            kind = MediaKind.PHOTOS,
                            selectedFolders = selectedFolders,
                            excludedFolders = excludedFolders,
                            maxFrames = photoBudget
                        )
                        val videos = sampleSingleMediaKindFromStore(
                            context = appContext,
                            kind = MediaKind.VIDEOS,
                            selectedFolders = selectedFolders,
                            excludedFolders = excludedFolders,
                            maxFrames = videoBudget
                        )
                        interleaveLists(photos, videos, safeMax)
                    }

                    else -> emptyList()
                }
                sampled.ifEmpty { defaultFallbackFrames(type) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                defaultFallbackFrames(type)
            }
        }
    }

    /**
     * 解包阶段：扫描已解压出的临时目录，实时采样照片/视频隐私模糊缩略图帧（零落盘，全内存操作）。
     *
     * 当 [showThumbnails] 为 `false`、非媒体类型、目录不存在或未找到可读媒体文件时，
     * 安全降级返回 [defaultFallbackFrames]，不抛出未捕获异常。
     *
     * @param extractedDir 已解压出的归档临时目录。
     * @param type 归档对应的扩展数据类型。
     * @param showThumbnails 是否开启「动画显示模糊照片缩略图」设置开关。
     * @param maxFrames 最多采样的代表帧数（默认 6，自动钳位至 `1..6`）。
     * @return 至少包含 1 帧的 [ExtendedVisualFrame] 列表。
     */
    suspend fun sampleExtractedDirectoryFrames(
        extractedDir: File,
        type: ExtendedDataType,
        showThumbnails: Boolean,
        maxFrames: Int = DEFAULT_MAX_FRAMES
    ): List<ExtendedVisualFrame> {
        if (!showThumbnails || !type.isMediaType) {
            return defaultFallbackFrames(type)
        }
        return withContext(Dispatchers.IO) {
            try {
                if (!extractedDir.exists() || !extractedDir.isDirectory) {
                    return@withContext defaultFallbackFrames(type)
                }
                val candidates = collectCandidateMediaFiles(
                    rootDir = extractedDir,
                    type = type,
                    maxScanFiles = MAX_EXTRACTED_SCAN_FILES
                )
                if (candidates.isEmpty()) {
                    return@withContext defaultFallbackFrames(type)
                }
                sampleExtractedFilesInternal(
                    files = candidates,
                    type = type,
                    maxFrames = maxFrames.coerceIn(1, DEFAULT_MAX_FRAMES)
                ).ifEmpty { defaultFallbackFrames(type) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                defaultFallbackFrames(type)
            }
        }
    }

    /**
     * 解包阶段：从给定的已解压媒体文件列表实时采样隐私模糊缩略图帧（零落盘，全内存操作）。
     *
     * @param files 已解压的候选文件列表。
     * @param type 归档对应的扩展数据类型。
     * @param showThumbnails 是否开启「动画显示模糊照片缩略图」设置开关。
     * @param maxFrames 最多采样的代表帧数（默认 6，自动钳位至 `1..6`）。
     * @return 至少包含 1 帧的 [ExtendedVisualFrame] 列表。
     */
    suspend fun sampleExtractedFilesFrames(
        files: List<File>,
        type: ExtendedDataType,
        showThumbnails: Boolean,
        maxFrames: Int = DEFAULT_MAX_FRAMES
    ): List<ExtendedVisualFrame> {
        if (!showThumbnails || !type.isMediaType || files.isEmpty()) {
            return defaultFallbackFrames(type)
        }
        return withContext(Dispatchers.IO) {
            try {
                val matched = files.filter { file ->
                    file.isFile && file.length() > 0L && matchesExtendedMediaFile(file.name, type)
                }
                if (matched.isEmpty()) {
                    return@withContext defaultFallbackFrames(type)
                }
                sampleExtractedFilesInternal(
                    files = matched,
                    type = type,
                    maxFrames = maxFrames.coerceIn(1, DEFAULT_MAX_FRAMES)
                ).ifEmpty { defaultFallbackFrames(type) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                defaultFallbackFrames(type)
            }
        }
    }

    /**
     * 安全回收一组视觉帧持有的内存 [Bitmap] 引用。
     *
     * 注意：仅应在 UI 舞台已停止引用这些帧（例如任务结束离开舞台或切换批次）后调用，
     * 避免正在绘制的 Compose Canvas 读取到已回收位图；若仅在 ViewModel 中清空状态映射，
     * 96×96 微缩位图亦可由 GC 自动安全回收。
     *
     * @param frames 待回收的视觉帧集合。
     */
    fun recycleFrames(frames: Collection<ExtendedVisualFrame>) {
        for (frame in frames) {
            val bmp = frame.blurredBitmap ?: continue
            runCatching {
                if (!bmp.isRecycled) {
                    bmp.recycle()
                }
            }
        }
    }

    /**
     * 批量安全回收视觉帧映射表中全部帧持有的内存 [Bitmap]。
     *
     * @param frameMap 键为任务/归档标识、值为视觉帧列表的映射表。
     */
    fun recycleFrameMap(frameMap: Map<String, List<ExtendedVisualFrame>>) {
        for (frames in frameMap.values) {
            recycleFrames(frames)
        }
    }

    /**
     * 从单类 MediaStore 集合（照片或视频）中按文件夹过滤并均匀采样隐私模糊帧。
     *
     * @param context 应用上下文。
     * @param kind 目标媒体分类（照片或视频）。
     * @param selectedFolders 可选的文件夹相对路径白名单。
     * @param excludedFolders 取消勾选的文件夹相对路径集合。
     * @param maxFrames 本次采样帧数上限。
     * @return 成功解码并模糊处理的帧列表（可能为空）。
     */
    private suspend fun sampleSingleMediaKindFromStore(
        context: Context,
        kind: MediaKind,
        selectedFolders: Set<String>?,
        excludedFolders: Set<String>,
        maxFrames: Int
    ): List<ExtendedVisualFrame> {
        if (!hasMediaReadPermission(context, kind)) return emptyList()

        val collection = when (kind) {
            MediaKind.PHOTOS -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            MediaKind.VIDEOS -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME
        )
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
        val candidateUris = ArrayList<Uri>(64)

        context.contentResolver.query(
            collection,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
            val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            val relPathIdx = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val bucketNameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            if (idIdx < 0) return emptyList()

            var scannedRows = 0
            while (cursor.moveToNext() && scannedRows < MAX_MEDIA_STORE_SCAN_ROWS) {
                scannedRows++
                val sizeBytes = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 1L
                if (sizeBytes <= 0L) continue

                val rawRelPath = if (relPathIdx >= 0 && !cursor.isNull(relPathIdx)) {
                    cursor.getString(relPathIdx)
                } else {
                    null
                }
                val bucketName = if (bucketNameIdx >= 0 && !cursor.isNull(bucketNameIdx)) {
                    cursor.getString(bucketNameIdx)
                } else {
                    null
                }
                val folderKey = ExtendedFileOperations.normalizeRelativeFolderPath(rawRelPath)
                    .ifEmpty { ExtendedFileOperations.normalizeRelativeFolderPath(bucketName) }

                // 复用统一文件夹白名单/排除集匹配规则，确保预览缩略图严格来自用户勾选的文件夹
                if (!ExtendedFileOperations.matchesSelectedFolders(folderKey, selectedFolders, excludedFolders)) {
                    continue
                }
                val id = cursor.getLong(idIdx)
                candidateUris.add(ContentUris.withAppendedId(collection, id))
            }
        }

        if (candidateUris.isEmpty()) return emptyList()

        val chosenIndices = pickSpreadIndices(candidateUris.size, maxFrames)
        val frames = ArrayList<ExtendedVisualFrame>(chosenIndices.size)
        val isVideo = kind == MediaKind.VIDEOS
        val label = if (isVideo) "视频" else "照片"

        for (index in chosenIndices) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val uri = candidateUris[index]
            val rawBitmap = if (isVideo) {
                decodeVideoFrameFromUri(context, uri)
            } else {
                decodePhotoBitmapFromUri(context, uri)
            }
            if (rawBitmap != null) {
                val frame = buildPrivacyBlurredFrame(rawBitmap, isVideo = isVideo, sourceLabel = label)
                if (frame != null) {
                    frames.add(frame)
                }
            }
        }
        return frames
    }

    /**
     * 对已筛选出的本地媒体文件列表均匀挑帧并生成隐私模糊缩略图帧。
     *
     * @param files 已过滤的媒体文件列表。
     * @param type 目标扩展数据类型。
     * @param maxFrames 最大采样帧数。
     * @return 成功生成的视觉帧列表。
     */
    private suspend fun sampleExtractedFilesInternal(
        files: List<File>,
        type: ExtendedDataType,
        maxFrames: Int
    ): List<ExtendedVisualFrame> {
        val chosenIndices = pickSpreadIndices(files.size, maxFrames)
        val frames = ArrayList<ExtendedVisualFrame>(chosenIndices.size)
        for (index in chosenIndices) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val file = files[index]
            val isVideo = ExtendedFileOperations.isVideoFileName(file.name)
            val label = if (isVideo) "视频" else "照片"
            val rawBitmap = if (isVideo) {
                decodeVideoFrameFromFile(file)
            } else {
                decodePhotoBitmapFromFile(file)
            }
            if (rawBitmap != null) {
                val frame = buildPrivacyBlurredFrame(rawBitmap, isVideo = isVideo, sourceLabel = label)
                if (frame != null) {
                    frames.add(frame)
                }
            }
        }
        return frames
    }

    /**
     * 在内存中将任意原始 [Bitmap] 转换为「隐私模糊缩略图（96×96）+ 真实 4×4 像素色阵」视觉帧。
     *
     * 所有中间过渡位图与传入的 [sourceBitmap] 均会在本方法内通过 `finally` 及时回收，避免内存泄漏。
     *
     * @param sourceBitmap 原始解码位图（本方法负责在其消费完毕后回收）。
     * @param isVideo 是否为视频关键帧。
     * @param sourceLabel 语义短标签（如 `"照片"` / `"视频"`）。
     * @return 构建成功的 [ExtendedVisualFrame]；若位图无效或转换失败则返回 `null`。
     */
    private fun buildPrivacyBlurredFrame(
        sourceBitmap: Bitmap,
        isVideo: Boolean,
        sourceLabel: String
    ): ExtendedVisualFrame? {
        var workBitmap: Bitmap? = null
        var blurredSmallBitmap: Bitmap? = null
        return try {
            if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) {
                return null
            }
            // 1. 统一缩放至 48×48 方形工作画布，便于快速提取 4×4 色阵与执行可分离盒式隐私模糊
            val scaledWork = Bitmap.createScaledBitmap(sourceBitmap, WORK_SIZE_PX, WORK_SIZE_PX, true)
            workBitmap = scaledWork

            val workPixels = IntArray(WORK_SIZE_PX * WORK_SIZE_PX)
            scaledWork.getPixels(workPixels, 0, WORK_SIZE_PX, 0, 0, WORK_SIZE_PX, WORK_SIZE_PX)

            // 2. 提取真实 4×4 像素色阵（内部经 AppIconPaletteExtractor.normalizePixelGrid 归一化为不透明 ARGB）
            val pixelGrid = extractPixelGridFromPixels(
                pixels = workPixels,
                width = WORK_SIZE_PX,
                height = WORK_SIZE_PX,
                gridSize = PIXEL_GRID_SIZE
            )

            // 3. 执行 2 遍半径 4 的可分离盒式隐私模糊，消除人脸与文字可辨识细节
            val blurredPixels = boxBlurPixels(
                pixels = workPixels,
                width = WORK_SIZE_PX,
                height = WORK_SIZE_PX,
                radius = BLUR_RADIUS_PX,
                passes = BLUR_PASSES
            )
            val smallBlurred = Bitmap.createBitmap(WORK_SIZE_PX, WORK_SIZE_PX, Bitmap.Config.ARGB_8888)
            blurredSmallBitmap = smallBlurred
            smallBlurred.setPixels(blurredPixels, 0, WORK_SIZE_PX, 0, 0, WORK_SIZE_PX, WORK_SIZE_PX)

            // 4. 双线性放大至 96×96，获得柔和磨砂玻璃质感且仅占约 36 KiB 内存
            val finalThumb = Bitmap.createScaledBitmap(smallBlurred, THUMBNAIL_SIZE_PX, THUMBNAIL_SIZE_PX, true)

            ExtendedVisualFrame(
                pixelGrid = pixelGrid,
                blurredBitmap = finalThumb,
                isVideo = isVideo,
                sourceLabel = sourceLabel
            )
        } catch (_: Throwable) {
            null
        } finally {
            if (blurredSmallBitmap != null && !blurredSmallBitmap.isRecycled) {
                blurredSmallBitmap.recycle()
            }
            if (workBitmap != null && workBitmap !== sourceBitmap && !workBitmap.isRecycled) {
                workBitmap.recycle()
            }
            if (!sourceBitmap.isRecycled) {
                sourceBitmap.recycle()
            }
        }
    }

    /**
     * 通过 [android.content.ContentResolver] 流式按降采样比例解码照片 URI（不落盘、防 OOM）。
     *
     * @param context 应用上下文。
     * @param uri MediaStore 照片内容 URI。
     * @return 解码后的低分辨率 [Bitmap]；失败返回 `null`。
     */
    private fun decodePhotoBitmapFromUri(context: Context, uri: Uri): Bitmap? {
        return runCatching {
            val resolver = context.contentResolver
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            } ?: return null

            val sampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, DECODE_TARGET_PX)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        }.getOrNull()
    }

    /**
     * 从本地照片文件按降采样比例安全解码位图（不落盘、防 OOM）。
     *
     * @param file 本地照片文件。
     * @return 解码后的低分辨率 [Bitmap]；失败返回 `null`。
     */
    private fun decodePhotoBitmapFromFile(file: File): Bitmap? {
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            val sampleSize = calculateInSampleSize(boundsOpts.outWidth, boundsOpts.outHeight, DECODE_TARGET_PX)
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        }.getOrNull()
    }

    /**
     * 从 MediaStore 视频 URI 抽取低分辨率关键帧位图（优先 [MediaMetadataRetriever]，失败时降级系统 `loadThumbnail`）。
     *
     * @param context 应用上下文。
     * @param uri MediaStore 视频内容 URI。
     * @return 抽取到的视频关键帧 [Bitmap]；失败返回 `null`。
     */
    private fun decodeVideoFrameFromUri(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        val fromRetriever = try {
            retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    -1L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    DECODE_TARGET_PX,
                    DECODE_TARGET_PX
                )
            } else {
                retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        if (fromRetriever != null) return fromRetriever

        // 兜底：API 29+ 尝试通过 ContentResolver.loadThumbnail 直接向系统媒体库请求内存缩略图
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return runCatching {
                context.contentResolver.loadThumbnail(uri, Size(DECODE_TARGET_PX, DECODE_TARGET_PX), null)
            }.getOrNull()
        }
        return null
    }

    /**
     * 从本地视频文件抽取低分辨率关键帧位图（优先 [MediaMetadataRetriever]，失败时降级 [ThumbnailUtils]）。
     *
     * @param file 本地视频文件。
     * @return 抽取到的视频关键帧 [Bitmap]；失败返回 `null`。
     */
    @Suppress("DEPRECATION")
    private fun decodeVideoFrameFromFile(file: File): Bitmap? {
        val retriever = MediaMetadataRetriever()
        val fromRetriever = try {
            retriever.setDataSource(file.absolutePath)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    -1L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    DECODE_TARGET_PX,
                    DECODE_TARGET_PX
                )
            } else {
                retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
        if (fromRetriever != null) return fromRetriever

        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ThumbnailUtils.createVideoThumbnail(file, Size(DECODE_TARGET_PX, DECODE_TARGET_PX), null)
            } else {
                ThumbnailUtils.createVideoThumbnail(file.absolutePath, MediaStore.Video.Thumbnails.MINI_KIND)
            }
        }.getOrNull()
    }

    /**
     * 检查当前进程是否具备读取指定媒体分类（照片或视频）的 MediaStore 运行时权限。
     *
     * 兼容 Android 14+ 部分照片授权（`READ_MEDIA_VISUAL_USER_SELECTED`）、Android 13 细粒度权限与旧版存储权限。
     *
     * @param context 应用上下文。
     * @param kind 目标媒体分类。
     * @return 具备读取权限返回 `true`。
     */
    private fun hasMediaReadPermission(context: Context, kind: MediaKind): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val specificPermission = when (kind) {
                MediaKind.PHOTOS -> Manifest.permission.READ_MEDIA_IMAGES
                MediaKind.VIDEOS -> Manifest.permission.READ_MEDIA_VIDEO
            }
            val fullGranted = ContextCompat.checkSelfPermission(context, specificPermission) ==
                PackageManager.PERMISSION_GRANTED
            val partialGranted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED
            fullGranted || partialGranted
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * 在给定已解压目录下广度/深度受限地收集符合 [type] 的候选媒体文件（纯文件系统遍历，可直接 JVM 单测）。
     *
     * @param rootDir 已解压的根目录。
     * @param type 扩展数据类型（`PHOTOS` / `VIDEOS` / `PHOTOS_VIDEOS`）。
     * @param maxScanFiles 最多检查的文件数量上限，防止大目录耗时过长。
     * @return 匹配的媒体文件列表（按路径排序以保证结果确定性）。
     */
    internal fun collectCandidateMediaFiles(
        rootDir: File,
        type: ExtendedDataType,
        maxScanFiles: Int = MAX_EXTRACTED_SCAN_FILES
    ): List<File> {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val matched = ArrayList<File>(32)
        val stack = ArrayDeque<File>()
        stack.addLast(rootDir)
        var inspectedFiles = 0

        while (stack.isNotEmpty() && inspectedFiles < maxScanFiles) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            // 排序保证扫描顺序确定性，便于测试与复现
            children.sortBy { it.name }
            for (child in children) {
                if (inspectedFiles >= maxScanFiles) break
                if (child.isDirectory) {
                    if (!child.name.startsWith(".")) {
                        stack.addLast(child)
                    }
                } else if (child.isFile) {
                    inspectedFiles++
                    if (child.length() > 0L && matchesExtendedMediaFile(child.name, type)) {
                        matched.add(child)
                    }
                }
            }
        }
        return matched
    }

    /**
     * 判断单个文件名是否匹配目标扩展媒体类型。
     *
     * @param fileName 文件名。
     * @param type 目标扩展数据类型。
     * @return 匹配返回 `true`。
     */
    @Suppress("DEPRECATION")
    internal fun matchesExtendedMediaFile(fileName: String, type: ExtendedDataType): Boolean = when (type) {
        ExtendedDataType.PHOTOS -> ExtendedFileOperations.isPhotoFileName(fileName)
        ExtendedDataType.VIDEOS -> ExtendedFileOperations.isVideoFileName(fileName)
        ExtendedDataType.PHOTOS_VIDEOS ->
            ExtendedFileOperations.isPhotoFileName(fileName) || ExtendedFileOperations.isVideoFileName(fileName)
        else -> false
    }

    /**
     * 从总数 [totalCount] 中均匀分散挑选最多 [maxCount] 个无重复下标，避免连拍照片全部雷同。
     *
     * @param totalCount 候选集合总条目数。
     * @param maxCount 目标挑选数量上限。
     * @return 严格递增的合法下标列表。
     */
    internal fun pickSpreadIndices(totalCount: Int, maxCount: Int): List<Int> {
        if (totalCount <= 0 || maxCount <= 0) return emptyList()
        if (totalCount <= maxCount) return (0 until totalCount).toList()
        if (maxCount == 1) return listOf(0)

        val result = ArrayList<Int>(maxCount)
        val step = (totalCount - 1).toDouble() / (maxCount - 1).toDouble()
        for (i in 0 until maxCount) {
            val idx = (i * step).toInt().coerceIn(0, totalCount - 1)
            if (result.isEmpty() || result.last() != idx) {
                result.add(idx)
            }
        }
        return result
    }

    /**
     * 计算 `BitmapFactory.Options.inSampleSize`（2 的幂次），使解码后的位图接近 [reqSize] 且不触发大图 OOM。
     *
     * @param srcWidth 原图宽度（像素）。
     * @param srcHeight 原图高度（像素）。
     * @param reqSize 目标边长（像素）。
     * @return 2 的幂次降采样倍率（最小为 `1`）。
     */
    internal fun calculateInSampleSize(srcWidth: Int, srcHeight: Int, reqSize: Int): Int {
        if (srcWidth <= 0 || srcHeight <= 0 || reqSize <= 0) return 1
        var sampleSize = 1
        val halfWidth = srcWidth / 2
        val halfHeight = srcHeight / 2
        while ((halfWidth / sampleSize) >= reqSize && (halfHeight / sampleSize) >= reqSize) {
            sampleSize *= 2
        }
        return sampleSize.coerceAtLeast(1)
    }

    /**
     * 纯 Kotlin 可分离多遍盒式隐私模糊算法（不依赖 Android 图形上下文，支持 JVM 单元测试直接验证）。
     *
     * 采用水平滑动窗口 + 垂直滑动窗口两步分离实现，时间复杂度为 O(W × H × passes)，
     * 与模糊半径无关；输出像素强制保持不透明（`Alpha = 0xFF`）。
     *
     * @param pixels 原始行优先 ARGB 像素数组（长度须至少为 `width * height`）。
     * @param width 图像宽度（像素）。
     * @param height 图像高度（像素）。
     * @param radius 模糊半径（像素，默认为 [BLUR_RADIUS_PX]）。
     * @param passes 迭代遍数（默认为 [BLUR_PASSES]）。
     * @return 模糊后的新不透明 ARGB 像素数组；若输入维度非法则安全返回原数组副本。
     */
    internal fun boxBlurPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int = BLUR_RADIUS_PX,
        passes: Int = BLUR_PASSES
    ): IntArray {
        val total = width * height
        if (width <= 0 || height <= 0 || pixels.size < total) {
            return pixels.copyOf()
        }
        val safeRadius = radius.coerceIn(0, maxOf(width, height))
        val safePasses = passes.coerceIn(1, 4)
        if (safeRadius == 0) {
            return IntArray(total) { idx -> (0xFF shl 24) or (pixels[idx] and 0x00FFFFFF) }
        }

        var src = IntArray(total) { idx -> (0xFF shl 24) or (pixels[idx] and 0x00FFFFFF) }
        var tmp = IntArray(total)
        val windowSize = safeRadius * 2 + 1

        repeat(safePasses) {
            // 1. 水平方向滑动窗口平均
            for (y in 0 until height) {
                val rowOffset = y * width
                var sumR = 0
                var sumG = 0
                var sumB = 0

                for (k in -safeRadius..safeRadius) {
                    val sampleX = k.coerceIn(0, width - 1)
                    val c = src[rowOffset + sampleX]
                    sumR += (c ushr 16) and 0xFF
                    sumG += (c ushr 8) and 0xFF
                    sumB += c and 0xFF
                }

                for (x in 0 until width) {
                    tmp[rowOffset + x] = (0xFF shl 24) or
                        ((sumR / windowSize) shl 16) or
                        ((sumG / windowSize) shl 8) or
                        (sumB / windowSize)

                    val removeX = (x - safeRadius).coerceIn(0, width - 1)
                    val addX = (x + safeRadius + 1).coerceIn(0, width - 1)
                    val cOut = src[rowOffset + removeX]
                    val cIn = src[rowOffset + addX]
                    sumR += ((cIn ushr 16) and 0xFF) - ((cOut ushr 16) and 0xFF)
                    sumG += ((cIn ushr 8) and 0xFF) - ((cOut ushr 8) and 0xFF)
                    sumB += (cIn and 0xFF) - (cOut and 0xFF)
                }
            }

            // 2. 垂直方向滑动窗口平均
            for (x in 0 until width) {
                var sumR = 0
                var sumG = 0
                var sumB = 0

                for (k in -safeRadius..safeRadius) {
                    val sampleY = k.coerceIn(0, height - 1)
                    val c = tmp[sampleY * width + x]
                    sumR += (c ushr 16) and 0xFF
                    sumG += (c ushr 8) and 0xFF
                    sumB += c and 0xFF
                }

                for (y in 0 until height) {
                    src[y * width + x] = (0xFF shl 24) or
                        ((sumR / windowSize) shl 16) or
                        ((sumG / windowSize) shl 8) or
                        (sumB / windowSize)

                    val removeY = (y - safeRadius).coerceIn(0, height - 1)
                    val addY = (y + safeRadius + 1).coerceIn(0, height - 1)
                    val cOut = tmp[removeY * width + x]
                    val cIn = tmp[addY * width + x]
                    sumR += ((cIn ushr 16) and 0xFF) - ((cOut ushr 16) and 0xFF)
                    sumG += ((cIn ushr 8) and 0xFF) - ((cOut ushr 8) and 0xFF)
                    sumB += (cIn and 0xFF) - (cOut and 0xFF)
                }
            }
        }
        return src
    }

    /**
     * 将任意尺寸的行优先 ARGB 像素数组按区域平均聚合为 `gridSize × gridSize`（默认 4×4 = 16 格）色阵，
     * 并经由 [AppIconPaletteExtractor.normalizePixelGrid] 归一化为不透明鲜明 ARGB 颜色列表。
     *
     * 该纯函数不依赖 Android [Bitmap]，可直接用于 JVM 单元测试。
     *
     * @param pixels 原始 ARGB 像素数组。
     * @param width 图像宽度。
     * @param height 图像高度。
     * @param gridSize 网格边长，默认 `4`。
     * @return 长度为 `gridSize * gridSize` 的不透明 ARGB 颜色列表。
     */
    internal fun extractPixelGridFromPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        gridSize: Int = PIXEL_GRID_SIZE
    ): List<Int> {
        val safeGrid = gridSize.coerceIn(2, 8)
        if (width <= 0 || height <= 0 || pixels.size < width * height) {
            return AppIconPaletteExtractor.normalizePixelGrid(IntArray(0), safeGrid)
        }

        val rawGrid = IntArray(safeGrid * safeGrid)
        for (gy in 0 until safeGrid) {
            val yStart = (gy * height) / safeGrid
            val yEnd = (((gy + 1) * height) / safeGrid).coerceAtLeast(yStart + 1).coerceAtMost(height)
            for (gx in 0 until safeGrid) {
                val xStart = (gx * width) / safeGrid
                val xEnd = (((gx + 1) * width) / safeGrid).coerceAtLeast(xStart + 1).coerceAtMost(width)
                var sumA = 0L
                var sumR = 0L
                var sumG = 0L
                var sumB = 0L
                var count = 0L
                for (y in yStart until yEnd) {
                    val rowOffset = y * width
                    for (x in xStart until xEnd) {
                        val c = pixels[rowOffset + x]
                        sumA += (c ushr 24) and 0xFF
                        sumR += (c ushr 16) and 0xFF
                        sumG += (c ushr 8) and 0xFF
                        sumB += c and 0xFF
                        count++
                    }
                }
                if (count > 0L) {
                    val a = (sumA / count).toInt().coerceIn(0, 255)
                    val r = (sumR / count).toInt().coerceIn(0, 255)
                    val g = (sumG / count).toInt().coerceIn(0, 255)
                    val b = (sumB / count).toInt().coerceIn(0, 255)
                    rawGrid[gy * safeGrid + gx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return AppIconPaletteExtractor.normalizePixelGrid(rawGrid, safeGrid)
    }

    /**
     * 交错合并两个帧列表并截断至 [limit]，用于历史 `PHOTOS_VIDEOS` 合并项同时展示照片与视频缩略图。
     *
     * @param first 第一组帧列表。
     * @param second 第二组帧列表。
     * @param limit 最大输出帧数。
     * @return 交错合并后的帧列表。
     */
    internal fun <T> interleaveLists(first: List<T>, second: List<T>, limit: Int): List<T> {
        if (limit <= 0) return emptyList()
        val out = ArrayList<T>(minOf(first.size + second.size, limit))
        var i = 0
        var j = 0
        while (out.size < limit && (i < first.size || j < second.size)) {
            if (i < first.size) out.add(first[i++])
            if (out.size < limit && j < second.size) out.add(second[j++])
        }
        return out
    }

    /**
     * 辅助构造函数：按 4 色板与 16 格索引图案生成完整的 [ExtendedVisualSpec]。
     *
     * @param type 扩展数据类型。
     * @param badgeLabel 中文类别徽标。
     * @param accentColors 4 色强调色板（不透明 ARGB）。
     * @param pattern 长度为 16 的色板下标数组（取值 `0..3`）。
     * @param isMedia 是否为可采样媒体类型。
     * @param isVideo 是否为视频类型。
     * @return 构建完成的 [ExtendedVisualSpec]。
     */
    private fun buildSpec(
        type: ExtendedDataType,
        badgeLabel: String,
        accentColors: List<Int>,
        pattern: IntArray,
        isMedia: Boolean,
        isVideo: Boolean
    ): ExtendedVisualSpec {
        val grid = List(PIXEL_GRID_SIZE * PIXEL_GRID_SIZE) { idx ->
            val paletteIdx = pattern.getOrElse(idx) { idx % accentColors.size }
                .coerceIn(0, accentColors.lastIndex)
            (0xFF shl 24) or (accentColors[paletteIdx] and 0x00FFFFFF)
        }
        return ExtendedVisualSpec(
            type = type,
            badgeLabel = badgeLabel,
            primaryColor = accentColors[0],
            secondaryColor = accentColors.getOrElse(1) { accentColors[0] },
            accentColors = accentColors,
            defaultPixelGrid = grid,
            isMedia = isMedia,
            isVideo = isVideo
        )
    }
}
