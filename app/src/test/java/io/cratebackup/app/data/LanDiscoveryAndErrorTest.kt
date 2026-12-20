package io.cratebackup.app.data

import io.cratebackup.app.domain.LanPeer
import io.cratebackup.app.nativebridge.RustJsonResultParser
import io.cratebackup.app.ui.animation.formatSteadySpeed
import io.cratebackup.app.viewmodel.CrateBackupViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 局域网接口筛选与传输错误分类/中文提示映射单元测试。
 *
 * 防止后续重构时误把 VPN/蜂窝地址当成本机局域网 IP、或在权限被拒/配对码错误时失去快速失败保护。
 */
class LanDiscoveryAndErrorTest {

    /**
     * 验证私有局域网 IPv4 判定逻辑覆盖常见 RFC 1918 网段并排除公网与回环地址。
     *
     * 回归风险：错误把运营商地址或非法字符串识别为局域网 IP 会导致二维码与自机过滤失效。
     */
    @Test
    fun isPrivateLanIpv4_recognizesStandardPrivateRanges() {
        assertTrue(LanDiscoveryManager.isPrivateLanIpv4("192.168.31.214"))
        assertTrue(LanDiscoveryManager.isPrivateLanIpv4("10.0.0.5"))
        assertTrue(LanDiscoveryManager.isPrivateLanIpv4("172.16.1.2"))
        assertTrue(LanDiscoveryManager.isPrivateLanIpv4("172.31.255.254"))

        assertFalse(LanDiscoveryManager.isPrivateLanIpv4("172.32.0.1"))
        assertFalse(LanDiscoveryManager.isPrivateLanIpv4("127.0.0.1"))
        assertFalse(LanDiscoveryManager.isPrivateLanIpv4("8.8.8.8"))
        assertFalse(LanDiscoveryManager.isPrivateLanIpv4("not-an-ip"))
    }

    /**
     * 验证网络接口优先级排序保证 Wi-Fi / 以太网高于 VPN `tun0` 与蜂窝 `rmnet*`。
     *
     * 回归风险：手机开启 VPN 或双卡流量时若误选 `tun0` 或 `rmnet_data5`，二维码将生成不可达地址。
     */
    @Test
    fun scoreInterfacePriority_prefersWifiAndEthernetOverVpnAndCellular() {
        val wlan = LanDiscoveryManager.scoreInterfacePriority("wlan0")
        val eth = LanDiscoveryManager.scoreInterfacePriority("eth0")
        val tun = LanDiscoveryManager.scoreInterfacePriority("tun0")
        val rmnet = LanDiscoveryManager.scoreInterfacePriority("rmnet_data5")

        assertTrue(wlan > eth)
        assertTrue(eth > tun)
        assertTrue(eth > rmnet)
    }

    /**
     * 验证发送端常见底层错误均映射为明确的中文排查文案，避免用户面对零速率无从判断。
     *
     * 回归风险：错误关键词匹配失效会导致 Android 17 `EPERM` 或超时退化为晦涩英文或空白状态。
     */
    @Test
    fun formatLanErrorMessage_mapsCommonNetworkAndAuthErrorsToChinese() {
        assertTrue(
            CrateBackupViewModel.formatLanErrorMessage("LAN connect failed: Operation not permitted (os error 1)")
                .contains("本地网络权限")
        )
        assertTrue(
            CrateBackupViewModel.formatLanErrorMessage("peer rejected pairing code")
                .contains("配对码")
        )
        assertTrue(
            CrateBackupViewModel.formatLanErrorMessage("LAN connect failed: Connection refused (os error 111)")
                .contains("拒绝连接")
        )
        assertTrue(
            CrateBackupViewModel.formatLanErrorMessage("LAN connect failed: connection timed out")
                .contains("超时")
        )
        assertTrue(
            CrateBackupViewModel.formatLanErrorMessage("Address already in use (os error 98)", isReceiver = true)
                .contains("占用")
        )
    }

    /**
     * 验证致命错误判定能够识别权限拦截与配对码错误，同时避免将瞬时超时误判为永久致命错误。
     *
     * 回归风险：若未快速失败，批量发送 126 个归档时会在零速率下持续空转数十分钟。
     */
    @Test
    fun fatalErrorClassification_failsFastOnPermissionAndAuthOnly() {
        assertTrue(CrateBackupViewModel.isFatalLanSendError("Operation not permitted (os error 1)"))
        assertTrue(CrateBackupViewModel.isFatalLanSendError("Permission denied (os error 13)"))
        assertTrue(CrateBackupViewModel.isFatalLanSendError("peer rejected pairing code"))
        assertFalse(CrateBackupViewModel.isFatalLanSendError("connection timed out"))

        assertTrue(CrateBackupViewModel.isFatalLanBindOrPermissionError("Address already in use (os error 98)"))
        assertTrue(CrateBackupViewModel.isFatalLanBindOrPermissionError("EPERM"))
        assertFalse(CrateBackupViewModel.isFatalLanBindOrPermissionError("LAN receive timed out waiting for peer"))
    }

    /**
     * 验证固定设备合并逻辑始终置顶已固定设备，并在信标暂时丢失或恢复时保留连通性与免密能力。
     *
     * 回归风险：扫描轮询若直接覆盖列表，用户选定的设备会在瞬时丢包时被移除或丢失已固定标记。
     */
    @Test
    fun mergePinnedIntoList_keepsPinnedDeviceAtTopAndMergesLiveStats() {
        val pinned = LanPeer(
            deviceName = "Xiaomi Pad",
            host = "192.168.31.101",
            port = 45872,
            source = "NSD"
        )
        val other = LanPeer(
            deviceName = "Other Phone",
            host = "192.168.31.200",
            port = 45872,
            source = "UDP"
        )
        // 对端暂时未出现在最新列表中仍须置顶保留。
        val missingMerged = CrateBackupViewModel.mergePinnedIntoList(listOf(other), pinned)
        assertEquals(2, missingMerged.size)
        assertEquals("192.168.31.101", missingMerged.first().host)

        // 对端再次出现时应融合最新延迟与免密直连能力，并保持置顶。
        val refreshed = pinned.copy(latencyMs = 6L, reachable = true, directConnectSupported = true)
        val liveMerged = CrateBackupViewModel.mergePinnedIntoList(listOf(other, refreshed), pinned)
        assertEquals("192.168.31.101", liveMerged.first().host)
        assertEquals(6L, liveMerged.first().latencyMs)
        assertEquals(true, liveMerged.first().reachable)
        assertTrue(liveMerged.first().directConnectSupported)
    }

    /**
     * 验证 UDP 发现 JSON 解析正确读取可选 `directPair` 字段并兼容旧版信标（缺省为 `false`）。
     *
     * 回归风险：字段缺失导致反序列化失败会使旧版设备彻底从发现列表中消失。
     */
    @Test
    fun parseLanDiscoverUdp_parsesOptionalDirectPairFlag() {
        val raw = """
            {
              "ok": true,
              "peers": [
                {"deviceName": "NewPad", "host": "192.168.31.101", "tcpPort": 45872, "directPair": true},
                {"deviceName": "LegacyPhone", "host": "192.168.31.102", "tcpPort": 45872}
              ]
            }
        """.trimIndent()
        val peers = RustJsonResultParser.parseLanDiscoverUdp(raw)
        assertEquals(2, peers.size)
        assertTrue(peers[0].directConnectSupported)
        assertFalse(peers[1].directConnectSupported)
    }

    /**
     * 验证中途断线自动重连分类：仅瞬时网络断开/超时/分片失败触发重连，配对码与权限错误立即终止。
     *
     * 回归风险：若误对权限或配对码错误执行重试，或误放弃瞬时断线，将导致体验恶化或断点续传失效。
     */
    @Test
    fun isReconnectableLanError_retriesTransientDropsOnly() {
        assertTrue(CrateBackupViewModel.isReconnectableLanError("LAN connect failed: connection timed out"))
        assertTrue(CrateBackupViewModel.isReconnectableLanError("Connection reset by peer (os error 104)"))
        assertTrue(CrateBackupViewModel.isReconnectableLanError("Broken pipe (os error 32)"))
        assertTrue(CrateBackupViewModel.isReconnectableLanError("stripe 2 rejected by peer"))
        assertTrue(CrateBackupViewModel.isReconnectableLanError("Connection refused (os error 111)"))

        assertFalse(CrateBackupViewModel.isReconnectableLanError("peer rejected pairing code"))
        assertFalse(CrateBackupViewModel.isReconnectableLanError("Operation not permitted (os error 1)"))
        assertFalse(CrateBackupViewModel.isReconnectableLanError("Permission denied (os error 13)"))
    }

    /**
     * 验证速率平滑节流器在高频采样下保持固定窗口内数值稳定，并在超过窗口后输出平滑结果，重置后立即可刷新。
     *
     * 回归风险：若节流失效会导致 UI 数字每 50ms 剧烈跳动难以辨认；若重置失效会残留上次任务的旧速率。
     */
    @Test
    fun transferSpeedSmoother_throttlesAndSmoothsSamples() {
        val smoother = TransferSpeedSmoother(updateIntervalMs = 650L, emaAlpha = 0.25)
        val first = smoother.sample(40_000_000L, nowMs = 1_000L)
        assertEquals(40_000_000L, first)

        // 窗口内高频跳变应保持旧展示值不变。
        val duringWindow = smoother.sample(10_000_000L, nowMs = 1_200L)
        assertEquals(40_000_000L, duringWindow)

        // 超过 650ms 窗口后应输出平滑过渡值（介于 10MB/s 与 40MB/s 之间）。
        val afterWindow = smoother.sample(10_000_000L, nowMs = 1_700L)
        assertTrue(afterWindow in 15_000_000L..39_000_000L)

        // 重置后新正速率应立即生效。
        smoother.reset()
        assertEquals(55_000_000L, smoother.sample(55_000_000L, nowMs = 1_750L))
    }

    /**
     * 验证等宽速率格式化保留稳定小数位，避免宽度晃动。
     *
     * 回归风险：动态小数位切换会导致顶部速率胶囊反复伸缩抖动。
     */
    @Test
    fun formatSteadySpeed_usesConsistentPrecision() {
        assertEquals("0.0 MB/s", formatSteadySpeed(0L))
        assertEquals("42.5 MB/s", formatSteadySpeed((42.5 * 1024 * 1024).toLong()))
        assertEquals("120 MB/s", formatSteadySpeed((120.0 * 1024 * 1024).toLong()))
    }
}
