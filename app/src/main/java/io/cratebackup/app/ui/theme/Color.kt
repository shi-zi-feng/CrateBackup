package io.cratebackup.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * CrateBackup 卡通纸箱工坊主题色板（浅色暖牛皮纸 + 深色胡桃木牛皮纸）。
 *
 * 涵盖浅色与深色两套工坊调色，配合 [CrateSemanticColors] 在卡通工坊与 Material Design 3
 * 的浅色/深色四种组合下均保持 WCAG AA+ 高对比度可读性。
 */
object CrateColors {
    /** 温暖牛皮纸主背景色（浅色）。 */
    val KraftPaperLight = Color(0xFFFBF5EA)

    /** 牛皮纸次级容器表面色（浅色）。 */
    val KraftPaperSurface = Color(0xFFF3E7D3)

    /** 牛皮纸深层面板底色（浅色）。 */
    val KraftPaperDeep = Color(0xFFE9D8BC)

    /** 纯净卡片内底色（米白纸卡，浅色）。 */
    val CreamCard = Color(0xFFFFFBF4)

    /** 深色胡桃木牛皮纸主背景色（深色卡通工坊）。 */
    val WalnutDarkBg = Color(0xFF1C1714)

    /** 深色胡桃木次级表面色（深色卡通工坊）。 */
    val WalnutDarkSurface = Color(0xFF28211C)

    /** 深色胡桃木高阶容器色（深色卡通工坊）。 */
    val WalnutDarkHigh = Color(0xFF362D27)

    /** 深色卡通工坊高对比暖奶白主文字色。 */
    val WarmCreamText = Color(0xFFF5ECE0)

    /** 深色卡通工坊次级暖沙文字色。 */
    val WarmSandText = Color(0xFFC8B8A6)

    /** 浅瓦楞纸箱高光面色。 */
    val CardboardLight = Color(0xFFE0B078)

    /** 标准瓦楞纸箱主色。 */
    val CardboardMid = Color(0xFFC98E52)

    /** 瓦楞纸箱阴影面色。 */
    val CardboardDark = Color(0xFFA86D35)

    /** 瓦楞纸箱内腔深色。 */
    val CardboardInner = Color(0xFF7B4D24)

    /** 卡通手绘墨线描边与浅色主文字色。 */
    val InkOutline = Color(0xFF2C1F18)

    /** 浅色次级墨色正文文字。 */
    val InkSecondary = Color(0xFF5D473A)

    /** 浅色弱化辅助提示文字色。 */
    val InkMuted = Color(0xFF7A6355)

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

    /** 印章浅绿底色（浅色模式）。 */
    val StampGreenLight = Color(0xFFDDF4E7)

    /** 印章深绿底色（深色模式高对比）。 */
    val StampGreenDarkBg = Color(0xFF1A3B2B)

    /** 印章深色模式高亮绿文字。 */
    val StampGreenDarkText = Color(0xFF7CE8AE)

    /** 警告与取消状态珊瑚红。 */
    val DangerRed = Color(0xFFD94848)

    /** 错误态浅红底色（浅色模式）。 */
    val DangerRedLight = Color(0xFFFCE4E4)

    /** 传送带深灰橡胶色。 */
    val ConveyorDark = Color(0xFF433A36)

    /** 传送带中灰金属框色。 */
    val ConveyorMetal = Color(0xFF776A63)

    /** 激光扫描青蓝光束色。 */
    val LaserCyan = Color(0xFF2EE6D6)
}
