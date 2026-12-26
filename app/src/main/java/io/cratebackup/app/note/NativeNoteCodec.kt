package io.cratebackup.app.note

import android.util.Log
import io.cratebackup.app.nativebridge.RustBackupBridge
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * 跨品牌笔记数据处理的 Rust 原生编解码与流式摘要桥接器。
 *
 * 在原生库已加载的真机环境中，优先将大文件摘要（`BLAKE3`/`SHA-1`/`MD5`/`SHA-256`）、
 * HTML 安全转义、复选框解析、OPPO 富文本节点校验排序、vivo 占位标记精确剥离
 * 以及三家厂商的目标富文本编码交由 Rust `note_codec` 执行，降低 JVM GC 压力并统一响应取消。
 * 仅在 JVM 单元测试等未加载 `.so` 的环境下回退到等价 Kotlin 实现，确保测试与运行一致性。
 */
internal object NativeNoteCodec {

    private const val TAG = "CrateBackup.NoteCodec"

    /**
     * 计算指定本地文件的十六进制摘要，优先走 Rust 256 KiB 分块流式实现。
     *
     * @param file 待校验的本地普通文件。
     * @param algorithm 摘要算法名称（`BLAKE3`、`SHA-1`、`MD5` 或 `SHA-256`）。
     * @param checkActive 可选取消状态检查回调。
     * @return 小写十六进制摘要串。
     * @throws IOException 当文件不可读或 Rust 返回摘要错误时抛出。
     * @throws CancellationException 当检测到任务取消时抛出。
     */
    fun digestFile(file: File, algorithm: String, checkActive: () -> Unit = {}): String {
        checkActive()
        val normalizedAlgo = algorithm.trim().lowercase(Locale.ROOT)
        if (RustBackupBridge.isNativeLoaded) {
            val raw = RustBackupBridge.nativeDigestFile(file.absolutePath, normalizedAlgo, "")
            val obj = runCatching { JSONObject(raw) }.getOrNull()
                ?: throw NoteMigrationException("原生摘要引擎返回结果无效")
            if (obj.optBoolean("cancelled", false)) {
                throw CancellationException("笔记迁移已取消")
            }
            if (obj.optBoolean("ok", false)) {
                val digest = obj.optString("digest", "")
                if (digest.isNotBlank()) return digest
            }
            throw NoteMigrationException("无法计算笔记附件校验值")
        }
        // 仅用于未加载原生动态库的 JVM 单元测试环境。
        val jcaAlgo = when (normalizedAlgo) {
            "sha1", "sha-1" -> "SHA-1"
            "md5" -> "MD5"
            "sha256", "sha-256" -> "SHA-256"
            else -> throw IOException("JVM 回退不支持该摘要算法: $algorithm")
        }
        val digest = MessageDigest.getInstance(jcaAlgo)
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    /**
     * 解析小米 `data.content` 中的复选框标记，超过 1 个时返回 `null` 以跳过该条笔记。
     *
     * @param markup 原始小米富文本标记。
     * @return 复选框文本前缀（`"☑ "`、`"☐ "` 或 `""`）；格式不受支持时返回 `null`。
     */
    fun parseXiaomiCheckbox(markup: String): String? {
        if (RustBackupBridge.isNativeLoaded) {
            val request = JSONObject()
                .put("op", "parseXiaomiCheckbox")
                .put("markup", markup)
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                return res.optString("prefix", "")
            }
            if (res.optBoolean("unsupported", false)) return null
        }
        val checkboxes = Regex(
            """<(?:checkbox\b[^>]*|input\b[^>]*\btype\s*=\s*["']?checkbox\b[^>]*)>""",
            RegexOption.IGNORE_CASE
        ).findAll(markup).map { it.value }.toList()
        if (checkboxes.size > 1) return null
        return checkboxes.firstOrNull()?.let {
            if (Regex("""\bchecked\b(?!\s*=\s*["']?(?:false|0))""", RegexOption.IGNORE_CASE).containsMatchIn(it)) {
                "☑ "
            } else {
                "☐ "
            }
        }.orEmpty()
    }

    /**
     * 校验 OPPO `html_text` 并按图片出现顺序返回对应附件索引数组。
     *
     * @param markup OPPO `html_text` 原文。
     * @param photoKeys 附件 `attachment_id` 列表。
     * @return 排序后的原始索引列表；包含禁用标签或数量/键不匹配时返回 `null`。
     */
    fun validateAndOrderOppoHtml(markup: String, photoKeys: List<String>): List<Int>? {
        if (RustBackupBridge.isNativeLoaded) {
            val request = JSONObject()
                .put("op", "validateOppoHtml")
                .put("markup", markup)
                .put("photoKeys", JSONArray(photoKeys))
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                val arr = res.optJSONArray("orderedIndices") ?: return emptyList()
                return List(arr.length()) { index -> arr.getInt(index) }
            }
            if (res.optBoolean("unsupported", false)) return null
        }
        val imageTags = Regex("<img\\b", RegexOption.IGNORE_CASE).findAll(markup).count()
        if (imageTags != photoKeys.size ||
            photoKeys.any { !markup.contains(it) } ||
            Regex("<(?:audio|video|iframe|canvas)\\b", RegexOption.IGNORE_CASE).containsMatchIn(markup)
        ) {
            return null
        }
        return photoKeys.indices.sortedBy { markup.indexOf(photoKeys[it]) }
    }

    /**
     * 安全地按逆序逐个剥离 vivo 图片占位标记，防止全局替换误伤正文同名片段。
     *
     * @param body vivo 原始正文。
     * @param markers 完整 `__END_OF_PART__...__END_OF_PART__` 占位标记列表。
     * @param hasPhotoFlag `has_photo` 字段是否非零。
     * @return 剥离后的纯文本正文；校验失败或含残留私有标记时返回 `null`。
     */
    fun stripVivoMarkers(body: String, markers: List<String>, hasPhotoFlag: Boolean): String? {
        if (RustBackupBridge.isNativeLoaded) {
            val request = JSONObject()
                .put("op", "stripVivoMarkers")
                .put("body", body)
                .put("markers", JSONArray(markers))
                .put("hasPhotoFlag", hasPhotoFlag)
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                return res.optString("body", "")
            }
            if (res.optBoolean("unsupported", false)) return null
        }
        if (hasPhotoFlag != markers.isNotEmpty()) return null
        var current = body
        for (marker in markers.asReversed()) {
            if (!current.contains(marker)) return null
            val block = "\n$marker\n"
            current = when {
                current.endsWith(block) -> current.removeSuffix(block)
                current.contains(block) -> {
                    val idx = current.lastIndexOf(block)
                    current.removeRange(idx, idx + block.length).let {
                        it.substring(0, idx) + "\n" + it.substring(idx)
                    }
                }
                else -> {
                    val idx = current.lastIndexOf(marker)
                    current.removeRange(idx, idx + marker.length)
                }
            }
        }
        if ("__END_OF_PART__" in current || "__END_OF_CONTENT__" in current || "_TAG_OF_" in current) {
            return null
        }
        return current
    }

    /**
     * 小米正文与摘要编码结果。
     *
     * @property dataBody 写入小米 `data.content` 的带图片占位正文。
     * @property snippet 有界列表预览摘要（最多 200 字符）。
     */
    data class XiaomiEncoded(val dataBody: String, val snippet: String)

    /**
     * OPPO 富文本编码结果。
     *
     * @property rawText 写入 `rich_notes.raw_text` 的片段 HTML。
     * @property htmlText 写入 `rich_notes.html_text` 的完整 HTML 文档。
     */
    data class OppoEncoded(val rawText: String, val htmlText: String)

    /**
     * vivo 原子笔记编码结果。
     *
     * @property oldBody 写入 `notestable.content` 的旧编辑器标记正文。
     * @property newBody 写入 `notestable.new_content` 的新编辑器正文。
     * @property xhtml 写入 `notestable.xhtml_content` 的 XHTML。
     * @property digest 写入 `notestable.content_digest` 的摘要（最多 140 字符）。
     * @property fontStylePosition 写入 `notestable.font_style_position` 的 UTF-16 字号范围。
     */
    data class VivoEncoded(
        val oldBody: String,
        val newBody: String,
        val xhtml: String,
        val digest: String,
        val fontStylePosition: String
    )

    /**
     * 编码小米 `data.content` 与有界 `snippet`。
     *
     * @param body 已规范换行的公开正文。
     * @param photoHashes 图片 SHA-1 十六进制摘要列表。
     * @return 小米编码结果。
     */
    fun encodeXiaomi(body: String, photoHashes: List<String>): XiaomiEncoded {
        if (RustBackupBridge.isNativeLoaded) {
            val request = JSONObject()
                .put("op", "encodeXiaomi")
                .put("body", body)
                .put("photoHashes", JSONArray(photoHashes))
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                return XiaomiEncoded(
                    dataBody = res.optString("body", body),
                    snippet = res.optString("snippet", body.take(200))
                )
            }
        }
        val encoded = buildString {
            append(body)
            for (hash in photoHashes) {
                if (isNotEmpty()) append('\n')
                append("☺ $hash<0/></>\r\n\r\n")
            }
        }
        return XiaomiEncoded(dataBody = encoded, snippet = body.take(200))
    }

    /**
     * 编码 OPPO `raw_text` 与 `html_text`。
     *
     * @param body 已规范换行的公开正文。
     * @param photos 待插入的图片附件元信息（包含目标 ID、宽、高）。
     * @return OPPO 富文本编码结果。
     */
    fun encodeOppo(body: String, photos: List<Triple<String, Int, Int>>): OppoEncoded {
        if (RustBackupBridge.isNativeLoaded) {
            val photoArray = JSONArray()
            for ((id, width, height) in photos) {
                photoArray.put(
                    JSONObject()
                        .put("id", id)
                        .put("width", width)
                        .put("height", height)
                )
            }
            val request = JSONObject()
                .put("op", "encodeOppo")
                .put("body", body)
                .put("photos", photoArray)
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                return OppoEncoded(
                    rawText = res.optString("rawText", ""),
                    htmlText = res.optString("htmlText", "")
                )
            }
        }
        val rich = body.noteHtmlEscape().replace("\n", "<br>")
        val media = photos.joinToString("") { (id, width, height) ->
            """<div class="media-attachment"><img src="${id.noteHtmlEscape()}" width="$width" height="$height"/></div>"""
        }
        return OppoEncoded(
            rawText = "<div>$rich</div>$media",
            htmlText = "<html><head><meta name=\"html_type\" content=\"HTML\">" +
                "<meta name=\"html_version\" content=\"1\"></head><body>$rich$media</body></html>"
        )
    }

    /**
     * 编码 vivo 原子笔记新旧正文、XHTML、摘要与字号范围标记。
     *
     * @param body 已规范换行的公开正文。
     * @param photoNames 生成的原厂格式图片文件名列表。
     * @return vivo 编码结果。
     */
    fun encodeVivo(body: String, photoNames: List<String>): VivoEncoded {
        if (RustBackupBridge.isNativeLoaded) {
            val request = JSONObject()
                .put("op", "encodeVivo")
                .put("body", body)
                .put("photoNames", JSONArray(photoNames))
            val res = invokeNative(request)
            if (res.optBoolean("ok", false)) {
                return VivoEncoded(
                    oldBody = res.optString("rawText", ""),
                    newBody = res.optString("newBody", ""),
                    xhtml = res.optString("htmlText", ""),
                    digest = res.optString("snippet", ""),
                    fontStylePosition = res.optString("fontStylePosition", "")
                )
            }
        }
        val lines = body.split('\n')
        val xhtml = StringBuilder(lines.joinToString("") { line ->
            val inner = if (line.isEmpty()) "<br/>" else "<span style=\"font-size:16px;\">${line.noteHtmlEscape()}</span>"
            "<p style=\"text-align:left;\">$inner</p>"
        })
        val oldBody = StringBuilder("__END_OF_CONTENT__")
        lines.forEach { oldBody.append("_TAG_OF_NORMAL_").append(it).append("__END_OF_CONTENT__") }
        val newBody = StringBuilder(body)
        for (name in photoNames) {
            val marker = "__END_OF_PART__${name}__END_OF_PART__"
            oldBody.append(marker).append("__END_OF_CONTENT___TAG_OF_NORMAL___END_OF_CONTENT__")
            newBody.append('\n').append(marker).append('\n')
            xhtml.append("<vnote-image filename=\"${name.noteHtmlEscape()}\"></vnote-image>")
        }
        return VivoEncoded(
            oldBody = oldBody.toString(),
            newBody = newBody.toString(),
            xhtml = xhtml.toString(),
            digest = body.take(140),
            fontStylePosition = if (body.isEmpty()) "" else "FONTSIZE,0,${body.length},16,-1"
        )
    }

    /**
     * 调用 Rust 原生转换入口并解析 JSON 响应。
     *
     * 当 Rust 返回非预期失败或抛出非取消异常时输出不含敏感正文内容的诊断告警，
     * 以便排查原生编解码退化为 Kotlin 回退的路径；若捕获 [CancellationException] 则原样重抛。
     *
     * @param request UTF-8 请求对象。
     * @return 解析后的 JSON 响应对象；解析或调用失败时返回空对象由调用方安全降级。
     * @throws CancellationException 当协程取消异常被捕获时原样抛出。
     */
    private fun invokeNative(request: JSONObject): JSONObject {
        val op = request.optString("op", "unknown")
        return try {
            val raw = RustBackupBridge.nativeTransformNotePayload(request.toString())
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false) && !json.optBoolean("unsupported", false)) {
                // 仅记录操作类型与布尔元信息，严禁输出笔记正文、HTML 或附件名称等敏感内容。
                val hasError = json.optString("error", "").isNotBlank()
                val cancelled = json.optBoolean("cancelled", false)
                Log.w(
                    TAG,
                    "原生笔记编解码未成功，回退 Kotlin 实现: op=$op, hasError=$hasError, cancelled=$cancelled, rawLength=${raw.length}"
                )
            }
            json
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(
                TAG,
                "调用原生笔记编解码异常，回退 Kotlin 实现: op=$op, type=${t.javaClass.simpleName}"
            )
            JSONObject()
        }
    }
}
