package io.cratebackup.app.ui.animation

import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.cratebackup.app.domain.VerifyIssue
import io.cratebackup.app.domain.WorkshopConfig
import io.cratebackup.app.domain.WorkshopMode
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.sin

/** 认证失败锁环复用描边对象，避免校验失败工位逐帧分配 Stroke。 */
private val AUTH_LOCK_STROKE = Stroke(width = 4f)

/**
 * 工位用实际任务标识占位，退场仅保留一次短暂的终态，不排队重播已结束的任务。
 *
 * @property key 应用实例键或归档标识。
 * @property start 入场的单调时钟毫秒值。
 * @property exit 开始退场的时间，零表示仍在处理。
 * @property until 释放工位的截止时间，与后台操作的生命周期无关。
 */
private data class Station(val key: String, val start: Long, val exit: Long = 0L, val until: Long = 0L)

/**
 * 在主线程按任务标识更新工位。只给正在运行的任务分配空位，避免取消时把未运行项目画成成功。
 *
 * @param active 真实活跃标识，顺序变化不会移动已有纸箱。
 * @param terminal 后台已给出明确结果的标识判断函数，不做 I/O。
 * @param ended 已结束批次不接收新任务。
 * @param instant 跳过或系统减弱动效时立即回收工位。
 * @param limit 画布最多显示的工位数。
 * @param quick 有等待任务时优先让出工位。
 * @param results 后台已判定的任务数量，仅终态变化时重算退场计时。
 * @return 工位按固定位置排列，空位保留到本轮任务全部离开。
 */
@Composable
private fun rememberStations(
    active: List<String>, terminal: (String) -> Boolean, ended: Boolean,
    instant: Boolean, limit: Int, quick: Boolean, results: Int
): List<Station?> {
    var slots by remember(limit) { mutableStateOf<List<Station?>>(emptyList()) }
    val isTerminal by rememberUpdatedState(terminal)
    LaunchedEffect(active, ended, instant, limit, quick, results) {
        // 实际并发峰值才决定网格扩容，正在退场的任务不能把四个工位挤成八个。
        val capacity = minOf(limit, maxOf(slots.size, active.size))
        while (isActive) {
            val now = SystemClock.elapsedRealtime()
            val waiting = active.any { key -> slots.none { it?.key == key } }
            val duration = if (quick && waiting) 170L else 540L
            val next = slots.map { slot ->
                when {
                    slot == null -> null
                    !ended && slot.key in active && !isTerminal(slot.key) -> slot
                    instant || !isTerminal(slot.key) -> null
                    slot.exit == 0L -> slot.copy(exit = now, until = now + duration)
                    slot.until <= now -> null
                    slot.until > now + duration -> slot.copy(until = now + duration)
                    else -> slot
                }
            }.toMutableList()
            if (!ended) {
                for (key in active) {
                    if (isTerminal(key) || next.any { it?.key == key }) continue
                    val free = next.indexOf(null)
                    if (free >= 0) next[free] = Station(key, now)
                    else if (next.size < capacity) next.add(Station(key, now))
                }
            }
            slots = if (next.all { it == null }) emptyList() else next
            // 进度事件不会重置退出时间；只在最早到期时唤醒一次。
            val deadline = next.mapNotNull { it?.until?.takeIf { time -> time > 0 } }.minOrNull() ?: break
            delay((deadline - now).coerceAtLeast(1L))
        }
    }
    return slots
}

/**
 * 通过平台温控监听器感知热压力等级。只在舞台可见且未结束时订阅，离开页面或系统拒绝访问时安全释放。
 *
 * @param enabled 是否已开启发热简化。
 * @return 当前系统温控等级常量（如 `THERMAL_STATUS_NONE`、`THERMAL_STATUS_LIGHT`、`THERMAL_STATUS_MODERATE`）。
 */
@Composable
private fun rememberThermalStatus(enabled: Boolean): Int {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var thermalStatus by remember(enabled) { mutableIntStateOf(PowerManager.THERMAL_STATUS_NONE) }
    LaunchedEffect(enabled, lifecycle) {
        if (!enabled) return@LaunchedEffect
        val power = context.getSystemService(PowerManager::class.java) ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val listener = PowerManager.OnThermalStatusChangedListener { level ->
                thermalStatus = level
            }
            try {
                power.addThermalStatusListener(context.mainExecutor, listener)
                thermalStatus = power.currentThermalStatus
                kotlinx.coroutines.awaitCancellation()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // 部分厂商系统可能拒绝注册温度监听，保留用户选择的绘制模式。
                thermalStatus = PowerManager.THERMAL_STATUS_NONE
            } finally {
                runCatching { power.removeThermalStatusListener(listener) }
            }
        }
    }
    return thermalStatus
}

/**
 * 共享工坊舞台，视图仅读取任务快照；工位不足或关闭动效时以列表保留所有正在运行的项目。
 *
 * 支持正向打包、反向拆箱恢复与 X 光完整性校验三种模式，按任务标识（应用键或归档 ID）乱序进出工位，
 * 并在取消或未完整结束时立即收敛，避免虚假成功与终态卡住。
 *
 * 高并发性能优化：
 * - 将帧时钟与实时进度映射延迟至 `Canvas` 绘制阶段读取，杜绝帧时钟触发外层或文本标签逐帧重组；
 * - 按真实活跃工位数与系统温控等级动态调整刷新节拍与体素/粒子细节，低并发保持完整观感，高并发显著减负；
 * - 不可见生命周期、空工位、已收敛终态与关闭动效模式下完全停止帧循环。
 *
 * @param items 本批图标和显示名称，扩展数据只接收已脱敏的内存帧。
 * @param progress 后台正在运行的各项真实比例（键为应用实例键或归档 ID）。
 * @param passed 已完成打包、恢复或校验通过的标识。
 * @param failed 失败标识，包含无法读取的归档。
 * @param issues 校验失败的具体分类，备份与恢复传空。
 * @param verify 是否绘制透视扫描门架（为 `true` 时优先进入校验模式）。
 * @param ended 后台已退出，不再派发新工位。
 * @param cancelled 用户已中止，立即停止所有入场和盖章动画。
 * @param config 独立于调度器的显示偏好。
 * @param skip 跳过当前批次退场，不影响文件操作。
 * @param onSettled 主线程通知父级是否仍有收尾动画，离开页面自动取消。
 * @param modifier 父级提供的可用空间。
 * @param restore 是否以反向拆箱恢复模式绘制（默认 `false`，完全兼容既有备份与校验调用方）。
 */
@Composable
internal fun LiveWorkshop(
    items: List<ChoreographyItem>,
    progress: Map<String, Float>,
    passed: Set<String>,
    failed: Set<String>,
    issues: Map<String, VerifyIssue> = emptyMap(),
    verify: Boolean,
    ended: Boolean,
    cancelled: Boolean,
    config: WorkshopConfig,
    skip: Boolean,
    onSettled: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    restore: Boolean = false
) {
    val direction = when {
        verify -> ChoreographyDirection.VERIFY
        restore -> ChoreographyDirection.RESTORE
        else -> ChoreographyDirection.BACKUP
    }
    val byKey = remember(items) { items.associateBy { it.key } }
    val off = config.mode == WorkshopMode.OFF
    val reduced = rememberReducedMotionEnabled()
    val thermalStatus = rememberThermalStatus(!off && !ended && config.simplifyWhenHot)
    val lightHeat = thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT
    val hot = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    val instant = reduced || skip || off || cancelled
    val active = remember(ended, progress, passed, failed) {
        if (ended) emptyList() else progress.keys.filter { it !in passed && it !in failed }
    }
    val limit = config.stations.takeIf { it in 1..8 } ?: 8
    val slots = rememberStations(
        active, { it in passed || it in failed }, ended, instant, limit, config.quickDispatch, passed.size + failed.size
    )
    val settled = ended && (instant || slots.isEmpty())
    LaunchedEffect(settled) { onSettled(settled) }
    val activeSlotCount = slots.count { it != null }
    val simple = hot || config.mode == WorkshopMode.SIMPLE || (config.mode == WorkshopMode.SMART && activeSlotCount > 4)
    val compactDetail = activeSlotCount >= 3 || lightHeat
    val frameIntervalMs = when {
        hot && activeSlotCount > 4 -> 64L
        hot || simple -> 48L
        activeSlotCount > 4 -> 33L
        activeSlotCount > 2 -> if (config.mode == WorkshopMode.FULL) 24L else 33L
        else -> 16L
    }
    val scheme = MaterialTheme.colorScheme
    val colors = LocalCrateSemanticColors.current
    val shape = RoundedCornerShape(22.dp)
    BoxWithConstraints(
        modifier.clip(shape).background(scheme.surfaceContainerLow).border(1.dp, colors.borderColor, shape),
        contentAlignment = Alignment.Center
    ) {
        val rows = if (slots.size <= 2) 1 else 2
        // 仅显式设定工位上限时才为长时间溢出的任务预留列表，短暂交接沿用顶部卡片。
        val overflow = if (active.size <= limit) emptyList() else
            active.filter { key -> slots.none { it?.key == key } }
        val listOnly = off || maxHeight < (rows * 86 + if (overflow.isEmpty()) 0 else 50).dp
        when {
            settled || (active.isEmpty() && slots.isEmpty()) -> {
                val caption = when {
                    cancelled -> when (direction) {
                        ChoreographyDirection.VERIFY -> "校验已取消"
                        ChoreographyDirection.RESTORE -> "恢复已取消"
                        ChoreographyDirection.BACKUP -> "备份已取消"
                    }
                    !ended -> when (direction) {
                        ChoreographyDirection.VERIFY -> "正在准备校验…"
                        ChoreographyDirection.RESTORE -> if (passed.isNotEmpty() || failed.isNotEmpty()) {
                            "正在衔接下一项恢复…"
                        } else {
                            "正在准备恢复…"
                        }
                        ChoreographyDirection.BACKUP -> "正在准备备份…"
                    }
                    passed.size + failed.size < items.size -> "任务未全部完成"
                    passed.isEmpty() && failed.isNotEmpty() -> when (direction) {
                        ChoreographyDirection.VERIFY -> "校验未通过"
                        ChoreographyDirection.RESTORE -> "恢复失败"
                        ChoreographyDirection.BACKUP -> "备份失败"
                    }
                    direction == ChoreographyDirection.VERIFY -> "已通过 ${passed.size} 项"
                    direction == ChoreographyDirection.RESTORE -> "已拆箱恢复 ${passed.size} 项"
                    else -> "已封箱 ${passed.size} 项"
                }
                val roomForBox = maxHeight > 160.dp && !off && ended
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (roomForBox) {
                        val success = !cancelled && failed.isEmpty() && passed.isNotEmpty() && passed.size == items.size
                        // 恢复全部成功时呈现已拆箱敞口纸箱与完成章；存在失败或取消时保持合箱且不盖成功章。
                        val unboxedSuccess = direction == ChoreographyDirection.RESTORE && success
                        val scratch = remember { IsoDrawScratch() }
                        Canvas(Modifier.size(106.dp)) {
                            val pose = CardboardBoxPose(
                                originX = center.x,
                                originY = center.y,
                                boxUnit = size.minDimension / 4.8f,
                                backFlapsClose = if (unboxedSuccess) 0f else 1f,
                                frontFlapsClose = if (unboxedSuccess) 0f else 1f,
                                tapeProgress = if (unboxedSuccess) 0f else 1f,
                                stampProgress = if (success) 1f else 0f,
                                mood = if (success) BoxMood.SEALED_WINK else BoxMood.IDLE
                            )
                            CartoonCardboardBoxRenderer.drawBoxBackLayer(this, pose, scratch)
                            CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, pose, scratch)
                        }
                    }
                    Text(caption, style = MaterialTheme.typography.titleMedium, color = scheme.onSurface)
                    if (ended && failed.isNotEmpty()) {
                        val detail = if (direction == ChoreographyDirection.VERIFY) {
                            VerifyIssue.entries.mapNotNull { type ->
                                val count = issues.values.count { it == type }
                                if (count > 0) "${type.label} $count" else null
                            }.joinToString(" · ")
                        } else {
                            "失败 ${failed.size} 项"
                        }
                        Text(detail, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            else -> Column(Modifier.fillMaxSize().padding(6.dp)) {
                if (!listOnly && slots.isNotEmpty()) {
                    StationGrid(
                        slots = slots,
                        activeSlotCount = activeSlotCount,
                        byKey = byKey,
                        progress = progress,
                        passed = passed,
                        failed = failed,
                        issues = issues,
                        direction = direction,
                        simple = simple,
                        compactDetail = compactDetail,
                        frameIntervalMs = frameIntervalMs,
                        reduced = reduced,
                        showPercent = config.showPercent,
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    )
                }
                val compact = if (listOnly || slots.isEmpty()) active else overflow
                if (compact.isNotEmpty()) {
                    LazyColumn(
                        modifier = if (listOnly || slots.isEmpty()) Modifier.fillMaxSize() else Modifier.height(48.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        items(compact, key = { it }) { key ->
                            val fraction = (progress[key] ?: 0f).coerceIn(0f, 1f)
                            Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
                                Row {
                                    Text(
                                        text = byKey[key]?.label ?: "处理中",
                                        modifier = Modifier.weight(1f),
                                        color = scheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (config.showPercent) {
                                        Text(
                                            text = "${(fraction * 100).toInt()}%",
                                            color = scheme.onSurfaceVariant,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * 每个工位独享体素和预览路径，按任务标识在池中复用，绘制线程不共享可变缓冲。
 *
 * @param item 此工位实际占用的任务，元信息尚未到达时使用工坊默认配色。
 */
private class StationArt(item: ChoreographyItem?) {
    /** 记录是否已使用真实任务元数据初始化色板，元信息延迟到达时允许一次性更新。 */
    val hasItemMetadata: Boolean = item != null
    /** 图标只在切换任务时转换颜色，避免每帧拆装色板。 */
    val palette = (item?.iconPixelGrid.orEmpty().ifEmpty { item?.accentColors.orEmpty() })
        .map { Color(it) }.ifEmpty { AcrylicVoxelCubeState.DEFAULT_PALETTE }
    /** 供缩略图和切片共用的十六格颜色。 */
    val pixels = Array(16) { palette[it % palette.size] }
    /** 预览切片透明度。 */
    val alpha = FloatArray(16) { 1f }
    /** 体素按真实进度增减，同一工位内复用。 */
    val cube = AcrylicVoxelCubeState()
    /** 缩略图裁切路径。 */
    val preview = Path()
    /** 视频预览标记路径。 */
    val play = Path()
}

/**
 * 多工位容器：将高频绘制画布 [StationCanvas] 与低频文字标签层 [StationLabelsOverlay] 严格分离。
 *
 * 帧时钟与实时进度映射仅在 [StationCanvas] 的绘制阶段读取，避免 4–8 工位高频刷新触发整页或文本标签重组。
 *
 * @param slots 固定位置的任务或空位。
 * @param activeSlotCount 当前真实占用中的活跃工位数。
 * @param byKey 已按标识索引的任务元数据。
 * @param progress 各工位的实际比例。
 * @param passed 已通过或已提交的任务标识。
 * @param failed 后台明确失败的任务标识。
 * @param issues 校验失败的类型。
 * @param direction 工坊流水线方向（打包、拆箱恢复或 X 光校验）。
 * @param simple 轻量绘制仅保留纸箱、光束和状态。
 * @param compactDetail 3 及以上工位或轻度发热时启用体素紧凑绘制与粒子节流。
 * @param frameIntervalMs 帧时钟最小刷新间隔（毫秒）。
 * @param reduced 系统减弱动效时停止逐帧更新。
 * @param showPercent 是否显示数值。
 * @param modifier 可用画布区域。
 */
@Composable
private fun StationGrid(
    slots: List<Station?>,
    activeSlotCount: Int,
    byKey: Map<String, ChoreographyItem>,
    progress: Map<String, Float>,
    passed: Set<String>,
    failed: Set<String>,
    issues: Map<String, VerifyIssue>,
    direction: ChoreographyDirection,
    simple: Boolean,
    compactDetail: Boolean,
    frameIntervalMs: Long,
    reduced: Boolean,
    showPercent: Boolean,
    modifier: Modifier
) {
    val columns = when (slots.size) {
        0, 1 -> 1
        in 2..4 -> 2
        in 5..6 -> 3
        else -> 4
    }
    val rows = ((slots.size + columns - 1) / columns).coerceAtLeast(1)
    val latestProgress = rememberUpdatedState(progress)
    val latestByKey = rememberUpdatedState(byKey)
    val latestPassed = rememberUpdatedState(passed)
    val latestFailed = rememberUpdatedState(failed)
    val latestIssues = rememberUpdatedState(issues)
    val scheme = MaterialTheme.colorScheme
    val border = LocalCrateSemanticColors.current.borderColor
    val track = scheme.outlineVariant
    val ink = scheme.onSurface
    val paper = scheme.surfaceContainerLow

    Box(
        modifier.workshopStaticBackdrop(
            paper, scheme.surfaceContainer, scheme.surfaceContainerHigh, track.copy(alpha = 0.16f),
            track.copy(alpha = 0.50f), track.copy(alpha = 0.28f), scheme.scrim.copy(alpha = 0.06f)
        ).clip(RoundedCornerShape(14.dp))
    ) {
        StationCanvas(
            slots = slots,
            activeSlotCount = activeSlotCount,
            columns = columns,
            rows = rows,
            direction = direction,
            simple = simple,
            compactDetail = compactDetail,
            frameIntervalMs = frameIntervalMs,
            reduced = reduced,
            track = track,
            paper = paper,
            border = border,
            primaryColor = scheme.primary,
            progressProvider = { latestProgress.value },
            byKeyProvider = { latestByKey.value },
            passedProvider = { latestPassed.value },
            failedProvider = { latestFailed.value },
            issuesProvider = { latestIssues.value },
            modifier = Modifier.fillMaxSize()
        )
        StationLabelsOverlay(
            slots = slots,
            columns = columns,
            rows = rows,
            byKey = byKey,
            progress = progress,
            passed = passed,
            failed = failed,
            issues = issues,
            direction = direction,
            showPercent = showPercent,
            ink = ink
        )
    }
}

/**
 * 独立于文本层的工坊绘制画布：帧时钟与进度映射仅在 `Canvas` 绘制阶段读取，刷新帧不会引发任何 Compose 重组。
 *
 * @param slots 固定位置的任务或空位。
 * @param activeSlotCount 当前真实活跃工位数，用于控制空转停钟与装饰特效强度。
 * @param columns 当前网格列数。
 * @param rows 当前网格行数。
 * @param direction 工坊流水线方向。
 * @param simple 是否启用轻量纸箱模式（跳过体素与详情绘制且不分配 [StationArt]）。
 * @param compactDetail 是否启用多工位紧凑体素细节与粒子节流。
 * @param frameIntervalMs 帧时钟刷新间隔（毫秒）。
 * @param reduced 系统是否开启减弱动效。
 * @param track 进度轨道与网格分隔线颜色。
 * @param paper 预览卡片底色。
 * @param border 卡片边框色。
 * @param primaryColor 当前主题主强调色。
 * @param progressProvider 延迟读取最新进度映射的提供器。
 * @param byKeyProvider 延迟读取任务元数据映射的提供器。
 * @param passedProvider 延迟读取已完成标识集合的提供器。
 * @param failedProvider 延迟读取已失败标识集合的提供器。
 * @param issuesProvider 延迟读取校验异常映射的提供器。
 * @param modifier 画布尺寸修饰符。
 */
@Composable
private fun StationCanvas(
    slots: List<Station?>,
    activeSlotCount: Int,
    columns: Int,
    rows: Int,
    direction: ChoreographyDirection,
    simple: Boolean,
    compactDetail: Boolean,
    frameIntervalMs: Long,
    reduced: Boolean,
    track: Color,
    paper: Color,
    border: Color,
    primaryColor: Color,
    progressProvider: () -> Map<String, Float>,
    byKeyProvider: () -> Map<String, ChoreographyItem>,
    passedProvider: () -> Set<String>,
    failedProvider: () -> Set<String>,
    issuesProvider: () -> Map<String, VerifyIssue>,
    modifier: Modifier
) {
    val scratch = remember { IsoDrawScratch() }
    val artPool = remember { mutableMapOf<String, StationArt>() }
    val activeSlotKeys = remember(slots) { slots.mapNotNull { it?.key }.toSet() }
    LaunchedEffect(activeSlotKeys, simple) {
        if (simple) {
            artPool.clear()
        } else {
            artPool.keys.retainAll(activeSlotKeys)
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // 使用 MutableLongState 对象而非属性委托，确保仅 Canvas 绘制阶段订阅时钟失效而不触发重组。
    val clockState = remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    val hasActiveMotion = activeSlotCount > 0 && !reduced
    LaunchedEffect(lifecycle, hasActiveMotion, frameIntervalMs) {
        if (!hasActiveMotion) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                withFrameNanos {
                    val now = SystemClock.elapsedRealtime()
                    if (now - clockState.longValue >= frameIntervalMs) {
                        clockState.longValue = now
                    }
                }
            }
        }
    }

    Canvas(modifier) {
        val now = clockState.longValue
        val progress = progressProvider()
        val byKey = byKeyProvider()
        val passed = passedProvider()
        val failed = failedProvider()
        val issues = issuesProvider()
        val width = size.width / columns
        val height = size.height / rows
        val foot = 30.dp.toPx().coerceAtMost(height * 0.34f)
        val dividerStroke = 1.dp.toPx()
        val barStroke = 3.dp.toPx()

        // 统一绘制网格分隔线，每个工位循环不再重复判断边界。
        for (c in 1 until columns) {
            val x = c * width
            drawLine(track, Offset(x, 0f), Offset(x, size.height), dividerStroke)
        }
        for (r in 1 until rows) {
            val y = r * height
            drawLine(track, Offset(0f, y), Offset(size.width, y), dividerStroke)
        }

        slots.forEachIndexed { i, slot ->
            if (slot == null) return@forEachIndexed
            val left = (i % columns) * width
            val top = (i / columns) * height
            val done = slot.key in passed
            val error = slot.key in failed
            val issue = issues[slot.key]
            val fraction = if (done) 1f else progress[slot.key]?.coerceIn(0f, 1f) ?: 0f
            val tint = when {
                done -> CrateColors.StampGreen
                issue == VerifyIssue.AUTHENTICATION -> CrateColors.TapeAmberDark
                issue == VerifyIssue.UNREADABLE -> CrateColors.TapeAmber
                error -> CrateColors.DangerRed
                direction == ChoreographyDirection.VERIFY -> CrateColors.LaserCyan
                direction == ChoreographyDirection.RESTORE -> CrateColors.AcrylicMint
                else -> primaryColor
            }
            val lineY = top + height - foot
            val start = Offset(left + width * 0.10f, lineY)
            drawLine(track, start, Offset(left + width * 0.90f, lineY), barStroke, StrokeCap.Round)
            if (fraction > 0f) {
                drawLine(tint, start, Offset(start.x + width * 0.80f * fraction, lineY), barStroke, StrokeCap.Round)
            }
            val item = byKey[slot.key]
            // 仅在非简洁模式时按任务键复用 StationArt，彻底消除简洁模式与高频刷新下的路径/数组分配。
            val art = if (simple) {
                null
            } else {
                val cached = artPool[slot.key]
                if (cached == null || (!cached.hasItemMetadata && item != null)) {
                    StationArt(item).also { artPool[slot.key] = it }
                } else {
                    cached
                }
            }
            // 统一等轴测坐标，让小工位的线宽、门架和纸箱同步缩放，不越过相邻工位。
            val sceneHeight = (height - foot - barStroke).coerceAtLeast(1f)
            inset(left, top, size.width - left - width, size.height - top - sceneHeight) {
                clipRect {
                    val scale = minOf(
                        size.width / (if (direction == ChoreographyDirection.VERIFY || simple) 242f else 355f),
                        size.height / 235f
                    )
                    scale(scale, pivot = center) {
                        drawStation(
                            slot = slot,
                            item = item,
                            art = art,
                            scratch = scratch,
                            now = now,
                            fraction = fraction,
                            direction = direction,
                            simple = simple,
                            compactDetail = compactDetail,
                            activeSlotCount = activeSlotCount,
                            reduced = reduced,
                            done = done,
                            error = error,
                            issue = issue,
                            paper = paper,
                            border = border,
                            tint = tint,
                            single = slots.size == 1
                        )
                    }
                }
            }
        }
    }
}

/**
 * 工坊底部标签覆盖层：由 Compose 测量并提供无障碍语义，将单格文本拆分为细粒度可跳过组件 [StationLabelCell]。
 *
 * @param slots 固定位置的任务或空位。
 * @param columns 网格列数。
 * @param rows 网格行数。
 * @param byKey 任务元数据映射。
 * @param progress 各工位实时进度映射。
 * @param passed 已成功任务标识集合。
 * @param failed 已失败任务标识集合。
 * @param issues 校验失败分类映射。
 * @param direction 工坊流水线方向。
 * @param showPercent 是否展示整数百分比。
 * @param ink 主文本色。
 */
@Composable
private fun StationLabelsOverlay(
    slots: List<Station?>,
    columns: Int,
    rows: Int,
    byKey: Map<String, ChoreographyItem>,
    progress: Map<String, Float>,
    passed: Set<String>,
    failed: Set<String>,
    issues: Map<String, VerifyIssue>,
    direction: ChoreographyDirection,
    showPercent: Boolean,
    ink: Color
) {
    Column(Modifier.fillMaxSize()) {
        repeat(rows) { row ->
            Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                repeat(columns) { col ->
                    val id = slots.getOrNull(row * columns + col)?.key
                    val label = if (id == null) "" else byKey[id]?.label ?: "处理中"
                    val status = when {
                        id == null -> ""
                        id in passed -> when (direction) {
                            ChoreographyDirection.VERIFY -> "通过"
                            ChoreographyDirection.RESTORE -> "已恢复"
                            ChoreographyDirection.BACKUP -> "完成"
                        }
                        id in failed -> issues[id]?.label ?: "失败"
                        showPercent -> "${((progress[id] ?: 0f).coerceIn(0f, 1f) * 100).toInt()}%"
                        else -> ""
                    }
                    StationLabelCell(
                        label = label,
                        status = status,
                        ink = ink,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }
            }
        }
    }
}

/**
 * 单个工位的细粒度文本标签单元，仅接收不可变基础值以最大化 Compose 跳过重组命中率。
 *
 * @param label 任务显示名称；空工位为空字符串。
 * @param status 任务状态或整数百分比；无状态时为空字符串。
 * @param ink 主文本色。
 * @param modifier 单元格布局修饰符。
 */
@Composable
private fun StationLabelCell(
    label: String,
    status: String,
    ink: Color,
    modifier: Modifier
) {
    Row(
        modifier = modifier.padding(horizontal = 5.dp, vertical = 4.dp),
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.Center
    ) {
        if (label.isNotEmpty()) {
            Text(
                text = label,
                modifier = Modifier.weight(1f, fill = false),
                color = ink,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (status.isNotEmpty()) {
                Text(
                    text = " $status",
                    style = MaterialTheme.typography.labelMedium,
                    color = ink,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * 在已裁切的等轴测坐标内绘制一项。时间只驱动入场、拆箱开盖、粒子和出场，扫描位置与体素数量只由实际进度决定。
 *
 * @param slot 本工位的活跃及退场时间。
 * @param item 该项的可选预览数据。
 * @param art 复用的体素、路径及色板；简洁模式下为 `null`。
 * @param scratch 同帧顺序复用的投影缓冲。
 * @param now 当前单调时钟毫秒值。
 * @param fraction 后台完成比例。
 * @param direction 工坊绘制方向（打包、拆箱恢复或 X 光校验）。
 * @param simple 省略体素和粒子以节省电量。
 * @param compactDetail 多工位或轻度发热时启用体素紧凑绘制与粒子节流。
 * @param activeSlotCount 当前真实活跃工位数。
 * @param reduced 仅渲染静态进度。
 * @param done 后台已确认成功。
 * @param error 后台已报告失败。
 * @param issue 认证与读取异常只显示提示，不盖损坏章。
 * @param paper 预览卡片底色。
 * @param border 卡片及装饰线颜色。
 * @param tint 当前工位的状态色。
 * @param single 是否拥有整个舞台的预览空间。
 */
private fun DrawScope.drawStation(
    slot: Station,
    item: ChoreographyItem?,
    art: StationArt?,
    scratch: IsoDrawScratch,
    now: Long,
    fraction: Float,
    direction: ChoreographyDirection,
    simple: Boolean,
    compactDetail: Boolean,
    activeSlotCount: Int,
    reduced: Boolean,
    done: Boolean,
    error: Boolean,
    issue: VerifyIssue?,
    paper: Color,
    border: Color,
    tint: Color,
    single: Boolean
) {
    val verify = direction == ChoreographyDirection.VERIFY
    val restore = direction == ChoreographyDirection.RESTORE
    val seconds = if (reduced) 0f else (now - slot.start).coerceAtLeast(0L) / 1000f
    val arrival = if (reduced) 1f else IsometricMath.easeInOutCubic((seconds / 0.20f).coerceIn(0f, 1f))
    val exit = if (slot.exit == 0L || reduced) 0f
        else ((now - slot.exit).toFloat() / (slot.until - slot.exit).coerceAtLeast(1L)).coerceIn(0f, 1f)
    val dispatch = ((exit - 0.66f) / 0.34f).coerceIn(0f, 1f)
    val scanning = verify && !done && !error
    val damaged = issue == VerifyIssue.DAMAGED
    val unit = if (verify || simple) 42f else 36f
    val baseX = center.x + if (verify || simple) 0f else 62f
    val y = center.y + 3f
    val floor = y + 1.92f * unit
    val x = baseX + (1f - arrival) * 100f + dispatch * dispatch * (if (error) -300f else 300f)

    // 拆箱模式以封箱入场并顺滑撕胶开盖；失败项保持合箱且绝不绘制成功印章。
    val unseal = when {
        !restore -> 0f
        error -> 0f
        reduced || done -> 1f
        else -> IsometricMath.easeInOutCubic(((seconds - 0.08f) / 0.24f).coerceIn(0f, 1f))
    }
    val flapsClose = when {
        verify -> 1f
        restore -> (1f - ((unseal - 0.22f) / 0.78f).coerceIn(0f, 1f))
        else -> (exit * 3.2f).coerceIn(0f, 1f)
    }
    val tape = when {
        verify -> 1f
        restore -> (1f - unseal * 1.35f).coerceIn(0f, 1f)
        else -> ((exit - 0.18f) * 4f).coerceIn(0f, 1f)
    }
    val stamped = if (done || damaged) {
        ((exit - if (restore) 0.20f else 0.32f) * 4f).coerceIn(0f, 1f)
    } else {
        0f
    }
    val pose = CardboardBoxPose(
        originX = x, originY = y, boxUnit = unit,
        backFlapsClose = flapsClose, frontFlapsClose = flapsClose,
        tapeProgress = tape,
        tapeSparkle = if (done && !simple && !restore && !compactDetail) sin(exit * 3.14159f) else 0f,
        stampProgress = stamped,
        stampIsCorrupted = damaged,
        xrayAlpha = if (scanning) 0.78f else 0f,
        mood = when {
            damaged -> BoxMood.CORRUPTED_ALERT
            error -> BoxMood.IDLE
            done -> BoxMood.SEALED_WINK
            verify -> BoxMood.XRAY_INSPECT
            else -> BoxMood.EXCITED_WATCHING
        },
        blinkAmount = if (seconds % 3.7f > 3.58f) 1f else 0f,
        dispatchSpeedFactor = dispatch, isMiniFastLane = simple
    )
    val halfBelt = if (single) 136f else 109f
    drawRoundRect(
        CrateColors.ConveyorDark, Offset(center.x - halfBelt, floor - 4f),
        Size(halfBelt * 2, 14f), CornerRadius(7f)
    )
    // 超过 4 个并发工位且处于简洁模式时省略细小滚轮圆点，减少高并发画布圆片绘制指令。
    if (!simple || activeSlotCount <= 4) {
        val beltPhase = (seconds * 24f) % 22f
        var roller = center.x - halfBelt + 6f + beltPhase
        while (roller < center.x + halfBelt - 5f) {
            drawCircle(CrateColors.ConveyorMetal, 3.6f, Offset(roller, floor + 3f))
            roller += 22f
        }
    }
    if (verify) drawXrayPortalBack(this, baseX, floor, unit, scanning, damaged)
    CartoonCardboardBoxRenderer.drawStageFloorShadow(this, x, floor, unit * 4f, unit * 0.58f)
    CartoonCardboardBoxRenderer.drawBoxBackLayer(this, pose, scratch)

    if (!simple && art != null && !error && dispatch == 0f) {
        val count = when {
            verify -> 64
            restore -> ((1f - fraction) * 64f).toInt().coerceIn(0, 64)
            else -> (fraction * 64f).toInt().coerceIn(0, 64)
        }
        while (art.cube.landedCount > count) art.cube.unlandVoxel(art.cube.landedCount - 1)
        while (art.cube.landedCount < count) {
            val n = art.cube.landedCount
            art.cube.landVoxel(n, art.pixels[n % 16])
            art.cube.popProgress[n] = 1f
        }
        val particleCount = when {
            compactDetail && activeSlotCount > 4 -> 1
            compactDetail -> 2
            else -> 3
        }
        if (verify && scanning) {
            AcrylicVoxelCubeRenderer.drawCube(
                this, art.cube, x, y + unit * 0.2f, unit * 0.34f, scratch,
                drawFloorShadow = false, xrayLayerHighlight = fraction * 4.2f,
                compactDetail = compactDetail
            )
        } else if (restore) {
            val slide = center.x - 96f
            val gridY = center.y - 64f
            val leap = if (reduced || done) 1f
                else IsometricMath.easeInOutCubic(((seconds - 0.22f) / 0.24f).coerceIn(0f, 1f))
            val frame = item?.visualFrames?.let { frames ->
                if (frames.isEmpty()) null else frames[(seconds / 1.8f).toInt() % frames.size]
            }
            // 顶部 4×4 图标或模糊缩略图按真实恢复比例逐格由暗变亮重建。
            val rebuiltCells = if (done) 16 else (fraction * 16f).toInt().coerceIn(0, 16)
            for (n in art.alpha.indices) art.alpha[n] = if (n < rebuiltCells) 1f else 0.24f
            drawLiveIconPixelGrid(
                this, slide, gridY, art.pixels, art.alpha, seconds, false, paper, border,
                frame?.imageBitmap, frame?.isVideo ?: (item?.isVideo == true),
                item?.extendedDataType, art.preview, art.play
            )
            // 亚克力体素立方体自纸箱跃出至左侧底座，随真实进度递减直至完全重建。
            if (count > 0) {
                val cubeX = x + (slide - x) * leap
                val cubeY = (y - 10f) + (center.y + 34f - (y - 10f)) * leap - 88f * sin(leap * 3.14159f)
                AcrylicVoxelCubeRenderer.drawCube(
                    this, art.cube, cubeX, cubeY,
                    8.5f + leap * 4f, scratch,
                    drawFloorShadow = leap >= 0.98f,
                    alphaScale = leap.coerceIn(0.25f, 1f),
                    compactDetail = compactDetail
                )
            }
            if (!reduced && !done && leap >= 0.85f && fraction > 0f && fraction < 1f) {
                // 拆箱切片自箱口沿抛物线反向飞入顶部图标格，仅表达数据流向而不伪造进度。
                for (n in 0 until particleCount) {
                    val t = (seconds * 1.25f + n.toFloat() / particleCount) % 1f
                    val point = IsometricMath.evalQuadraticBezier(
                        Offset(x - 10f, y - 14f), Offset(center.x - 4f, gridY - 49f), Offset(slide + 28f, gridY), t
                    )
                    drawRoundRect(art.pixels[(n + count) % 16], point, Size(10f, 10f), CornerRadius(2f))
                }
            }
        } else if (!verify) {
            val slide = center.x - 96f
            val fall = (exit * 4f).coerceAtMost(1f)
            val gridY = center.y - 64f
            val frame = item?.visualFrames?.let { frames ->
                if (frames.isEmpty()) null else frames[(seconds / 1.8f).toInt() % frames.size]
            }
            if (fall < 1f) {
                for (n in art.alpha.indices) art.alpha[n] = if (n < count / 4) 0.30f else 1f
                drawLiveIconPixelGrid(
                    this, slide, gridY, art.pixels, art.alpha, seconds, false, paper, border,
                    frame?.imageBitmap, frame?.isVideo ?: (item?.isVideo == true),
                    item?.extendedDataType, art.preview, art.play
                )
                AcrylicVoxelCubeRenderer.drawCube(
                    this, art.cube, slide + (x - slide) * fall, center.y + 34f - 100f * sin(fall * 3.14159f),
                    12.5f - fall * 4f, scratch, drawFloorShadow = fall == 0f, alphaScale = 1f - fall,
                    compactDetail = compactDetail
                )
            }
            if (!reduced && !done && fraction > 0f && fraction < 1f) {
                // 彩色切片只作流动提示，避免通过帧数推测真实完成量。
                for (n in 0 until particleCount) {
                    val t = (seconds * 1.25f + n.toFloat() / particleCount) % 1f
                    val point = IsometricMath.evalQuadraticBezier(
                        Offset(slide + 30f, gridY), Offset(center.x + 2f, gridY - 49f), Offset(x, y - 14f), t
                    )
                    drawRoundRect(art.pixels[(n + count) % 16], point, Size(10f, 10f), CornerRadius(2f))
                }
            }
        }
    }
    CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, pose, scratch)
    if (verify) {
        // 禁用旧门架的模拟扫频，位置只取该归档自身的实际比例。
        drawXrayPortalFront(this, baseX, floor, unit, scanning, fraction, seconds, damaged, reducedMotion = true)
    }
    if (issue == VerifyIssue.AUTHENTICATION || issue == VerifyIssue.UNREADABLE) {
        val badge = Offset(x + unit, y - unit)
        drawCircle(tint, 22f, badge)
        if (issue == VerifyIssue.AUTHENTICATION) {
            drawArc(border, 180f, 180f, false, badge - Offset(7f, 12f), Size(14f, 18f), style = AUTH_LOCK_STROKE)
            drawRoundRect(CrateColors.InkOutline, badge - Offset(10f, 4f), Size(20f, 15f), CornerRadius(3f))
        } else {
            drawLine(CrateColors.InkOutline, badge - Offset(0f, 12f), badge + Offset(0f, 3f), 5f, StrokeCap.Round)
            drawCircle(CrateColors.InkOutline, 3f, badge + Offset(0f, 11f))
        }
    }
}
