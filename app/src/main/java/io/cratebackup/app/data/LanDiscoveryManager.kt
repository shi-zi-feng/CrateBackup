package io.cratebackup.app.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.cratebackup.app.domain.LanPeer
import io.cratebackup.app.nativebridge.BackupNativeEngine
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 局域网自动发现管理器（Android NSD `_cratebackup._tcp.` + Rust UDP 广播双通道融合）。
 *
 * 负责在局域网内同时注册/发现 mDNS NSD 服务与调用 Rust `nativeLanDiscoverUdp`，
 * 按 `host:port` 去重合并为统一的 [LanPeer] 列表，并在停止时安全注销监听器以防止泄漏。
 *
 * @property context 应用上下文，用于获取系统 [NsdManager]。
 * @property nativeEngine Rust 原生引擎适配器。
 */
class LanDiscoveryManager(
    private val context: Context,
    private val nativeEngine: BackupNativeEngine
) {

    private val nsdManager: NsdManager? =
        runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()

    private val discoveredByEndpoint = LinkedHashMap<String, LanPeer>()
    private val lock = Any()

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    /**
     * 启动 NSD 服务发现并通过 [onPeersUpdated] 持续推送去重后的设备列表。
     *
     * @param onPeersUpdated 发现新设备时的回调。
     */
    fun startNsdDiscovery(onPeersUpdated: (List<LanPeer>) -> Unit) {
        stopNsdDiscovery()
        val manager = nsdManager ?: return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType != SERVICE_TYPE && !serviceInfo.serviceType.contains("cratebackup")) {
                    return
                }
                @Suppress("DEPRECATION")
                runCatching {
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = resolved.host?.hostAddress?.trim().orEmpty()
                            val port = resolved.port
                            if (host.isNotBlank() && port > 0) {
                                val peer = LanPeer(
                                    deviceName = resolved.serviceName.ifBlank { host },
                                    host = host,
                                    port = port,
                                    source = "NSD"
                                )
                                val snapshot = mergePeers(listOf(peer))
                                onPeersUpdated(snapshot)
                            }
                        }
                    })
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                stopNsdDiscovery()
            }
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    /**
     * 停止 NSD 服务发现并释放监听器。
     */
    fun stopNsdDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
    }

    /**
     * 在局域网内注册本机 `_cratebackup._tcp.` NSD 接收端服务。
     *
     * @param deviceName 本机展示名称。
     * @param tcpPort 接收端监听的 TCP 端口。
     */
    fun registerNsdService(deviceName: String, tcpPort: Int) {
        unregisterNsdService()
        val manager = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = deviceName.ifBlank { "CrateBackup" }
            serviceType = SERVICE_TYPE
            port = tcpPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    /**
     * 注销已注册的本机 NSD 服务。
     */
    fun unregisterNsdService() {
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { nsdManager?.unregisterService(listener) }
    }

    /**
     * 执行一次 Rust UDP 局域网广播发现，并与当前 NSD 发现结果按 `host:port` 去重合并。
     *
     * @param timeoutMs UDP 发现超时（毫秒）。
     * @return 合并去重后的最新设备列表。
     */
    suspend fun discoverUdpPeers(timeoutMs: Long = 2_000L): List<LanPeer> =
        withContext(Dispatchers.IO) {
            val udpPeers = nativeEngine.lanDiscoverUdp(timeoutMs)
            mergePeers(udpPeers)
        }

    /**
     * 清空缓存的已发现设备列表。
     */
    fun clearDiscoveredPeers() {
        synchronized(lock) {
            discoveredByEndpoint.clear()
        }
    }

    /**
     * 释放全部 NSD 发现与服务注册资源。
     */
    fun release() {
        stopNsdDiscovery()
        unregisterNsdService()
        clearDiscoveredPeers()
    }

    /**
     * 将新发现的设备按 `host:port` 去重合并进缓存表并返回不可变快照。
     *
     * @param incoming 新发现的设备列表。
     * @return 去重后的设备列表快照。
     */
    private fun mergePeers(incoming: List<LanPeer>): List<LanPeer> {
        synchronized(lock) {
            for (peer in incoming) {
                val key = "${peer.host}:${peer.port}"
                discoveredByEndpoint[key] = peer
            }
            return discoveredByEndpoint.values.toList()
        }
    }

    companion object {
        private const val SERVICE_TYPE = "_cratebackup._tcp."

        /**
         * 检测本机当前活跃的局域网 IPv4 地址（优先 Wi-Fi / 以太网非回环接口）。
         *
         * @return 局域网 IPv4 字符串，获取失败时返回 `"127.0.0.1"`。
         */
        fun resolveLocalIpv4(): String {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (addr in ni.inetAddresses.toList()) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val host = addr.hostAddress
                            if (!host.isNullOrBlank()) return@runCatching host
                        }
                    }
                }
                "127.0.0.1"
            }.getOrDefault("127.0.0.1")
        }
    }
}
