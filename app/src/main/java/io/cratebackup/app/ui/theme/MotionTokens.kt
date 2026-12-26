package io.cratebackup.app.ui.theme

import android.animation.ValueAnimator
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

/**
 * 全局共享的减弱动效状态 CompositionLocal，由顶层 [CrateBackupTheme] 统一注入，
 * 避免长列表内大量子组件重复注册系统 `ContentObserver` 与生命周期监听器。
 */
internal val LocalReducedMotionEnabled = staticCompositionLocalOf<Boolean?> { null }

/**
 * CrateBackup 界面层统一连续性动效规范。
 *
 * 收口全应用共享的时长、曲线、弹簧参数与可中断转场构造器，
 * 所有转场函数均支持 `reducedMotion` 参数，在系统关闭动画时自动降级为瞬时切换。
 */
object MotionTokens {
    /** 快速反馈时长（毫秒），用于淡出、按压微调与图标渐显。 */
    const val DURATION_FAST = 140

    /** 标准转场时长（毫秒），用于常规状态切换、颜色过渡与展开收起。 */
    const val DURATION_STANDARD = 220

    /** 主题配色切换时长（毫秒），用于卡通/MD3 与深浅色平滑过渡。 */
    const val DURATION_THEME = 240

    /** 强调转场时长（毫秒），用于首次引导退出、主进度条与关键层进场。 */
    const val DURATION_EMPHASIZED = 280

    /** 慢速过渡时长（毫秒），用于大面积视觉状态演变。 */
    const val DURATION_SLOW = 360

    /** Material Design 3 常规缓动曲线。 */
    val SmoothMd3Easing: Easing = FastOutSlowInEasing

    /** Material Design 3 强调减速缓动曲线，适合进场与页面位移。 */
    val EmphasizedEasing: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** 触觉按压缩放/透明度弹簧（干脆回弹，无拖沓震荡）。 */
    val TactilePressSpring: SpringSpec<Float> = spring(
        dampingRatio = 0.68f,
        stiffness = 800f
    )

    /** 触觉按压位移/线宽弹簧，与 [TactilePressSpring] 保持一致的手感。 */
    val TactilePressDpSpring: SpringSpec<Dp> = spring(
        dampingRatio = 0.68f,
        stiffness = 800f
    )

    /** 卡通印章/勾选徽章弹出弹簧（轻微过冲，强化盖章确认感）。 */
    val BouncyBadgeSpring: SpringSpec<Float> = spring(
        dampingRatio = 0.58f,
        stiffness = 520f
    )

    /** 列表项增删重排位移弹簧，供 `Modifier.animateItem` 复用。 */
    val SmoothPlacementSpring: SpringSpec<IntOffset> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    /**
     * 构造颜色动画规格。
     *
     * @param durationMillis 过渡时长（毫秒）。
     * @param reducedMotion 是否开启减弱动效（为 `true` 时直接返回 `snap()`）。
     * @return 可中断的颜色动画规格。
     */
    fun colorSpec(
        durationMillis: Int = DURATION_STANDARD,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Color> = if (reducedMotion) {
        snap()
    } else {
        tween(durationMillis = durationMillis, easing = SmoothMd3Easing)
    }

    /**
     * 构造浮点值动画规格（缩放、透明度、进度等）。
     *
     * @param durationMillis 过渡时长（毫秒）。
     * @param reducedMotion 是否开启减弱动效（为 `true` 时直接返回 `snap()`）。
     * @return 可中断的浮点动画规格。
     */
    fun floatSpec(
        durationMillis: Int = DURATION_STANDARD,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Float> = if (reducedMotion) {
        snap()
    } else {
        tween(durationMillis = durationMillis, easing = SmoothMd3Easing)
    }

    /**
     * 构造尺寸动画规格（描边宽度、内边距等）。
     *
     * @param durationMillis 过渡时长（毫秒）。
     * @param reducedMotion 是否开启减弱动效（为 `true` 时直接返回 `snap()`）。
     * @return 可中断的 `Dp` 动画规格。
     */
    fun dpSpec(
        durationMillis: Int = DURATION_FAST,
        reducedMotion: Boolean = false
    ): FiniteAnimationSpec<Dp> = if (reducedMotion) {
        snap()
    } else {
        tween(durationMillis = durationMillis, easing = SmoothMd3Easing)
    }

    /**
     * 子流程、向导步骤与选择器之间的方向性水平滑入滑出转场。
     *
     * @param forward `true` 表示前进（从右侧推入），`false` 表示返回（从左侧推回）。
     * @param reducedMotion 是否开启减弱动效。
     * @return 供 `AnimatedContent` 使用的 [ContentTransform]。
     */
    fun directionalHorizontalSlideSpec(
        forward: Boolean,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) {
            return EnterTransition.None togetherWith ExitTransition.None
        }
        val enterOffset: (Int) -> Int = if (forward) ({ it / 4 }) else ({ -it / 4 })
        val exitOffset: (Int) -> Int = if (forward) ({ -it / 6 }) else ({ it / 4 })
        return (slideInHorizontally(tween(DURATION_THEME, easing = EmphasizedEasing), enterOffset) +
            fadeIn(tween(DURATION_STANDARD, easing = SmoothMd3Easing))) togetherWith
            (slideOutHorizontally(tween(DURATION_STANDARD, easing = SmoothMd3Easing), exitOffset) +
                fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing)))
    }

    /**
     * 顶层导航标签之间的轻量方向性水平微移转场（偏移 `it / 10`，区别于深层子流程推入）。
     *
     * @param forward `true` 表示切向更靠右的标签，`false` 表示切向更靠左的标签。
     * @param reducedMotion 是否开启减弱动效。
     * @return 供 `AnimatedContent` 使用的 [ContentTransform]。
     */
    fun directionalTabSwitchSpec(
        forward: Boolean,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) {
            return EnterTransition.None togetherWith ExitTransition.None
        }
        val enterOffset: (Int) -> Int = if (forward) ({ it / 10 }) else ({ -it / 10 })
        val exitOffset: (Int) -> Int = if (forward) ({ -it / 10 }) else ({ it / 10 })
        return (slideInHorizontally(tween(DURATION_STANDARD, easing = EmphasizedEasing), enterOffset) +
            fadeIn(tween(DURATION_STANDARD, easing = SmoothMd3Easing))) togetherWith
            (slideOutHorizontally(tween(DURATION_FAST, easing = SmoothMd3Easing), exitOffset) +
                fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing)))
    }

    /**
     * 加载态、空态、错误态与内容区之间的柔和淡入淡出转场。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 供 `AnimatedContent` 使用的 [ContentTransform]。
     */
    fun contentFadeSpec(reducedMotion: Boolean = false): ContentTransform {
        if (reducedMotion) {
            return EnterTransition.None togetherWith ExitTransition.None
        }
        return fadeIn(tween(DURATION_STANDARD, easing = SmoothMd3Easing)) togetherWith
            fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing))
    }

    /**
     * 数量、体积、百分比、标题与状态文案的轻量垂直滚动淡入淡出转场。
     *
     * @param forward `true` 表示数值增大/流程前进（新值自下而上滚入），`false` 表示反向。
     * @param reducedMotion 是否开启减弱动效。
     * @return 供 `AnimatedContent` 使用的 [ContentTransform]。
     */
    fun metricTickerSpec(
        forward: Boolean = true,
        reducedMotion: Boolean = false
    ): ContentTransform {
        if (reducedMotion) {
            return EnterTransition.None togetherWith ExitTransition.None
        }
        val enterOffset: (Int) -> Int = if (forward) ({ it / 3 }) else ({ -it / 3 })
        val exitOffset: (Int) -> Int = if (forward) ({ -it / 3 }) else ({ it / 3 })
        return (slideInVertically(tween(DURATION_STANDARD, easing = EmphasizedEasing), enterOffset) +
            fadeIn(tween(DURATION_FAST, easing = SmoothMd3Easing))) togetherWith
            (slideOutVertically(tween(DURATION_FAST, easing = SmoothMd3Easing), exitOffset) +
                fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing)))
    }

    /**
     * 折叠面板与提示卡片展开进场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 垂直展开并淡入的 [EnterTransition]。
     */
    fun expandCollapseEnter(reducedMotion: Boolean = false): EnterTransition = if (reducedMotion) {
        EnterTransition.None
    } else {
        expandVertically(tween(DURATION_STANDARD, easing = EmphasizedEasing)) +
            fadeIn(tween(DURATION_STANDARD, easing = SmoothMd3Easing))
    }

    /**
     * 折叠面板与提示卡片收起退场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 垂直收起并淡出的 [ExitTransition]。
     */
    fun expandCollapseExit(reducedMotion: Boolean = false): ExitTransition = if (reducedMotion) {
        ExitTransition.None
    } else {
        shrinkVertically(tween(DURATION_STANDARD, easing = SmoothMd3Easing)) +
            fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing))
    }

    /**
     * 徽章、勾选标记与印章弹入进场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 带轻微弹簧过冲缩放并淡入的 [EnterTransition]。
     */
    fun badgePopEnter(reducedMotion: Boolean = false): EnterTransition = if (reducedMotion) {
        EnterTransition.None
    } else {
        scaleIn(animationSpec = BouncyBadgeSpring, initialScale = 0.6f) +
            fadeIn(tween(DURATION_FAST, easing = SmoothMd3Easing))
    }

    /**
     * 徽章、勾选标记与印章缩回退场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 轻微缩小并淡出的 [ExitTransition]。
     */
    fun badgePopExit(reducedMotion: Boolean = false): ExitTransition = if (reducedMotion) {
        ExitTransition.None
    } else {
        scaleOut(tween(DURATION_FAST, easing = SmoothMd3Easing), targetScale = 0.7f) +
            fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing))
    }

    /**
     * 弹层、全屏扫码层与根视图切换的淡入微缩放进场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 淡入并从 `0.96f` 放大至 `1f` 的 [EnterTransition]。
     */
    fun overlayFadeScaleEnter(reducedMotion: Boolean = false): EnterTransition = if (reducedMotion) {
        EnterTransition.None
    } else {
        fadeIn(tween(DURATION_STANDARD, easing = EmphasizedEasing)) +
            scaleIn(tween(DURATION_STANDARD, easing = EmphasizedEasing), initialScale = 0.96f)
    }

    /**
     * 弹层、全屏扫码层与根视图切换的淡出微缩放退场效果。
     *
     * @param reducedMotion 是否开启减弱动效。
     * @return 淡出并轻微缩小至 `0.96f` 的 [ExitTransition]。
     */
    fun overlayFadeScaleExit(reducedMotion: Boolean = false): ExitTransition = if (reducedMotion) {
        ExitTransition.None
    } else {
        fadeOut(tween(DURATION_FAST, easing = SmoothMd3Easing)) +
            scaleOut(tween(DURATION_FAST, easing = SmoothMd3Easing), targetScale = 0.96f)
    }
}

/**
 * 读取系统是否启用了减弱动效（关闭了动画或将动画时长缩放设为 0）。
 *
 * 优先复用顶层 [CrateBackupTheme] 注入的 [LocalReducedMotionEnabled]，避免子组件重复注册系统监听；
 * 若处于独立预览或脱离主题的测试树中，则自动回退为本地安全监听。
 *
 * @return 当前系统是否应减弱或跳过过渡动画。
 */
@Composable
fun rememberReducedMotionEnabled(): Boolean {
    val provided = LocalReducedMotionEnabled.current
    if (provided != null) {
        return provided
    }
    return rememberSystemReducedMotionEnabled()
}

/**
 * 监听系统动画开关与 `ANIMATOR_DURATION_SCALE` 设置变化，兼容预览模式与 JVM 单测环境。
 *
 * @return 系统当前是否处于减弱动效状态。
 */
@Composable
internal fun rememberSystemReducedMotionEnabled(): Boolean {
    // 预览模式下始终渲染完整动画预览，避免设计器默认环境误判为关闭动画。
    if (LocalInspectionMode.current) {
        return false
    }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var reducedMotion by remember(context) {
        mutableStateOf(readSystemReducedMotion(context))
    }

    DisposableEffect(context, lifecycleOwner) {
        val resolver = runCatching { context.contentResolver }.getOrNull()
        val scaleUri = runCatching {
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        }.getOrNull()

        // JVM 单元测试环境下 Main Looper 可能不可用，创建与注册均需安全降级。
        val observer = if (resolver != null && scaleUri != null) {
            runCatching {
                val mainLooper = Looper.getMainLooper() ?: return@runCatching null
                val contentObserver = object : ContentObserver(Handler(mainLooper)) {
                    override fun onChange(selfChange: Boolean) {
                        reducedMotion = readSystemReducedMotion(context)
                    }
                }
                resolver.registerContentObserver(scaleUri, false, contentObserver)
                contentObserver
            }.getOrNull()
        } else {
            null
        }

        // 部分定制 ROM 仅在返回前台后刷新 ValueAnimator.areAnimatorsEnabled()，ON_RESUME 兜底复核。
        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                reducedMotion = readSystemReducedMotion(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            if (observer != null && resolver != null) {
                runCatching { resolver.unregisterContentObserver(observer) }
            }
        }
    }

    return reducedMotion
}

/**
 * 安全读取当前 Android 系统的动画禁用状态与时长缩放系数。
 *
 * @param context Android 上下文。
 * @return 若全局动画被关闭或时长缩放不大于 0 则返回 `true`。
 */
private fun readSystemReducedMotion(context: Context): Boolean {
    val animatorsDisabled = runCatching { !ValueAnimator.areAnimatorsEnabled() }.getOrDefault(false)
    if (animatorsDisabled) {
        return true
    }
    val durationScale = runCatching {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
    }.getOrDefault(1f)
    return durationScale <= 0f
}
