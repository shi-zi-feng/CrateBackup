package io.cratebackup.app.data

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import kotlin.math.abs

/**
 * 应用图标主色调提取器。
 *
 * 从已安装应用的 [Drawable] 图标中抽取 3~4 个高饱和度、具区分度的 ARGB 颜色值，
 * 用于驱动工坊 2.5D 亚克力体素立方体与抛物线像素切片的视觉配色，使每个应用在打包时都呈现独特色块。
 */
object AppIconPaletteExtractor {

    /**
     * 图标颜色过少或纯灰白时使用的默认暖系亚克力兜底色板（青蓝、珊瑚橙、薄荷绿、琥珀黄）。
     */
    val DEFAULT_ACRYLIC_PALETTE: List<Int> = listOf(
        0xFF38BDF8.toInt(),
        0xFFFF7A59.toInt(),
        0xFF34D399.toInt(),
        0xFFF2B749.toInt()
    )

    private const val SAMPLE_SIZE_PX = 24
    private const val MAX_COLORS = 4

    /**
     * 从 Android [Drawable] 中采样提取 3~4 个高亮 ARGB 颜色。
     *
     * 建议在 `Dispatchers.Default` 后台线程调用；内部会对创建的临时 [Bitmap] 及时回收。
     *
     * @param drawable 应用图标 Drawable；为 `null` 时返回默认色板。
     * @return 包含 3~4 个不透明 ARGB 颜色值的列表。
     */
    fun extractAccentColors(drawable: Drawable?): List<Int> {
        if (drawable == null) return DEFAULT_ACRYLIC_PALETTE
        var tempBitmap: Bitmap? = null
        return try {
            val bitmap = if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                Bitmap.createScaledBitmap(drawable.bitmap, SAMPLE_SIZE_PX, SAMPLE_SIZE_PX, true)
                    .also { tempBitmap = it }
            } else {
                Bitmap.createBitmap(SAMPLE_SIZE_PX, SAMPLE_SIZE_PX, Bitmap.Config.ARGB_8888).also { bmp ->
                    tempBitmap = bmp
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }

            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            extractFromPixels(pixels)
        } catch (_: Throwable) {
            DEFAULT_ACRYLIC_PALETTE
        } finally {
            tempBitmap?.recycle()
        }
    }

    /**
     * 纯像素数组色彩聚类算法，便于在无 Android 图形上下文的 JVM 单元测试中直接验证。
     *
     * 将像素按 12 位量化桶（每通道 4 bit）聚合，过滤透明与过暗/过灰像素，按频次与饱和度加权排序后
     * 选取色差足够的 3~4 个主色；不足 3 个时由默认亚克力色板补齐。
     *
     * @param pixels ARGB 像素数组。
     * @return 长度为 3~4 的不透明 ARGB 颜色列表。
     */
    fun extractFromPixels(pixels: IntArray): List<Int> {
        if (pixels.isEmpty()) return DEFAULT_ACRYLIC_PALETTE

        val bucketCounts = HashMap<Int, Int>()
        val bucketSumR = HashMap<Int, Long>()
        val bucketSumG = HashMap<Int, Long>()
        val bucketSumB = HashMap<Int, Long>()

        for (pixel in pixels) {
            val alpha = (pixel ushr 24) and 0xFF
            if (alpha < 180) continue
            val r = (pixel ushr 16) and 0xFF
            val g = (pixel ushr 8) and 0xFF
            val b = pixel and 0xFF

            val maxCh = maxOf(r, g, b)
            val minCh = minOf(r, g, b)
            val chroma = maxCh - minCh
            // 过滤掉接近纯黑、纯白或低饱和灰底的背景像素
            if (maxCh < 35 || (minCh > 235 && chroma < 18)) continue

            val key = ((r ushr 4) shl 8) or ((g ushr 4) shl 4) or (b ushr 4)
            bucketCounts[key] = (bucketCounts[key] ?: 0) + 1
            bucketSumR[key] = (bucketSumR[key] ?: 0L) + r
            bucketSumG[key] = (bucketSumG[key] ?: 0L) + g
            bucketSumB[key] = (bucketSumB[key] ?: 0L) + b
        }

        if (bucketCounts.isEmpty()) return DEFAULT_ACRYLIC_PALETTE

        val scoredCandidates = bucketCounts.entries.map { (key, count) ->
            val avgR = (bucketSumR[key]!! / count).toInt().coerceIn(0, 255)
            val avgG = (bucketSumG[key]!! / count).toInt().coerceIn(0, 255)
            val avgB = (bucketSumB[key]!! / count).toInt().coerceIn(0, 255)
            val chroma = maxOf(avgR, avgG, avgB) - minOf(avgR, avgG, avgB)
            val score = count * (1.0 + chroma / 128.0)
            val argb = (0xFF shl 24) or (avgR shl 16) or (avgG shl 8) or avgB
            argb to score
        }.sortedByDescending { it.second }

        val selected = ArrayList<Int>(MAX_COLORS)
        for ((color, _) in scoredCandidates) {
            if (selected.none { isTooSimilar(it, color) }) {
                selected.add(color)
                if (selected.size >= MAX_COLORS) break
            }
        }

        // 若图标颜色极度单一，则补充默认亚克力色以保证体素层次感
        for (fallback in DEFAULT_ACRYLIC_PALETTE) {
            if (selected.size >= 3) break
            if (selected.none { isTooSimilar(it, fallback) }) {
                selected.add(fallback)
            }
        }
        return selected.ifEmpty { DEFAULT_ACRYLIC_PALETTE }
    }

    /**
     * 判断两个 ARGB 颜色在 RGB 空间是否过于接近。
     *
     * @param c1 颜色一。
     * @param c2 颜色二。
     * @return 当三通道曼哈顿距离小于阈值时返回 `true`。
     */
    private fun isTooSimilar(c1: Int, c2: Int): Boolean {
        val dr = abs(((c1 ushr 16) and 0xFF) - ((c2 ushr 16) and 0xFF))
        val dg = abs(((c1 ushr 8) and 0xFF) - ((c2 ushr 8) and 0xFF))
        val db = abs((c1 and 0xFF) - (c2 and 0xFF))
        return (dr + dg + db) < 72
    }
}
