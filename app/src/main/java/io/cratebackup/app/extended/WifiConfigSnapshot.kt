package io.cratebackup.app.extended

import android.util.Xml
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import org.xmlpull.v1.XmlPullParser

/**
 * 在调用方 IO 协程内检查 Wi-Fi 快照，保持归档中的原始字节及厂商扩展字段不变。
 * 每次操作使用独立私有文件，不缓存网络信息，解析失败时不向界面或日志传递原始异常。
 */
internal object WifiConfigSnapshot {
    /** 限制异常归档占用的内存与临时空间，Root 导出和应用导入使用同一上限。 */
    const val MAX_BYTES = 32L * 1024 * 1024

    /**
     * 在应用权限下读取归档，拒绝跟随末级符号链接，按实际读取量限制并发增长的文件。
     *
     * @param source 已解包的普通文件。
     * @param snapshot 本次独占的应用私有临时文件，由调用方负责清理。
     * @return 复制完成时正常返回，文件异常或超限时抛出异常以阻断后续 Root 写入。
     */
    fun copyArchive(source: File, snapshot: File) {
        require(Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS))
        require(source.length() in 1L..MAX_BYTES)
        Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
            snapshot.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val size = input.read(buffer)
                    if (size < 0) break
                    total += size
                    require(total <= MAX_BYTES)
                    output.write(buffer, 0, size)
                }
            }
        }
    }

    /**
     * 用严格 UTF-8 解码流式读取完整 XML，限制嵌套深度并禁用文档类型及外部实体。
     * 只检查系统配置的必要结构，保留厂商自定义节点和加密凭据，拒绝用空网络列表覆盖设备配置。
     *
     * @param snapshot 本次独占、复制已结束的私有文件。
     * @return 结构完整的网络数，文件不可读、格式不符或没有网络时返回零。
     */
    fun networkCount(snapshot: File): Int {
        if (snapshot.length() !in 1L..MAX_BYTES) return 0
        return try {
            InputStreamReader(snapshot.inputStream(), Charsets.UTF_8.newDecoder()).use { reader ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                parser.setInput(reader)
                var version = false
                var listSeen = false
                var inList = false
                var inNetwork = false
                var inConfig = false
                var hasSsid = false
                var count = 0
                while (true) {
                    when (parser.nextToken()) {
                        XmlPullParser.END_DOCUMENT -> break
                        XmlPullParser.DOCDECL -> return 0
                        XmlPullParser.ENTITY_REF -> if (parser.text == null) return 0
                        XmlPullParser.START_TAG -> {
                            if (parser.depth > 64) return 0
                            when (parser.depth) {
                                1 -> if (parser.name != "WifiConfigStoreData") return 0
                                2 -> when (parser.name) {
                                    "int" -> if (parser.getAttributeValue(null, "name") == "Version") {
                                        val value = parser.getAttributeValue(null, "value")?.toIntOrNull()
                                        if (version || value == null || value <= 0) return 0
                                        version = true
                                    }
                                    "NetworkList" -> {
                                        if (listSeen) return 0
                                        listSeen = true
                                        inList = true
                                    }
                                }
                                3 -> if (inList && parser.name == "Network") {
                                    inNetwork = true
                                    hasSsid = false
                                }
                                4 -> inConfig = inNetwork && parser.name == "WifiConfiguration"
                                5 -> if (inConfig && parser.name == "string" &&
                                    parser.getAttributeValue(null, "name") == "SSID"
                                ) {
                                    // 只判断标识是否为空，禁止将解析到的值写入日志或结果。
                                    if (parser.nextText().isBlank()) return 0
                                    hasSsid = true
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> when (parser.depth) {
                            4 -> inConfig = false
                            3 -> if (inNetwork) {
                                if (!hasSsid) return 0
                                count++
                                inNetwork = false
                            }
                            2 -> inList = false
                        }
                    }
                }
                if (version) count else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * 以应用权限在归档目标的同目录写入临时文件，完成后原子替换旧备份。
     *
     * @param snapshot 已通过校验的私有快照。
     * @param destination 既有归档契约中的固定文件路径。
     * @return 成功时正常返回，写入或原子替换失败时保留旧备份并向调用方抛出异常。
     */
    fun publish(snapshot: File, destination: File) {
        val directory = requireNotNull(destination.parentFile).toPath()
        val temporary = Files.createTempFile(directory, ".wifi-", ".tmp")
        try {
            snapshot.inputStream().use { input ->
                temporary.toFile().outputStream().use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            Files.move(temporary, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.toFile().delete()
        }
    }
}
