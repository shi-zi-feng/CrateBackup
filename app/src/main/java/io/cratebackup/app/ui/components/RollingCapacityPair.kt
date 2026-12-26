package io.cratebackup.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled

/**
 * 按容量格式的实际数位独立滚动显示两组字节数，避免进度更新时整串字符一起跳动。
 * MB 保留的一位小数先变化，GB/TB 的两位小数从末位开始变化，单位切换时保留 [formatBytes] 的精度规则。
 *
 * @param firstBytes 第一组容量字节数，通常为已处理或已恢复数量。
 * @param secondBytes 第二组容量字节数，通常为任务总量。
 */
@Composable
internal fun RollingCapacityPair(firstBytes: Long, secondBytes: Long) {
    val reducedMotion = rememberReducedMotionEnabled()
    Row(verticalAlignment = Alignment.CenterVertically) {
        RollingCapacityValue(firstBytes, reducedMotion)
        Text(" / ", style = capacityDigitStyle())
        RollingCapacityValue(secondBytes, reducedMotion)
    }
}

/**
 * 将一组容量拆分为整数、小数与单位，按从低位到高位稳定绑定滚动数位。
 *
 * @param bytes 当前容量字节数。
 * @param reducedMotion 是否关闭数字滚动动画。
 */
@Composable
private fun RollingCapacityValue(bytes: Long, reducedMotion: Boolean) {
    val formatted = formatBytes(bytes).split(' ', limit = 2)
    val number = formatted.firstOrNull().orEmpty()
    val unit = formatted.getOrNull(1).orEmpty()
    val parts = number.split('.', limit = 2)
    val integerDigits = parts.firstOrNull().orEmpty()
    val fractionalDigits = parts.getOrNull(1).orEmpty()
    val style = capacityDigitStyle()

    key(unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            integerDigits.forEachIndexed { index, digit ->
                key("integer-${integerDigits.length - index}") {
                    RollingCapacityDigit(digit, reducedMotion, style)
                }
            }
            if (fractionalDigits.isNotEmpty()) {
                Text(".", style = style)
                fractionalDigits.forEachIndexed { index, digit ->
                    key("fraction-${fractionalDigits.length - index}") {
                        RollingCapacityDigit(digit, reducedMotion, style)
                    }
                }
            }
            Text(" $unit", style = style)
        }
    }
}

/**
 * 为每个容量数位提供固定等宽槽位和垂直前进动画。
 *
 * @param digit 当前要显示的数字字符。
 * @param reducedMotion 是否关闭数字滚动动画。
 * @param style 容量指标使用的等宽数字文字样式。
 */
@Composable
private fun RollingCapacityDigit(digit: Char, reducedMotion: Boolean, style: TextStyle) {
    AnimatedContent(
        targetState = digit,
        transitionSpec = {
            MotionTokens.metricTickerSpec(
                forward = true,
                reducedMotion = reducedMotion
            ).using(SizeTransform(clip = false))
        },
        contentAlignment = Alignment.Center,
        label = "capacityDigit"
    ) { displayedDigit ->
        Text(
            text = displayedDigit.toString(),
            style = style,
            modifier = Modifier.width(8.dp)
        )
    }
}

/**
 * 创建容量统计复用的等宽粗体数字样式。
 *
 * @return 遵循当前 Material 主题的固定宽度数字样式。
 */
@Composable
private fun capacityDigitStyle(): TextStyle = MaterialTheme.typography.labelLarge.copy(
    color = MaterialTheme.colorScheme.onSurface,
    fontWeight = FontWeight.ExtraBold,
    fontFeatureSettings = "tnum"
)
