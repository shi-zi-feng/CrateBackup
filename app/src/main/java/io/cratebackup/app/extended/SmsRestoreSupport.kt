package io.cratebackup.app.extended

import android.app.role.RoleManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/**
 * 表示可写入系统短信 Provider 的归档记录。
 *
 * @property address 短信对端地址；草稿可能为空。
 * @property body 短信正文。
 * @property dateEpochMs 归档中的消息时间，单位为毫秒。
 * @property messageType Android 短信消息类型常量，未知值在解析时归一为收件箱。
 * @property isRead 归档中的已读状态。
 */
internal data class SmsRestoreRecord(
    val address: String,
    val body: String,
    val dateEpochMs: Long,
    val messageType: Int,
    val isRead: Boolean
) {
    /**
     * 构造用于识别重复短信的内存键，不持久化或写入日志。
     *
     * @return 由地址、正文、时间及类型组成的去重键。
     */
    fun identity(): SmsRestoreIdentity = SmsRestoreIdentity(address, body, dateEpochMs, messageType)
}

/**
 * 表示单条短信在当前设备上的稳定去重字段。
 *
 * @property address 短信对端地址。
 * @property body 短信正文。
 * @property dateEpochMs 短信时间，单位为毫秒。
 * @property messageType 短信类型常量。
 */
internal data class SmsRestoreIdentity(
    val address: String,
    val body: String,
    val dateEpochMs: Long,
    val messageType: Int
)

/**
 * 表示短信归档解析结果，供恢复服务报告坏记录数量并继续处理有效记录。
 *
 * @property records 通过基本字段校验且可提交给系统 Provider 的记录。
 * @property invalidCount 无法安全写入的归档记录数量。
 * @property totalCount 归档声明的记录总数。
 */
internal data class SmsRestorePlan(
    val records: List<SmsRestoreRecord>,
    val invalidCount: Int,
    val totalCount: Int
)

/**
 * 表示短信写入过程的逐项统计。
 *
 * @property insertedCount 实际新增到系统短信 Provider 的记录数。
 * @property duplicateCount 已存在于设备或归档内重复、因此跳过的记录数。
 * @property failedCount Provider 拒绝或抛出异常的记录数。
 */
internal data class SmsRestoreWriteResult(
    val insertedCount: Int,
    val duplicateCount: Int,
    val failedCount: Int
)

/**
 * 集中管理短信默认角色、归档解析、重复识别与系统 Provider 写入。
 *
 * Provider 写入要求 CrateBackup 已由用户设为默认短信应用；I/O 由调用方在 IO 协程执行，取消异常继续向上传播。
 */
internal object SmsRestoreSupport {

    /**
     * 检查应用是否持有 Android 默认短信应用角色。
     *
     * @param context 应用上下文。
     * @return 已持有 `ROLE_SMS` 时返回 `true`；无角色服务或未授权时返回 `false`。
     */
    fun isDefaultSmsApp(context: Context): Boolean {
        val roleManager = context.getSystemService(RoleManager::class.java) ?: return false
        return roleManager.isRoleAvailable(RoleManager.ROLE_SMS) && roleManager.isRoleHeld(RoleManager.ROLE_SMS)
    }

    /**
     * 解析 UTF-8 短信归档，忽略结构损坏的单条记录并保留其失败计数。
     *
     * @param serializedArchive 已解密的短信 JSON 文本。
     * @return 有效记录、无效记录数与归档总数。
     * @throws org.json.JSONException 当根对象或 `items` 数组整体损坏时抛出。
     */
    fun parseArchive(serializedArchive: String): SmsRestorePlan {
        val root = JSONObject(serializedArchive)
        val items = root.optJSONArray("items")
            ?: throw org.json.JSONException("短信归档缺少记录数组")
        val records = ArrayList<SmsRestoreRecord>(items.length())
        var invalidCount = 0
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index)
            if (item == null) {
                invalidCount++
                continue
            }
            val address = item.optString("address", "").trim()
            val body = item.optString("body", "")
            if (address.isEmpty() && body.isEmpty()) {
                invalidCount++
                continue
            }
            val rawType = item.optInt("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            records += SmsRestoreRecord(
                address = address,
                body = body,
                dateEpochMs = item.optLong("date", 0L).coerceAtLeast(0L),
                messageType = normalizedMessageType(rawType),
                isRead = item.optInt("read", 1) != 0
            )
        }
        return SmsRestorePlan(records, invalidCount, items.length())
    }

    /**
     * 过滤设备已有短信与归档内重复项，并逐条调用 Provider 写入函数。
     *
     * @param records 待恢复的短信列表。
     * @param existingIdentities 当前设备已有短信的内存去重键。
     * @param insertRecord 单条系统 Provider 写入操作；普通异常按失败记录并继续，协程取消异常向上传播。
     * @return 新增、重复跳过和失败数量。
     */
    fun writeDistinctRecords(
        records: List<SmsRestoreRecord>,
        existingIdentities: Set<SmsRestoreIdentity>,
        insertRecord: (SmsRestoreRecord) -> Boolean
    ): SmsRestoreWriteResult {
        val seenIdentities = existingIdentities.toMutableSet()
        var inserted = 0
        var duplicates = 0
        var failed = 0
        for (record in records) {
            val identity = record.identity()
            if (identity in seenIdentities) {
                duplicates++
                continue
            }
            val wasInserted = try {
                insertRecord(record)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (wasInserted) {
                inserted++
                seenIdentities += identity
            } else {
                failed++
            }
        }
        return SmsRestoreWriteResult(inserted, duplicates, failed)
    }

    /**
     * 将单条短信写入系统 Provider 对应收件箱、发件箱或草稿集合。
     *
     * @param context 应用上下文，调用方须已验证默认短信角色。
     * @param record 已校验的短信归档记录。
     * @return Provider 返回新 URI 时为 `true`。
     * @throws SecurityException 当系统未授予短信 Provider 写入能力时向调用方传播。
     */
    fun insertSms(context: Context, record: SmsRestoreRecord): Boolean {
        val values = ContentValues().apply {
            if (record.address.isEmpty()) putNull(Telephony.Sms.ADDRESS)
            else put(Telephony.Sms.ADDRESS, record.address)
            put(Telephony.Sms.BODY, record.body)
            put(Telephony.Sms.DATE, record.dateEpochMs)
            put(Telephony.Sms.TYPE, record.messageType)
            put(Telephony.Sms.READ, if (record.isRead) 1 else 0)
            put(Telephony.Sms.SEEN, if (record.isRead) 1 else 0)
            put(Telephony.Sms.CREATOR, context.packageName)
        }
        return context.contentResolver.insert(collectionUri(record.messageType), values) != null
    }

    /**
     * 将未知消息类型归一到可安全恢复的短信类型。
     *
     * @param type 归档中的 Android 短信类型值。
     * @return `inbox`、`sent`、`draft`、`outbox`、`failed` 或 `queued` 对应类型。
     */
    internal fun normalizedMessageType(type: Int): Int = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX,
        Telephony.Sms.MESSAGE_TYPE_SENT,
        Telephony.Sms.MESSAGE_TYPE_DRAFT,
        Telephony.Sms.MESSAGE_TYPE_OUTBOX,
        Telephony.Sms.MESSAGE_TYPE_FAILED,
        Telephony.Sms.MESSAGE_TYPE_QUEUED -> type
        else -> Telephony.Sms.MESSAGE_TYPE_INBOX
    }

    /**
     * 生成短信消息类型对应的公开 Provider 集合 URI。
     *
     * @param type 已归一化的 Android 短信类型值。
     * @return 系统短信 Provider 的目标集合 URI。
     */
    private fun collectionUri(type: Int): Uri {
        val path = when (normalizedMessageType(type)) {
            Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
            Telephony.Sms.MESSAGE_TYPE_DRAFT -> "draft"
            Telephony.Sms.MESSAGE_TYPE_OUTBOX -> "outbox"
            Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
            Telephony.Sms.MESSAGE_TYPE_QUEUED -> "queued"
            else -> "inbox"
        }
        return Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, path)
    }
}
