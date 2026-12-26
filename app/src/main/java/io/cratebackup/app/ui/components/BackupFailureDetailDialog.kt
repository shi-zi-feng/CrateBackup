package io.cratebackup.app.ui.components

import android.content.ClipData
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.cratebackup.app.domain.AppThemeStyle
import io.cratebackup.app.domain.BackupFailureDetails
import io.cratebackup.app.domain.BackupFailureRecord
import io.cratebackup.app.ui.theme.CrateColors
import io.cratebackup.app.ui.theme.LocalAppThemeStyle
import io.cratebackup.app.ui.theme.LocalCrateSemanticColors
import io.cratebackup.app.ui.theme.MotionTokens
import io.cratebackup.app.ui.theme.rememberReducedMotionEnabled
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 展示单次或历史备份批次中失败应用明细的通用弹窗。
 *
 * 设计要点：
 * - 完整适配四态主题（卡通纸箱工坊浅/深色、Material Design 3 浅/深色），统一采用主题语义色令牌；
 * - 使用带高度上限的 [LazyColumn] 渲染失败条目，确保大量失败项时仍可流畅滚动而不撑爆弹窗；
 * - 提供一键「复制明细」能力，复制文本经 [BackupFailureDetails.formatFailureClipboardText] 脱敏处理，便于用户排查或反馈。
 *
 * @param title 弹窗标题（如 `"失败应用明细"` 或批次名称）。
 * @param failures 需展示的失败记录列表。
 * @param onDismiss 关闭弹窗回调。
 */
@Composable
fun BackupFailureDetailDialog(
    title: String = "失败应用明细",
    failures: List<BackupFailureRecord>,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotionEnabled()
    val clipboard = LocalClipboard.current
    val coroutineScope = rememberCoroutineScope()
    var copied by remember(failures) { mutableStateOf(false) }

    // 复制成功提示停留 2 秒后自动复原，便于用户继续再次复制。
    LaunchedEffect(copied) {
        if (copied) {
            delay(2000L)
            copied = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = scheme.surfaceContainerHigh,
        shape = RoundedCornerShape(22.dp),
        icon = {
            Icon(
                imageVector = Icons.Rounded.ErrorOutline,
                contentDescription = null,
                tint = scheme.error,
                modifier = Modifier.size(28.dp)
            )
        },
        title = {
            Text(
                text = "$title (${failures.size})",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
                color = scheme.onSurface
            )
        },
        text = {
            if (failures.isEmpty()) {
                Text(
                    text = "当前没有失败应用记录。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = scheme.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    itemsIndexed(
                        items = failures,
                        // 追加下标防止同一毫秒内重复重试相同应用时触发 LazyColumn 键冲突。
                        key = { index, item -> "${item.sessionId}|${item.appKey}|${item.createdAtEpochMs}|$index" }
                    ) { _, failure ->
                        BackupFailureDetailRow(
                            failure = failure,
                            modifier = Modifier.animateItem(
                                fadeInSpec = MotionTokens.floatSpec(MotionTokens.DURATION_STANDARD, reducedMotion),
                                placementSpec = if (reducedMotion) snap() else MotionTokens.SmoothPlacementSpring,
                                fadeOutSpec = MotionTokens.floatSpec(MotionTokens.DURATION_FAST, reducedMotion)
                            )
                        )
                    }
                }
            }
        },
        dismissButton = {
            if (failures.isNotEmpty()) {
                AnimatedContent(
                    targetState = copied,
                    transitionSpec = { MotionTokens.contentFadeSpec(reducedMotion) },
                    label = "failureCopyButton"
                ) { isCopied ->
                    CartoonButton(
                        text = if (isCopied) "已复制" else "复制明细",
                        leadingIcon = if (isCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        containerColor = CrateColors.KraftPaperSurface,
                        onClick = {
                            val report = BackupFailureDetails.formatFailureClipboardText(title, failures)
                            coroutineScope.launch {
                                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(title, report)))
                                copied = true
                            }
                        }
                    )
                }
            }
        },
        confirmButton = {
            CartoonButton(
                text = "关闭",
                containerColor = CrateColors.TapeAmber,
                onClick = onDismiss
            )
        }
    )
}

/**
 * 失败明细弹窗中的单个应用失败卡片条目。
 *
 * 严格使用 `errorContainer` / `onErrorContainer` 与主题边框语义色，避免硬编码浅色背景在深色模式下低对比。
 *
 * @param failure 单条备份失败记录。
 * @param modifier 外部布局与列表动画修饰符。
 */
@Composable
private fun BackupFailureDetailRow(
    failure: BackupFailureRecord,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val semantics = LocalCrateSemanticColors.current
    val isMd3 = LocalAppThemeStyle.current == AppThemeStyle.MATERIAL_YOU
    val shape = RoundedCornerShape(14.dp)
    val sanitizedReason = remember(failure.reason) {
        BackupFailureDetails.sanitizeFailureReason(failure.reason)
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = scheme.errorContainer.copy(alpha = 0.56f),
        border = if (isMd3) null else BorderStroke(1.2.dp, semantics.borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            AppIconImage(
                packageName = failure.packageName,
                contentDescription = failure.appName,
                size = 38.dp
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Text(
                    text = failure.appName,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.ExtraBold),
                    color = scheme.onErrorContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        if (failure.packageName.isNotBlank()) {
                            append(failure.packageName)
                        }
                        if (failure.userLabel.isNotBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append(failure.userLabel)
                        }
                        if (failure.createdAtEpochMs > 0L) {
                            if (isNotEmpty()) append(" · ")
                            append(formatTimestamp(failure.createdAtEpochMs))
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onErrorContainer.copy(alpha = 0.82f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "失败原因：$sanitizedReason",
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = scheme.onErrorContainer
                )
                if (failure.possibleCause.isNotBlank()) {
                    Text(
                        text = "可能原因：${failure.possibleCause}",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onErrorContainer.copy(alpha = 0.88f)
                    )
                }
            }
        }
    }
}
