package io.cratebackup.app.ui.animation

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 下拉刷新纸箱动画的生命周期阶段。
 */
private enum class CardboardRefreshPhase {
    /** 空闲收起态。 */
    IDLE,

    /** 手指下拉中：箱盖随下拉进度缓慢掀开。 */
    PULLING,

    /** 刷新进行中：箱盖完全敞开，发光方块在箱内跳动巡检。 */
    REFRESHING,

    /** 刷新完成瞬间：箱盖迅速合拢并眨单眼致意，随后平滑收起。 */
    COMPLETING
}

/**
 * 首页专属的 2.5D 卡通纸箱下拉刷新容器。
 *
 * 交互与动画契约：
 * - 仅在子滚动内容位于顶部且继续向下拖动时消费纵向手势，避免影响正常上下滚动。
 * - 下拉时随阻尼进度（`0f..1f`）从页面顶部露出独立 2.5D 瓦楞纸箱，四片箱盖从合拢缓慢掀开。
 * - 松手达到触发阈值后进入刷新态，调用 [onRefresh]，纸箱保持敞开并播放发光方块跳动巡检动画。
 * - 当 [isRefreshing] 从 `true` 变为 `false` 时，播放约 420ms 的封箱合拢 + 眨眼动画，再平滑回弹收起。
 *
 * @param isRefreshing 外部刷新任务是否正在执行。
 * @param onRefresh 达到下拉阈值松手时触发的刷新回调。
 * @param modifier 外部修饰符。
 * @param content 可滚动的页面主体内容。
 */
@Composable
fun CardboardPullToRefreshContainer(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val reducedMotion = rememberReducedMotionEnabled()

    val triggerDistancePx = with(density) { 104.dp.toPx() }
    val maxPullDistancePx = with(density) { 148.dp.toPx() }
    val refreshingHoldPx = with(density) { 108.dp.toPx() }

    val pullOffsetPx = remember { Animatable(0f) }
    var phase by remember { mutableStateOf(CardboardRefreshPhase.IDLE) }
    var closingProgress by remember { mutableFloatStateOf(0f) }
    var wasRefreshing by remember { mutableStateOf(isRefreshing) }

    val latestIsRefreshing by rememberUpdatedState(isRefreshing)
    val latestOnRefresh by rememberUpdatedState(onRefresh)

    // 同步外部刷新状态，完成时执行“合盖眨眼 -> 平滑收起”收尾编排（减弱动效模式下改为即时收敛）。
    LaunchedEffect(isRefreshing, reducedMotion) {
        if (isRefreshing) {
            wasRefreshing = true
            closingProgress = 0f
            phase = CardboardRefreshPhase.REFRESHING
            pullOffsetPx.animateTo(
                targetValue = refreshingHoldPx,
                animationSpec = if (reducedMotion) {
                    snap()
                } else {
                    spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    )
                }
            )
        } else if (wasRefreshing) {
            wasRefreshing = false
            if (reducedMotion) {
                closingProgress = 0f
                pullOffsetPx.snapTo(0f)
                phase = CardboardRefreshPhase.IDLE
                return@LaunchedEffect
            }
            phase = CardboardRefreshPhase.COMPLETING
            val closeAnim = Animatable(0f)
            closeAnim.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
            ) {
                closingProgress = value
            }
            delay(180L)
            pullOffsetPx.animateTo(
                targetValue = 0f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium
                )
            )
            closingProgress = 0f
            phase = CardboardRefreshPhase.IDLE
        }
    }

    val nestedScrollConnection = remember(triggerDistancePx, maxPullDistancePx, refreshingHoldPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (phase == CardboardRefreshPhase.REFRESHING || phase == CardboardRefreshPhase.COMPLETING) {
                    return Offset.Zero
                }
                // 已经拉出下拉头时，手指上推优先收回下拉头，避免内容与头部同时抖动。
                if (available.y < 0f && pullOffsetPx.value > 0f) {
                    val newOffset = (pullOffsetPx.value + available.y).coerceAtLeast(0f)
                    val consumedY = newOffset - pullOffsetPx.value
                    scope.launch { pullOffsetPx.snapTo(newOffset) }
                    if (newOffset <= 0.5f) {
                        phase = CardboardRefreshPhase.IDLE
                    }
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset {
                if (source != NestedScrollSource.UserInput) return Offset.Zero
                if (latestIsRefreshing || phase == CardboardRefreshPhase.REFRESHING || phase == CardboardRefreshPhase.COMPLETING) {
                    return Offset.Zero
                }
                // 子列表已到顶部仍有向下余量时，按弹性阻尼拉出纸箱头部。
                if (available.y > 0f) {
                    val progressRatio = (pullOffsetPx.value / maxPullDistancePx).coerceIn(0f, 1f)
                    val dragFactor = 0.52f * (1f - progressRatio * 0.48f)
                    val newOffset = (pullOffsetPx.value + available.y * dragFactor)
                        .coerceIn(0f, maxPullDistancePx)
                    phase = CardboardRefreshPhase.PULLING
                    scope.launch { pullOffsetPx.snapTo(newOffset) }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (phase == CardboardRefreshPhase.PULLING && !latestIsRefreshing) {
                    if (pullOffsetPx.value >= triggerDistancePx) {
                        phase = CardboardRefreshPhase.REFRESHING
                        wasRefreshing = true
                        scope.launch {
                            pullOffsetPx.animateTo(
                                targetValue = refreshingHoldPx,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        }
                        latestOnRefresh()
                    } else {
                        pullOffsetPx.animateTo(
                            targetValue = 0f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium
                            )
                        )
                        phase = CardboardRefreshPhase.IDLE
                    }
                }
                return Velocity.Zero
            }
        }
    }

    val currentOffsetPx = pullOffsetPx.value
    val pullProgress = (currentOffsetPx / triggerDistancePx).coerceIn(0f, 1.25f)
    val headerVisible = currentOffsetPx > 1f || phase != CardboardRefreshPhase.IDLE

    Box(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(nestedScrollConnection)
            .clipToBounds()
    ) {
        if (headerVisible) {
            val headerHeightDp = with(density) { currentOffsetPx.coerceAtLeast(0f).toDp() }
            val contentAlpha = (currentOffsetPx / (triggerDistancePx * 0.45f)).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(headerHeightDp)
                    .align(Alignment.TopCenter)
                    .alpha(contentAlpha),
                contentAlignment = Alignment.Center
            ) {
                PullRefreshCardboardHeader(
                    phase = phase,
                    pullProgress = pullProgress.coerceIn(0f, 1f),
                    closingProgress = closingProgress
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(0, currentOffsetPx.roundToInt()) },
            content = content
        )
    }
}

/**
 * 下拉刷新区域内的独立 2.5D 纸箱舞台与状态文案。
 *
 * @param phase 当前刷新阶段。
 * @param pullProgress 下拉进度（`0f..1f`）。
 * @param closingProgress 刷新完成合盖进度（`0f..1f`）。
 */
@Composable
private fun PullRefreshCardboardHeader(
    phase: CardboardRefreshPhase,
    pullProgress: Float,
    closingProgress: Float
) {
    val reducedMotion = rememberReducedMotionEnabled()
    val scratch = remember { IsoDrawScratch() }
    val previewCube = remember {
        AcrylicVoxelCubeState().apply {
            landVoxel(21, CrateColors.AcrylicCyan)
            landVoxel(22, CrateColors.AcrylicCoral)
            landVoxel(25, CrateColors.AcrylicMint)
            landVoxel(26, CrateColors.TapeAmber)
        }
    }

    var elapsedSec by remember { mutableFloatStateOf(0f) }

    // 仅在刷新中且未开启减弱动效时持续推进帧时钟，空闲、下拉或减弱动效态均零后台帧循环开销。
    LaunchedEffect(phase, reducedMotion) {
        if (phase == CardboardRefreshPhase.REFRESHING && !reducedMotion) {
            var lastNanos = 0L
            while (true) {
                withFrameNanos { frameNanos ->
                    if (lastNanos != 0L) {
                        val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                        elapsedSec += dt
                    }
                    lastNanos = frameNanos
                }
            }
        }
    }

    val statusText = when (phase) {
        CardboardRefreshPhase.IDLE -> ""
        CardboardRefreshPhase.PULLING -> if (pullProgress >= 0.95f) {
            "立即刷新统计"
        } else {
            "下拉缓缓打开纸箱..."
        }

        CardboardRefreshPhase.REFRESHING -> "纸箱巡检存储与应用统计中..."
        CardboardRefreshPhase.COMPLETING -> "统计已更新，封箱完成！"
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Canvas(modifier = Modifier.size(width = 112.dp, height = 76.dp)) {
            val unit = (minOf(size.width, size.height) * 0.24f).coerceIn(14f, 22f)

            // 箱盖开合：下拉时从 1f(合拢) 缓慢打开到 0f(敞开)；刷新中轻幅扇动；完成时迅速合拢。
            val flapsClose = when (phase) {
                CardboardRefreshPhase.IDLE -> 1f
                CardboardRefreshPhase.PULLING -> (1f - pullProgress).coerceIn(0f, 1f)
                CardboardRefreshPhase.REFRESHING -> 0.08f + 0.08f * sin(elapsedSec * 5.2f)
                CardboardRefreshPhase.COMPLETING -> closingProgress.coerceIn(0f, 1f)
            }

            val bobY = when (phase) {
                CardboardRefreshPhase.REFRESHING -> sin(elapsedSec * 4.4f) * 3.5f
                CardboardRefreshPhase.COMPLETING -> -sin(closingProgress * PI.toFloat()) * 4f
                else -> (1f - pullProgress) * 4f
            }

            val squashWave = if (phase == CardboardRefreshPhase.REFRESHING) {
                sin(elapsedSec * 4.4f) * 0.035f
            } else {
                0f
            }

            val mood = when (phase) {
                CardboardRefreshPhase.PULLING -> if (pullProgress > 0.55f) BoxMood.EXCITED_WATCHING else BoxMood.IDLE
                CardboardRefreshPhase.REFRESHING -> BoxMood.EXCITED_WATCHING
                CardboardRefreshPhase.COMPLETING -> BoxMood.SEALED_WINK
                CardboardRefreshPhase.IDLE -> BoxMood.IDLE
            }

            val pose = CardboardBoxPose(
                originX = size.width * 0.50f,
                originY = size.height * 0.56f + bobY,
                boxUnit = unit,
                scaleX = 1f + squashWave,
                scaleY = 1f - squashWave,
                backFlapsClose = flapsClose,
                frontFlapsClose = flapsClose,
                tapeProgress = if (phase == CardboardRefreshPhase.COMPLETING) closingProgress else 0f,
                tapeSparkle = if (phase == CardboardRefreshPhase.COMPLETING && closingProgress > 0.7f) {
                    (1f - abs(closingProgress - 0.85f) * 6f).coerceIn(0f, 1f)
                } else {
                    0f
                },
                mood = mood,
                blinkAmount = 0f
            )

            CartoonCardboardBoxRenderer.drawBoxBackLayer(this, pose, scratch)

            // 箱盖掀开超过 30% 后露出内部发光亚克力方块，刷新中上下欢快跳动。
            val openFactor = (1f - flapsClose).coerceIn(0f, 1f)
            if (openFactor > 0.25f) {
                val hopOffset = if (phase == CardboardRefreshPhase.REFRESHING) {
                    -abs(sin(elapsedSec * 6.2f)) * unit * 0.85f
                } else {
                    -(openFactor - 0.25f) * unit * 0.45f
                }
                val cubeXShift = if (phase == CardboardRefreshPhase.REFRESHING) {
                    sin(elapsedSec * 3.1f) * unit * 0.22f
                } else {
                    0f
                }
                AcrylicVoxelCubeRenderer.drawCube(
                    drawScope = this,
                    state = previewCube,
                    originX = pose.originX + cubeXShift,
                    originY = pose.originY - unit * 0.72f + hopOffset,
                    voxelUnit = unit * 0.30f * openFactor.coerceIn(0.6f, 1f),
                    scratch = scratch,
                    drawFloorShadow = false
                )
            }

            CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, pose, scratch)
        }

        AnimatedContent(
            targetState = statusText,
            transitionSpec = {
                MotionTokens.metricTickerSpec(forward = true, reducedMotion = reducedMotion)
            },
            label = "pullRefreshStatusText"
        ) { text ->
            if (text.isNotEmpty()) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
