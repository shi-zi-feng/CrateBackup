package io.cratebackup.app.data

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.cratebackup.app.domain.WifiDirectPeer
import io.cratebackup.app.service.RuntimePermissionHelper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 可选 Wi-Fi Direct（P2P）点对点直连通道管理器（默认不开启）。
 *
 * 用于在路由器 5 GHz 单信道双跳成为瓶颈时，允许两台设备按需建立点对点直连热通道：
 * - **惰性初始化**：仅当用户显式打开「Wi-Fi Direct 直连通道」开关时才初始化 `WifiP2pManager` 并注册广播；
 * - **复用 `CBL2` 引擎**：建链后通过 `WifiP2pInfo.groupOwnerAddress` 获取直连组长 IP（通常 `192.168.49.1`），
 *   上层直接把 Rust `CBL2` 并行传输路由到该直连地址，零协议重复实现；
 * - **安全释放**：关闭开关或销毁 `ViewModel` 时自动注销广播接收器、停止扫描并解散直连组。
 *
 * @property context 应用上下文。
 * @property onStateChanged 直连状态变化回调（参数为：已连接、是否组长、组长 IP、可读状态文案、周边设备列表）。
 */
class WifiDirectManager(
    private val context: Context,
    private val onStateChanged: (
        connected: Boolean,
        isGroupOwner: Boolean,
        groupOwnerIp: String,
        status: String,
        peers: List<WifiDirectPeer>
    ) -> Unit
) {

    private var p2pManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var isInitialized = false
    /** 通道代次标记，防止旧通道异步关闭回调覆盖新会话状态。 */
    private var channelGeneration = 0

    private var connected = false
    private var isGroupOwner = false
    private var groupOwnerIp = ""
    private var statusMessage = "直连通道未开启"
    private var peers: List<WifiDirectPeer> = emptyList()

    /**
     * 判断当前设备硬件是否支持 Wi-Fi Direct。
     *
     * @return 支持返回 `true`。
     */
    fun isHardwareSupported(): Boolean =
        context.packageManager.hasSystemFeature("android.hardware.wifi.direct")

    /**
     * 初始化 Wi-Fi P2P 通道并注册系统状态广播监听。
     *
     * @return 初始化成功返回 `true`，缺失权限或不支持时返回 `false` 并推送可读提示。
     */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (!isHardwareSupported()) {
            updateState(connected = false, status = "当前设备不支持 Wi-Fi Direct")
            return false
        }
        if (!RuntimePermissionHelper.isNearbyWifiPermissionGranted(context)) {
            updateState(connected = false, status = "需要“附近 Wi-Fi 设备”权限才能开启直连")
            return false
        }
        if (isInitialized) return true

        val manager = runCatching {
            context.applicationContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }.getOrNull() ?: run {
            updateState(connected = false, status = "系统 Wi-Fi Direct 服务不可用")
            return false
        }
        val generation = ++channelGeneration
        val ch = runCatching {
            manager.initialize(context.applicationContext, Looper.getMainLooper()) {
                if (channelGeneration != generation) return@initialize
                Log.w(TAG, "Wi-Fi Direct 通道断开")
                updateState(connected = false, isOwner = false, ownerIp = "", status = "直连通道已断开")
            }
        }.getOrNull() ?: run {
            updateState(connected = false, status = "初始化 Wi-Fi Direct 通道失败")
            return false
        }

        val intentFilter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        val br = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                        if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                            updateState(
                                connected = false,
                                isOwner = false,
                                ownerIp = "",
                                status = "系统 Wi-Fi Direct 未开启，请先打开 Wi-Fi",
                                peerList = emptyList()
                            )
                        }
                    }

                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        requestPeers()
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        // 无论广播携带何种连接状态，统一查询最新 WifiP2pInfo 以避免依赖已废弃的 NetworkInfo。
                        requestConnectionInfo()
                    }
                }
            }
        }

        p2pManager = manager
        channel = ch
        receiver = br
        isInitialized = true
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.applicationContext.registerReceiver(br, intentFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.applicationContext.registerReceiver(br, intentFilter)
            }
        }.onFailure { err ->
            Log.w(TAG, "注册 Wi-Fi Direct 广播失败: ${err.javaClass.simpleName}")
            stopAndRelease()
            return false
        }

        updateState(connected = false, status = "直连通道已就绪，可建组接收或搜索直连设备")
        requestConnectionInfo()
        return true
    }

    /**
     * 在本机作为接收端时主动创建 Wi-Fi Direct 直连组（成为 Group Owner，避免路由器中转）。
     */
    @SuppressLint("MissingPermission")
    fun createDirectGroup() {
        if (!start()) return
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        updateState(status = "正在创建点对点直连热点组...")
        runCatching {
            mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "Wi-Fi Direct 建组指令成功")
                    updateState(status = "直连组已创建，等待对端连接...")
                    requestConnectionInfo()
                }

                override fun onFailure(reason: Int) {
                    Log.w(TAG, "Wi-Fi Direct 建组失败: reason=$reason")
                    updateState(status = "创建直连组失败（错误码 $reason），可重试或使用局域网模式")
                }
            })
        }.onFailure { err ->
            Log.w(TAG, "调用 createGroup 异常: ${err.javaClass.simpleName}")
            updateState(status = "创建直连组异常：${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * 搜索附近开启了 Wi-Fi Direct 的对端设备。
     */
    @SuppressLint("MissingPermission")
    fun discoverPeers() {
        if (!start()) return
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        updateState(status = "正在搜索附近 Wi-Fi Direct 设备...")
        runCatching {
            mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "Wi-Fi Direct 扫描启动成功")
                }

                override fun onFailure(reason: Int) {
                    Log.w(TAG, "Wi-Fi Direct 扫描失败: reason=$reason")
                    updateState(status = "直连扫描失败（错误码 $reason），请确认双方已打开 Wi-Fi 与开关")
                }
            })
        }.onFailure { err ->
            Log.w(TAG, "调用 discoverPeers 异常: ${err.javaClass.simpleName}")
            updateState(status = "直连扫描异常：${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * 向指定的 Wi-Fi Direct 设备发起 PBC 一键直连握手。
     *
     * @param deviceAddress 目标设备 P2P MAC 地址。
     * @param displayName 面向用户的设备显示名称。
     */
    @SuppressLint("MissingPermission")
    fun connectToPeer(deviceAddress: String, displayName: String) {
        if (!start()) return
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            wps.setup = WpsInfo.PBC
        }
        updateState(status = "正在直连 $displayName...")
        runCatching {
            mgr.connect(ch, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.d(TAG, "Wi-Fi Direct connect 指令已发出: $displayName")
                    updateState(status = "已发起直连请求，请在对端确认允许连接")
                }

                override fun onFailure(reason: Int) {
                    Log.w(TAG, "Wi-Fi Direct 连接失败: reason=$reason")
                    updateState(status = "直连 $displayName 失败（错误码 $reason）")
                }
            })
        }.onFailure { err ->
            Log.w(TAG, "调用 connect 异常: ${err.javaClass.simpleName}")
            updateState(status = "直连请求异常：${err.message ?: err.javaClass.simpleName}")
        }
    }

    /**
     * 断开当前直连组、停止扫描并注销全部系统广播监听，避免资源泄漏。
     *
     * 等待 `stopPeerDiscovery` 与 `removeGroup` 异步回调均结束后再关闭 [WifiP2pManager.Channel]，
     * 并设置超时兜底以确保框架未触发回调时也不会泄漏通道。
     */
    @SuppressLint("MissingPermission")
    fun stopAndRelease() {
        channelGeneration++
        val mgr = p2pManager
        val ch = channel
        receiver?.let { br ->
            runCatching { context.applicationContext.unregisterReceiver(br) }
        }
        receiver = null
        p2pManager = null
        channel = null
        isInitialized = false
        if (mgr != null && ch != null) {
            closeChannelAfterPendingOps(mgr, ch)
        }
        updateState(
            connected = false,
            isOwner = false,
            ownerIp = "",
            status = "直连通道已关闭",
            peerList = emptyList()
        )
    }

    /**
     * 先下发停止扫描与移除直连组指令，待两者异步回调完成（或超时）后再关闭 P2P 通道。
     *
     * @param mgr 系统 [WifiP2pManager] 实例。
     * @param ch 待关闭的 [WifiP2pManager.Channel] 实例。
     */
    @SuppressLint("MissingPermission")
    private fun closeChannelAfterPendingOps(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        val pendingOps = AtomicInteger(2)
        val closed = AtomicBoolean(false)
        val mainHandler = Handler(Looper.getMainLooper())
        val closeOnce = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && closed.compareAndSet(false, true)) {
                runCatching { ch.close() }
            }
        }
        val timeoutRunnable = Runnable { closeOnce() }
        val onOpDone = {
            if (pendingOps.decrementAndGet() == 0) {
                mainHandler.removeCallbacks(timeoutRunnable)
                closeOnce()
            }
        }
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() = onOpDone()
            override fun onFailure(reason: Int) = onOpDone()
        }
        mainHandler.postDelayed(timeoutRunnable, CHANNEL_CLOSE_TIMEOUT_MS)
        runCatching { mgr.stopPeerDiscovery(ch, listener) }.onFailure { onOpDone() }
        runCatching { mgr.removeGroup(ch, listener) }.onFailure { onOpDone() }
    }

    /**
     * 拉取当前发现的 Wi-Fi Direct 对端列表并回调上层。
     */
    @SuppressLint("MissingPermission")
    private fun requestPeers() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.requestPeers(ch) { list ->
                val mapped = list.deviceList.map { dev ->
                    WifiDirectPeer(
                        deviceName = dev.deviceName.orEmpty().ifBlank { dev.deviceAddress.orEmpty() },
                        deviceAddress = dev.deviceAddress.orEmpty(),
                        statusLabel = mapDeviceStatus(dev.status)
                    )
                }.sortedBy { it.deviceName.lowercase() }
                val nextStatus = if (connected) {
                    statusMessage
                } else if (mapped.isEmpty()) {
                    "暂未发现开启 Wi-Fi Direct 的附近设备"
                } else {
                    "已发现 ${mapped.size} 台直连设备，点击即可配对"
                }
                updateState(status = nextStatus, peerList = mapped)
            }
        }
    }

    /**
     * 拉取当前直连组连接信息与组长 IP（`192.168.49.1` 等），供传输层直接复用。
     */
    @SuppressLint("MissingPermission")
    private fun requestConnectionInfo() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        runCatching {
            mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
                if (info?.groupFormed == true) {
                    val ownerIp = info.groupOwnerAddress?.hostAddress.orEmpty().trim()
                    val status = if (info.isGroupOwner) {
                        "直连已建立（本机组长 ${ownerIp.ifBlank { "192.168.49.1" }}），已绕开路由器"
                    } else {
                        "直连已建立，可直连对端 $ownerIp 传输"
                    }
                    updateState(
                        connected = true,
                        isOwner = info.isGroupOwner,
                        ownerIp = ownerIp,
                        status = status
                    )
                    runCatching {
                        mgr.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                            if (group != null) {
                                Log.d(TAG, "Wi-Fi Direct 组频段=${group.frequency}MHz, owner=${group.isGroupOwner}")
                            }
                        }
                    }
                } else {
                    updateState(
                        connected = false,
                        isOwner = false,
                        ownerIp = "",
                        status = if (isInitialized) "直连通道等待连接中" else "直连通道已关闭"
                    )
                }
            }
        }
    }

    /**
     * 汇总更新当前内部状态并派发至上层回调。
     */
    private fun updateState(
        connected: Boolean = this.connected,
        isOwner: Boolean = this.isGroupOwner,
        ownerIp: String = this.groupOwnerIp,
        status: String = this.statusMessage,
        peerList: List<WifiDirectPeer> = this.peers
    ) {
        this.connected = connected
        this.isGroupOwner = isOwner
        this.groupOwnerIp = ownerIp
        this.statusMessage = status
        this.peers = peerList
        onStateChanged(connected, isOwner, ownerIp, status, peerList)
    }

    private companion object {
        const val TAG = "CrateBackup.P2P"
        const val CHANNEL_CLOSE_TIMEOUT_MS = 2_000L

        /**
         * 将系统 [WifiP2pDevice] 状态码映射为简洁中文标签。
         */
        fun mapDeviceStatus(status: Int): String = when (status) {
            WifiP2pDevice.CONNECTED -> "已连接"
            WifiP2pDevice.INVITED -> "邀约中"
            WifiP2pDevice.FAILED -> "连接失败"
            WifiP2pDevice.AVAILABLE -> "可连接"
            WifiP2pDevice.UNAVAILABLE -> "不可用"
            else -> "未知"
        }
    }
}
