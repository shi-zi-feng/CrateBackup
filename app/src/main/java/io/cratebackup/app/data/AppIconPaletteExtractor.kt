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
    private const val DEFAULT_GRID_SIZE = 4
    private const val KRAFT_FALLBACK_R = 0xE8
    private const val KRAFT_FALLBACK_G = 0xD5
    private const val KRAFT_FALLBACK_B = 0xB7

    /**
     * 将真实应用图标渲染并采样为 `gridSize × gridSize`（默认 4×4 = 16 格）的行优先不透明 ARGB 像素色阵。
     *
     * 对图标四角透明或半透明像素自动与暖色牛皮纸基色混合并提升不透明度至 `0xFF`，
     * 保证前端 2.5D 切片粒子与实体卡通亚克力立方体始终饱满鲜明、不发虚。
     * 建议在 `Dispatchers.Default` 后台线程调用；内部创建的临时 [Bitmap] 均在 `finally` 中及时回收。
     *
     * @param drawable 应用图标 Drawable；为 `null` 时返回由默认亚克力色板填充的 16 格色阵。
     * @param gridSize 网格边长，默认 `4`（产出 16 个颜色值）。
     * @return 长度为 `gridSize * gridSize` 的不透明 ARGB 颜色列表（行优先 `0..15`）。
     */
    fun extractIconPixelGrid(drawable: Drawable?, gridSize: Int = DEFAULT_GRID_SIZE): List<Int> {
        val safeGrid = gridSize.coerceIn(2, 8)
        val totalCells = safeGrid * safeGrid
        if (drawable == null) {
            return List(totalCells) { idx -> DEFAULT_ACRYLIC_PALETTE[idx % DEFAULT_ACRYLIC_PALETTE.size] }
        }

        var intermediateBitmap: Bitmap? = null
        var gridBitmap: Bitmap? = null
        return try {
            val sourceBitmap = if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
                drawable.bitmap
            } else {
                Bitmap.createBitmap(SAMPLE_SIZE_PX, SAMPLE_SIZE_PX, Bitmap.Config.ARGB_8888).also { bmp ->
                    intermediateBitmap = bmp
                    val canvas = Canvas(bmp)
                    drawable.setBounds(0, 0, canvas.width, canvas.height)
                    drawable.draw(canvas)
                }
            }
            val scaled = Bitmap.createScaledBitmap(sourceBitmap, safeGrid, safeGrid, true).also {
                if (it !== sourceBitmap) gridBitmap = it
            }
            val pixels = IntArray(totalCells)
            scaled.getPixels(pixels, 0, safeGrid, 0, 0, safeGrid, safeGrid)
            normalizePixelGrid(pixels, safeGrid)
        } catch (_: Throwable) {
            List(totalCells) { idx -> DEFAULT_ACRYLIC_PALETTE[idx % DEFAULT_ACRYLIC_PALETTE.size] }
        } finally {
            gridBitmap?.recycle()
            intermediateBitmap?.recycle()
        }
    }

    /**
     * 对已采样的网格像素数组执行透明边缘混合与鲜明度归一化，确保全部格子输出不透明（`0xFF`）RGB 颜色。
     *
     * 该纯函数不依赖 Android [Bitmap]，可直接用于 JVM 单元测试验证。
     *
     * @param pixels 长度为 `gridSize * gridSize` 的原始 ARGB 像素数组。
     * @param gridSize 网格边长，默认 `4`。
     * @return 行优先排列的不透明 ARGB 颜色列表。
     */
    fun normalizePixelGrid(pixels: IntArray, gridSize: Int = DEFAULT_GRID_SIZE): List<Int> {
        val totalCells = (gridSize.coerceAtLeast(1)) * (gridSize.coerceAtLeast(1))
        if (pixels.isEmpty()) {
            return List(totalCells) { idx -> DEFAULT_ACRYLIC_PALETTE[idx % DEFAULT_ACRYLIC_PALETTE.size] }
        }
        return List(totalCells) { idx ->
            val raw = pixels.getOrElse(idx) { 0 }
            val alpha = (raw ushr 24) and 0xFF
            if (alpha < 48) {
                // 极透明边角使用暖色牛皮纸/亚克力柔和兜底，保证实体方块轮廓完整
                (0xFF shl 24) or (KRAFT_FALLBACK_R shl 16) or (KRAFT_FALLBACK_G shl 8) or KRAFT_FALLBACK_B
            } else if (alpha < 255) {
                val r = (raw ushr 16) and 0xFF
                val g = (raw ushr 8) and 0xFF
                val b = raw and 0xFF
                val inv = 255 - alpha
                val blendedR = ((r * alpha + KRAFT_FALLBACK_R * inv) / 255).coerceIn(0, 255)
                val blendedG = ((g * alpha + KRAFT_FALLBACK_G * inv) / 255).coerceIn(0, 255)
                val blendedB = ((b * alpha + KRAFT_FALLBACK_B * inv) / 255).coerceIn(0, 255)
                (0xFF shl 24) or (blendedR shl 16) or (blendedG shl 8) or blendedB
            } else {
                (0xFF shl 24) or (raw and 0x00FFFFFF)
            }
        }
    }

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
