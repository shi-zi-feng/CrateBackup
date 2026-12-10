package io.cratebackup.app.extended

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import io.cratebackup.app.data.RootShellHelper
import io.cratebackup.app.domain.ExtendedBackupResult
import io.cratebackup.app.domain.ExtendedDataEstimate
import io.cratebackup.app.domain.ExtendedDataType
import io.cratebackup.app.domain.MediaKind
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 扩展个人与系统数据备份/恢复服务。
 *
 * 支持将个人数据文件与系统配置备份至 `<backupDir>/extended/`，
 * 并在具备对应运行时权限或 Root 权限时执行安全恢复：
 * - [ExtendedDataType.CONTACTS]：联系人（姓名 + 电话号码）；
 * - [ExtendedDataType.SMS]：短信记录（只读导出，恢复时返回合规说明，遵循 Android 默认短信应用写入限制）；
 * - [ExtendedDataType.CALL_LOGS]：通话记录（导出与批量回写）；
 * - [ExtendedDataType.WIFI_CONFIG]：已保存 Wi-Fi 配置（需 Root，备份/还原 `WifiConfigStore.xml`）；
 * - [ExtendedDataType.LAUNCHER_LAYOUT]：默认桌面布局（需 Root，备份/还原默认启动器的 `databases` 与 `shared_prefs`）；
 * - [ExtendedDataType.NOTES] 与 [ExtendedDataType.RECORDINGS]：用户选择的笔记或录音文件夹；
 * - [ExtendedDataType.PHOTOS] 与 [ExtendedDataType.VIDEOS]：按文件夹细选备份与恢复的相册照片、视频；
 * - 历史兼容项 [ExtendedDataType.PHOTOS_VIDEOS]：旧版合并相册归档的向后兼容入口。
 *
 * 严格隐私约束：禁止在任何日志中输出联系人姓名、手机号、短信正文、通话记录或 Wi-Fi 密码。
 *
 * @property context 应用上下文，用于访问 ContentResolver 与包管理器。
 * @property rootShellHelper Root 特权命令执行助手。
 * @property mediaFolderScanner 相册双引擎（Rust vs MediaStore）文件夹扫描器。
 */
@Suppress("DEPRECATION")
class ExtendedDataBackupService(
    private val context: Context,
    private val rootShellHelper: RootShellHelper = RootShellHelper(),
    private val mediaFolderScanner: MediaFolderScanner = MediaFolderScanner(context)
) {

    /**
     * 异步并行估算全部（或指定集合）扩展数据类型的条目数量与预计备份体积。
     *
     * 单项估算失败或缺少权限时不会中断其他项，而是在对应 [ExtendedDataEstimate] 中标记状态与提示文案。
     *
     * @param rootAvailable 当前设备是否已检测到可用 Root 权限。
     * @param types 需要统计的扩展数据类型列表，默认为 [ExtendedDataType.selectableEntries]。
     * @return 按 [ExtendedDataType] 索引的预计统计映射表。
     */
    suspend fun estimateAllExtendedData(
        rootAvailable: Boolean = false,
        types: List<ExtendedDataType> = ExtendedDataType.selectableEntries
    ): Map<ExtendedDataType, ExtendedDataEstimate> = withContext(Dispatchers.IO) {
        coroutineScope {
            types.map { type ->
                async {
                    type to estimateSingleExtendedData(type = type, rootAvailable = rootAvailable)
                }
            }.awaitAll().toMap(LinkedHashMap())
        }
    }

    /**
     * 异步估算单个扩展数据类型的条目数量与预计占用字节数。
     *
     * @param type 目标扩展数据类型。
     * @param rootAvailable 当前设备是否具备 Root 权限。
     * @return 结构化预计统计结果 [ExtendedDataEstimate]。
     */
    suspend fun estimateSingleExtendedData(
        type: ExtendedDataType,
        rootAvailable: Boolean = false
    ): ExtendedDataEstimate = withContext(Dispatchers.IO) {
        val startedMs = System.currentTimeMillis()
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> estimateContacts(startedMs)
                ExtendedDataType.SMS -> estimateSms(startedMs)
                ExtendedDataType.CALL_LOGS -> estimateCallLogs(startedMs)
                ExtendedDataType.WIFI_CONFIG -> estimateWifiConfig(rootAvailable, startedMs)
                ExtendedDataType.LAUNCHER_LAYOUT -> estimateLauncherLayout(rootAvailable, startedMs)
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> estimateSelectedSafFolder(type, startedMs)

                ExtendedDataType.PHOTOS -> estimateMediaKind(type, MediaKind.PHOTOS)
                ExtendedDataType.VIDEOS -> estimateMediaKind(type, MediaKind.VIDEOS)
                ExtendedDataType.PHOTOS_VIDEOS -> estimateLegacyPhotosVideos(startedMs)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "估算扩展数据体积失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedDataEstimate(
                type = type,
                available = false,
                summaryText = "统计失败",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L),
                errorMessage = t.message ?: t.javaClass.simpleName
            )
        }
    }

    /**
     * 批量备份用户选中的全部扩展数据类型。
     *
     * 单项失败不会阻断其余项目的备份执行。
     *
     * @param types 需要备份的扩展数据类型集合。
     * @param backupDirPath 本地备份根目录绝对路径（将在其下创建 `extended/` 子目录）。
     * @return 按枚举声明顺序排列的单项备份结果列表。
     */
    suspend fun backupSelected(
        types: Set<ExtendedDataType>,
        backupDirPath: String
    ): List<ExtendedBackupResult> = withContext(Dispatchers.IO) {
        val ordered = ExtendedDataType.entries.filter { it in types }
        ordered.map { type -> backupSingle(type, backupDirPath) }
    }

    /**
     * 执行单个扩展数据类型的备份。
     *
     * @param type 目标扩展数据类型。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @param selectedMediaFolders 可选的相册文件夹白名单（仅对 [ExtendedDataType.PHOTOS] / [ExtendedDataType.VIDEOS] 生效；
     * 为 `null` 时自动遵循 [io.cratebackup.app.data.ExtendedDataSourceStore] 持久化勾选范围）。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化备份结果 [ExtendedBackupResult]。
     */
    suspend fun backupSingle(
        type: ExtendedDataType,
        backupDirPath: String,
        selectedMediaFolders: Set<String>? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedBackupResult = withContext(Dispatchers.IO) {
        val extendedDir = resolveExtendedDir(backupDirPath)
        val coroutineContext = currentCoroutineContext()
        val isCancelled = { shouldCancel() || !coroutineContext.isActive }
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> backupContacts(extendedDir)
                ExtendedDataType.SMS -> backupSms(extendedDir)
                ExtendedDataType.CALL_LOGS -> backupCallLogs(extendedDir)
                ExtendedDataType.WIFI_CONFIG -> backupWifiConfig(extendedDir)
                ExtendedDataType.LAUNCHER_LAYOUT -> backupLauncherLayout(extendedDir)
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> ExtendedArchiveContent.backupSelectedFolder(context, type, extendedDir, isCancelled)
                    .toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS -> ExtendedArchiveContent.backupPhotos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.VIDEOS -> ExtendedArchiveContent.backupVideos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS_VIDEOS -> ExtendedArchiveContent.backupGallery(context, extendedDir, isCancelled)
                    .toBackupResult(type, extendedDir)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "备份扩展数据失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedBackupResult(
                type = type,
                success = false,
                itemCount = 0,
                filePath = "",
                message = "${type.label}备份失败：${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * 批量恢复用户选中的扩展数据类型。
     *
     * @param types 需要恢复的扩展数据类型集合。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @return 按枚举声明顺序排列的单项恢复结果列表。
     */
    suspend fun restoreSelected(
        types: Set<ExtendedDataType>,
        backupDirPath: String
    ): List<ExtendedBackupResult> = withContext(Dispatchers.IO) {
        val ordered = ExtendedDataType.entries.filter { it in types }
        ordered.map { type -> restoreSingle(type, backupDirPath) }
    }

    /**
     * 执行单个扩展数据类型的恢复。
     *
     * @param type 目标扩展数据类型。
     * @param backupDirPath 本地备份根目录绝对路径。
     * @param selectedMediaFolders 可选的相册文件夹白名单（仅对 [ExtendedDataType.PHOTOS] / [ExtendedDataType.VIDEOS] 生效；
     * 为 `null` 时恢复归档内该分类的全部文件夹）。
     * @param shouldCancel 取消状态检测回调。
     * @return 结构化恢复结果 [ExtendedBackupResult]。
     */
    suspend fun restoreSingle(
        type: ExtendedDataType,
        backupDirPath: String,
        selectedMediaFolders: Set<String>? = null,
        shouldCancel: () -> Boolean = { false }
    ): ExtendedBackupResult = withContext(Dispatchers.IO) {
        val extendedDir = resolveExtendedDir(backupDirPath)
        val coroutineContext = currentCoroutineContext()
        val isCancelled = { shouldCancel() || !coroutineContext.isActive }
        try {
            when (type) {
                ExtendedDataType.CONTACTS -> restoreContacts(extendedDir)
                ExtendedDataType.SMS -> restoreSms(extendedDir)
                ExtendedDataType.CALL_LOGS -> restoreCallLogs(extendedDir)
                ExtendedDataType.WIFI_CONFIG -> restoreWifiConfig(extendedDir)
                ExtendedDataType.LAUNCHER_LAYOUT -> restoreLauncherLayout(extendedDir)
                ExtendedDataType.NOTES,
                ExtendedDataType.RECORDINGS -> ExtendedArchiveContent.restoreSelectedFolder(context, type, extendedDir, isCancelled)
                    .toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS -> ExtendedArchiveContent.restorePhotos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.VIDEOS -> ExtendedArchiveContent.restoreVideos(
                    context = context,
                    extendedDir = extendedDir,
                    selectedFolders = selectedMediaFolders,
                    shouldCancel = isCancelled
                ).toBackupResult(type, extendedDir)
                ExtendedDataType.PHOTOS_VIDEOS -> ExtendedArchiveContent.restoreGallery(context, extendedDir, isCancelled)
                    .toBackupResult(type, extendedDir)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "恢复扩展数据失败 type=${type.name}: ${t.javaClass.simpleName}")
            ExtendedBackupResult(
                type = type,
                success = false,
                itemCount = 0,
                filePath = "",
                message = "${type.label}恢复失败：${t.message ?: t.javaClass.simpleName}"
            )
        }
    }

    /**
     * 检查当前进程是否已获得指定扩展数据类型的运行时权限（Root 类型返回 `true`，交由运行时 Root 校验）。
     *
     * @param type 扩展数据类型。
     * @param forWrite 是否检测写入权限（恢复场景）。
     * @return 已满足权限返回 `true`，缺少权限返回 `false`。
     */
    fun hasPermissionFor(type: ExtendedDataType, forWrite: Boolean = false): Boolean {
        val permission = when (type) {
            ExtendedDataType.CONTACTS -> if (forWrite) {
                Manifest.permission.WRITE_CONTACTS
            } else {
                Manifest.permission.READ_CONTACTS
            }

            ExtendedDataType.SMS -> Manifest.permission.READ_SMS

            ExtendedDataType.CALL_LOGS -> if (forWrite) {
                Manifest.permission.WRITE_CALL_LOG
            } else {
                Manifest.permission.READ_CALL_LOG
            }

            ExtendedDataType.WIFI_CONFIG,
            ExtendedDataType.LAUNCHER_LAYOUT,
            ExtendedDataType.NOTES,
            ExtendedDataType.RECORDINGS -> return true
            ExtendedDataType.PHOTOS -> return forWrite ||
                ExtendedArchiveContent.canReadMediaKind(context, MediaKind.PHOTOS)
            ExtendedDataType.VIDEOS -> return forWrite ||
                ExtendedArchiveContent.canReadMediaKind(context, MediaKind.VIDEOS)
            ExtendedDataType.PHOTOS_VIDEOS -> return forWrite ||
                ExtendedArchiveContent.hasVisualReadPermission(context)
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 备份联系人（姓名与全部关联电话号码）至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 联系人备份结果。
     */
    private fun backupContacts(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                message = "缺少读取联系人权限，请先授权后再备份"
            )
        }

        val resolver = context.contentResolver
        val contactsMap = LinkedHashMap<Long, MutableContactRecord>()

        // 第一步：读取 StructuredName，收集完整姓名字段
        val nameProjection = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
            ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME
        )
        resolver.query(
            ContactsContract.Data.CONTENT_URI,
            nameProjection,
            "${ContactsContract.Data.MIMETYPE} = ?",
            arrayOf(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE),
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.Data.CONTACT_ID)
            val displayIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME)
            val givenIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME)
            val familyIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME)

            while (cursor.moveToNext()) {
                if (idIdx < 0) continue
                val contactId = cursor.getLong(idIdx)
                val record = contactsMap.getOrPut(contactId) { MutableContactRecord() }
                if (displayIdx >= 0) {
                    cursor.getString(displayIdx)?.takeIf { it.isNotBlank() }?.let { record.displayName = it }
                }
                if (givenIdx >= 0) {
                    cursor.getString(givenIdx)?.takeIf { it.isNotBlank() }?.let { record.givenName = it }
                }
                if (familyIdx >= 0) {
                    cursor.getString(familyIdx)?.takeIf { it.isNotBlank() }?.let { record.familyName = it }
                }
            }
        }

        // 第二步：读取 Phone 表，补齐所有电话号码及类型标签
        val phoneProjection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.LABEL
        )
        resolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            phoneProjection,
            null,
            null,
            null
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val displayIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
            val labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)

            while (cursor.moveToNext()) {
                if (idIdx < 0 || numberIdx < 0) continue
                val contactId = cursor.getLong(idIdx)
                val number = cursor.getString(numberIdx)?.trim().orEmpty()
                if (number.isEmpty()) continue

                val record = contactsMap.getOrPut(contactId) { MutableContactRecord() }
                if (record.displayName.isBlank() && displayIdx >= 0) {
                    record.displayName = cursor.getString(displayIdx)?.trim().orEmpty()
                }
                val phoneType = if (typeIdx >= 0) {
                    cursor.getInt(typeIdx)
                } else {
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                }
                val phoneLabel = if (labelIdx >= 0) cursor.getString(labelIdx).orEmpty() else ""
                record.phones.add(PhoneEntry(number = number, type = phoneType, label = phoneLabel))
            }
        }

        val validContacts = contactsMap.values.filter {
            it.displayName.isNotBlank() || it.givenName.isNotBlank() || it.familyName.isNotBlank() || it.phones.isNotEmpty()
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.CONTACTS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", validContacts.size)
            val items = JSONArray()
            validContacts.forEach { contact ->
                val obj = JSONObject().apply {
                    put("displayName", contact.displayName)
                    put("givenName", contact.givenName)
                    put("familyName", contact.familyName)
                    val phonesArr = JSONArray()
                    contact.phones.distinctBy { it.number to it.type }.forEach { phone ->
                        phonesArr.put(
                            JSONObject().apply {
                                put("number", phone.number)
                                put("type", phone.type)
                                put("label", phone.label)
                            }
                        )
                    }
                    put("phones", phonesArr)
                }
                items.put(obj)
            }
            put("items", items)
        }

        val outFile = File(extendedDir, CONTACTS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.CONTACTS,
            success = true,
            itemCount = validContacts.size,
            filePath = outFile.absolutePath,
            message = "已备份 ${validContacts.size} 位联系人"
        )
    }

    /**
     * 从 UTF-8 JSON 文件通过 [ContentProviderOperation] 批量恢复联系人。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 联系人恢复结果。
     */
    private fun restoreContacts(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = true)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                message = "缺少写入联系人权限，请先授权后再恢复"
            )
        }

        val inFile = File(extendedDir, CONTACTS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CONTACTS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到联系人备份文件，请先执行备份"
            )
        }

        val root = JSONObject(inFile.readText(Charsets.UTF_8))
        val items = root.optJSONArray("items") ?: JSONArray()
        var restoredCount = 0

        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val displayName = obj.optString("displayName", "").trim()
            val givenName = obj.optString("givenName", "").trim()
            val familyName = obj.optString("familyName", "").trim()
            val phonesArr = obj.optJSONArray("phones") ?: JSONArray()

            val ops = ArrayList<ContentProviderOperation>()
            ops.add(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .build()
            )

            if (displayName.isNotEmpty() || givenName.isNotEmpty() || familyName.isNotEmpty()) {
                val nameBuilder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                    )
                if (displayName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                        displayName
                    )
                }
                if (givenName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME,
                        givenName
                    )
                }
                if (familyName.isNotEmpty()) {
                    nameBuilder.withValue(
                        ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME,
                        familyName
                    )
                }
                ops.add(nameBuilder.build())
            }

            for (p in 0 until phonesArr.length()) {
                val phoneObj = phonesArr.optJSONObject(p) ?: continue
                val number = phoneObj.optString("number", "").trim()
                if (number.isEmpty()) continue
                val phoneType = phoneObj.optInt(
                    "type",
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                )
                val phoneLabel = phoneObj.optString("label", "")
                val phoneBuilder = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(
                        ContactsContract.Data.MIMETYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                    )
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, number)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, phoneType)
                if (phoneLabel.isNotEmpty()) {
                    phoneBuilder.withValue(ContactsContract.CommonDataKinds.Phone.LABEL, phoneLabel)
                }
                ops.add(phoneBuilder.build())
            }

            if (ops.size > 1) {
                val applied = runCatching {
                    context.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                    true
                }.getOrDefault(false)
                if (applied) {
                    restoredCount++
                }
            }
        }

        return ExtendedBackupResult(
            type = ExtendedDataType.CONTACTS,
            success = true,
            itemCount = restoredCount,
            filePath = inFile.absolutePath,
            message = "已恢复 $restoredCount 位联系人"
        )
    }

    /**
     * 只读导出系统短信记录至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 短信备份结果。
     */
    private fun backupSms(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.SMS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = false,
                message = "缺少读取短信权限，请先授权后再备份"
            )
        }

        val projection = arrayOf(
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.THREAD_ID
        )

        val items = JSONArray()
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            projection,
            null,
            null,
            "${Telephony.Sms.DATE} DESC"
        )?.use { cursor ->
            val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
            val typeIdx = cursor.getColumnIndex(Telephony.Sms.TYPE)
            val readIdx = cursor.getColumnIndex(Telephony.Sms.READ)
            val threadIdx = cursor.getColumnIndex(Telephony.Sms.THREAD_ID)

            while (cursor.moveToNext()) {
                val obj = JSONObject().apply {
                    put("address", if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty() else "")
                    put("body", if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty() else "")
                    put("date", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                    put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else 1)
                    put("read", if (readIdx >= 0) cursor.getInt(readIdx) else 1)
                    put("threadId", if (threadIdx >= 0) cursor.getLong(threadIdx) else 0L)
                }
                items.put(obj)
            }
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.SMS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", items.length())
            put("items", items)
        }

        val outFile = File(extendedDir, SMS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.SMS,
            success = true,
            itemCount = items.length(),
            filePath = outFile.absolutePath,
            message = "已导出 ${items.length()} 条短信记录"
        )
    }

    /**
     * 校验已导出的短信备份文件并向用户说明 Android 默认短信应用写入限制。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 短信恢复提示结果。
     */
    private fun restoreSms(extendedDir: File): ExtendedBackupResult {
        val inFile = File(extendedDir, SMS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.SMS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到短信备份文件，请先执行备份"
            )
        }

        val root = JSONObject(inFile.readText(Charsets.UTF_8))
        val count = root.optJSONArray("items")?.length() ?: 0
        return ExtendedBackupResult(
            type = ExtendedDataType.SMS,
            success = true,
            itemCount = count,
            filePath = inFile.absolutePath,
            message = "已校验 $count 条短信备份（Android 系统仅允许默认短信应用写入短信库，备份文件已保留于扩展备份目录）"
        )
    }

    /**
     * 备份通话记录至 UTF-8 JSON 文件。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 通话记录备份结果。
     */
    private fun backupCallLogs(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = false)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                message = "缺少读取通话记录权限，请先授权后再备份"
            )
        }

        val projection = arrayOf(
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.CACHED_NAME
        )

        val items = JSONArray()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            projection,
            null,
            null,
            "${CallLog.Calls.DATE} DESC"
        )?.use { cursor ->
            val numIdx = cursor.getColumnIndex(CallLog.Calls.NUMBER)
            val typeIdx = cursor.getColumnIndex(CallLog.Calls.TYPE)
            val dateIdx = cursor.getColumnIndex(CallLog.Calls.DATE)
            val durIdx = cursor.getColumnIndex(CallLog.Calls.DURATION)
            val nameIdx = cursor.getColumnIndex(CallLog.Calls.CACHED_NAME)

            while (cursor.moveToNext()) {
                val obj = JSONObject().apply {
                    put("number", if (numIdx >= 0) cursor.getString(numIdx).orEmpty() else "")
                    put("type", if (typeIdx >= 0) cursor.getInt(typeIdx) else CallLog.Calls.INCOMING_TYPE)
                    put("date", if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L)
                    put("duration", if (durIdx >= 0) cursor.getLong(durIdx) else 0L)
                    put("cachedName", if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else "")
                }
                items.put(obj)
            }
        }

        val rootObj = JSONObject().apply {
            put("type", ExtendedDataType.CALL_LOGS.name)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("count", items.length())
            put("items", items)
        }

        val outFile = File(extendedDir, CALL_LOGS_FILE_NAME)
        writeFileAtomicallyUtf8(outFile, rootObj.toString(2))
        return ExtendedBackupResult(
            type = ExtendedDataType.CALL_LOGS,
            success = true,
            itemCount = items.length(),
            filePath = outFile.absolutePath,
            message = "已备份 ${items.length()} 条通话记录"
        )
    }

    /**
     * 从 UTF-8 JSON 文件恢复通话记录至系统 [CallLog.Calls.CONTENT_URI]。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 通话记录恢复结果。
     */
    private fun restoreCallLogs(extendedDir: File): ExtendedBackupResult {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = true)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                message = "缺少写入通话记录权限，请先授权后再恢复"
            )
        }

        val inFile = File(extendedDir, CALL_LOGS_FILE_NAME)
        if (!inFile.exists() || !inFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.CALL_LOGS,
                success = false,
                filePath = inFile.absolutePath,
                message = "未找到通话记录备份文件，请先执行备份"
            )
        }

        val root = JSONObject(inFile.readText(Charsets.UTF_8))
        val items = root.optJSONArray("items") ?: JSONArray()
        var restoredCount = 0

        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val number = obj.optString("number", "").trim()
            if (number.isEmpty()) continue

            val values = ContentValues().apply {
                put(CallLog.Calls.NUMBER, number)
                put(CallLog.Calls.TYPE, obj.optInt("type", CallLog.Calls.INCOMING_TYPE))
                put(CallLog.Calls.DATE, obj.optLong("date", System.currentTimeMillis()))
                put(CallLog.Calls.DURATION, obj.optLong("duration", 0L))
                val cachedName = obj.optString("cachedName", "").trim()
                if (cachedName.isNotEmpty()) {
                    put(CallLog.Calls.CACHED_NAME, cachedName)
                }
                put(CallLog.Calls.NEW, 0)
            }

            val inserted = runCatching {
                context.contentResolver.insert(CallLog.Calls.CONTENT_URI, values) != null
            }.getOrDefault(false)
            if (inserted) {
                restoredCount++
            }
        }

        return ExtendedBackupResult(
            type = ExtendedDataType.CALL_LOGS,
            success = true,
            itemCount = restoredCount,
            filePath = inFile.absolutePath,
            message = "已恢复 $restoredCount 条通话记录"
        )
    }

    /**
     * 通过 Root 权限备份系统已保存的 Wi-Fi 配置文件（优先 Android 11+ Apex 路径，回退旧路径）。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return Wi-Fi 配置备份结果。
     */
    private suspend fun backupWifiConfig(extendedDir: File): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = false,
                message = "Wi-Fi 配置备份需要 Root 权限"
            )
        }

        val wifiDir = File(extendedDir, "wifi_config").apply { mkdirs() }
        val destFile = File(wifiDir, WIFI_CONFIG_FILE_NAME)
        val callerUid = runCatching { Process.myUid() }.getOrDefault(0)
        val qDest = RootShellHelper.quoteShellArg(destFile.absolutePath)
        val qApex = RootShellHelper.quoteShellArg(WIFI_APEX_PATH)
        val qLegacy = RootShellHelper.quoteShellArg(WIFI_LEGACY_PATH)

        val script = "if [ -f $qApex ]; then SRC=$qApex; elif [ -f $qLegacy ]; then SRC=$qLegacy; else exit 2; fi && " +
            "cp -f \"\$SRC\" $qDest && chown $callerUid:$callerUid $qDest 2>/dev/null || true && chmod 644 $qDest"
        val result = rootShellHelper.execSu(script, timeoutMs = 15_000L)

        if (!result.isSuccess || !destFile.exists() || destFile.length() == 0L) {
            return ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = false,
                filePath = destFile.absolutePath,
                message = "未检测到可读的系统 Wi-Fi 配置文件（可能为系统加密存储或尚未保存网络）"
            )
        }

        val networkCount = runCatching {
            val xml = destFile.readText(Charsets.UTF_8)
            NETWORK_TAG_REGEX.findAll(xml).count()
        }.getOrDefault(1).coerceAtLeast(1)

        return ExtendedBackupResult(
            type = ExtendedDataType.WIFI_CONFIG,
            success = true,
            itemCount = networkCount,
            filePath = destFile.absolutePath,
            message = "已备份 Wi-Fi 配置文件（含约 $networkCount 个网络条目）"
        )
    }

    /**
     * 通过 Root 权限将备份的 `WifiConfigStore.xml` 还原回系统目录并修复权限与 SELinux 上下文。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return Wi-Fi 配置恢复结果。
     */
    private suspend fun restoreWifiConfig(extendedDir: File): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = false,
                message = "Wi-Fi 配置恢复需要 Root 权限"
            )
        }

        val srcFile = File(File(extendedDir, "wifi_config"), WIFI_CONFIG_FILE_NAME)
        if (!srcFile.exists() || srcFile.length() == 0L) {
            return ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = false,
                filePath = srcFile.absolutePath,
                message = "未找到已备份的 Wi-Fi 配置文件"
            )
        }

        val qSrc = RootShellHelper.quoteShellArg(srcFile.absolutePath)
        val qApexDir = RootShellHelper.quoteShellArg("/data/misc/apexdata/com.android.wifi")
        val qApex = RootShellHelper.quoteShellArg(WIFI_APEX_PATH)
        val qLegacy = RootShellHelper.quoteShellArg(WIFI_LEGACY_PATH)

        val script = "if [ -d $qApexDir ]; then DST=$qApex; else DST=$qLegacy; fi && " +
            "cp -f $qSrc \"\$DST\" && chown system:system \"\$DST\" 2>/dev/null || true && " +
            "chmod 600 \"\$DST\" && restorecon \"\$DST\" 2>/dev/null || true"
        val result = rootShellHelper.execSu(script, timeoutMs = 15_000L)

        return if (result.isSuccess) {
            ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = true,
                itemCount = 1,
                filePath = srcFile.absolutePath,
                message = "已恢复 Wi-Fi 配置文件（开关一次 Wi-Fi 或重启后生效）"
            )
        } else {
            ExtendedBackupResult(
                type = ExtendedDataType.WIFI_CONFIG,
                success = false,
                filePath = srcFile.absolutePath,
                message = "恢复 Wi-Fi 配置失败：${result.stderr.ifBlank { "退出码 ${result.exitCode}" }}"
            )
        }
    }

    /**
     * 通过 Root 权限备份当前系统默认桌面启动器的 `databases` 与 `shared_prefs`。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 桌面布局备份结果。
     */
    private suspend fun backupLauncherLayout(extendedDir: File): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "桌面布局备份需要 Root 权限"
            )
        }

        val launcherPkg = resolveDefaultLauncherPackage()
        if (launcherPkg == null || !RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "未能识别当前系统默认桌面应用包名"
            )
        }

        val layoutRoot = File(extendedDir, "launcher_layout").apply { mkdirs() }
        val pkgDir = File(layoutRoot, launcherPkg).apply {
            deleteRecursively()
            mkdirs()
        }
        val callerUid = runCatching { Process.myUid() }.getOrDefault(0)
        val qSrcBase = RootShellHelper.quoteShellArg("/data/user/0/$launcherPkg")
        val qDstBase = RootShellHelper.quoteShellArg(pkgDir.absolutePath)

        val script = "mkdir -p $qDstBase && " +
            "if [ -d $qSrcBase/databases ]; then cp -a $qSrcBase/databases $qDstBase/; fi && " +
            "if [ -d $qSrcBase/shared_prefs ]; then cp -a $qSrcBase/shared_prefs $qDstBase/; fi && " +
            "chown -R $callerUid:$callerUid $qDstBase 2>/dev/null || true && chmod -R a+rX $qDstBase"
        val result = rootShellHelper.execSu(script, timeoutMs = 30_000L)

        val fileCount = countRegularFiles(pkgDir)
        if (!result.isSuccess || fileCount == 0) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = pkgDir.absolutePath,
                message = "未能读取默认桌面（$launcherPkg）的布局数据库或配置"
            )
        }

        val metaFile = File(layoutRoot, LAUNCHER_META_FILE_NAME)
        val metaObj = JSONObject().apply {
            put("launcherPackage", launcherPkg)
            put("exportedAtEpochMs", System.currentTimeMillis())
            put("fileCount", fileCount)
        }
        writeFileAtomicallyUtf8(metaFile, metaObj.toString(2))

        return ExtendedBackupResult(
            type = ExtendedDataType.LAUNCHER_LAYOUT,
            success = true,
            itemCount = fileCount,
            filePath = pkgDir.absolutePath,
            message = "已备份默认桌面（$launcherPkg）布局配置，共 $fileCount 个文件"
        )
    }

    /**
     * 通过 Root 权限恢复已备份的默认桌面布局数据库与配置，并修复 UID 属主与 SELinux 上下文。
     *
     * @param extendedDir `<backupDir>/extended/` 目录。
     * @return 桌面布局恢复结果。
     */
    private suspend fun restoreLauncherLayout(extendedDir: File): ExtendedBackupResult {
        if (!rootShellHelper.isRootAvailable()) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                message = "桌面布局恢复需要 Root 权限"
            )
        }

        val layoutRoot = File(extendedDir, "launcher_layout")
        val metaFile = File(layoutRoot, LAUNCHER_META_FILE_NAME)
        if (!metaFile.exists() || !metaFile.isFile) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = metaFile.absolutePath,
                message = "未找到桌面布局备份记录，请先执行备份"
            )
        }

        val meta = JSONObject(metaFile.readText(Charsets.UTF_8))
        val launcherPkg = meta.optString("launcherPackage", "").trim()
        if (!RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = metaFile.absolutePath,
                message = "桌面布局备份元数据损坏（包名无效）"
            )
        }

        val srcDir = File(layoutRoot, launcherPkg)
        if (!srcDir.exists() || !srcDir.isDirectory) {
            return ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = srcDir.absolutePath,
                message = "未找到对应桌面（$launcherPkg）的布局数据目录"
            )
        }

        val qPkg = RootShellHelper.quoteShellArg(launcherPkg)
        val qSrc = RootShellHelper.quoteShellArg(srcDir.absolutePath)
        val qDst = RootShellHelper.quoteShellArg("/data/user/0/$launcherPkg")

        val script = "if [ ! -d $qDst ]; then exit 3; fi && " +
            "OWNER=\$(stat -c '%u:%g' $qDst) && " +
            "am force-stop $qPkg 2>/dev/null || true && " +
            "if [ -d $qSrc/databases ]; then rm -rf $qDst/databases && cp -a $qSrc/databases $qDst/; fi && " +
            "if [ -d $qSrc/shared_prefs ]; then rm -rf $qDst/shared_prefs && cp -a $qSrc/shared_prefs $qDst/; fi && " +
            "if [ -n \"\$OWNER\" ]; then chown -R \"\$OWNER\" $qDst/databases $qDst/shared_prefs 2>/dev/null || true; fi && " +
            "restorecon -RF $qDst/databases $qDst/shared_prefs 2>/dev/null || true"

        val result = rootShellHelper.execSu(script, timeoutMs = 30_000L)
        val restoredFiles = countRegularFiles(srcDir)
        return if (result.isSuccess) {
            ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = true,
                itemCount = restoredFiles,
                filePath = srcDir.absolutePath,
                message = "已恢复桌面（$launcherPkg）布局配置，返回桌面后生效"
            )
        } else {
            ExtendedBackupResult(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                success = false,
                filePath = srcDir.absolutePath,
                message = "恢复桌面布局失败：${result.stderr.ifBlank { "退出码 ${result.exitCode}" }}"
            )
        }
    }

    /**
     * 解析当前设备默认桌面（Home Launcher）的应用包名。
     *
     * @return 默认桌面应用包名；无法解析或返回系统选择器占位名时返回 `null`。
     */
    private fun resolveDefaultLauncherPackage(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val resolved = runCatching {
            context.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull()
        val pkg = resolved?.activityInfo?.packageName?.trim()
        if (pkg.isNullOrBlank() || pkg == "android") return null
        return pkg
    }

    /**
     * 解析并确保 `<backupDir>/extended/` 目录存在。
     *
     * @param backupDirPath 备份根目录路径。
     * @return 已创建的 `extended` 目录对象。
     */
    private fun resolveExtendedDir(backupDirPath: String): File {
        val baseDir = backupDirPath.trim()
            .takeIf { it.isNotEmpty() }
            ?.let { File(it) }
            ?: (context.getExternalFilesDir("CrateBackups") ?: File(context.filesDir, "CrateBackups"))
        return File(baseDir, "extended").apply { mkdirs() }
    }

    private fun ExtendedContentResult.toBackupResult(type: ExtendedDataType, extendedDir: File) = ExtendedBackupResult(
        type = type,
        success = success,
        itemCount = itemCount,
        filePath = if (success) extendedDir.absolutePath else "",
        message = message
    )

    /**
     * 以 `.tmp` 临时文件 + 原子重命名策略显式按 UTF-8 写入文本文件，避免中途中断产生残缺 JSON。
     *
     * @param targetFile 最终落盘文件。
     * @param content UTF-8 文本内容。
     */
    private fun writeFileAtomicallyUtf8(targetFile: File, content: String) {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
        tmpFile.writeText(content, Charsets.UTF_8)
        if (targetFile.exists() && !tmpFile.renameTo(targetFile)) {
            targetFile.delete()
            tmpFile.renameTo(targetFile)
        } else if (!targetFile.exists()) {
            tmpFile.renameTo(targetFile)
        }
    }

    /**
     * 递归统计目录内的常规文件数量。
     *
     * @param dir 目标目录。
     * @return 文件总数。
     */
    private fun countRegularFiles(dir: File): Int {
        if (!dir.exists() || !dir.isDirectory) return 0
        var count = 0
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    count++
                }
            }
        }
        return count
    }

    /**
     * 联系人电话号码内部条目模型。
     *
     * @property number 电话号码字符串。
     * @property type 电话号码类型常量。
     * @property label 自定义标签。
     */
    private data class PhoneEntry(
        val number: String,
        val type: Int,
        val label: String
    )

    /**
     * 聚合单个联系人姓名与电话列表的可变构建记录。
     */
    private class MutableContactRecord(
        var displayName: String = "",
        var givenName: String = "",
        var familyName: String = "",
        val phones: MutableList<PhoneEntry> = ArrayList()
    )

    /**
     * 估算联系人条目数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 联系人预计统计结果。
     */
    private fun estimateContacts(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.CONTACTS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.CONTACTS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予通讯录读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.CONTACTS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_CONTACT,
            available = true,
            summaryText = "$count 位联系人",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算短信条数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 短信预计统计结果。
     */
    private fun estimateSms(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.SMS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.SMS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予短信读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.SMS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_SMS,
            available = true,
            summaryText = "$count 条短信",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算通话记录条数与导出 JSON 预计字节数。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 通话记录预计统计结果。
     */
    private fun estimateCallLogs(startedMs: Long): ExtendedDataEstimate {
        if (!hasPermissionFor(ExtendedDataType.CALL_LOGS, forWrite = false)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.CALL_LOGS,
                available = false,
                permissionRequired = true,
                summaryText = "需授予通话记录读取权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val count = context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID),
            null,
            null,
            null
        )?.use { it.count } ?: 0
        return ExtendedDataEstimate(
            type = ExtendedDataType.CALL_LOGS,
            itemCount = count,
            estimatedSizeBytes = count.toLong() * ESTIMATED_BYTES_PER_CALL_LOG,
            available = true,
            summaryText = "$count 条通话记录",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 通过轻量 Root `stat` 命令估算系统 Wi-Fi 配置文件体积。
     *
     * @param rootAvailable 设备是否具备 Root 权限。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return Wi-Fi 配置预计统计结果。
     */
    private suspend fun estimateWifiConfig(rootAvailable: Boolean, startedMs: Long): ExtendedDataEstimate {
        if (!rootAvailable) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.WIFI_CONFIG,
                available = false,
                summaryText = "需要 Root 权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val qApex = RootShellHelper.quoteShellArg(WIFI_APEX_PATH)
        val qLegacy = RootShellHelper.quoteShellArg(WIFI_LEGACY_PATH)
        val script = "if [ -f $qApex ]; then stat -c '%s' $qApex 2>/dev/null || wc -c < $qApex; " +
            "elif [ -f $qLegacy ]; then stat -c '%s' $qLegacy 2>/dev/null || wc -c < $qLegacy; else echo 0; fi"
        val res = rootShellHelper.execSu(script, timeoutMs = 5_000L)
        val bytes = res.stdout.trim().lines().firstOrNull()?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        return ExtendedDataEstimate(
            type = ExtendedDataType.WIFI_CONFIG,
            itemCount = if (bytes > 0L) 1 else 0,
            estimatedSizeBytes = bytes,
            available = bytes > 0L,
            summaryText = if (bytes > 0L) "配置文件已就绪" else "未检测到 Wi-Fi 配置文件",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 通过轻量 Root `du -sk` 命令估算默认桌面布局数据库与配置目录体积。
     *
     * @param rootAvailable 设备是否具备 Root 权限。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 桌面布局预计统计结果。
     */
    private suspend fun estimateLauncherLayout(rootAvailable: Boolean, startedMs: Long): ExtendedDataEstimate {
        if (!rootAvailable) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "需要 Root 权限",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val launcherPkg = resolveDefaultLauncherPackage()
            ?: return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "未识别默认桌面",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        if (!RootShellHelper.isValidPackageName(launcherPkg)) {
            return ExtendedDataEstimate(
                type = ExtendedDataType.LAUNCHER_LAYOUT,
                available = false,
                summaryText = "默认桌面包名异常",
                scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            )
        }
        val qBase = RootShellHelper.quoteShellArg("/data/user/0/$launcherPkg")
        val script = "du -sk $qBase/databases $qBase/shared_prefs 2>/dev/null | awk '{s+=\$1} END {print s+0}'"
        val res = rootShellHelper.execSu(script, timeoutMs = 5_000L)
        val kib = res.stdout.trim().lines().firstOrNull()?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val bytes = kib * 1024L
        return ExtendedDataEstimate(
            type = ExtendedDataType.LAUNCHER_LAYOUT,
            itemCount = if (bytes > 0L) 1 else 0,
            estimatedSizeBytes = bytes,
            available = true,
            summaryText = "默认桌面配置",
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    /**
     * 估算用户通过 SAF 选择的笔记或录音来源文件夹的文件数与体积。
     *
     * @param type 目标类型（[ExtendedDataType.NOTES] 或 [ExtendedDataType.RECORDINGS]）。
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 来源文件夹预计统计结果。
     */
    private fun estimateSelectedSafFolder(type: ExtendedDataType, startedMs: Long): ExtendedDataEstimate {
        val estimate = ExtendedArchiveContent.estimateSelectedFolder(context, type)
        val elapsed = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        if (!estimate.configured) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                summaryText = "未选择来源文件夹",
                scanElapsedMs = elapsed
            )
        }
        if (!estimate.readable) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                permissionRequired = true,
                summaryText = "来源文件夹读取权限已失效，请重新选择",
                scanElapsedMs = elapsed
            )
        }
        return ExtendedDataEstimate(
            type = type,
            itemCount = estimate.fileCount,
            estimatedSizeBytes = estimate.totalSizeBytes,
            available = true,
            summaryText = "${estimate.fileCount} 个文件",
            scanElapsedMs = elapsed
        )
    }

    /**
     * 通过双引擎 [MediaFolderScanner] 扫描并估算相册照片或视频的文件夹分桶、条目数与总大小。
     *
     * @param type 对应的扩展数据类型（[ExtendedDataType.PHOTOS] 或 [ExtendedDataType.VIDEOS]）。
     * @param kind 目标媒体分类。
     * @return 包含全部文件夹分桶、扫描引擎与耗时的 [ExtendedDataEstimate]。
     */
    private suspend fun estimateMediaKind(type: ExtendedDataType, kind: MediaKind): ExtendedDataEstimate {
        if (!hasPermissionFor(type, forWrite = false)) {
            return ExtendedDataEstimate(
                type = type,
                available = false,
                permissionRequired = true,
                summaryText = "需授予${kind.label}访问权限"
            )
        }
        val scanResult = mediaFolderScanner.scanFolders(kind = kind)
        val unit = if (kind == MediaKind.PHOTOS) "张" else "个"
        return ExtendedDataEstimate(
            type = type,
            itemCount = scanResult.totalFileCount,
            estimatedSizeBytes = scanResult.totalSizeBytes,
            available = true,
            summaryText = "${scanResult.folders.size} 个文件夹 · ${scanResult.totalFileCount} $unit",
            mediaFolders = scanResult.folders,
            scanEngine = scanResult.engineUsed,
            scanElapsedMs = scanResult.elapsedMs,
            fallbackReason = scanResult.fallbackReason
        )
    }

    /**
     * 兼容历史 [ExtendedDataType.PHOTOS_VIDEOS] 合并项的估算入口。
     *
     * @param startedMs 统计起始时间戳（毫秒）。
     * @return 合并后的相册预计统计结果。
     */
    private suspend fun estimateLegacyPhotosVideos(startedMs: Long): ExtendedDataEstimate {
        val photos = estimateMediaKind(ExtendedDataType.PHOTOS, MediaKind.PHOTOS)
        val videos = estimateMediaKind(ExtendedDataType.VIDEOS, MediaKind.VIDEOS)
        return ExtendedDataEstimate(
            type = ExtendedDataType.PHOTOS_VIDEOS,
            itemCount = photos.itemCount + videos.itemCount,
            estimatedSizeBytes = photos.estimatedSizeBytes + videos.estimatedSizeBytes,
            available = photos.available || videos.available,
            permissionRequired = photos.permissionRequired && videos.permissionRequired,
            summaryText = "照片 ${photos.itemCount} 张 · 视频 ${videos.itemCount} 个",
            mediaFolders = photos.mediaFolders + videos.mediaFolders,
            scanEngine = photos.scanEngine ?: videos.scanEngine,
            scanElapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        )
    }

    companion object {
        private const val TAG = "CrateBackup.Extended"
        private const val CONTACTS_FILE_NAME = "contacts.json"
        private const val SMS_FILE_NAME = "sms.json"
        private const val CALL_LOGS_FILE_NAME = "call_logs.json"
        private const val WIFI_CONFIG_FILE_NAME = "WifiConfigStore.xml"
        private const val LAUNCHER_META_FILE_NAME = "launcher_meta.json"
        private const val WIFI_APEX_PATH = "/data/misc/apexdata/com.android.wifi/WifiConfigStore.xml"
        private const val WIFI_LEGACY_PATH = "/data/misc/wifi/WifiConfigStore.xml"
        private const val ESTIMATED_BYTES_PER_CONTACT = 384L
        private const val ESTIMATED_BYTES_PER_SMS = 280L
        private const val ESTIMATED_BYTES_PER_CALL_LOG = 200L
        private val NETWORK_TAG_REGEX = Regex("""<Network\b""")
    }
}
