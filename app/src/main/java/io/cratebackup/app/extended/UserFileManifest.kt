package io.cratebackup.app.extended

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import org.json.JSONArray
import org.json.JSONObject

/**
 * 文件与文件夹归档的目录清单。记录恢复层级，并通过仅本机认识的标识查找原目录授权。
 *
 * @property originId 本机原目录标识。归档中无需保存提供方的 URI。
 * @property entries 按父目录先于子项的顺序记录的归档条目。
 * @property sourceName 来源目录的叶名，用于另选共同恢复位置时区分多个来源。
 */
internal data class UserFileManifest(
    val originId: String,
    val entries: List<UserFileEntry>,
    val sourceName: String = ""
) {
    /**
     * 序列化可随归档携带的清单，写入方负责使用 UTF-8。
     *
     * @return 包含格式版本、原目录标识与目录树的 JSON 文本。
     */
    fun encode(): String = JSONObject()
        .put("version", 1)
        .put("originId", originId)
        .put("sourceName", sourceName)
        .put("entries", JSONArray().apply {
            entries.forEach { entry ->
                put(JSONObject()
                    .put("path", entry.path)
                    .put("mime", entry.mimeType)
                    .put("bytes", entry.byteCount))
            }
        })
        .toString()

    companion object {
        /**
         * 在 IO 协程中读取全部来源清单，兼容把单来源直接放在归档根目录的旧版布局。
         *
         * @param bundle 解包后的文件归档目录。
         * @param checkCancelled 在清单与文件之间调用的取消检查，可抛出取消异常。
         * @return 每个已验证清单及其独立的载荷目录。损坏清单或载荷缺失时抛出异常。
         */
        fun readFromBundle(bundle: File, checkCancelled: () -> Unit): List<Pair<UserFileManifest, File>> {
            val sourceRoot = File(bundle, "sources")
            val folders = if (sourceRoot.exists()) {
                sourceRoot.listFiles()?.sortedBy { it.name }.orEmpty().also { require(it.isNotEmpty()) }
            } else {
                listOf(bundle)
            }
            return folders.map { directory ->
                checkCancelled()
                val manifest = decode(File(directory, "manifest.json").readText(Charsets.UTF_8))
                require(directory == bundle || directory.name == manifest.originId)
                val data = File(directory, "data")
                manifest.entries.filterNot { it.isDirectory }.forEach { entry ->
                    checkCancelled()
                    val sourcePath = resolveRegularFileNoFollow(data, entry.path)
                    // 仅允许普通非链接文件，避免载荷目录中的符号链接读取归档外的宿主文件。
                    require(sourcePath != null && Files.size(sourcePath) == entry.byteCount)
                }
                manifest to data
            }
        }

        /**
         * 在写入目标之前验证清单格式、路径与父子关系，损坏条目抛出解析或参数异常。
         *
         * @param text 已按 UTF-8 读取的清单文本。
         * @return 可按顺序恢复的文件清单。
         */
        fun decode(text: String): UserFileManifest {
            val json = JSONObject(text)
            require(json.getInt("version") == 1)
            val originId = json.getString("originId")
            require(isValidOriginId(originId))
            val entries = json.getJSONArray("entries")
            require(entries.length() > 0)
            val knownPaths = HashSet<String>()
            val folders = HashSet<String>()
            val decoded = (0 until entries.length()).map { index ->
                val item = entries.getJSONObject(index)
                val path = item.getString("path")
                require(path.split('/').all(::isValidName) && knownPaths.add(path))
                val parent = path.substringBeforeLast('/', "")
                require(parent.isEmpty() || parent in folders)
                val entry = UserFileEntry(path, item.getString("mime"), item.getLong("bytes"))
                require(entry.byteCount >= 0 && entry.mimeType.isNotBlank())
                if (entry.isDirectory) {
                    require(entry.byteCount == 0L)
                    folders += path
                }
                entry
            }
            return UserFileManifest(originId, decoded, json.optString("sourceName"))
        }

        /**
         * 验证来源标识可作为唯一的载荷目录名。
         *
         * @param id 清单记录的 UUID。
         * @return 标准小写 UUID 格式时为真。
         */
        fun isValidOriginId(id: String): Boolean =
            id.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))

        /**
         * 检查单层名称是否可在原生归档与 SAF 中按同一名称定位。
         *
         * @param name 文件或文件夹的单层名称。
         * @return 非空且不含越界路径成分时为真。
         */
        fun isValidName(name: String): Boolean =
            name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it == '\u0000' }

        /**
         * 逐层校验相对路径下的目录与目标文件均非符号链接，防止通过载荷内链接逃逸出 `data/`。
         *
         * @param root 已解包来源的 `data` 根目录。
         * @param relativePath 已通过 [decode] 验证的相对路径。
         * @return 校验通过时返回目标 [Path]；任一层为符号链接或文件类型不符时返回 `null`。
         */
        private fun resolveRegularFileNoFollow(root: File, relativePath: String): Path? {
            val rootPath = root.toPath()
            if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) return null
            val parts = relativePath.split('/')
            var current = rootPath
            for (index in parts.indices) {
                current = current.resolve(parts[index])
                val isLeaf = index == parts.lastIndex
                val valid = if (isLeaf) {
                    Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS)
                } else {
                    Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)
                }
                if (!valid) return null
            }
            return current
        }
    }
}

/**
 * 记录文件类型及字节数，使空目录也能从清单独立恢复。
 *
 * @property path 相对于来源目录的归档路径。
 * @property mimeType SAF 文档类型，目录使用 Android 目录类型。
 * @property byteCount 普通文件的实际备份字节数，目录为零。
 */
internal data class UserFileEntry(val path: String, val mimeType: String, val byteCount: Long) {
    /** 是否需要创建目录并恢复其子项。 */
    val isDirectory: Boolean get() = mimeType == "vnd.android.document/directory"
}
