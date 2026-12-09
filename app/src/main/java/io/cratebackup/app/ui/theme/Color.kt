package io.cratebackup.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * CrateBackup 卡通纸箱工坊主题色板。
 *
 * 采用温暖牛皮纸底色、瓦楞纸箱棕、清晰手绘墨线描边与半透明亚克力高光色，
 * 营造富有触感的手工打包工坊视觉风格。
 */
object CrateColors {
    /** 温暖牛皮纸主背景色。 */
    val KraftPaperLight = Color(0xFFFBF5EA)

    /** 牛皮纸次级容器表面色。 */
    val KraftPaperSurface = Color(0xFFF3E7D3)

    /** 牛皮纸深层面板底色。 */
    val KraftPaperDeep = Color(0xFFE9D8BC)

    /** 纯净卡片内底色（米白纸卡）。 */
    val CreamCard = Color(0xFFFFFBF4)

    /** 浅瓦楞纸箱高光面色。 */
    val CardboardLight = Color(0xFFE0B078)

    /** 标准瓦楞纸箱主色。 */
    val CardboardMid = Color(0xFFC98E52)

    /** 瓦楞纸箱阴影面色。 */
    val CardboardDark = Color(0xFFA86D35)

    /** 瓦楞纸箱内腔深色。 */
    val CardboardInner = Color(0xFF7B4D24)

    /** 卡通手绘墨线描边与主文字色。 */
    val InkOutline = Color(0xFF2C1F18)

    /** 次级墨色正文文字。 */
    val InkSecondary = Color(0xFF5D473A)

    /** 弱化辅助提示文字色。 */
    val InkMuted = Color(0xFF8C7464)

    /** 琥珀色封箱胶带高亮色。 */
    val TapeAmber = Color(0xFFF2B749)

    /** 琥珀色封箱胶带深色边缘。 */
    val TapeAmberDark = Color(0xFFD69426)

    /** 亚克力青色高光（默认点缀色）。 */
    val AcrylicCyan = Color(0xFF4FD4E4)

    /** 亚克力珊瑚红高光。 */
    val AcrylicCoral = Color(0xFFF46B6B)

    /** 亚克力薄荷绿高光。 */
    val AcrylicMint = Color(0xFF4CD39B)

    /** 亚克力蜜桃紫高光。 */
    val AcrylicViolet = Color(0xFF9C7CF4)

    /** BLAKE3 印章与校验通过绿色。 */
    val StampGreen = Color(0xFF2E9B63)

    /** 印章浅绿底色。 */
    val StampGreenLight = Color(0xFFDDF4E7)

    /** 警告与取消状态珊瑚红。 */
    val DangerRed = Color(0xFFD94848)

    /** 错误态浅红底色。 */
    val DangerRedLight = Color(0xFFFCE4E4)

    /** 传送带深灰橡胶色。 */
    val ConveyorDark = Color(0xFF433A36)

    /** 传送带中灰金属框色。 */
    val ConveyorMetal = Color(0xFF776A63)

    /** 激光扫描青蓝光束色。 */
    val LaserCyan = Color(0xFF2EE6D6)
}
