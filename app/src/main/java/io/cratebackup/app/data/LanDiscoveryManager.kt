package io.cratebackup.app.data

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import io.cratebackup.app.domain.LanPeer
import io.cratebackup.app.nativebridge.BackupNativeEngine
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 局域网自动发现管理器（Android NSD `_cratebackup._tcp.` + Rust UDP 广播双通道融合）。
 *
 * 相比旧版实现增加了以下稳定性保障：
 * - **Wi-Fi MulticastLock 托管**：在发现或广播期间持有引用计数的组播锁，避免无线网卡省电丢弃 mDNS/UDP 广播包；
 * - **NSD 解析串行队列**：规避 Android `NsdManager.resolveService` 并发调用触发的 `FAILURE_ALREADY_ACTIVE`；
 * - **自机回环过滤**：自动忽略本机注册的 NSD 服务与本机 `host:port` 广播包；
 * - **定向子网广播**：除 `255.255.255.255` 外补充向 `wlan0` 等局域网子网广播地址（如 `192.168.31.255`）发送 `CBL1_BEACON`；
 * - **二维码配对保留**：重启扫描时可保留用户已通过扫码配对的设备记录。
 *
 * @property context 应用上下文，用于获取系统 [NsdManager] 与 [WifiManager]。
 * @property nativeEngine Rust 原生引擎适配器。
 */
class LanDiscoveryManager(
    private val context: Context,
    private val nativeEngine: BackupNativeEngine
) {

    private val nsdManager: NsdManager? =
        runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()

    private val wifiManager: WifiManager? =
        runCatching {
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        }.getOrNull()

    private val discoveredByEndpoint = LinkedHashMap<String, LanPeer>()
    /** 记录完整 NSD 服务名（含 `#xxxx` 后缀）到 `host:port` 键的映射，确保离线回调精确移除对应设备。 */
    private val nsdEndpointByServiceName = HashMap<String, String>()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private val lock = Any()

    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var registeredServiceName: String? = null
    private var localSelfIp: String = ""
    private var localSelfPort: Int = 0
    private var isResolving: Boolean = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var multicastLockHolders: Int = 0
    private var wifiPerfLock: WifiManager.WifiLock? = null
    private var wifiPerfLockHolders: Int = 0
    @Volatile
    private var onPeersCallback: ((List<LanPeer>) -> Unit)? = null

    /**
     * 更新本机监听地址与端口信息，用于过滤局域网发现结果中的本机条目。
     *
     * @param localIp 本机当前局域网 IPv4 地址。
     * @param tcpPort 本机正在监听的 TCP 端口（未开启接收时可传 `0`）。
     */
    fun updateSelfEndpoint(localIp: String, tcpPort: Int) {
        synchronized(lock) {
            localSelfIp = localIp.trim()
            localSelfPort = tcpPort
        }
    }

    /**
     * 启动 NSD 服务发现并通过 [onPeersUpdated] 持续推送去重后的设备列表。
     *
     * 调用期间会持有 `MulticastLock` 并在停止或失败时自动释放。
     *
     * @param onPeersUpdated 发现新设备或列表变化时的回调。
     */
    fun startNsdDiscovery(onPeersUpdated: (List<LanPeer>) -> Unit) {
        stopNsdDiscovery()
        val manager = nsdManager ?: run {
            Log.w(TAG, "系统 NsdManager 不可用，仅使用 UDP 发现")
            return
        }
        acquireMulticastLock()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD 服务发现已启动: $regType")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("cratebackup", ignoreCase = true)) {
                    return
                }
                val isActive = synchronized(lock) { discoveryListener === this }
                if (!isActive) return
                val selfName = synchronized(lock) { registeredServiceName }
                if (!selfName.isNullOrBlank() && serviceInfo.serviceName == selfName) {
                    return
                }
                Log.d(TAG, "NSD 发现候选服务: ${serviceInfo.serviceName} (${serviceInfo.serviceType})")
                enqueueResolve(manager, this, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.d(TAG, "NSD 服务离线: ${serviceInfo.serviceName}")
                val lostName = serviceInfo.serviceName.orEmpty()
                val update = synchronized(lock) {
                    if (discoveryListener !== this) return@synchronized null
                    // 同步剔除尚未解析完成的同名候选，避免已离线设备稍后被回填。
                    resolveQueue.removeAll { it.serviceName == lostName }
                    val changed = removeLostNsdPeerLocked(lostName)
                    if (changed) onPeersCallback to discoveredByEndpoint.values.toList() else null
                }
                update?.let { (callback, snapshot) ->
                    callback?.invoke(snapshot)
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "NSD 服务发现已停止: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD 启动发现失败: type=$serviceType, errorCode=$errorCode")
                // 仅当失败回调属于当前活跃监听器时清理并释放锁，避免误释放新会话的组播锁。
                val shouldRelease = synchronized(lock) {
                    if (discoveryListener === this) {
                        discoveryListener = null
                        onPeersCallback = null
                        resolveQueue.clear()
                        isResolving = false
                        nsdEndpointByServiceName.clear()
                        true
                    } else {
                        false
                    }
                }
                if (shouldRelease) {
                    releaseMulticastLock()
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD 停止发现失败: type=$serviceType, errorCode=$errorCode")
                val shouldRelease = synchronized(lock) {
                    if (discoveryListener === this) {
                        discoveryListener = null
                        onPeersCallback = null
                        resolveQueue.clear()
                        isResolving = false
                        nsdEndpointByServiceName.clear()
                        true
                    } else {
                        false
                    }
                }
                if (shouldRelease) {
                    releaseMulticastLock()
                }
            }
        }
        synchronized(lock) {
            onPeersCallback = onPeersUpdated
            discoveryListener = listener
        }
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            Log.w(TAG, "调用 NsdManager.discoverServices 异常: ${err.javaClass.simpleName}: ${err.message}")
            stopNsdDiscovery()
        }
    }

    /**
     * 将待解析的 NSD 服务加入串行队列，避免并发调用 `resolveService` 报错。
     *
     * @param manager 系统 [NsdManager]。
     * @param listener 发起本次发现会话的监听器实例，用于拦截过期会话回调。
     * @param serviceInfo 待解析服务描述。
     */
    private fun enqueueResolve(
        manager: NsdManager,
        listener: NsdManager.DiscoveryListener,
        serviceInfo: NsdServiceInfo
    ) {
        val shouldStart = synchronized(lock) {
            if (discoveryListener !== listener) return@synchronized false
            if (resolveQueue.none { it.serviceName == serviceInfo.serviceName }) {
                resolveQueue.addLast(serviceInfo)
            }
            if (isResolving) {
                false
            } else {
                isResolving = true
                true
            }
        }
        if (shouldStart) {
            resolveNext(manager, listener)
        }
    }

    /**
     * 从队列取出下一个 NSD 服务并执行解析；回调无论成功或失败均继续驱动后续条目。
     *
     * @param manager 系统 [NsdManager]。
     * @param listener 发起本次发现会话的监听器实例，若会话已被停止或替换则不再派发。
     */
    private fun resolveNext(manager: NsdManager, listener: NsdManager.DiscoveryListener) {
        val next = synchronized(lock) {
            if (discoveryListener !== listener) {
                return@synchronized null
            }
            if (resolveQueue.isEmpty()) {
                isResolving = false
                null
            } else {
                resolveQueue.removeFirst()
            }
        } ?: return

        @Suppress("DEPRECATION")
        runCatching {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "NSD 解析失败: name=${serviceInfo.serviceName}, errorCode=$errorCode")
                    resolveNext(manager, listener)
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    if (synchronized(lock) { discoveryListener !== listener }) return
                    @Suppress("DEPRECATION")
                    val host = resolved.host?.hostAddress?.trim().orEmpty()
                    val port = resolved.port
                    val rawServiceName = resolved.serviceName.orEmpty()
                    Log.d(TAG, "NSD 解析成功: name=$rawServiceName, endpoint=$host:$port")
                    if (host.isNotBlank() && port > 0 && !isSelfPeer(host, port, rawServiceName)) {
                        val displayName = extractNsdDisplayName(rawServiceName, host)
                        val peer = LanPeer(
                            deviceName = displayName,
                            host = host,
                            port = port,
                            source = "NSD"
                        )
                        val update = synchronized(lock) {
                            if (discoveryListener !== listener) return@synchronized null
                            if (rawServiceName.isNotBlank()) {
                                nsdEndpointByServiceName[rawServiceName] = "$host:$port"
                            }
                            onPeersCallback to mergePeersLocked(listOf(peer))
                        }
                        update?.let { (callback, snapshot) ->
                            callback?.invoke(snapshot)
                        }
                    }
                    resolveNext(manager, listener)
                }
            })
        }.onFailure { err ->
            Log.w(TAG, "调用 NsdManager.resolveService 异常: ${err.javaClass.simpleName}: ${err.message}")
            resolveNext(manager, listener)
        }
    }

    /**
     * 停止 NSD 服务发现、清空解析队列并释放对应的组播锁引用。
     */
    fun stopNsdDiscovery() {
        val listener = synchronized(lock) {
            val current = discoveryListener ?: return
            discoveryListener = null
            onPeersCallback = null
            resolveQueue.clear()
            isResolving = false
            nsdEndpointByServiceName.clear()
            current
        }
        runCatching { nsdManager?.stopServiceDiscovery(listener) }
        releaseMulticastLock()
    }

    /**
     * 在局域网内注册本机 `_cratebackup._tcp.` NSD 接收端服务。
     *
     * 为避免多台同型号设备（如两台小米手机）发生 mDNS 名称冲突，服务名附加 4 位端口/随机后缀。
     *
     * @param deviceName 本机展示名称。
     * @param tcpPort 接收端监听的 TCP 端口。
     */
    fun registerNsdService(deviceName: String, tcpPort: Int) {
        unregisterNsdService()
        val manager = nsdManager ?: return
        acquireMulticastLock()
        val cleanName = deviceName.ifBlank { "CrateBackup" }.replace(Regex("[^\\w\\u4e00-\\u9fa5 -]"), "").trim()
        val uniqueSuffix = (System.currentTimeMillis() % 10_000L).toString().padStart(4, '0')
        val uniqueServiceName = "$cleanName$NAME_SUFFIX_SEPARATOR$uniqueSuffix"
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = uniqueServiceName
            serviceType = SERVICE_TYPE
            port = tcpPort
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                synchronized(lock) {
                    if (registrationListener === this) {
                        registeredServiceName = info.serviceName
                    }
                }
                Log.d(TAG, "NSD 服务注册成功: ${info.serviceName} -> port=$tcpPort")
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD 服务注册失败: name=${info.serviceName}, errorCode=$errorCode")
                // 注册失败时系统不会再要求注销，直接原子清理当前监听器引用并归还组播锁。
                val shouldRelease = synchronized(lock) {
                    if (registrationListener === this) {
                        registrationListener = null
                        registeredServiceName = null
                        true
                    } else {
                        false
                    }
                }
                if (shouldRelease) {
                    releaseMulticastLock()
                }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.d(TAG, "NSD 服务已注销: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD 服务注销失败: name=${info.serviceName}, errorCode=$errorCode")
            }
        }
        synchronized(lock) {
            registrationListener = listener
        }
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            Log.w(TAG, "调用 NsdManager.registerService 异常: ${err.javaClass.simpleName}: ${err.message}")
            unregisterNsdService()
        }
    }

    /**
     * 注销已注册的本机 NSD 服务并释放对应的组播锁引用。
     */
    fun unregisterNsdService() {
        val listener = synchronized(lock) {
            val current = registrationListener ?: return
            registrationListener = null
            registeredServiceName = null
            current
        }
        runCatching { nsdManager?.unregisterService(listener) }
        releaseMulticastLock()
    }

    /**
     * 执行一次 Rust UDP 局域网广播发现，并与当前 NSD / 二维码发现结果按 `host:port` 去重合并。
     *
     * @param timeoutMs UDP 发现超时（毫秒）。
     * @return 合并去重后的最新设备列表（已过滤本机）。
     */
    suspend fun discoverUdpPeers(timeoutMs: Long = 2_000L): List<LanPeer> =
        withContext(Dispatchers.IO) {
            acquireMulticastLock()
            try {
                val udpPeers = nativeEngine.lanDiscoverUdp(timeoutMs)
                val filtered = udpPeers.filterNot { isSelfPeer(it.host, it.port, it.deviceName) }
                if (filtered.isNotEmpty()) {
                    Log.d(TAG, "UDP 发现 ${filtered.size} 台设备: ${filtered.joinToString { "${it.host}:${it.port}" }}")
                }
                mergePeers(filtered)
            } finally {
                releaseMulticastLock()
            }
        }

    /**
     * 向所有活跃局域网子网的定向广播地址（如 `192.168.31.255:45871`）与全局广播地址发送一次
     * `CBL1_BEACON` UDP 信标包。
     *
     * 补充 Rust 仅发送 `255.255.255.255` 的策略，解决部分家用路由器屏蔽受限广播导致双方互不可见的问题。
     * 仅在 `Dispatchers.IO` 调用。
     *
     * @param deviceName 本机展示名称。
     * @param tcpPort 接收端监听的 TCP 端口。
     * @param allowDirect 是否在信标中声明允许同局域网免配对码直连。
     * @return 成功发送至少一个广播包返回 `true`，全部失败时返回 `false` 并记录诊断日志。
     */
    suspend fun sendDirectedUdpBeacon(
        deviceName: String,
        tcpPort: Int,
        allowDirect: Boolean = true
    ): Boolean =
        withContext(Dispatchers.IO) {
            if (tcpPort <= 0) return@withContext false
            val payload = JSONObject().apply {
                put("magic", UDP_BEACON_MAGIC)
                put("protocol", 1)
                put("deviceName", deviceName.trim().ifBlank { "CrateBackup" })
                put("tcpPort", tcpPort)
                put("directPair", allowDirect)
            }.toString().toByteArray(Charsets.UTF_8)

            val targets = resolveLocalBroadcastAddresses()
            var sentCount = 0
            var lastError: Throwable? = null
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    for (addr in targets) {
                        runCatching {
                            val packet = DatagramPacket(payload, payload.size, addr, LAN_UDP_DISCOVERY_PORT)
                            socket.send(packet)
                            sentCount++
                        }.onFailure { err ->
                            lastError = err
                        }
                    }
                }
            }.onFailure { err ->
                lastError = err
            }
            if (sentCount == 0 && lastError != null) {
                val err = lastError
                Log.w(
                    TAG,
                    "定向 UDP 广播发送失败: ${err.javaClass.simpleName}: ${err.message}"
                )
            }
            sentCount > 0
        }

    /**
     * 清空缓存的已发现设备列表。
     *
     * @param preserveQrPeers 为 `true` 时保留来源为 `"二维码"` 的手动配对设备。
     */
    fun clearDiscoveredPeers(preserveQrPeers: Boolean = false) {
        synchronized(lock) {
            if (preserveQrPeers) {
                val iter = discoveredByEndpoint.entries.iterator()
                while (iter.hasNext()) {
                    if (iter.next().value.source != "二维码") {
                        iter.remove()
                    }
                }
                nsdEndpointByServiceName.entries.removeAll { it.value !in discoveredByEndpoint }
            } else {
                discoveredByEndpoint.clear()
                nsdEndpointByServiceName.clear()
            }
        }
    }

    /**
     * 探测目标设备 TCP 监听端口是否可达并返回握手往返延迟（毫秒）。
     *
     * 仅在 `Dispatchers.IO` 调用；探测失败时立即关闭套接字并返回 `null`。
     *
     * @param host 目标 IP 地址。
     * @param port 目标 TCP 端口。
     * @param timeoutMs 探测超时（毫秒）。
     * @return 可达时返回 TCP 连接耗时（毫秒），不可达返回 `null`。
     */
    suspend fun probePeerTcp(host: String, port: Int, timeoutMs: Int = 800): Long? =
        withContext(Dispatchers.IO) {
            val cleanHost = host.trim()
            if (cleanHost.isBlank() || port !in 1..65535) return@withContext null
            val startedNs = System.nanoTime()
            runCatching {
                Socket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(cleanHost, port), timeoutMs)
                }
                ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(1L)
            }.getOrNull()
        }

    /**
     * 引用计数地获取低延迟高性能 Wi-Fi 锁，避免局域网传输期间网卡进入省电批处理导致掉速。
     */
    fun acquireWifiPerfLock() {
        synchronized(lock) {
            val wm = wifiManager ?: return
            if (wifiPerfLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiPerfLock = runCatching {
                    wm.createWifiLock(mode, "cratebackup_lan_high_perf").apply {
                        setReferenceCounted(false)
                    }
                }.getOrNull()
            }
            wifiPerfLockHolders++
            if (wifiPerfLock?.isHeld == false) {
                runCatching { wifiPerfLock?.acquire() }
                    .onFailure { err ->
                        Log.w(TAG, "获取高性能 WifiLock 失败: ${err.javaClass.simpleName}")
                    }
            }
        }
    }

    /**
     * 引用计数地释放低延迟高性能 Wi-Fi 锁。
     */
    fun releaseWifiPerfLock() {
        synchronized(lock) {
            if (wifiPerfLockHolders > 0) {
                wifiPerfLockHolders--
            }
            if (wifiPerfLockHolders == 0 && wifiPerfLock?.isHeld == true) {
                runCatching { wifiPerfLock?.release() }
            }
        }
    }

    /**
     * 释放全部 NSD 发现、服务注册与组播锁资源。
     */
    fun release() {
        stopNsdDiscovery()
        unregisterNsdService()
        synchronized(lock) {
            multicastLockHolders = 0
            runCatching {
                if (multicastLock?.isHeld == true) multicastLock?.release()
            }
            multicastLock = null
            wifiPerfLockHolders = 0
            runCatching {
                if (wifiPerfLock?.isHeld == true) wifiPerfLock?.release()
            }
            wifiPerfLock = null
            discoveredByEndpoint.clear()
            nsdEndpointByServiceName.clear()
        }
    }

    /**
     * 判断候选设备是否与本机自身一致，避免把本机误显示为可发送对端。
     */
    private fun isSelfPeer(host: String, port: Int, serviceName: String): Boolean {
        synchronized(lock) {
            if (!registeredServiceName.isNullOrBlank() && serviceName == registeredServiceName) {
                return true
            }
            if (localSelfPort > 0 && port == localSelfPort && host == localSelfIp) {
                return true
            }
            return host == "127.0.0.1" || host == "::1"
        }
    }

    /**
     * 将新发现的设备按 `host:port` 去重合并进缓存表并返回不可变快照。
     *
     * 若同一 `host:port` 已有 `"二维码"` 来源记录，则保留更高优先级的配对来源标识。
     *
     * @param incoming 新发现的设备列表。
     * @return 去重后的设备列表快照。
     */
    private fun mergePeers(incoming: List<LanPeer>): List<LanPeer> {
        synchronized(lock) {
            return mergePeersLocked(incoming)
        }
    }

    /**
     * 在已持有 [lock] 的前提下将新设备合并进缓存表并返回不可变快照。
     *
     * @param incoming 新发现的设备列表。
     * @return 去重后的设备列表快照。
     */
    private fun mergePeersLocked(incoming: List<LanPeer>): List<LanPeer> {
        for (peer in incoming) {
            val key = "${peer.host}:${peer.port}"
            val existing = discoveredByEndpoint[key]
            discoveredByEndpoint[key] = if (existing == null) {
                peer
            } else {
                val preferredSource = if (existing.source == "二维码" && peer.source != "二维码") {
                    existing.source
                } else {
                    peer.source
                }
                peer.copy(
                    deviceName = peer.deviceName.ifBlank { existing.deviceName },
                    source = preferredSource,
                    latencyMs = peer.latencyMs ?: existing.latencyMs,
                    reachable = peer.reachable ?: existing.reachable,
                    directConnectSupported = peer.directConnectSupported || existing.directConnectSupported
                )
            }
        }
        return discoveredByEndpoint.values.toList()
    }

    /**
     * 在已持有 [lock] 的前提下移除离线的 NSD 设备，优先使用完整服务名映射以区分同名设备。
     *
     * @param lostServiceName `onServiceLost` 回调返回的 NSD 完整服务名。
     * @return 确实移除了设备条目时返回 `true`。
     */
    private fun removeLostNsdPeerLocked(lostServiceName: String): Boolean {
        val mappedEndpoint = nsdEndpointByServiceName.remove(lostServiceName)
        if (mappedEndpoint != null) {
            val stillReferenced = nsdEndpointByServiceName.values.any { it == mappedEndpoint }
            val existing = discoveredByEndpoint[mappedEndpoint]
            if (!stillReferenced && existing != null && existing.source == "NSD") {
                discoveredByEndpoint.remove(mappedEndpoint)
                return true
            }
            return false
        }
        // 兜底匹配：仅当无法命中精确服务名映射时，按去后缀展示名回退匹配未被其他服务名占用的唯一条目。
        val trackedEndpoints = nsdEndpointByServiceName.values.toSet()
        val candidates = discoveredByEndpoint.entries.filter { (endpoint, peer) ->
            peer.source == "NSD" &&
                endpoint !in trackedEndpoints &&
                matchesNsdServiceName(peer.deviceName, lostServiceName)
        }
        if (candidates.size == 1) {
            discoveredByEndpoint.remove(candidates.first().key)
            return true
        }
        return false
    }

    /**
     * 引用计数地获取 Wi-Fi 组播锁，确保后台/息屏边缘场景仍能收到 mDNS 与 UDP 广播包。
     */
    private fun acquireMulticastLock() {
        synchronized(lock) {
            val wm = wifiManager ?: return
            if (multicastLock == null) {
                multicastLock = runCatching {
                    wm.createMulticastLock("cratebackup_lan_discovery").apply {
                        setReferenceCounted(false)
                    }
                }.getOrNull()
            }
            multicastLockHolders++
            if (multicastLock?.isHeld == false) {
                runCatching { multicastLock?.acquire() }
                    .onFailure { err ->
                        Log.w(TAG, "获取 MulticastLock 失败: ${err.javaClass.simpleName}")
                    }
            }
        }
    }

    /**
     * 引用计数地释放 Wi-Fi 组播锁，仅当全部发现/广播持有者退出时真正释放。
     */
    private fun releaseMulticastLock() {
        synchronized(lock) {
            if (multicastLockHolders > 0) {
                multicastLockHolders--
            }
            if (multicastLockHolders == 0 && multicastLock?.isHeld == true) {
                runCatching { multicastLock?.release() }
            }
        }
    }

    companion object {
        private const val TAG = "CrateBackup.Lan"
        private const val SERVICE_TYPE = "_cratebackup._tcp."
        private const val NAME_SUFFIX_SEPARATOR = "#"
        private const val UDP_BEACON_MAGIC = "CBL1_BEACON"
        private const val LAN_UDP_DISCOVERY_PORT = 45871

        /**
         * 从带防冲突后缀（如 `Device#1234`）的 NSD 服务名中提取面向用户展示的设备名称。
         *
         * @param serviceName NSD 原始服务名。
         * @param fallbackHost 服务名为空或仅含后缀时的兜底主机地址。
         * @return 规范化后的设备展示名称。
         */
        internal fun extractNsdDisplayName(serviceName: String, fallbackHost: String): String =
            serviceName.substringBefore(NAME_SUFFIX_SEPARATOR)
                .trim()
                .ifBlank { serviceName.ifBlank { fallbackHost } }

        /**
         * 判断展示名是否与 `onServiceLost` 返回的 NSD 服务名（可能含 `#xxxx` 后缀）对应同一名称。
         *
         * @param deviceName 缓存条目中的设备展示名。
         * @param lostServiceName 离线回调中的 NSD 完整服务名。
         * @return 匹配返回 `true`。
         */
        internal fun matchesNsdServiceName(deviceName: String, lostServiceName: String): Boolean {
            if (deviceName == lostServiceName) return true
            val normalizedLost = lostServiceName.substringBefore(NAME_SUFFIX_SEPARATOR).trim()
            return normalizedLost.isNotEmpty() && deviceName == normalizedLost
        }

        /**
         * 判断 IPv4 地址是否属于 RFC 1918 私有局域网网段。
         *
         * @param ip 点分十进制 IPv4 字符串。
         * @return 属于 `192.168/16`、`10/8` 或 `172.16/12` 返回 `true`。
         */
        fun isPrivateLanIpv4(ip: String): Boolean {
            val parts = ip.split('.')
            if (parts.size != 4) return false
            val a = parts[0].toIntOrNull() ?: return false
            val b = parts[1].toIntOrNull() ?: return false
            return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }

        /**
         * 对网络接口名称打分以优先选择真实局域网接口（Wi-Fi / 以太网 / 热点），
         * 避免误选 VPN `tun0` 或蜂窝网络 `rmnet*`。
         *
         * @param ifaceName 网络接口名（如 `wlan0`、`eth0`、`tun0`）。
         * @return 优先级分值，越大越优先。
         */
        fun scoreInterfacePriority(ifaceName: String): Int {
            val lower = ifaceName.lowercase()
            return when {
                lower.startsWith("wlan") -> 100
                lower.startsWith("eth") -> 90
                lower.startsWith("swlan") || lower.startsWith("ap") -> 80
                lower.startsWith("tun") || lower.startsWith("ppp") || lower.startsWith("rmnet") -> 10
                else -> 50
            }
        }

        /**
         * 检测本机当前活跃的局域网 IPv4 地址，优先选择 Wi-Fi / 以太网私有网段地址。
         *
         * @return 局域网 IPv4 字符串，获取失败时返回 `"127.0.0.1"`。
         */
        fun resolveLocalIpv4(): String {
            return runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = ArrayList<Pair<Int, String>>()
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val ifaceScore = scoreInterfacePriority(ni.name.orEmpty())
                    for (addr in ni.inetAddresses.toList()) {
                        if (!addr.isLoopbackAddress && addr is Inet4Address) {
                            val host = addr.hostAddress?.trim().orEmpty()
                            if (host.isBlank()) continue
                            val privateBonus = if (isPrivateLanIpv4(host)) 1000 else 0
                            candidates.add((privateBonus + ifaceScore) to host)
                        }
                    }
                }
                candidates.maxByOrNull { it.first }?.second ?: "127.0.0.1"
            }.getOrDefault("127.0.0.1")
        }

        /**
         * 收集本机活跃局域网接口的定向子网广播地址（如 `192.168.31.255`），并附带受限广播 `255.255.255.255`。
         *
         * @return 去重后的广播目标地址列表。
         */
        fun resolveLocalBroadcastAddresses(): List<InetAddress> {
            val result = LinkedHashMap<String, InetAddress>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                for (ni in interfaces) {
                    if (!ni.isUp || ni.isLoopback) continue
                    if (scoreInterfacePriority(ni.name.orEmpty()) <= 10) continue
                    for (ifaceAddr in ni.interfaceAddresses) {
                        val bcast = ifaceAddr.broadcast ?: continue
                        if (bcast is Inet4Address) {
                            val host = bcast.hostAddress ?: continue
                            result[host] = bcast
                        }
                    }
                }
            }
            runCatching {
                val limited = InetAddress.getByName("255.255.255.255")
                result.putIfAbsent("255.255.255.255", limited)
            }
            return result.values.toList()
        }
    }
}
