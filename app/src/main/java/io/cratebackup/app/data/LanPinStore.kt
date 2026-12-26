package io.cratebackup.app.data

import android.content.Context
import io.cratebackup.app.domain.LanPeer
import java.security.SecureRandom

/**
 * 局域网互传固定设备与配对码本地持久化存储。
 *
 * 使用应用私有 [android.content.SharedPreferences] 保存用户显式固定的远端设备、目标配对码、
 * 本机接收端稳定配对码与「允许免配对码直连」开关，确保切换页面、刷新扫描或重启应用后仍保持固定，
 * 直到用户主动取消或修改。严禁在任何日志中输出配对码内容。
 *
 * @property context 应用上下文。
 */
class LanPinStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 读取上次固定的远端设备信息；未固定或字段无效时返回 `null`。
     *
     * @return 已持久化的 [LanPeer] 或 `null`。
     */
    fun loadPinnedPeer(): LanPeer? {
        val host = prefs.getString(KEY_PINNED_HOST, null)?.trim().orEmpty()
        val port = prefs.getInt(KEY_PINNED_PORT, 0)
        if (host.isBlank() || port !in 1..65535) return null
        val name = prefs.getString(KEY_PINNED_NAME, null)?.trim().orEmpty().ifBlank { host }
        val source = prefs.getString(KEY_PINNED_SOURCE, null)?.trim().orEmpty().ifBlank { "已固定" }
        val direct = prefs.getBoolean(KEY_PINNED_DIRECT, true)
        return LanPeer(
            deviceName = name,
            host = host,
            port = port,
            source = source,
            directConnectSupported = direct
        )
    }

    /**
     * 持久化固定指定远端设备，直到用户显式调用 [clearPinnedPeer]。
     *
     * @param peer 用户选定的目标设备。
     */
    fun savePinnedPeer(peer: LanPeer) {
        prefs.edit()
            .putString(KEY_PINNED_HOST, peer.host.trim())
            .putInt(KEY_PINNED_PORT, peer.port)
            .putString(KEY_PINNED_NAME, peer.deviceName.trim().ifBlank { peer.host.trim() })
            .putString(KEY_PINNED_SOURCE, peer.source.trim().ifBlank { "已固定" })
            .putBoolean(KEY_PINNED_DIRECT, peer.directConnectSupported)
            .apply()
    }

    /**
     * 清除已固定的远端设备记录。
     */
    fun clearPinnedPeer() {
        prefs.edit()
            .remove(KEY_PINNED_HOST)
            .remove(KEY_PINNED_PORT)
            .remove(KEY_PINNED_NAME)
            .remove(KEY_PINNED_SOURCE)
            .remove(KEY_PINNED_DIRECT)
            .apply()
    }

    /**
     * 读取用户上次输入或扫码保存的目标配对码。
     *
     * @return 配对码字符串，未设置时为空串。
     */
    fun loadTargetPairingCode(): String =
        prefs.getString(KEY_TARGET_PAIRING_CODE, "").orEmpty().trim()

    /**
     * 持久化保存或清空目标配对码。
     *
     * @param code 新的目标配对码；为空时清除记录。
     */
    fun saveTargetPairingCode(code: String) {
        val clean = code.trim()
        prefs.edit().apply {
            if (clean.isEmpty()) remove(KEY_TARGET_PAIRING_CODE)
            else putString(KEY_TARGET_PAIRING_CODE, clean)
        }.apply()
    }

    /**
     * 读取本机接收端稳定配对码；若首次使用尚无记录则自动生成并持久化保存。
     *
     * @return 6 位接收端配对码。
     */
    fun loadOrCreateReceiverPairingCode(): String {
        val existing = prefs.getString(KEY_RECEIVER_PAIRING_CODE, null)?.trim().orEmpty()
        if (existing.length == 6 && existing.all(Char::isDigit)) {
            return existing
        }
        return regenerateReceiverPairingCode()
    }

    /**
     * 显式重新生成并持久化本机接收端 6 位配对码（覆盖 `100000..999999` 全区间）。
     *
     * @return 新生成的 6 位配对码。
     */
    fun regenerateReceiverPairingCode(): String {
        val next = generatePairingCode()
        prefs.edit().putString(KEY_RECEIVER_PAIRING_CODE, next).apply()
        return next
    }

    /**
     * 读取本机接收端是否允许同局域网免配对码直连（默认开启以支持点选发现设备直连）。
     *
     * @return 允许免配对码直连返回 `true`。
     */
    fun loadAllowDirectLan(): Boolean = prefs.getBoolean(KEY_ALLOW_DIRECT_LAN, true)

    /**
     * 保存本机接收端免配对码直连开关状态。
     *
     * @param enabled 是否允许同局域网免配对码直连。
     */
    fun saveAllowDirectLan(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ALLOW_DIRECT_LAN, enabled).apply()
    }

    /**
     * 读取是否开启可选 Wi-Fi Direct 点对点直连通道（默认关闭）。
     *
     * @return 开启返回 `true`，默认 `false`。
     */
    fun loadWifiDirectEnabled(): Boolean = prefs.getBoolean(KEY_WIFI_DIRECT_ENABLED, false)

    /**
     * 持久化保存可选 Wi-Fi Direct 直连通道开关状态。
     *
     * @param enabled 是否启用 Wi-Fi Direct 直连。
     */
    fun saveWifiDirectEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_WIFI_DIRECT_ENABLED, enabled).apply()
    }

    internal companion object {
        private const val PREFS_NAME = "cratebackup_lan_pin"
        private const val KEY_PINNED_HOST = "pinned_host"
        private const val KEY_PINNED_PORT = "pinned_port"
        private const val KEY_PINNED_NAME = "pinned_name"
        private const val KEY_PINNED_SOURCE = "pinned_source"
        private const val KEY_PINNED_DIRECT = "pinned_direct"
        private const val KEY_TARGET_PAIRING_CODE = "target_pairing_code"
        private const val KEY_RECEIVER_PAIRING_CODE = "receiver_pairing_code"
        private const val KEY_ALLOW_DIRECT_LAN = "allow_direct_lan"
        private const val KEY_WIFI_DIRECT_ENABLED = "wifi_direct_enabled"
        private const val PAIRING_CODE_MIN = 100_000
        private const val PAIRING_CODE_SPAN = 900_000
        private val secureRandom = SecureRandom()

        /**
         * 使用密码学安全随机数生成器生成 6 位配对码（包含上下界 `100000..999999`）。
         *
         * @param random 可注入的 [SecureRandom] 实例，默认复用线程安全的全局实例。
         * @return 6 位十进制数字字符串。
         */
        internal fun generatePairingCode(random: SecureRandom = secureRandom): String =
            (random.nextInt(PAIRING_CODE_SPAN) + PAIRING_CODE_MIN).toString()
    }
}
