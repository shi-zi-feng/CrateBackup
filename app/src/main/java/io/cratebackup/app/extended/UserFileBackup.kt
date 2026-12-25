package io.cratebackup.app.extended

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.ExtendedDataEstimate
import io.cratebackup.app.domain.ExtendedDataType
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 将多个 SAF 或 Root 可访问目录分别打包，并保留各自的恢复目标。
 */
internal object UserFileBackup {
    /** 保存当前勾选项与历史原目录标识的私有配置名称。 */
    private const val PREFERENCES = "user_file_backup"

    /**
     * 描述目录树中的一个 SAF 文档，文档标识仅用于当前提供方。
     *
     * @property id 提供方返回的不透明文档 ID。
     * @property name 显示名称。
     * @property mimeType 文档类型。
     * @property size 已知的文件大小，未知时为零。
     */
    data class SourceDocument(val id: String, val name: String, val mimeType: String, val size: Long) {
        /** 是否为可枚举子项的文件夹。 */
        val isDirectory: Boolean get() = mimeType == Document.MIME_TYPE_DIR
    }

    /**
     * 保存供单次备份读取的选项快照。
     *
     * @property tree SAF 来源目录树，为空时表示 Root 可访问的当前存储目录。
     * @property name 来源目录的显示名称。
     * @property documentIds 勾选的直属子项；为空时打包整个来源目录的内容。
     * @property rootPath Root 可访问目录相对于当前用户共享存储根目录的路径。
     */
    data class Selection(
        val tree: Uri?,
        val name: String,
        val documentIds: Set<String>,
        val rootPath: String? = null
    ) {
        /** 用于合并同一来源的勾选项和检索本机原目录授权。 */
        val location: String get() = tree?.toString() ?: "root:${rootPath.orEmpty()}"
    }

    /**
     * 汇总每个来源的写入结果，目录复用不计为同名文件跳过。
     *
     * @property restored 新建成功的文件和目录数量。
     * @property skipped 因同名已有文件而跳过的数量。
     * @property failed 失败的文件和目录数量。
     */
    data class RestoreCounts(val restored: Int, val skipped: Int, val failed: Int)

    /**
     * 持久化来源目录的读取授权，并在提供方允许时保存恢复所需的写入授权。
     *
     * @param resolver 当前应用的内容解析器。
     * @param tree 系统选择器返回的目录树。
     * @throws SecurityException 读取权限不可持久化时抛出。
     */
    fun keepSourcePermission(resolver: ContentResolver, tree: Uri) {
        try {
            resolver.takePersistableUriPermission(
                tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * 读取当前备份配置。配置损坏时引导重新选择，后台任务仅接收一个配置快照。
     *
     * @param context 应用上下文。
     * @return 已保存的来源列表，无有效配置时返回空列表。
     */
    fun selections(context: Context): List<Selection> =
        decodeSelections(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString("selection", null))

    /**
     * 解码多目录选择，兼容已有的单目录配置。异常配置回退为空列表。
     *
     * @param text 配置内容或界面保存的选择快照。
     * @return 每个来源只有一项的选择列表。
     */
    fun decodeSelections(text: String?): List<Selection> = runCatching {
        val values = when (val parsed = JSONTokener(text ?: "[]").nextValue()) {
            is JSONObject -> JSONArray().put(parsed)
            is JSONArray -> parsed
            else -> return emptyList()
        }
        (0 until values.length()).map { index ->
            val json = values.getJSONObject(index)
            val location = json.getString("tree")
            val isLegacyDownload = location == "root-download"
            val isRootPath = location.startsWith("root:") || isLegacyDownload
            val tree = if (isRootPath) null else Uri.parse(location).also {
                require(it.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(it))
            }
            val ids = json.getJSONArray("ids")
            val rootPath = if (isLegacyDownload) "Download" else if (isRootPath) location.removePrefix("root:") else null
            require(rootPath == null || rootPath.split('/').all { it.isEmpty() || UserFileManifest.isValidName(it) })
            Selection(
                tree,
                json.getString("name"),
                (0 until ids.length()).mapTo(LinkedHashSet()) { ids.getString(it) },
                rootPath
            )
        }.distinctBy { it.location }
    }.getOrDefault(emptyList())

    /**
     * 编码各目录的勾选状态，支持界面在系统选择器前后重新创建。
     *
     * @param selections 用户已添加的目录列表。
     * @return 完整选择快照的 JSON。
     */
    fun encodeSelections(selections: List<Selection>): String = JSONArray().apply {
        selections.forEach {
            put(JSONObject()
                .put("tree", it.tree?.toString() ?: it.location)
                .put("name", it.name)
                .put("rootPath", it.rootPath.orEmpty())
                .put("ids", JSONArray(it.documentIds.toList())))
        }
    }.toString()

    /**
     * 以一次配置事务保存全部目录和勾选项。
     *
     * @param context 应用上下文。
     * @param selections 用户确认的来源及选项。
     */
    fun saveSelections(context: Context, selections: List<Selection>) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit().putString("selection", encodeSelections(selections)).apply()
    }

    /**
     * 在 IO 协程中读取目录直属子项。提供方查询失败时抛出异常，避免将读取失败误判为空目录。
     *
     * @param resolver 当前应用的内容解析器。
     * @param tree 已获读取权限的目录树。
     * @param parentId 待查询的父文档 ID，默认查询目录树的根。
     * @return 文件和文件夹的元数据列表。
     */
    fun listChildren(
        resolver: ContentResolver,
        tree: Uri,
        parentId: String = DocumentsContract.getTreeDocumentId(tree)
    ): List<SourceDocument> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
        return resolver.query(children, columns, null, null, null)?.use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(SourceDocument(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getLong(3)))
                }
            }
        } ?: throw IOException("无法列出文件夹内容")
    }

    /**
     * 在 IO 协程中估计已选直属项。目录体积在打包时递归确定，避免反复扫描整棵树。
     *
     * @param context 应用上下文。
     * @param rootShell 用于读取用户主动添加的 Root 目录。
     * @return 可读状态、直属项计数及已知普通文件大小。
     */
    suspend fun estimate(context: Context, rootShell: RootShellHelper): ExtendedDataEstimate {
        val type = ExtendedDataType.FILES
        val selections = selections(context)
        if (selections.isEmpty()) return ExtendedDataEstimate(type, available = false, summaryText = "请选择文件或文件夹")
        val selected = selections.flatMap { selectedDocuments(context, rootShell, it) }
        return ExtendedDataEstimate(
            type = type,
            itemCount = selected.size,
            estimatedSizeBytes = selected.sumOf { it.size.coerceAtLeast(0) },
            summaryText = "${selections.size} 个来源 · ${selected.size} 个直属项"
        )
    }

    /**
     * 按已保存的 ID 根据当前目录重新解析勾选项。被移动或删除的项目会令本次备份失败。
     *
     * @param context 应用上下文。
     * @param rootShell 用于枚举 Root 目录。
     * @param selection 本次备份的来源及勾选快照。
     * @return 本次将打包的直属项。
     */
    private suspend fun selectedDocuments(
        context: Context,
        rootShell: RootShellHelper,
        selection: Selection
    ): List<SourceDocument> {
        val children = selection.tree?.let { listChildren(context.contentResolver, it) }
            ?: RootStorageFiles.list(context, rootShell, selection.rootPath.orEmpty())
        if (selection.documentIds.isEmpty()) return children
        val selected = children.filter { it.id in selection.documentIds }
        check(selected.mapTo(HashSet()) { it.id } == selection.documentIds) { "所选项目已变动，请重新选择" }
        return selected
    }

    /**
     * 在流水线的 IO 协程中分别暂存各来源及其清单。任一来源失败时由流水线清理全部暂存内容。
     *
     * @param context 应用上下文。
     * @param extendedDir 归档暂存区的扩展数据目录。
     * @param rootShell 访问当前用户 Root 目录的特权助手。
     * @param shouldCancel 供枚举和字节复制检查的取消回调。
     * @return 扫描及完整复制结果。
     */
    suspend fun backup(
        context: Context,
        extendedDir: File,
        rootShell: RootShellHelper,
        shouldCancel: () -> Boolean
    ): ExtendedContentResult {
        val selections = selections(context)
        if (selections.isEmpty()) return ExtendedContentResult(false, 0, "请先选择要备份的文件或文件夹")
        try {
            val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            val bindings = prefs.edit()
            var count = 0
            for (selection in selections) {
                checkCancelled(shouldCancel)
                val sourceKey = "tree:${selection.location}"
                val originId = prefs.getString(sourceKey, null)
                    ?.takeIf(UserFileManifest::isValidOriginId) ?: UUID.randomUUID().toString()
                val payload = File(extendedDir, "user_files/sources/$originId/data")
                check(payload.mkdirs())
                val documents = selectedDocuments(context, rootShell, selection)
                check(documents.isNotEmpty())
                val entries = if (selection.tree != null) {
                    stageTree(context.contentResolver, selection.tree, documents, payload, shouldCancel)
                } else {
                    RootStorageFiles.stage(
                        context,
                        rootShell,
                        payload,
                        selection.rootPath.orEmpty(),
                        documents.map { it.id },
                        shouldCancel
                    )
                    stagedDownloadEntries(payload, shouldCancel)
                }
                check(entries.isNotEmpty())
                val manifest = UserFileManifest(originId, entries, selection.name)
                File(payload.parentFile, "manifest.json").writeText(manifest.encode(), Charsets.UTF_8)
                bindings.putString(sourceKey, originId).putString("origin:$originId", selection.location)
                count += entries.size
            }
            // 来源标识与目标授权的映射只保存在本机，归档清单不携带可直接写入的路径。
            check(bindings.commit())
            return ExtendedContentResult(true, count, "已整理 ${selections.size} 个来源、$count 项内容")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return ExtendedContentResult(false, 0, "无法完整读取所选内容，请检查目录授权、文件状态和剩余空间")
        }
    }

    /**
     * 枚举并暂存一处 SAF 来源。目录按父先子后的顺序写入，拒绝重名和循环引用。
     *
     * @param resolver 当前应用的内容解析器。
     * @param tree 已授权的来源目录树。
     * @param documents 用户勾选的直属项目。
     * @param payload 此来源的私有暂存目录。
     * @param shouldCancel 供目录枚举与字节复制检查的取消回调。
     * @return 对应此来源的全部目录和文件条目。
     */
    private fun stageTree(
        resolver: ContentResolver,
        tree: Uri,
        documents: List<SourceDocument>,
        payload: File,
        shouldCancel: () -> Boolean
    ): List<UserFileEntry> {
        val pending = ArrayDeque(documents.map { "" to it })
        val entries = ArrayList<UserFileEntry>()
        val visitedIds = hashSetOf(DocumentsContract.getTreeDocumentId(tree))
        val paths = HashSet<String>()
        while (pending.isNotEmpty()) {
            checkCancelled(shouldCancel)
            val (parent, document) = pending.removeFirst()
            require(UserFileManifest.isValidName(document.name) && visitedIds.add(document.id))
            val path = if (parent.isEmpty()) document.name else "$parent/${document.name}"
            require(paths.add(path))
            val target = File(payload, path)
            val byteCount = if (document.isDirectory) {
                check(target.mkdir())
                listChildren(resolver, tree, document.id).forEach { pending.addLast(path to it) }
                0L
            } else {
                val source = DocumentsContract.buildDocumentUriUsingTree(tree, document.id)
                val input = resolver.openInputStream(source) ?: throw IOException("无法打开源文件")
                input.use { target.outputStream().use { output -> copy(it, output, shouldCancel) } }
            }
            entries += UserFileEntry(path, document.mimeType, byteCount)
        }
        return entries
    }

    /**
     * 从原生助手暂存的普通文件与目录生成清单，以便后续仍可选择普通 SAF 恢复位置。
     *
     * @param payload 应用私有暂存目录。
     * @param shouldCancel 取消回调。
     * @return 原始层级及文件大小。
     */
    private fun stagedDownloadEntries(payload: File, shouldCancel: () -> Boolean): List<UserFileEntry> =
        payload.walkTopDown().drop(1).map { file ->
            checkCancelled(shouldCancel)
            require(!Files.isSymbolicLink(file.toPath()) && UserFileManifest.isValidName(file.name))
            val mime = if (file.isDirectory) Document.MIME_TYPE_DIR else
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
            UserFileEntry(file.relativeTo(payload).invariantSeparatorsPath, mime, if (file.isDirectory) 0 else file.length())
        }.toList()

    /**
     * 在 IO 协程中检查归档内容并恢复到原目录或本次另选的目录。按路径合并目录，同名文件跳过。
     *
     * @param context 应用上下文。
     * @param extendedDir 已解包的扩展数据目录。
     * @param overrideTree 用户为本次恢复显式选择的目标目录，为空时使用本机保存的原目录。
     * @param rootShell 仅在本机已保存下载目录来源时使用的特权助手。
     * @param shouldCancel 供清单校验和流式复制检查的取消回调。
     * @return 已恢复、已跳过及失败数量。取消时清理当前未完成文件，保留已完成条目。
     */
    suspend fun restore(
        context: Context,
        extendedDir: File,
        overrideTree: Uri?,
        rootShell: RootShellHelper,
        shouldCancel: () -> Boolean
    ): ExtendedContentResult {
        val bundle = File(extendedDir, "user_files")
        val sources = try {
            UserFileManifest.readFromBundle(bundle) { checkCancelled(shouldCancel) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return ExtendedContentResult(false, 0, "文件清单损坏或归档内容不完整")
        }
        val prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val usedAlternateNames = HashSet<String>()
        var restored = 0
        var skipped = 0
        var failed = 0
        var inaccessibleSources = 0
        for ((manifest, payload) in sources) {
            checkCancelled(shouldCancel)
            val location = prefs.getString("origin:${manifest.originId}", null)
            val counts = try {
                if (overrideTree == null && location?.startsWith("root:") == true) {
                    RootStorageFiles.restore(
                        context,
                        rootShell,
                        payload,
                        location.removePrefix("root:"),
                        manifest.entries,
                        shouldCancel
                    )
                } else {
                    val tree = overrideTree ?: location?.let(Uri::parse)
                        ?.takeIf { uri ->
                            context.contentResolver.persistedUriPermissions.any {
                                it.uri == uri && it.isReadPermission && it.isWritePermission
                            }
                        }
                    val root = tree?.let { DocumentFile.fromTreeUri(context, it) }
                    check(tree != null && root?.isDirectory == true && root.canWrite())
                    val alternateFolder = if (overrideTree != null && sources.size > 1) {
                        val label = manifest.sourceName.takeIf(UserFileManifest::isValidName) ?: "备份来源"
                        var name = label
                        var suffix = 1
                        while (!usedAlternateNames.add(name.lowercase())) name = "$label (${++suffix})"
                        name
                    } else {
                        null
                    }
                    restoreTree(context.contentResolver, tree, alternateFolder, manifest, payload, shouldCancel)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                inaccessibleSources++
                RestoreCounts(0, 0, manifest.entries.size)
            }
            restored += counts.restored
            skipped += counts.skipped
            failed += counts.failed
        }
        val hint = if (inaccessibleSources > 0) "。有 $inaccessibleSources 个来源无法访问，请检查原目录权限或另选目录" else ""
        return ExtendedContentResult(failed == 0, restored, "已恢复 $restored 项，跳过同名文件 $skipped 项，失败 $failed 项$hint")
    }

    /**
     * 将单一来源写入已授权的目录，逐个跳过同名文件并保留其他来源的独立处理能力。
     *
     * @param resolver 当前应用的内容解析器。
     * @param tree 恢复目标目录树。
     * @param alternateFolder 多来源另选同一目标时为该来源分配的独立子目录名。
     * @param manifest 本来源经验证的归档清单。
     * @param payload 已解包的来源载荷。
     * @param shouldCancel 恢复取消回调。
     * @return 本来源的恢复计数。
     */
    private fun restoreTree(
        resolver: ContentResolver,
        tree: Uri,
        alternateFolder: String?,
        manifest: UserFileManifest,
        payload: File,
        shouldCancel: () -> Boolean
    ): RestoreCounts {
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val rootId = if (alternateFolder == null) {
            treeId
        } else {
            val existing = listChildren(resolver, tree, treeId).filter { it.name == alternateFolder }
            if (existing.isEmpty()) {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, treeId)
                publish(resolver, parent, UserFileEntry(alternateFolder, Document.MIME_TYPE_DIR, 0), payload, shouldCancel).id
            } else {
                existing.single().also { check(it.isDirectory) }.id
            }
        }
        val dirs = hashMapOf("" to rootId)
        val childrenByParent = HashMap<String, MutableMap<String, List<SourceDocument>>>()
        var restored = 0
        var skipped = 0
        var failed = 0
        for (entry in manifest.entries) {
            checkCancelled(shouldCancel)
            val parentId = dirs[entry.path.substringBeforeLast('/', "")]
            if (parentId == null) {
                failed++
                continue
            }
            try {
                val name = entry.path.substringAfterLast('/')
                val children = childrenByParent.getOrPut(parentId) {
                    listChildren(resolver, tree, parentId).groupBy { it.name }.toMutableMap()
                }
                val matches = children[name].orEmpty()
                if (matches.isNotEmpty()) {
                    val existing = matches.singleOrNull()
                    when {
                        entry.isDirectory && existing?.isDirectory == true -> dirs[entry.path] = existing.id
                        !entry.isDirectory && existing?.isDirectory == false -> skipped++
                        else -> failed++
                    }
                    continue
                }

                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
                val created = publish(resolver, parent, entry, File(payload, entry.path), shouldCancel)
                children[name] = listOf(created)
                if (entry.isDirectory) dirs[entry.path] = created.id
                restored++
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed++
            }
        }
        return RestoreCounts(restored, skipped, failed)
    }

    /**
     * 创建单项目标并验证提供方最终使用的原始文件名。写入或取消失败时删除本次创建的文档。
     *
     * @param resolver 当前应用的内容解析器。
     * @param parent 已验证可写的父文档 URI。
     * @param entry 归档中的文件/目录条目。
     * @param source 与文件条目对应的已解包文件。
     * @param shouldCancel 复制前与复制期间的取消回调。
     * @return 恢复后的文档标识和类型。
     */
    private fun publish(
        resolver: ContentResolver,
        parent: Uri,
        entry: UserFileEntry,
        source: File,
        shouldCancel: () -> Boolean
    ): SourceDocument {
        val name = entry.path.substringAfterLast('/')
        var created = DocumentsContract.createDocument(resolver, parent, entry.mimeType, name)
            ?: throw IOException("无法创建目标文档")
        try {
            if (displayName(resolver, created) != name) {
                // 提供方可能根据 MIME 类型添加扩展名，恢复时必须确认最终名称与归档一致。
                created = DocumentsContract.renameDocument(resolver, created, name) ?: throw IOException("无法恢复原名称")
                check(displayName(resolver, created) == name)
            }
            if (!entry.isDirectory) {
                val output = resolver.openOutputStream(created, "w") ?: throw IOException("无法写入目标文件")
                output.use {
                    check(source.inputStream().use { input -> copy(input, it, shouldCancel) } == entry.byteCount)
                }
            }
            return SourceDocument(DocumentsContract.getDocumentId(created), name, entry.mimeType, entry.byteCount)
        } catch (failure: Exception) {
            runCatching { DocumentsContract.deleteDocument(resolver, created) }
            throw failure
        }
    }

    /**
     * 查询文档的实际名称，以识别文档提供方自动改名行为。
     *
     * @param resolver 当前应用的内容解析器。
     * @param uri 待确认名称的文档 URI。
     * @return 提供方返回的名称，查询不到时为空。
     */
    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    /**
     * 以固定大小缓冲区复制二进制文件并在块间响应取消。
     *
     * @param input 来源文件流，由调用方关闭。
     * @param output 目标文件流，由调用方关闭。
     * @param shouldCancel 取消回调。
     * @return 已写入的实际字节数。
     */
    private fun copy(input: InputStream, output: OutputStream, shouldCancel: () -> Boolean): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 16)
        var total = 0L
        while (true) {
            checkCancelled(shouldCancel)
            val read = input.read(buffer)
            if (read < 0) return total
            output.write(buffer, 0, read)
            total += read
        }
    }

    /**
     * 在取消时终止文件枚举或复制，交由流水线收尾。
     *
     * @param shouldCancel 取消回调。
     */
    private fun checkCancelled(shouldCancel: () -> Boolean) {
        if (shouldCancel()) throw CancellationException("已取消文件操作")
    }
}
