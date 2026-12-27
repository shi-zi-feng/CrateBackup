package io.cratebackup.app.extended

import android.app.Activity
import android.app.AlertDialog
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.provider.Settings
import android.util.Log

/**
 * 接收用户临时授予默认短信角色期间到达的普通短信，并立即写入系统收件箱。
 */
class SmsDeliverReceiver : BroadcastReceiver() {

    /**
     * 解析系统投递的 multipart SMS 并通过默认短信应用 Provider 权限保存为一条收件短信。
     *
     * @param context 当前广播上下文。
     * @param intent 系统短信投递 Intent；正文和号码仅用于本次写入，不进入日志。
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION ||
            !SmsRestoreSupport.isDefaultSmsApp(context)
        ) return
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull()
            .orEmpty()
        if (messages.isEmpty()) return

        val record = SmsRestoreRecord(
            address = messages.first().originatingAddress.orEmpty(),
            body = messages.joinToString(separator = "") { it.messageBody.orEmpty() },
            dateEpochMs = messages.first().timestampMillis.coerceAtLeast(0L),
            messageType = Telephony.Sms.MESSAGE_TYPE_INBOX,
            isRead = false
        )
        try {
            if (!SmsRestoreSupport.insertSms(context, record)) {
                Log.w(TAG, "默认短信期间的新短信未能写入系统收件箱")
            }
        } catch (error: Exception) {
            Log.w(TAG, "默认短信期间的新短信写入失败，异常类型=${error.javaClass.simpleName}")
        }
    }

    /** 保存接收器内部使用的诊断标签，避免在实例之间重复分配。 */
    private companion object {
        /** 接收器诊断标签，不包含短信内容或发送方。 */
        const val TAG = "CrateBackup.SmsRole"
    }
}

/**
 * 接收默认短信应用必须声明的 MMS WAP Push 投递入口。
 *
 * CrateBackup 当前只实现 SMS 归档恢复，不处理 MMS PDU；恢复前会提醒用户尽快切回原短信应用。
 */
class MmsDeliveryNoticeReceiver : BroadcastReceiver() {

    /**
     * 记录无内容的 MMS 未处理诊断，避免误报已经写入短信 Provider。
     *
     * @param context 当前广播上下文。
     * @param intent 系统 WAP Push Intent；不读取或记录 PDU。
     */
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION &&
            intent.type == MMS_MIME_TYPE &&
            SmsRestoreSupport.isDefaultSmsApp(context)
        ) {
            Log.w(TAG, "CrateBackup 临时默认期间收到 MMS，但当前仅支持 SMS 归档恢复")
        }
    }

    /** 保存 MMS 入口的固定校验值与诊断标签，不读取或缓存消息载荷。 */
    private companion object {
        /** 接收器诊断标签，不包含 MMS PDU。 */
        const val TAG = "CrateBackup.SmsRole"

        /** 仅接收系统定义的 MMS WAP Push MIME 类型。 */
        const val MMS_MIME_TYPE = "application/vnd.wap.mms-message"
    }
}

/**
 * 默认短信角色期间响应外部的短信回复请求，并将用户带到恢复限制说明页。
 */
class SmsRespondViaMessageService : Service() {

    /**
     * 该服务为启动型服务，不提供跨进程绑定接口。
     *
     * @param intent 启动 Intent，可能包含回复 URI。
     * @return 始终返回 `null`，不暴露 Binder。
     */
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 提醒用户 CrateBackup 暂不提供发送短信界面，随后停止本次服务。
     *
     * @param intent 系统回复 Intent；消息内容不会被读取或记录。
     * @param flags Android 服务启动标志。
     * @param startId 当前服务启动实例编号。
     * @return `START_NOT_STICKY`，进程回收后不重启回复服务。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        runCatching {
            startActivity(
                Intent(this, SmsComposeFallbackActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { error ->
            Log.w(TAG, "无法打开短信恢复说明页，异常类型=${error.javaClass.simpleName}")
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    /** 保存服务诊断标签，供启动回调统一使用且不包含用户消息内容。 */
    private companion object {
        /** 服务诊断标签，不输出消息正文或电话号码。 */
        const val TAG = "CrateBackup.SmsRole"
    }
}

/**
 * 处理默认短信角色的 `sms:`、`smsto:`、`mms:` 与 `mmsto:` 外部跳转。
 *
 * 该界面解释本应用只支持归档恢复，并允许用户打开系统设置切回原短信应用。
 */
class SmsComposeFallbackActivity : Activity() {

    /**
     * 显示短信发送暂不支持的说明及默认应用设置入口。
     *
     * @param savedInstanceState Android 恢复的界面状态；本页不保存消息内容。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlertDialog.Builder(this)
            .setTitle("CrateBackup 暂不支持发送短信")
            .setMessage("当前短信功能只用于备份恢复。请在系统默认应用设置中切回原短信应用。")
            .setPositiveButton("打开默认应用设置") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
                finish()
            }
            .setNegativeButton("关闭") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }
}
