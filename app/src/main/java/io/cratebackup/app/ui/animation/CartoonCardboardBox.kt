package io.cratebackup.app.ui.animation

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import io.cratebackup.app.ui.theme.CrateColors
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 卡通瓦楞纸箱表情状态枚举，随备份流水线阶段呈现拟人化情绪反馈。
 */
enum class BoxMood {
    /** 空闲待机：柔和微笑并周期性眨眼。 */
    IDLE,

    /** 扫描与切片中：眼睛亮晶晶看向左上方的亚克力方块。 */
    EXCITED_WATCHING,

    /** 接住亚克力方块瞬间：张大嘴准备接住或挤压眯眼 `>_<`。 */
    CATCH_SQUASH,

    /** 封箱胶带与印章阶段：骄傲眨单眼 `^_~`。 */
    SEALED_WINK,

    /** 传送带发运冲刺：元气满满向前加速。 */
    DISPATCH_ZOOM,

    /** 质检 X 光扫描中：专注好奇的检测眼神。 */
    XRAY_INSPECT,

    /** 质检发现损坏：警示 `×_×` 表情并触发红章分流。 */
    CORRUPTED_ALERT
}

/**
 * 2.5D 等轴测卡通瓦楞纸箱渲染参数快照。
 *
 * @property originX 纸箱底面后角投影基准 X。
 * @property originY 纸箱底面后角投影基准 Y。
 * @property boxUnit 纸箱 1 单位像素尺寸（纸箱逻辑尺寸为 2.0×2.0×1.62）。
 * @property scaleX 挤压/拉伸水平缩放系数（冲击时变宽 >1.0）。
 * @property scaleY 挤压/拉伸垂直缩放系数（冲击时压扁 <1.0）。
 * @property backFlapsClose 后两片折耳闭合进度（`0f` 敞开，`1f` 完全合拢）。
 * @property frontFlapsClose 前两片折耳闭合进度（`0f` 敞开，`1f` 完全合拢）。
 * @property tapeProgress 琥珀色封箱胶带拉合进度（`0f..1f`）。
 * @property tapeSparkle 封箱瞬间星光爆发强度（`0f..1f`）。
 * @property stampProgress BLAKE3 验签印章或损坏警示章盖下进度（`0f..1f`）。
 * @property mood 当前纸箱拟人化表情。
 * @property blinkAmount 眨眼闭合比例（`0f` 睁眼，`1f` 闭眼）。
 * @property dispatchSpeedFactor 发运速度线与尘烟强度（`0f..1f`）。
 * @property stampIsCorrupted 是否绘制红色「CORRUPTED」警示章（`false` 为绿色「VERIFIED」章）。
 * @property xrayAlpha X 光透视半透明强度（`0f` 为实体瓦楞纸箱，`1f` 为蓝青色半透明透视壳体）。
 * @property isMiniFastLane 是否为 `<100MB` 快车道轻量迷你纸箱（省略细节面单与表情，保持清晰锐利）。
 */
data class CardboardBoxPose(
    val originX: Float,
    val originY: Float,
    val boxUnit: Float,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val backFlapsClose: Float = 0f,
    val frontFlapsClose: Float = 0f,
    val tapeProgress: Float = 0f,
    val tapeSparkle: Float = 0f,
    val stampProgress: Float = 0f,
    val mood: BoxMood = BoxMood.IDLE,
    val blinkAmount: Float = 0f,
    val dispatchSpeedFactor: Float = 0f,
    val stampIsCorrupted: Boolean = false,
    val xrayAlpha: Float = 0f,
    val isMiniFastLane: Boolean = false
)

/**
 * 2.5D 等轴测卡通瓦楞纸箱与工坊传送带渲染器（零分配绘制）。
 *
 * 将纸箱拆分为「后层（内腔 + 后折耳）」与「前层（前壁 + 表情 + 标签 + 前折耳 + 胶带 + 印章）」，
 * 以便主舞台在两层之间插入正在落入箱内的 4×4×4 亚克力像素立方体，实现真实的遮挡纵深感。
 */
object CartoonCardboardBoxRenderer {
    /** 纸箱逻辑底边宽度。 */
    private const val W = 2.0f

    /** 纸箱逻辑高度。 */
    private const val H = 1.62f

    /** 折耳逻辑长度（合拢时正好覆盖半箱宽度）。 */
    private const val FLAP_LEN = 1.02f

    /**
     * 绘制工坊底部的卡通传送带（含滚动斜纹、多个均匀分布的旋转金属滚轮、支撑架与粗墨线描边）。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param beltLeft 传送带左端 X。
     * @param beltRight 传送带右端 X。
     * @param beltCenterY 传送带中心 Y。
     * @param beltHeight 传送带厚度（像素）。
     * @param scrollOffsetPx 传送带滚动位移（像素）。
     * @param rollerCount 传送带内置旋转滚轮数量（默认 `5` 个，小轨道可传 `2` 或 `3`）。
     * @param stripeColor 滚动斜纹高亮色（默认琥珀色，质检模式可传青蓝色）。
     */
    fun drawConveyorBelt(
        drawScope: DrawScope,
        beltLeft: Float,
        beltRight: Float,
        beltCenterY: Float,
        beltHeight: Float,
        scrollOffsetPx: Float,
        rollerCount: Int = 5,
        stripeColor: Color = CrateColors.TapeAmber
    ) {
        val width = (beltRight - beltLeft).coerceAtLeast(40f)
        val top = beltCenterY - beltHeight * 0.5f
        val radius = beltHeight * 0.5f

        // 传送带下方工业支撑脚架（仅在较宽的主线传送带上绘制）。
        if (width > 180f && rollerCount >= 4) {
            val legTop = top + beltHeight - 2f
            val legBottom = legTop + beltHeight * 0.62f
            val legOffsets = 4
            for (i in 0 until legOffsets) {
                val lx = beltLeft + width * (0.14f + i * 0.24f)
                drawScope.drawLine(
                    color = CrateColors.ConveyorMetal,
                    start = Offset(lx, legTop),
                    end = Offset(lx, legBottom),
                    strokeWidth = 6f,
                    cap = StrokeCap.Round
                )
                drawScope.drawLine(
                    color = CrateColors.InkOutline,
                    start = Offset(lx - 6f, legBottom),
                    end = Offset(lx + 6f, legBottom),
                    strokeWidth = 3f,
                    cap = StrokeCap.Round
                )
            }
        }

        // 传送带底部投射阴影。
        drawScope.drawRoundRect(
            color = CrateColors.InkOutline.copy(alpha = 0.16f),
            topLeft = Offset(beltLeft + 4f, top + 6f),
            size = Size(width, beltHeight),
            cornerRadius = CornerRadius(radius, radius)
        )

        // 橡胶传送带主体。
        drawScope.drawRoundRect(
            color = CrateColors.ConveyorDark,
            topLeft = Offset(beltLeft, top),
            size = Size(width, beltHeight),
            cornerRadius = CornerRadius(radius, radius)
        )

        // 上半部高光带。
        drawScope.drawRoundRect(
            color = CrateColors.ConveyorMetal.copy(alpha = 0.55f),
            topLeft = Offset(beltLeft + radius * 0.4f, top + 3f),
            size = Size((width - radius * 0.8f).coerceAtLeast(10f), beltHeight * 0.34f),
            cornerRadius = CornerRadius(radius * 0.5f, radius * 0.5f)
        )

        // 滚动方向斜条纹。
        val spacing = 22f
        val phase = ((scrollOffsetPx % spacing) + spacing) % spacing
        var x = beltLeft + radius + phase
        while (x < beltRight - radius) {
            drawScope.drawLine(
                color = stripeColor.copy(alpha = 0.58f),
                start = Offset(x - 4f, top + 4f),
                end = Offset(x + 4f, top + beltHeight - 4f),
                strokeWidth = 3f,
                cap = StrokeCap.Round
            )
            x += spacing
        }

        // 均匀分布的多个旋转金属滚轮。
        val safeRollers = rollerCount.coerceIn(2, 7)
        val rollerRadius = beltHeight * 0.34f
        val startX = beltLeft + radius
        val endX = beltRight - radius
        val span = (endX - startX).coerceAtLeast(1f)
        for (i in 0 until safeRollers) {
            val rx = startX + span * (i.toFloat() / (safeRollers - 1).toFloat())
            drawRollerWheel(drawScope, Offset(rx, beltCenterY), rollerRadius, scrollOffsetPx)
        }

        // 粗墨线描边。
        drawScope.drawRoundRect(
            color = CrateColors.InkOutline,
            topLeft = Offset(beltLeft, top),
            size = Size(width, beltHeight),
            cornerRadius = CornerRadius(radius, radius),
            style = Stroke(width = if (rollerCount >= 4) 3.0f else 2.2f)
        )
    }

    /**
     * 绘制传送带两端的旋转金属滚筒。
     */
    private fun drawRollerWheel(
        drawScope: DrawScope,
        center: Offset,
        radius: Float,
        scrollOffsetPx: Float
    ) {
        drawScope.drawCircle(
            color = CrateColors.KraftPaperDeep,
            radius = radius,
            center = center
        )
        drawScope.drawCircle(
            color = CrateColors.InkOutline,
            radius = radius,
            center = center,
            style = Stroke(width = 2.4f)
        )
        val angle = scrollOffsetPx * 0.08f
        val dx = cos(angle) * radius * 0.65f
        val dy = sin(angle) * radius * 0.65f
        drawScope.drawLine(
            color = CrateColors.InkOutline,
            start = Offset(center.x - dx, center.y - dy),
            end = Offset(center.x + dx, center.y + dy),
            strokeWidth = 2f,
            cap = StrokeCap.Round
        )
    }

    /**
     * 绘制纸箱后层：底面阴影、纸箱深色内腔与后侧两片可折叠箱盖。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param pose 纸箱当前姿态。
     * @param scratch 零分配绘制缓冲区。
     */
    fun drawBoxBackLayer(
        drawScope: DrawScope,
        pose: CardboardBoxPose,
        scratch: IsoDrawScratch
    ) {
        val pivot = computeBoxBottomCenter(pose, scratch)
        drawScope.withTransform({
            scale(scaleX = pose.scaleX, scaleY = pose.scaleY, pivot = pivot)
        }) {
            val u = pose.boxUnit
            val ox = pose.originX
            val oy = pose.originY

            // 纸箱落在传送带上的柔和椭圆投影。
            drawOval(
                color = CrateColors.InkOutline.copy(alpha = 0.22f),
                topLeft = Offset(pivot.x - u * 1.95f, pivot.y - u * 0.36f),
                size = Size(u * 3.9f, u * 0.85f)
            )

            // 内腔左后壁 (x: 0..W, y=0, z: 0..H)。
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = 0f, y0 = 0f, z0 = 0f,
                x1 = W, y1 = 0f, z1 = 0f,
                x2 = W, y2 = 0f, z2 = H,
                x3 = 0f, y3 = 0f, z3 = H,
                fill = CrateColors.CardboardInner,
                stroke = CrateColors.InkOutline,
                strokeWidth = 2.6f,
                scratch = scratch
            )

            // 内腔右后壁 (x=0, y: 0..W, z: 0..H)。
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = 0f, y0 = 0f, z0 = 0f,
                x1 = 0f, y1 = W, z1 = 0f,
                x2 = 0f, y2 = W, z2 = H,
                x3 = 0f, y3 = 0f, z3 = H,
                fill = IsometricMath.darken(CrateColors.CardboardDark, 0.16f),
                stroke = CrateColors.InkOutline,
                strokeWidth = 2.6f,
                scratch = scratch
            )

            // 后左折耳（沿边 y=0, z=H 铰接，从敞开外翻过渡到水平盖平）。
            val backAngle = (-0.65f + 0.65f * pose.backFlapsClose) * PI.toFloat() // -117° -> 0°
            val dyBack = cos(backAngle) * FLAP_LEN
            val dzBack = sin(backAngle) * FLAP_LEN
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = 0f, y0 = 0f, z0 = H,
                x1 = W, y1 = 0f, z1 = H,
                x2 = W, y2 = dyBack, z2 = H - dzBack,
                x3 = 0f, y3 = dyBack, z3 = H - dzBack,
                fill = CrateColors.CardboardLight,
                stroke = CrateColors.InkOutline,
                strokeWidth = 2.8f,
                scratch = scratch
            )

            // 后右折耳（沿边 x=0, z=H 铰接）。
            val dxBack = cos(backAngle) * FLAP_LEN
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = 0f, y0 = 0f, z0 = H,
                x1 = 0f, y1 = W, z1 = H,
                x2 = dxBack, y2 = W, z2 = H - dzBack,
                x3 = dxBack, y3 = 0f, z3 = H - dzBack,
                fill = CrateColors.CardboardMid,
                stroke = CrateColors.InkOutline,
                strokeWidth = 2.8f,
                scratch = scratch
            )
        }
    }

    /**
     * 绘制纸箱前层：前左/前右瓦楞纸箱壁、可爱表情、快递标签、前两片折耳、封箱胶带、
     * BLAKE3 验签印章与发运速度线/尘烟。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param pose 纸箱当前姿态。
     * @param scratch 零分配绘制缓冲区。
     */
    fun drawBoxFrontLayer(
        drawScope: DrawScope,
        pose: CardboardBoxPose,
        scratch: IsoDrawScratch
    ) {
        val pivot = computeBoxBottomCenter(pose, scratch)

        // 发运时的速度线与尘烟绘制在纸箱后侧左方。
        if (pose.dispatchSpeedFactor > 0.02f) {
            drawDispatchEffects(drawScope, pose, pivot)
        }

        drawScope.withTransform({
            scale(scaleX = pose.scaleX, scaleY = pose.scaleY, pivot = pivot)
        }) {
            val u = pose.boxUnit
            val ox = pose.originX
            val oy = pose.originY
            val xray = pose.xrayAlpha.coerceIn(0f, 1f)
            val wallAlpha = 1f - 0.68f * xray
            val outlineColor = if (xray > 0.25f) {
                CrateColors.LaserCyan.copy(alpha = 0.88f)
            } else {
                CrateColors.InkOutline
            }
            val wallStroke = if (pose.isMiniFastLane) 2.0f else 3.2f

            // 前左外壁 (x=W, y: 0..W, z: 0..H) —— 明亮牛皮纸正面（X 光透视时半透明呈现内部体素）。
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = W, y0 = 0f, z0 = 0f,
                x1 = W, y1 = W, z1 = 0f,
                x2 = W, y2 = W, z2 = H,
                x3 = W, y3 = 0f, z3 = H,
                fill = if (xray > 0.1f) {
                    CrateColors.AcrylicCyan.copy(alpha = 0.22f * xray + 0.18f * wallAlpha)
                } else {
                    CrateColors.CardboardLight.copy(alpha = wallAlpha)
                },
                stroke = outlineColor,
                strokeWidth = wallStroke,
                scratch = scratch
            )

            // 前右外壁 (x: 0..W, y=W, z: 0..H) —— 阴影侧壁（承载快递条码贴纸与印章）。
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = W, y0 = W, z0 = 0f,
                x1 = 0f, y1 = W, z1 = 0f,
                x2 = 0f, y2 = W, z2 = H,
                x3 = W, y3 = W, z3 = H,
                fill = if (xray > 0.1f) {
                    CrateColors.LaserCyan.copy(alpha = 0.16f * xray + 0.14f * wallAlpha)
                } else {
                    CrateColors.CardboardMid.copy(alpha = wallAlpha)
                },
                stroke = outlineColor,
                strokeWidth = wallStroke,
                scratch = scratch
            )

            if (!pose.isMiniFastLane && xray < 0.6f) {
                // 纸箱底部柔和瓦楞装饰纹理线条。
                IsometricMath.project(W, 0.15f, 0.22f, ox, oy, u, u, scratch.pt)
                val l0 = Offset(scratch.pt[0], scratch.pt[1])
                IsometricMath.project(W, W - 0.15f, 0.22f, ox, oy, u, u, scratch.pt)
                val l1 = Offset(scratch.pt[0], scratch.pt[1])
                drawLine(
                    color = CrateColors.CardboardDark.copy(alpha = 0.45f * wallAlpha),
                    start = l0,
                    end = l1,
                    strokeWidth = 2.0f,
                    cap = StrokeCap.Round
                )

                // 绘制前左壁的萌系纸箱表情。
                drawKawaiiFace(this, pose, scratch)

                // 绘制前右壁的快递单贴纸与条形码。
                drawShippingLabel(this, ox, oy, u, scratch)
            }

            // 前左折耳（沿边 y=W, z=H 铰接，从外翻敞开过渡到向内盖平）。
            val frontAngle = (-0.68f + 0.68f * pose.frontFlapsClose) * PI.toFloat()
            val dyFront = W - cos(frontAngle) * FLAP_LEN
            val dzFront = sin(frontAngle) * FLAP_LEN
            val flapStroke = if (pose.isMiniFastLane) 1.8f else 2.8f
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = 0f, y0 = W, z0 = H,
                x1 = W, y1 = W, z1 = H,
                x2 = W, y2 = dyFront, z2 = H - dzFront,
                x3 = 0f, y3 = dyFront, z3 = H - dzFront,
                fill = CrateColors.CardboardLight.copy(alpha = wallAlpha),
                stroke = outlineColor,
                strokeWidth = flapStroke,
                scratch = scratch
            )

            // 前右折耳（沿边 x=W, z=H 铰接）。
            val dxFront = W - cos(frontAngle) * FLAP_LEN
            drawIsoQuad(
                drawScope = this,
                ox = ox, oy = oy, u = u,
                x0 = W, y0 = 0f, z0 = H,
                x1 = W, y1 = W, z1 = H,
                x2 = dxFront, y2 = W, z2 = H - dzFront,
                x3 = dxFront, y3 = 0f, z3 = H - dzFront,
                fill = IsometricMath.lighten(CrateColors.CardboardMid, 0.08f, alpha = wallAlpha),
                stroke = outlineColor,
                strokeWidth = flapStroke,
                scratch = scratch
            )

            // 封箱琥珀色胶带沿顶缝拉合。
            if (pose.tapeProgress > 0.01f) {
                drawPackingTape(this, ox, oy, u, pose.tapeProgress, pose.tapeSparkle, scratch)
            }

            // BLAKE3 验签绿色印章或损坏红色警示章盖章动效。
            if (pose.stampProgress > 0.01f) {
                if (pose.stampIsCorrupted) {
                    drawCorruptedStamp(this, ox, oy, u, pose.stampProgress, scratch)
                } else {
                    drawVerifiedStamp(this, ox, oy, u, pose.stampProgress, scratch)
                }
            }
        }
    }

    /**
     * 绘制前左外壁上的拟人化可爱纸箱表情。
     */
    private fun drawKawaiiFace(
        drawScope: DrawScope,
        pose: CardboardBoxPose,
        scratch: IsoDrawScratch
    ) {
        val u = pose.boxUnit
        val ox = pose.originX
        val oy = pose.originY

        IsometricMath.project(W, 0.62f, H * 0.56f, ox, oy, u, u, scratch.pt)
        val leftEye = Offset(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(W, 1.38f, H * 0.56f, ox, oy, u, u, scratch.pt)
        val rightEye = Offset(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(W, 1.0f, H * 0.36f, ox, oy, u, u, scratch.pt)
        val mouth = Offset(scratch.pt[0], scratch.pt[1])

        // 珊瑚粉小腮红。
        val cheekRadius = u * 0.16f
        drawScope.drawCircle(
            color = CrateColors.AcrylicCoral.copy(alpha = 0.45f),
            radius = cheekRadius,
            center = Offset(leftEye.x - u * 0.14f, leftEye.y + u * 0.22f)
        )
        drawScope.drawCircle(
            color = CrateColors.AcrylicCoral.copy(alpha = 0.45f),
            radius = cheekRadius,
            center = Offset(rightEye.x + u * 0.14f, rightEye.y + u * 0.22f)
        )

        val eyeRadius = u * 0.14f
        when (pose.mood) {
            BoxMood.CATCH_SQUASH -> {
                // `>` `<` 开心挤压眯眼。
                drawChevronEye(drawScope, leftEye, eyeRadius, pointingRight = true)
                drawChevronEye(drawScope, rightEye, eyeRadius, pointingRight = false)
                // 开心大笑半圆嘴。
                drawScope.drawCircle(
                    color = CrateColors.InkOutline,
                    radius = u * 0.14f,
                    center = mouth
                )
            }

            BoxMood.SEALED_WINK -> {
                // 左眼圆亮，右眼俏皮弯月眨眼 `^_~`。
                drawSparkleEye(drawScope, leftEye, eyeRadius, lookOffset = Offset.Zero)
                drawScope.drawLine(
                    color = CrateColors.InkOutline,
                    start = Offset(rightEye.x - eyeRadius, rightEye.y),
                    end = Offset(rightEye.x + eyeRadius, rightEye.y - eyeRadius * 0.3f),
                    strokeWidth = 3.0f,
                    cap = StrokeCap.Round
                )
                drawSmileArc(drawScope, mouth, u * 0.18f)
            }

            BoxMood.EXCITED_WATCHING -> {
                // 眼睛看向左上方正在组装的亚克力立方体。
                val look = Offset(-eyeRadius * 0.25f, -eyeRadius * 0.25f)
                drawSparkleEye(drawScope, leftEye, eyeRadius * 1.15f, lookOffset = look)
                drawSparkleEye(drawScope, rightEye, eyeRadius * 1.15f, lookOffset = look)
                // 期待的小 "o" 嘴。
                drawScope.drawCircle(
                    color = CrateColors.InkOutline,
                    radius = u * 0.10f,
                    center = mouth,
                    style = Stroke(width = 2.6f)
                )
            }

            BoxMood.DISPATCH_ZOOM -> {
                // 元气冲刺眼 + 开心笑容。
                drawSparkleEye(drawScope, leftEye, eyeRadius * 1.1f, lookOffset = Offset(eyeRadius * 0.25f, 0f))
                drawSparkleEye(drawScope, rightEye, eyeRadius * 1.1f, lookOffset = Offset(eyeRadius * 0.25f, 0f))
                drawSmileArc(drawScope, mouth, u * 0.22f)
            }

            BoxMood.XRAY_INSPECT -> {
                // 专注扫描眼神 + 冷静小直线嘴。
                drawSparkleEye(drawScope, leftEye, eyeRadius * 1.05f, lookOffset = Offset(0f, -eyeRadius * 0.18f))
                drawSparkleEye(drawScope, rightEye, eyeRadius * 1.05f, lookOffset = Offset(0f, -eyeRadius * 0.18f))
                drawScope.drawLine(
                    color = CrateColors.InkOutline,
                    start = Offset(mouth.x - u * 0.12f, mouth.y),
                    end = Offset(mouth.x + u * 0.12f, mouth.y),
                    strokeWidth = 2.6f,
                    cap = StrokeCap.Round
                )
            }

            BoxMood.CORRUPTED_ALERT -> {
                // 损坏警示 `×` `×` 眼与波浪紧张嘴。
                drawCrossEye(drawScope, leftEye, eyeRadius * 0.9f)
                drawCrossEye(drawScope, rightEye, eyeRadius * 0.9f)
                drawScope.drawCircle(
                    color = CrateColors.DangerRed,
                    radius = u * 0.11f,
                    center = mouth,
                    style = Stroke(width = 2.8f)
                )
            }

            BoxMood.IDLE -> {
                if (pose.blinkAmount > 0.5f) {
                    drawScope.drawLine(
                        color = CrateColors.InkOutline,
                        start = Offset(leftEye.x - eyeRadius, leftEye.y),
                        end = Offset(leftEye.x + eyeRadius, leftEye.y),
                        strokeWidth = 3f,
                        cap = StrokeCap.Round
                    )
                    drawScope.drawLine(
                        color = CrateColors.InkOutline,
                        start = Offset(rightEye.x - eyeRadius, rightEye.y),
                        end = Offset(rightEye.x + eyeRadius, rightEye.y),
                        strokeWidth = 3f,
                        cap = StrokeCap.Round
                    )
                } else {
                    drawSparkleEye(drawScope, leftEye, eyeRadius, lookOffset = Offset.Zero)
                    drawSparkleEye(drawScope, rightEye, eyeRadius, lookOffset = Offset.Zero)
                }
                drawSmileArc(drawScope, mouth, u * 0.16f)
            }
        }
    }

    /**
     * 绘制带高光星点的圆眼。
     */
    private fun drawSparkleEye(
        drawScope: DrawScope,
        center: Offset,
        radius: Float,
        lookOffset: Offset
    ) {
        drawScope.drawCircle(
            color = CrateColors.InkOutline,
            radius = radius,
            center = center
        )
        drawScope.drawCircle(
            color = Color.White,
            radius = radius * 0.38f,
            center = Offset(
                center.x - radius * 0.26f + lookOffset.x,
                center.y - radius * 0.28f + lookOffset.y
            )
        )
    }

    /**
     * 绘制 `>` 或 `<` 挤压眯眼。
     */
    private fun drawChevronEye(
        drawScope: DrawScope,
        center: Offset,
        radius: Float,
        pointingRight: Boolean
    ) {
        val dir = if (pointingRight) 1f else -1f
        drawScope.drawLine(
            color = CrateColors.InkOutline,
            start = Offset(center.x - dir * radius, center.y - radius * 0.6f),
            end = Offset(center.x + dir * radius * 0.8f, center.y),
            strokeWidth = 3.0f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = CrateColors.InkOutline,
            start = Offset(center.x + dir * radius * 0.8f, center.y),
            end = Offset(center.x - dir * radius, center.y + radius * 0.6f),
            strokeWidth = 3.0f,
            cap = StrokeCap.Round
        )
    }

    /**
     * 绘制损坏警示态的 `×` 眼睛。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param center 眼睛中心屏幕坐标。
     * @param radius 叉号半宽半径。
     */
    private fun drawCrossEye(
        drawScope: DrawScope,
        center: Offset,
        radius: Float
    ) {
        drawScope.drawLine(
            color = CrateColors.DangerRed,
            start = Offset(center.x - radius, center.y - radius),
            end = Offset(center.x + radius, center.y + radius),
            strokeWidth = 3.0f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = CrateColors.DangerRed,
            start = Offset(center.x + radius, center.y - radius),
            end = Offset(center.x - radius, center.y + radius),
            strokeWidth = 3.0f,
            cap = StrokeCap.Round
        )
    }

    /**
     * 绘制简单俏皮的微笑弧线。
     */
    private fun drawSmileArc(drawScope: DrawScope, center: Offset, width: Float) {
        drawScope.drawLine(
            color = CrateColors.InkOutline,
            start = Offset(center.x - width * 0.65f, center.y - width * 0.1f),
            end = Offset(center.x, center.y + width * 0.35f),
            strokeWidth = 2.8f,
            cap = StrokeCap.Round
        )
        drawScope.drawLine(
            color = CrateColors.InkOutline,
            start = Offset(center.x, center.y + width * 0.35f),
            end = Offset(center.x + width * 0.65f, center.y - width * 0.1f),
            strokeWidth = 2.8f,
            cap = StrokeCap.Round
        )
    }

    /**
     * 绘制前右外壁上的白色快递面单贴纸与模拟条形码。
     */
    private fun drawShippingLabel(
        drawScope: DrawScope,
        ox: Float,
        oy: Float,
        u: Float,
        scratch: IsoDrawScratch
    ) {
        drawIsoQuad(
            drawScope = drawScope,
            ox = ox, oy = oy, u = u,
            x0 = 1.45f, y0 = W, z0 = 0.62f,
            x1 = 0.45f, y1 = W, z1 = 0.62f,
            x2 = 0.45f, y2 = W, z2 = 1.24f,
            x3 = 1.45f, y3 = W, z3 = 1.24f,
            fill = CrateColors.CreamCard,
            stroke = CrateColors.InkOutline,
            strokeWidth = 1.8f,
            scratch = scratch
        )

        // 贴纸内的两条模拟条码线。
        for (row in 0..2) {
            val zLine = 0.78f + row * 0.14f
            IsometricMath.project(1.30f, W, zLine, ox, oy, u, u, scratch.pt)
            val s = Offset(scratch.pt[0], scratch.pt[1])
            IsometricMath.project(0.62f, W, zLine, ox, oy, u, u, scratch.pt)
            val e = Offset(scratch.pt[0], scratch.pt[1])
            drawScope.drawLine(
                color = if (row == 2) CrateColors.CardboardDark else CrateColors.InkOutline,
                start = s,
                end = e,
                strokeWidth = if (row == 0) 2.2f else 1.5f,
                cap = StrokeCap.Round
            )
        }
    }

    /**
     * 绘制沿顶面中缝拉合的琥珀色封箱胶带与封口星光闪烁。
     */
    private fun drawPackingTape(
        drawScope: DrawScope,
        ox: Float,
        oy: Float,
        u: Float,
        tapeProgress: Float,
        sparkle: Float,
        scratch: IsoDrawScratch
    ) {
        val len = W * tapeProgress.coerceIn(0f, 1f)
        val halfW = 0.22f
        val mid = W * 0.5f

        drawIsoQuad(
            drawScope = drawScope,
            ox = ox, oy = oy, u = u,
            x0 = 0f, y0 = mid - halfW, z0 = H + 0.02f,
            x1 = len, y1 = mid - halfW, z1 = H + 0.02f,
            x2 = len, y2 = mid + halfW, z2 = H + 0.02f,
            x3 = 0f, y3 = mid + halfW, z3 = H + 0.02f,
            fill = CrateColors.TapeAmber,
            stroke = CrateColors.InkOutline,
            strokeWidth = 2.0f,
            scratch = scratch
        )

        // 胶带封口星光爆发。
        if (sparkle > 0.05f) {
            IsometricMath.project(len, mid, H + 0.08f, ox, oy, u, u, scratch.pt)
            val cx = scratch.pt[0]
            val cy = scratch.pt[1]
            val ray = u * 0.52f * sparkle
            for (k in 0 until 6) {
                val angle = k * (PI.toFloat() / 3f) + sparkle * 0.8f
                val ex = cx + cos(angle) * ray
                val ey = cy + sin(angle) * ray
                drawScope.drawLine(
                    color = Color.White.copy(alpha = sparkle.coerceIn(0f, 1f)),
                    start = Offset(cx, cy),
                    end = Offset(ex, ey),
                    strokeWidth = 2.8f,
                    cap = StrokeCap.Round
                )
            }
        }
    }

    /**
     * 绘制盖在纸箱右侧壁上的绿色 BLAKE3 校验印章（带冲击缩放与扩散波纹）。
     */
    private fun drawVerifiedStamp(
        drawScope: DrawScope,
        ox: Float,
        oy: Float,
        u: Float,
        stampProgress: Float,
        scratch: IsoDrawScratch
    ) {
        IsometricMath.project(0.95f, W, 0.36f, ox, oy, u, u, scratch.pt)
        val center = Offset(scratch.pt[0], scratch.pt[1])
        val pop = IsometricMath.easeOutBack(stampProgress, overshoot = 2.2f)
        val radius = u * 0.34f * pop.coerceAtLeast(0.2f)

        // 冲击扩散波纹圆环。
        if (stampProgress < 0.85f) {
            val ringAlpha = (1f - stampProgress / 0.85f) * 0.55f
            drawScope.drawCircle(
                color = CrateColors.StampGreen.copy(alpha = ringAlpha),
                radius = u * (0.38f + stampProgress * 0.55f),
                center = center,
                style = Stroke(width = 2.2f)
            )
        }

        // 印章底圆与双描边。
        drawScope.drawCircle(
            color = CrateColors.StampGreenLight,
            radius = radius,
            center = center
        )
        drawScope.drawCircle(
            color = CrateColors.StampGreen,
            radius = radius,
            center = center,
            style = Stroke(width = 3.0f)
        )

        // 印章内部对勾符号 `✓`。
        val path = scratch.pathB
        path.reset()
        path.moveTo(center.x - radius * 0.42f, center.y + radius * 0.02f)
        path.lineTo(center.x - radius * 0.08f, center.y + radius * 0.36f)
        path.lineTo(center.x + radius * 0.46f, center.y - radius * 0.30f)
        drawScope.drawPath(
            path = path,
            color = CrateColors.StampGreen,
            style = Stroke(width = 3.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }

    /**
     * 绘制盖在纸箱右侧壁上的红色「CORRUPTED」损坏警示印章（带冲击缩放、扩散红环与 `✕` 标记）。
     *
     * @param drawScope Canvas 绘制作用域。
     * @param ox 纸箱投影基准 X。
     * @param oy 纸箱投影基准 Y。
     * @param u 纸箱单位尺寸。
     * @param stampProgress 印章盖下归一化进度（`0f..1f`）。
     * @param scratch 零分配绘制缓冲区。
     */
    private fun drawCorruptedStamp(
        drawScope: DrawScope,
        ox: Float,
        oy: Float,
        u: Float,
        stampProgress: Float,
        scratch: IsoDrawScratch
    ) {
        IsometricMath.project(0.95f, W, 0.36f, ox, oy, u, u, scratch.pt)
        val center = Offset(scratch.pt[0], scratch.pt[1])
        val pop = IsometricMath.easeOutBack(stampProgress, overshoot = 2.4f)
        val radius = u * 0.36f * pop.coerceAtLeast(0.2f)

        // 红色冲击扩散波纹圆环。
        if (stampProgress < 0.85f) {
            val ringAlpha = (1f - stampProgress / 0.85f) * 0.65f
            drawScope.drawCircle(
                color = CrateColors.DangerRed.copy(alpha = ringAlpha),
                radius = u * (0.40f + stampProgress * 0.58f),
                center = center,
                style = Stroke(width = 2.4f)
            )
        }

        // 红色警示章底圆与双描边。
        drawScope.drawCircle(
            color = CrateColors.DangerRedLight,
            radius = radius,
            center = center
        )
        drawScope.drawCircle(
            color = CrateColors.DangerRed,
            radius = radius,
            center = center,
            style = Stroke(width = 3.2f)
        )

        // 印章内部交叉警示符号 `✕`（零分配复用 scratch.pathB）。
        val path = scratch.pathB
        path.reset()
        val arm = radius * 0.42f
        path.moveTo(center.x - arm, center.y - arm)
        path.lineTo(center.x + arm, center.y + arm)
        path.moveTo(center.x + arm, center.y - arm)
        path.lineTo(center.x - arm, center.y + arm)
        drawScope.drawPath(
            path = path,
            color = CrateColors.DangerRed,
            style = Stroke(width = 3.4f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }

    /**
     * 绘制纸箱沿传送带高速发运时的漫画速度线与白色小尘烟。
     */
    private fun drawDispatchEffects(
        drawScope: DrawScope,
        pose: CardboardBoxPose,
        pivot: Offset
    ) {
        val f = pose.dispatchSpeedFactor.coerceIn(0f, 1f)
        val u = pose.boxUnit

        // 三条漫画速度线。
        for (i in 0 until 3) {
            val ly = pivot.y - u * (0.45f + i * 0.52f)
            val lx = pivot.x - u * (1.85f + i * 0.35f)
            val len = u * (0.9f + (i % 2) * 0.55f) * f
            drawScope.drawLine(
                color = CrateColors.InkOutline.copy(alpha = 0.55f * f),
                start = Offset(lx - len, ly),
                end = Offset(lx, ly),
                strokeWidth = 3.0f,
                cap = StrokeCap.Round
            )
        }

        // 两朵卡通尘烟泡泡。
        drawScope.drawCircle(
            color = CrateColors.CreamCard.copy(alpha = 0.85f * f),
            radius = u * 0.30f * f,
            center = Offset(pivot.x - u * 1.95f, pivot.y - u * 0.12f)
        )
        drawScope.drawCircle(
            color = CrateColors.CreamCard.copy(alpha = 0.65f * f),
            radius = u * 0.20f * f,
            center = Offset(pivot.x - u * 2.45f, pivot.y - u * 0.30f)
        )
    }

    /**
     * 计算纸箱底面中心屏幕坐标（用作挤压拉伸缩放支点）。
     */
    private fun computeBoxBottomCenter(pose: CardboardBoxPose, scratch: IsoDrawScratch): Offset {
        IsometricMath.project(
            gx = W * 0.5f,
            gy = W * 0.5f,
            gz = 0f,
            originX = pose.originX,
            originY = pose.originY,
            unitX = pose.boxUnit,
            unitZ = pose.boxUnit,
            out = scratch.pt
        )
        return Offset(scratch.pt[0], scratch.pt[1])
    }

    /**
     * 通用等轴测四边形面片绘制辅助函数（零分配复用 `scratch.pathA`）。
     */
    private fun drawIsoQuad(
        drawScope: DrawScope,
        ox: Float,
        oy: Float,
        u: Float,
        x0: Float, y0: Float, z0: Float,
        x1: Float, y1: Float, z1: Float,
        x2: Float, y2: Float, z2: Float,
        x3: Float, y3: Float, z3: Float,
        fill: Color,
        stroke: Color,
        strokeWidth: Float,
        scratch: IsoDrawScratch
    ) {
        val path = scratch.pathA
        path.reset()
        IsometricMath.project(x0, y0, z0, ox, oy, u, u, scratch.pt)
        path.moveTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(x1, y1, z1, ox, oy, u, u, scratch.pt)
        path.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(x2, y2, z2, ox, oy, u, u, scratch.pt)
        path.lineTo(scratch.pt[0], scratch.pt[1])
        IsometricMath.project(x3, y3, z3, ox, oy, u, u, scratch.pt)
        path.lineTo(scratch.pt[0], scratch.pt[1])
        path.close()

        drawScope.drawPath(path = path, color = fill)
        drawScope.drawPath(
            path = path,
            color = stroke,
            style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

/**
 * 独立展示用的卡通瓦楞纸箱吉祥物预览组件（用于 OOBE 首次引导页）。
 *
 * 内置轻量级 `withFrameNanos` 呼吸浮动、折耳轻扇与定时眨眼循环。
 *
 * @param modifier 外部修饰符。
 */
@Composable
fun CartoonBoxMascot(modifier: Modifier = Modifier) {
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

    LaunchedEffect(Unit) {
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

    Canvas(modifier = modifier) {
        val bob = sin(elapsedSec * 2.6f) * 6f
        val flapWave = 0.22f + 0.16f * sin(elapsedSec * 3.1f)
        val blinkCycle = elapsedSec % 3.6f
        val blink = if (blinkCycle > 3.45f) 1f else 0f
        val unit = (minOf(size.width, size.height) * 0.22f).coerceIn(18f, 52f)

        val pose = CardboardBoxPose(
            originX = size.width * 0.50f,
            originY = size.height * 0.54f + bob,
            boxUnit = unit,
            scaleX = 1f + sin(elapsedSec * 2.6f) * 0.025f,
            scaleY = 1f - sin(elapsedSec * 2.6f) * 0.025f,
            backFlapsClose = flapWave,
            frontFlapsClose = flapWave,
            mood = BoxMood.IDLE,
            blinkAmount = blink
        )

        CartoonCardboardBoxRenderer.drawConveyorBelt(
            drawScope = this,
            beltLeft = size.width * 0.12f,
            beltRight = size.width * 0.88f,
            beltCenterY = size.height * 0.85f,
            beltHeight = unit * 0.52f,
            scrollOffsetPx = elapsedSec * 26f
        )
        CartoonCardboardBoxRenderer.drawBoxBackLayer(this, pose, scratch)

        // 箱口漂浮一颗可爱的迷你发光亚克力方块（复用预分配状态避免逐帧堆分配）。
        AcrylicVoxelCubeRenderer.drawCube(
            drawScope = this,
            state = previewCube,
            originX = pose.originX,
            originY = pose.originY - unit * 1.15f + bob * 1.4f,
            voxelUnit = unit * 0.34f,
            scratch = scratch,
            drawFloorShadow = false
        )

        CartoonCardboardBoxRenderer.drawBoxFrontLayer(this, pose, scratch)
    }
}
