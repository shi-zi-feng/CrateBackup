package io.cratebackup.app.transfer

import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import io.cratebackup.app.domain.QrPairingPayload
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.EnumMap

/**
 * 局域网一键换机二维码配对编解码助手。
 *
 * 负责生成与解析 `cratebackup://pair?host=...&port=...&code=...&name=...` 配对 URI，
 * 并基于 ZXing 生成高对比度配对二维码位图以及从相册图片或相机帧中离线识别二维码文本。
 * URI 编解码不依赖 Android `Uri` API，显式使用 UTF-8，可直接运行于纯 JVM 单元测试。
 */
object QrCodeHelper {

    private const val URI_PREFIX = "cratebackup://pair"
    private const val MIN_QR_SIZE_PX = 128
    private const val MAX_QR_SIZE_PX = 2048
    private const val MAX_DECODE_EDGE_PX = 1280

    /**
     * 将局域网配对载荷编码为标准 `cratebackup://pair` 配对 URI。
     *
     * 所有查询参数值均显式按 UTF-8 进行 URL 编码，确保中文设备名与特殊字符不会损坏。
     *
     * @param payload 待编码的局域网配对载荷。
     * @return 标准格式的配对 URI 字符串。
     */
    fun encodePairingUri(payload: QrPairingPayload): String {
        val safePort = payload.port.coerceIn(1, 65535)
        val encodedHost = urlEncodeUtf8(payload.host.trim())
        val encodedCode = urlEncodeUtf8(payload.code.trim())
        val encodedName = urlEncodeUtf8(payload.name.trim())
        return "$URI_PREFIX?host=$encodedHost&port=$safePort&code=$encodedCode&name=$encodedName"
    }

    /**
     * 将扫描或粘贴得到的配对 URI 字符串解析为 [QrPairingPayload]。
     *
     * 校验协议前缀、`host` 非空、`port` 在 `1..65535` 范围内且 `code` 非空；
     * 格式不合法时安全返回 `null`，绝不抛出异常。
     *
     * @param raw 原始二维码文本或手动输入的配对串。
     * @return 解析成功的 [QrPairingPayload]，格式不合法时返回 `null`。
     */
    fun decodePairingUri(raw: String): QrPairingPayload? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith(URI_PREFIX, ignoreCase = true)) {
            return null
        }
        val queryStart = trimmed.indexOf('?')
        if (queryStart < 0 || queryStart >= trimmed.length - 1) {
            return null
        }

        val query = trimmed.substring(queryStart + 1)
        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = urlDecodeUtf8(pair.substring(0, eqIdx)).lowercase()
            val value = urlDecodeUtf8(pair.substring(eqIdx + 1))
            params[key] = value
        }

        val host = params["host"]?.trim().orEmpty()
        val port = params["port"]?.trim()?.toIntOrNull()
        val code = params["code"]?.trim().orEmpty()
        val name = params["name"]?.trim().orEmpty().ifBlank { host }

        if (host.isBlank() || port == null || port !in 1..65535 || code.isBlank()) {
            return null
        }

        return QrPairingPayload(
            host = host,
            port = port,
            code = code,
            name = name
        )
    }

    /**
     * 将任意文本内容渲染为高对比度二维码 [Bitmap]。
     *
     * 使用 UTF-8 字符集与 M 级纠错码（15% 容错率），并通过整行 `IntArray` 批量填充像素以保证生成速度。
     *
     * @param content 二维码编码文本（通常来自 [encodePairingUri]）。
     * @param sizePx 输出位图边长（像素），默认 `512`，内部安全限制在 `128..2048`。
     * @param fgColor 二维码前景色 ARGB，默认暖黑 `#FF2C1F18`。
     * @param bgColor 二维码背景色 ARGB，默认暖米白 `#FFFFFDF8`。
     * @return 渲染完成的 `ARGB_8888` 二维码 [Bitmap]。
     */
    fun generateQrBitmap(
        content: String,
        sizePx: Int = 512,
        fgColor: Int = 0xFF2C1F18.toInt(),
        bgColor: Int = 0xFFFFFDF8.toInt()
    ): Bitmap {
        val safeSize = sizePx.coerceIn(MIN_QR_SIZE_PX, MAX_QR_SIZE_PX)
        val safeContent = content.ifEmpty { URI_PREFIX }
        val hints = EnumMap<EncodeHintType, Any>(EncodeHintType::class.java).apply {
            put(EncodeHintType.CHARACTER_SET, Charsets.UTF_8.name())
            put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M)
            put(EncodeHintType.MARGIN, 2)
        }

        val bitMatrix = QRCodeWriter().encode(
            safeContent,
            BarcodeFormat.QR_CODE,
            safeSize,
            safeSize,
            hints
        )

        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val rowOffset = y * width
            for (x in 0 until width) {
                pixels[rowOffset + x] = if (bitMatrix.get(x, y)) fgColor else bgColor
            }
        }

        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    /**
     * 从相册图片或相机截帧 [Bitmap] 中离线识别二维码文本。
     *
     * 对超大图片自动等比缩放至长边不超过 1280px，避免内存峰值过高并提升 ZXing 识别率；
     * 若未检测到有效二维码或解码异常，安全返回 `null` 并及时回收临时缩放位图。
     *
     * @param bitmap 待识别的输入位图。
     * @return 识别出的 UTF-8 文本；未识别到有效二维码时返回 `null`。
     */
    fun decodeQrFromBitmap(bitmap: Bitmap): String? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return null
        }

        var workingBitmap = bitmap
        var needsRecycle = false
        try {
            val maxEdge = maxOf(bitmap.width, bitmap.height)
            if (maxEdge > MAX_DECODE_EDGE_PX) {
                val scale = MAX_DECODE_EDGE_PX.toFloat() / maxEdge.toFloat()
                val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
                val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
                workingBitmap = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                needsRecycle = workingBitmap !== bitmap
            }

            val width = workingBitmap.width
            val height = workingBitmap.height
            val pixels = IntArray(width * height)
            workingBitmap.getPixels(pixels, 0, width, 0, 0, width, height)

            val source = RGBLuminanceSource(width, height, pixels)
            val binaryBitmap = BinaryBitmap(HybridBinarizer(source))
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java).apply {
                put(DecodeHintType.TRY_HARDER, true)
                put(DecodeHintType.CHARACTER_SET, Charsets.UTF_8.name())
                put(DecodeHintType.POSSIBLE_FORMATS, listOf(BarcodeFormat.QR_CODE))
            }

            val reader = MultiFormatReader()
            val result = reader.decode(binaryBitmap, hints)
            return result.text?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            return null
        } finally {
            if (needsRecycle && !workingBitmap.isRecycled) {
                runCatching { workingBitmap.recycle() }
            }
        }
    }

    /**
     * 显式以 UTF-8 执行 URL 参数值编码。
     *
     * @param value 原始参数值。
     * @return UTF-8 URL 编码后的字符串。
     */
    private fun urlEncodeUtf8(value: String): String {
        return URLEncoder.encode(value, Charsets.UTF_8.name())
    }

    /**
     * 显式以 UTF-8 执行 URL 参数值解码。
     *
     * @param value 已编码字符串。
     * @return 解码后的原始字符串；遇到非法转义时回退原值。
     */
    private fun urlDecodeUtf8(value: String): String {
        return runCatching {
            URLDecoder.decode(value, Charsets.UTF_8.name())
        }.getOrDefault(value)
    }
}
