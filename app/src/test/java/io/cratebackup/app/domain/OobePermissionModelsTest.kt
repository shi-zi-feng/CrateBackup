package io.cratebackup.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [evaluateOobeModePermission] 与 [resolveInitialOobeMode] 的纯 JVM 单元测试。
 *
 * 覆盖 Root / Shizuku（未运行、仅运行未授权、已授权）/ 无 Root 全部分支，
 * 防止 OOBE 引导页在未真正拥有权限时错误放行进入下一步或默认选中未授权模式。
 */
class OobePermissionModelsTest {

    /**
     * 验证已检测到可用 Root 权限时允许进入下一步且无告警文案，
     * 防止正常 Root 设备被错误拦截。
     */
    @Test
    fun evaluateRoot_whenAvailable_allowsProceeding() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.ROOT,
            rootAvailable = true,
            shizukuAvailable = false,
            shizukuGranted = false
        )

        assertTrue(result.isAllowed)
        assertNull(result.reason)
        assertEquals(OobePermissionAction.NONE, result.actionType)
    }

    /**
     * 验证未检测到可用 Root 权限时禁止进入下一步并返回刷新 Root 的引导动作，
     * 防止用户选择 Root 后实际没有 `su` 权限导致备份失败。
     */
    @Test
    fun evaluateRoot_whenUnavailable_blocksWithRefreshRootAction() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.ROOT,
            rootAvailable = false,
            shizukuAvailable = true,
            shizukuGranted = true
        )

        assertFalse(result.isAllowed)
        assertNotNull(result.reason)
        assertEquals(OobePermissionAction.REFRESH_ROOT, result.actionType)
    }

    /**
     * 验证 Shizuku 服务未运行时禁止进入下一步并返回刷新 Shizuku 的引导动作，
     * 防止即使历史标记误为 `shizukuGranted=true` 也在服务断开后放行。
     */
    @Test
    fun evaluateShizuku_whenServiceUnavailable_blocksWithRefreshAction() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.SHIZUKU,
            rootAvailable = false,
            shizukuAvailable = false,
            shizukuGranted = true
        )

        assertFalse(result.isAllowed)
        assertNotNull(result.reason)
        assertEquals(OobePermissionAction.REFRESH_SHIZUKU, result.actionType)
    }

    /**
     * 验证 Shizuku 仅在运行中但尚未授权时禁止进入下一步并引导用户发起授权，
     * 回归旧实现将“可授权”视作可放行的问题。
     */
    @Test
    fun evaluateShizuku_whenAvailableButNotGranted_blocksWithRequestAction() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.SHIZUKU,
            rootAvailable = false,
            shizukuAvailable = true,
            shizukuGranted = false
        )

        assertFalse(result.isAllowed)
        assertNotNull(result.reason)
        assertEquals(OobePermissionAction.REQUEST_SHIZUKU, result.actionType)
    }

    /**
     * 验证 Shizuku 服务在线且已授予本应用权限时允许进入下一步，
     * 防止已授权 Shizuku 用户被误拦截。
     */
    @Test
    fun evaluateShizuku_whenAvailableAndGranted_allowsProceeding() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.SHIZUKU,
            rootAvailable = false,
            shizukuAvailable = true,
            shizukuGranted = true
        )

        assertTrue(result.isAllowed)
        assertNull(result.reason)
        assertEquals(OobePermissionAction.NONE, result.actionType)
    }

    /**
     * 验证无 Root 轻享模式在无任何提权权限时始终允许通过，
     * 防止零门槛兜底模式被误阻塞。
     */
    @Test
    fun evaluateNonRoot_alwaysAllowsProceeding() {
        val result = evaluateOobeModePermission(
            mode = BackupMode.NON_ROOT,
            rootAvailable = false,
            shizukuAvailable = false,
            shizukuGranted = false
        )

        assertTrue(result.isAllowed)
        assertNull(result.reason)
        assertEquals(OobePermissionAction.NONE, result.actionType)
    }

    /**
     * 验证初始推荐模式仅在对应权限真正就绪时才选中 Root 或 Shizuku，
     * 防止 Shizuku 未授权时被自动选中导致“下一步”默认置灰。
     */
    @Test
    fun resolveInitialMode_selectsOnlyGrantedHighestPrivilegeMode() {
        assertEquals(
            BackupMode.ROOT,
            resolveInitialOobeMode(rootAvailable = true, shizukuAvailable = true, shizukuGranted = true)
        )
        assertEquals(
            BackupMode.SHIZUKU,
            resolveInitialOobeMode(rootAvailable = false, shizukuAvailable = true, shizukuGranted = true)
        )
        assertEquals(
            BackupMode.NON_ROOT,
            resolveInitialOobeMode(rootAvailable = false, shizukuAvailable = true, shizukuGranted = false)
        )
        assertEquals(
            BackupMode.NON_ROOT,
            resolveInitialOobeMode(rootAvailable = false, shizukuAvailable = false, shizukuGranted = false)
        )
    }
}
